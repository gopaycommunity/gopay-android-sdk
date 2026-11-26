package cz.gopay.sdk.session

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.annotation.VisibleForTesting
import cz.gopay.sdk.GopaySDK
import cz.gopay.sdk.exception.GopayErrorCodes
import cz.gopay.sdk.exception.GopaySDKException
import cz.gopay.sdk.exception.HttpErrorContext
import cz.gopay.sdk.exception.reportErrors
import cz.gopay.sdk.locales.GopayLocales
import cz.gopay.sdk.locales.acceptLanguageHeader
import cz.gopay.sdk.model.BrowserData
import cz.gopay.sdk.model.BrowserDataDetected
import cz.gopay.sdk.model.ChallengePreference
import cz.gopay.sdk.model.ChargePaymentRequest
import cz.gopay.sdk.model.ChargePaymentResponse
import cz.gopay.sdk.model.ClientType
import cz.gopay.sdk.model.GooglePayInfoResponse
import cz.gopay.sdk.model.InitSessionRequest
import cz.gopay.sdk.model.PaymentChargeInstrument
import cz.gopay.sdk.model.PaymentDetails
import cz.gopay.sdk.model.PaymentOutcome
import cz.gopay.sdk.model.QrCodeFormat
import cz.gopay.sdk.model.QrPaymentDetails
import cz.gopay.sdk.model.deviceDefault
import cz.gopay.sdk.model.syntheticUserAgent
import cz.gopay.sdk.modules.network.AuthApi
import cz.gopay.sdk.modules.network.GatewayErrorBody
import cz.gopay.sdk.modules.network.NoAuthRecovery
import cz.gopay.sdk.modules.network.PaymentApi
import cz.gopay.sdk.modules.network.PublicApi
import cz.gopay.sdk.modules.network.SdkIOException
import cz.gopay.sdk.modules.network.SessionCloseSignal
import cz.gopay.sdk.modules.network.SessionTokenProvider
import cz.gopay.sdk.modules.network.apiCall
import cz.gopay.sdk.modules.network.transportError
import cz.gopay.sdk.service.GooglePayHelper
import cz.gopay.sdk.telemetry.GwLoggerTelemetry
import cz.gopay.sdk.telemetry.Telemetry
import cz.gopay.sdk.ui.ForegroundScreen
import cz.gopay.sdk.ui.GooglePayBridge
import cz.gopay.sdk.ui.PaymentVerificationBridge
import cz.gopay.sdk.ui.PaymentVerificationPolicy
import cz.gopay.sdk.ui.SdkScreens
import cz.gopay.sdk.util.Base64Utils
import cz.gopay.sdk.util.JwtUtils
import cz.gopay.sdk.util.SdkLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.Call
import retrofit2.Callback
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * A live, per-payment authentication context.
 *
 * Created via [cz.gopay.sdk.GopaySDK.startPaymentSession] with the `payment_id` /
 * `payment_secret` pair the merchant backend issued when it created the payment. Holds the
 * secret in memory (never persisted) and exchanges it at `POST /oauth2/token` with
 * `grant_type=payment_credentials` to obtain a payment-scoped JWT. The JWT is attached to every
 * outbound request on this session's [PaymentApi]; on a 401 the session re-authenticates exactly
 * once using the cached secret.
 *
 * Sessions are concurrent-safe and independent — two PaymentSession instances for two distinct
 * payments never share credentials or tokens. Always [close] a session when the payment flow
 * terminates so the in-memory secret is wiped.
 *
 * Construction is via the suspending [Factory.create] (eager auth) so that bad credentials
 * surface at the start of the flow rather than on first API call.
 *
 * Every [GopaySDKException] a method here throws reaches `GopayConfig.errorCallback` once, as
 * it leaves the method, except [GopayErrorCodes.PAYMENT_CANCELLED] and
 * [GopayErrorCodes.PAYMENT_TIMEOUT]; a coroutine cancellation is never reported. The iOS SDK
 * reports the same way.
 *
 * [close] says what a closed session does. [PaymentSessionApi] is the same set of calls as an
 * interface, for an app that replaces the session in its tests.
 */
