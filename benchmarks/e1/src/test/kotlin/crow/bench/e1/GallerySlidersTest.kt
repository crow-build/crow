package crow.bench.e1

import android.os.SystemClock
import android.view.MotionEvent
import crow.material3.MaterialTheme
import crow.ui.test.headless
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Opens and exercises [SlidersGallery] on the headless harness (continuous drag with value label,
 * discrete step snapping, and disabled slider).
 */
@RunWith(RobolectricTestRunner::class)
class GallerySlidersTest {

    @Test
    fun slidersGalleryExercisesContinuousDiscreteAndDisabled() {
        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme { SlidersGallery() }
            }
            .use { app ->
                app.settle()
                val continuous = app.find("Volume slider")
                val discrete = app.find("Brightness slider")
                val disabled = app.find("Disabled slider")

                // Drag the continuous slider and confirm its value label bubble appears and
                // disappears.
                val startX = continuous.left * app.density + 20f
                val endX = continuous.right * app.density - 20f
                val y = continuous.centerY * app.density
                val downTime = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, startX, y, 0)
                app.host.onTouchEvent(down)
                down.recycle()
                val move =
                    MotionEvent.obtain(downTime, downTime + 16, MotionEvent.ACTION_MOVE, endX, y, 0)
                app.host.onTouchEvent(move)
                move.recycle()
                app.settle()
                assertTrue("commits: 0" in app.dump(), "commit count should still be 0 mid-drag")

                val up =
                    MotionEvent.obtain(downTime, downTime + 32, MotionEvent.ACTION_UP, endX, y, 0)
                app.host.onTouchEvent(up)
                up.recycle()
                app.settle()
                assertTrue(
                    "commits: 1" in app.dump(),
                    "commit count should increment after drag finishes:\n${app.dump()}",
                )

                // Tap near the right end of the discrete slider -> snaps to 100%.
                app.tap(discrete.right - 8f, discrete.centerY)
                app.settle()
                assertNotNull(
                    app.findOrNull("100%"),
                    "discrete slider should snap to 100%:\n${app.dump()}",
                )

                // Disabled slider remains at 40%.
                app.tap(disabled.right - 10f, disabled.centerY)
                app.settle()
                assertNotNull(
                    app.findOrNull("40%"),
                    "disabled slider should remain at 40%:\n${app.dump()}",
                )
                assertNull(app.findOrNull("commits: 2"), "disabled slider must not trigger commits")
            }
    }
}
