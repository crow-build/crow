package crow.ui.node

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/** When the glass may copy the screen to read its tone: a copy costs a moving screen a frame. */
class TonePacerTest {
    private val start = 5_000_000_000L
    private val ms = 1_000_000L

    /** Frames 8 ms apart for [duration] ms; returns when copies were made, in ms from the start. */
    private fun TonePacer.run(duration: Long, moving: Boolean): List<Long> {
        val copies = ArrayList<Long>()
        for (t in 0L until duration + 400) {
            val now = start + t * ms
            if (t < duration && t % 8 == 0L) changed(now, moving)
            val pending = copies.isEmpty() || copies.last() < duration
            if (pending && due(now) <= now) {
                sampled(now)
                copies += t
            }
        }
        return copies
    }

    @Test
    fun aMenuOpeningIsReadOnceItRests() {
        val copies = TonePacer().run(duration = 480, moving = true)
        assertEquals(1, copies.size, "$copies")
        assertTrue(copies.single() in 480 + 40..480 + 60, "$copies")
    }

    @Test
    fun scrollingUnderGlassAtRestIsReadFourTimesASecondButNotAsItStarts() {
        val copies = TonePacer().run(duration = 1000, moving = false)
        assertEquals(250, copies.first())
        assertTrue(copies.zipWithNext().all { (a, b) -> b - a >= 250 }, "$copies")
        assertTrue(copies.size in 4..5, "$copies")
    }

    @Test
    fun glassThatNeverRestsIsStillRead() {
        val copies = TonePacer().run(duration = 3000, moving = true)
        assertEquals(1000, copies.first())
    }

    @Test
    fun aSingleChangeIsReadRightAfterIt() {
        assertEquals(listOf(50L), TonePacer().run(duration = 1, moving = false))
    }
}
