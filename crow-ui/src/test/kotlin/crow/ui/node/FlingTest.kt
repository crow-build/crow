package crow.ui.node

import android.widget.OverScroller
import androidx.test.core.app.ApplicationProvider
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** Crow's fling must feel like the platform's: the same path in the same time. */
@RunWith(RobolectricTestRunner::class)
class FlingTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun advance(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    @Test
    fun itFollowsThePlatformsFling() {
        for (velocity in listOf(60, -350, 1_200, -4_000, 9_000, 21_000)) {
            val platform = OverScroller(context)
            platform.fling(0, 0, 0, velocity, 0, 0, Int.MIN_VALUE / 2, Int.MAX_VALUE / 2)
            val ours = Fling(context)
            ours.start(velocity.toFloat())
            var frames = 0
            while (true) {
                advance(8)
                val going = platform.computeScrollOffset()
                assertEquals(going, ours.advance(), "$velocity px/s ends after $frames frames")
                if (!going) break
                frames++
                assertTrue(
                    abs(platform.currY - ours.position) <= 1 + abs(platform.finalY) / 1000,
                    "$velocity px/s, frame $frames: ${platform.currY} against ${ours.position}",
                )
                if (!platform.isFinished) {
                    val off = abs(platform.currVelocity - ours.speed)
                    assertTrue(off <= 5 + abs(velocity) * 0.02f, "$velocity px/s, frame $frames: speed off by $off")
                }
            }
            assertEquals(platform.finalY.toFloat(), ours.position.toFloat(), 1f)
            assertTrue(frames > 3)
        }
    }

    @Test
    fun aStoppedFlingStaysWhereItWas() {
        val fling = Fling(context)
        fling.start(3_000f)
        advance(40)
        assertTrue(fling.advance())
        val at = fling.position
        assertTrue(at > 0)
        fling.stop()
        advance(40)
        assertFalse(fling.advance())
        assertEquals(at, fling.position)
        fling.start(0f)
        assertTrue(fling.isFinished)
    }
}
