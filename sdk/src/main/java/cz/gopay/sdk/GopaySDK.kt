package cz.gopay.sdk

import android.app.Activity
import android.content.Context
import androidx.annotation.VisibleForTesting
import com.google.android.gms.wallet.IsReadyToPayRequest
import com.google.android.gms.wallet.Wallet
import cz.gopay.sdk.config.GopayEnvironment
import cz.gopay.sdk.config.GopayConfig
import cz.gopay.sdk.exception.ErrorReporter
import cz.gopay.sdk.exception.GopayErrorCodes
import cz.gopay.sdk.exception.GopaySDKException
import cz.gopay.sdk.exception.reportErrors
import cz.gopay.sdk.locales.GopayLocaleStrings
import cz.gopay.sdk.locales.GopayLocales
import cz.gopay.sdk.model.EncryptedCardPayloadWithMetadata
import cz.gopay.sdk.model.GopayCardData
import cz.gopay.sdk.model.GooglePayInfoResponse
import cz.gopay.sdk.modules.network.NetworkManager
import cz.gopay.sdk.modules.network.PublicApi
import cz.gopay.sdk.service.CardEncryption
import cz.gopay.sdk.service.CardMetadataLookup
import cz.gopay.sdk.service.GooglePayHelper
import cz.gopay.sdk.session.PaymentSession
import cz.gopay.sdk.telemetry.GwLoggerTelemetry
import cz.gopay.sdk.telemetry.Telemetry
import cz.gopay.sdk.ui.CardFormStore
import cz.gopay.sdk.ui.ForegroundScreen
import cz.gopay.sdk.util.SdkLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Main entry point for the Gopay SDK.
 *
 * Usage:
 * 1. `GopaySDK.initialize(context, GopayConfig(environment, clientId, shareableKey))` once on
 *    app start, in `Application.onCreate`.
 * 2. Merchant backend creates a payment and returns `payment_id` + `payment_secret` to the device.
 * 3. `GopaySDK.getInstance().startPaymentSession(paymentId, paymentSecret)` — returns a
 *    [PaymentSession] scoped to that single payment.
 * 4. All charge/status/Google Pay/3DS operations run through `session.*`. Multiple sessions can
 *    run concurrently — sessions are keyed by `payment_id` and never share credentials.
 * 5. `session.close()` when done; the `payment_secret` and JWT are wiped from memory.
 *
 * Card collection: `GopaySDK.encryptCardData(cardData)`, or the `PaymentCardForm` composable
 * submitted with [submitCardForm], returns a JWE that the host app forwards to its backend; the
 * merchant backend calls `POST /cards/tokens`. The mobile SDK never touches that endpoint.
 *
 * The names shared with the iOS SDK are the main ones: [isWalletAvailable], [submitCardForm],
 * [submitCardFormWithMetadata], [clearCardFormData], and on the session `getWalletInfo`,
 * `chargeWithWallet` and the card helpers. None of them needs an Activity: the SDK follows the screen in front since
 * [initialize] took the Context, and a call may still name the Activity to open from. The Google
 * Pay names are deprecated aliases of the same bodies.
 */
class GopaySDK private constructor(config: GopayConfig) {

    /**
     * The config of the latest [initialize]. A later `initialize` with the same connection
     * replaces it here, with its `errorCallback`, `locale` and `customLocales`, and keeps this
     * instance; one with another connection replaces the instance. See [initialize].
     */
    @Volatile
    var config: GopayConfig = config
        private set

    /**
     * Set once an [initialize] with another connection replaced this instance and closed its
     * sessions. A session that finishes starting after that is closed at once, and its start fails.
     */
    @Volatile
    private var replaced = false

    /** This instance's operational data; null where it has nowhere to go. See [Telemetry]. */
    internal val telemetry: GwLoggerTelemetry? = Telemetry.create(config)

    private val networkManager = NetworkManager(config, telemetry)

    private var publicApiOverride: PublicApi? = null

    /** The shareable-key API of the card encryption and the BIN lookup; a test can replace it. */
    private fun publicApi(): PublicApi = publicApiOverride ?: networkManager.publicApi

    private val cardEncryption = CardEncryption(publicApi = ::publicApi)

    private val cardMetadataLookup = CardMetadataLookup(publicApi = ::publicApi)

    /** The card encryption and the BIN lookup talk to [api] instead of the gateway. Tests only. */
    @VisibleForTesting
    internal fun setPublicApiForTest(api: PublicApi) {
        publicApiOverride = api
    }

    /** Registry of live payment sessions keyed by `payment_id`. Supports concurrent payments. */
    private val sessions: ConcurrentHashMap<String, PaymentSession> = ConcurrentHashMap()

