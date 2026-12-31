package crow.ui.node

import android.graphics.Color
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.dp
import crow.ui.scrollEdgeEffect
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScrollEdgeColorTest {
    /** The page turns dark while the bar is on screen and nothing else there changes. */
    @Test
    fun theFadeRepaintsWhenItsColorChanges() {
        var page by signal(Color.WHITE)
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Box(Modifier.size(100.dp, 50.dp).scrollEdgeEffect { page }) {}
            }
            .use { app ->
                app.settle()
                assertFalse(app.host.hasPendingFrame)
                page = Color.BLACK
                flush()
                assertTrue(app.host.hasPendingFrame, "a new color asks for a frame")
            }
    }
}
