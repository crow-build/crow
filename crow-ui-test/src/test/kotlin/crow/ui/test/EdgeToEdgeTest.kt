package crow.ui.test

import android.app.Activity
import android.graphics.Color
import android.view.WindowManager
import crow.ui.enableEdgeToEdge
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/**
 * The window draws behind its bars once edge-to-edge is on (so scrims and sheets reach the edges).
 */
@RunWith(RobolectricTestRunner::class)
class EdgeToEdgeTest {
    @Test
    fun edgeToEdgeMakesTheBarsTransparentAndLaysOutIntoTheCutout() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        activity.enableEdgeToEdge()
        val w = activity.window
        @Suppress("DEPRECATION") // Verifies API 26–34 compatibility behavior on Robolectric.
        assertEquals(Color.TRANSPARENT, w.statusBarColor)
        @Suppress("DEPRECATION") // Verifies API 26–34 compatibility behavior on Robolectric.
        assertEquals(Color.TRANSPARENT, w.navigationBarColor)
        assertEquals(false, w.isNavigationBarContrastEnforced)
        assertEquals(
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS,
            w.attributes.layoutInDisplayCutoutMode,
        )
    }
}
