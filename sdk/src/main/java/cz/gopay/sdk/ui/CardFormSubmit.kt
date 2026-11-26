package cz.gopay.sdk.ui

import cz.gopay.sdk.GopaySDK
import cz.gopay.sdk.exception.GopayErrorCodes
import cz.gopay.sdk.exception.GopaySDKException
import cz.gopay.sdk.model.CardMetadata
import cz.gopay.sdk.model.EncryptedCardPayloadWithMetadata
import cz.gopay.sdk.model.GopayCardData
import cz.gopay.sdk.telemetry.GwLoggerTelemetry
import cz.gopay.sdk.telemetry.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The submit of a [PaymentCardForm], the body behind [GopaySDK.submitCardForm]: reads the SDK's
 * copy of the form, tells the form a submit ran, validates, encrypts with [encrypt], and empties
 * the form once the JWE exists. Reports no error: the public call it runs inside does. Reports the card form
 * steps of the submit: the press and the errors it found, before anything is checked, then how
 * the encryption ended, the visit's summary when the JWE was made or a failure the summary will
 * carry if nothing is typed after it. A cancellation is neither.
 *
 * One submit runs per form. A call for a form whose submit is still running reads nothing,
 * encrypts nothing, tells the form and the operational data nothing, and returns that submit's
 * JWE or throws its error (a copy, which the call reports itself); see [submitForm].
 *
 * @param formId the form to read, or the most recently active one when null.
 * @param encrypt `GopaySDK.encryptCardData` in production; a stub in tests.
 * @throws GopaySDKException [GopayErrorCodes.VALIDATION_CARD_FORM_EMPTY] when no form is on
 *         screen or the form is empty, [GopayErrorCodes.VALIDATION_INVALID_INPUT] when what it
 *         holds fails validation; then whatever [encrypt] throws.
 */
internal suspend fun submitCardForm(formId: String?, encrypt: suspend (GopayCardData) -> String): String =
    submitForm(
        formId,
        GwLoggerTelemetry.CARD_FORM_FLOW,
        withMetadata = false,
        run = { card -> encrypt(card) },
        outcome = { jwe -> SubmitOutcome.Encrypted(jwe, metadata = null) },
        // A submit with metadata that runs already: its JWE alone.
        join = { encrypted -> encrypted.jwe }
    )

/**
 * The body behind [GopaySDK.submitCardFormWithMetadata]: [submitCardForm] with the card's
 * metadata looked up beside the encryption. Both start together and the result is returned once
 * both have ended, so a slow lookup can hold the result back, up to its own limit of 3 seconds
 * from the start.
 *
 * The lookup decides nothing: whatever it does, [lookUp] answers null and the JWE is returned.
 * An encryption that fails cancels the lookup and throws what [submitCardForm] would throw, with
 * the card left in the form. A cancellation of the caller ends both and leaves the card too, also
 * when only the lookup is still running. The form is validated, reported and emptied exactly as
 * there.
 *
 * A call that joins a running submit of the same form takes its JWE. It takes the metadata too
 * when that submit looked it up; when that one is a plain [submitCardForm], it looks the metadata
 * up itself from the first eight digits of the card the JWE was made from, beside the wait, by
 * the same rules, and cancels the lookup when that submit fails.
 *
 * @param lookUp `CardMetadataLookup.lookUp` in production, which keeps its own time limit and
 *        throws nothing but the caller's cancellation; given the card number, it sends only
 *        the first eight digits.
 */
internal suspend fun submitCardFormWithMetadata(
    formId: String?,
    encrypt: suspend (GopayCardData) -> String,
    lookUp: suspend (cardNumber: String) -> CardMetadata?
): EncryptedCardPayloadWithMetadata =
    submitForm(
        formId,
        GwLoggerTelemetry.CARD_FORM_WITH_METADATA_FLOW,
        withMetadata = true,
        run = { cardData ->
            coroutineScope {
                val metadata = async { lookUpQuietly(lookUp, cardData.cardPan) }
                val jwe = try {
                    encrypt(cardData)
                } catch (e: Throwable) {
                    // The scope would cancel the lookup on its own once this failure leaves it;
                    // said here because it is the rule: no JWE, no lookup.
                    metadata.cancel()
                    throw e
                }
                EncryptedCardPayloadWithMetadata(encryptedPayload = jwe, cardMetadata = metadata.await())
            }
        },
        outcome = { result -> SubmitOutcome.Encrypted(result.encryptedPayload, result.cardMetadata) },
        join = { encrypted -> EncryptedCardPayloadWithMetadata(encrypted.jwe, encrypted.metadata) },
        lookUpWhileJoining = { bin -> lookUpQuietly(lookUp, bin) }
    )