    private var paymentSessionFactory: PaymentSession.Factory =
        PaymentSession.Factory(
            authApi = networkManager.authApi,
            paymentApiBuilder = { provider -> networkManager.buildPaymentApi(provider) },
            publicApi = { networkManager.publicApi },
            telemetry = telemetry
        )

    /** Sessions authenticated by [factory] instead of the gateway. Tests only. */
    @VisibleForTesting
    internal fun setPaymentSessionFactoryForTest(factory: PaymentSession.Factory) {
        paymentSessionFactory = factory
    }

    /** Whether the SDK was initialized in debug mode. */
    fun isDebugEnabled(): Boolean = config.debugLoggingEnabled

    /**
     * Starts a payment-scoped session.
     *
     * Performs the `POST /oauth2/token` call with `grant_type=payment_credentials` and basic auth
     * `paymentId:paymentSecret` eagerly, so bad credentials surface at the start of the flow
     * rather than on first API call. The resulting JWT is held in memory only — neither the
     * secret nor the token is persisted.
     *
     * Each [paymentId] may have at most one live session at a time; call [PaymentSession.close]
     * before starting another for the same payment, or use [getPaymentSession] to reuse an
     * existing one. A second `startPaymentSession` for a payment that already has a live session
     * throws [GopayErrorCodes.AUTH_PAYMENT_SESSION_ALREADY_EXISTS] before anything goes out,
     * whatever secret it carries and with or without a network.
     *
     * Once started, the session tells GoPay which SDK and version works with the payment, and
     * GoPay sets the payment's language from the device's languages. This call returns once GoPay
     * has been told, so a charge made right after it never overtakes that request; the start gives
     * up waiting after 10 seconds without an answer. If the request fails, nothing throws and
     * `errorCallback` is not called. A [PaymentSession.close] during the wait ends it, and the
     * start returns the closed session.
     *
     * Cancelling the caller during the wait closes the session and throws `CancellationException`,
     * which is not reported through `errorCallback`.
     *
     * @param scope OAuth scopes to request. Defaults to [PaymentSession.DEFAULT_SCOPE]
     *              (`payment:charge payment:read`), which are the only two scopes the gateway
     *              grants for payment credentials; any other answers with
     *              [cz.gopay.sdk.exception.GopayErrorCodes.AUTH_PAYMENT_CREDENTIALS_INVALID].
     *              Pass a narrower one, e.g. `payment:read` alone, to only read the payment.
     * @throws GopaySDKException [GopayErrorCodes.VALIDATION_INVALID_INPUT] for an empty
     *         [paymentId] or [paymentSecret], before anything is sent, as on iOS;
     *         [GopayErrorCodes.AUTH_PAYMENT_SESSION_ALREADY_EXISTS] when [paymentId] has a live
     *         session, checked before the token request;
     *         [GopayErrorCodes.AUTH_PAYMENT_SESSION_CLOSED] when [initialize] switched to another
     *         connection while this call waited for the token, which closed the session with
     *         the others of this instance; start it again on [getInstance].
     */
    suspend fun startPaymentSession(
        paymentId: String,
        paymentSecret: String,
        scope: String = PaymentSession.DEFAULT_SCOPE
    ): PaymentSession = reportErrors {
        requireStartInput(paymentId, paymentSecret)

        // An instance an initialize with another connection replaced starts nothing: no token
        // exchange, and the same error as a start it overtakes below.
        if (replaced) reportErrors(paymentId) { throw closedByInitialize(paymentId) }

        // A payment with a live session is refused before anything goes out: no token request,
        // nothing attached to the operational data, the session left as it is. The secret and
        // the network then cannot turn the refusal into another error. Two starts racing past
        // this point are still told apart when they register. A session that is closing does not
        // count: close() wipes it before it leaves the registry.
        if (sessions[paymentId]?.isClosed == false) throw sessionAlreadyExists(paymentId)

        val session = createSession(paymentId, paymentSecret, scope)
        register(session)
        telemetry?.navigate(paymentId)
        awaitInitSession(session)
        session
    }

    /**
     * Waits for the session's `init-session`, so a charge made after the start never overtakes
     * it; nothing to wait for when it was not sent. Its failure is not heard of here, and a
     * [PaymentSession.close] meanwhile ends the wait with the session closed. When the caller is
     * cancelled during the wait, the session is closed, which also cancels the request, and the
     * cancellation goes on: the caller never got the session, so none may stay registered.
     *
     * The session is registered while it waits, so [getPaymentSession] finds it and a charge made
     * through it is not held back: registering first is what keeps a duplicate start out.
     */
    private suspend fun awaitInitSession(session: PaymentSession) {
        val done = session.startInitSession() ?: return
        try {
            done.await()
            // An await on a Deferred completed already returns without looking at the caller's
            // cancellation, so a cancel that came as the request ended would go unnoticed.
            currentCoroutineContext().ensureActive()
        } catch (e: CancellationException) {
            session.close()
            throw e
        }
    }

