package crow.motion

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(CrowMotionSpi::class)
class MotionSpiTest {
    @AfterTest
    fun tearDown() {
        Motion.clock = null
        Motion.timeScale = 1f
        Driver.reset()
    }

    @Test
    fun reportsStartRetargetAndFinish() {
        var frameCb: ((Long) -> Unit)? = null
        Motion.clock = FrameClock { cb -> frameCb = cb }
        Motion.timeScale = 1f

        val events = ArrayList<Pair<Any, Boolean>>()
        val retargets = ArrayList<Boolean>()
        val stop = MotionSpi.observe { token, running, retarget ->
            events += token to running
            retargets += retarget
        }
        try {
            assertTrue(MotionSpi.hasObservers)
            val anim = Animatable(0f)
            anim.animateTo(100f)
            assertEquals(listOf<Pair<Any, Boolean>>(anim to true), events)

            // Advance one frame so the spring is mid-flight, then retarget it.
            frameCb?.invoke(16_666_666L)
            assertTrue(anim.isRunning)
            anim.animateTo(200f)
            // Retarget while running MUST still report a start event.
            assertEquals(listOf<Pair<Any, Boolean>>(anim to true, anim to true), events)
            // Only the second event is flagged as a retarget of a running spring.
            assertEquals(listOf(false, true), retargets)

            // Snap stops it and reports running = false.
            anim.snapTo(200f)
            assertEquals(
                listOf<Pair<Any, Boolean>>(anim to true, anim to true, anim to false),
                events,
            )
        } finally {
            stop()
        }
        assertFalse(MotionSpi.hasObservers)
    }

    @Test
    fun reportsNaturalFinishWhenSpringSettles() {
        var frameCb: ((Long) -> Unit)? = null
        Motion.clock = FrameClock { cb -> frameCb = cb }
        Motion.timeScale = 1f

        val events = ArrayList<Pair<Any, Boolean>>()
        val stop = MotionSpi.observe { token, running, _ -> events += token to running }
        try {
            val anim = Animatable(0f)
            anim.animateTo(1f, Spring.Snappy)
            assertEquals(1, events.size)
            assertEquals(true, events[0].second)

            var t = 0L
            repeat(120) {
                val cb = frameCb ?: return@repeat
                frameCb = null
                t += 16_666_666L
                cb(t)
            }
            assertFalse(anim.isRunning)
            assertEquals(listOf<Pair<Any, Boolean>>(anim to true, anim to false), events)
        } finally {
            stop()
        }
    }
}
