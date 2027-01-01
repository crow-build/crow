package crow.bench.glasslab

import android.view.Choreographer
import android.view.KeyEvent
import crow.motion.FrameClock

/**
 * Runs Crow's animations a few frames at a time and holds them there, so what is on the display in
 * the middle of one can be looked at, and two builds can be compared at the same moment of it
 * (stale.sh). Each frame is 1/60 s of animation however long it took to draw. F2 holds, F1 runs
 * [FRAMES] frames, F3 runs freely.
 */
internal class StepClock : FrameClock {
    private val waiting = ArrayList<(Long) -> Unit>()
    private var left = Int.MAX_VALUE
    private var isPosted = false
    private var now = System.nanoTime()

    override fun requestFrame(onFrame: (frameTimeNanos: Long) -> Unit) {
        waiting += onFrame
        post()
    }

    private fun post() {
        if (isPosted || left <= 0 || waiting.isEmpty()) return
        isPosted = true
        Choreographer.getInstance().postFrameCallback {
            isPosted = false
            left--
            now += FRAME_NANOS
            val batch = waiting.toList()
            waiting.clear()
            for (onFrame in batch) onFrame(now)
            post()
        }
    }

    fun onKey(event: KeyEvent): Boolean {
        val frames =
            when (event.keyCode) {
                KeyEvent.KEYCODE_F1 -> FRAMES
                KeyEvent.KEYCODE_F2 -> 0
                KeyEvent.KEYCODE_F3 -> Int.MAX_VALUE
                else -> return false
            }
        if (event.action == KeyEvent.ACTION_DOWN) {
            left = frames
            post()
        }
        return true
    }

    private companion object {
        const val FRAMES = 5
        const val FRAME_NANOS = 16_666_667L
    }
}
