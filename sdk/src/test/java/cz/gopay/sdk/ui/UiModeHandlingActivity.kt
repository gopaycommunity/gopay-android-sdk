package cz.gopay.sdk.ui

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity

/**
 * A host that handles the `uiMode` change itself and keeps its activity across a switch to dark
 * mode, as every React Native and Expo app does. Its theme follows the night mode the way an
 * app's DayNight theme does. Unit tests only.
 */
class UiModeHandlingActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(android.R.style.Theme_DeviceDefault_DayNight)
        super.onCreate(savedInstanceState)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        theme.applyStyle(android.R.style.Theme_DeviceDefault_DayNight, true)
    }
}
