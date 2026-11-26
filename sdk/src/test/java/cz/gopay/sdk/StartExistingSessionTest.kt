package cz.gopay.sdk

import android.app.Application
import android.content.Context
import cz.gopay.sdk.config.GopayConfig
import cz.gopay.sdk.config.GopayEnvironment
import cz.gopay.sdk.exception.GopayErrorCodes
import cz.gopay.sdk.exception.GopaySDKException
import cz.gopay.sdk.modules.network.AuthApi
import cz.gopay.sdk.modules.network.PaymentApi
import cz.gopay.sdk.modules.network.TokenResponse
import cz.gopay.sdk.session.PaymentSession
import cz.gopay.sdk.telemetry.TelemetryCapture
import cz.gopay.sdk.testing.SharedSdkState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.mock
import retrofit2.Response
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * `startPaymentSession` for a payment that already has a live session is refused before the token
 * request, so the secret it carries and the network cannot turn `AUTH_012` into another error.
 * The scenarios are the iOS SDK's. The gateway is faked behind the session factory.
 */
class StartExistingSessionTest {

    @get:Rule
    val sharedState = SharedSdkState()

    private val capture = TelemetryCapture()

    private val application = mock<Application>()
    private val context = mock<Context> {
        on { applicationContext }.thenReturn(application)
        on { packageName }.thenReturn("com.example.shop")
    }

    /** What the errorCallback heard. */
    private val heard = mutableListOf<GopaySDKException>()

    /** Token requests that reached the fake gateway. */
    private val tokenCalls = AtomicInteger()

    /** When set, every token request fails as one without a network does. */
    @Volatile
    private var offline = false

    /** When set, every token request waits for it, so two starts can be caught halfway. */
    @Volatile
    private var tokenGate: CompletableDeferred<Unit>? = null

    private val threads = Executors.newFixedThreadPool(2)

    @Before
    fun setUp() {
        TelemetryCapture.reset()
        capture.install()
    }

    @After
    fun tearDown() {
        tokenGate?.complete(Unit)
        threads.shutdownNow()
        threads.awaitTermination(30, TimeUnit.SECONDS)
        TelemetryCapture.reset()
    }

    private fun initialize(): GopaySDK {
        GopaySDK.initialize(
            context,
            GopayConfig(
                environment = GopayEnvironment.SANDBOX,
                clientId = "client-1",
                shareableKey = "key-1",
                errorCallback = { heard.add(it) }
            )
        )
        val sdk = GopaySDK.getInstance()
        sdk.setPaymentSessionFactoryForTest(
            PaymentSession.Factory(
                authApi = object : AuthApi {
                    override suspend fun token(authorization: String, grantType: String, scope: String?):
                        Response<TokenResponse> {
                        tokenCalls.incrementAndGet()
                        tokenGate?.await()
                        if (offline) throw IOException("offline")
                        return Response.success(TokenResponse(accessToken = "jwt", tokenType = "Bearer"))
                    }
                },
                paymentApiBuilder = { mock<PaymentApi>() },
                publicApi = { mock() },
                telemetry = sdk.telemetry
            )
        )
        return sdk
    }

    private fun GopaySDK.start(paymentId: String = PAYMENT, secret: String = "secret"): PaymentSession =
        runBlocking { startPaymentSession(paymentId, secret) }

    private fun GopaySDK.refusedStart(paymentId: String = PAYMENT, secret: String = "secret"): GopaySDKException =
        assertThrows(GopaySDKException::class.java) { start(paymentId, secret) }

