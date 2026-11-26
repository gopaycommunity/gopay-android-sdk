package cz.gopay.sdk.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The fields of a card form while its submit runs (N6): they keep the card the JWE is made from,
 * so an edit is dropped, and take edits again once the submit has ended. Composed on the JVM
 * under Robolectric; the submit runs on a thread of its own, held by a gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CardFormReadOnlyWhileSubmittingTest {

    @get:Rule
    val rule = createComposeRule()

    @After
    fun tearDown() {
        CardFormStore.clear(null)
    }

    private fun fields(): SemanticsNodeInteractionCollection = rule.onAllNodes(hasSetTextAction())

    @Test
    fun `an edit while the submit runs is dropped, and taken again after it`() {
        rule.setContent { PaymentCardForm(locale = "en", formId = FORM) }
        fields()[0].performTextInput("4444444444444448")
        fields()[1].performTextInput("1230")
        fields()[2].performTextInput("123")
        rule.waitForIdle()

        val gate = CompletableDeferred<String>()
        val failure = CompletableDeferred<Throwable?>()
        val submit = Thread {
            failure.complete(runCatching { runBlocking { submitCardForm(FORM) { gate.await() } } }.exceptionOrNull())
        }.apply { start() }
        val deadline = System.nanoTime() + 10_000_000_000L
        while (CardFormStore.acceptsEdits(FORM) && System.nanoTime() < deadline) Thread.sleep(5)
        assertFalse("the submit runs", CardFormStore.acceptsEdits(FORM))

        fields()[2].performTextClearance()
        rule.waitForIdle()
        assertEquals(
            "the CVV the JWE is made from stays",
            CardFormData("4444444444444448", "1230", "123"),
            CardFormStore.resolve(FORM).second
        )

        gate.complete("jwe")
        submit.join(10_000)
        rule.waitForIdle()
        assertEquals(null, runBlocking { failure.await() })
        assertTrue(CardFormStore.acceptsEdits(FORM))
        fields()[2].performTextInput("321")
        rule.waitForIdle()
        assertEquals("321", CardFormStore.resolve(FORM).second?.cvv)
    }

    @Test
    fun `an edit dropped during a submit is taken when made again after the submit failed`() {
        rule.setContent { PaymentCardForm(locale = "en", formId = FORM) }
        fields()[0].performTextInput("4444444444444448")
        fields()[1].performTextInput("1230")
        fields()[2].performTextInput("123")
        rule.waitForIdle()

        val gate = CompletableDeferred<String>()
        val submit = Thread {
            runCatching { runBlocking { submitCardForm(FORM) { gate.await() } } }
        }.apply { start() }
        val deadline = System.nanoTime() + 10_000_000_000L
        while (CardFormStore.acceptsEdits(FORM) && System.nanoTime() < deadline) Thread.sleep(5)

        // Dropped while the submit runs.
        fields()[2].performTextClearance()
        rule.waitForIdle()
        assertEquals("123", CardFormStore.resolve(FORM).second?.cvv)

        // The submit fails, the card stays, and the same edit is made again.
        gate.completeExceptionally(IllegalStateException("offline"))
        submit.join(10_000)
        rule.waitForIdle()
        fields()[2].performTextClearance()
        rule.waitForIdle()

        assertEquals("", CardFormStore.resolve(FORM).second?.cvv)
    }

    private companion object {
        const val FORM = "read-only-form"
    }
}
