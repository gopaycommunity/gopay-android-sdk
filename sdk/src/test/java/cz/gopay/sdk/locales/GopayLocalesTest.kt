package cz.gopay.sdk.locales

import cz.gopay.sdk.testing.SharedSdkState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.Locale

class GopayLocalesTest {

    @get:Rule
    val sharedState = SharedSdkState()

    // GopayLocales is a JVM-wide singleton, so also reset before each test: a prior test class in
    // the same run (e.g. GopaySDKTest, via GopaySDK.initialize) could otherwise leave it dirty.
    @Before
    fun setUp() = resetGlobalState()

    @After
    fun tearDown() = resetGlobalState()

    private fun resetGlobalState() {
        GopayLocales.clearCustom()
        GopayLocales.setDefaultLocale(null)
    }

    @Test
    fun resolve_knownCode_returnsThatLocale() {
        assertSame(GopayLocales.DE, GopayLocales.resolve("de"))
        assertSame(GopayLocales.CS, GopayLocales.resolve("cs"))
    }

    @Test
    fun resolve_codeIsCaseAndRegionInsensitive() {
        assertSame(GopayLocales.DE, GopayLocales.resolve("DE"))
        assertSame(GopayLocales.DE, GopayLocales.resolve("de-DE"))
        assertSame(GopayLocales.DE, GopayLocales.resolve("de_AT"))
    }

    @Test
    fun resolve_unknownCode_fallsBackToCzech() {
        // Pin the system language to one with no built-in: resolve() falls through to it before
        // Czech, so leaving the host's ambient language in place makes this test environment-
        // dependent (e.g. it happens to resolve to English under a Linux CI/Docker en_US locale).
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ja")) // no built-in Japanese locale
            assertSame(GopayLocales.CS, GopayLocales.resolve("xx"))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun resolve_nullPreferred_usesSdkDefaultWhenSet() {
        GopayLocales.setDefaultLocale("fr")
        assertSame(GopayLocales.FR, GopayLocales.resolve(null))
    }

    @Test
    fun resolve_explicitPreferred_beatsSdkDefault() {
        GopayLocales.setDefaultLocale("fr")
        assertSame(GopayLocales.IT, GopayLocales.resolve("it"))
    }

    @Test
    fun resolve_noPreferredNoDefault_usesSystemLanguageWhenKnown() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMAN)
            assertSame(GopayLocales.DE, GopayLocales.resolve(null))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun resolve_unknownSystemLanguage_fallsBackToCzech() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ja")) // no built-in Japanese locale
            assertSame(GopayLocales.CS, GopayLocales.resolve(null))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun register_customLocale_isResolvable() {
        val custom = GopayLocales.EN.copy(panLabel = "Custom PAN")
        GopayLocales.register("xx", custom)

        assertSame(custom, GopayLocales.resolve("xx"))
    }

    @Test
    fun register_customLocale_overridesBuiltInOfSameCode() {
        val overridden = GopayLocales.DE.copy(panLabel = "Overridden")
        GopayLocales.register("de", overridden)

        assertSame(overridden, GopayLocales.resolve("de"))
    }

    @Test
    fun registerAll_registersEveryEntry() {
        GopayLocales.registerAll(
            mapOf(
                "xx" to GopayLocales.EN.copy(panLabel = "XX"),
                "yy" to GopayLocales.EN.copy(panLabel = "YY"),
            )
        )

        assertEquals("XX", GopayLocales.resolve("xx").panLabel)
        assertEquals("YY", GopayLocales.resolve("yy").panLabel)
    }

    @Test
    fun clearCustom_removesCustomButKeepsBuiltIns() {
        // Same reasoning as resolve_unknownCode_fallsBackToCzech: pin the system language so the
        // post-clear fallback for "xx" is deterministic across environments.
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale("ja")) // no built-in Japanese locale
            GopayLocales.register("xx", GopayLocales.EN)
            GopayLocales.clearCustom()

