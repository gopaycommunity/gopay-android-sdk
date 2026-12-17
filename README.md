# GoPay Android SDK

[![Maven Central](https://img.shields.io/maven-central/v/cz.gopay/sdk)](https://central.sonatype.com/artifact/cz.gopay/sdk)
[![semantic-release: angular](https://img.shields.io/badge/semantic--release-angular-e10079)](https://github.com/semantic-release/semantic-release)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

Android SDK for charging GoPay payments from a mobile app, for the GoPay Payments 4.0 API:
[API documentation](https://api-docs.gopay.com/en/api),
[OpenAPI specification](https://api-docs.gopay.com/spec/en/payments.yaml),
[`cz.gopay:sdk` on Maven Central](https://central.sonatype.com/artifact/cz.gopay/sdk).

## Overview

The SDK runs on the **device**, so it never holds merchant credentials. There are two auth
schemes the SDK is allowed to use:

- **`payment_credentials`** — issued per payment. Your merchant backend creates the payment via
  `POST /eshops/{goid}/payments` (with merchant credentials) and returns `payment_id` +
  `payment_secret` to the app. The SDK exchanges those at `POST /oauth2/token` with
  `grant_type=payment_credentials` to obtain a payment-scoped JWT. Every charge/status/Google
  Pay/QR/3DS call goes through this JWT.
- **`shareable_key`** — long-lived `client_id:shareable_key` basic auth for the public
  resource endpoints: `GET /cards/public-key` (used for JWE card encryption) and
  `GET /cards/browser-data` (the `ip` every charge needs). Safe to
  embed in the app — it can't charge anything on its own.

Card tokenization (`POST /cards/tokens`) requires merchant credentials and **runs on your
backend**, not on the device. The SDK encrypts card data into a JWE and gives it to you to
forward; the backend submits the JWE and gets back the card token.

```
┌────────┐  payment_id + payment_secret  ┌────────┐  payment_credentials JWT  ┌────────┐
│ Mobile │ ◄──────────────────────────── │ Merch. │ ◄──────────────────────── │ GoPay  │
│  app   │                               │ backend│                           │  API   │
└────────┘ ────────────────────────────► └────────┘ ────────────────────────► └────────┘
   │      charge / status / GP / 3DS via payment_credentials JWT (direct)         ▲
   └──────────────────────────────────────────────────────────────────────────────┘

When the checkout opens:  your backend creates the payment  →  startPaymentSession(paymentId, paymentSecret)
When the customer pays:   chargeWith…(…)  →  awaitChargeState()
```

Create the payment and start its session when the checkout opens, not when the customer taps Pay.
The SDK then has the payment ready before the customer pays, for a card and for a wallet button
alike. The hosted gateway on the web works the same way.

- Per-payment `PaymentSession` with eager auth, single-flight Mutex re-auth on 401, and one
  bounded retry. Multiple sessions can run concurrently — credentials never leak between them.
- In-memory only — no `SharedPreferences`, no encrypted token storage, no `ContentProvider`
  auto-init. `payment_secret` and JWT live for the lifetime of the session and are wiped on
  `close()`.
- Managed Google Pay and 3DS flows directly on the session.
- The result read for you: `awaitChargeState` waits for the charge, `getPaymentOutcome()` says in
  one read whether the payment was paid, declined, not charged or is still undecided.
- JWE card encryption using the merchant public key, fetched for every encryption and stamped
  with the gateway's time.
- Compose `PaymentCardForm` composable that holds the card under a `formId`, which
  `GopaySDK.submitCardForm(formId)` turns into a JWE, with inline validation in three modes.
- Card metadata with the JWE: `submitCardFormWithMetadata(formId)` also returns the card's scheme,
  brand, debit or credit, issuer and issuer country.
- Localized form labels in 20 languages (device language, falling back to Czech), with per-form
  overrides and custom locale registration.
- **One API with the iOS SDK.** Since 3.0 the two SDKs have the same names, the same shape of
  data and the same behaviour (see [What changed in 3.0](#what-changed-in-30) and
  [Shared API](#shared-api-with-ios)).
- `PaymentSessionApi`, an interface the session implements, so your tests can
  [replace the session](#replacing-the-session-in-tests).

## Requirements

Your app:

- `minSdk` 24 or higher.
- `compileSdk` 35 or higher: the AndroidX libraries the SDK builds on require it.
- Any `targetSdk`. From 35 on, Android 15 and later draw every activity edge to edge, the SDK's
  3DS screen included, which keeps itself clear of the system bars and the keyboard. Checked with
  an app targeting 35 on Android 16.
- Kotlin with coroutines, since the session API is `suspend` functions, and Jetpack Compose for
  `PaymentCardForm`.

Building this repository needs JDK 17+ (Gradle 8.7 / AGP 8.6; JDK 21 verified) and Android SDK
Platform 35. `local.properties` is gitignored, so a fresh clone has no Android SDK location and
every Gradle command fails with `SDK location not found`. Android Studio writes it on first open;
from the CLI:

```bash
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties
```

To run the bundled demo app see [`app/README.md`](app/README.md).

## Installation

The SDK is published to Maven Central as `cz.gopay:sdk`:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("cz.gopay:sdk:3.2.0")
}
```

The badge at the top of this README shows the latest version on
[Maven Central](https://central.sonatype.com/artifact/cz.gopay/sdk).

To publish a build of your own to a local Maven repository, see
[`sdk/docs/PUBLISHING.md`](sdk/docs/PUBLISHING.md#publishing-locally).

### Demo app

By default the demo app in [`app/`](app/) builds against the SDK module next to it
(`implementation(project(":sdk"))`), so it always runs the SDK code in the same checkout. Development
and CI build it that way. To build it against the released `cz.gopay:sdk` from Maven Central
instead, the way an integration following this section does, pass `-Pgopay.sdk.source=released`
or put `gopay.sdk.source=released` in `local.properties`:

```bash
./gradlew :app:installDebug -Pgopay.sdk.source=released
```

The version is `sdk.version` from `sdk/gradle.properties`, the version this repo last released.
Between releases the demo may already use API that version lacks, and the `released` build then
fails to compile.

To try an unreleased build the same way, publish it to the local repository `sdk/build/repo` with
`publishToLocalRepo`, not `publishToMavenLocal` (the demo does not read `~/.m2`), under a version
that is not on Maven Central (the remote repositories are searched before the local one), and pass
that version to both commands:

```bash
./gradlew :sdk:publishToLocalRepo -Psdk.version=dev
./gradlew :app:installDebug -Pgopay.sdk.source=released -Psdk.version=dev
```

## Your backend

The SDK charges a payment your server has created and settles nothing on its own. Your server does
the steps below, as the GoPay guide describes them
([Security and credentials](https://api-docs.gopay.com/en/docs/01-security.md),
[Payment states and lifecycle](https://api-docs.gopay.com/en/docs/02-payment-lifecycle.md),
[Saved cards](https://api-docs.gopay.com/en/docs/05-saved-cards.md),
[Events and webhooks](https://api-docs.gopay.com/en/docs/12-events-and-webhooks.md)). It talks to
the same gateway as the app: the sandbox at `https://gw.sandbox.gopay.com/gp-gw/api/4.0/`,
production at `https://gate.gopay.com/gp-gw/api/4.0/` (see [Environments](#environments)). A payment
exists only on the gateway it was created on.

1. **Get a merchant access token** with `POST /oauth2/token`, `grant_type=client_credentials`, your
   merchant `client_id` and `client_secret` as basic auth and the scopes you need: `payment:write`
   and `payment:read`, plus `card:write` to save cards. The token is a JWT, currently valid for 15
   minutes. The response gives its lifetime in seconds as `expires_in`, and the JWT carries the
   expiry as its `exp` claim, which the GoPay guide recommends reading to schedule the refresh. The
   client secret stays on your server; the app never sees it.
2. **Create the payment** with `POST /eshops/{goid}/payments`, under that token with the
   `payment:write` scope. The body needs `amount`, `currency`, `order_number`, `customer` and
   `callback`. `amount` is an integer in the currency's minor unit: 100.00 CZK is `10000`.
3. **Set `callback.return_url`.** It is required: according to the GoPay guide an absolute `http` or
   `https` URL with a host, at most 512 characters, without a fragment (`#…`). In our checks
   production refused a `return_url` that is not HTTPS with a 403 when the payment was created,
   while the sandbox accepted it. The GoPay
   [overview](https://api-docs.gopay.com/en/docs/00-overview.md) asks for a site on a hostname over
   HTTPS in development and production alike, and for an HTTPS `notification_url`. The 3DS screen
   closes when the challenge comes back to `return_url` (see [3DS verification](#3ds-verification)),
   so the URL does not have to serve anything to the app. A merchant without a website creates the
   payment with `https://gopay.com/sdk/charge-return`, which the SDK exposes as
   `GopaySDK.chargeReturnUrl`: the SDK closes its screen on it and never loads it.
   `callback.notification_url` is optional and gets a simpler notification of its own, a `GET` with
   the payment `id`; without it, that notification goes to the notification URL set up for your
   eshop, if there is one.
4. **Give the app `id`, `payment_secret` and the `callback.return_url`** you created the payment
   with, over your own authenticated HTTPS channel, nothing else; `id` is the payment id the SDK
   calls `paymentId`. The app passes the first two to `startPaymentSession` and the return URL to
   `awaitChargeState` or `handle3dsVerification`. The gateway no longer sends `return_url` with
   the charge, so the app gets it only from you. According to the GoPay guide, `payment_secret`
   must not be stored, logged or put in a URL. It does not expire; an operation the payment's
   state no longer allows, such as charging a paid payment, is refused, mostly with a 409.
5. **Settle the payment on the server.** What the app reports is not proof of payment. GoPay
   delivers `payments.*` events (`payments.paid`, `payments.canceled`, `payments.timeouted`) as
   webhooks: a signed `POST` to the notification endpoint it sets up for your eshop through
   `integration@gopay.com`, not to `notification_url`. It sends as webhooks only the event types set
   up for your eshop, which you name in the same request
   ([Events and webhooks](https://api-docs.gopay.com/en/docs/12-events-and-webhooks.md)).
   Acknowledge with any `2xx`, verify the `X-GoPay-Signature` header as GoPay recommends, skip an
   event whose `id` you have already processed, and read the payment with `GET /payments/{id}`: an
   event carries only identifiers. The GoPay guide treats the webhook as the authoritative signal. A
   payment nobody charges times out, after one hour by default.
6. **Save a card, if you need to,** by exchanging the JWE from the card form for a permanent token
   with `POST /cards/tokens` (merchant scope `card:write`). Tokenization is off until GoPay enables
   it for you through `integration@gopay.com`. A JWE is single-use: it pays one charge or makes one
   token, not both. A Google Pay payload cannot be tokenized.

The demo app does steps 1 to 4 and 6 in the app itself, in
[`MerchantBackendSimulator.kt`](app/src/main/java/com/gopay/example/MerchantBackendSimulator.kt),
so it runs without a server; it is a working example of the requests, and in a real integration
they belong on your server.

The app can read the outcome too, with `getPaymentOutcome()` (see
[Reading the result](#reading-the-result)): after it comes back to the foreground during a
payment, or after a charge call ended with a network error. That is for the screen the user sees;
what your server learns from the webhook and `GET /payments/{id}` settles the order.

One payment is paid one way: in the app with the SDK, or on GoPay's hosted gateway, the address in
the payment's `gw_url` (`gatewayUrl` in `PaymentDetails`). GoPay does not support both on the same
payment at once. Do not charge from the SDK a payment the customer has opened on the hosted
gateway, and do not send them there with a payment the SDK is charging: the charge can fail, and
its state may not be there to read. To offer the other way, create a new payment.

## Quick start

### 1. Keys

`clientId` and `shareableKey` come from GoPay. They are safe to ship in the app, but keep them out
of version control, for example as Gradle properties in `~/.gradle/gradle.properties` or a CI
secret, and hand them to the code through `BuildConfig`:

```kotlin
// app/build.gradle.kts
android {
    buildFeatures { buildConfig = true }
    defaultConfig {
        buildConfigField("String", "GOPAY_CLIENT_ID",
            "\"${providers.gradleProperty("gopay.clientId").getOrElse("")}\"")
        buildConfigField("String", "GOPAY_SHAREABLE_KEY",
            "\"${providers.gradleProperty("gopay.shareableKey").getOrElse("")}\"")
    }
}
```

### 2. Initialize

```kotlin
import android.app.Application
import cz.gopay.sdk.GopaySDK
import cz.gopay.sdk.config.GopayEnvironment
import cz.gopay.sdk.config.GopayConfig

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        GopaySDK.initialize(
            this,                                         // the Context; only the application's is kept
            GopayConfig(
                environment = GopayEnvironment.SANDBOX,        // or PRODUCTION / DEVELOPMENT
                clientId = BuildConfig.GOPAY_CLIENT_ID,   // for shareable-key endpoints
                shareableKey = BuildConfig.GOPAY_SHAREABLE_KEY,
                debugLoggingEnabled = BuildConfig.DEBUG
            )
        )
    }
}
```

`clientId` and `shareableKey` are needed to charge: every charge first fetches the browser data
under the shareable key (see below). They are also what `encryptCardData()` and
`PaymentCardForm` use. Without them a charge fails with
`AUTH_SHAREABLE_KEY_MISSING` before anything is sent.

A request to the gateway waits 30 seconds for the next data before it fails with
`NETWORK_TIMEOUT` (`NETWORK_001`); pass `requestTimeoutMs`, in milliseconds, to change that. The
iOS SDK waits the same 30 seconds by default since 3.2.

**No Activity on every call.** With the Context from `initialize`, the SDK follows the screen in
front itself: it opens the 3DS challenge and the Google Pay sheet from the Activity that is
resumed, held by a weak reference, and reads the device's browser data without one. A call may
still name the Activity to open from, as `presenting` does on iOS, and the calls written
against 2.x with the Activity first keep working. See
[The screen the SDK opens from](#the-screen-the-sdk-opens-from).

Call `initialize` in `Application.onCreate`. Called later, with a screen already up, the SDK
learns that screen only at its next `onResume`, and a call that opens a challenge waits until
then; a debug build says so in Logcat. If you have to initialize late, pass the Activity as the
`context`: one that is resumed is used at once, one that calls `initialize` from its own
`onResume` as soon as that returns, and still only the application Context is kept.
`initialize(config)` without a Context is deprecated; after it every call has to name its
Activity, and one that does not fails with `CONFIG_MISSING_CONTEXT` (`CONFIG_004`).

**Calling `initialize` again is safe.** React Native does it on every reload. With the same
connection (the environment, including the base URL of a development one, `clientId`,
`shareableKey`, the request timeout and `debugLoggingEnabled`) the SDK keeps its open payment
sessions and sends no second `init` event; only the new `errorCallback`, `locale` and
`customLocales` take effect (the new `customLocales` replace the old ones), and the new Context, for the sessions started before too. With a
different connection the SDK switches and closes every open payment session, as
`closeAllPaymentSessions` does; a call on such a session fails with `AUTH_PAYMENT_SESSION_CLOSED`,
as after `close()`, and `startPaymentSession` for the same payment starts a new one. An `initialize`
that fails changes nothing.

### 3. Show the card form and charge

The first card payment needs the keys above and a payment your backend creates when the checkout
opens; [Your backend](#your-backend) says what it does and what it hands the app. Cards to try are in
[Testing on the sandbox](#testing-on-the-sandbox). `startPaymentSession` opens the payment's
session when the checkout appears. When the customer taps Pay, `submitCardForm` encrypts the card
`PaymentCardForm` collected into a JWE, `chargeWithEncryptedCard` sends the charge and
`awaitChargeState` waits for the result, running the 3DS challenge when the bank asks for one.

Every session call is a `suspend` function. Run them in a scope that outlives a rotation, such as a
ViewModel's `viewModelScope`; [Rotation and process death](#rotation-and-process-death) says why.

```kotlin
import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cz.gopay.sdk.GopaySDK
import cz.gopay.sdk.exception.GopayErrorCodes
import cz.gopay.sdk.exception.GopaySDKException
import cz.gopay.sdk.session.AwaitChargeOptions
import cz.gopay.sdk.session.PaymentSession
import cz.gopay.sdk.ui.PaymentCardFormValidationDisplay
import cz.gopay.sdk.ui.PaymentCardForm
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

const val CARD_FORM_ID = "checkout-card"

@Composable
fun CheckoutScreen(viewModel: CheckoutViewModel, onPay: () -> Unit) {
    val status by viewModel.status.collectAsState()
    val ready by viewModel.ready.collectAsState()
    // imePadding keeps the fields and the Pay button above the keyboard; see The card form.
    Column(Modifier.imePadding()) {
        PaymentCardForm(
            formId = CARD_FORM_ID,
            validation = PaymentCardFormValidationDisplay.LIVE   // localized errors as the user types
        )
        // The card can be typed while the session opens; only the button waits for it.
        Button(onClick = onPay, enabled = ready) { Text("Pay") }
        Text(status)
    }
}

class CheckoutViewModel : ViewModel() {
    // What the checkout tells the user.
    val status = MutableStateFlow("")

    // True while there is an open session and no payment under way: the Pay button follows it.
    val ready = MutableStateFlow(false)

    private var session: PaymentSession? = null
    private var opening = false

    // Call when the checkout opens, and again with a new payment after a declined one.
    // paymentId and paymentSecret come from YOUR backend, which creates the payment at that
    // moment. The session starts with the checkout, not with the Pay button, and once: the
    // ViewModel outlives a rotation, so a recreated screen that calls this again starts nothing.
    fun open(paymentId: String, paymentSecret: String) {
        if (session != null || opening) return
        opening = true
        viewModelScope.launch {
            try {
                session = GopaySDK.getInstance().startPaymentSession(paymentId, paymentSecret)
                ready.value = true
            } catch (e: GopaySDKException) {
                Log.w("Checkout", "The payment session did not start", e)   // the code is for you
                status.value = "The payment could not start, try again"
            } finally {
                opening = false
            }
        }
    }

    // Call when the customer taps Pay. returnUrl is the payment's callback.return_url, which
    // your backend hands the app with the payment.
    fun pay(returnUrl: String) {
        val session = session ?: return
        // Taken before anything is sent: a second tap finds it false and sends nothing.
        if (!ready.value) return
        ready.value = false
        viewModelScope.launch {
            var charged = false
            try {
                // The card the form holds, encrypted into a JWE; the form empties itself.
                val jwe = try {
                    GopaySDK.getInstance().submitCardForm(CARD_FORM_ID)
                } catch (e: GopaySDKException) {
                    // An empty form is VALIDATION_CARD_FORM_EMPTY, an invalid one
                    // VALIDATION_INVALID_INPUT. Anything else, such as the key not being
                    // fetched, leaves the card in the form for another tap.
                    Log.w("Checkout", "The card was not encrypted", e)
                    status.value = when (e.code) {
                        GopayErrorCodes.VALIDATION_CARD_FORM_EMPTY -> "Enter your card"
                        GopayErrorCodes.VALIDATION_INVALID_INPUT -> "Check the card details"
                        else -> "Could not reach GoPay, try again"
                    }
                    return@launch
                }
                session.chargeWithEncryptedCard(jwe)
                charged = true
                // Polls the charge once a second and runs the 3DS challenge itself, on the
                // screen in front, until the charge is SUCCEEDED.
                session.awaitChargeState(AwaitChargeOptions(returnUrl = returnUrl))
                status.value = "Paid"
                endPayment()
            } catch (e: GopaySDKException) {
                Log.w("Checkout", "The payment did not complete", e)   // the code is for you
                // The charge ended FAILED, so this payment is over: close its session, ask your
                // backend for a new payment and call open() with it.
                if (e.code == GopayErrorCodes.PAYMENT_DECLINED) endPayment()
                status.value = when {
                    // e.chargeState carries the charge, with failReason when the gateway sends one.
                    e.code == GopayErrorCodes.PAYMENT_DECLINED -> "Payment declined"
                    // Still undecided after 30 s, or the user closed the 3DS screen: the charge
                    // was sent, so read its state again or ask your backend before offering a
                    // new payment (see Reading the result).
                    e.code == GopayErrorCodes.PAYMENT_TIMEOUT ||
                        e.code == GopayErrorCodes.PAYMENT_CANCELLED ->
                        "The payment is being processed"
                    // A NETWORK_* after the charge went out, or one without a 4xx answer, leaves
                    // the result unknown: see After a network error before offering to pay again.
                    e.code.startsWith("NETWORK_") &&
                        (charged || (e.httpStatus ?: 500) >= 500) ->
                        "The payment result is not known yet"
                    else -> "The payment failed"
                }
            } finally {
                // Pay again only while the payment can still be paid.
                ready.value = this@CheckoutViewModel.session != null
            }
        }
    }

    // The payment was paid or declined: its session is done with.
    private fun endPayment() {
        session?.close()   // wipes the secret + JWT from memory
        session = null
    }

    // The checkout is left for good.
    override fun onCleared() = endPayment()
}
```

That is the whole of a card payment in the app. Your backend creates the payment and settles it;
what the app reports is not proof of payment (see [Your backend](#your-backend)). The session
starts when the checkout opens, so the SDK has the payment ready before the customer pays, and a
session that cannot start leaves the card in the form. A wallet button and a saved card charge the
same session. A payment is paid once: after a declined charge, ask your backend for a new payment
and start its session right away. `PaymentCardForm` also works without a payment and a session;
that is for encrypting a card to tokenize and save it (see [Card form → JWE](#card-form--jwe)).

Prefer `chargeWithCardToken` / `chargeWithEncryptedCard` / `chargeWithWallet` over the raw
`charge(ChargePaymentRequest)`: the spec requires `browser_data` on every card charge, and the
wrappers fill it in from the device (locale, screen metrics, timezone, user agent). Drop to
`charge(...)` only when you have collected more accurate browser data yourself. The card helpers
have the shape the iOS SDK has: `chargeWithCardToken(cardToken, browserData?,
challengePreference?)` and `chargeWithEncryptedCard(payload, browserData?, challengePreference?)`,
with the browser data optional on both platforms.

#### Charging a saved card token instead

When your backend has saved the card as a token (`POST /cards/tokens`, step 6 under
[Your backend](#your-backend)), the same session charges the token in place of the JWE, and
everything after the charge stays as above:

```kotlin
session.chargeWithCardToken(cardToken)
```

Card tokenization is off until GoPay enables it for you through `integration@gopay.com`. The card
form path above needs no such step.

### Browser data / User-Agent

`BrowserData.deviceDefault()` is the public extension those wrappers call. Call it
yourself when you want to see or adjust what goes out:

```kotlin
import cz.gopay.sdk.model.BrowserData
import cz.gopay.sdk.model.ChargePaymentRequest
import cz.gopay.sdk.model.deviceDefault

val browserData = BrowserData.deviceDefault()
session.charge(ChargePaymentRequest.cardToken(cardToken, browserData = browserData))
```

It reads the language and screen metrics off the screen in front, or off the application Context
when there is none (or off the Activity you pass, `deviceDefault(activity)`), the timezone off the
device clock as minutes west of UTC, and `user_agent` from `WebSettings.getDefaultUserAgent` — the same
WebView that renders the 3DS challenge, so the value the issuer weighs in the AReq matches the
browser it will actually see. On a device with the WebView package disabled the lookup fails and a
synthesized User-Agent of the same shape stands in, with a warning in Logcat. `color_depth` is
always 24, the value every mobile browser reports. Construct `BrowserData` directly if you have
collected more accurate values. The iOS SDK exposes the same `BrowserData.deviceDefault()`.

The gateway also requires `ip`, and the device cannot know its own public address, so every
`charge(...)` on a session first calls `GET /cards/browser-data` under the shareable key, the same
authorization as the public encryption key, and fills in `ip` and `accept_header` from the
answer; `javascript_enabled` is sent as `true`, because the challenge runs in a WebView with
JavaScript on. The request carries the WebView's User-Agent from `BrowserData`, so the issuer
sees the same value in the AReq and in the challenge. A `BrowserData` you built without `user_agent` gets a synthesized
WebView-shaped one instead, on the request and in the charge, with a warning in Logcat: the
session does not read the WebView's own for a `BrowserData` it was handed, so use
`deviceDefault()` to send that one. Only fields that are still `null` are filled: a value you set on
`BrowserData` stays, and when `ip` and `accept_header` are both set the gateway is not
asked. When the fetch fails the charge is not sent; the error carries the underlying code
(an HTTP or transport code as listed under [Error handling](#error-handling),
`AUTH_SHAREABLE_KEY_MISSING` when `clientId` and `shareableKey` are not configured) with the
original exception as its cause. `session.completeBrowserData(browserData)` runs the same step
on its own when you want to log what goes out; pass its result to the charge unchanged.

## `GopaySDK` API

| Method | Purpose |
| --- | --- |
| `initialize(context, GopayConfig)` | Sets up the SDK singleton and takes the Context, from which the SDK follows the screen in front. Call once, in `Application.onCreate`; called again with the same connection it keeps the open sessions, with another it closes them first. `initialize(GopayConfig)` without a Context is deprecated. |
| `getInstance()` | Returns the singleton; throws if not initialized. |
| `isInitialized()` | Quick check before calling `getInstance()`. |
| `isDebugEnabled()` | Reflects `GopayConfig.debugLoggingEnabled`. |
| `chargeReturnUrl` | `https://gopay.com/sdk/charge-return`, the return URL the 3DS WebView watches for when `handle3dsVerification` gets no usable `returnUrl`. A payment verified that way has to be created with it as `callback.return_url`; the gateway accepts only an absolute `http(s)` address there. `CHARGE_RETURN_URL` is its deprecated name of 2.x. |
| `startPaymentSession(paymentId, paymentSecret, scope?)` | Eagerly authenticates and returns a [`PaymentSession`](sdk/src/main/java/cz/gopay/sdk/session/PaymentSession.kt). Throws `AUTH_PAYMENT_SESSION_ALREADY_EXISTS` if one is already live for the same `paymentId`, before anything goes out, whatever secret it carries and with or without a network. |
| `getPaymentSession(paymentId)` | Looks up a live session by id; `null` if absent. |
| `closeAllPaymentSessions()` | Closes every session — wipes secrets and tokens. |
| `encryptCardData(GopayCardData)` | Validates the card (`VALIDATION_INVALID_INPUT` when it fails), fetches the JWK, returns a JWE string; an encryption that fails is `INTERNAL_UNEXPECTED_ERROR`. |
| `submitCardForm(formId?)` | Encrypts the card the `PaymentCardForm` on screen holds under `formId` (the most recently active form when null) into a JWE and empties the form; see [Card form → JWE](#card-form--jwe). |
| `submitCardFormWithMetadata(formId?)` | `submitCardForm` that also returns what the gateway knows about the card: an `EncryptedCardPayloadWithMetadata` with the JWE in `encryptedPayload` and a `CardMetadata`, or `null`, in `cardMetadata`; see [Card metadata with the JWE](#card-metadata-with-the-jwe). |
| `clearCardFormData(formId?)` | Drops the SDK's copy of a form's card (every form when null) and empties its fields. Works before `initialize` as well, as `GopaySDK.clearCardFormData(formId)`. |
| `GopaySDK.isWalletAvailable(info?)` | Static, as on iOS. Whether Google Pay can pay on this device: with the methods from a `GooglePayInfoResponse`, or without one, before a payment exists, with the gateway's defaults in the environment the config implies. Whether the user has a card saved in Google Pay is not checked. Never throws: before `initialize`, or when the SDK has no Context, the answer is `false`, with a warning in the debug log. |
| `isWalletAvailable(activity, info?)`, `GopaySDK.isWalletAvailable(context, environment, info?)`, `isGooglePayAvailable(activity, info)` | Deprecated: the forms of 2.x of the same check. |
| `currentLocaleStrings(preferred?)` | The `GopayLocaleStrings` the form resolves for a locale code, for showing its messages yourself. |

## `PaymentSession` API

A `PaymentSession` is the per-payment auth context. Construct it via `startPaymentSession`;
**never** instantiate directly. All methods but `close()` are `suspend`, and every one propagates
`GopaySDKException` on auth, HTTP or transport errors.

When a session starts, the SDK also tells GoPay that the Android SDK, and which version of it,
works with the payment, and GoPay sets the payment's language from the languages set on the
device: the one ranked highest among those GoPay supports, or English. Nothing to configure.
`startPaymentSession` returns once GoPay has been told about the session, so a charge made right
after it never overtakes that request; the start gives up waiting after 10 seconds without an
answer. If the request fails, as it does for a payment that is no longer `CREATED`, nothing throws
and `errorCallback` is not called. This is why the session starts when the checkout opens: the SDK
gets the payment ready while the customer is still choosing how to pay.

| Method | Maps to |
| --- | --- |
| `getStatus()` | `GET /payments/{payment_id}` |
| `getPaymentOutcome()` | `GET /payments/{payment_id}`: the payment's outcome in one read, without waiting; see [Reading the result](#reading-the-result) |
| `charge(ChargePaymentRequest)` | `POST /payments/{payment_id}/charge` — low level; you supply `BrowserData`, the SDK completes `ip` and `accept_header` from `GET /cards/browser-data` first, and a missing `user_agent` before that |
| `completeBrowserData(browserData)` | `GET /cards/browser-data` — fills the null ones of `ip` and `accept_header`, and a missing `user_agent` with a synthesized WebView one; `charge(...)` does this itself |
| `chargeWithCardToken(cardToken, browserData?, challengePreference?, activity?)` | `charge(...)` with a card token; `BrowserData` derived from the device when left out |
| `chargeWithEncryptedCard(payload, browserData?, challengePreference?, activity?)` | `charge(...)` with a JWE; `BrowserData` derived from the device when left out |
| `getChargeState()` | `GET /payments/{payment_id}/charge` |
| `awaitChargeState(options?)` | Polls `GET /payments/{payment_id}/charge` once a second until the charge is `SUCCEEDED` (returned) or `FAILED` (`PAYMENT_DECLINED`), running the 3DS challenge itself; see [Reading the result](#reading-the-result) |
| `getQrPaymentInfo(format?)` | `GET /payments/{payment_id}/qr-payment/info` |
| `getWalletInfo()` | `GET /payments/{payment_id}/google-pay/info`, the wallet's name shared with iOS |
| `getGooglePayInfo()` | Deprecated: the platform name of `getWalletInfo()`, the same call |
| `chargeWithWallet(browserData?, challengePreference?, activity?)` | Managed flow: wallet info → Google Pay sheet → `charge(...)`, the name shared with iOS. Does not wait for a screen: `PAYMENT_PROCESSING_FAILED` at once with none in front |
| `chargeWithGooglePay(activity?, browserData?, challengePreference?)` | Deprecated: the platform name of `chargeWithWallet`, the same call |
| `handle3dsVerification(redirectUrl, returnUrl?, activity?)` | Managed WebView; waits for a screen to open from, then suspends until the challenge is answered, closed or found unreachable. Works after `close()` too: it sends nothing on the session |
| `close()` | Wipes `payment_secret`, JWT; unregisters from the SDK. Ends a verification of the session that still waits for a screen, with `AUTH_PAYMENT_SESSION_CLOSED`; a challenge already on screen stays |

According to the GoPay guide ([QR Payment](https://api-docs.gopay.com/en/docs/08-qr-payment.md)),
a QR is available only for payments in CZK and EUR, the gateway refuses it for another currency
with HTTP 409, and requesting it extends the payment's timeout to four days without changing its
state. A transfer creates no charge the app can wait for: GoPay charges the payment when the money
arrives, your backend learns it from the `payments.paid` webhook, and the app reads the state with
`getStatus()`.

`getWalletInfo()` and `chargeWithWallet()` are the wallet's names shared with the iOS SDK;
`getGooglePayInfo()` and `chargeWithGooglePay()` do the same and are deprecated since 3.0.

Every method in the table but the two deprecated ones is on `PaymentSessionApi`, the interface
`PaymentSession` implements; see [Replacing the session in tests](#replacing-the-session-in-tests).

#### The screen the SDK opens from

The `activity` in these calls, and in `AwaitChargeOptions` and `BrowserData.deviceDefault`, is
optional, as `presenting` is on iOS. Leave it out and the SDK uses the screen in front, the
Activity of yours that is resumed, which it follows since `GopaySDK.initialize(context, config)`.
Name one and it is used while it is in front; in the background, finishing or destroyed, it
gives way to the screen that is in front, since Android drops a screen started from the
background without a word. A plain `android.app.Activity` that was resumed before the SDK began
to follow the screens cannot say where it is, and is taken to be in front, as 2.x took it. The SDK keeps only a weak reference, and its own screens, the
challenge and the Google Pay launcher, do not count as yours. The forms of 2.x with the Activity
first, `chargeWithWallet(activity, …)`, `chargeWithCardToken(activity, cardToken, …)`,
`chargeWithEncryptedCard(activity, payload, …)` and
`handle3dsVerification(activity, redirectUrl, returnUrl)`, are the same calls and still compile.

With no screen in front, the app in the background or its Activity being recreated by a rotation:

- **A 3DS challenge waits for one.** `handle3dsVerification` waits until a screen comes to the
  front, or until you cancel its coroutine. `awaitChargeState` keeps reading the charge while it
  waits: the screen coming up opens the challenge, and a charge that was decided in the meantime
  is returned or thrown as usual. So a rotation or a return from the background needs nothing
  from the app. Nothing limits the wait: the reads go on, one every `intervalMs`, until the
  charge state changes or you cancel the call, so cancel it when the screen that started it is
  gone for good. Closing the session ends the wait too, with `AUTH_PAYMENT_SESSION_CLOSED`
  (`AUTH_013`), and frees the next payment to run its own verification.
- **Google Pay does not wait.** `chargeWithWallet` fails at once with `PAYMENT_PROCESSING_FAILED`
  (`PAYMENT_003`), before anything is charged: a sheet the user did not ask for must not turn up
  later.
- **A screen that was started and does not appear within 30 seconds ends the call**: the
  challenge with `PAYMENT_VERIFICATION_UNREACHABLE` (`PAYMENT_010`), the Google Pay sheet with
  `PAYMENT_PROCESSING_FAILED` (`PAYMENT_003`), since nothing was charged. Android can drop the start of a screen without a word.
- **Without the Context**, when the SDK was initialized through the deprecated
  `initialize(config)`, a call that names no Activity is refused with `CONFIG_MISSING_CONTEXT`
  (`CONFIG_004`) before anything opens or is sent.

Every enum the gateway sends back (`ChargeState`, `ChargeActionType`, `Emv3dsState`, `CardScheme`,
`PaymentState`, `Currency`) has an `UNKNOWN` constant: a value the gateway added after this SDK
version shipped decodes as `UNKNOWN`, the rest of the response still reads, and the raw value goes
to the debug log.

Concurrent calls on the same session re-use the cached JWT. On a 401 the session invalidates
the token and re-acquires once from the cached `payment_secret`; a second 401 surfaces as
`AUTH_PAYMENT_TOKEN_EXPIRED` so the caller can fetch fresh credentials from its backend.

### Concurrent payments

Multiple `PaymentSession` instances may live in parallel. They have isolated tokens and
secrets — keyed in the SDK by `paymentId`. Google Pay and 3DS use a process-wide bridge so
only one sheet/WebView can be visible at a time; collisions surface as
`PAYMENT_GOOGLE_PAY_IN_PROGRESS` / `PAYMENT_VERIFICATION_IN_PROGRESS`.

## Card form → JWE

The SDK collects card data and encrypts it into a JWE. The merchant backend then submits the
JWE to `POST /cards/tokens` and receives a card token, which the app can pass to
`session.chargeWithCardToken(...)`, or the app charges the JWE itself with
`chargeWithEncryptedCard`.

### The card form

`PaymentCardForm` keeps the PAN and CVV inside the SDK, under a `formId`, and
`GopaySDK.submitCardForm(formId)` turns them into the JWE: the card form model both SDKs share
since 2.2. The form has no pay button of its own; yours calls `submitCardForm`.

```kotlin
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import cz.gopay.sdk.GopaySDK
import cz.gopay.sdk.exception.GopaySDKException
import cz.gopay.sdk.ui.PaymentCardFormValidationDisplay
import cz.gopay.sdk.ui.PaymentCardForm
import kotlinx.coroutines.launch

@Composable
fun MyCardSheet(onJwe: (String) -> Unit, onError: (GopaySDKException) -> Unit) {
    val scope = rememberCoroutineScope()
    Column(Modifier.imePadding()) {
        PaymentCardForm(
            formId = "checkout-card",                       // generated when left out
            validation = PaymentCardFormValidationDisplay.LIVE     // inline errors as the user types
        )
        Button(onClick = {
            scope.launch {
                try {
                    onJwe(GopaySDK.getInstance().submitCardForm("checkout-card"))
                } catch (e: GopaySDKException) {
                    onError(e)   // VALIDATION_CARD_FORM_EMPTY, or VALIDATION_INVALID_INPUT for an invalid card
                }
            }
        }) { Text("Pay") }
    }
}
```

**Keep the form above the keyboard.** Put the form and your pay button in content that is padded
for the keyboard, as `Modifier.imePadding()` does above. An app that targets SDK 35 or later runs
edge to edge on Android 15 and later, and so does one that calls `enableEdgeToEdge()`: the window
no longer shrinks when the keyboard opens, so without that padding the keyboard covers the lower
fields or the pay button. In a scrolling screen, put `imePadding()` on the scrolling container.
On Android 10 and older the padding reads the keyboard's height only when the activity declares
`android:windowSoftInputMode="adjustResize"` in the manifest.

A `submitCardForm()` without an id reads the most recently active form. Keep one live form per
`formId`. Of two forms on screen under the same ID, the one that appeared last is read and
reports `onValidityChange`; the other one is ignored while it is covered. When the last one
leaves, the one under it is read again, with what it shows. A sheet over a screen with a form
still needs its own ID if both forms should be usable at once. The iOS form has the same rule.
The SDK drops its copy of the card
after a successful `submitCardForm()`, when the form leaves the composition, and on demand through
`GopaySDK.getInstance().clearCardFormData(formId)`. `clearCardFormData()` works before
`initialize` as well, called as `GopaySDK.clearCardFormData(formId)`. So call `submitCardForm()`
while the form is on screen and forward the JWE promptly. **The visible fields are emptied too**:
after a successful submit the form returns to its pristine state, so the user sees an empty card
form and your own UI should move on rather than wait for further input. Treat the moment the JWE
exists as the start of the payment: switch the screen to a "payment in progress" state, with the
pay button disabled and the form out of reach, and keep it there until the charge is decided.
A second charge on a payment that already has one is refused with `PAYMENT_013`; the first charge
stands, so read its state rather than charging again. The emptied form is not an invitation to
type the card again, and the card cannot be shown again: the SDK keeps no copy of it. A failed
encryption leaves everything as the user typed it, since nothing has been authorized yet. A second
submit on the emptied form fails with `VALIDATION_CARD_FORM_EMPTY` (`VALIDATION_008`), the code
of a form that holds no card; a form whose card fails validation with `VALIDATION_INVALID_INPUT`
(`VALIDATION_007`). The gateway accepts each JWE **once** and
its payload expires 10 minutes after creation. A charge that never reached the gateway leaves the
JWE unused, so keep it until the charge is through: it can be charged again until it expires, and
[After a network error](#after-a-network-error) says how to tell. Otherwise, to retry, have the
user confirm the card again. A rotation keeps a half-typed card, see
[Rotation and process death](#rotation-and-process-death).

**One submit per form at a time.** While `submitCardForm()` or `submitCardFormWithMetadata()`
runs for a form, the form's fields are read-only, so the JWE is made from the card the user
sees. A second call for the same form in that time does not encrypt again: it waits for the
first and gets its result, the same JWE or the same error. A `submitCardFormWithMetadata()` that
joins a running `submitCardForm()` gets that JWE and looks up the card's metadata itself; a
`submitCardForm()` that joins a running `submitCardFormWithMetadata()` gets the JWE alone. Each
call reports its own error to `errorCallback`. A double tap on the pay button therefore gives
one JWE and one charge, but keep the button disabled while the call runs anyway, so the user
sees that it does. `clearCardFormData()` during a submit empties the form at once; the submit
still finishes with the card it started with.
A call without a `formId` after such a clear does not join the running submit: the emptied
form is no longer the one it picks, so it gets `VALIDATION_008` or reads another form.

`validation` decides whether the form shows its own localized validation errors beneath the
fields, from the resolved locale strings: `HIDDEN` (the default, and the only behaviour before
2.2) shows none and leaves display to you; `LIVE` shows a field's error once the user is done with
the field and it still holds something invalid: when it holds its full length and fails (a card
number that fails its check, an expired date), when the user has left it, or once a submit ran,
not while it is first being typed and never for an empty field, and once shown it stays while the
user goes back to fix the field, until the field is valid; `ON_SUBMIT` shows them, the
"required" message for empty fields included, once a submit ran, and hides them again when the
form is emptied. The modes are the iOS form's `.hidden`, `.live` and `.onSubmit`, with the same
rules.

`ON_SUBMIT` shows the localized required/pattern message for every invalid field while the form's
`submitAttempted` is `true`. The SDK raises the flag itself when `submitCardForm()` is called for
the form, before it judges the card, so an empty or invalid card shows its errors on the submit,
which then throws `VALIDATION_008` or `VALIDATION_007`. Pass `submitAttempted` and
`onSubmitAttemptedChange` to raise it yourself, e.g. when your button is tapped before you call
the SDK, or to lower it. The form lowers it whenever it empties its fields, e.g. after a
successful `submitCardForm()`, so the emptied fields do not light up as required. Without
`submitAttempted` the form keeps the flag itself.

```kotlin
var submitAttempted by rememberSaveable { mutableStateOf(false) }

PaymentCardForm(
    formId = "checkout-card",
    validation = PaymentCardFormValidationDisplay.ON_SUBMIT,
    submitAttempted = submitAttempted,
    onSubmitAttemptedChange = { submitAttempted = it }   // what the SDK raises and lowers
)
Button(onClick = { submitAttempted = true; pay() }) { Text("Pay") }
```

The value you pass is the flag, as the `submitAttempted` binding is on iOS: store what
`onSubmitAttemptedChange` reports, or the flag stays as you passed it.

The SDK raises the form's `submitAttempted` flag on every `submitCardForm()` and
`submitCardFormWithMetadata()` for the form, in all three `validation` modes. In `HIDDEN` the
form shows nothing for it, but a host that passes `submitAttempted` hears `true` and can show
its own errors. A form that leaves the screen with the flag raised lowers it and tells the host
`false`, as it reports itself invalid when it leaves. The form keeps a flag of its own even while
the host drives it: when the host stops passing `submitAttempted`, the form carries on from the
last value it showed, and when the host starts passing it, the host's value counts.

**Autofill is off unless you turn it on.** The form declares its fields unfillable to autofill
services and gives them no card hints. That is a declaration, not a barrier: focusing a field
still starts an autofill request, and a service that ignores the declared type can still see the
field. The form also asks the keyboard not to learn from anything typed in it (Android 8 and
later), whether autofill is on or off. Pass `allowsAutofill = true` to let autofill fill and save
the card number and the expiry date; the CVV is never offered. The iOS form has the same
`allowsAutofill`, off by default. Either way every field stays in the accessibility tree with its
label: the card number stays readable, so the user can check it, and the CVV is masked on screen.
No field is announced as a password field, the CVV included, because password managers offer
their logins in password fields. A known limit follows: the CVV is shown while it has the focus,
as before, and TalkBack then reads its digits aloud too.

**Know when the card is complete.** Pass `onValidityChange` to be told whether the card in the
form passes its validation, once when the form appears and whenever that changes, for instance to
enable your pay button. It carries a `Boolean` and nothing about the card. Only the form that holds
its `formId` reports, and it reports `false` as it leaves the screen. The iOS form reports the same
through its `isValid` binding.

**The form accepts Visa, Visa Electron, Mastercard and Maestro.** A card number of any other
brand is refused like a number that fails the Luhn check: the form shows the same error at the
same moment, and `submitCardForm` throws `VALIDATION_INVALID_INPUT` (`VALIDATION_007`).
`encryptCardData` does not check the brand. The iOS form accepts the same brands.

The card number, the expiration and the CVV take the digits 0 to 9 only; digits of other scripts
are dropped as they are typed or pasted, and `encryptCardData` refuses them with
`VALIDATION_007`.

**Messages for the user come from the form.** The `message` of the `VALIDATION_CARD_FORM_EMPTY` or
`VALIDATION_INVALID_INPUT` that `submitCardForm` throws is in English and meant for you as a developer, for logs; do not show it
to the user. To tell the user what is wrong
with the card, use `LIVE` or `ON_SUBMIT`, where the form shows its own errors in the user's
language. With `HIDDEN`, take the texts from the locale strings, as
[Localizing the form](#localizing-the-form) shows.

### Card metadata with the JWE

`submitCardFormWithMetadata(formId)` is `submitCardForm` that also tells you what the gateway
knows about the card. It returns an `EncryptedCardPayloadWithMetadata`: the JWE in
`encryptedPayload` and a `CardMetadata` in `cardMetadata`.

```kotlin
import cz.gopay.sdk.GopaySDK
import cz.gopay.sdk.model.CardMetadata

val result = GopaySDK.getInstance().submitCardFormWithMetadata("checkout-card")
val jwe: String = result.encryptedPayload          // charge it or tokenize it, as before
val metadata: CardMetadata? = result.cardMetadata  // null when the gateway knows nothing about the card
if (metadata != null) {
    // metadata.scheme, metadata.corporate, metadata.brand, metadata.serviceType,
    // metadata.issuer, metadata.issuerCountry
}
```

| Field | Type | What it is |
| --- | --- | --- |
| `scheme` | `CardScheme` | `VISA` or `MASTERCARD`. Always there. |
| `corporate` | `Boolean` | Whether the card is a corporate card. Always there. |
| `brand` | `String?` | The product level of the card, such as `GOLD`. |
| `serviceType` | `CardServiceType?` | `DEBIT` or `CREDIT`. |
| `issuer` | `String?` | The name of the bank that issued the card. |
| `issuerCountry` | `String?` | The issuer's country, ISO 3166-1 alpha-3, such as `CZE`. |

The SDK sends the first eight digits of the card number to `POST /cards/bin-lookup`, with the
shareable key, while it fetches the public key and encrypts the card. The eight digits never reach
the SDK's operational data or its debug log.

The lookup never fails the submit. `cardMetadata` is `null` when the gateway knows nothing about
the card, when the lookup fails, and when it takes longer than 3 seconds.
The JWE is returned all the same, and nothing reaches `errorCallback`. An optional field is `null`
when the gateway does not send it.

Everything else is `submitCardForm`: the same validation, the same errors, the same emptied form.
Use the metadata to show the card or to pick a flow. Do not let a payment depend on it.

The call can take up to 3 seconds longer than `submitCardForm`. Keep the form and the pay button
disabled until it returns.

### Programmatic

`encryptCardData` takes the card as plain values, so the code that calls it holds the card data.
The GoPay guide ([PCI DSS scope](https://api-docs.gopay.com/en/docs/01-security.md)) says the
merchant's code must not collect cardholder data itself, and the SAQ-A it names is for an
integration where the SDK collects the card. Take the card with `PaymentCardForm`. Before you
collect a card in your own code and pass it to `encryptCardData`, confirm with GoPay at
`integration@gopay.com` that your integration may do so and which PCI DSS scope it puts you in.

```kotlin
import cz.gopay.sdk.GopaySDK
import cz.gopay.sdk.model.GopayCardData

// The sandbox test card, see Testing on the sandbox.
val jwe: String = GopaySDK.getInstance().encryptCardData(
    GopayCardData(cardPan = "4444444444444448", expMonth = "12", expYear = "28", cvv = "123")
)
// POST `jwe` to your backend; backend returns a card_token.
```

Every encryption, here and in `PaymentCardForm`, fetches the key from `GET /cards/public-key`
again; nothing is cached. The JWE's `iat` is the gateway's time, read from that response's
`Date` header, and `exp` is 600 seconds later, so a device with a wrong clock still produces a
JWE the gateway accepts. If the header is missing or unreadable, the device clock is used, with
a warning in Logcat while `GopayConfig.debugLoggingEnabled` is on; the encryption does not fail over it.

### Charge directly with the encrypted card

If you don't need a reusable card token, charge the JWE directly with the `ENCRYPTED_CARD`
input — this skips the server-side `POST /cards/tokens` round-trip entirely. The JWE is sent as
the charge's `payload`; nothing else changes about the charge or 3DS flow.

```kotlin
import cz.gopay.sdk.GopaySDK
import cz.gopay.sdk.model.GopayCardData
import cz.gopay.sdk.model.ChallengePreference
import cz.gopay.sdk.session.AwaitChargeOptions

val jwe = GopaySDK.getInstance().encryptCardData(
    GopayCardData(cardPan = "4444444444444448", expMonth = "12", expYear = "28", cvv = "123")
)
val charge = session.chargeWithEncryptedCard(
    payload = jwe,
    challengePreference = ChallengePreference.AUTO
)
// returnUrl: the callback.return_url your backend created the payment with. Polls the charge
// and runs the 3DS challenge; see Reading the result for the manual path.
val finalState = session.awaitChargeState(AwaitChargeOptions(returnUrl = returnUrl))
```

### 3DS verification

`handle3dsVerification(redirectUrl, returnUrl)` opens the challenge in an SDK-managed WebView, from
the screen in front, and suspends; with no screen in front it waits for one (see
[The screen the SDK opens from](#the-screen-the-sdk-opens-from)). Pass `returnUrl` the address your
backend created the payment with (`callback.return_url`), which the app gets from its backend
together with `payment_id` and `payment_secret`; the charge response does not carry it. The ACS
comes back to the address once the user has answered. Without a usable one (null, blank, or not an
`http(s)` address with a host) the SDK waits for `GopaySDK.chargeReturnUrl` instead, and then the
payment has to have been created with that address. The return URL should carry no fragment (`#…`):
what the gateway appends lands in front of it, and the address no longer matches. The challenge ends
when the WebView navigates to your `return_url` or to an address that continues it with `/`, `?`,
`#` or `&`; `https://shop.example/ret` is not matched by `https://shop.example/return`. The call has
three ends, not two:

- **Answered** — the ACS navigates to the return URL, which the WebView intercepts without
  loading, and the call returns normally. Read the outcome with
  `getChargeState()` until it is final (see [Reading the result](#reading-the-result)); the SDK
  does not decide whether the payment went through.
- **Closed** — the screen closed before the challenge returned, which throws `GopaySDKException`
  with `PAYMENT_CANCELLED` (`PAYMENT_011`), whether the user tapped the close button in the
  screen's top bar, backed out or swiped the task away.
  The user may have answered the challenge first, so read the charge before offering to pay
  again; the next verification can start right away.
- **Unreachable** — the challenge never reached the user, so there was nothing for them to
  answer: the page never drew, for instance because the redirect URL has already been retired or
  is not an `http(s)` address, or the challenge asked to hand off to a banking app and nothing on
  the device opened it. It throws `GopaySDKException` with `PAYMENT_VERIFICATION_UNREACHABLE`.
  Charging again is the right answer to a dead redirect URL, and a hand-off nobody took usually
  means the banking app is not installed, so offer the user another way to authorize. This is the
  case that used to arrive as a dismissal, so hosts ticked the verification off as handled and let
  the payment lapse.

Anything that breaks *after* the challenge has drawn ends as `PAYMENT_011` too, because by then
only `getChargeState()` can say whether the issuer authorised the payment. Cancelling the coroutine
that awaits the call (a `withTimeout`, a closed screen's scope) is not `PAYMENT_011`: it closes the
challenge and ends the call with that `CancellationException`. Only one verification runs per
process at a time; a second one throws `PAYMENT_VERIFICATION_IN_PROGRESS`.
The call works after `close()` too, on both platforms: the challenge runs in the WebView and sends
nothing on the session, so only the `getChargeState()` that follows needs a live session.

```kotlin
try {
    session.handle3dsVerification(redirectUrl, returnUrl)   // returnUrl from your backend
} catch (e: GopaySDKException) {
    when (e.code) {
        GopayErrorCodes.PAYMENT_VERIFICATION_UNREACHABLE -> retryCharge()
        // The challenge closed before it returned, but the charge was already sent: the state
        // below decides, so do not offer a new payment before reading it.
        GopayErrorCodes.PAYMENT_CANCELLED -> Unit
        else -> throw e
    }
}
val finalState = session.getChargeState()
```

### Reading the result

A charge comes back `REQUESTED` or `PROCESSING` and is decided later; only `SUCCEEDED` and
`FAILED` are results, `ACTION_REQUIRED` means a 3DS challenge is waiting, and `UNKNOWN` is a state
this SDK does not know, to be treated like `PROCESSING`. The GoPay guide recommends asking once a
second and treating the webhook it sends your backend as the authoritative signal
([Payment states and lifecycle](https://api-docs.gopay.com/en/docs/02-payment-lifecycle.md)).
There are two ways to wait for the result; both work after any of the `charge*` methods.

**`awaitChargeState`** does the waiting for you, the way the GoPay browser SDK's method of the
same name does:

```kotlin
try {
    val charge = session.awaitChargeState(
        AwaitChargeOptions(
            intervalMs = 1_000,                  // default: the cadence GoPay recommends
            initialTimeoutMs = 30_000,           // default: how long REQUESTED/PROCESSING/UNKNOWN may last
            threeDSMode = ThreeDSMode.AUTOMATIC, // default: the SDK runs the challenge itself
            returnUrl = returnUrl,               // the callback.return_url from your backend
            onStateChange = { showProgress(it.state) },
            onActionRequired = { redirectUrl -> /* once per new challenge address */ }
        )
    )
    showPaid(charge)                                       // SUCCEEDED
} catch (e: GopaySDKException) {
    when (e.code) {
        GopayErrorCodes.PAYMENT_DECLINED -> showDeclined(e.chargeState)  // FAILED; chargeState?.failReason when the gateway sends one
        GopayErrorCodes.PAYMENT_TIMEOUT -> askBackendForState()         // still undecided after 30 s; e.chargeState is the last state
        GopayErrorCodes.PAYMENT_CANCELLED -> askBackendForState()       // the 3DS screen closed, but the charge was sent
        else -> showError(e)                                            // a read or the challenge failed; see After a network error
    }
}
```

It reads the charge at once and then one `intervalMs` after each answer, hands every state to
`onStateChange`, and ends with the first result: `SUCCEEDED` is returned, `FAILED` throws
`PAYMENT_DECLINED` (`PAYMENT_006`) with the charge on `GopaySDKException.chargeState`. Its
`fail_reason`, when the gateway sends one, is on `chargeState.failReason` and appended to the
message as `Charge failed: <fail_reason>`; without one the message is only `Charge failed`. On
the sandbox a declined card may come with or without a `fail_reason`, so the app has to handle both
forms of the message. `REQUESTED`, `PROCESSING`, `UNKNOWN` and an `ACTION_REQUIRED` without a
new address (none, empty, or one already reported) are waited out as undecided; when they last
past `initialTimeoutMs`, counted from the call, the read on the deadline decides, and a charge
still undecided there throws `PAYMENT_TIMEOUT` (`PAYMENT_007`) with that state on `chargeState`.
The gateway may still decide it, so read the state again or wait for your backend's webhook
rather than offering a new payment; the SDK does not pass this code to `errorCallback`, as nothing
failed. A 3DS challenge takes as long as the user takes, so it is not timed: for each new, non-empty
`redirect_url` the call reports it through `onActionRequired` and, in `ThreeDSMode.AUTOMATIC`,
runs `handle3dsVerification` with the `returnUrl` from the options, on the screen in front or on
the `activity` in the options, then polls on with the timeout started over from the challenge's
return. With no screen in front it keeps reading the charge while it waits for one, and neither
the timeout nor any other limit runs meanwhile: the reads go on until the charge state changes
or you cancel the call; in `ThreeDSMode.MANUAL` the first
reported address cancels the timeout for good and you run the challenge. The same address is never
run or reported twice. The challenge's own errors end the call unchanged: `PAYMENT_CANCELLED` when
the user closed it, `PAYMENT_VERIFICATION_UNREACHABLE`, `PAYMENT_VERIFICATION_IN_PROGRESS`. So does
a failed read, with its `NETWORK_*` code or `PAYMENT_012` when the payment has no charge, and an
exception thrown by one of the callbacks. The charge was sent by then, so a `NETWORK_*` here means
the result is not known yet, not that the payment failed; see
[After a network error](#after-a-network-error).
Cancelling the coroutine stops the polling at once, closes a challenge that is up, and stays a
`CancellationException`. An interval or timeout that is not positive is refused with
`VALIDATION_INVALID_INPUT` before anything is sent, and `AUTOMATIC` without an `activity` when the
SDK has no Context with `CONFIG_MISSING_CONTEXT`. Two calls on the same
session poll independently; only one of them can open the challenge. The iOS SDK has the same
method with the matching options (milliseconds on Android, seconds on iOS).

An `activity` you do pass is held for the duration of the call, as `chargeWithWallet` holds its
one: the SDK stores nothing, and the call ends with your scope. Read
[Rotation and process death](#rotation-and-process-death) for the scope to call from.

**By hand**, ask for the state with `getChargeState()` after a charge, and again after
`handle3dsVerification` returns or throws `PAYMENT_011`. Keep asking while it is `REQUESTED`,
`PROCESSING` or `UNKNOWN`, which can take a while after a 3DS challenge, and stop after a limit of
your own, leaving the payment to your backend then:

```kotlin
suspend fun settle(session: PaymentSession): ChargePaymentResponse {
    repeat(60) {
        val charge = session.getChargeState()
        when (charge.state) {
            ChargeState.SUCCEEDED, ChargeState.FAILED, ChargeState.ACTION_REQUIRED -> return charge
            ChargeState.REQUESTED, ChargeState.PROCESSING, ChargeState.UNKNOWN -> delay(1_000)
        }
    }
    throw PaymentStillPending()
}

class PaymentStillPending : Exception()   // your own exception: ask your backend later
```

A charge that comes back in `ACTION_REQUIRED` with `action?.redirectUrl` needs
`handle3dsVerification`; call `settle` again once it returns. When no charge went out, for
instance after a Google Pay sheet closed without paying, `getChargeState()` throws `PAYMENT_012`
(`PAYMENT_NOT_FOUND`, HTTP 404), on either path. Your backend, not the app, decides whether the
order is paid (see [Your backend](#your-backend)).

**`getPaymentOutcome`** reads the payment once with `GET /payments/{id}` and says how it stands,
without waiting. Use it where the app needs an answer now rather than a result: when it comes
back to the foreground after the user left it during the payment, or after a charge call ended
with a network error. `outcome` is one of four, decided by the payment's state first and by its
charge only while the payment is still open:

| `outcome` | When |
| --- | --- |
| `PAID` | The payment is `PAID`, `AUTHORIZED`, `REFUNDED` or `PARTIALLY_REFUNDED`, or it is still open and its charge `SUCCEEDED`. A refunded payment stays `PAID` whatever its charge says |
| `DECLINED` | The charge `FAILED`; the payment is over, a retry means a new payment |
| `UNDECIDED` | The payment is still open and its charge is `REQUESTED`, `PROCESSING`, `ACTION_REQUIRED` or in a state this SDK does not know: wait for it with `awaitChargeState`. Without a charge, the payment is in a state this SDK does not know: read it again later, or ask your backend |
| `NOT_CHARGED` | Nothing was charged. On a payment that is `CREATED` or `PAYMENT_METHOD_CHOSEN` no charge exists: charge it, after a lost answer with the same JWE while it is valid. On a payment that is `CANCELED` or `TIMEOUTED` the payment is over, with any charge it had released: a retry means a new payment |

`payment` is the whole answer, as `getStatus()` returns it, and `charge` the charge in it, which
carries only its `id` and `state`; read `getChargeState()` for its `failReason`. A payment that
does not exist throws `PAYMENT_012`. The webhook to your backend stays the authoritative
signal.

### Rotation and process death

The 3DS challenge and the Google Pay sheet are activities of their own, shown on top of yours, and
the SDK keeps nothing on disk. Three things follow:

- **Call the SDK from a scope that survives a configuration change**, such as a ViewModel's
  `viewModelScope`, not your activity's `lifecycleScope`. A rotation, a switch to dark mode or a
  font size change recreates your activity behind the SDK's screen, and a call running in the old
  activity's scope is cancelled with it; for `handle3dsVerification` that also closes the
  challenge. The SDK itself needs nothing from you across the change: it opens its screens from
  the Activity in front at that moment, the recreated one once it is up, and a challenge asked
  for in between waits for it. If you pass an `activity` yourself, pass the one on screen at
  that moment and do not keep one captured in the coroutine; one that was destroyed is not used.
  The SDK's own screens keep their state across a rotation.
- **Process death ends the call.** It happens above all while the user is away in a banking app
  during 3DS and Android reclaims your app. When the user comes back, the restored 3DS screen
  closes itself and nothing returns to your code. The new process knows no screen until
  `initialize` has run and an Activity has resumed, which `Application.onCreate` takes care of. Keep the payment `id` in saved state
  (`SavedStateHandle`, `onSaveInstanceState`), never `payment_secret`, and when your screen comes
  back with an `id` but no result, ask your backend for the payment's state before offering to pay
  again. Your backend learns it from the webhook and `GET /payments/{id}`. When the system
  destroys only the 3DS screen in the background and your process lives on, the call does not
  return either, and a verification started meanwhile fails with `PAYMENT_008`; cancelling the
  call's coroutine ends it.
- **The card form keeps a half-typed card across a configuration change.** When a rotation, a
  switch to dark mode or another configuration change recreates your activity, the form parks the
  card in the SDK's memory and the form that comes back under the same `formId` takes it over, so
  the user goes on typing. A generated `formId` is kept in saved state for that; the card never
  is, because a `Bundle` may be written out. The card waits for a form under that `formId` on the
  recreated screen, one in a bottom sheet or a dialog included, for ten seconds after the screen
  is up, and is dropped then, when the user leaves that screen, when the activity is destroyed for
  good, or with `clearCardFormData`. The errors the form showed come back with the card; a
  `true` from `onValidityChange` stays with you when no form takes the card over. After
  process death the form is empty in any case, and a JWE already made from the card is not
  affected either way.

### `PaymentCardForm` composable

The form validates input, sets `FLAG_SECURE` unless your app is debuggable, and never exposes
raw card data to the host. Theming is controlled by `PaymentCardFormTheme`. Submitting goes
through `GopaySDK.submitCardForm(formId)` as shown under [The card form](#the-card-form).

### Theming the form

`PaymentCardFormTheme` is a flat set of parameters named 1:1 after the theme keys of the GoPay
hosted card form (cc-v4), so the same design tokens describe the form on the web, on iOS and on
Android. Web pixels map 1:1 to `dp` (sizes) and `sp` (font sizes and spacing); font weights are CSS
numbers in the 100..900 range.

Two things are worth knowing before reading the table.

**The theme is a subset of the hosted form's set.** The field is a `BasicTextField` in a box the
SDK builds from framework primitives: a background, a `Modifier.border()` and padding. Nothing is
painted onto a canvas, so the theme carries what those primitives can be told to do and nothing
else. Sixteen of the hosted form's keys are therefore absent; they are listed below.

**Nothing is styled by default.** An unthemed form looks like any other form on the screen it sits
in — the platform's type and colors, an ordinary field, labels in the case they were written in,
and the host's own padding around it. The hosted card form is a page of its own and can afford a
look; here the form is one part of the merchant's screen. Theming is fully available, it is just a
choice rather than the starting point, and a theme that wants the hosted form's look states it
parameter by parameter.

```kotlin
PaymentCardForm(
    theme = PaymentCardFormTheme(
        labelColor = Color(0xFF4B5E68),
        labelFontSize = 11.sp,
        labelFontWeight = 600,
        labelUppercase = true,
        inputBorderColor = Color(0xFF698492),
        errorMinHeight = 14.dp
    )
)
```

#### Parity with the hosted card form

All 44 keys of the hosted form, and what this SDK does with them.

| Key | Android | Notes |
|---|---|---|
| `fontFamily` | `fontFamily: FontFamily?` | Resolved by the host; the theme carries no font files |
| `labelColor` | `labelColor` | |
| `labelFontSize` | `labelFontSize` | |
| `labelFontWeight` | `labelFontWeight: Int` | CSS number, clamped into 100..900. Android keeps the exact value, so variable fonts resolve weights such as 450; the iOS SDK quantizes to the nearest hundred |
| `labelLineHeight` | `labelLineHeight` | `null` uses the font metrics |
| `labelUppercase` | `labelUppercase` | Uppercased with the device locale |
| `labelLetterSpacing` | `labelLetterSpacing` | `null` means none; the web's `em` fallback is not computed |
| `labelHidden` | `labelHidden` | The label becomes the field's content description |
| `inputTextColor` | `inputTextColor` | |
| `inputFontSize` | `inputFontSize` | |
| `inputFontWeight` | `inputFontWeight: Int?` | Exact value as above |
| `inputLineHeight` | not supported | A single-line field takes its height from the font, the padding and `inputHeight` |
| `inputLetterSpacing` | not supported | Dropped for parity: the iOS field would have to be measured by hand for it |
| `inputHeight` | `inputHeight` | A minimum height, with the vertical padding inside it; iOS reads it the same way |
| `placeholderColor` | `placeholderColor` | `null` takes the host theme's `textColorHint`, the muted color the host gives its own fields |
| `inputBorderStyle` | not supported | Neither platform offers a bottom line on its own, so `underline` would have to be painted; every field is a box |
| `inputBorderColor` | `inputBorderColor` | |
| `inputBorderWidth` | `inputBorderWidth` | The border thickness. There is only one: the field does not change when it takes focus |
| `inputBackgroundColor` | `inputBackgroundColor` | |
| `inputPaddingVertical` | `inputPaddingVertical` | |
| `inputPaddingHorizontal` | `inputPaddingHorizontal` | |
| `inputBorderRadius` | `inputBorderRadius: Dp` | Replaces the arbitrary `Shape` of 1.x |
| `inputBorderCollapse` | not supported | Merging the borders of neighbouring fields means painting them |
| `focusRingWidth` | not supported | A ring outside the field has no native equivalent |
| `focusRingColor` | not supported | Paired with `focusRingWidth` |
| `focusGradientStart` | not supported | Marking the focused field would mean painting it, see below |
| `focusGradientEnd` | not supported | Paired with `focusGradientStart` |
| `inputErrorBorderColor` | `inputErrorBorderColor` | Shown while the field is invalid |
| `errorTextColor` | `errorTextColor` | |
| `errorFontSize` | `errorFontSize` | |
| `errorMinHeight` | `errorMinHeight` | Reserves the shared error / helper slot |
| `errorSpacing` | `errorSpacing` | `null` falls back to `fieldSpacing` |
| `errorHidden` | web-only | The form only ever draws errors the host passes in as `errorText`, which is what `errorHidden: true` means on the web |
| `groupSpacing` | `groupSpacing` | Between the rows, and between expiry and CVV |
| `fieldSpacing` | `fieldSpacing` | Between a label and its input |
| `formPadding` | `formPadding` | |
| `formBackgroundColor` | `formBackgroundColor` | |
| `submitBackgroundColor` | web-only | |
| `submitHoverBackgroundColor` | web-only | |
| `submitDisabledBackgroundColor` | web-only | |
| `submitTextColor` | web-only | |
| `submitDisabledTextColor` | web-only | |
| `submitBorderRadius` | web-only | |
| `submitFontSize` | web-only | |

Sixteen keys are not supported. The seven `submit*` keys, because the mobile form never renders a
submit button — it is the permanent equivalent of the web's `submitMode: 'external'`, where the
iframe hides its button and the host submits, so there is nothing for them to style. `errorHidden`,
which the mobile form already does by default. And eight the browser can only honour by painting
the field: the border style, the collapsed borders, the focus ring, the focus gradient, and the
letter spacing and line height of the input. The theme is a typed Kotlin object, so an unsupported key is not
something a call site can write: the parameter simply is not there.

Two parameters have no counterpart on the web and are documented as Android-only extensions:
`helperTextColor` and `helperFontSize`, which style the optional helper line under a field. The
iOS SDK has no helper line, so these two apply only here.

#### Default values

The defaults are the platform's, not the hosted form's: an unthemed form is meant to disappear into
the merchant's screen rather than announce itself. In practice that means the Android type sizes,
an ordinary bordered field, no uppercasing, and no padding around the form, since the host lays it
out.

**Every color but the two backgrounds is unset by default and comes from the host's own theme
attributes** — `textColorPrimary` for the label and the entered text, `textColorHint` for the
placeholder, `colorControlNormal` for the border, `textColorSecondary` for the helper line. These
are the platform's own theming attributes, the ones an ordinary Android widget reads, so the form
follows the host's palette the same way the rest of the host's screen does. The iOS SDK resolves
the same parameters to the equivalent system colors. Errors are the exception: an unset
`inputErrorBorderColor` and `errorTextColor` take a fixed red, the same one iOS uses, because an
error has to read as an error whatever the palette says.

**This ties the form's light and dark appearance to the host's theme, not to the system setting.**
A host whose theme has no `values-night` variant keeps its light colors when the system turns dark,
and so does the form inside it — consistently with everything else on that screen. A host that
wants the form to follow dark mode gives its theme a night variant, as it would for its own views.
The form follows a switch while it is on screen, also in an app that handles the `uiMode` change
itself and keeps its activity, as every React Native and Expo app does.
Where the attribute is missing entirely the SDK falls back to a neutral pair chosen by the system
setting, so the form is never unreadable.

A debug build says so in Logcat under the `GopaySDK` tag when the system is in dark mode and the
host theme still answers with dark text, and names both ways out: the night variant, or the colors
stated in the theme. It is a warning rather than a check — it compares the colors the form resolved
against the system setting, not against what the host's screen actually looks like — but a form
nobody can read is easy to mistake for a bug in the SDK, so it is worth saying out loud.

`inputBackgroundColor` and `formBackgroundColor` are transparent instead of unset, so the host's own
surface shows through.

| Parameter | Android default | Hosted form default |
|---|---|---|
| `labelColor` | unset, the host theme's `textColorPrimary` | `#4b5e68` |
| `labelFontSize` | `12.sp`, the size the iOS SDK uses | `11` |
| `labelFontWeight` | `400` | `600` |
| `labelUppercase` | `false` | `true` |
| `labelLetterSpacing` | `null` (none) | unset, historically `0.06em` |
| `inputTextColor` | unset, the host theme's `textColorPrimary` | `#4b5e68` |
| `inputFontSize` | `16.sp` | `14` |
| `inputBorderColor` | unset, the host theme's `colorControlNormal` | `#698492` |
| `inputBackgroundColor` | `Color.Transparent` | transparent |
| `inputBorderRadius` | `4.dp` | `0` |
| `inputPaddingVertical` | `12.dp` | `6` |
| `inputPaddingHorizontal` | `12.dp` | `0` |
| `inputErrorBorderColor` | unset, a fixed red shared with iOS | `#ea3c55` |
| `errorTextColor` | unset, that same red | `#cc0000` |
| `errorFontSize` | `12.sp` | `11` |
| `errorMinHeight` | `0.dp` (the form grows) | `14` |
| `formPadding` | `0.dp` (the host pads) | `16` |

`groupSpacing`, `fieldSpacing`, `inputBackgroundColor` and `formBackgroundColor` match the hosted
form's defaults as well.

**Neither platform marks the field the keyboard is on.** Nothing about the field changes when it
takes focus, and `inputBorderWidth` is the only thickness there is. That is the same rule as
everywhere else here: a focus ring, a focus gradient or a thickened line would all have to be
painted by the SDK, and a payment form embedded in someone else's screen is not the place to invent
a look the platform does not offer. The theme carries no focus color for the same reason.

One layout note: the expiry and CVV fields sit side by side, each with its own label above it. The
labels are the ones GoPay translates, not ones picked to fit, so in the longer languages, or at a
large system font scale, the expiry label can wrap where the CVV one does not. The row measures
both labels first and hands every field the height of the tallest one as a floor, so the two inputs
stay on one line whichever label wraps. The label itself is never clipped or shortened for it, and
the iOS SDK reserves the row's label height the same way.

A 1.x theme stops compiling in 2.0; what to write instead is under
[Card form theme](#card-form-theme) in [Migrating from 1.x](#migrating-from-1x).

### Localizing the form

Form labels and placeholders are localized. By default the form uses the **device language and
falls back to Czech (`cs`)** when the language has no translation. 20 languages ship built in
(`bg cs de en es et fr hr hu it lt lv nl pl pt ro ru sk sl uk`).

Set a preferred locale globally on the config, or per form:

```kotlin
// Global default for every form (null = follow the device language)
GopaySDK.initialize(context, GopayConfig(environment = …, locale = "de"))

// Per-form override (wins over the global default)
PaymentCardForm(locale = "cs")
```

Add your own translation with the same structure and select it by code:

```kotlin
import cz.gopay.sdk.GopaySDK
import cz.gopay.sdk.config.GopayConfig
import cz.gopay.sdk.locales.GopayLocales
import cz.gopay.sdk.ui.PaymentCardForm

val brandEnglish = GopayLocales.EN.copy(panLabel = "Your card number")

GopaySDK.initialize(
    context,
    GopayConfig(environment = …, customLocales = mapOf("en" to brandEnglish))
)
// or at runtime: GopayLocales.register("en", brandEnglish)
PaymentCardForm(locale = "en")
```

Each `initialize` replaces the `customLocales` of the one before, also with the same connection:
a code the new config leaves out is removed and the form falls back to the built-in strings.
A locale you add with `GopayLocales.register` stays until you replace it or call
`GopayLocales.clearCustom()`, unless a later config's `customLocales` takes the same code; from
then on that code belongs to the config.

Validation error strings are localized too. With `validation = LIVE` or `ON_SUBMIT` the form
shows them itself; with the default `HIDDEN` read them from the resolved locale:

```kotlin
val strings = GopaySDK.getInstance().currentLocaleStrings(preferred = "cs")
// strings.panErrorPattern, strings.expErrorPattern, strings.cvvErrorPattern, …
```

## Google Pay flow

```kotlin
// When the checkout opens: the device decides whether to show the button.
val showGooglePay = GopaySDK.isWalletAvailable()

// When the customer taps the Google Pay button.
session.chargeWithWallet()
// returnUrl: the callback.return_url your backend created the payment with.
val finalState = session.awaitChargeState(AwaitChargeOptions(returnUrl = returnUrl))
```

Show the Google Pay button by the device check alone, and ask for the wallet's configuration only
once the customer has picked the wallet. `chargeWithWallet()` fetches it itself, so you do not call
`getWalletInfo()` when the checkout opens. A payment the wallet cannot pay then fails before a
charge exists: show the error and keep the payment and its session.

`isWalletAvailable`, `getWalletInfo` and `chargeWithWallet` are the wallet's names shared with
the iOS SDK, where they ask Apple Pay; `isGooglePayAvailable`, `getGooglePayInfo` and
`chargeWithGooglePay` are the same calls under their platform names, deprecated since 3.0.
`isWalletAvailable` says whether Google Pay can show its sheet with the card networks the gateway
allows; it does not check whether the user has a card saved, the sheet lets them add one.
`GopaySDK.isWalletAvailable()` without the info, before a payment exists, asks Google Pay for `PAN_ONLY` and `CRYPTOGRAM_3DS`
with Visa and Mastercard, which is what the gateway allows, in the environment
`GopayConfig.environment` implies (`PRODUCTION` for the production gateway, `TEST` otherwise).

`chargeWithWallet` launches the Google Pay sheet inside an SDK-managed activity, parses the
returned token, and posts the charge in one step. The sheet opens from the screen in front, and
with none in front the call fails at once with `PAYMENT_PROCESSING_FAILED`, before anything is
charged. It takes an optional `browserData`, derived from the device when left out, and an
optional `challengePreference`. The user closing the sheet without paying
throws `PAYMENT_CANCELLED`. Google Pay unable to show its sheet throws
`PAYMENT_METHOD_UNAVAILABLE`, any other failure of the sheet or its token
`PAYMENT_PROCESSING_FAILED`, and `PAYMENT_GOOGLE_PAY_IN_PROGRESS` only means another sheet is
already open.

The SDK brings `play-services-wallet` with it. Add it to your app yourself only when your own code
calls the Google Pay API.

### Setting up Google Pay

According to the GoPay guide
([Setting up Google Pay](https://api-docs.gopay.com/en/docs/07-google-pay-setup.md)), nothing has to
be set up on Google's side in the sandbox: the app does not have to be signed with the release key,
Google Pay runs in its `TEST` environment, and it shows test payment methods under an
unverified-merchant banner. Production works only once Google has approved the app; the steps are in
the same guide, under "In the merchant's application – production". In short, you create an account
in the [Google Pay & Wallet Console](https://pay.google.com/business/console) under the Google
account that owns the app on Google Play, send its Merchant ID to GoPay through
`integration@gopay.com`, add the app with the **Gateway** integration type, attach screenshots taken
in the app with Google Pay on the sandbox and submit it for approval, and after the approval let
GoPay know at `integration@gopay.com`. The production version of the app is signed with the release
key. How the app pays is in GoPay's
[Paying with Google Pay](https://api-docs.gopay.com/en/docs/07-google-pay.md). Before you submit, go
through Google's
[Integration checklist](https://developers.google.com/pay/api/android/guides/test-and-deploy/integration-checklist)
and
[Request production access](https://developers.google.com/pay/api/android/guides/test-and-deploy/request-prod-access).

The SDK has no Google Pay settings of its own: the environment (`TEST` or `PRODUCTION`), the card
networks, the amount and the tokenization parameters come from the gateway for each payment
(`GET /payments/{id}/google-pay/info`). `gatewayMerchantId` in those parameters is your merchant at
GoPay, filled in by the gateway; you never set it. Which environment the sheet runs in is therefore
the gateway's decision, not the app's.

## Environments

| Environment | Base URL | Operational data | Status |
| --- | --- | --- | --- |
| `GopayEnvironment.SANDBOX` | `https://gw.sandbox.gopay.com/gp-gw/api/4.0/` | `https://lx.sandbox.gopay.com` | Testing and integration |
| `GopayEnvironment.PRODUCTION` | `https://gate.gopay.com/gp-gw/api/4.0/` | `https://lx.gopay.com` | Live transactions |
| `GopayEnvironment.DEVELOPMENT(url)` | Custom — must start with `http://` or `https://` and carry no credentials, else `CONFIG_INVALID_BASE_URL` | None | A gateway of your own |

Both built-in hosts come from the Payments 4.0 spec's `servers` block. Where the SDK's operational
data goes is in [Operational data](#operational-data). Use `DEVELOPMENT` only
when you have been given a gateway that is neither — see
[`ENVIRONMENT_USAGE.md`](ENVIRONMENT_USAGE.md).

## Testing on the sandbox

The sandbox is `GopayEnvironment.SANDBOX`, with its host in the table above; it moves no money.
On the sandbox the result of a card payment depends on the **amount**. GoPay's
[test environment guide](https://help.gopay.com/en/articles/16847061-making-payments-in-the-test-environment)
gives two rules, for the last two digits of the amount:

| Amount ends in | Example | Result on the sandbox |
| --- | --- | --- |
| `00` | 10.00 CZK, `amount` `1000` | Authorised: the payment is `PAID` and the charge ends `SUCCEEDED` |
| `04` | 15.04 EUR, `amount` `1504` | Declined: the charge ends `FAILED` and `awaitChargeState` throws `PAYMENT_DECLINED` (`PAYMENT_006`). The sandbox may or may not send a `fail_reason` with it, so the message is either `Charge failed: PAYMENT_FAILED` or only `Charge failed`; the app has to handle both. |

The guide lists two cards for this, Visa `4444 4444 4444 4448` and Mastercard
`5447 3800 0000 0006`, with any CVV and any expiry in the future, and says nothing about other
amounts. In our checks `4444 4444 4444 4448` (expiry `12/28`, CVV `123`) was paid at 1 CZK and
declined at 1.04 CZK. `4000 0000 0000 0002`, which is not in the guide, was declined in our checks.

The guide says nothing about 3DS. GoPay told us that the sandbox asks for a 3DS challenge on the
card `5443 2280 0024 0128` (expiry `12/28`, CVV `123`), which is not in the guide either, on a
payment of more than 800 CZK or 30 EUR, and in our checks it does so consistently. The challenge is
the page of GoPay's ACS simulator, with buttons for a fully authenticated payment (pay), a partially
authenticated one, and an unauthenticated one (cancel). `4444 4444 4444 4448` was authenticated
without a challenge. In production the challenge comes when the card's bank asks for it.

## Error handling

Every failure throws `GopaySDKException` with a structured error code (`AUTH_*`, `NETWORK_*`,
`PAYMENT_*`, `CONFIG_*`, `VALIDATION_*`, `INTERNAL_*`). No transport failure reaches you bare: the
original exception is the `cause`; nor does an invalid argument, a bad base URL or a card
encryption that fails, which are `VALIDATION_INVALID_INPUT`, `CONFIG_INVALID_BASE_URL` and
`INTERNAL_UNEXPECTED_ERROR` since 2.2 rather than platform exceptions. A coroutine cancellation
stays a `CancellationException` and is never mapped. Codes most likely to surface in the
per-payment flow; what a `NETWORK_*` code means for the payment is under
[After a network error](#after-a-network-error):

| Code | When |
| --- | --- |
| `NETWORK_TIMEOUT` | The request timed out |
| `NETWORK_NO_CONNECTION` | The gateway could not be reached: offline, DNS failure, connection refused |
| `NETWORK_SSL_ERROR` | The gateway's certificate failed the check or does not match its host name; a TLS connection that drops is `NETWORK_IO_ERROR` |
| `NETWORK_IO_ERROR` | Any other transport failure, e.g. the connection dropped mid-response |
| `NETWORK_CLIENT_ERROR` / `NETWORK_SERVER_ERROR` | The gateway answered with a 4xx / 5xx; the status and the gateway's error are in `httpContext`. A 404 on the payment calls is `PAYMENT_NOT_FOUND`, a 409 on a charge `PAYMENT_CHARGE_ALREADY_EXISTS` |
| `AUTH_PAYMENT_CREDENTIALS_INVALID` | `/oauth2/token` turned the `payment_id`/`payment_secret` pair down (HTTP 400, 401 or 403). Any other failure there keeps its `NETWORK_*` code, or `INTERNAL_*` when the answer cannot be read, so an offline device is not told the payment is bad |
| `AUTH_PAYMENT_TOKEN_EXPIRED` | JWT still rejected after a single re-auth retry — fetch fresh creds from backend |
| `AUTH_PAYMENT_SESSION_ALREADY_EXISTS` | A session for this `payment_id` already exists. Checked before the token request |
| `AUTH_PAYMENT_SESSION_CLOSED` | Any call on a session after `close()`, or after an `initialize` with another connection closed it, refused before anything is sent, except `handle3dsVerification`, which sends nothing on the session; a call in flight that has to refresh its token ends the same way, and a token that arrives after the close is not kept. Also a `startPaymentSession` overtaken by an `initialize` with another connection |
| `AUTH_SHAREABLE_KEY_MISSING` | `charge(...)`, `encryptCardData` or `PaymentCardForm` called without `clientId`+`shareableKey` |
| `PAYMENT_GOOGLE_PAY_IN_PROGRESS` | A second Google Pay sheet attempted while one is visible, and nothing else |
| `PAYMENT_METHOD_UNAVAILABLE` | Google Pay cannot show its sheet on this device, e.g. Google Play services are missing, disabled or outdated |
| `PAYMENT_PROCESSING_FAILED` | Google Pay failed in the sheet, or returned no data or a token the SDK cannot read; the original is the `cause`. Also `chargeWithWallet` with no screen in front to open the sheet from, and a sheet that was started and did not appear within 30 seconds |
| `PAYMENT_VERIFICATION_IN_PROGRESS` | A second 3DS WebView attempted while one is open |
| `PAYMENT_VERIFICATION_UNREACHABLE` | The 3DS challenge never reached the user: the page would not load, e.g. the redirect URL is dead or is not a web address, no app took the hand-off, or the challenge screen was started and did not appear within 30 seconds |
| `PAYMENT_CANCELLED` | The Google Pay sheet or the 3DS screen closed before it finished, or the 3DS page failed after it had drawn; read the charge before paying again |
| `PAYMENT_NOT_FOUND` | HTTP 404 from a charge, `getChargeState`, `awaitChargeState`, `getStatus` or `getPaymentOutcome`: the payment or its charge does not exist, or the session's token has no access to the payment |
| `PAYMENT_CHARGE_ALREADY_EXISTS` | HTTP 409 from a charge: the payment already has a charge, e.g. after a double tap; read it instead of charging again |
| `PAYMENT_DECLINED` | `awaitChargeState` saw the charge end `FAILED`; the charge is on `chargeState`, with `failReason` when the gateway sends one, which the message then repeats. A retry needs a new payment |
| `PAYMENT_TIMEOUT` | `awaitChargeState` saw the charge stay undecided (`REQUESTED`/`PROCESSING`/`UNKNOWN`, or `ACTION_REQUIRED` without a new address) for the whole `initialTimeoutMs`; the last state is on `chargeState`. Not a failure and not passed to `errorCallback`: read the state again or wait for the webhook on your backend |
| `VALIDATION_INVALID_INPUT` | Invalid input: an empty `paymentId` / `paymentSecret`, a card that fails the PAN / month / year / CVV rules in `encryptCardData`, a card form whose data is not valid, or `awaitChargeState` with a non-positive interval or timeout |
| `VALIDATION_CARD_FORM_EMPTY` | `submitCardForm` on a card form that holds no card: none is on screen, or all its fields are empty |
| `CONFIG_SDK_NOT_INITIALIZED` | `getInstance()`, and so any call on the instance, before `initialize`. Not `GopaySDK.isWalletAvailable()`, which answers `false` |
| `CONFIG_MISSING_CONTEXT` | A call that needs the Context and names no Activity, after the SDK was initialized through the deprecated `initialize(config)` only: `chargeWithWallet`, `handle3dsVerification`, `awaitChargeState` in `ThreeDSMode.AUTOMATIC`, or a card charge that has to derive the browser data |
| `CONFIG_INVALID_BASE_URL` | A `DEVELOPMENT` URL that is empty, not `http(s)`, or one the HTTP client refuses at `initialize` |
| `INTERNAL_UNEXPECTED_ERROR` | The card encryption failed after the key was fetched; the platform's exception is the `cause` |

```kotlin
try {
    session.charge(request)
} catch (e: GopaySDKException) {
    when (e.code) {
        GopayErrorCodes.AUTH_PAYMENT_TOKEN_EXPIRED -> refreshCredsFromBackend()
        GopayErrorCodes.NETWORK_NO_CONNECTION -> showOffline()
        else -> showGenericError(e)
    }
}
```

When the gateway answered with an error, `httpContext` carries the status and `gatewayError` its
error body (`error`, `message`, `detail`, each nullable); the gateway's `message` is also appended
to the exception's, e.g. `Failed to get Google Pay info: HTTP 409: <the gateway's message>`. The
raw body stays in `httpContext.responseBody`.

`chargeWithWallet` adds its own cases:

```kotlin
try {
    session.chargeWithWallet()
} catch (e: GopaySDKException) {
    when (e.code) {
        GopayErrorCodes.PAYMENT_GOOGLE_PAY_IN_PROGRESS -> Unit // a sheet is already open
        GopayErrorCodes.PAYMENT_METHOD_UNAVAILABLE -> hideGooglePayButton()
        GopayErrorCodes.PAYMENT_CANCELLED -> Unit // the user closed the sheet; not a failure
        else -> showGenericError(e) // PAYMENT_PROCESSING_FAILED and the charge's own errors
    }
}
```

Closing the Google Pay sheet without paying or the 3DS challenge before it returned throws
`PAYMENT_CANCELLED` (`PAYMENT_011`), and so does a challenge page that fails after it has started
rendering. The payment did not fail. From the Google Pay sheet nothing was charged; from the 3DS
challenge the charge was already sent, so read `getChargeState()` before offering to pay again. It
is not passed to `errorCallback`. A `CancellationException` comes only from cancelling the coroutine
that awaits the call: that closes the 3DS challenge and ends the call with it. A Google Pay sheet
already up stays until the user closes it, but the call ends at once; what the user does in the
sheet is discarded and nothing is charged. Do not catch `CancellationException` to detect a closed
sheet; rethrow it.

`GopayConfig.errorCallback` hears every `GopaySDKException` a public call of the SDK or of a
session throws, once per error, for central logging, on whatever thread the call ended on; the
two outcomes of a payment window, `PAYMENT_TIMEOUT` and `PAYMENT_CANCELLED`, and a
`CancellationException` stay out, and nothing that is not a `GopaySDKException` goes in, not an
exception you construct yourself. The rule is the same on iOS and spelled out at the top of
`ERROR_CODES.md`. It is not a substitute for catching the exception at the call.

Every code, with its causes and what to do about it, is in
[`sdk/docs/ERROR_CODES.md`](sdk/docs/ERROR_CODES.md). The codes are shared with the iOS SDK.

### After a network error

A `NETWORK_*` code means the request got no usable answer from the gateway, not that the payment
failed. What to do depends on the call that threw it.

- **`awaitChargeState` or `getChargeState`, after the charge call returned.** The charge reached
  the gateway and its result is not known yet. Read the state again with `getChargeState()` or
  `awaitChargeState` once the connection is back, and do not offer a new payment: the customer may
  already have paid. If the app cannot get through, your backend learns the result from the
  webhook.
- **The charge call itself** (`chargeWithEncryptedCard`, `chargeWithCardToken`,
  `chargeWithWallet`, `charge`). Before it sends the charge, the SDK fetches the browser data and,
  when the payment token has expired, a new token, so the error may come from before the charge
  went out.
  - **With an HTTP status** (`NETWORK_002` for a 4xx, `NETWORK_003` for a 5xx), the gateway
    answered, and its message says why. After a 5xx, read `getChargeState()` as well before
    anything else: the charge may exist. `PAYMENT_013` means a charge already exists on the payment:
    do not charge again, follow that charge with `awaitChargeState` or `getPaymentOutcome()`.
    `PAYMENT_012` means the payment does not exist for this session.
  - **Without an HTTP status** (`NETWORK_001`, `NETWORK_004`, `NETWORK_005`, `NETWORK_007`), the
    charge may not have gone out, or it reached the gateway and the answer was lost. Read
    `getChargeState()`: a charge state means the charge exists, so follow it as above;
    `PAYMENT_012` means no charge exists.

```kotlin
import cz.gopay.sdk.exception.GopayErrorCodes
import cz.gopay.sdk.exception.GopaySDKException
import cz.gopay.sdk.session.PaymentSession

/** Whether the payment has a charge, after the charge call ended with a NETWORK_* code. */
suspend fun chargeExists(session: PaymentSession): Boolean = try {
    session.getChargeState()
    true
} catch (e: GopaySDKException) {
    // No charge; anything else, such as still being offline, does not tell.
    if (e.code == GopayErrorCodes.PAYMENT_NOT_FOUND) false else throw e
}
```

`getPaymentOutcome()` answers the same question in one read and says more: `NOT_CHARGED` on a
payment that is `CREATED` or `PAYMENT_METHOD_CHOSEN` means no charge exists, `UNDECIDED` with a
`charge` that one exists and is still being decided, so follow it with `awaitChargeState`, and
`PAID`, `DECLINED` or `NOT_CHARGED` on a `CANCELED` or `TIMEOUTED` payment that the payment is over.

When no charge exists after a code without an HTTP status, charge again with the same JWE while it
is within its 10 minutes: no charge used it. `submitCardForm` empties the form once it has returned
the JWE, so this spares the user typing the card again. Charge on the same session if you have not
closed it, or on a new one started from the same payment id and payment secret. Keep the JWE until
a charge exists, and drop it then or once it has expired. Once the 10 minutes are over, or when the
gateway answered the charge with an error, have the user enter the card again.

## Shared API with iOS

Since 3.0 the two SDKs have one public API: the same names, the same shape of data and the same
behaviour, so an integration, or the React Native SDK built on both, reads the same on either
platform. The whole list is in [`sdk/docs/API_3_0.md`](sdk/docs/API_3_0.md). What still differs
is what the platform decides:

| Shared name | On Android | What it is |
| --- | --- | --- |
| `session.chargeWithCardToken(cardToken, browserData?, challengePreference?)` | optional `activity` to read the browser data from | a card token charge in one call |
| `session.chargeWithEncryptedCard(payload, browserData?, challengePreference?)` | optional `activity` to read the browser data from | a JWE charge in one call |
| `GopaySDK.isWalletAvailable()` | optional `info`, the wallet configuration of a payment | can the device pay with the platform wallet; never throws, `false` where the SDK cannot tell |
| `session.getWalletInfo()` | returns `GooglePayInfoResponse` | the wallet configuration for the payment |
| `session.chargeWithWallet(browserData?, challengePreference?)` | optional `activity` to open the sheet from | the managed wallet sheet and charge |
| `PaymentCardForm(formId)` + `submitCardForm(formId)` + `clearCardFormData(formId)` | — | the card form model |
| `submitCardFormWithMetadata(formId)`, `EncryptedCardPayloadWithMetadata` (`encryptedPayload`, `cardMetadata`), `CardMetadata`, `CardServiceType` | enum cases in capitals, `DEBIT`; iOS: `.debit` | the JWE with the card's metadata |
| `PaymentCardForm(validation)` with `HIDDEN`, `LIVE`, `ON_SUBMIT` | iOS: `.hidden`, `.live`, `.onSubmit` | the validation display modes |
| `PaymentCardForm(submitAttempted, onSubmitAttemptedChange)` | iOS: the `submitAttempted` binding | the flag of the "on submit" mode, which the host can raise and lower |
| `PaymentCardForm(allowsAutofill)`, off by default | — | whether autofill may fill and save the card number and expiry; never the CVV |
| `PaymentCardForm(onValidityChange)` | iOS: the `isValid` binding | whether the card in the form passes its validation, as it changes |
| `PaymentSessionApi` | an interface; a protocol on iOS | what an app replaces the session with in its tests |
| `GopaySDK.chargeReturnUrl` | — | the return address the challenge watches for when it is given none |
| `GopaySDKException.code`, `httpStatus` | the type is `GopaySDKError` on iOS | the error's code and the HTTP status behind it |

The response types of the wallet stay platform-specific (`GooglePayInfoResponse` here,
`GopayApplePayAppInfoResponse` on iOS). Neither platform needs the screen named: Android opens
from the Activity in front, iOS from the topmost view controller, and both let a call name it,
`activity` here and `presenting` there. What Android asks for on top is the Context, once, in
`GopaySDK.initialize(context, config)`. Units follow the platform too: `AwaitChargeOptions` and
`requestTimeoutMs` count milliseconds here, the iOS options and `requestTimeout` seconds, and
`handle3dsVerification` takes the redirect as a `String` here and as a `URL` on iOS. The errors
are the shared code contract above, with one rule for `errorCallback` on both.

## What changed in 3.2

3.2 adds to 3.1 and removes nothing. The same changes are in the iOS SDK unless a point says
otherwise.

- **The default request timeout is 30 seconds on both platforms.** `requestTimeoutMs` keeps its
  default of 30 000 here; the iOS SDK waited 60 seconds before.
- **The 3DS return URL is matched up to a boundary.** The challenge ends on the return URL or an
  address that continues it with `/`, `?`, `#` or `&`, no longer on any address that merely
  starts with it, such as `/return` for `/ret`.
- **The expiration and the CVV take the digits 0 to 9 only**, as the card number has since 3.1.
  `encryptCardData` refuses digits of other scripts in any field with `VALIDATION_007`.
- **`initialize` replaces the custom locales of the one before.** A code the new config's
  `customLocales` leaves out is removed, also with the same connection; until now it stayed until
  the app restarted. Locales added with `GopayLocales.register` stay.
- **A second start for a payment with a live session throws `AUTH_012` at once.**
  `startPaymentSession` asks for the existing session before the token request, so the second
  start sends nothing, and a wrong secret or a missing network no longer turn the answer into
  another error.
- **`clearCardFormData` works before `initialize`**, as `GopaySDK.clearCardFormData(formId)`, as
  it does on iOS.
- **A form leaving the screen with `submitAttempted` raised reports `false`.** The host hears it
  through `onSubmitAttemptedChange`, as it hears `false` from `onValidityChange`. A form the host
  stops driving carries on from the last value it showed. A submit raises the flag in `HIDDEN`
  too, as before; the iOS form now does the same.
- **The older of two forms under one `formId` is read again when the newer one leaves.** It
  hands the SDK the card it shows and reports its validity; until now it was ignored until it
  appeared again. A clear empties the covered form too.
- **One submit per form at a time.** A second `submitCardForm` or `submitCardFormWithMetadata`
  for a form whose submit is still running no longer encrypts again: it returns the first call's
  result. The form's fields take no edit while a submit runs.
- **The 3DS screen has a close button** in its top bar, which does what Back does (Android only;
  the iOS screen has had Cancel).
- **The form's default colors follow a switch to dark mode** also in an app that keeps its
  activity across it, as React Native and Expo apps do (Android only).
- **The payment token is renewed while five or more calls wait for it.** Until now the renewal
  could wait behind them for good (Android only).
- **A `+` in the 3DS fallback URL of a banking app link stays a `+`** (Android only).
- **The 3DS screen shows one bar, its own with the close button**, also for a host whose theme is
  a framework one with an action bar; that bar used to show above the challenge (Android only).
- **A pasted CVV keeps its digits.** One character that is not a digit used to drop the whole
  paste; now only that character is dropped, as in the expiration (Android only).

## What changed in 3.1

3.1 adds to 3.0 and removes nothing. The same two changes are in the iOS SDK.

- **Card metadata with the JWE.** `submitCardFormWithMetadata(formId)` returns the JWE together
  with what the gateway knows about the card: its scheme, whether it is a corporate card, its
  brand, debit or credit, the issuer and the issuer's country. `submitCardForm` is unchanged. See
  [Card metadata with the JWE](#card-metadata-with-the-jwe).
- **The card form checks the card brand.** The form accepts Visa, Visa Electron, Mastercard and
  Maestro. A card number of any other brand is refused like a number that fails the Luhn check,
  and the submit throws `VALIDATION_007`. This holds for `submitCardForm` too. `encryptCardData`
  is unchanged.

## What changed in 3.0

3.0 gives the iOS and Android SDKs one public API: the same names, the same shape of data and the
same behaviour, so an integration reads the same on both and the React Native SDK can sit on top
of either. The full list, the same for both SDKs, is in
[`sdk/docs/API_3_0.md`](sdk/docs/API_3_0.md); what to change in an app is in
[Migrating to 3.0](#migrating-to-30).

- **One set of names.** The config, the environment, the card form and its theme, the card data,
  the QR models and the return address have the same name on both platforms. A name that 2.x
  documented stays as a deprecated alias that points at the new one, so an integration written
  against 2.7 builds with warnings.
- **One shape of data.** Which fields of `PaymentDetails`, `QrPaymentDetails` and
  `PaymentInstrumentData` are optional follows the API, the same on both.
- **An empty card form has its own code.** `submitCardForm` on a form that holds no card throws
  `VALIDATION_008`; `VALIDATION_007` stays for a card that is not valid.
- **The "on submit" validation mode** has the same shape on both: a plain mode, and a
  `submitAttempted` flag on the form that the host can raise or lower itself.
- **`PaymentSessionApi`**, which `PaymentSession` implements, and public initializers of the
  response models, so an app can replace the session in its tests.
- **No Activity on every call.** `GopaySDK.initialize(context, config)` takes the Context once and
  the SDK follows the current Activity itself; in the calls that took an Activity it is optional
  now, as `presenting` is on iOS.
- The platform names of the wallet, `isGooglePayAvailable(...)`, `getGooglePayInfo()` and
  `chargeWithGooglePay(...)`, are deprecated in favour of `isWalletAvailable()`, `getWalletInfo()`
  and `chargeWithWallet(...)`.
- `requestTimeoutMs` is checked, and an API address that carries credentials is rejected.
- **Removed**: what was public only by accident or deprecated in 2.x. See
  [Migrating to 3.0](#migrating-to-30).

## What changed in 2.7

Nothing was removed or renamed, but two gateway answers have codes of their own now, and an
integration written against an earlier 2.x that matches them may notice:

- An HTTP 404 from a charge, `getChargeState`, `awaitChargeState` or `getStatus` throws
  `PAYMENT_012` (`PAYMENT_NOT_FOUND`) instead of `NETWORK_002`. `getHttpStatusCode()` is still 404,
  so a check on the status alone keeps working; one that also asks for `NETWORK_002` no longer
  matches.
- An HTTP 409 from a charge throws `PAYMENT_013` (`PAYMENT_CHARGE_ALREADY_EXISTS`) instead of
  `NETWORK_002`, with `getHttpStatusCode()` 409.
- `getPaymentOutcome()` reads the payment once and says whether it was paid, declined, not charged
  or is still undecided.

## What changed in 2.5

2.5 adds to the API without breaking it, and changes what an integration sees in a few places:

- `LIVE` validation shows a field's error once the user is done with the field: when it holds its
  full length and still fails, when the user has left it, or once a submit ran. Before, it showed
  the error from the first digit typed.
- Every `PaymentSession` method that sends a request, `getStatus`, `completeBrowserData`,
  `getQrPaymentInfo` and `awaitChargeState` among them, throws `AUTH_PAYMENT_SESSION_CLOSED` after
  `close()` before anything goes out, and a token that arrives after the close is not kept. Before,
  some of them still reached the gateway. `handle3dsVerification` still runs, as before.
- A half-typed card survives a rotation and other configuration changes, see
  [Rotation and process death](#rotation-and-process-death); the `android:configChanges`
  workaround is no longer needed for that.
- `PaymentCardForm(onValidityChange)` reports whether the card passes its validation as it changes.
- `GopaySDK.isWalletAvailable(context, environment, info?)` checks Google Pay without an SDK
  instance, before `initialize`.
- The CVV field is no longer announced as a password field, so password managers stop offering
  logins there; it stays masked on screen.
- `ERROR_CODES.md` says for every code whether a charge may exist after it and whether the call is
  safe to retry.

## What changed in 2.2

Besides the shared API, 2.2 changes what an integration sees on a few error paths:

- `IllegalArgumentException` is gone from the SDK's contract: an empty `paymentId` /
  `paymentSecret` in `startPaymentSession`, a card that fails validation in `encryptCardData`,
  a bad `Environment.DEVELOPMENT` URL and a Google Pay token `GooglePayHelper.parseGooglePayToken`
  cannot read are `GopaySDKException`s with `VALIDATION_INVALID_INPUT`, `CONFIG_INVALID_BASE_URL`
  and `PAYMENT_PROCESSING_FAILED`; a card encryption that fails is `INTERNAL_UNEXPECTED_ERROR`
  instead of an `IllegalStateException`.
- `CardEncryptionResult.Error.exception` is a `GopaySDKException` for a form that fails
  validation, and its message for an invalid form is
  `CardEncryptionResult.INVALID_CARD_FORM_DATA_MESSAGE` (`NO_CARD_DATA_MESSAGE` for an empty one
  is unchanged); that `VALIDATION_INVALID_INPUT` now reaches `errorCallback`, from every submit
  of the form.
- `errorCallback` hears every error a public call throws, once, where it leaves the SDK. It no
  longer hears an exception at construction: the inner cause of a wrapped error, an exception you
  build yourself, or `CONFIG_001` before `initialize`. Counts in your analytics change
  accordingly. It runs on the thread the failing call ended on, not necessarily the main thread.
- A failed `initialize` (`CONFIG_INVALID_BASE_URL`) leaves the SDK as an earlier `initialize` set
  it up, callback included.

## Migrating to 3.0

An integration written against 2.7 as this README described it builds against 3.0 with
deprecation warnings, apart from the short list under [Breaking](#breaking). Each warning names
the new symbol, so the renames are fix-its.

### Renamed

| 2.7 | 3.0 |
| --- | --- |
| `GopayConfig.debug` | `debugLoggingEnabled` |
| `Environment` | `GopayEnvironment` |
| `Environment.DEVELOPMENT(customUrl)` | `GopayEnvironment.DEVELOPMENT(baseUrl)` |
| `apiBaseUrl` on the config and the environment | `baseUrl` |
| `GopaySDKException.errorCode` | `code` |
| `getHttpStatusCode()` | `httpStatus` |
| `CardFormValidationDisplay` | `PaymentCardFormValidationDisplay` |
| `CardData` | `GopayCardData` |
| `PaymentCreateResponse` | `PaymentDetails` |
| `gwUrl` of the payment | `gatewayUrl` |
| `GopaySDK.CHARGE_RETURN_URL` | `GopaySDK.chargeReturnUrl` |
| `BankTransferRecipient` | `QrRecipient` |
| `RecipientBankAccount` | `QrRecipientBankAccount` |
| `BankAccountLocalDetails` | `QrLocalBankAccount` |
| `BankAccountInternationalDetails` | `QrInternationalBankAccount` |
| `RecipientAddress` | `QrRecipientAddress` |

The old names are deprecated aliases: they do exactly what the new names do. They leave in 4.0.

### Deprecated

The platform names of the wallet, in favour of the names both SDKs share since 2.2:
`GopaySDK.isGooglePayAvailable(activity, info)`, `PaymentSession.getGooglePayInfo()` and
`chargeWithGooglePay(activity, browserData, challengePreference)`; use `isWalletAvailable()`,
`getWalletInfo()` and `chargeWithWallet(browserData, challengePreference)`.

`GopaySDK.initialize(config)`; use `initialize(context, config)`, in `Application.onCreate`. With
it the Activity in `chargeWithWallet`, `chargeWithCardToken`, `chargeWithEncryptedCard`,
`handle3dsVerification`, `BrowserData.deviceDefault` and `AwaitChargeOptions` is optional, and
the calls of 2.7 that pass one keep compiling and keep using it while it is in front. Without it,
a call that names no Activity fails with `CONFIG_004`.

The two forms of the wallet check of 2.x, `isWalletAvailable(activity, info)` on the instance and
`GopaySDK.isWalletAvailable(context, environment, info)`; use the static
`GopaySDK.isWalletAvailable(info)`, which takes neither and never throws: before `initialize`
or without a Context it answers `false`.

### Removed

Public only by accident, or deprecated in 2.x. Nothing here has a replacement to move to, except
where one is named.

| Removed | Use instead |
| --- | --- |
| `currentToken()`, `invalidateToken()`, `reauthenticate()` on `PaymentSession` | Nothing: the session authenticates on its own |
| `ChargePaymentResponse.returnUrl` | The `callback.return_url` your backend created the payment with |
| `BrowserDataDetected` | Nothing: only the SDK reads it |
| `onEncryptionComplete`, `onFormReady`, `onValidationError`, `CardEncryptionResult`, `CardValidator.CardValidationResult` | `GopaySDK.submitCardForm(formId)` and `clearCardFormData(formId)`; the codes `VALIDATION_008` and `VALIDATION_007` instead of the message constants |
| `NetworkConfig`, `GopaySDK.sslSocketFactory` / `trustManager` / `certificatePinner` | Nothing: an app could not set them |
| `JsonUtils`, `Base64Utils`, `JwtUtils`, `UrlUtils`, the validators and visual transformations of the card form, `HelperText`, `formatExpirationDate` | Nothing: only the SDK used them |
| The deprecated `GopayErrorCodes` constants, except `CONFIG_MISSING_CONTEXT` (`CONFIG_004`), which the SDK throws from 3.0 on | Nothing: the SDK never threw them |
| `PaymentCreateRequest`, `PaymentCallback`, `AdditionalParam`, `CardFormUrl`, `InputFieldConfig.hasError` | Nothing: the SDK neither read nor sent them |
| `ApplePayHeader`, `PaymentCardInput.applePay` | Nothing: Apple Pay is paid through the iOS SDK |
| The `GopaySDKException` constructor of 2.0.0 and the `PaymentCardForm` signatures of 2.1.0 and 2.4.0, kept in the bytecode for hosts built against an older 2.x | Build the app against 3.0 |

### Breaking

What has to change before the app builds:

- `Environment` is `GopayEnvironment`; an alias cannot cover `Environment.SANDBOX`,
  `Environment.PRODUCTION` or `Environment.DEVELOPMENT(url)`.
- `QrPaymentDetails.recipient` is no longer optional.
- Three more shapes an alias cannot cover: `GopayConfig.copy(debug = …)`, `debug` named after
  more than one positional argument of the `GopayConfig` constructor, and
  `DEVELOPMENT(customUrl = …)` with the argument named. Use the new names.
- Code that tells an empty card form from an invalid one by the error's message: compare the
  code. An empty form is `VALIDATION_008`, an invalid one `VALIDATION_007`.
- Everything under [Removed](#removed).

```kotlin
// 2.7
} catch (e: GopaySDKException) {
    if (e.message == CardEncryptionResult.NO_CARD_DATA_MESSAGE) askForTheCardAgain()
}
// 3.0
} catch (e: GopaySDKException) {
    if (e.code == GopayErrorCodes.VALIDATION_CARD_FORM_EMPTY) askForTheCardAgain()
}
```

One change the compiler does not report: `submitCardForm` on an empty card form throws
`VALIDATION_008` where 2.x threw `VALIDATION_007`. Code that catches only `VALIDATION_007`
around `submitCardForm` still builds, without a warning, and an empty form then falls through to
whatever handles the other errors. Catch both codes where the form is submitted:

```kotlin
try {
    val jwe = GopaySDK.getInstance().submitCardForm()
    // charge with the JWE
} catch (e: GopaySDKException) {
    when (e.code) {
        // VALIDATION_008: no card was entered
        GopayErrorCodes.VALIDATION_CARD_FORM_EMPTY -> askForTheCard()
        // VALIDATION_007: the card is not valid, the form shows where
        GopayErrorCodes.VALIDATION_INVALID_INPUT -> showTheFormErrors()
        else -> throw e
    }
}
```

The default of `requestTimeoutMs` stays 30 seconds. A value the client cannot use, zero, negative
or out of range, falls back to that default when the config is built, so `requestTimeoutMs` reads
back the value in use, as on iOS, whose default is 30 seconds too since 3.2 (60 before).

## Migrating from 1.x

What 2.0 changes for code written against 1.x, in four parts: the error contract, card encryption,
the response enums and the card form theme.

### Error contract

| 1.x | 2.0 |
| --- | --- |
| A transport failure (offline, timeout, TLS) reached you bare (`IOException`) | `GopaySDKException` with `NETWORK_001`, `NETWORK_004`, `NETWORK_005` or `NETWORK_007`; the original error is the `cause` |
| An HTTP 5xx was `NETWORK_002` | `NETWORK_003` |
| Any failure of the token request in `startPaymentSession` was `AUTH_010` | `AUTH_010` only when the gateway turns the pair down (HTTP 400, 401 or 403); anything else keeps its `NETWORK_*` code |
| An unexpected failure while exchanging the payment credentials was `AUTH_010` | `INTERNAL_001` |
| A 2xx without a body was `AUTH_005` | `INTERNAL_003`, as a body the SDK cannot read |
| A Google Pay error or missing data was `PAYMENT_009` | Wallet unavailable: `PAYMENT_004`; any other failure: `PAYMENT_003`; `PAYMENT_009` only for a sheet already open |
| Closing the Google Pay sheet or the 3DS challenge threw `CancellationException` | `PAYMENT_CANCELLED` (`PAYMENT_011`); a `CancellationException` now comes only from cancelling your own coroutine, which also closes the 3DS challenge |
| `HttpErrorContext` had four properties | It gains `gatewayError`, the gateway's error body, as a fifth with a default; source that uses it compiles as before, only code compiled against 1.x has to be rebuilt |
| Codes in `GopayErrorCodes` that the SDK never throws | Deprecated: neither SDK throws them, and 3.0 removes them; ERROR_CODES marks each |
| `charge.returnUrl` was the address to pass `handle3dsVerification` | Deprecated: the charge response no longer carries `return_url`. Pass the `callback.return_url` your backend created the payment with |

### Card encryption

| 1.x | 2.0 |
| --- | --- |
| `getPublicEncryptionKey()`, `EncryptionService`, `Jwk`, `JweHeader` | Gone or internal: a key fetched ahead of time, or a JWE built outside the SDK, would carry the device's clock. Call `encryptCardData` or use `PaymentCardForm`. |

### Response enums

| 1.x | 2.0 |
| --- | --- |
| An exhaustive `when` over `ChargeState`, `ChargeActionType`, `Emv3dsState`, `CardScheme`, `PaymentState` or `Currency` | Each has an `UNKNOWN` constant for a value the gateway added later; add a branch; for a state, treat it as not final. |

### Card form theme

`PaymentCardFormTheme` in 2.0 is a new set of parameters. The composed `TextStyle` values are gone,
so every call site is a compile error rather than a silent change of appearance — deliberately, as
two parameters kept their names and changed their meaning.

| 1.x | 2.0 |
| --- | --- |
| `labelTextStyle` | `labelColor` + `labelFontSize` + `labelFontWeight` (+ `fontFamily`) |
| `inputTextStyle` | `inputTextColor` + `inputFontSize` + `inputFontWeight` |
| `errorTextStyle` | `errorTextColor` + `errorFontSize` |
| `helperTextStyle` | `helperTextColor` + `helperFontSize` |
| `placeholderTextStyle` | `placeholderColor` — only the color survives, and unset now means the host theme's `textColorHint`; the placeholder inherits the rest of the input typography |
| `loadingTextStyle` | removed without replacement; it was never rendered |
| `inputShape` | `inputBorderRadius: Dp` |
| `inputPadding` | `inputPaddingVertical` + `inputPaddingHorizontal` |
| `inputBorderColor`, `inputErrorBorderColor`, `inputBorderWidth` | same name, same default |
| `inputBackgroundColor` | same name; the default is `Color.Transparent` instead of `Color.White` |
| `fieldSpacing` (gap between the rows) | `groupSpacing` — **the meaning moved** |
| `groupSpacing` (gap between expiry and CVV) | `groupSpacing` — one value now covers both gaps |
| the hard-coded `4.dp` under a label | `fieldSpacing` — **the name is reused for a new meaning** |

Eight parameters that 2.0 carried in an earlier preview are gone again, because rendering them
would mean painting the field rather than asking the platform for it. Nothing replaces them:

| Removed | What it did |
| --- | --- |
| `inputBorderStyle` | Chose a bottom line instead of a border; every field is a box now |
| `inputBorderCollapse` | Merged the borders of neighbouring fields into one block |
| `focusRingWidth`, `focusRingColor` | Drew a ring outside the focused field |
| `focusGradientStart`, `focusGradientEnd` | Colored the focused field; nothing marks it now |
| `inputLetterSpacing` | Tracking of the entered text, dropped for parity with iOS |
| `inputLineHeight` | Never did anything on a single-line field |

The default form is close to the 1.x one, because both are simply the platform look: the same type
sizes, the same border and the same `12.dp` padding. Two things differ:

```kotlin
PaymentCardFormTheme(
    // 1.x painted the field white, which broke on a dark background
    inputBackgroundColor = Color.White
)
```

The second is not a value: `groupSpacing` is one parameter for both gaps, so it cannot hold the old
pair (`2.dp` between the rows, `16.dp` between expiry and CVV). It keeps `16.dp`, so the gap between
the rows grows from `2.dp` to `16.dp`.

One behaviour changes as well: the label of an invalid field stays in `labelColor` instead of
turning red, which is what the hosted form does too.

## Example app

A demo app that fakes the merchant backend and exercises every session operation lives in
[`app/`](app/) — see [`app/README.md`](app/README.md) for setup and a walkthrough.

Its gateway and merchant values are not in the repository: put them in `local.properties` in the
repo root, then run the app from Android Studio or with `./gradlew :app:installDebug`.

## Security notes

- Neither the `payment_secret` nor the JWT is ever written to disk. Both live in memory inside
  `PaymentSession` and are wiped on `close()`. The SDK no longer reads or writes
  `SharedPreferences`.
- The merchant public key is not cached: it is fetched for every encryption and never stored.
- With `GopayConfig.debugLoggingEnabled` on, the SDK logs its HTTP traffic, bodies included, to Logcat under
  the `okhttp.OkHttpClient` tag. The `Authorization` header, `payment_secret`, the JWT, card
  tokens, the card JWE, the Google Pay payment data, the customer's e-mail and phone number and
  the first digits of the card number in the BIN lookup are masked. Keep `debugLoggingEnabled`
  off in release builds.
- `PaymentCardForm` sets `FLAG_SECURE` on the window it is drawn in, a dialog or a Material3
  `ModalBottomSheet` included, to block screenshots and screen recording of card data; the same
  flag leaves the app's preview in Recents blank while the form is shown. It does so
  unless your app is debuggable (`android:debuggable`, as in a debug build), independent of
  `GopayConfig.debugLoggingEnabled`, and takes the flag off when the form leaves. A window that already had the
  flag keeps it. One nesting is not covered: a sheet or dialog with the form opened from another
  dialog inherits the flag from that dialog, so set `SecureFlagPolicy.SecureOn` on the sheet, or
  `FLAG_SECURE` on the dialog under it, yourself.
- Card data lives in memory only while the form needs it: the form state is cleared after a
  successful encryption and when the form leaves the composition (PCI DSS 4.0.1, req. 3.3.1).
  It is deliberately kept after a *failed* encryption so the user can retry without retyping.
  `GopayCardData`'s `toString()` is masked, so a stray log never prints the PAN or CVV. JVM strings
  cannot be securely overwritten, so clearing releases the references rather than zeroing bytes.
- Network: both built-in environments are HTTPS. The SDK sets no cleartext policy of its own, so
  your manifest decides it; a `DEVELOPMENT` gateway on `http://` needs cleartext allowed there.
  The SDK declares the `INTERNET` permission itself.
- Certificate pinning is **not available from the public API**: `GopayConfig` has no pinning
  field, and the unused parameters that could have carried one inside the SDK left in 3.0.
  Exposing it needs an API change.

### What your app must do

A checklist for a secure release. The same list, in the same order, is in the iOS SDK's README.

- **Ship release builds with debug off.** Set `debugLoggingEnabled = BuildConfig.DEBUG`, as
  [2. Initialize](#2-initialize) does, so no release build logs its gateway traffic to Logcat.
- **Use the SDK as released.** Do not fork or patch it. Security fixes reach your app only
  through released versions, so keep the dependency current.
- **Know what third-party keyboards and accessibility services see.** Keyboards and
  accessibility services from other developers see what is typed into any app, the card form
  included, and on Android neither the SDK nor your app can turn them off. The form asks keyboards
  not to learn from the card fields and masks the CVV on screen (see
  [The card form](#the-card-form)); take that as a request that well-behaved keyboards and
  services honour, not as a guarantee. What is in your hands: do not read the card fields through
  accessibility APIs or an input method of your own.
- **Tell your customers about the operational data.** The SDK sends GoPay diagnostic data
  that you reflect in your privacy notice and in the Play Console's Data safety form, see
  [Operational data](#operational-data).

### Google Play and PCI DSS

- The card form and Google Pay take payment details in your app. What you declare in the Play
  Console's Data safety form is yours to decide, see Google's
  [Declare your app's data use](https://developer.android.com/guide/topics/data/collect-share),
  User payment info under Financial info in particular.
- Google Play's [Payments policy](https://support.google.com/googleplay/android-developer/answer/9858738)
  says when Google Play's billing must and must not be used; physical goods and services are paid
  outside it, which is what the SDK is for.
- According to the GoPay guide
  ([PCI DSS scope](https://api-docs.gopay.com/en/docs/01-security.md)), an integration where the
  GoPay SDK collects and encrypts the card and your code handles only the resulting JWE or card
  token qualifies for SAQ-A. The guide says your code must not collect card data itself or build
  the JWE: the GoPay client SDK is the only supported source of a JWE. `PaymentCardForm` is that
  integration. `encryptCardData` with a card your own code collected is not, see
  [Programmatic](#programmatic).

## Operational data

The SDK sends GoPay basic diagnostic data about its own behaviour: which SDK operation ran, the
HTTP status it got back, how long it took, what the request and response said (redacted, see
below), and, when the SDK raises an error, the SDK's own error code and message. This is always on.
There is no switch and nothing to configure, because a signal produced only by the merchants who
opted in describes those merchants rather than the SDK. The debug log flag does not change what is
sent; with it on, the SDK logs one line per event, its type and name, without its content.

Alongside those it reports the lifecycle around a payment: the SDK being initialized, a payment
session starting and closing, the card form appearing and disappearing, and the 3DS verification
screen being opened, with the verification page's address but none of its parameters. Each step of
a Google Pay payment is reported as it happens (the sheet opening, the authorization, the charge
being sent and its outcome, or the sheet being closed without paying), and so is the answer to
whether the device can pay with Google Pay. Every event carries the SDK version, the platform, which
payment method and flow it belongs to, the id of the payment being paid, your `clientId`, a random
id for the app process, the event's position among those the app process sent, and your app's
package name. The position runs across every `initialize` in the process, where the browser SDK
numbers the events of a browser tab. The package name is known from `initialize(context, config)`
on, so the initialization event carries it too; after the deprecated `initialize(config)` it is
known only from the first time the SDK is handed a `Context` (the card form or an activity you
pass in), and the initialization event carries it empty.

Every event also carries the time on the device's own clock (`client_time`), so a report that
arrives late can be told from one that happened late. And when a report fails to leave the
device, offline or answered with an error, the SDK counts it and sends the running total with the
next event that does arrive (`unsent`), so a gap in the numbering of the events can be told to
have been lost before reaching GoPay or after.

Some events describe something your customer did rather than something the SDK did. One is that
they submitted the card form, or authorised in the Google Pay sheet, and how long the form had been
on screen before they did. The others say how far they got with the card form: that they started
(and whether a field arrived whole, as a paste, rather than being typed), that the card became
valid and how long after the start, which errors the form found and what raised them (a submit,
typing, or leaving a field, whether or not your form shows them), that `submitCardForm` was called
and whether the card was complete then, and one summary per visit with the counts and timings of
all of it and how the visit ended: `submit` when the encrypted payload was made, sent before the
SDK empties the form; `encrypt-error` when the last submit failed to encrypt and nothing was typed
after; `unmount` when the form left the screen otherwise. A customer who types into the emptied
form again or submits it, a second card after a declined one, starts a new visit with its own
summary; its times still count from when the form became ready, not from the start of that visit.

What those carry is the state of each field (empty, partial or complete), the error codes
(`required`, `pattern`), counts and times. Never a field's contents, a keystroke, the length of an
entry or a digit count, nothing derived from the card data, not even the length of the encrypted
payload. They exist because they are the only points between "the form appeared" and "a charge
was attempted", so without them a customer who gave up at the form and a charge that failed to
fire are the same silence.

**What it never contains.** Card numbers, CVV, the encrypted card payload, card tokens, wallet
payment data, `payment_secret`, access tokens, credentials, 3DS or ACS redirect parameters, and
personal data such as e-mail, phone, name, address or IBAN. Request and response bodies are
redacted on the device before they are sent, and not by a field list alone: every field whose name
marks it as a secret, a token, card or wallet data, a redirect or personal data is replaced with
`[redacted]`; the payment instrument of a charge is dropped whole, whatever its fields are called;
every text value that survives is still stripped of PAN-shaped digit runs, token-shaped strings,
e-mail addresses and query strings; and each body is cut at 2 000 characters. Request paths are
sent as templates (`/payments/{id}/charge`) rather than as the URLs actually called, error messages
are the SDK's own text with the same scrub, and the token request reports only the form it sent,
never the token that came back. The BIN lookup behind `submitCardFormWithMetadata` is reported
without its request, and with its answer only for a 2xx response, so the first digits of a card
number are not in the data either. The payment id itself is sent as its own field: it is what
ties the events of one checkout together, and it identifies a payment rather than a person.

**What it does contain that concerns you.** Every request carries the device's IP address, as any
HTTP request does, and GoPay keeps it with the data, together with the SDK's own User-Agent (which
names the SDK and its version, not the device or the person) and your app's package name. The
data is therefore pseudonymised personal data, not anonymous. GoPay processes it under legitimate
interest to keep the payment integration working and diagnosable. When a payment session starts,
the SDK sends GoPay the languages set on the device, and GoPay records them with the payment
together with the IP address the request came from.

**What you should do.** Reflect this in your own privacy notice: you are the controller for your
checkout, and your customers' data is being processed in your app. In the Play Console's Data
safety form the declaration is yours: this is diagnostic data, shared with GoPay, not linked to the
user's identity. The reports go to `https://lx.gopay.com` (production) or
`https://lx.sandbox.gopay.com` (sandbox); a `DEVELOPMENT` environment sends none. TLS settings meant
for the gateway, a custom trust manager or certificate pinning, do not apply to these reports.

Delivery is fire-and-forget: each report gives up after 10 seconds, nothing is retried, nothing is
stored on the device, and a failed one is counted but never shown or thrown. Nothing here can delay
or fail a payment. Six separate caps limit how much one payment session can produce (API reports,
lifecycle markers, Google Pay steps and card form summaries, errors, card form steps, and card form
field errors), so a flood of any single kind cannot crowd out the others.
The caps start over with every payment session, because the SDK lives as long as your app, not as
long as one checkout. Unit or integration tests of your own that initialize the SDK against the
sandbox send real reports to the sandbox ingest, like any other run of the SDK.

## Testing

```bash
./gradlew :sdk:testDebugUnitTest
```

Requires `local.properties` (see [Requirements](#requirements)). `:sdk:jacocoTestReport` is wired
as a `finalizedBy` of the test task, so a coverage report is generated automatically afterwards:
`sdk/build/reports/jacoco/jacocoTestReport/jacocoTestReport.xml` plus a browsable
`.../jacocoTestReport/html/index.html`.

To check the whole project compiles, including the demo app:

```bash
./gradlew :app:assembleDebug
```

### Replacing the session in tests

`PaymentSession` implements `PaymentSessionApi`, which has every call an integration makes on a
session. Let your code depend on `PaymentSessionApi`, hand it the real session in the app and
your own implementation in tests. The response models have public initializers, so the fake can
return any answer; `PaymentOutcome` takes the `outcome` and the `payment`, and its `charge` is
still the one in the payment.

```kotlin
// The app's code knows the session only as the interface.
class Checkout(private val session: PaymentSessionApi) {
    suspend fun resultText(): String = when (session.getPaymentOutcome().outcome) {
        PaymentOutcome.Outcome.PAID -> "Paid"
        PaymentOutcome.Outcome.DECLINED -> "Declined"
        PaymentOutcome.Outcome.NOT_CHARGED -> "Not charged"
        PaymentOutcome.Outcome.UNDECIDED -> "Waiting"
    }
}

// In the app:  Checkout(GopaySDK.getInstance().startPaymentSession(...))
// In a test:   Checkout(FakeSession())
class FakeSession : PaymentSessionApi {
    override val paymentId = "p1"

    override suspend fun getPaymentOutcome() = PaymentOutcome(
        outcome = PaymentOutcome.Outcome.PAID,
        payment = PaymentDetails(
            id = paymentId, orderNumber = "ORD-1", state = PaymentState.PAID, amount = 1000,
            currency = Currency.CZK, customer = PaymentCustomer(email = "jan@example.com"),
            gatewayUrl = "https://gw.example/p1",
            charge = ChargePaymentResponse(id = "ch1", state = ChargeState.SUCCEEDED)
        )
    )

    // …the other calls of the interface, each returning what the test needs.
}

@Test
fun `a paid payment reads as paid`() = runBlocking {
    assertEquals("Paid", Checkout(FakeSession()).resultText())
}
```

The SDK's own tests do the same in
`app/src/test/java/com/gopay/example/FakePaymentSessionTest.kt`, with a fake that implements the
whole interface.

## Releasing

A release is started by hand on `master`; semantic-release picks the version from the commit
messages and tags it. Every release tag that reaches the GitHub mirror is published to Maven
Central by a GitHub Actions workflow. See [`sdk/docs/PUBLISHING.md`](sdk/docs/PUBLISHING.md).

The tag creates the GitHub release on its own: the `GitHub release` workflow names it after the
version and takes its notes from `CHANGELOG.md` at the tag. To create one for an older tag, or to
rewrite its notes, run the workflow by hand with that tag.

## Contributing

This SDK and the [iOS SDK](https://github.com/gopaycommunity/gopay-ios-sdk)
are one product with one public API (see [Shared API with iOS](#shared-api-with-ios)).
A change to the public API, the error codes, the request and response models or the demo app gets
the same change in the iOS SDK; a difference that stays is a deliberate one and is written down
in both READMEs.

- The error codes (`AUTH_*`, `PAYMENT_*`, …, listed in
  [`sdk/docs/ERROR_CODES.md`](sdk/docs/ERROR_CODES.md)) are a contract shared by both SDKs and
  the React Native SDK on top of them. A code is never added, renamed or given another meaning on
  one platform only.
- The source of truth for the gateway API is GoPay's
  [OpenAPI specification](https://api-docs.gopay.com/spec/en/payments.yaml) with the
  [API documentation](https://api-docs.gopay.com/en/api). The
  `Payments.yaml` in this repository is an old copy; do not rely on it for hosts, scopes or
  schemas.
- The card form is built on the platform's own controls (Compose text fields). Custom
  drawing does not belong in the SDK; theming is a choice on top of the native default.

## License

MIT, see [`LICENSE`](LICENSE). The published POM declares the same.
