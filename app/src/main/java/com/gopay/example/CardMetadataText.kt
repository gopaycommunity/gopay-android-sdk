package com.gopay.example

import cz.gopay.sdk.model.CardMetadata

/**
 * How the console prints the metadata `submitCardFormWithMetadata` returned: one line with the
 * fields the gateway sent, or [NO_METADATA]. The iOS demo prints the same line.
 */
object CardMetadataText {

    const val NO_METADATA = "cardMetadata: no metadata"

    /** One row of the "Card details" panel: a label, its value, and whether it stands out. */
    data class Row(val label: String, val value: String, val emphasized: Boolean = false)

    /** What the panel says when the gateway sent nothing about the card. */
    const val NO_METADATA_PANEL =
        "No metadata: the gateway does not know this card, or the lookup did not answer."

    /** A value the gateway did not send. */
    const val MISSING = "—"

    /**
     * The rows of the "Card details" panel the console shows after a BIN lookup, null for no
     * metadata. Whether the card is a corporate one comes first and stands out; then everything
     * else the gateway knows, a dash for what it did not send. The iOS demo shows the same rows.
     */
    fun panel(metadata: CardMetadata?): List<Row>? {
        if (metadata == null) return null
        return listOf(
            Row("Corporate card", if (metadata.corporate) "YES" else "NO", emphasized = true),
            Row("Scheme", metadata.scheme.name),
            Row("Brand", metadata.brand ?: MISSING),
            Row("Service type", metadata.serviceType?.name ?: MISSING),
            Row("Issuer", metadata.issuer ?: MISSING),
            Row("Issuer country", metadata.issuerCountry ?: MISSING)
        )
    }

    fun line(metadata: CardMetadata?): String {
        if (metadata == null) return NO_METADATA
        val fields = listOfNotNull(
            "scheme=${metadata.scheme.name}",
            "corporate=${metadata.corporate}",
            metadata.brand?.let { "brand=$it" },
            metadata.serviceType?.let { "serviceType=${it.name}" },
            metadata.issuer?.let { "issuer=$it" },
            metadata.issuerCountry?.let { "issuerCountry=$it" }
        )
        return "cardMetadata: " + fields.joinToString(", ")
    }
}
