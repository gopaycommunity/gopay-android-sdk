package cz.gopay.sdk.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Whether a submit was attempted on a [PaymentCardForm] since its fields were last emptied, the
 * flag [PaymentCardFormValidationDisplay.ON_SUBMIT] and [PaymentCardFormValidationDisplay.LIVE]
 * read.
 *
 * The host may drive it: when it passes the form a `submitAttempted`, that value is the flag, as
 * the host's binding is on iOS, and the SDK asks for a change through `onSubmitAttemptedChange`.
 * When it passes none, the form keeps the flag here.
 *
 * The form's own flag is kept while the host drives it too, and follows what the form shows
 * (see [follow]): a host that stops passing a value hands the form the last value it showed, and
 * one that starts passing a value overrides it at once. Neither change is reported.
 *
 * @param initial the flag a form parked across a configuration change left behind.
 */
internal class SubmitAttemptedFlag(initial: Boolean = false) {

    /** The form's own flag: the whole truth without a host value, a shadow of it with one. */
    private var own by mutableStateOf(initial)

    /** The flag as the form shows it: [host] when the host drives it, the form's own otherwise. */
    fun value(host: Boolean?): Boolean = host ?: own

    /**
     * What the SDK last reported to a host that drives the flag, and the value the host passed
     * then. Until the host passes another value, the report is what the SDK compares with: the
     * host's answer arrives only with the next composition, and a clear in the same frame as a
     * submit would otherwise compare with the value from before the submit and report nothing,
     * leaving the host's flag up on an empty form. The iOS form reads its binding live.
     */
    private var reported: Boolean? = null
    private var hostWhenReported: Boolean? = null

    /** The flag as the SDK compares it: [value], or what it reported while the host has not answered. */
    private fun valueForSdk(host: Boolean?): Boolean =
        reported?.takeIf { host != null && host == hostWhenReported } ?: value(host)

    /**
     * The SDK raising the flag, on `submitCardForm`, or lowering it, when the fields are emptied.
     * [onChange] hears of it only when the flag is not [newValue] already, counting a change the
     * SDK reported that the host has not passed back yet.
     */
    fun set(newValue: Boolean, host: Boolean?, onChange: ((Boolean) -> Unit)?) {
        val shown = valueForSdk(host)
        own = newValue
        if (shown != newValue) {
            onChange?.invoke(newValue)
            reported = newValue.takeIf { host != null }
            hostWhenReported = host
        }
    }

    /**
     * After each composition: while the host drives the flag, the form's own one takes the
     * host's value, so it carries on from there when the host stops. Nothing is reported.
     */
    fun follow(host: Boolean?) {
        if (host != null && own != host) own = host
        // The host answered, or stopped driving the flag: its value counts again.
        if (host != hostWhenReported) {
            reported = null
            hostWhenReported = null
        }
    }

    /**
     * Lowers the form's own flag without a report: a form leaving that another one under its id
     * had replaced, or one that becomes the registered form again after the newer one left.
     */
    fun forget() {
        own = false
    }
}