    /** Refuses an empty [paymentId] or [paymentSecret] before anything is sent, as on iOS. */
    private fun requireStartInput(paymentId: String, paymentSecret: String) {
        if (paymentId.isBlank()) {
            throw GopaySDKException(
                code = GopayErrorCodes.VALIDATION_INVALID_INPUT,
                message = "paymentId must not be empty"
            )
        }
        if (paymentSecret.isBlank()) {
            throw GopaySDKException(
                code = GopayErrorCodes.VALIDATION_INVALID_INPUT,
                message = "paymentSecret must not be empty"
            )
        }
    }

    /**
     * Exchanges the payment credentials for a session, attached to the operational data for the
     * time it takes and after; detached again when it fails.
     */
    private suspend fun createSession(
        paymentId: String,
        paymentSecret: String,
        scope: String
    ): PaymentSession {
        // Attached before the token exchange, as in the browser SDK: the token call and the error
        // of a failed start then belong to the payment they were for.
        telemetry?.attach(paymentId)
        return try {
            // Reports a failed start under its payment. The exception then remembers it was
            // reported (a compare-and-set on it), so the outer reportErrors adds nothing.
            reportErrors(paymentId) {
                paymentSessionFactory.create(
                    paymentId = paymentId,
                    paymentSecret = paymentSecret,
                    scope = scope,
                    onClose = ::unregister
                )
            }
        } catch (e: Throwable) {
            telemetry?.detach(paymentId)
            throw e
        }
    }

    /** What closing a session does here: only the registered one leaves, a duplicate never started. */
    private fun unregister(session: PaymentSession) {
        if (sessions.remove(session.paymentId, session)) {
            telemetry?.leave(session.paymentId)
            telemetry?.detach(session.paymentId)
        }
    }

    /**
     * Registers [session] under its payment, or closes it and throws: when the payment has a
     * session already, or when an initialize with another connection replaced this instance
     * while the token was on its way.
     */
    private fun register(session: PaymentSession) {
        val paymentId = session.paymentId
        // One atomic step: concurrent callers either land here or in close() below if they raced
        // and lost. A session that is closing gives way: close() unregisters it only when it is
        // still the one registered.
        val registered = sessions.compute(paymentId) { _, current ->
            if (current == null || current.isClosed) session else current
        }
        if (registered !== session) {
            session.close()
            telemetry?.detach(paymentId)
            throw sessionAlreadyExists(paymentId)
        }
        // An initialize with another connection ran while the token was on its way and closed
        // the sessions it found: this one is closed as they were, and the start fails as a call
        // on them does, as on iOS. The flag is read after the session is registered, and
        // initialize sets it before it closes the sessions, so one of the two always closes it.
        // A session closed here was never navigated and takes no `leave` with it; one that
        // initialize closed first has sent its `leave` already.
        if (replaced) {
            if (sessions.remove(paymentId, session)) {
                session.close()
                telemetry?.detach(paymentId)
            }
            reportErrors(paymentId) { throw closedByInitialize(paymentId) }
        }
    }

    /** The error of a start for a payment that has a live session. */
    private fun sessionAlreadyExists(paymentId: String) = GopaySDKException(
        code = GopayErrorCodes.AUTH_PAYMENT_SESSION_ALREADY_EXISTS,
        message = "A PaymentSession for $paymentId already exists; close it before starting a new one."
    )

    /** The error of a start that an initialize with another connection overtook. */
    private fun closedByInitialize(paymentId: String) = GopaySDKException(
        code = GopayErrorCodes.AUTH_PAYMENT_SESSION_CLOSED,
        message = "PaymentSession for $paymentId is closed: initialize switched to another " +
            "connection while it started."
    )

    /**
     * Looks up an in-progress PaymentSession by `payment_id`. Returns null if none is registered
     * (never started, or already closed).
     */
    fun getPaymentSession(paymentId: String): PaymentSession? = sessions[paymentId]

    /**
     * Closes and unregisters every live PaymentSession, wiping in-memory secrets and tokens.
     * Intended for global teardown (e.g. user signs out of the host app).
     */
    fun closeAllPaymentSessions() {
        sessions.values.toList().forEach { it.close() }
    }

