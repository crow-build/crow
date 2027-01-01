package crow.ui

import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import crow.signals.signal
import crow.style.Interaction
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

/**
 * A press belongs to its button while the finger is on it: off it, it lets go; back, it returns.
 */
@RunWith(RobolectricTestRunner::class)
class PressFollowTest {
    private val page = ScrollState()
    private val press = Interaction()
    private val covered = signal(false)
    private var clicks = 0
    private var downTime = 0L

    private val pressed
        get() = press.has(Interaction.PRESSED)

    private fun app(scrolls: Boolean) =
        headless(widthDp = 400, heightDp = 400, density = 1f) {
            Box(Modifier.fillMaxSize()) {
                Column(
                    if (scrolls) Modifier.fillMaxSize().verticalScroll(page)
                    else Modifier.fillMaxSize()
                ) {
                    Box(Modifier.size(200.dp, 100.dp))
                    ButtonBase({ clicks++ }, Modifier.size(200.dp, 50.dp), interaction = press) {
                        Text("Go")
                    }
                    if (scrolls) Box(Modifier.size(200.dp, 2000.dp))
                }
                if (covered.value) Box(Modifier.fillMaxSize().clickable {})
            }
        }

    private fun HeadlessApp.touch(action: Int, x: Float, y: Float) {
        if (action == MotionEvent.ACTION_DOWN) downTime = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        host.dispatchTouchEvent(event)
        event.recycle()
        ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
    }

    private fun HeadlessApp.press(x: Float, y: Float) {
        touch(MotionEvent.ACTION_DOWN, x, y)
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertTrue(pressed)
    }

    @Test
    fun aThumbThatDriftsSidewaysInAListStillTaps() {
        app(scrolls = true).use { app ->
            app.press(50f, 125f)
            for (x in 60..150 step 15) app.touch(MotionEvent.ACTION_MOVE, x.toFloat(), 127f)
            assertTrue(pressed)
            app.touch(MotionEvent.ACTION_UP, 150f, 127f)
            assertEquals(1, clicks)
        }
    }

    @Test
    fun afterDriftingTheListCanStillTakeTheFinger() {
        app(scrolls = true).use { app ->
            app.press(50f, 125f)
            app.touch(MotionEvent.ACTION_MOVE, 90f, 125f)
            for (y in 115 downTo 15 step 10) app.touch(MotionEvent.ACTION_MOVE, 90f, y.toFloat())
            assertTrue(page.value > 20, "scrolled ${page.value}")
            assertFalse(pressed)
            app.touch(MotionEvent.ACTION_UP, 90f, 15f)
            assertEquals(0, clicks)
        }
    }

    @Test
    fun offTheButtonItLetsGoAndBackOnItReturns() {
        for (scrolls in listOf(false, true)) {
            clicks = 0
            app(scrolls).use { app ->
                app.press(150f, 125f)
                app.touch(MotionEvent.ACTION_MOVE, 300f, 125f)
                assertFalse(pressed, "off it, scrolls=$scrolls")
                app.touch(MotionEvent.ACTION_MOVE, 180f, 125f)
                assertTrue(pressed, "back on it, scrolls=$scrolls")
                app.touch(MotionEvent.ACTION_MOVE, 300f, 125f)
                app.touch(MotionEvent.ACTION_UP, 300f, 125f)
                assertEquals(0, clicks)
                assertFalse(pressed)
            }
        }
    }

    @Test
    fun lettingGoJustBesideItCounts() {
        app(scrolls = false).use { app ->
            val slop = ViewConfiguration.get(app.host.context).scaledTouchSlop
            app.press(150f, 125f)
            app.touch(MotionEvent.ACTION_MOVE, 199f + slop, 125f)
            assertTrue(pressed)
            app.touch(MotionEvent.ACTION_UP, 199f + slop, 125f)
            assertEquals(1, clicks)
            app.press(150f, 125f)
            app.touch(MotionEvent.ACTION_MOVE, 201f + slop, 125f)
            app.touch(MotionEvent.ACTION_UP, 201f + slop, 125f)
            assertEquals(1, clicks)
        }
    }

    @Test
    fun somethingThatCoversItTakesThePress() {
        app(scrolls = false).use { app ->
            app.press(150f, 125f)
            covered.value = true
            app.frame()
            app.touch(MotionEvent.ACTION_UP, 205f, 125f)
            assertEquals(0, clicks)
        }
    }
}
