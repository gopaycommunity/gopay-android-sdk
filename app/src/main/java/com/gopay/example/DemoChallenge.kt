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
import cz.gopay.sdk.model.ChallengePreference

/**
 * The `challengePreference` every charge of the demo sends, the checkout's and the console's
 * alike. `AUTO` by default, as an integration would send it; `CHALLENGE_PREFERRED` asks the
 * issuer for a 3DS challenge and `NO_CHALLENGE_PREFERRED` for none. A preference, not an order:
 * the issuer decides. On the sandbox the card and the amount decide (see [DemoAmount]). Kept for
 * the life of the process, like the environment.
 */
object DemoChallenge {
    var preference by mutableStateOf(ChallengePreference.AUTO)
}

/** The three preferences as the main menu offers them. */
@Composable
internal fun ChallengePreferencePicker() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(text = "3DS challenge on charge", fontSize = 12.sp, color = CheckoutTheme.inkMuted)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                ChallengePreference.AUTO to "Auto",
                ChallengePreference.CHALLENGE_PREFERRED to "Challenge",
                ChallengePreference.NO_CHALLENGE_PREFERRED to "No challenge"
            ).forEach { (preference, label) ->
                FilterChip(
                    selected = DemoChallenge.preference == preference,
                    onClick = { DemoChallenge.preference = preference },
                    label = { Text(label) }
                )
            }
        }
    }
}
