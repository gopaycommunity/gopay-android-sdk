package cz.gopay.sdk.ui

import android.content.Intent
import android.widget.ImageButton
import android.widget.Toolbar
import androidx.test.core.app.ApplicationProvider
import cz.gopay.sdk.exception.GopayErrorCodes
import cz.gopay.sdk.exception.GopaySDKException
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * The 3DS screen's close button (W8) and its single bar (V5), on the real activity under
 * Robolectric. The WebView does not load anything here; the bar and the button do not need it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaymentVerificationScreenTest {

    private val result = CompletableDeferred<Boolean>()

    @After
    fun tearDown() {
        PaymentVerificationBridge.reset()
    }

    private fun launch(): org.robolectric.android.controller.ActivityController<PaymentVerificationActivity> {
        val owner = PaymentVerificationBridge.register(result)!!
        val intent = Intent(ApplicationProvider.getApplicationContext(), PaymentVerificationActivity::class.java)
            .putExtra(PaymentVerificationActivity.EXTRA_REDIRECT_URL, "https://acs.example.com/challenge")
            .putExtra(PaymentVerificationActivity.EXTRA_RETURN_URL, "https://shop.example/return")
            .putExtra(PaymentVerificationActivity.EXTRA_OWNER_ID, owner.id)
        return Robolectric.buildActivity(PaymentVerificationActivity::class.java, intent).setup()
    }

    private fun closeButton(activity: PaymentVerificationActivity): ImageButton? {
        val toolbar = activity.window.decorView.findViewsOfType(Toolbar::class.java).single()
        return (0 until toolbar.childCount).map(toolbar::getChildAt).filterIsInstance<ImageButton>().singleOrNull()
    }

    @Test
    fun `the close button reports the challenge closed, as Back does`() {
        val activity = launch().get()
        val close = closeButton(activity)
        assertNotNull("a close button in the bar", close)
        assertEquals("read as the system's Cancel", activity.getString(android.R.string.cancel), close!!.contentDescription)

        close.performClick()
        ShadowLooper.idleMainLooper()

        assertTrue(activity.isFinishing)
        val error = runCatching { result.getCompleted() }.exceptionOrNull()
        assertEquals(GopayErrorCodes.PAYMENT_CANCELLED, (error as? GopaySDKException)?.code)
    }

    @Test
    fun `the screen has one bar, its own, whatever the host theme carries`() {
        // The activity runs on the default theme Robolectric gives an app without one, a
        // framework theme with an action bar: the case that drew two bars.
        val activity = launch().get()

        assertNull("no window action bar", activity.actionBar)
        assertFalse(activity.window.hasFeature(android.view.Window.FEATURE_ACTION_BAR))
        assertEquals(1, activity.window.decorView.findViewsOfType(Toolbar::class.java).size)
    }

    private fun <T : android.view.View> android.view.View.findViewsOfType(type: Class<T>): List<T> {
        val found = mutableListOf<T>()
        fun walk(view: android.view.View) {
            if (type.isInstance(view)) found += type.cast(view)!!
            if (view is android.view.ViewGroup) (0 until view.childCount).forEach { walk(view.getChildAt(it)) }
        }
        walk(this)
        return found
    }
}
