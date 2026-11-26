package cz.gopay.sdk.ui

import android.content.res.Configuration
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.ComposeView
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.RobolectricTestRunner

/**
 * The colors an unthemed card form takes from the host's theme follow a switch to dark mode in
 * a host that keeps its activity across it (R11), as a React Native or Expo app does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CardFormDarkModeTest {

    @Test
    fun `the default label color follows a switch to dark mode without a new activity`() {
        val controller = Robolectric.buildActivity(UiModeHandlingActivity::class.java).setup()
        val activity = controller.get()
        var labelColor by mutableStateOf(Color.Unspecified)
        activity.setContentView(ComposeView(activity).apply {
            setContent { labelColor = PaymentCardFormTheme().resolvedLabelColor() }
        })
        ShadowLooper.idleMainLooper()
        val light = labelColor
        assertTrue("dark text in the light theme", light.luminance() < 0.5f)

        RuntimeEnvironment.setQualifiers("+night")
        val night = Configuration(activity.resources.configuration)
        controller.configurationChange(night)
        ShadowLooper.idleMainLooper()

        assertSame("the same activity, not a new one", activity, controller.get())
        assertNotEquals(light, labelColor)
        assertTrue("light text in the dark theme", labelColor.luminance() > 0.5f)
    }
}