class PaymentSession internal constructor(
    override val paymentId: String,
    private val scope: String,
    private val authApi: AuthApi,
    paymentApiBuilder: (SessionTokenProvider) -> PaymentApi,
    /**
     * Resolved at charge time, not here: building it throws when `clientId` and `shareableKey`
     * are not configured, and that belongs to the charge it stops, not to opening the session.
     */
    private val publicApi: () -> PublicApi,
    private val onClose: (PaymentSession) -> Unit,
    /** The operational data of the SDK instance that started this session; null without any. */
    private val telemetry: GwLoggerTelemetry? = null
) : PaymentSessionApi {

    /** In-memory only; nulled by [close], which is the canonical "closed" signal. */
    @Volatile
    private var paymentSecret: String? = null

    /**
     * Whether [close] has run, or begun: it wipes the secret first and unregisters the session
     * last, so a session can be closed for a moment while it is still registered.
     */
    internal val isClosed: Boolean get() = paymentSecret == null

    @Volatile
    private var token: String? = null

    /** Unix seconds. 0 means "unknown" (no exp claim); checked alongside [token]. */
    @Volatile
    private var tokenExpiresAt: Long = 0

    private val authMutex = Mutex()

    /**
     * What the session's own [PaymentApi] authenticates with. A re-authentication the
     * interceptor runs in the middle of a call reports nothing itself: the public call it runs
     * inside reports the error it ends with, once, like every other step on the way.
     */
    private val tokenProvider = object : SessionTokenProvider {
        override fun currentToken(): String? = this@PaymentSession.currentToken()
        override fun invalidateToken() = this@PaymentSession.invalidateToken()
        override suspend fun reauthenticate(): String = authenticate()
    }

    private val paymentApi: PaymentApi = paymentApiBuilder(tokenProvider)

    /** The `init-session` request on its way, if any; [close] cancels it. */
    @Volatile
    private var initSession: InitSessionInFlight? = null

    private class InitSessionInFlight(val call: Call<Unit>, val closeSignal: SessionCloseSignal) {
        /** Completes when the request ends, however it ends, or when [close] cancels it. */
        val done = CompletableDeferred<Unit>()

        /** Marks the cancel as the close's before it happens, so nothing reports it. */
        fun cancelForClose() {
            closeSignal.closed = true
            call.cancel()
            done.complete(Unit)
        }
    }

    /**
     * `POST /payments/{payment_id}/init-session`, sent once when the session starts, after it is
     * registered: tells GoPay that this SDK, in [GopaySDK.version], works with the payment, and
     * sets the payment's language from the system's languages ([acceptLanguageHeader]).
     *
     * A charge must not overtake it, as the gateway may then refuse the charge or leave the
     * payment with an uninitialized context, so [GopaySDK.startPaymentSession] waits for it: this
     * enqueues the request and returns what completes when it ends, however it ends, or when
     * [close] cancels it; null when nothing was sent, and then there is nothing to wait for. The
     * request has a 10 s call timeout and no retry of its own (OkHttp may still retry a failed
     * connection, as for every request), and its answer is delivered on OkHttp's thread, not the
     * main one, so a host blocking the main thread on the start does not hang it. Its failure is
     * never thrown nor reported to `errorCallback`, and its 401 does not renew the session's token
     * ([NoAuthRecovery]). The request is reported as an `api_call` like any other; one that ends
     * without an HTTP response, the timeout included, also as the `NETWORK_*` error it maps to,
     * straight to the operational data. [close] cancels it and nothing reports that
     * ([SessionCloseSignal]). Not sent when the session's scope lacks `payment:read`, which the
     * gateway would answer with 403, nor without a token. The endpoint answers 409 for a payment
     * past `CREATED`, routine for a session opened to read the result. The browser SDK sends it
     * from `attachPayment()` the same way, and so does the iOS SDK.
     */
    internal fun startInitSession(): Deferred<Unit>? {
        if (scope.split(WHITESPACE).none { it == SCOPE_PAYMENT_READ }) return null
        if (paymentSecret == null || currentToken() == null) return null
        return try {
            val closeSignal = SessionCloseSignal()
            val call = paymentApi.initSession(
                paymentId = paymentId,
                acceptLanguage = acceptLanguageHeader(GopayLocales.preferredLanguages()),
                request = InitSessionRequest(ClientType.SDK_ANDROID, GopaySDK.version),
                noAuthRecovery = NoAuthRecovery,
                closeSignal = closeSignal
            )
            call.timeout().timeout(initSessionTimeoutMs, TimeUnit.MILLISECONDS)
            val inFlight = InitSessionInFlight(call, closeSignal)
            initSession = inFlight
            // close() may have run in between and found nothing to cancel.
            if (paymentSecret == null) {
                inFlight.cancelForClose()
                return inFlight.done
            }
            call.enqueue(object : Callback<Unit> {
                override fun onResponse(call: Call<Unit>, response: retrofit2.Response<Unit>) {
                    // Any status: the api_call that carries it is all there is to report.
                    finished(inFlight)
                }

                override fun onFailure(call: Call<Unit>, t: Throwable) {
                    finished(inFlight)
                    // The close is not the network's failure, and neither is an SdkIOException,
                    // a request that never left the device (a closed session, no token). A call
                    // timeout cancels the call too, so isCanceled says nothing here.
                    if (closeSignal.closed || t !is IOException || t is SdkIOException) return
                    telemetry?.error(transportError("init session", t), paymentId)
                }
            })
            inFlight.done
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Throwable) {
            // Nothing building it, an Error from a shrunk or mismatched library included, may fail
            // the session start the host is waiting on; nothing went out, so nothing to wait for.
            null
        }
    }

    private fun finished(inFlight: InitSessionInFlight) {
        if (initSession === inFlight) initSession = null
        inFlight.done.complete(Unit)
    }

    /**
     * Returns the cached JWT if it's still valid, otherwise null. Lets
     * [cz.gopay.sdk.modules.network.SessionAuthInterceptor] avoid re-parsing the JWT on every
     * request — expiry is captured once at re-auth time.
     */
    internal fun currentToken(): String? {
        val t = token ?: return null
        val exp = tokenExpiresAt
        if (exp != 0L && (System.currentTimeMillis() / 1000) >= exp) return null
        return t
    }

    internal fun invalidateToken() {
        token = null
        tokenExpiresAt = 0
    }

    /** The re-authentication itself, reporting nothing: the call it serves does. */
    internal suspend fun authenticate(): String {
        return authMutex.withLock {
            // Another caller may have refreshed the token while we were waiting.
            currentToken()?.let { return@withLock it }
            val secret = paymentSecret ?: throw sessionClosed()
            val response = try {
                apiCall("acquire payment-scoped token") {
                    authApi.token(
                        authorization = Base64Utils.basicAuthHeader(paymentId, secret),
                        grantType = GRANT_TYPE_PAYMENT_CREDENTIALS,
                        scope = scope
                    )
                }
            } catch (e: CancellationException) {
                // The caller's coroutine was cancelled; that is not a credentials problem.
                throw e
            } catch (e: GopaySDKException) {
                // Only the gateway turning the pair down means the credentials are bad: 400, 401,
                // or 403 for a payment_secret past its seven days. A 5xx, another 4xx or a
                // transport failure keeps the code apiCall gave it, so a host that is merely
                // offline is not told to fetch a new payment.
                val context = e.httpContext
                if (context != null && context.statusCode in setOf(400, 401, 403)) {
                    throw GopaySDKException(
                        code = GopayErrorCodes.AUTH_PAYMENT_CREDENTIALS_INVALID,
                        message = "payment_credentials rejected: HTTP ${context.statusCode}" +
                            GatewayErrorBody.messageSuffix(context.gatewayError),
                        // The gateway's HTTP error itself, as the iOS SDK keeps it.
                        cause = e,
                        httpContext = context
                    )
                }
                throw e
            } catch (e: Exception) {
                throw GopaySDKException(
                    code = GopayErrorCodes.INTERNAL_UNEXPECTED_ERROR,
                    message = "Failed to acquire payment-scoped token: ${e.message}",
                    cause = e
                )
            }
            token = response.accessToken
            tokenExpiresAt = JwtUtils.expirationSecondsOrZero(response.accessToken)
            // close() may have run while the token was on its way, and it does not take the lock.
            // Checked after the write, so a close() landing in between still leaves no token.
            if (paymentSecret == null) {
                invalidateToken()
                throw sessionClosed()
            }
            response.accessToken
        }
    }

    /**
     * `GET /payments/{payment_id}`. A 404, a payment that does not exist or that the session's
     * token has no access to, throws [GopayErrorCodes.PAYMENT_NOT_FOUND].
     */
    override suspend fun getStatus(): PaymentDetails = reportErrors(paymentId) {
        ensureOpen()
        apiCall("get payment status", PAYMENT_STATUS_CODES) { paymentApi.getPaymentStatus(paymentId) }
    }

    /**
     * What became of the payment, in one read of `GET /payments/{payment_id}` and without
     * waiting: [PaymentOutcome.Outcome.PAID], [PaymentOutcome.Outcome.DECLINED],
     * [PaymentOutcome.Outcome.NOT_CHARGED] or [PaymentOutcome.Outcome.UNDECIDED], with the
     * payment and its charge it was decided from. Call it when the app does not know where the
     * payment stands, back in the app after leaving it or after a charge call ended with a
     * network error, rather than [getChargeState], which cannot tell a payment that was never
     * charged from one it does not know. To wait for an undecided charge, call
     * [awaitChargeState]. The iOS SDK has the same method.
     *
     * A 404 throws [GopayErrorCodes.PAYMENT_NOT_FOUND], a closed session
     * [GopayErrorCodes.AUTH_PAYMENT_SESSION_CLOSED] before anything goes out, and any other
     * failure the code [getStatus] would throw.
     */
    override suspend fun getPaymentOutcome(): PaymentOutcome = reportErrors(paymentId) {
        ensureOpen()
        val payment = apiCall("get payment status", PAYMENT_STATUS_CODES) {
            paymentApi.getPaymentStatus(paymentId)
        }
        PaymentOutcome.of(payment)
    }

    /**
     * `POST /payments/{payment_id}/charge`.
     *
     * The gateway rejects a charge whose `browser_data` lacks `ip`, and the device cannot know
     * its own public address, so the request's [BrowserData] first goes through
     * [completeBrowserData]. Every charge on this session ends here, the wrappers included, so
     * a caller who builds the request by hand gets the same treatment. When the gateway cannot
     * be asked for the data, the charge is not sent and the failure surfaces as a charge error
     * with the underlying one as its cause.
     *
     * A closed session is refused first, with [GopayErrorCodes.AUTH_PAYMENT_SESSION_CLOSED]:
     * the charge could not be sent anyway, and asking for the data before saying so would
     * report the wrong thing, [GopayErrorCodes.AUTH_SHAREABLE_KEY_MISSING] without the key.
     *
     * The gateway's 404, no such payment or no access to it, throws
     * [GopayErrorCodes.PAYMENT_NOT_FOUND]; its 409, a charge already made on the payment, throws
     * [GopayErrorCodes.PAYMENT_CHARGE_ALREADY_EXISTS], and the first charge stands: read it with
     * [getChargeState]. The `chargeWith*` calls end here, so they throw the same.
     */
    override suspend fun charge(request: ChargePaymentRequest): ChargePaymentResponse = reportErrors(paymentId) {
        ensureOpen()
        val instrument = request.paymentInstrument
        val completed = request.copy(
            paymentInstrument = instrument.copy(
                browserData = completeBrowserData(instrument.browserData)
            )
        )
        // Counted for the card form's unmount, which reports whether it cut a charge short.
        Telemetry.runningCharges.incrementAndGet()
        try {
            apiCall("charge payment", CHARGE_STATUS_CODES) { paymentApi.chargePayment(paymentId, completed) }
        } finally {
            Telemetry.runningCharges.decrementAndGet()
        }
    }

    /**
     * Fills in the [BrowserData] fields only the gateway can supply: `ip`, and `accept_header`
     * from the same request, which is what the issuer expects. Fetches them from
     * `GET /cards/browser-data` under the shareable key, the same authorization as the public
     * encryption key, and returns a copy with every null among them set; `javascript_enabled`
     * becomes `true` when null, because the SDK's challenge WebView runs JavaScript. `clientId`
     * and `shareableKey` therefore have to be set on [cz.gopay.sdk.config.GopayConfig] to
     * charge at all.
     *
     * The request goes out with `User-Agent` set to [BrowserData.userAgent], so the gateway
     * echoes the challenge WebView's User-Agent rather than the SDK's HTTP client, and the
     * issuer sees the same value in the AReq and in the challenge. When [browserData] carries
     * no `user_agent`, a synthesized WebView-shaped one stands in, on the request and in the
     * charge, and a warning is logged: the session holds no `Context`, so it cannot read the
     * WebView's own, and [deviceDefault] is the way to send that one. The header carries the
     * value reduced to printable ASCII, which is all the HTTP client lets through; the charge
     * keeps it as given. A value the caller set is never replaced, and when [browserData]
     * already carries `ip` and `accept_header` the gateway is not asked at all.
     *
     * [charge] calls this itself; call it directly when you want to see or log the values
     * before they go out, and pass the result to the charge unchanged.
     *
     * @throws GopaySDKException when the fetch fails, with the underlying error's code (an
     *         HTTP or transport code from the `NETWORK_*` range, or
     *         [GopayErrorCodes.AUTH_SHAREABLE_KEY_MISSING] without the key) and the original
     *         exception as its cause.
     */
    override suspend fun completeBrowserData(browserData: BrowserData): BrowserData = reportErrors(paymentId) {
        ensureOpen()
        val userAgent = browserData.userAgent ?: syntheticUserAgent().also {
            SdkLog.w(
                "browser_data has no user_agent, filling in a synthesized WebView User-Agent, " +
                    "which the issuer may score differently; build BrowserData with " +
                    "deviceDefault() to send the WebView's own"
            )
        }
        if (browserData.ip != null && browserData.acceptHeader != null) {
            return@reportErrors browserData.copy(
                userAgent = userAgent,
                javascriptEnabled = browserData.javascriptEnabled ?: true
            )
        }
        val detected = fetchBrowserData(userAgent)
        browserData.copy(
            ip = browserData.ip ?: detected.ip,
            userAgent = userAgent,
            acceptHeader = browserData.acceptHeader ?: detected.acceptHeader,
            javascriptEnabled = browserData.javascriptEnabled ?: true
        )
    }

    private suspend fun fetchBrowserData(userAgent: String): BrowserDataDetected = try {
        val api = publicApi()
        apiCall("fetch browser data") { api.getBrowserData(headerValue(userAgent)) }
    } catch (e: GopaySDKException) {
        // Charging without the address would fail on the gateway anyway, and reporting that as
        // the charge's own 400 would hide where it went wrong.
        throw GopaySDKException(
            code = e.code,
            message = "Failed to charge payment: browser data could not be fetched " +
                "(${e.message})",
            // The transport failure apiCall wrapped, not the wrapper; an HTTP error has none.
            cause = e.cause ?: e,
            httpContext = e.httpContext
        )
    }

    /**
     * [userAgent] as an HTTP header can carry it. OkHttp throws an `IllegalArgumentException`,
     * outside the SDK's error contract, for a header value with a character outside printable
     * ASCII, which a device model with an accent puts into the synthesized User-Agent and a
     * host can put into its own. Line breaks are dropped and the rest is replaced.
     */
    private fun headerValue(userAgent: String): String = buildString(userAgent.length) {
        for (c in userAgent) {
            when {
                c == '\r' || c == '\n' -> Unit
                c.code in 0x20..0x7E -> append(c)
                else -> append('?')
            }
        }
    }

    /** Google Pay asked for with no screen to open its sheet from; nothing was charged. */
    private fun noScreenForWallet() = GopaySDKException(
        code = GopayErrorCodes.PAYMENT_PROCESSING_FAILED,
        message = "Google Pay failed: the app has no screen in the foreground to open the sheet from"
    )

    /** The verification this session has in flight, for [close]; null when it has none. */
    @Volatile
    private var verification: PaymentVerificationBridge.Owner? = null

    /** Refuses a call on a closed session before anything goes out. */
    private fun ensureOpen() {
        if (paymentSecret == null) throw sessionClosed()
    }

    private fun sessionClosed() = GopaySDKException(
        code = GopayErrorCodes.AUTH_PAYMENT_SESSION_CLOSED,
        message = "PaymentSession for $paymentId is closed"
    )

    /**
     * `GET /payments/{payment_id}/charge`. A 404, no charge made on the payment yet or no such
     * payment, throws [GopayErrorCodes.PAYMENT_NOT_FOUND].
     */
    override suspend fun getChargeState(): ChargePaymentResponse = reportErrors(paymentId) {
        ensureOpen()
        apiCall("get charge state", PAYMENT_STATUS_CODES) { paymentApi.getChargeState(paymentId) }
    }

    /**
     * Waits for the charge to end, polling `GET /payments/{payment_id}/charge` the way the GoPay
     * browser SDK's `awaitChargeState` does, and returns the `SUCCEEDED` state. Call it after any
     * of the `charge*` methods, or instead of the loop over [getChargeState] you would write
     * yourself; the manual path, [getChargeState] and [handle3dsVerification], stays available.
     * The iOS SDK has the same method with the matching options, in seconds.
     *
     * The first read goes out at once, each next one [AwaitChargeOptions.intervalMs] after the
     * previous answer arrived. Every state read is handed to [AwaitChargeOptions.onStateChange],
     * the last one before the call returns or throws. Then:
     * - `SUCCEEDED` returns the state;
     * - `FAILED` throws [GopayErrorCodes.PAYMENT_DECLINED], with the state on
     *   [GopaySDKException.chargeState] and the gateway's `fail_reason`, when there is one, in
     *   the message;
     * - `REQUESTED`, `PROCESSING`, `UNKNOWN` and an `ACTION_REQUIRED` without a new address are
     *   waited out as undecided. When they last past
     *   [AwaitChargeOptions.initialTimeoutMs], counted from the call, the read on the deadline
     *   decides: still one of them throws [GopayErrorCodes.PAYMENT_TIMEOUT], with that state on
     *   [GopaySDKException.chargeState]. The gateway may still decide the charge, so read
     *   [getChargeState] or wait for your backend's notification before offering a new payment;
     * - `ACTION_REQUIRED` with a non-empty `redirect_url` not seen before calls
     *   [AwaitChargeOptions.onActionRequired] and, in [ThreeDSMode.AUTOMATIC], runs
     *   [handle3dsVerification] with [AwaitChargeOptions.returnUrl], on
     *   [AwaitChargeOptions.activity] when one is given and in front, otherwise on the screen
     *   that is, then polls on with the initial timeout started over from the challenge's
     *   return. With no screen in front, the app in the background or its activity being
     *   recreated, the call waits for one and keeps reading the charge meanwhile: the screen
     *   coming up opens the challenge, and a charge that moved on in the meantime is handled as
     *   the state it moved to. Neither the timeout nor any other limit runs during that wait:
     *   the reads go on until the charge moves or the calling coroutine is cancelled. In
     *   [ThreeDSMode.MANUAL] the first reported address cancels the timeout for good and the
     *   host runs the challenge. The same address is never run or
     *   reported twice; an `ACTION_REQUIRED` without an address, with an empty one or with one
     *   already reported is waited out like `PROCESSING`, and can end in
     *   [GopayErrorCodes.PAYMENT_TIMEOUT] the same way.
     *
     * Any error of a read or of the challenge ends the call with that error unchanged: the
     * `NETWORK_*` codes, [GopayErrorCodes.PAYMENT_NOT_FOUND] when the gateway has no charge on the
     * payment, [GopayErrorCodes.AUTH_PAYMENT_SESSION_CLOSED] after [close],
     * [GopayErrorCodes.PAYMENT_CANCELLED] when the user closed the challenge (the charge was sent,
     * so read [getChargeState] before paying again), [GopayErrorCodes.PAYMENT_VERIFICATION_UNREACHABLE]
     * and [GopayErrorCodes.PAYMENT_VERIFICATION_IN_PROGRESS]. An exception thrown by
     * [AwaitChargeOptions.onStateChange] or [AwaitChargeOptions.onActionRequired] ends the call
     * the same way, unchanged, before any challenge is opened. Cancelling the calling coroutine
     * stops the polling at once, closes a challenge that is up, and ends the call with that
     * [CancellationException]; no request or timer outlives the call. Each error reaches
     * `errorCallback` once, where it is thrown, except [GopayErrorCodes.PAYMENT_TIMEOUT], which
     * is not a failed payment and is never reported, like [GopayErrorCodes.PAYMENT_CANCELLED].
     *
     * The timeout is measured on the device's monotonic clock, while the waits between reads
     * are `delay` calls: in a `runTest` with virtual time the deadline still passes only after
     * real seconds.
     *
     * Two calls on the same session poll independently; in [ThreeDSMode.AUTOMATIC] only one of
     * them can open the challenge, the other ends with
     * [GopayErrorCodes.PAYMENT_VERIFICATION_IN_PROGRESS].
     *
     * @throws GopaySDKException [GopayErrorCodes.VALIDATION_INVALID_INPUT] before anything is
     *         sent when [AwaitChargeOptions.intervalMs] or [AwaitChargeOptions.initialTimeoutMs]
     *         is not positive; [GopayErrorCodes.CONFIG_MISSING_CONTEXT], also before anything is
     *         sent, when [ThreeDSMode.AUTOMATIC] is asked for without an
     *         [AwaitChargeOptions.activity] and the SDK was initialized without a Context.
     */
    override suspend fun awaitChargeState(
        options: AwaitChargeOptions
    ): ChargePaymentResponse = reportErrors(paymentId) {
        ensureOpen()
        if (options.intervalMs <= 0 || options.initialTimeoutMs <= 0) {
            throw GopaySDKException(
                code = GopayErrorCodes.VALIDATION_INVALID_INPUT,
                message = "awaitChargeState needs a positive intervalMs and initialTimeoutMs"
            )
        }
        // The one place the 3DS mode is decided: the poller runs a challenge when it is given
        // one, and leaves it to the host when it is not.
        val verify: (suspend (String) -> Unit)? = when (options.threeDSMode) {
            ThreeDSMode.AUTOMATIC -> {
                // Said now, not when the gateway asks for a challenge minutes into the wait.
                ForegroundScreen.requireContextOr(options.activity, "awaitChargeState() in ThreeDSMode.AUTOMATIC")
                val handler: suspend (String) -> Unit = { redirectUrl ->
                    // Does not wait for a screen itself: the poller does, and reads meanwhile.
                    // Nor does it ask for the Context again: that was settled when the call
                    // began, and an Activity that a rotation has replaced since is followed.
                    val ran = reportErrors(paymentId) {
                        verify(redirectUrl, options.returnUrl, options.activity, standalone = false)
                    }
                    if (!ran) throw ChargePoller.ScreenWentAway()
                }
                handler
            }
            ThreeDSMode.MANUAL -> null
        }
        ChargePoller(
            options,
            read = { getChargeState() },
            verify = verify,
            screenReady = { ForegroundScreen.screenFor(options.activity) != null },
            awaitScreen = { ForegroundScreen.await(options.activity) }
        ).run()
    }

    /** GET /payments/{payment_id}/qr-payment/info */
    override suspend fun getQrPaymentInfo(format: QrCodeFormat?): QrPaymentDetails = reportErrors(paymentId) {
        ensureOpen()
        apiCall("get QR payment info") { paymentApi.getQrPaymentInfo(paymentId, format?.name?.lowercase()) }
    }

    /**
     * `GET /payments/{payment_id}/google-pay/info`: what the gateway allows for this payment in
     * the device's wallet, Google Pay. The name shared with the iOS SDK, where it reads the
     * Apple Pay info.
     */
    override suspend fun getWalletInfo(): GooglePayInfoResponse = reportErrors(paymentId) {
        ensureOpen()
        apiCall("get Google Pay info") { paymentApi.getGooglePayInfo(paymentId) }
    }

    /** The platform name of [getWalletInfo], the same call. */
    @Deprecated(
        "Use getWalletInfo(), the name shared with the iOS SDK",
        ReplaceWith("getWalletInfo()")
    )
    suspend fun getGooglePayInfo(): GooglePayInfoResponse = getWalletInfo()

    /** The platform name of [chargeWithWallet], the same call. */
    @Deprecated(
        "Use chargeWithWallet(), the name shared with the iOS SDK",
        ReplaceWith("chargeWithWallet(browserData, challengePreference, activity)")
    )
    suspend fun chargeWithGooglePay(
        activity: Activity? = null,
        browserData: BrowserData? = null,
        challengePreference: ChallengePreference? = null
    ): ChargePaymentResponse = chargeWithWallet(browserData, challengePreference, activity)

    /**
     * Pays with the device's wallet, Google Pay: the name shared with the iOS SDK, where it runs
     * Apple Pay. The managed flow: fetches the Google Pay config for this payment, launches the
     * Google Pay sheet, parses the resulting token, and submits the charge in one call.
     *
     * Suspends while the Google Pay sheet is visible. Returns the [ChargePaymentResponse] on
     * success — inspect `action.redirectUrl` and call [handle3dsVerification] if 3DS is
     * required, then [getChargeState] for the final result.
     *
     * The sheet opens from [activity] when one is given and in front, otherwise from the
     * screen that is, which the SDK follows since `GopaySDK.initialize(context, config)`.
     * Google Pay does not wait for a screen: with none in front, the app in the background say,
     * the call fails at once with [GopayErrorCodes.PAYMENT_PROCESSING_FAILED] and nothing is
     * charged, and so does a sheet that was started and did not appear within 30 seconds.
     * Without an [activity] and without the Context, [GopayErrorCodes.CONFIG_MISSING_CONTEXT].
     * `chargeWithWallet(activity, browserData, challengePreference)`, the form of 2.x with the
     * activity first, is the same call.
     *
     * Only one Google Pay sheet can be visible per process; if another session has one in
     * progress this throws [GopayErrorCodes.PAYMENT_GOOGLE_PAY_IN_PROGRESS], and only then. The
     * user closing the sheet without paying throws [GopayErrorCodes.PAYMENT_CANCELLED]. A
     * [CancellationException] comes only from cancelling the calling coroutine; a sheet already
     * up stays until the user closes it. Google Pay unable to
     * show its sheet on this device throws [GopayErrorCodes.PAYMENT_METHOD_UNAVAILABLE]; any
     * other failure of the sheet or of its token throws
     * [GopayErrorCodes.PAYMENT_PROCESSING_FAILED] with the original as the cause.
     *
     * @param browserData Optional 3DS browser data. Required by the spec on every card charge;
     *                    when null, the SDK derives it from the device, see
     *                    [BrowserData.deviceDefault]. Override if you collected more accurate
     *                    values elsewhere.
     * @param challengePreference 3DS challenge preference forwarded to the gateway.
     * @param activity Optional, as `presenting` is on iOS: the screen to open the sheet from.
     */
    override suspend fun chargeWithWallet(
        browserData: BrowserData?,
        challengePreference: ChallengePreference?,
        activity: Activity?
    ): ChargePaymentResponse = reportErrors(paymentId) {
        ensureOpen()
        ForegroundScreen.requireContextOr(activity, "chargeWithWallet()")
        // Said before the wallet info is fetched: Google Pay does not wait for a screen.
        ForegroundScreen.screenFor(activity) ?: throw noScreenForWallet()
        val info = getWalletInfo()
        val paymentRequestJson = GooglePayHelper.buildPaymentDataRequestJson(info)
        val env = GooglePayHelper.walletEnvironment(info)

        val deferred = CompletableDeferred<Result<String>>()
        val owner = GooglePayBridge.register(deferred)
            ?: throw GopaySDKException(
                code = GopayErrorCodes.PAYMENT_GOOGLE_PAY_IN_PROGRESS,
                message = "A Google Pay payment is already in progress"
            )
        // The steps of the sheet, `GPAY.<step>`; see GwLoggerTelemetry.GooglePayFunnel.
        val funnel = telemetry?.googlePay(paymentId)
        try {
            funnel?.begin()
            withContext(Dispatchers.Main) {
                // Looked up again here: the screen may have gone while the info was on its way.
                val screen = ForegroundScreen.screenFor(activity)
                    ?: throw noScreenForWallet().also { funnel?.launchFailed(it) }
                Telemetry.noteOrigin(screen)
                try {
                    SdkScreens.startGooglePay(screen, paymentRequestJson, env, owner.id)
                } catch (e: ActivityNotFoundException) {
                    // The SDK's own launcher is missing from the merged manifest: an integration
                    // problem, not Google Pay being unavailable, so not the code that hides the
                    // button.
                    throw GopaySDKException(
                        code = GopayErrorCodes.PAYMENT_PROCESSING_FAILED,
                        message = "Google Pay failed: the SDK's Google Pay activity could not " +
                            "be started",
                        cause = e
                    ).also { funnel?.launchFailed(it) }
                }
            }
            // The system can drop the start without a word; nothing was charged, so say so
            // rather than wait for a sheet that is not coming.
            if (!GooglePayBridge.awaitShown(owner)) {
                throw GopaySDKException(
                    code = GopayErrorCodes.PAYMENT_PROCESSING_FAILED,
                    message = "Google Pay failed: " + SdkScreens.notShown("the Google Pay screen")
                ).also { funnel?.launchFailed(it) }
            }
            val tokenJson = deferred.await().getOrElse { cause ->
                throw GooglePayBridge.failureFor(cause).also { funnel?.sheetFailed(it) }
            }
            val input = try {
                GooglePayHelper.parseGooglePayToken(tokenJson)
            } catch (e: GopaySDKException) {
                // Already PAYMENT_003 with the parse failure as its cause.
                funnel?.sheetFailed(e)
                throw e
            } catch (e: Exception) {
                throw GooglePayBridge.failureFor(e).also { funnel?.sheetFailed(it) }
            }
            funnel?.authorized()
            funnel?.checkoutStarted()
            val charged = try {
                charge(
                    ChargePaymentRequest(
                        paymentInstrument = PaymentChargeInstrument(
                            input = input,
                            browserData = browserData ?: BrowserData.deviceDefault(activity),
                            challengePreference = challengePreference
                        )
                    )
                )
            } catch (e: GopaySDKException) {
                funnel?.checkoutEnded(e)
                throw e
            }
            funnel?.checkoutEnded(null)
            charged
        } finally {
            // Scoped to this request: a later one may already hold the bridge.
            GooglePayBridge.clear(owner)
        }
    }

    /**
     * Charges a previously tokenized card (`POST /cards/tokens`), the shape the iOS SDK's
     * `chargeWithCardToken` has: [charge] + [ChargePaymentRequest.cardToken], with
     * device-derived [BrowserData] when the caller supplies none.
     *
     * @param browserData Optional 3DS browser data. Required by the spec on every card charge;
     *                    when null, the SDK derives it from the device, see
     *                    [BrowserData.deviceDefault]. Override if you collected more accurate
     *                    values elsewhere.
     * @param challengePreference 3DS challenge preference forwarded to the gateway.
     * @param activity Optional: the screen to derive the browser data from, when [browserData]
     *                 is null. `chargeWithCardToken(activity, cardToken, …)`, the form of 2.x
     *                 with the activity first, is the same call.
     * @throws GopaySDKException [GopayErrorCodes.CONFIG_MISSING_CONTEXT] before anything is sent
     *         when the browser data has to be derived and there is neither an [activity] nor
     *         the Context of `GopaySDK.initialize(context, config)`.
     */
    override suspend fun chargeWithCardToken(
        cardToken: String,
        browserData: BrowserData?,
        challengePreference: ChallengePreference?,
        activity: Activity?
    ): ChargePaymentResponse = reportErrors(paymentId) {
        ensureOpen()
        charge(
            ChargePaymentRequest.cardToken(
                cardToken = cardToken,
                browserData = browserData ?: BrowserData.deviceDefault(activity),
                challengePreference = challengePreference
            )
        )
    }

    /**
     * Charges directly with a JWE-encrypted card, skipping the server-side `POST /cards/tokens`
     * round-trip, the shape the iOS SDK's `chargeWithEncryptedCard` has: [charge] +
     * [ChargePaymentRequest.encryptedCard], with device-derived [BrowserData] when the caller
     * supplies none.
     *
     * @param payload The JWE compact string from [cz.gopay.sdk.GopaySDK.encryptCardData] or
     *                [cz.gopay.sdk.GopaySDK.submitCardForm].
     * @param browserData Optional 3DS browser data. Required by the spec on every card charge;
     *                    when null, the SDK derives it from the device, see
     *                    [BrowserData.deviceDefault]. Override if you collected more accurate
     *                    values elsewhere.
     * @param challengePreference 3DS challenge preference forwarded to the gateway.
     * @param activity Optional: the screen to derive the browser data from, when [browserData]
     *                 is null. `chargeWithEncryptedCard(activity, payload, …)`, the form of 2.x
     *                 with the activity first, is the same call.
     * @throws GopaySDKException [GopayErrorCodes.CONFIG_MISSING_CONTEXT] before anything is sent
     *         when the browser data has to be derived and there is neither an [activity] nor
     *         the Context of `GopaySDK.initialize(context, config)`.
     */
    override suspend fun chargeWithEncryptedCard(
        payload: String,
        browserData: BrowserData?,
        challengePreference: ChallengePreference?,
        activity: Activity?
    ): ChargePaymentResponse = reportErrors(paymentId) {
        ensureOpen()
        charge(
            ChargePaymentRequest.encryptedCard(
                payload = payload,
                browserData = browserData ?: BrowserData.deviceDefault(activity),
                challengePreference = challengePreference
            )
        )
    }

    /**
     * Launches a managed WebView to complete a 3DS challenge and suspends until the user finishes
     * or cancels. Call this whenever [charge] or [getChargeState] returns a response with a
     * non-null `action.redirectUrl`. After this returns, call [getChargeState] to read the
     * final charge result.
     *
     * The challenge opens from [activity] when one is given and in front, otherwise from the
     * screen that is, which the SDK follows since `GopaySDK.initialize(context, config)`. With
     * no screen in front, the app in the background or its activity being recreated, the call
     * waits for one: a rotation or a return from the background needs nothing from the app.
     * Nothing limits that wait. It ends when a screen comes to the front, when the calling
     * coroutine is cancelled, or when the session is closed, which ends a verification whose
     * challenge is not on screen yet with [GopayErrorCodes.AUTH_PAYMENT_SESSION_CLOSED] and
     * leaves the next one free to start. A challenge screen that was started and did not
     * appear within 30 seconds ends the call with
     * [GopayErrorCodes.PAYMENT_VERIFICATION_UNREACHABLE]. Without an [activity] and without the
     * Context, the call is refused with [GopayErrorCodes.CONFIG_MISSING_CONTEXT] before anything
     * opens. `handle3dsVerification(activity, redirectUrl, returnUrl)`, the form of 2.x with the
     * activity first, is the same call.
     *
     * Works after [close] too: the challenge runs in the WebView and sends no request on the
     * session, so a call on a closed session still runs, and a challenge that is on screen when
     * the session is closed stays, on either platform. Only the [getChargeState] that follows
     * needs a live session.
     *
     * Only one verification can run per process at a time;
     * [GopayErrorCodes.PAYMENT_VERIFICATION_IN_PROGRESS] is thrown if another is in flight.
     * The user closing the challenge, or the task being swiped away, throws
     * [GopayErrorCodes.PAYMENT_CANCELLED]. Cancelling the calling coroutine is not a dismissal:
     * it closes the challenge and ends the call with that [CancellationException], so the next
     * verification can start right away. A challenge page that never drew at all, such as a
     * redirect URL the gateway has already retired, throws
     * [GopayErrorCodes.PAYMENT_VERIFICATION_UNREACHABLE] rather than reading as a dismissal, so
     * the host can tell the two apart and report the payment accordingly. Anything that goes
     * wrong after the user has seen the challenge ends as [GopayErrorCodes.PAYMENT_CANCELLED]
     * instead, because by then only [getChargeState] can say whether the payment was authorised.
     *
     * [redirectUrl] has to be an `http(s)` address; anything else, including an empty string,
     * throws [GopayErrorCodes.PAYMENT_VERIFICATION_UNREACHABLE] before the challenge is opened.
     *
     * @param returnUrl the address your backend created the payment with, as
     *        `callback.return_url`; the app gets it from its backend together with `payment_id`
     *        and `payment_secret`. GoPay is removing `return_url` from the charge response, so do
     *        not rely on it there. The challenge counts as answered once the WebView navigates to
     *        it or to an address that continues it with `/`, `?`, `#` or `&`. When it is null,
     *        blank or not an `http(s)` address with a host, the SDK
     *        waits for [cz.gopay.sdk.GopaySDK.chargeReturnUrl] instead, and then the payment
     *        has to have been created with that address. It should carry no fragment (`#…`):
     *        what the gateway appends lands in front of it, and the address no longer matches.
     * @param activity optional, as `presenting` is on iOS: the screen to open the challenge from.
     */
    override suspend fun handle3dsVerification(
        redirectUrl: String,
        returnUrl: String?,
        activity: Activity?
    ): Unit = reportErrors(paymentId) {
        verify(redirectUrl, returnUrl, activity, standalone = true)
    }

    /**
     * The verification behind [handle3dsVerification].
     *
     * @param standalone true for [handle3dsVerification] itself: the call checks that it has a
     *        Context or an Activity to open from, and waits for a screen. The polling loop of
     *        [awaitChargeState] passes false. It made that check once, when its call began, and
     *        an Activity a rotation has replaced since is followed rather than refused; and it
     *        waits for the screen itself, reading the charge.
     * @return false only when not [standalone], when there was no screen to open from and
     *         nothing was opened; true once the challenge was answered.
     */
    private suspend fun verify(
        redirectUrl: String,
        returnUrl: String?,
        activity: Activity?,
        standalone: Boolean
    ): Boolean {
        val waitForScreen = standalone
        // Checked here rather than in the activity: the WebView is never asked to decide about
        // the URL it is handed, so a scheme it cannot load would surface only as an error with
        // nothing to attribute it to, and the caller would wait for a challenge that never
        // opened. An empty redirect_url from the gateway lands here too.
        if (!PaymentVerificationPolicy.isLoadableChallengeUrl(redirectUrl)) {
            throw GopaySDKException(
                code = GopayErrorCodes.PAYMENT_VERIFICATION_UNREACHABLE,
                message = "3DS verification could not be loaded: the redirect URL is not an " +
                    "http(s) address the challenge WebView can open"
            )
        }
        // Read before the bridge is claimed, for the check below.
        val closedBefore = paymentSecret == null
        if (standalone) ForegroundScreen.requireContextOr(activity, "handle3dsVerification()")
        val deferred = CompletableDeferred<Boolean>()
        val owner = PaymentVerificationBridge.register(deferred)
            ?: throw GopaySDKException(
                code = GopayErrorCodes.PAYMENT_VERIFICATION_IN_PROGRESS,
                message = "A payment verification is already in progress"
            )
        // For close(), which ends a verification whose challenge is not on screen yet. A close
        // that ran between the claim above and this line did not see the verification, so it is
        // ended here; a session that was closed before the call began keeps running it.
        verification = owner
        if (!closedBefore && paymentSecret == null) {
            PaymentVerificationBridge.releaseUnshown(owner, sessionClosed())
        }
        try {
            while (true) {
                // Waits for a screen to open on, for as long as the caller does; the bridge is
                // held meanwhile, so a second verification is told one is in progress.
                if (waitForScreen) awaitScreenUnlessEnded(activity, deferred)
                val started = withContext(Dispatchers.Main) {
                    // Taken on the main thread, where a screen cannot pause in between; one
                    // that went in the hop here is waited for again.
                    val screen = ForegroundScreen.screenFor(activity) ?: return@withContext false
                    // The one departure that is part of a payment, told apart from the session's close.
                    Telemetry.noteOrigin(screen)
                    telemetry?.redirect(paymentId, redirectUrl)
                    SdkScreens.startVerification(screen, redirectUrl, returnUrl, owner.id)
                    true
                }
                if (started) break
                if (!waitForScreen) return false
            }
            PaymentVerificationBridge.await(owner, deferred)
            return true
        } finally {
            if (verification === owner) verification = null
            // However the call ends, the challenge must not outlive it: dismiss closes it if it is
            // still up and releases the bridge. Scoped to this verification, so a release landing
            // after the next one has claimed the bridge leaves that one alone.
            PaymentVerificationBridge.dismiss(owner)
        }
    }

    /**
     * Waits for a screen to open the challenge from, unless the verification ends first:
     * [close] ends one that waits here, and the wait then throws what it was ended with.
     */
    private suspend fun awaitScreenUnlessEnded(activity: Activity?, deferred: CompletableDeferred<Boolean>) {
        coroutineScope {
            val screen = async { ForegroundScreen.await(activity) }
            try {
                select<Unit> {
                    screen.onAwait { }
                    deferred.onAwait { }
                }
            } finally {
                screen.cancel()
            }
        }
    }

    /**
     * Wipes the in-memory `payment_secret` and JWT, and unregisters this session from the SDK
     * registry. Idempotent. Afterwards every method that sends a request on the session throws
     * [GopayErrorCodes.AUTH_PAYMENT_SESSION_CLOSED] before it sends anything, and so does a call
     * already in flight that needs to re-authenticate: a token that
     * arrives after the close is not kept. Only [handle3dsVerification], which sends nothing on
     * the session, still runs. The iOS `PaymentSession` does the same.
     *
     * A verification of this session whose challenge is not on screen yet, because the call
     * still waits for a screen to open it from, ends with
     * [GopayErrorCodes.AUTH_PAYMENT_SESSION_CLOSED] too, so the next payment can start its own.
     * A challenge the user already sees stays until it is answered or closed.
     */
    override fun close() {
        if (paymentSecret == null) return
        paymentSecret = null
        token = null
        tokenExpiresAt = 0
        verification?.let { PaymentVerificationBridge.releaseUnshown(it, sessionClosed()) }
        // Cancelled by the close, it reports nothing, and a start waiting for it returns.
        initSession?.cancelForClose()
        onClose(this)
    }

    internal class Factory(
        private val authApi: AuthApi,
        private val paymentApiBuilder: (SessionTokenProvider) -> PaymentApi,
        private val publicApi: () -> PublicApi,
        private val telemetry: GwLoggerTelemetry? = null
    ) {
        suspend fun create(
            paymentId: String,
            paymentSecret: String,
            scope: String,
            onClose: (PaymentSession) -> Unit
        ): PaymentSession {
            val session = PaymentSession(
                paymentId = paymentId,
                scope = scope,
                authApi = authApi,
                paymentApiBuilder = paymentApiBuilder,
                publicApi = publicApi,
                onClose = onClose,
                telemetry = telemetry
            )
            session.paymentSecret = paymentSecret
            // Eager auth — surface bad credentials immediately; startPaymentSession reports.
            session.authenticate()
            return session
        }
    }

    companion object {
        /**
         * The scope to read a payment and charge it, and the widest the gateway grants for
         * payment credentials: `payment:read` and `payment:charge` are the only two. Pass a
         * narrower one to [cz.gopay.sdk.GopaySDK.startPaymentSession] to only read the payment.
         */
        const val DEFAULT_SCOPE: String = "payment:charge payment:read"

        // Custom GoPay grant type for the payment-credentials flow (Payments.yaml,
        // components.schemas.Payment-Credentials-Request).
        private const val GRANT_TYPE_PAYMENT_CREDENTIALS = "payment_credentials"

        /** The scope `init-session` needs. */
        private const val SCOPE_PAYMENT_READ = "payment:read"

        private val WHITESPACE = Regex("\\s+")

        /** The payment's own reads: a 404 is a payment or a charge the gateway does not have. */
        private val PAYMENT_STATUS_CODES = mapOf(404 to GopayErrorCodes.PAYMENT_NOT_FOUND)

        /** `POST /payments/{payment_id}/charge`: the reads' 404, and a 409 for a second charge. */
        private val CHARGE_STATUS_CODES = PAYMENT_STATUS_CODES +
            (409 to GopayErrorCodes.PAYMENT_CHARGE_ALREADY_EXISTS)

        /**
         * The `init-session` call timeout, 10 s like the operational data's own requests
         * (`NetworkModule.TELEMETRY_TIMEOUT_SECONDS`), after which a start stops waiting for it
         * without an answer. Shortened by the test of a real timeout.
         */
        @VisibleForTesting
        @Volatile
        internal var initSessionTimeoutMs: Long = 10_000L
    }
}
