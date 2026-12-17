package com.gopay.example

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.gopay.example.ui.theme.ExampleAppTheme
import cz.gopay.sdk.GopaySDK
import cz.gopay.sdk.exception.GopayErrorCodes
import cz.gopay.sdk.exception.GopaySDKException
import cz.gopay.sdk.locales.GopayLocales
import cz.gopay.sdk.model.BrowserData
import cz.gopay.sdk.model.GopayCardData
import cz.gopay.sdk.model.ChargePaymentResponse
import cz.gopay.sdk.model.ChargeState
import cz.gopay.sdk.model.deviceDefault
import cz.gopay.sdk.model.EncryptedCardPayloadWithMetadata
import cz.gopay.sdk.model.QrCodeFormat
import cz.gopay.sdk.session.AwaitChargeOptions
import cz.gopay.sdk.session.PaymentSession
import cz.gopay.sdk.ui.PaymentCardFormValidationDisplay
import cz.gopay.sdk.ui.PaymentCardForm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Logcat tag the console mirrors to. */
private const val LOG_TAG = "GopayDemo"

/**
 * How long the console watches a charge, for a 3DS action after a charge and for a terminal
 * state after a 3DS verification, before giving up.
 */
private const val CHARGE_POLL_INTERVAL_MS = 1_000L
private const val CHARGE_POLL_ATTEMPTS = 20

/** SUCCEEDED and FAILED are the states the gateway does not leave again. */
private val ChargeState.isTerminal: Boolean
    get() = this == ChargeState.SUCCEEDED || this == ChargeState.FAILED

class SDKTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            // The fixed palette of the other screens, not the wallpaper's (dynamicColor), and a
            // background of its own, so the console reads in dark mode too.
            ExampleAppTheme(dynamicColor = false) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    SDKTestScreen()
                }
            }
        }
    }
}