    /**
     * Encrypts card data into a JWE for server-side tokenization.
     *
     * The mobile SDK never calls `POST /cards/tokens` itself (that endpoint requires merchant
     * credentials). Instead, the merchant backend submits the returned JWE on the device's
     * behalf. Every call fetches the public key from `GET /cards/public-key` again, and the
     * JWE's `iat` and `exp` follow the gateway's clock, read from that response's `Date` header,
     * not the device's. Without a usable header the device clock is used, with a warning in
     * Logcat while [GopayConfig.debugLoggingEnabled] is on. Neither the key nor card data is persisted.
     *
     * @return JWE compact serialization (RFC 7516) ready to send to the merchant backend.
     * @throws GopaySDKException [GopayErrorCodes.VALIDATION_INVALID_INPUT] when [cardData] fails
     *         basic validation (PAN of 13 to 19 digits, month `01` to `12`, year of 2 to 4 digits,
     *         CVV of 3 or 4 digits, every one of them `0` to `9`), before anything is sent;
     *         [GopayErrorCodes.AUTH_SHAREABLE_KEY_MISSING] without `clientId`/`shareableKey`; a
     *         `NETWORK_*` code when the public key fetch fails;
     *         [GopayErrorCodes.INTERNAL_UNEXPECTED_ERROR] when the key or the encryption itself
     *         fails, with the original exception as the cause. The iOS SDK throws the same codes.
     */
    suspend fun encryptCardData(cardData: GopayCardData): String = reportErrors {
        validateCardData(cardData)
        cardEncryption.encrypt(cardData, config.clientId)
    }

    /**
     * Encrypts the card the [cz.gopay.sdk.ui.PaymentCardForm] on screen holds into a JWE for
     * server-side tokenization, the way the iOS `submitCardForm(formId:)` does. The PAN and CVV
     * never leave the SDK; only the JWE is returned.
     *
     * On success the form returns to its pristine state: the SDK's copy of the card is dropped
     * **and the visible fields are emptied**, so the user sees an empty card form and your own
     * UI should move on rather than wait for further input. A failed encryption leaves
     * everything as the user typed it, since nothing has been authorized yet. A later call
     * for the same form therefore fails with [GopayErrorCodes.VALIDATION_CARD_FORM_EMPTY], as
     * an empty form does, until a new card is typed.
     *
     * One submit runs per form at a time. While this call or [submitCardFormWithMetadata] runs
     * for a form, the form's fields take no edit, so the JWE is made from the card the user
     * sees. A second call for the same form in that time does not encrypt again: it waits for
     * the first and returns its JWE, or throws its error, which each call reports to
     * `errorCallback` itself. [clearCardFormData] during a submit empties the form at once; the
     * submit still finishes with the card it started with.
     *
     * Like [encryptCardData], every call fetches the public key afresh and dates the payload by
     * the gateway's clock. A call cancelled while the key is on its way ends with the
     * `CancellationException`, not reported through `errorCallback`, and the card stays in the
     * form. Forward the returned JWE promptly and use it for a single charge: the gateway
     * accepts each JWE only once and its payload expires 10 minutes after creation.
     *
     * In [cz.gopay.sdk.ui.PaymentCardFormValidationDisplay.ON_SUBMIT] the form shows its validation
     * errors from this call on, whether or not it passes. Safe to call from any thread: the
     * form is updated on the main thread.
     *
     * A card number the form does not accept fails validation here: one that is not 16 digits,
     * fails the Luhn check, or is of a brand other than Visa, Visa Electron, Mastercard and
     * Maestro. [encryptCardData] does not check the brand.
     *
     * @param formId the form to read, the `formId` it was composed with. When null, the most
     *        recently active form.
     * @return JWE compact serialization (RFC 7516) ready to send to the merchant backend.
     * @throws GopaySDKException [GopayErrorCodes.VALIDATION_CARD_FORM_EMPTY] when no form is on
     *         screen or every field of the form is empty,
     *         [GopayErrorCodes.VALIDATION_INVALID_INPUT] when what it holds fails validation;
     *         then whatever [encryptCardData] throws.
     *         [GopayErrorCodes.CONFIG_SDK_NOT_INITIALIZED] comes from [getInstance] before.
     */
    suspend fun submitCardForm(formId: String? = null): String = reportErrors {
        cz.gopay.sdk.ui.submitCardForm(formId) { encryptCardData(it) }
    }

