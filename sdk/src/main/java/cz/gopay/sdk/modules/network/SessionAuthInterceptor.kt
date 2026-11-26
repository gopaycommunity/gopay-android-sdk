package cz.gopay.sdk.modules.network

import cz.gopay.sdk.exception.GopayErrorCodes
import cz.gopay.sdk.exception.GopaySDKException
import cz.gopay.sdk.exception.HttpErrorContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * Attaches a `Bearer` token from a specific [SessionTokenProvider] (a PaymentSession). On a
 * 401 from the server, re-authenticates exactly once and retries the request; a second 401 is
 * surfaced as [GopayErrorCodes.AUTH_PAYMENT_TOKEN_EXPIRED] so the caller can request fresh
 * `payment_id` / `payment_secret` from its backend.
 *
 * The interceptor is per-session — one instance per OkHttp client per PaymentSession — so
 * concurrent sessions never share a token. [SessionTokenProvider.currentToken] returns null when
 * the cached token is missing or has expired, so no per-request JWT parsing is needed here.
 *
 * Every SDK error leaves as an [SdkIOException]: OkHttp crashes the host process on anything
 * but an [java.io.IOException] thrown from an interceptor of an asynchronous call. [apiCall]
 * unwraps it again.
 */
internal class SessionAuthInterceptor(
    private val tokenProvider: SessionTokenProvider
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response = try {
        authorize(chain)
    } catch (e: RuntimeException) {
        // E.g. OkHttp refusing a token with a character a header cannot carry; anything but an
        // IOException would reach the dispatcher thread bare.
        throw SdkIOException(
            GopaySDKException(
                code = GopayErrorCodes.AUTH_PAYMENT_TOKEN_EXPIRED,
                message = "Payment-scoped request could not be authorized: ${e.message}",
                cause = e
            )
        )
    }

    private fun authorize(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        // A request the SDK sends on its own behalf must not touch the token the session's own
        // calls use: no credentials exchange before it, none after its 401, as in the browser SDK.
        val recoverAuth = originalRequest.tag(NoAuthRecovery::class.java) == null
        val token = tokenProvider.currentToken()
            ?: if (recoverAuth) reauthBlocking() else throw SdkIOException(
                GopaySDKException(
                    code = GopayErrorCodes.AUTH_PAYMENT_TOKEN_EXPIRED,
                    message = "No payment-scoped token for a request that does not renew it"
                )
            )

        val firstResponse = chain.proceed(originalRequest.withBearer(token))
        if (firstResponse.code != 401 || !recoverAuth) {
            return firstResponse
        }

        // Stale token — close the first response, re-auth once, retry.
        firstResponse.close()
        tokenProvider.invalidateToken()
        val refreshed = reauthBlocking()

        val retryResponse = chain.proceed(originalRequest.withBearer(refreshed))
        if (retryResponse.code == 401) {
            // Read before closing: the gateway's error body says why, as on every other error.
            val body = retryResponse.peekBody(MAX_ERROR_BODY_BYTES).string()
            val gatewayError = GatewayErrorBody.parse(body)
            retryResponse.close()
            throw SdkIOException(
                GopaySDKException(
                    code = GopayErrorCodes.AUTH_PAYMENT_TOKEN_EXPIRED,
                    message = "Payment-scoped token still rejected after re-authentication" +
                        GatewayErrorBody.messageSuffix(gatewayError),
                    httpContext = HttpErrorContext(
                        statusCode = 401,
                        responseBody = body,
                        requestUrl = originalRequest.url.toString(),
                        requestMethod = originalRequest.method,
                        gatewayError = gatewayError
                    )
                )
            )
        }
        return retryResponse
    }

    /**
     * Runs the suspending re-auth on [Dispatchers.IO] and waits for it on this OkHttp dispatcher
     * thread. Single-flighted by the session's Mutex. The token request goes out through a client
     * with a dispatcher of its own (see `NetworkManager.authApi`), so it never waits for a slot
     * that the calls waiting here hold.
     */
    private fun reauthBlocking(): String = try {
        runBlocking(Dispatchers.IO) { tokenProvider.reauthenticate() }
    } catch (e: GopaySDKException) {
        throw SdkIOException(e)
    } catch (e: Throwable) {
        throw SdkIOException(
            GopaySDKException(
                code = GopayErrorCodes.AUTH_PAYMENT_TOKEN_EXPIRED,
                message = "Payment-scoped token expired and re-authentication failed",
                cause = e
            )
        )
    }

    private fun Request.withBearer(token: String): Request =
        newBuilder().header("Authorization", "Bearer $token").build()

    private companion object {
        /** An error body is a few hundred bytes; more than this is not the gateway's. */
        const val MAX_ERROR_BODY_BYTES = 64L * 1024
    }
}