            assertSame(GopayLocales.CS, GopayLocales.resolve("xx")) // custom gone -> fallback
            assertSame(GopayLocales.DE, GopayLocales.resolve("de")) // built-in intact
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun replaceConfigured_isSafeAgainstConcurrentReadsAndWrites() {
        // The form resolves its strings on the main thread while an initialize, a register or a
        // clear runs on another: the map must neither throw nor lose a write.
        val strings = GopayLocales.EN.copy(panLabel = "Card")
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val jobs = (0 until 4).map { worker ->
                pool.submit {
                    repeat(2_000) { i ->
                        when (worker) {
                            0 -> GopayLocales.replaceConfigured(mapOf("c$i" to strings))
                            1 -> GopayLocales.register("h${i % 50}", strings)
                            else -> {
                                GopayLocales.resolve("c$i")
                                GopayLocales.availableCodes()
                            }
                        }
                    }
                }
            }
            jobs.forEach { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        val custom = GopayLocales.availableCodes() - GopayLocales.builtIn.keys
        assertEquals("only the last config's code and every hand-registered one", 51, custom.size)
        assertTrue("c1999" in custom)
    }

    @Test
    fun builtIn_containsExpectedTwentyLocales() {
        val expected = setOf(
            "bg", "cs", "de", "en", "es", "et", "fr", "hr", "hu", "it",
            "lt", "lv", "nl", "pl", "pt", "ro", "ru", "sk", "sl", "uk"
        )
        assertEquals(expected, GopayLocales.builtIn.keys)
    }

    @Test
    fun builtIn_everyLocaleHasAllFieldsNonBlank() {
        GopayLocales.builtIn.forEach { (code, s) ->
            val fields = listOf(
                s.panLabel, s.panPlaceholder, s.expLabel, s.expPlaceholder,
                s.cvvLabel, s.cvvPlaceholder, s.pay, s.panErrorPattern,
                s.expErrorPattern, s.cvvErrorPattern, s.patternErrorMessage,
                s.requiredErrorMessage
            )
            fields.forEach { value ->
                assertFalse("Locale '$code' has a blank field", value.isBlank())
            }
        }
    }

    /**
     * The labels the customer reads first, in every built-in language, word for word. The same
     * table is in the iOS SDK's `GopayLocalesTests`, so a text changed on one platform fails here
     * until both carry it. The other fields are checked only for being there.
     */
    @Test
    fun builtIn_keyLabelsReadAsTheyDoOnIos() {
        val expected = mapOf(
            "bg" to listOf("Номер на картата", "Валидност", "CVV", "Плати"),
            "cs" to listOf("Číslo karty", "Platnost", "CVV", "Zaplatit"),
            "de" to listOf("Kartennummer", "Gültigkeit", "CVV", "Bezahlen"),
            "en" to listOf("Card number", "Expiration date", "CVV", "Pay"),
            "es" to listOf("Número de Tarjeta", "Fecha de vencimiento", "CVV", "Pagar"),
            "et" to listOf("Kaardi number", "Aegumiskuupäev", "CVV", "Maksa"),
            "fr" to listOf("Numéro de carte", "Validité", "CVV", "Payer"),
            "hr" to listOf("Broj kartice", "Važenje", "CVV", "Plati"),
            "hu" to listOf("Kártyaszám", "Érvényesség", "CVV", "Fizet"),
            "it" to listOf("Numero di carta", "Validità", "CVV", "Paga"),
            "lt" to listOf("Kortelės numeris", "Galiojimo data", "CVV", "Moketi"),
            "lv" to listOf("Kartes numurs", "Derīguma termiņš", "CVV", "Maksāt"),
            "nl" to listOf("Kaartnummer", "Vervaldatum", "CVV", "Betalen"),
            "pl" to listOf("Numer karty", "Ważność", "CVV", "Zapłać"),
            "pt" to listOf("Número do cartão", "Data de validade", "CVV", "Pagar"),
            "ro" to listOf("Numărul cardului", "Valabilitate", "CVV", "Plătește"),
            "ru" to listOf("Номер карты", "Срок действия", "CVV", "Оплатить"),
            "sk" to listOf("Číslo karty", "Platnosť", "CVV", "Zaplatiť"),
            "sl" to listOf("Številka kartice", "Veljavnost", "CVV", "Plačaj"),
            "uk" to listOf("Номер картки", "Термін дії", "CVV", "Сплатити"),
        )
        assertEquals(expected.keys, GopayLocales.builtIn.keys)
        expected.forEach { (code, labels) ->
            val s = GopayLocales.builtIn.getValue(code)
            assertEquals("Locale '$code'", labels, listOf(s.panLabel, s.expLabel, s.cvvLabel, s.pay))
        }
    }

    @Test
    fun defaultLocaleConstant_hasBuiltInEntry() {
        assertNotNull(GopayLocales.builtIn[GopayLocales.DEFAULT_LOCALE])
        assertTrue(GopayLocales.DEFAULT_LOCALE == "cs")
    }
}
