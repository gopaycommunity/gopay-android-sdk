package com.gopay.example

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gopay.example.checkout.CheckoutTheme

/**
 * The amount every payment of the demo is created for, the checkout's and the console's alike.
 * 1 Kč by default, as before; 1 000 Kč is above the 800 CZK from which a card marked "C"
 * (Challenge) in GoPay's sandbox card table forces a 3DS challenge, so the challenge screen can be
 * tried on a real challenge. Kept for the life of the process, like [DemoChallenge]. The iOS demo
 * offers the same two in the same place.
 *
 * Only the sandbox offers the choice. Against production, where a real card is charged, and
 * against a development gateway every payment is 1 Kč, and [effective] ignores a 1 000 Kč
 * picked before.
 *
 * @property minorUnits the amount as the gateway takes it, in hellers.
 */
enum class DemoAmount(val minorUnits: Int, val label: String) {
    ONE_CZK(100, "1 Kč"),
    THOUSAND_CZK(100_000, "1 000 Kč (3DS)");

    companion object {
        /** The amount picked on the main menu. */
        var selected by mutableStateOf(ONE_CZK)

        /** Whether the main menu offers the choice: only against the sandbox. */
        fun isOffered(environment: DemoEnvironment = DemoConfig.environment): Boolean =
            environment == DemoEnvironment.SANDBOX

        /** The amount payments are created for: the one picked on the sandbox, 1 Kč elsewhere. */
        fun effective(environment: DemoEnvironment = DemoConfig.environment): DemoAmount =
            if (isOffered(environment)) selected else ONE_CZK
    }
}

/** The two amounts as the main menu offers them, under the 3DS preference. */
@Composable
internal fun PaymentAmountPicker() {
    if (!DemoAmount.isOffered()) return
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(text = "Payment amount", fontSize = 12.sp, color = CheckoutTheme.inkMuted)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DemoAmount.entries.forEach { amount ->
                FilterChip(
                    selected = DemoAmount.selected == amount,
                    onClick = { DemoAmount.selected = amount },
                    label = { Text(amount.label) }
                )
            }
        }
    }
}
