# Gopay SDK Test App

Demo app that exercises every public surface of the GoPay Android SDK from a real device or
emulator.

## What it covers

- Simulating the **merchant backend** in-app (`MerchantBackendSimulator`): creating a payment with
  merchant `client_credentials` to get the `payment_id` + `payment_secret` pair, and tokenizing a
  JWE via `POST /cards/tokens`. In a real integration both belong on your server.
- Starting a `PaymentSession` from that pair, or from a pair you paste in.
- Reading payment status, charge state, Google Pay info and QR payment info through the session.
- Encrypting card data into a JWE via `PaymentCardForm`, including live form-locale switching.
- Charging via a card token (`chargeWithCardToken`), the encrypted card directly
  (`chargeWithEncryptedCard`), or managed Google Pay (`chargeWithGooglePay`), each with 3DS
  handling.

## Prerequisites

- JDK 17 or newer (Gradle 8.7, AGP 8.6)
- Android SDK Platform 35 (`compileSdk = 35`)
- A device or emulator, `minSdk = 24`
- `local.properties` in the repo root with `sdk.dir` and the demo keys below

## Running

Open the repo in Android Studio, fill in `local.properties`, and run the `app` configuration.

From the CLI:

```bash
./gradlew :app:installDebug
```

## Configuration

The demo reads these from `local.properties` in the repo root (gitignored). A `-P` project
property of the same name takes precedence. Missing keys are empty and the build still succeeds.

```properties
gopay.demo.baseUrl=
gopay.demo.clientId=
gopay.demo.shareableKey=
gopay.demo.clientSecret=
gopay.demo.goid=
```

Leave `gopay.demo.baseUrl` empty to use the SDK's sandbox host. The sandbox or production gateway
URL makes the badge read **Sandbox** or **Production**; any other URL reads as **Development**.
A value runs to the end of the line, so no trailing `# comment`.

Gateway hosts: sandbox `https://gw.sandbox.gopay.com/gp-gw/api/4.0/`, production
`https://gate.gopay.com/gp-gw/api/4.0/`.

The badge is a read-only indicator. The environment is fixed for the whole run, so point the demo
somewhere else by editing `local.properties` and launching again.

Under it, on the main screen:

- **3DS challenge on charge** picks the `challengePreference` every charge sends.
- **Payment amount** picks what every payment of both surfaces charges: 1 Kč (default) or
  1 000 Kč. The checkout's demo discount follows it. With 1 000 Kč and a card GoPay marks for a
  challenge, `4111 1111 1111 1111` or `5443 2280 0024 0128` (12/28, 123), the sandbox can show the
  3DS challenge; it may still let the payment through without one (see
  [Testing on the sandbox](../README.md#testing-on-the-sandbox) in the SDK README). Only the
  sandbox offers the choice; against production or a development gateway every payment is 1 Kč.

`gopay.demo.clientSecret` is a merchant secret, used only by the simulated backend. A real app
never carries one.

## SDK source

The demo builds against the `:sdk` module in this repo, which development and CI use. Set
`gopay.sdk.source=released` (`-P` or `local.properties`) to build it against the published
`cz.gopay:sdk` at `sdk.version` from `sdk/gradle.properties` instead. See
[Demo app](../README.md#demo-app) in the top-level README, also for trying an unreleased build.

## Typical flow in the test screen

The screen is split into four numbered sections. Sections 3 and 4 appear once a session is live.

1. Tap **Developer sandbox** on the main screen.
2. **1. Merchant backend (simulated)** — tap **Create payment on "server"**. Creates a 1 CZK
   payment (amount `100`, in minor units), or a 1 000 Kč one when **Payment amount** on the main
   screen says **1 000 Kč (3DS)**, and fills in the `payment_id` / `payment_secret` fields
   and `return_url`, the address the payment was created with, which 3DS verification watches for.
3. **2. Payment session** — tap **Start session**. Auth happens eagerly, so bad credentials fail
   here. A "Session live: …" row with a **Close** button appears.
4. **3. Operations** —
   - **Get status** to confirm the payment.
   - Then charge it one of three ways:
     - **Get test card token (server)** tokenizes the built-in test card `4444…4448` (12/28),
       fills the `card_token` field and copies it to the clipboard, then **Charge a payment**.
     - **Get Google Pay info**, then **Charge with Google Pay** (real device with Google Pay
       configured).
     - Or section 4 below, to charge an encrypted card with no tokenization round-trip.
   - A 3DS redirect URL in the charge response enables **Handle 3DS verification**, which opens
     the managed WebView. The gateway does not always answer the charge with the action: when it
     does not, the console polls `getChargeState()` once a second for 20 seconds and enables the
     button as soon as the action turns up, so the challenge window is not lost to hand-refreshing.
     A poll that fails is logged and the watch carries on. After the verification returns, the
     gateway still answers `PROCESSING` for a while, so the console polls the same way until the
     charge reaches `SUCCEEDED` or `FAILED`, with the same cap. The link stays armed after a
     failed or dismissed verification, so the same challenge can be retried.
   - **Get charge state** to read the final state.
   - **Get QR payment info** for the bank-transfer/QR variant.
5. **4. Card form → JWE** — pick a theme from the **Theme** dropdown and a form language from the
   **Locale** dropdown, fill in the card, and tap **Encrypt card → JWE**. Then **Charge with
   encrypted card (JWE)**. **Encrypt card → JWE + metadata** makes the same JWE with
   `submitCardFormWithMetadata` and logs what the gateway knows about the card, or
   `cardMetadata: no metadata`. **Card details (BIN lookup)** submits the card form with
   `submitCardFormWithMetadata` and shows what the gateway knows about the card, corporate or not
   first; the form is emptied as by any submit, and the JWE is not used.
6. Tap **Close** in section 2 when done.

The **Theme** dropdown applies one of the themes in
[`ThemeShowcase.kt`](src/main/java/com/gopay/example/ThemeShowcase.kt). `Dark` and `Red` are the
two presets the web card form ships with, written out parameter for parameter with the web's
names; the iOS demo carries the same two with the same values, so a parameter can be read off both
and checked against the web. `Default` is the SDK's own theme, which styles nothing and takes the
host theme's colors.

Every step logs its result, or a structured `GopaySDKException`, into the **Response** card. The
card is cleared on each new action, so every line is mirrored to Logcat under the `GopayDemo` tag
and a finished run can still be read back. Each charge also logs the `browser_data` it sent, with
the `ip` and `accept_header` the SDK fetched from the gateway for it; the address is cut to its
first two groups.

## Code references

- App entry: [`ExampleApplication.kt`](src/main/java/com/gopay/example/ExampleApplication.kt)
- Demo configuration: [`DemoConfig.kt`](src/main/java/com/gopay/example/DemoConfig.kt)
- Simulated backend: [`MerchantBackendSimulator.kt`](src/main/java/com/gopay/example/MerchantBackendSimulator.kt)
- Main menu: [`MainActivity.kt`](src/main/java/com/gopay/example/MainActivity.kt)
- Test screen: [`SDKTestActivity.kt`](src/main/java/com/gopay/example/SDKTestActivity.kt)
- Checkout demo: [`CheckoutDemoActivity.kt`](src/main/java/com/gopay/example/CheckoutDemoActivity.kt)

For SDK API details see the top-level [README.md](../README.md).