    /**
     * [submitCardForm] that also returns what the gateway knows about the card: its scheme,
     * whether it is a corporate card and, where the gateway says so, its brand, debit or credit,
     * the issuer and the issuer's country. The same call on iOS,
     * `submitCardFormWithMetadata(formId:)`, and the browser SDK's `payload-with-metadata` flow.
     *
     * The form is validated, encrypted and emptied exactly as [submitCardForm] does it, and the
     * errors are the same. Beside the encryption the SDK sends the first eight digits of the
     * card number to `POST /cards/bin-lookup`, with the shareable key. The lookup never fails
     * the call and never reaches `errorCallback`: when the gateway knows nothing about the card,
     * the lookup fails or it takes longer than 3 seconds,
     * [EncryptedCardPayloadWithMetadata.cardMetadata] is null and the JWE is returned all the
     * same, with a warning in Logcat while [GopayConfig.debugLoggingEnabled] is on. The result
     * is returned once both the encryption and the lookup have ended; a failed encryption
     * cancels the lookup.
     *
     * A call cancelled before it returns ends the lookup too, with the `CancellationException`,
     * not reported through `errorCallback`, and the card stays in the form, also when the JWE
     * was already made.
     *
     * The metadata is for showing the card or picking a flow. Do not let a payment depend on it.
     *
     * The call can take up to 3 seconds longer than [submitCardForm]. Keep the form and the pay
     * button disabled until it returns.
     *
     * One submit runs per form at a time, as [submitCardForm] says. This call joining a running
     * [submitCardForm] gets its JWE and looks the metadata up itself, from the first eight digits
     * of the card the JWE was made from; joining a running call of its own kind, it gets the
     * same JWE and the same metadata.
     *
     * @param formId the form to read, the `formId` it was composed with. When null, the most
     *        recently active form.
     * @return the JWE, good for a single charge, and the card's metadata or null.
     * @throws GopaySDKException what [submitCardForm] throws, for the same reasons.
     */
    suspend fun submitCardFormWithMetadata(formId: String? = null): EncryptedCardPayloadWithMetadata =
        reportErrors {
            cz.gopay.sdk.ui.submitCardFormWithMetadata(
                formId,
                encrypt = { encryptCardData(it) },
                lookUp = { cardMetadataLookup.lookUp(it) }
            )
        }

    /**
     * Drops the SDK's copy of the card a [cz.gopay.sdk.ui.PaymentCardForm] holds and empties
     * its visible fields, for when the user abandons the checkout while the form is still on
     * screen. [submitCardForm] calls this itself after returning a JWE, and the form when it
     * leaves the screen. Safe to call from any thread: the form is updated on the main thread.
     * Mirrors the iOS `clearCardFormData`. The same call works before [initialize] too, as
     * `GopaySDK.clearCardFormData(formId)`.
     *
     * @param formId the form to clear; when null, every form.
     */
    fun clearCardFormData(formId: String? = null): Unit = CardFormStore.clear(formId)

    /**
     * Resolves the [GopayLocaleStrings] the payment card form uses for its labels.
     *
     * Resolution order: [preferred] (if given and known) -> the SDK-wide [GopayConfig.locale] ->
     * the device language -> Czech. Handy for reading the localized error / pay strings from host
     * code (e.g. to display inline validation messages).
     */
    fun currentLocaleStrings(preferred: String? = null): GopayLocaleStrings =
        GopayLocales.resolve(preferred)

    /** The same rules and messages as the iOS SDK's `validateCardData`. */
    private fun validateCardData(cardData: GopayCardData) {
        if (cardData.cardPan.isBlank()) throw invalidCard("Card PAN cannot be empty")
        if (cardData.cardPan.length !in 13..19) throw invalidCard("Card PAN must be 13-19 digits")
        // 0 to 9 only: Char.isDigit() would let the digits of other scripts through.
        if (!cardData.cardPan.all { it in '0'..'9' }) throw invalidCard("Card PAN must contain only digits")
        if (!cardData.expMonth.matches(Regex("^(0[1-9]|1[0-2])$"))) throw invalidCard("Expiration month must be 01-12")
        if (!cardData.expYear.matches(Regex("^[0-9]{2,4}$"))) throw invalidCard("Expiration year must be 2-4 digits")
        if (!cardData.cvv.matches(Regex("^[0-9]{3,4}$"))) throw invalidCard("CVV must be 3-4 digits")
    }

    private fun invalidCard(message: String) = GopaySDKException(
        code = GopayErrorCodes.VALIDATION_INVALID_INPUT,
        message = message
    )

