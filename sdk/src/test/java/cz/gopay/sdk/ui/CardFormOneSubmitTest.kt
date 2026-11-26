package cz.gopay.sdk.ui

import cz.gopay.sdk.exception.GopayErrorCodes
import cz.gopay.sdk.exception.GopaySDKException
import cz.gopay.sdk.exception.reportErrors
import cz.gopay.sdk.exception.ErrorReporter
import cz.gopay.sdk.model.CardMetadata
import cz.gopay.sdk.model.CardScheme
import cz.gopay.sdk.model.CardServiceType
import cz.gopay.sdk.model.GopayCardData
import cz.gopay.sdk.testing.SharedSdkState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * One submit per card form (N6): a second `submitCardForm` or `submitCardFormWithMetadata` for a
 * form whose submit is still running does not encrypt again, it gets the first one's result; the
 * form takes no edit meanwhile, and a clear empties it at once while the submit finishes with the
 * card it started with. The encryption is a gate the test opens; the scenarios are the iOS SDK's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CardFormOneSubmitTest {

    @get:Rule
    val sharedState = SharedSdkState()

    private val owner = Any()
    private var resets = 0
    // Written from two threads in the tests that submit from two.
    private val attemptCount = java.util.concurrent.atomic.AtomicInteger()
    private val attempts: Int get() = attemptCount.get()
    private val reported = java.util.Collections.synchronizedList(mutableListOf<GopaySDKException>())

    /** The cards the encryption was asked for, one per encryption that ran. */
    private val encrypted = mutableListOf<GopayCardData>()

    /** The card numbers the metadata lookup was asked for, and how many of them were cancelled. */
    private val lookedUp = mutableListOf<String>()
    private var lookupsCancelled = 0

    /** Every encryption waits for this gate, so a second call can come while the first runs. */
    private var gate = CompletableDeferred<String>()

    private val card = CardFormData(cardNumberDigits = "4444444444444448", expirationDigits = "1230", cvv = "123")
    private val metadata = CardMetadata(
        scheme = CardScheme.VISA, corporate = false, brand = "GOLD",
        serviceType = CardServiceType.DEBIT, issuer = "Example Bank", issuerCountry = "CZE"
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        ErrorReporter.setErrorCallback { reported.add(it) }
        CardFormStore.register(FORM, owner, CardFormHandlers(reset = { resets++ }, submitAttempted = { attemptCount.incrementAndGet() }))
        CardFormStore.update(FORM, owner, card)
    }

    @After
    fun tearDown() {
        CardFormStore.unregister(FORM, owner)
        CardFormStore.clear(null)
        Dispatchers.resetMain()
    }

    private suspend fun encrypt(card: GopayCardData): String {
        encrypted += card
        return gate.await()
    }

    private suspend fun lookUp(cardNumber: String): CardMetadata? {
        lookedUp += cardNumber
        try {
            awaitCancellation()
        } catch (e: CancellationException) {
            lookupsCancelled++
            throw e
        }
    }

    /** A lookup that answers at once. */
    private suspend fun lookUpNow(cardNumber: String): CardMetadata? {
        lookedUp += cardNumber
        return metadata
    }

    // The two public calls as GopaySDK runs them, each reporting its own error.
    private suspend fun plain(formId: String? = FORM) = reportErrors { submitCardForm(formId, ::encrypt) }
    private suspend fun withMetadata(lookUp: (suspend (String) -> CardMetadata?)? = null) =
        reportErrors { submitCardFormWithMetadata(FORM, ::encrypt, lookUp ?: ::lookUpNow) }

    @Test
    fun `a second submitCardForm while the first runs gets the same JWE without encrypting again`() = runTest {
        val first = async { plain() }
        runCurrent()
        val second = async { plain() }
        val third = async { plain(formId = null) }
        runCurrent()

        gate.complete("jwe-1")

        assertEquals("jwe-1", first.await())
        assertEquals("jwe-1", second.await())
        assertEquals("a call without an id joins the form it resolves to", "jwe-1", third.await())
        assertEquals("one encryption", 1, encrypted.size)
        assertEquals("the calls that joined tell the form nothing", 1, attempts)
        assertEquals("emptied once, after the JWE", 1, resets)
    }

    @Test
    fun `a second call gets the first one's error, reported by each call`() = runTest {
        val first = async { runCatching { plain() } }
        runCurrent()
        val second = async { runCatching { plain() } }
        runCurrent()

        gate.completeExceptionally(GopaySDKException(GopayErrorCodes.NETWORK_TIMEOUT, "timeout"))

        val e1 = first.await().exceptionOrNull() as GopaySDKException
        val e2 = second.await().exceptionOrNull() as GopaySDKException
        assertEquals(GopayErrorCodes.NETWORK_TIMEOUT, e1.code)
        assertEquals(GopayErrorCodes.NETWORK_TIMEOUT, e2.code)
        assertEquals("timeout", e2.message)
        assertNotSame("a copy, so it is reported again", e1, e2)
        assertEquals(listOf(e1, e2), reported)
        assertEquals(1, encrypted.size)
        assertEquals("the card stays in the form", 0, resets)
        assertTrue("and the form takes edits again", CardFormStore.acceptsEdits(FORM))
    }

    @Test
    fun `submitCardFormWithMetadata joining a running submitCardForm looks the metadata up itself`() = runTest {
        val first = async { plain() }
        runCurrent()
        val second = async { withMetadata() }
        runCurrent()

        gate.complete("jwe-1")

        assertEquals("jwe-1", first.await())
        val result = second.await()
        assertEquals("jwe-1", result.encryptedPayload)
        assertSame(metadata, result.cardMetadata)
        assertEquals("from the first eight digits only", listOf("44444444"), lookedUp)
        assertEquals(1, encrypted.size)
    }

    @Test
    fun `submitCardForm joining a running submitCardFormWithMetadata gets the JWE alone`() = runTest {
        val first = async { withMetadata() }
        runCurrent()
        val second = async { plain() }
        runCurrent()

        gate.complete("jwe-1")

        assertEquals("jwe-1", first.await().encryptedPayload)
        assertEquals("jwe-1", second.await())
        assertEquals("one lookup, the first call's", 1, lookedUp.size)
        assertEquals(1, encrypted.size)
    }

    @Test
    fun `two submitCardFormWithMetadata get the same JWE and the same metadata`() = runTest {
        val first = async { withMetadata() }
        runCurrent()
        val second = async { withMetadata() }
        runCurrent()

        gate.complete("jwe-1")

        val a = first.await()
        val b = second.await()
        assertEquals(a, b)
        assertSame(metadata, b.cardMetadata)
        assertEquals(1, lookedUp.size)
        assertEquals(1, encrypted.size)
    }

    @Test
    fun `the lookup of a joining call is cancelled when the running submit fails`() = runTest {
        val first = async { runCatching { plain() } }
        runCurrent()
        val second = async { runCatching { withMetadata(::lookUp) } }
        runCurrent()
        assertEquals(listOf("44444444"), lookedUp)

        gate.completeExceptionally(GopaySDKException(GopayErrorCodes.NETWORK_TIMEOUT, "timeout"))

        assertEquals(GopayErrorCodes.NETWORK_TIMEOUT, (first.await().exceptionOrNull() as GopaySDKException).code)
        assertEquals(GopayErrorCodes.NETWORK_TIMEOUT, (second.await().exceptionOrNull() as GopaySDKException).code)
        assertEquals(1, lookupsCancelled)
    }

    @Test
    fun `a cancelled first submit leaves the card, and the waiting call submits it itself`() = runTest {
        val first = async { plain() }
        runCurrent()
        val second = async { plain() }
        runCurrent()

        first.cancel()
        runCurrent()

        assertTrue(first.isCancelled)
        assertFalse("the waiting call goes on", second.isCompleted)
        assertEquals("with an encryption of its own", 2, encrypted.size)
        assertEquals(0, resets)
        gate.complete("jwe-2")
        assertEquals("jwe-2", second.await())
        assertEquals(1, resets)
    }

    @Test
    fun `a cancelled second call leaves the first one running`() = runTest {
        val first = async { plain() }
        runCurrent()
        val second = async { plain() }
        runCurrent()

        second.cancel()
        runCurrent()
        gate.complete("jwe-1")

        assertTrue(second.isCancelled)
        assertEquals("jwe-1", first.await())
        assertEquals(1, encrypted.size)
    }

    @Test
    fun `the form takes no edit while its submit runs`() = runTest {
        assertTrue(CardFormStore.acceptsEdits(FORM))
        val first = async { plain() }
        runCurrent()

        assertFalse(CardFormStore.acceptsEdits(FORM))
        assertTrue("another form does", CardFormStore.acceptsEdits("another-form"))

        gate.complete("jwe-1")
        first.await()
        assertTrue(CardFormStore.acceptsEdits(FORM))
    }

    @Test
    fun `clearCardFormData during a submit empties the form at once and the submit ends with its card`() = runTest {
        val first = async { plain() }
        runCurrent()

        CardFormStore.clear(FORM)
        assertEquals("emptied at once", 1, resets)
        assertNull(CardFormStore.resolve(FORM).second)

        gate.complete("jwe-1")
        assertEquals("jwe-1", first.await())
        assertEquals("the card it started with", "4444444444444448", encrypted.single().cardPan)
        assertEquals("emptied again after the JWE, which changes nothing", 2, resets)
    }

    @Test
    fun `two calls from two threads report one press and raise the flag once`() {
        // A React Native bridge calls off the main thread: two taps can reach the SDK from two
        // threads at once. Only the call that claims the submit reports the press.
        val jwe = CompletableDeferred<String>()
        val encryptions = java.util.concurrent.atomic.AtomicInteger()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val start = java.util.concurrent.CyclicBarrier(2)
        try {
            val calls = List(2) {
                pool.submit<String> {
                    start.await()
                    kotlinx.coroutines.runBlocking {
                        submitCardForm(FORM) { encryptions.incrementAndGet(); jwe.await() }
                    }
                }
            }
            // Both calls are in: one encrypts, the other waits for it.
            val deadline = System.nanoTime() + 10_000_000_000L
            while (encryptions.get() < 1 && System.nanoTime() < deadline) Thread.sleep(1)
            Thread.sleep(50)
            jwe.complete("jwe-1")

            assertEquals(listOf("jwe-1", "jwe-1"), calls.map { it.get(10, java.util.concurrent.TimeUnit.SECONDS) })
            assertEquals(1, encryptions.get())
            assertEquals("the flag raised once, by the call that claimed the submit", 1, attempts)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `two calls at once on an invalid form each get their own validation error`() {
        // Validation comes before the claim, so nothing joins: each call reports its press, raises
        // the flag and throws, as two calls did before.
        CardFormStore.update(FORM, owner, card.copy(cvv = "1"))
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val start = java.util.concurrent.CyclicBarrier(2)
        try {
            val calls = List(2) {
                pool.submit<Throwable?> {
                    start.await()
                    runCatching { kotlinx.coroutines.runBlocking { plain() } }.exceptionOrNull()
                }
            }
            val errors = calls.map { it.get(10, java.util.concurrent.TimeUnit.SECONDS) as GopaySDKException }

            assertEquals(List(2) { GopayErrorCodes.VALIDATION_INVALID_INPUT }, errors.map { it.code })
            assertNotSame(errors[0], errors[1])
            assertEquals("each reported once", 2, reported.size)
            assertEquals(2, attempts)
            assertEquals(0, encrypted.size)
        } finally {
            pool.shutdownNow()
        }
    }

    private companion object {
        const val FORM = "one-submit-form"
    }
}