    /** What the session holds of the payment's credentials, read as a test may. */
    private fun PaymentSession.secretAndToken(): List<Any?> = listOf("paymentSecret", "token").map { name ->
        PaymentSession::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this)
    }

    private fun navigations(type: String) = capture.events.filter { it["navigation_type"] == type }

    @Test
    fun `a second start with another secret is AUTH_012 without a token request`() {
        val sdk = initialize()
        val live = sdk.start()

        val e = sdk.refusedStart(secret = "another-secret")

        assertEquals(GopayErrorCodes.AUTH_PAYMENT_SESSION_ALREADY_EXISTS, e.code)
        assertEquals(
            "A PaymentSession for $PAYMENT already exists; close it before starting a new one.",
            e.message
        )
        assertEquals("only the first start reached the gateway", 1, tokenCalls.get())
        assertSame("the live session stays registered", live, sdk.getPaymentSession(PAYMENT))
        assertEquals("with its credentials", listOf("secret", "jwt"), live.secretAndToken())
        assertEquals("reported once", listOf(e), heard)
    }

    @Test
    fun `a second start without a network is AUTH_012, not a network error`() {
        val sdk = initialize()
        val live = sdk.start()
        offline = true

        val e = sdk.refusedStart()

        assertEquals(GopayErrorCodes.AUTH_PAYMENT_SESSION_ALREADY_EXISTS, e.code)
        assertEquals(1, tokenCalls.get())
        assertSame(live, sdk.getPaymentSession(PAYMENT))
    }

    @Test
    fun `two concurrent starts of one payment make one session, the other is AUTH_012`() {
        val sdk = initialize()
        tokenGate = CompletableDeferred()
        val starts: List<Future<Result<PaymentSession>>> = List(2) {
            threads.submit<Result<PaymentSession>> { runCatching { sdk.start() } }
        }
        // Both passed the check before the token request and wait for their tokens.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (tokenCalls.get() < 2 && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals("both starts asked for a token", 2, tokenCalls.get())

        tokenGate!!.complete(Unit)
        val results = starts.map { it.get(10, TimeUnit.SECONDS) }

        val started = results.mapNotNull { it.getOrNull() }
        val refused = results.mapNotNull { it.exceptionOrNull() as? GopaySDKException }
        assertEquals(1, started.size)
        assertEquals(listOf(GopayErrorCodes.AUTH_PAYMENT_SESSION_ALREADY_EXISTS), refused.map { it.code })
        assertSame(started.single(), sdk.getPaymentSession(PAYMENT))
    }

    @Test
    fun `a start after close starts a new session`() {
        val sdk = initialize()
        val first = sdk.start()
        first.close()

        val second = sdk.start()

        assertNotSame(first, second)
        assertSame(second, sdk.getPaymentSession(PAYMENT))
        assertEquals(2, tokenCalls.get())
    }

    @Test
    fun `a start while the live session is closing starts a new session`() {
        // close() wipes the session first and leaves the registry last; a second close() on
        // another thread returns at once, so its caller can start again in between. That session
        // is closed already and must not count as the live one.
        val sdk = initialize()
        val closing = sdk.start()
        PaymentSession::class.java.getDeclaredField("paymentSecret").apply { isAccessible = true }.set(closing, null)
        assertSame("still registered, as in the middle of close()", closing, sdk.getPaymentSession(PAYMENT))

        val started = sdk.start()

        assertNotSame(closing, started)
        assertSame(started, sdk.getPaymentSession(PAYMENT))
        closing.close()
        assertSame("the closing session's own close takes only itself out", started, sdk.getPaymentSession(PAYMENT))
    }

    @Test
    fun `two closes then a start start a new session`() {
        val sdk = initialize()
        val first = sdk.start()
        val closes = List(2) { threads.submit { first.close() } }
        closes.forEach { it.get(10, TimeUnit.SECONDS) }

        val second = sdk.start()

        assertNotSame(first, second)
        assertSame(second, sdk.getPaymentSession(PAYMENT))
    }

    @Test
    fun `a refused start neither attaches nor navigates`() {
        val sdk = initialize()
        sdk.start(PAYMENT)
        sdk.start(OTHER_PAYMENT)

        sdk.refusedStart(PAYMENT)

        // An attach moves its payment to the end, even when a detach follows, so the order shows
        // whether the refused start attached at all.
        assertEquals(listOf(PAYMENT, OTHER_PAYMENT), sdk.telemetry!!.attachedPaymentIds())
        assertEquals(listOf(PAYMENT, OTHER_PAYMENT), navigations("navigate").map { it["payment_session_id"] })
    }

    private companion object {
        const val PAYMENT = "3000000001"
        const val OTHER_PAYMENT = "3000000002"
    }
}
