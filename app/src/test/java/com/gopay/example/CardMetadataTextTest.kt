package com.gopay.example

import cz.gopay.sdk.model.CardMetadata
import cz.gopay.sdk.model.CardScheme
import cz.gopay.sdk.model.CardServiceType
import org.junit.Assert.assertEquals
import org.junit.Test

/** The line the console prints for the metadata of `submitCardFormWithMetadata`; the iOS demo prints the same. */
class CardMetadataTextTest {

    @Test
    fun `no metadata is said as such`() {
        assertEquals("cardMetadata: no metadata", CardMetadataText.line(null))
    }

    @Test
    fun `full metadata is printed field by field, in the gateway's spelling`() {
        val metadata = CardMetadata(
            scheme = CardScheme.VISA,
            corporate = false,
            brand = "GOLD",
            serviceType = CardServiceType.DEBIT,
            issuer = "Example Bank",
            issuerCountry = "CZE"
        )

        assertEquals(
            "cardMetadata: scheme=VISA, corporate=false, brand=GOLD, serviceType=DEBIT, " +
                "issuer=Example Bank, issuerCountry=CZE",
            CardMetadataText.line(metadata)
        )
    }

    @Test
    fun `a field the gateway did not send is left out`() {
        assertEquals(
            "cardMetadata: scheme=MASTERCARD, corporate=true",
            CardMetadataText.line(CardMetadata(scheme = CardScheme.MASTERCARD, corporate = true))
        )
    }

    @Test
    fun `the card details panel puts the corporate row first and stands it out`() {
        val metadata = CardMetadata(
            scheme = CardScheme.VISA,
            corporate = true,
            brand = "GOLD",
            serviceType = CardServiceType.DEBIT,
            issuer = "Example Bank",
            issuerCountry = "CZE"
        )

        assertEquals(
            listOf(
                CardMetadataText.Row("Corporate card", "YES", emphasized = true),
                CardMetadataText.Row("Scheme", "VISA"),
                CardMetadataText.Row("Brand", "GOLD"),
                CardMetadataText.Row("Service type", "DEBIT"),
                CardMetadataText.Row("Issuer", "Example Bank"),
                CardMetadataText.Row("Issuer country", "CZE")
            ),
            CardMetadataText.panel(metadata)
        )
    }

    @Test
    fun `the card details panel says NO for a card that is not corporate and dashes what is missing`() {
        assertEquals(
            listOf(
                CardMetadataText.Row("Corporate card", "NO", emphasized = true),
                CardMetadataText.Row("Scheme", "MASTERCARD"),
                CardMetadataText.Row("Brand", "—"),
                CardMetadataText.Row("Service type", "—"),
                CardMetadataText.Row("Issuer", "—"),
                CardMetadataText.Row("Issuer country", "—")
            ),
            CardMetadataText.panel(CardMetadata(scheme = CardScheme.MASTERCARD, corporate = false))
        )
    }

    @Test
    fun `no metadata gives no rows, and the panel says so`() {
        assertEquals(null, CardMetadataText.panel(null))
        assertEquals(
            "No metadata: the gateway does not know this card, or the lookup did not answer.",
            CardMetadataText.NO_METADATA_PANEL
        )
    }
}
