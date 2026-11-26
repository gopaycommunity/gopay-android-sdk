package com.gopay.example

import com.gopay.example.checkout.DemoCart
import org.junit.Assert.assertEquals
import org.junit.Test

/** The demo's two payment amounts: 1 Kč by default, and one above the 3DS threshold of 800 CZK. */
class DemoAmountTest {

    @Test
    fun `the default stays 1 Kc and the second is above 800 CZK`() {
        assertEquals(DemoAmount.ONE_CZK, DemoAmount.selected)
        assertEquals(100, DemoAmount.ONE_CZK.minorUnits)
        assertEquals(100_000, DemoAmount.THOUSAND_CZK.minorUnits)
        assertEquals(listOf("1 Kč", "1 000 Kč (3DS)"), DemoAmount.entries.map { it.label })
    }

    @Test
    fun `the basket comes to 1 000 Kc with the discount worked out`() {
        val cart = DemoCart.sample.charging(100_000)

        assertEquals(100_000, cart.total)
        assertEquals(DemoCart.sample.subtotal, cart.subtotal)
        assertEquals(DemoCart.sample.shipping, cart.shipping)
        assertEquals(cart.subtotal + cart.shipping - 100_000, cart.discount)
    }

    @Test
    fun `only the sandbox offers the choice, elsewhere every payment is 1 Kc`() {
        try {
            DemoAmount.selected = DemoAmount.THOUSAND_CZK

            assertEquals(DemoAmount.ONE_CZK, DemoAmount.effective(DemoEnvironment.PRODUCTION))
            assertEquals(false, DemoAmount.isOffered(DemoEnvironment.PRODUCTION))
            assertEquals(DemoAmount.ONE_CZK, DemoAmount.effective(DemoEnvironment.DEVELOPMENT))
            assertEquals(false, DemoAmount.isOffered(DemoEnvironment.DEVELOPMENT))
            assertEquals(DemoAmount.THOUSAND_CZK, DemoAmount.effective(DemoEnvironment.SANDBOX))
            assertEquals(true, DemoAmount.isOffered(DemoEnvironment.SANDBOX))
            assertEquals(
                "the checkout's basket on production",
                100,
                DemoCart.sample.charging(DemoAmount.effective(DemoEnvironment.PRODUCTION).minorUnits).total
            )
        } finally {
            DemoAmount.selected = DemoAmount.ONE_CZK
        }
    }
}