    /**
     * Whether the device's wallet, Google Pay, can pay: the name shared with the iOS SDK, where
     * it asks Apple Pay. Call this before showing a Google Pay button.
     *
     * With [info], the readiness check uses the card networks and auth methods the gateway
     * allows for that payment, in the environment it names. Whether the user has a card saved
     * in Google Pay is not checked: the sheet lets them add one. Without [info], before a payment
     * exists, it asks for `PAN_ONLY` and `CRYPTOGRAM_3DS` with Visa and Mastercard, which is
     * what the gateway allows, in the environment [GopayConfig.environment] implies:
     * `PRODUCTION` for the production gateway, `TEST` otherwise. A `false` from Google Play
     * services is returned as such; the check never throws an SDK error.
     *
     * @param activity The current Activity (used to create a PaymentsClient).
     * @param info The [GooglePayInfoResponse] from [PaymentSession.getWalletInfo], or null.
     */
    @Deprecated(
        "Use GopaySDK.isWalletAvailable(info), which needs no Activity",
        ReplaceWith("GopaySDK.isWalletAvailable(info)")
    )
    suspend fun isWalletAvailable(activity: Activity, info: GooglePayInfoResponse? = null): Boolean =
        checkWalletReady(activity, config.environment, info, telemetry)

    /** The platform name of [isWalletAvailable], the same call. */
    @Deprecated(
        "Use isWalletAvailable(), the name shared with the iOS SDK",
        ReplaceWith("GopaySDK.isWalletAvailable(info)")
    )
    suspend fun isGooglePayAvailable(activity: Activity, info: GooglePayInfoResponse): Boolean =
        checkWalletReady(activity, config.environment, info, telemetry)