@Composable
fun SDKTestScreen() {
    var paymentId by remember { mutableStateOf("") }
    var paymentSecret by remember { mutableStateOf("") }
    var session by remember { mutableStateOf<PaymentSession?>(null) }
    var cardToken by remember { mutableStateOf("") }
    var jwe by remember { mutableStateOf("") }
    var pending3dsUrl by remember { mutableStateOf<String?>(null) }
    // The callback.return_url the payment was created with; handle3dsVerification watches for it.
    // Blank leaves the SDK waiting for GopaySDK.chargeReturnUrl.
    var returnUrl by remember { mutableStateOf("") }
    var responseText by remember { mutableStateOf("Ready.") }
    var busyLabel by remember { mutableStateOf<String?>(null) }

    val isBusy = busyLabel != null
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current

    fun log(text: String) {
        // The secret and the customer's contacts never reach the box or Logcat, whatever a
        // response or an error message carries.
        val message = DemoRedaction.hide(text)
        // Mirrored to Logcat because the response box is cleared on every new action, which loses
        // the trail exactly when a run needs reconstructing afterwards.
        Log.i(LOG_TAG, message)
        responseText = if (responseText == "Ready." || responseText.isEmpty()) message
                       else "$responseText\n\n$message"
    }

    /**
     * What the console prints of a charge besides its id and state: why it failed, and the card
     * the gateway names, when the answer carries them. The iOS console prints the whole response,
     * these fields included.
     */
    fun chargeDetails(resp: ChargePaymentResponse): String = buildString {
        resp.failReason?.let { append("\nFail reason: $it") }
        resp.paymentInstrument?.details?.let { card ->
            card.maskedPan?.let { append("\nCard: $it") }
            card.scheme?.let { append("\nScheme: $it") }
        }
    }

    fun run(label: String, block: suspend () -> Unit) {
        // Taken on the tap itself, not in the coroutine: a second tap can land before the buttons
        // have redrawn disabled, and finds the label held.
        if (busyLabel != null) return
        busyLabel = label
        coroutineScope.launch {
            responseText = ""
            try {
                block()
            } catch (e: GopaySDKException) {
                if (e.code == GopayErrorCodes.PAYMENT_CANCELLED) {
                    log("Closed before it finished [${e.code}]: ${e.message}")
                    return@launch
                }
                log("Error [${e.code}]: ${e.message}" +
                    e.chargeState?.let { "\nCharge ${it.id} ended ${it.state}" + chargeDetails(it) }.orEmpty() +
                    e.httpContext?.let { "\nHTTP ${it.statusCode} ${it.requestMethod} ${it.requestUrl}" +
                        (it.responseBody?.takeIf { b -> b.isNotEmpty() }?.let { b -> "\n${b.take(300)}" } ?: "") }.orEmpty())
            } catch (e: CancellationException) {
                // The screen's own scope going away, never the user closing a sheet.
                throw e
            } catch (e: Exception) {
                log("Error: ${e.message}")
            } finally {
                busyLabel = null
            }
        }
    }

    /**
     * The device data the gateway forwards to the issuer, which weighs it when deciding between
     * a frictionless approval and a 3DS challenge. Completed through the session the way the
     * charge would complete it, logged, and then passed explicitly, so the console shows exactly
     * what went out rather than a second guess at it. The charge sees every field set and does
     * not ask the gateway a second time.
     */
    suspend fun browserDataForCharge(s: PaymentSession): BrowserData {
        val data = s.completeBrowserData(BrowserData.deviceDefault())
        log("// browser_data sent with this charge\nuser_agent: ${data.userAgent}\nlanguage: ${data.language}, timezone: ${data.timezone}\nscreen: ${data.screenWidth}x${data.screenHeight}, color_depth: ${data.colorDepth}\nip: ${maskIp(data.ip)}\naccept_header: ${data.acceptHeader}")
        return data
    }

    /**
     * Polls `getChargeState()` once a second, up to [CHARGE_POLL_ATTEMPTS] times, until [until]
     * accepts a poll; whether one was accepted. What gets logged is the predicate's business, so
     * each watch prints only what it is looking for. A poll that fails does not end the watch:
     * the states the callers wait for appear in windows only tens of seconds long, and giving
     * up on the first transient error is how the tester loses them.
     */
    suspend fun watch(s: PaymentSession, until: (poll: Int, resp: ChargePaymentResponse) -> Boolean): Boolean {
        repeat(CHARGE_POLL_ATTEMPTS) { attempt ->
            delay(CHARGE_POLL_INTERVAL_MS)
            val resp = try {
                s.getChargeState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("// poll ${attempt + 1} failed, still watching: ${e.message}")
                return@repeat
            }
            if (until(attempt + 1, resp)) return true
        }
        return false
    }

    /**
     * Watches a charge for a 3DS action when the charge response did not carry one.
     *
     * The gateway usually does answer the charge with the action, but not always: it can arrive
     * a couple of seconds later and then only through `getChargeState()`. That is why the
     * callers check the response first and fall back to this. Without it the tester has to race
     * the gateway by hand, and the challenge window is only tens of seconds long.
     */
    suspend fun watchForAction(s: PaymentSession) {
        // An action that stays the same is logged once, not on each of up to 20 reads.
        var shownAction: String? = null
        val found = watch(s) { poll, resp ->
            val action = resp.action
            if (action != null) {
                val described = "Action: ${action.actionType} (${action.state})\nRedirect: ${action.redirectUrl ?: "N/A"}"
                if (described != shownAction) {
                    log("// poll $poll -> ${resp.state}\n$described")
                    shownAction = described
                }
            }
            when {
                action?.redirectUrl != null -> {
                    pending3dsUrl = action.redirectUrl
                    log("3DS required — tap \"Handle 3DS verification\" now, the window is short.")
                    true
                }
                // An action without an address to open is nothing to tap yet: watching on, the
                // address can still come with a later read.
                resp.state.isTerminal -> {
                    val ending = if (action == null) "no action" else "an action without redirect_url"
                    log("// poll $poll -> ${resp.state}, $ending" + chargeDetails(resp))
                    true
                }
                else -> false
            }
        }
        if (!found) log("No action after $CHARGE_POLL_ATTEMPTS polls; charge still in flight.")
    }

    /**
     * Watches a charge for its terminal state after a 3DS verification returned.
     *
     * The gateway still answers PROCESSING right after the WebView comes back, and the final
     * state can take a minute to appear, so a single read after the return reports an in-flight
     * charge as the outcome.
     */
    suspend fun watchForFinalState(s: PaymentSession) {
        val found = watch(s) { poll, resp ->
            log("// poll $poll -> ${resp.state}" + if (resp.state.isTerminal) chargeDetails(resp) else "")
            resp.state.isTerminal
        }
        if (!found) log("No terminal state after $CHARGE_POLL_ATTEMPTS polls; charge still in flight, tap \"Get charge state\" later.")
    }

    /**
     * Runs one of the charge calls and reports it the way every charge button needs it reported.
     *
     * The three buttons differ only in which call they make; everything around it, including
     * clearing the dead 3DS link before charging and falling back to the watch, has to happen
     * the same way each time, so it lives here rather than in three copies that can drift.
     *
     * @param callLabel how the call is named in the console line, e.g. `chargeWithCardToken()`.
     */
    suspend fun chargeAndReport(
        callLabel: String,
        s: PaymentSession,
        charge: suspend () -> ChargePaymentResponse
    ) {
        // A new charge supersedes any earlier one, so the previous 3DS link is dead.
        pending3dsUrl = null
        val response = charge()
        val actionInfo = response.action?.let {
            "Action: ${it.actionType} (${it.state})\nRedirect: ${it.redirectUrl ?: "N/A"}"
        } ?: "Action: none"
        log("// $callLabel -> ChargePaymentResponse\nCharge ID: ${response.id}\nState: ${response.state}${chargeDetails(response)}\n$actionInfo")
        response.action?.redirectUrl?.let { pending3dsUrl = it }
        if (pending3dsUrl == null) watchForAction(s)
        else log("3DS required — tap \"Handle 3DS verification\" to continue.")
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // Edge to edge: keeps the console clear of the status bar, the navigation bar and the
            // keyboard, which would otherwise cover the title and the buttons.
            .safeDrawingPadding()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            "GoPay SDK",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )

        // === SECTION 1: MERCHANT BACKEND (SIMULATED) ===
        SectionCard("1. Merchant backend (simulated)") {
            Text(
                "In production your server does this with merchant credentials and returns " +
                "the pair below. Here it's simulated in-app so the demo is self-contained.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            DemoButton("Create payment on \"server\"", enabled = !isBusy) {
                run("Create payment") {
                    val created = MerchantBackendSimulator.createPayment(amount = DemoAmount.effective().minorUnits, currency = "CZK")
                    paymentId = created.paymentId
                    paymentSecret = created.paymentSecret
                    returnUrl = created.returnUrl
                    // The secret goes into the field below and nowhere else: a console is copied around.
                    log("// merchant backend created a payment of ${DemoAmount.effective().minorUnits} hellers\npayment_id: ${created.paymentId}\npayment_secret: ${DemoRedaction.HIDDEN}, filled into the field below\nreturn_url: ${created.returnUrl}")
                }
            }
            LabeledField("payment_id", paymentId, enabled = !isBusy) { paymentId = it }
            LabeledField("payment_secret", paymentSecret, enabled = !isBusy) { paymentSecret = it }
            LabeledField("return_url", returnUrl, enabled = !isBusy) { returnUrl = it }
        }

        // === SECTION 2: PAYMENT SESSION ===
        SectionCard("2. Payment session") {
            DemoButton(
                if (session == null) "Start session" else "Restart session",
                enabled = !isBusy && paymentId.isNotBlank() && paymentSecret.isNotBlank()
            ) {
                run("Start session") {
                    session?.close()
                    // Everything of the old session goes before the call: a start that throws would
                    // otherwise leave the closed session behind, every operation answering
                    // AUTH_013 and "Session live" showing the old payment, and its 3DS link, card
                    // token and JWE armed for the next tap. iOS drops the same.
                    session = null
                    pending3dsUrl = null
                    cardToken = ""
                    jwe = ""
                    val started = GopaySDK.getInstance().startPaymentSession(
                        paymentId = paymentId.trim(),
                        paymentSecret = paymentSecret.trim()
                    )
                    session = started
                    log("// startPaymentSession() — eager auth OK\npayment_id: ${paymentId.trim()}\nscope: ${PaymentSession.DEFAULT_SCOPE}")
                }
            }
            if (session != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Session live: ${session!!.paymentId}",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall
                    )
                    TextButton(onClick = {
                        session?.close()
                        session = null
                        pending3dsUrl = null
                        cardToken = ""
                        jwe = ""
                        log("Session closed.")
                    }, enabled = !isBusy) { Text("Close") }
                }
            }
        }

        // === SECTIONS 3 & 4: only visible when session exists ===
        val s = session
        if (s != null) {

            // === SECTION 3: OPERATIONS ===
            SectionCard("3. Operations") {
                DemoButton("Get status", enabled = !isBusy) {
                    run("Get status") {
                        val resp = s.getStatus()
                        val chargeInfo = resp.charge?.let { "Charge ID: ${it.id}\nCharge state: ${it.state}" } ?: "Charge: none"
                        log("// getStatus() -> PaymentDetails\nState: ${resp.state}\nID: ${resp.id}\nAmount: ${resp.amount} ${resp.currency}\n$chargeInfo")
                    }
                }

                DemoButton("Get wallet (Google Pay) info", enabled = !isBusy) {
                    run("Get wallet info") {
                        // The names shared with iOS; the Google Pay names are deprecated aliases
                        // of the same calls. Without info, isWalletAvailable asks for the gateway's
                        // default methods in the environment the SDK config implies.
                        val defaultAvailable = GopaySDK.isWalletAvailable()
                        val resp = s.getWalletInfo()
                        val available = GopaySDK.isWalletAvailable(resp)
                        log("// isWalletAvailable() -> $defaultAvailable\n// getWalletInfo() -> GooglePayInfoResponse\nEnvironment: ${resp.environment}\nMerchant: ${resp.paymentDataRequest.merchantInfo.merchantName}\nCurrency: ${resp.paymentDataRequest.transactionInfo.currencyCode}\nAmount: ${resp.paymentDataRequest.transactionInfo.totalPrice}\n// isWalletAvailable(info) -> $available")
                    }
                }

                DemoButton("Charge with wallet (Google Pay)", enabled = !isBusy) {
                    run("Charge with wallet") {
                        chargeAndReport("chargeWithWallet()", s) {
                            s.chargeWithWallet(
                                browserData = browserDataForCharge(s)
                            )
                        }
                    }
                }

                DemoButton("Get test card token (server)", enabled = !isBusy) {
                    run("Get test card token") {
                        val testCard = GopayCardData(
                            cardPan = "4444444444444448",
                            expMonth = "12",
                            expYear = "28",
                            cvv = "123"
                        )
                        val jwe = GopaySDK.getInstance().encryptCardData(testCard)
                        val token = MerchantBackendSimulator.tokenizeCard(jwe)
                        cardToken = token
                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                            .setPrimaryClip(ClipData.newPlainText("card_token", token))
                        log("// test card 4444…4448 (12/28) tokenized on \"server\"\ncard_token: $token\n(filled into the field below + copied to clipboard)")
                    }
                }

                LabeledField(
                    "card_token (from server-side tokenization)",
                    cardToken,
                    enabled = !isBusy
                ) { cardToken = it }

                DemoButton(
                    "Charge a payment",
                    enabled = !isBusy && cardToken.isNotBlank()
                ) {
                    run("Charge payment") {
                        chargeAndReport("chargeWithCardToken()", s) {
                            s.chargeWithCardToken(
                                cardToken = cardToken.trim(),
                                browserData = browserDataForCharge(s),
                                challengePreference = DemoChallenge.preference
                            )
                        }
                    }
                }

                DemoButton("Get charge state", enabled = !isBusy) {
                    run("Get charge state") {
                        val resp = s.getChargeState()
                        val actionInfo = resp.action?.let {
                            "Action: ${it.actionType} (${it.state})\nRedirect: ${it.redirectUrl ?: "N/A"}"
                        } ?: "Action: none"
                        log("// getChargeState() -> ChargePaymentResponse\nState: ${resp.state}\nCharge ID: ${resp.id}${chargeDetails(resp)}\n$actionInfo")
                        resp.action?.redirectUrl?.let { pending3dsUrl = it }
                    }
                }

                DemoButton("Await charge state", enabled = !isBusy) {
                    run("Await charge state") {
                        // The SDK's own polling: one read a second, the 3DS challenge opened by
                        // the SDK itself for each new redirect, PAYMENT_006 for FAILED and
                        // PAYMENT_007 when the charge does not move within 30 s. The manual
                        // 3DS link is dropped first: the SDK opens the challenge from here on.
                        pending3dsUrl = null
                        val resp = s.awaitChargeState(
                            AwaitChargeOptions(
                                returnUrl = returnUrl.trim().ifEmpty { null },
                                onStateChange = { log("// awaitChargeState poll -> ${it.state}") },
                                onActionRequired = { log("// 3DS required, the SDK opens it: $it") }
                            )
                        )
                        log("// awaitChargeState() -> ChargePaymentResponse\nState: ${resp.state}\nCharge ID: ${resp.id}${chargeDetails(resp)}")
                    }
                }

                DemoButton(
                    "Handle 3DS verification",
                    enabled = !isBusy && pending3dsUrl != null
                ) {
                    run("Handle 3DS verification") {
                        val url = pending3dsUrl ?: return@run
                        // Cleared only once the verification returned: after a failed or
                        // dismissed one the link stays armed, so the same challenge can be
                        // tried again, which the SDK describes as the right answer to a
                        // challenge that never opened.
                        s.handle3dsVerification(
                            url,
                            returnUrl.trim().ifEmpty { null }
                        )
                        pending3dsUrl = null
                        val finalState = s.getChargeState()
                        log("// getChargeState() after 3DS -> ChargePaymentResponse\nState: ${finalState.state}\nCharge ID: ${finalState.id}${chargeDetails(finalState)}")
                        if (!finalState.state.isTerminal) watchForFinalState(s)
                    }
                }

                DemoButton("Get QR payment info", enabled = !isBusy) {
                    run("Get QR payment info") {
                        val resp = s.getQrPaymentInfo(QrCodeFormat.PNG)
                        val formats = listOfNotNull(
                            resp.qrCode.spayd?.let { "SPAYD" },
                            resp.qrCode.paybysquare?.let { "PayBySquare" },
                            resp.qrCode.sepa?.let { "SEPA" },
                            resp.qrCode.mnbQr?.let { "MNB" }
                        )
                        log(buildString {
                            appendLine("// getQrPaymentInfo(format: .png) -> QrPaymentDetails")
                            appendLine("Amount: ${resp.amount} ${resp.currency}")
                            appendLine("Recipient: ${resp.recipient.name ?: "N/A"}")
                            resp.recipient.bankAccount?.local?.let {
                                appendLine("Account: ${it.accountNumber}/${it.bankCode}")
                                appendLine("Variable symbol: ${it.variableSymbol}")
                            }
                            resp.recipient.bankAccount?.international?.let {
                                appendLine("IBAN: ${it.iban ?: "N/A"}")
                                appendLine("BIC: ${it.bic ?: "N/A"}")
                            }
                            append("QR formats: ${formats.joinToString(", ").ifEmpty { "none" }}")
                        })
                    }
                }
            }

            // === SECTION 4: CARD FORM → JWE ===
            SectionCard("4. Card form → JWE") {
                Text(
                    "Card data is JWE-encrypted on the device using the public key from GET " +
                    "/cards/public-key. Send the JWE to your backend for POST /cards/tokens, or " +
                    "charge the encrypted card directly below — no tokenization round-trip.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                CardFormSection(
                    isBusy = isBusy,
                    onError = { log("Error: $it") },
                    onCardDetails = { result ->
                        // The JWE stays unused: its length only says the encryption ran.
                        log(
                            "// Card details: submitCardFormWithMetadata() -> " +
                                "JWE of ${result.encryptedPayload.length} characters, not used\n" +
                                "// " + CardMetadataText.line(result.cardMetadata)
                        )
                    },
                    onJweWithMetadata = { result ->
                        jwe = result.encryptedPayload
                        // The same JWE as below, with what the gateway knows about the card.
                        log(
                            "// submitCardFormWithMetadata(\"$CONSOLE_CARD_FORM_ID\") -> JWE of " +
                                "${result.encryptedPayload.length} characters, filled into the field below\n" +
                                "// " + CardMetadataText.line(result.cardMetadata)
                        )
                    }
                ) { encrypted ->
                    jwe = encrypted
                    // The encrypted card is not printed either; its length says the encryption ran.
                    log("// submitCardForm(\"$CONSOLE_CARD_FORM_ID\") -> JWE of ${encrypted.length} characters, filled into the field below")
                }

                LabeledField(
                    "JWE (from on-device card encryption)",
                    jwe,
                    enabled = !isBusy
                ) { jwe = it }

                DemoButton(
                    "Charge with encrypted card (JWE)",
                    enabled = !isBusy && jwe.isNotBlank()
                ) {
                    run("Charge with encrypted card") {
                        // Charge the encrypted card directly — no POST /cards/tokens round-trip.
                        chargeAndReport("chargeWithEncryptedCard()", s) {
                            s.chargeWithEncryptedCard(
                                payload = jwe.trim(),
                                browserData = browserDataForCharge(s),
                                challengePreference = DemoChallenge.preference
                            )
                        }
                    }
                }
            }
        }

        // === RESPONSE SECTION ===
        SectionCard("Response") {
            busyLabel?.let { label ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(label, style = MaterialTheme.typography.bodySmall)
                }
            }
            SelectionContainer {
                Text(
                    responseText,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
fun DemoButton(
    label: String,
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        colors = if (destructive) ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error
        ) else ButtonDefaults.buttonColors()
    ) {
        Text(label)
    }
}

