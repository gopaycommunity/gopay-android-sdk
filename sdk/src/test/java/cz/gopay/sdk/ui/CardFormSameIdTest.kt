package cz.gopay.sdk.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Two card forms under one `formId` (R8): the newer one is read while it is on screen, and when
 * it leaves, the older one is read again, with the card it shows, and reports its validity after
 * the leaving one reported `false`. Composed on the JVM under Robolectric; the scenarios are the
 * iOS SDK's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CardFormSameIdTest {

    @get:Rule
    val rule = createComposeRule()

    /** Which form reported which validity, in order. */
    private val validity = mutableListOf<Pair<String, Boolean>>()

    /** Which form reported which submitAttempted change, in order. */
    private val attempted = mutableListOf<Pair<String, Boolean>>()

    @After
    fun tearDown() {
        CardFormStore.clear(null)
    }

    private fun fields(): SemanticsNodeInteractionCollection = rule.onAllNodes(hasSetTextAction())

    /** Types a whole card into the form whose fields start at [first]. */
    private fun typeCard(first: Int) {
        fields()[first].performTextInput("4444444444444448")
        fields()[first + 1].performTextInput("1230")
        fields()[first + 2].performTextInput("123")
        rule.waitForIdle()
    }

    @Test
    fun `the older form is read again once the newer one under its id leaves`() {
        var newer by mutableStateOf(false)
        rule.setContent {
            PaymentCardForm(
                locale = "en",
                formId = FORM,
                onValidityChange = { validity += "older" to it },
                onSubmitAttemptedChange = { attempted += "older" to it }
            )
            if (newer) {
                PaymentCardForm(
                    locale = "en",
                    formId = FORM,
                    onValidityChange = { validity += "newer" to it },
                    onSubmitAttemptedChange = { attempted += "newer" to it }
                )
            }
        }
        typeCard(0)
        assertEquals("older" to true, validity.last())

        // A sheet with a form under the same id covers the first one, empty.
        newer = true
        rule.waitForIdle()
        assertNull("the newer, empty form is the one read", CardFormStore.resolve(FORM).second?.takeIf { !it.isEmpty })
        runCatching { runBlocking { submitCardForm(FORM) { "jwe" } } }
        rule.waitForIdle()
        validity.clear()
        attempted.clear()

        newer = false
        rule.waitForIdle()

        assertEquals(
            "the leaving form says false first, then the older one its own validity",
            listOf("newer" to false, "older" to true),
            validity
        )
        assertEquals("only the leaving form lowers the flag", listOf("newer" to false), attempted)
        assertEquals(
            "the SDK reads the older form's card again",
            CardFormData("4444444444444448", "1230", "123"),
            CardFormStore.resolve(FORM).second
        )
        assertEquals("jwe", runBlocking { submitCardForm(FORM) { "jwe" } })
    }

    @Test
    fun `two forms under one id leaving together report no validity in between`() {
        var shown by mutableStateOf(true)
        rule.setContent {
            if (shown) {
                PaymentCardForm(locale = "en", formId = FORM, onValidityChange = { validity += "older" to it })
                PaymentCardForm(locale = "en", formId = FORM, onValidityChange = { validity += "newer" to it })
            }
        }
        // The older form holds a valid card, the newer one, which covers it, an empty one.
        typeCard(0)
        validity.clear()

        shown = false
        rule.waitForIdle()

        assertFalse("no form says true on its way out", validity.any { it.second })
        assertEquals("and the host is left with false", false, validity.last().second)
        assertNull(CardFormStore.resolve(FORM).second)
    }

    private companion object {
        const val FORM = "same-id-form"
    }
}
