package cz.gopay.sdk.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import cz.gopay.sdk.exception.GopaySDKException
import cz.gopay.sdk.locales.GopayLocales
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The card form's `submitAttempted` flag as the iOS form keeps it: raised by every submit in
 * every mode, lowered and reported when the registered form leaves, and carried on from the last
 * value shown when the host stops driving it. The form is composed for real, on the JVM under
 * Robolectric; the scenarios are the iOS SDK's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CardFormSubmitAttemptedTest {

    @get:Rule
    val rule = createComposeRule()

    /** What the form told the host through `onSubmitAttemptedChange`, in order. */
    private val reported = mutableListOf<Boolean>()

    private val required = GopayLocales.EN.requiredErrorMessage

    @After
    fun tearDown() {
        CardFormStore.clear(null)
    }

    /** How many fields show the "required" error: three on an empty form with its errors up. */
    private fun requiredErrorsShown(): Int =
        rule.onAllNodesWithText(required).fetchSemanticsNodes().size

    /** A submit of form [id], which an empty form fails after raising the flag. */
    private fun submit(id: String = FORM) {
        runCatching { runBlocking { submitCardForm(id) { "jwe" } } }
            .onSuccess { throw AssertionError("an empty form must not submit") }
            .onFailure { if (it !is GopaySDKException) throw it }
        rule.waitForIdle()
    }

    @Test
    fun `in HIDDEN a submit raises the flag but the form shows nothing for it`() {
        rule.setContent {
            PaymentCardForm(
                locale = "en",
                formId = FORM,
                validation = PaymentCardFormValidationDisplay.HIDDEN,
                onSubmitAttemptedChange = { reported += it }
            )
        }

        submit()

        assertEquals(listOf(true), reported)
        assertEquals(0, requiredErrorsShown())
    }

    @Test
    fun `in LIVE a submit raises the flag and the host hears true`() {
        rule.setContent {
            PaymentCardForm(
                locale = "en",
                formId = FORM,
                validation = PaymentCardFormValidationDisplay.LIVE,
                onSubmitAttemptedChange = { reported += it }
            )
        }

        submit()

        assertEquals(listOf(true), reported)
    }

    @Test
    fun `a driven form leaving with the flag raised tells the host false`() {
        var attempted by mutableStateOf(true)
        var shown by mutableStateOf(true)
        rule.setContent {
            if (shown) {
                PaymentCardForm(
                    locale = "en",
                    formId = FORM,
                    validation = PaymentCardFormValidationDisplay.ON_SUBMIT,
                    submitAttempted = attempted,
                    onSubmitAttemptedChange = { reported += it; attempted = it }
                )
            }
        }
        assertEquals(3, requiredErrorsShown())

        shown = false
        rule.waitForIdle()

        assertEquals(listOf(false), reported)
        assertEquals(false, attempted)
    }

    @Test
    fun `a form leaving with its own flag raised tells the host false, and nothing when it is down`() {
        var shown by mutableStateOf(true)
        rule.setContent {
            if (shown) {
                PaymentCardForm(
                    locale = "en",
                    formId = FORM,
                    validation = PaymentCardFormValidationDisplay.ON_SUBMIT,
                    onSubmitAttemptedChange = { reported += it }
                )
            }
        }
        submit()

        shown = false
        rule.waitForIdle()
        assertEquals(listOf(true, false), reported)

        // Back on screen, empty, and leaving again with the flag down: nothing to say.
        reported.clear()
        shown = true
        rule.waitForIdle()
        shown = false
        rule.waitForIdle()
        assertEquals(emptyList<Boolean>(), reported)
    }

    @Test
    fun `a replaced form leaving leaves the shared flag to the form that stays`() {
        var attempted by mutableStateOf(true)
        var older by mutableStateOf(true)
        rule.setContent {
            if (older) {
                PaymentCardForm(
                    locale = "en",
                    formId = FORM,
                    submitAttempted = attempted,
                    onSubmitAttemptedChange = { reported += it; attempted = it }
                )
            }
            // Composed after the first one, so it holds the registration.
            PaymentCardForm(
                locale = "en",
                formId = FORM,
                submitAttempted = attempted,
                onSubmitAttemptedChange = { reported += it; attempted = it }
            )
        }

        older = false
        rule.waitForIdle()

        assertEquals(emptyList<Boolean>(), reported)
        assertEquals(true, attempted)
    }

    @Test
    fun `a form the host stops driving carries on from the last value it showed`() {
        var hostValue by mutableStateOf<Boolean?>(false)
        rule.setContent {
            PaymentCardForm(
                locale = "en",
                formId = FORM,
                validation = PaymentCardFormValidationDisplay.ON_SUBMIT,
                submitAttempted = hostValue,
                onSubmitAttemptedChange = { reported += it }
            )
        }
        hostValue = true
        rule.waitForIdle()
        assertEquals(3, requiredErrorsShown())

        hostValue = null
        rule.waitForIdle()

        assertEquals("the errors stay up", 3, requiredErrorsShown())
        assertEquals("the change is not reported", emptyList<Boolean>(), reported)

        // And a host that starts driving again overrides the form's own flag at once.
        hostValue = false
        rule.waitForIdle()
        assertEquals(0, requiredErrorsShown())
    }

    private companion object {
        const val FORM = "flag-form"
    }
}