@Composable
fun LabeledField(label: String, value: String, enabled: Boolean = true, onChange: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

/** The id the console's `PaymentCardForm` is composed with and `submitCardForm` reads. */
private const val CONSOLE_CARD_FORM_ID = "console-card"

/**
 * The card form the way an integration uses it since 2.2: the form keeps the card under
 * [CONSOLE_CARD_FORM_ID], shows its own localized validation errors as the user types, and the
 * button below asks `GopaySDK.submitCardForm(formId)` for the JWE, the same call as on iOS. The
 * second button asks `submitCardFormWithMetadata(formId)` for the JWE with the card's metadata.
 */
@Composable
fun CardFormSection(
    isBusy: Boolean,
    onError: (String) -> Unit,
    onJweWithMetadata: (EncryptedCardPayloadWithMetadata) -> Unit,
    onCardDetails: (EncryptedCardPayloadWithMetadata) -> Unit,
    onJwe: (String) -> Unit
) {
    // The "Card details" panel: unset until the first lookup, then its rows, empty for no metadata.
    var cardDetails by remember { mutableStateOf<List<CardMetadataText.Row>?>(null) }
    var isProcessing by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()

    // Selected form locale; null follows the SDK/device default (which falls back to Czech).
    var selectedLocale by remember { mutableStateOf<String?>(null) }
    var localeMenuExpanded by remember { mutableStateOf(false) }

    // The iOS demo carries the same themes with the same values, so a parameter can be compared
    // side by side.
    var themeName by remember { mutableStateOf(ThemeShowcase.names.first()) }
    var themeMenuExpanded by remember { mutableStateOf(false) }
    val theme = remember(themeName) { ThemeShowcase.theme(themeName) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Theme selector — apply one of the demo's themes to the form.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Theme:", style = MaterialTheme.typography.bodyMedium)
            Box {
                OutlinedButton(onClick = { themeMenuExpanded = true }) { Text(themeName) }
                DropdownMenu(expanded = themeMenuExpanded, onDismissRequest = { themeMenuExpanded = false }) {
                    ThemeShowcase.names.forEach { name ->
                        DropdownMenuItem(
                            text = { Text(name) },
                            onClick = { themeName = name; themeMenuExpanded = false }
                        )
                    }
                }
            }
        }

        // Locale selector — switch the language of the form labels/placeholders live.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Locale:", style = MaterialTheme.typography.bodyMedium)
            Box {
                OutlinedButton(onClick = { localeMenuExpanded = true }) {
                    Text(selectedLocale ?: "System default")
                }
                DropdownMenu(expanded = localeMenuExpanded, onDismissRequest = { localeMenuExpanded = false }) {
                    DropdownMenuItem(
                        text = { Text("System default") },
                        onClick = { selectedLocale = null; localeMenuExpanded = false }
                    )
                    GopayLocales.availableCodes().forEach { code ->
                        DropdownMenuItem(
                            text = { Text(code) },
                            onClick = { selectedLocale = code; localeMenuExpanded = false }
                        )
                    }
                }
            }
        }

        PaymentCardForm(
            locale = selectedLocale,
            theme = theme,
            // The form shows the locale's own error messages under a field as soon as it holds
            // something invalid; the host reads nothing back.
            validation = PaymentCardFormValidationDisplay.LIVE,
            formId = CONSOLE_CARD_FORM_ID,
            // Placed straight into the section card, the way the iOS example sits in its grey box.
            // The screen's 16dp and the card's 16dp put the fields 32dp from the screen edge under
            // the Default theme, which leaves formPadding at none; Dark and Red set it to 16.
            modifier = Modifier.fillMaxWidth()
        )

        // Both buttons submit the same form; [call] is the SDK call the tapped one makes.
        fun submit(call: suspend () -> Unit) {
            // Taken on the tap, like the console's run(): a second tap before the button
            // redraws disabled would encrypt again.
            if (isProcessing || isBusy) return
            isProcessing = true
            coroutineScope.launch {
                errorMessage = null
                try {
                    // Validates the form, fetches the public key, encrypts, and empties the
                    // form on success. VALIDATION_008 names an empty form, VALIDATION_007
                    // an invalid one.
                    call()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: GopaySDKException) {
                    errorMessage = "[${e.code}] ${e.message}"
                } catch (e: Exception) {
                    errorMessage = "Unexpected error: ${e.message}"
                } finally {
                    errorMessage?.let(onError)
                    isProcessing = false
                }
            }
        }

        Button(
            onClick = { submit { onJwe(GopaySDK.getInstance().submitCardForm(CONSOLE_CARD_FORM_ID)) } },
            modifier = Modifier.fillMaxWidth(),
            enabled = !isProcessing && !isBusy
        ) {
            if (isProcessing) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text("Encrypting…")
                }
            } else {
                Text("Encrypt card → JWE (submitCardForm)")
            }
        }

        // The same submit with the card's metadata beside the JWE; null metadata is a normal answer.
        OutlinedButton(
            onClick = {
                submit { onJweWithMetadata(GopaySDK.getInstance().submitCardFormWithMetadata(CONSOLE_CARD_FORM_ID)) }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !isProcessing && !isBusy
        ) {
            Text("Encrypt card → JWE + metadata (submitCardFormWithMetadata)")
        }

        // What the gateway knows about the card, corporate or not first. The JWE the call returns
        // is not used; the form empties as after any submit.
        OutlinedButton(
            onClick = {
                submit {
                    val result = GopaySDK.getInstance().submitCardFormWithMetadata(CONSOLE_CARD_FORM_ID)
                    cardDetails = CardMetadataText.panel(result.cardMetadata).orEmpty()
                    onCardDetails(result)
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !isProcessing && !isBusy
        ) {
            Text("Card details (BIN lookup)")
        }
        cardDetails?.let { CardDetailsPanel(it) }

        errorMessage?.let { Text("Error: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

/**
 * The address as the run's protocol may carry it: the first two groups stay, so the log can be
 * matched against the gateway's records, and the rest is replaced, so the log does not name the
 * tester's network. `null` reads as such, because a missing address is the finding.
 */
private fun maskIp(ip: String?): String {
    if (ip == null) return "null"
    val separator = if (ip.contains(':')) ':' else '.'
    val groups = ip.split(separator)
    if (groups.size < 3) return ip
    return groups.take(2).joinToString(separator.toString()) +
        separator + groups.drop(2).joinToString(separator.toString()) { "x" }
}

/**
 * The card's metadata as rows, label on the left and value on the right, the corporate row
 * first and in bold, its YES in the accent color; [rows] empty says there is no metadata.
 */
@Composable
private fun CardDetailsPanel(rows: List<CardMetadataText.Row>) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("Card details", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            if (rows.isEmpty()) {
                Text(CardMetadataText.NO_METADATA_PANEL, style = MaterialTheme.typography.bodyMedium)
            }
            rows.forEach { row ->
                // The label keeps its own width; a long value, an issuer's full name above all,
                // wraps beside it, aligned to the end, as on iOS.
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        row.label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (row.emphasized) FontWeight.Bold else null
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        row.value,
                        modifier = Modifier.weight(1f),
                        textAlign = TextAlign.End,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (row.emphasized) FontWeight.Bold else null,
                        color = if (row.emphasized && row.value == "YES") {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    )
                }
            }
        }
    }
}

