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
 * `validation` and `submitAttempted` changed on a form already on screen reach what the SDK does
 * to the form, not only what the form draws: a submit and a clear read them as the host passes
 * them now. The iOS form kept the values of the moment it appeared (R10); this one reads them
 * through updated state, which these tests hold it to. Composed on the JVM under Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CardFormLiveParametersTest {

    @get:Rule
    val rule = createComposeRule()

    private val reported = mutableListOf<Boolean>()

    private val required = GopayLocales.EN.requiredErrorMessage

    @After
    fun tearDown() {
        CardFormStore.clear(null)
    }

    private fun requiredErrorsShown(): Int =
        rule.onAllNodesWithText(required).fetchSemanticsNodes().size

    private fun submit(id: String = FORM) {
        runCatching { runBlocking { submitCardForm(id) { "jwe" } } }
            .onSuccess { throw AssertionError("an empty form must not submit") }
            .onFailure { if (it !is GopaySDKException) throw it }
        rule.waitForIdle()
    }

    @Test
    fun `the SDK reads the flag the host passes now, not when the form appeared`() {
        var attempted by mutableStateOf(false)
        rule.setContent {
            PaymentCardForm(
                locale = "en",
                formId = FORM,
                validation = PaymentCardFormValidationDisplay.ON_SUBMIT,
                submitAttempted = attempted,
                onSubmitAttemptedChange = { reported += it; attempted = it }
            )
        }
        // The host raises the flag itself on the form already on screen.
        attempted = true
        rule.waitForIdle()

        // Clearing lowers the flag the host passes now: it is up, so the host hears false.
        CardFormStore.clear(FORM)
        rule.waitForIdle()
        assertEquals(listOf(false), reported)

        // And a submit raises the flag that is down now: the host hears true.
        submit()
        assertEquals(listOf(false, true), reported)
    }

    @Test
    fun `a validation mode changed on a form on screen applies to the next submit`() {
        var mode by mutableStateOf(PaymentCardFormValidationDisplay.HIDDEN)
        rule.setContent {
            PaymentCardForm(locale = "en", formId = FORM, validation = mode)
        }
        mode = PaymentCardFormValidationDisplay.ON_SUBMIT
        rule.waitForIdle()

        submit()

        assertEquals(3, requiredErrorsShown())
    }

    private companion object {
        const val FORM = "live-parameters-form"
    }
}