    companion object {
        @Volatile
        private var instance: GopaySDK? = null

        /**
         * The current version of the SDK, e.g. `"1.11.0"`.
         *
         * Sourced from the `sdk.version` Gradle property via `BuildConfig`, which the release
         * pipeline rewrites (`scripts/set-version.sh`). Mirrors `GopaySDK.version` on iOS so both
         * SDKs can report themselves the same way.
         */
        @JvmStatic
        val version: String get() = BuildConfig.VERSION_NAME

        /**
         * Fallback return URL for charge verification. [PaymentSession.handle3dsVerification]
         * watches for the `returnUrl` it is given: the address your backend created the payment
         * with as `callback.return_url`, which the app gets from its backend, not from the charge
         * response. Only without a usable one does it wait for this address instead, and then
         * your backend has to pass it as the payment's `callback.return_url`; the gateway
         * accepts only an absolute `http(s)` address there. The 3DS WebView intercepts a
         * navigation to the address it watches for, or to one that continues it with `/`, `?`,
         * `#` or `&`, and never loads it.
         * `GopaySDK.chargeReturnUrl` on iOS is the same address.
         */
        const val chargeReturnUrl: String = "https://gopay.com/sdk/charge-return"

        /** The 2.x name of [chargeReturnUrl]. */
        @Deprecated("Renamed to chargeReturnUrl, the name the iOS SDK uses", ReplaceWith("chargeReturnUrl"))
        const val CHARGE_RETURN_URL: String = chargeReturnUrl

        /**
         * Initialize the SDK with the given configuration and the app's [context]. Must be
         * called before any other SDK operation; call it in `Application.onCreate`.
         *
         * The SDK keeps the application Context of [context], never [context] itself, and from
         * here on follows the screen in front on its own, so the calls that open the 3DS
         * challenge or the Google Pay sheet need no Activity: they open from the Activity that
         * is resumed, held by a weak reference. Credentials still live in memory only, inside
         * [GopayConfig] and the per-payment [PaymentSession] instances.
         *
         * Called later than `Application.onCreate`, with a screen already up, the SDK learns
         * that screen only at its next `onResume`, unless [context] is that very Activity: one
         * that is resumed is used at once, and one that calls this from its own `onResume` as
         * soon as that `onResume` has returned. A debug build says in Logcat when the screen in
         * front was missed.
         *
         * Calling it again, as React Native does on every reload, is safe. With the same
         * connection (the environment, including the base URL of a development one, `clientId`,
         * `shareableKey`, `requestTimeoutMs` and `debugLoggingEnabled`) the SDK keeps its instance
         * and its open payment sessions and sends no second `init` event; only the new
         * `errorCallback`, `locale`, `customLocales` and [context] take effect, for the sessions
         * started before too. The new `customLocales` replace those of the `initialize` before,
         * whatever the connection: a code the new config leaves out is removed. With a
         * different connection the SDK switches and closes every open payment session, as
         * [closeAllPaymentSessions] does: a call on such a session fails with
         * [GopayErrorCodes.AUTH_PAYMENT_SESSION_CLOSED], as after
         * [PaymentSession.close], and [startPaymentSession] for the same payment starts a new
         * one. An `initialize` that fails changes nothing.
         *
         * @param context any Context of the app; an Activity is fine, only its application
         *        Context is kept.
         * @throws GopaySDKException [GopayErrorCodes.CONFIG_INVALID_BASE_URL] for a base URL the
         *         HTTP client refuses, reported once to [GopayConfig.errorCallback] of [config];
         *         the SDK then stays as an earlier `initialize` left it, callback included.
         */
        @JvmStatic
        fun initialize(context: Context, config: GopayConfig) {
            install(config, context)
        }

        /**
         * Initializes the SDK without a Context, as 2.x did. Every call then has to name its
         * Activity: one that needs the Context and names none fails with
         * [GopayErrorCodes.CONFIG_MISSING_CONTEXT].
         *
         * Called again, it keeps or closes the open payment sessions as `initialize(context,
         * config)` does.
         */
        @Deprecated(
            "Pass the Context, so the SDK can follow the screen in front itself",
            ReplaceWith("GopaySDK.initialize(context, config)")
        )
        @JvmStatic
        fun initialize(config: GopayConfig) {
            install(config, context = null)
        }

        /** One [install] at a time, so two of them cannot both keep or both replace an instance. */
        private val installLock = Any()

        private fun install(config: GopayConfig, context: Context?) = synchronized(installLock) {
            val earlier = instance
            if (earlier != null && sameConnection(earlier.config, config)) {
                // Same gateway, keys and network client: the instance, its sessions and its
                // operational data stay, and no second `init` goes out. What may change while
                // the app runs, the callback, the locales and the Context, is taken over.
                earlier.config = config
                applyRuntimeSettings(config, context)
                return@synchronized
            }
            // Built first, so a config the SDK cannot use changes nothing: the instance, its
            // sessions, the callback and the locales of an earlier initialize all stay.
            val sdk = try {
                GopaySDK(config)
            } catch (e: GopaySDKException) {
                ErrorReporter.reportTo(config.errorCallback, e)
                throw e
            }
            // The new state is out first, so a start the closing below overtakes reports to the
            // new callback, and getInstance() already answers with the new instance.
            applyRuntimeSettings(config, context)
            instance = sdk
            Telemetry.current = sdk.telemetry
            // Another connection: the sessions of the earlier instance would go on against the
            // old gateway and keys, so they are closed and their secrets wiped. Each session
            // sends its `leave` through the operational data of the instance that started it.
            if (earlier != null) {
                earlier.replaced = true
                earlier.closeAllPaymentSessions()
            }
            sdk.telemetry?.init()
        }

        /** What every [install] takes from [config] and [context], whatever the connection. */
        private fun applyRuntimeSettings(config: GopayConfig, context: Context?) {
            ErrorReporter.setErrorCallback(config.errorCallback)
            GopayLocales.replaceConfigured(config.customLocales)
            GopayLocales.setDefaultLocale(config.locale)
            // The Context of the latest initialize is the one that counts, like its config.
            if (context != null) ForegroundScreen.install(context) else ForegroundScreen.uninstall()
            // Before the first event, so `init` already carries the app's package name.
            Telemetry.noteOrigin(context)
        }

        /**
         * Whether [a] and [b] reach the gateway the same way: the environment, a development
         * one by its base URL, the keys (a missing, empty or blank one alike), the request
         * timeout and the debug log, all of which
         * the network client of an instance is built with. Not the callback, the locales or
         * anything else that may change while the app runs. Nothing of either is logged.
         */
        private fun sameConnection(a: GopayConfig, b: GopayConfig): Boolean =
            sameEnvironment(a.environment, b.environment) &&
                sameKey(a.clientId, b.clientId) &&
                sameKey(a.shareableKey, b.shareableKey) &&
                a.requestTimeoutMs == b.requestTimeoutMs &&
                a.debugLoggingEnabled == b.debugLoggingEnabled

        /** A key that is missing, empty or blank is one and the same: none. */
        private fun sameKey(a: String?, b: String?): Boolean =
            (a?.takeUnless { it.isBlank() }) == (b?.takeUnless { it.isBlank() })

        private fun sameEnvironment(a: GopayEnvironment, b: GopayEnvironment): Boolean = a === b ||
            (a is GopayEnvironment.DEVELOPMENT && b is GopayEnvironment.DEVELOPMENT && a.baseUrl == b.baseUrl)

        /**
         * Get the singleton instance of the SDK.
         *
         * @throws GopaySDKException [GopayErrorCodes.CONFIG_SDK_NOT_INITIALIZED] if SDK hasn't
         *         been initialized. Thrown before `initialize`, when no callback is installed
         *         yet, so it is never reported through `errorCallback`.
         */
        @JvmStatic
        fun getInstance(): GopaySDK = instance ?: throw GopaySDKException(
            code = GopayErrorCodes.CONFIG_SDK_NOT_INITIALIZED,
            message = "GopaySDK has not been initialized. Call GopaySDK.initialize(context, config) first."
        )

        /** Check if the SDK has been initialized. */
        @JvmStatic
        fun isInitialized(): Boolean = instance != null

        /**
         * [GopaySDK.clearCardFormData] without an instance: works at any time, before
         * [initialize] too, as it does on iOS. The card form keeps its copy apart from the
         * instance, so there is nothing to initialize for it. Never throws.
         *
         * Not `@JvmStatic`, which would clash with the instance call of the same name; from Java
         * it is `GopaySDK.Companion.clearCardFormData(formId)`.
         *
         * @param formId the form to clear; when null, every form.
         */
        fun clearCardFormData(formId: String? = null): Unit = CardFormStore.clear(formId)

        /**
         * Whether the device's wallet, Google Pay, can pay: the name and the shape shared with
         * the iOS SDK, where it asks Apple Pay. A static call that takes no Activity, Context or
         * environment: it uses the Context and the environment the SDK was initialized with.
         * Call it before showing a Google Pay button.
         *
         * With [info], the readiness check uses the card networks and auth methods the gateway
         * allows for that payment, in the environment it names. Whether the user has a card
         * saved in Google Pay is not checked: the sheet lets them add one. Without [info],
         * before a payment exists, it asks for `PAN_ONLY` and `CRYPTOGRAM_3DS` with Visa and
         * Mastercard, which is what the gateway allows, in the environment
         * [GopayConfig.environment] implies: `PRODUCTION` for the production gateway, `TEST`
         * otherwise. A `false` from Google Play services is returned as such.
         *
         * The call never throws, on either platform. Where the SDK cannot tell, before
         * `initialize` or after the deprecated `initialize(config)`, which leaves it without a
         * Context, the answer is `false`, with a warning in the debug log saying which it was.
         *
         * @param info The [GooglePayInfoResponse] from [PaymentSession.getWalletInfo], or null.
         */
        @JvmStatic
        suspend fun isWalletAvailable(info: GooglePayInfoResponse? = null): Boolean {
            val sdk = instance ?: return walletUnknown(
                "the SDK is not initialized; call GopaySDK.initialize(context, config) first"
            )
            val context = ForegroundScreen.appContext ?: return walletUnknown(
                "the SDK was initialized without a Context; call GopaySDK.initialize(context, config)"
            )
            return try {
                checkWalletReady(context, sdk.config.environment, info, sdk.telemetry)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                walletUnknown("Google Play services could not be asked: ${e.message}")
            }
        }

        /** The answer of [isWalletAvailable] where it cannot tell, with the reason in the debug log. */
        private fun walletUnknown(reason: String): Boolean {
            SdkLog.w("GopaySDK.isWalletAvailable() answers false: $reason.")
            return false
        }

        /**
         * The check of [isWalletAvailable] with a [Context] and an environment of the caller's
         * own, the static form of 2.5.
         *
         * @param context Any Context, used to create a PaymentsClient.
         * @param environment The environment the app pays in, [GopayConfig.environment].
         * @param info The [GooglePayInfoResponse] from [PaymentSession.getWalletInfo], or null.
         */
        @Deprecated(
            "Use GopaySDK.isWalletAvailable(info) after GopaySDK.initialize(context, config)",
            ReplaceWith("GopaySDK.isWalletAvailable(info)")
        )
        @JvmStatic
        suspend fun isWalletAvailable(
            context: Context,
            environment: GopayEnvironment,
            info: GooglePayInfoResponse? = null
        ): Boolean = checkWalletReady(context, environment, info, Telemetry.current)

        /** The readiness check behind both `isWalletAvailable`, reported to [telemetry]. */
        private suspend fun checkWalletReady(
            context: Context,
            environment: GopayEnvironment,
            info: GooglePayInfoResponse?,
            telemetry: GwLoggerTelemetry?
        ): Boolean {
            Telemetry.noteOrigin(context)
            val startedAt = telemetry?.now()
            val client = Wallet.getPaymentsClient(
                context,
                Wallet.WalletOptions.Builder()
                    .setEnvironment(GooglePayHelper.walletEnvironment(info, environment))
                    .build()
            )
            val requestJson = GooglePayHelper.isReadyToPayRequestJson(info)
            return suspendCoroutine { cont ->
                client.isReadyToPay(IsReadyToPayRequest.fromJson(requestJson))
                    .addOnCompleteListener { task ->
                        val available = task.isSuccessful && task.result == true
                        telemetry?.walletAvailability(
                            GwLoggerTelemetry.Method.GOOGLE_PAY,
                            caller = "isWalletAvailable",
                            checkSucceeded = task.isSuccessful,
                            // Read only after a successful check: a failed task throws on result.
                            ready = available,
                            startedAt = startedAt
                        )
                        cont.resume(available)
                    }
            }
        }
    }
}