/**
 * [lookUp] that never fails the submit: whatever it throws answers null, except the submit's own
 * cancellation, which goes on.
 */
private suspend fun lookUpQuietly(
    lookUp: suspend (cardNumber: String) -> CardMetadata?,
    cardNumber: String
): CardMetadata? = try {
    lookUp(cardNumber)
} catch (e: CancellationException) {
    // The submit's own cancellation goes on. One from anywhere else is a lookup that did not
    // answer, and never the submit's failure.
    currentCoroutineContext().ensureActive()
    null
} catch (e: Throwable) {
    // The production lookup throws no failure; one is never the submit's anyway.
    null
}

/**
 * The submit both public calls share; [flow] is what the operational data calls this one.
 *
 * A call claims the form or finds its submit running, in one step under the store's lock. Only
 * a call that did not find one running reports the press, with the errors the form shows, and
 * raises the flag: a claimed submit runs [run] and empties the form once the JWE exists, a
 * refused one throws its validation error, so every such call gets its own. A call that found a
 * submit running reports nothing, waits for it and answers with [join], or with its error; a
 * submit that was cancelled left the card in the form, so the call starts over. Claiming first
 * keeps two calls from two threads, a React Native bridge calls off the main thread, from both
 * reporting a press for one submit.
 *
 * @param withMetadata whether this call looks the metadata up, which a call joining it takes.
 * @param outcome what a call joining this one gets of its result.
 * @param join this call's result from a running submit's JWE and the metadata: the running
 *        submit's when it looked it up, else what [lookUpWhileJoining] found.
 * @param lookUpWhileJoining for a call that wants the metadata: looks it up from the first eight
 *        digits of the card, beside the wait for a running submit that does not look it up
 *        itself; cancelled when that submit fails or is cancelled.
 */
private suspend fun <T> submitForm(
    formId: String?,
    flow: String,
    withMetadata: Boolean,
    run: suspend (GopayCardData) -> T,
    outcome: (T) -> SubmitOutcome.Encrypted,
    join: (SubmitOutcome.Encrypted) -> T,
    lookUpWhileJoining: (suspend (bin: String) -> CardMetadata?)? = null
): T {
    while (true) {
        val running = when (val claim = CardFormStore.claimSubmit(formId, withMetadata)) {
            is SubmitClaim.Join -> claim.running
            is SubmitClaim.Refused -> {
                reportPress(claim.formId, claim.data)
                throw invalidCardForm(claim.data)
            }
            is SubmitClaim.Claimed -> {
                reportPress(claim.formId, claim.data)
                return runClaimed(claim.formId, flow, claim, run, outcome)
            }
        }
        val joined = joinRunning(running, join, lookUpWhileJoining)
        if (joined != null) return joined.value
        // The running submit was cancelled and left the card in the form: start over.
    }
}

/**
 * The press of a submit of its own, form [id] holding [data]: reported with the validity the
 * pay button was pressed on and the errors it found, whether or not the form shows them, and the
 * form's flag raised, before the submit runs or throws.
 */
private fun reportPress(id: String?, data: CardFormData?) {
    val steps = CardFormStore.steps(id)
    steps?.submitRequested()
    CardFormStore.submitAttempted(id)
    steps?.submitted { (data ?: CardFormData()).progress() }
}

