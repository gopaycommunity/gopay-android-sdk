package cz.gopay.sdk.modules.network

import cz.gopay.sdk.config.GopayConfig
import cz.gopay.sdk.config.GopayEnvironment
import cz.gopay.sdk.exception.GopayErrorCodes
import cz.gopay.sdk.exception.GopaySDKException
import cz.gopay.sdk.session.PaymentSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A payment session renewing its token while several of its calls run at once (N5). The calls
 * go through the SDK's own network stack, the session's interceptor included; only the network is
 * replaced by an interceptor that answers in its place. The five calls are held until all five
 * run, so they fill OkHttp's five slots per host before the gateway turns their token down and
 * the session asks for a new one.
 */
class TokenRenewalUnderLoadTest {

    /** Token requests the fake gateway answered; the first token is turned down on payments. */
    private val tokens = AtomicInteger()

    private val callsAtTheGateway = CountDownLatch(CONCURRENT_CALLS)

    private val gateway = Interceptor { chain ->
        val request = chain.request()
        if (request.url.encodedPath.endsWith("oauth2/token")) {
            val token = "jwt-${tokens.incrementAndGet()}"
            return@Interceptor respond(chain, 200, """{"access_token":"$token","token_type":"Bearer"}""")
        }
        if (request.header("Authorization") == "Bearer jwt-1") {
            // Every call holds its slot until all of them hold one, then the token is stale.
            callsAtTheGateway.countDown()
            callsAtTheGateway.await(10, TimeUnit.SECONDS)
            return@Interceptor respond(chain, 401, """{"errors":[]}""")
        }
        // The renewed token passes; the payment itself is unknown, which ends the call.
        respond(chain, 404, """{"errors":[]}""")
    }

    private fun respond(chain: Interceptor.Chain, code: Int, body: String): Response = Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("fake")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    @Test
    fun `five calls that all need a new token at once get it`() = runBlocking {
        val network = NetworkManager(GopayConfig(environment = GopayEnvironment.SANDBOX), transport = gateway)
        val session = PaymentSession.Factory(
            authApi = network.authApi,
            paymentApiBuilder = network::buildPaymentApi,
            publicApi = { mock() }
        ).create(PAYMENT, "secret", PaymentSession.DEFAULT_SCOPE, onClose = {})

        val ended = withTimeoutOrNull(20_000) {
            List(CONCURRENT_CALLS) {
                async(Dispatchers.IO) { runCatching { session.getChargeState() }.exceptionOrNull() }
            }.awaitAll()
        }

        assertNotNull("the calls hang: the token request waits behind them for a free slot", ended)
        assertEquals(
            "each call renewed its token and reached the payment",
            List(CONCURRENT_CALLS) { GopayErrorCodes.PAYMENT_NOT_FOUND },
            ended!!.map { (it as? GopaySDKException)?.code }
        )
        // A call whose 401 comes after another call renewed the token throws that fresh token away
        // and renews again, so how many renewals there are depends on timing: at least one, at
        // most one per call.
        assertTrue(
            "renewals: ${tokens.get() - 1}",
            tokens.get() in 2..(1 + CONCURRENT_CALLS)
        )
        session.close()
    }

    private companion object {
        const val PAYMENT = "3000000001"

        /** OkHttp's default `maxRequestsPerHost`. */
        const val CONCURRENT_CALLS = 5
    }
}