/** Runs a submit that claimed form [id], and hands its end to whoever waits for it. */
private suspend fun <T> runClaimed(
    id: String,
    flow: String,
    claim: SubmitClaim.Claimed,
    run: suspend (GopayCardData) -> T,
    outcome: (T) -> SubmitOutcome.Encrypted
): T {
    val running = claim.running
    val steps = CardFormStore.steps(id)
    var ended: SubmitOutcome = SubmitOutcome.Abandoned
    try {
        val result = try {
            run(claim.card)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            steps?.encryptFailed()
            ended = SubmitOutcome.Failed(e)
            throw e
        }
        // That the user submitted and the payload exists, timed from the form's ready: nothing about
        // the card, the JWE or its length.
        Telemetry.current?.submit("card-form", GwLoggerTelemetry.Method.CARD, "card", flow = flow)
        // The visit ends here, with its summary, before the form is emptied.
        steps?.encrypted()
        // Only clear after encryption succeeded: on failure (e.g. key fetch offline) the user
        // shouldn't have to retype the card; authorization hasn't happened yet. Clearing also
        // empties the fields the form still shows, so the card does not outlive the JWE made
        // from it (PCI DSS 4.0.1, req. 3.3.1).
        CardFormStore.clear(id)
        ended = outcome(result)
        return result
    } finally {
        // Out of the store first, so a call that has to start over finds the form free.
        CardFormStore.endSubmit(id, running)
        running.outcome.complete(ended)
    }
}

/**
 * Waits for [running] and answers as [join] says; null when it was cancelled, so the caller
 * starts over. Its failure is thrown again as a copy, which the public call reports as its own.
 */
private suspend fun <T> joinRunning(
    running: RunningSubmit,
    join: (SubmitOutcome.Encrypted) -> T,
    lookUpWhileJoining: (suspend (bin: String) -> CardMetadata?)?
): Joined<T>? = coroutineScope {
    // Only a plain submit leaves the metadata to the call that joins it.
    val lookup = lookUpWhileJoining
        ?.takeUnless { running.withMetadata }
        ?.let { look -> async { look(running.bin) } }
    when (val ended = running.outcome.await()) {
        is SubmitOutcome.Encrypted ->
            Joined(join(if (lookup == null) ended else SubmitOutcome.Encrypted(ended.jwe, lookup.await())))
        is SubmitOutcome.Failed -> {
            lookup?.cancel()
            throw ended.error.forAnotherCall()
        }
        SubmitOutcome.Abandoned -> {
            lookup?.cancel()
            null
        }
    }
}

/** A result a joining call got, told apart from the none of a cancelled running submit. */
private class Joined<T>(val value: T)

/**
 * The error of a running submit as a call that joined it throws it: a copy, so the public call
 * it runs inside reports it once more, as two calls report two errors. Anything that is not the
 * SDK's own error is thrown as it is.
 */
private fun Throwable.forAnotherCall(): Throwable = when (this) {
    is GopaySDKException -> GopaySDKException(
        code = code,
        message = message ?: "",
        cause = cause,
        httpContext = httpContext,
        additionalData = additionalData,
        chargeState = chargeState
    )
    else -> this
}

/**
 * The error for a form that cannot be submitted. An all-empty form has a code of its own,
 * [GopayErrorCodes.VALIDATION_CARD_FORM_EMPTY]: it is the expected state right after a successful
 * encryption cleared the fields, and hosts key their "enter the card again" prompt on it. The
 * iOS SDK throws the same two codes with the same two messages.
 */
internal fun invalidCardForm(data: CardFormData?): GopaySDKException =
    if (data == null || data.isEmpty) {
        GopaySDKException(code = GopayErrorCodes.VALIDATION_CARD_FORM_EMPTY, message = NO_CARD_DATA_MESSAGE)
    } else {
        GopaySDKException(code = GopayErrorCodes.VALIDATION_INVALID_INPUT, message = INVALID_CARD_FORM_DATA_MESSAGE)
    }

/**
 * The message of a submit with no form on screen or with an all-empty one, typically after the
 * SDK cleared the fields following a successful encryption. Mirrors the iOS SDK's, word for word.
 */
internal const val NO_CARD_DATA_MESSAGE =
    "No card form data available. Please use PaymentCardForm to enter card data."

/** The message of a submit of a form whose data fails validation. Mirrors the iOS SDK's. */
internal const val INVALID_CARD_FORM_DATA_MESSAGE =
    "Card form data is invalid. Please check all fields."
