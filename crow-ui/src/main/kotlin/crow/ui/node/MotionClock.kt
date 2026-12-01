package crow.ui.node

import android.animation.ValueAnimator
import android.os.Build
import android.provider.Settings
import android.view.Choreographer
import crow.motion.FrameClock
import crow.motion.Motion

/**
 * [FrameClock] backed by Android's [Choreographer] (RFC §8.6, §12).
 *
 * Aligns spring and node animations with display vsync so animation ticks run inside the
 * Choreographer callback before that frame's layout and draw passes. Installed automatically by
 * [CrowView] when attached (along with reading the system animator duration scale into
 * `Motion.timeScale`).
 */
public object ChoreographerFrameClock : FrameClock {
    /**
     * Posts [onFrame] to run on the next Choreographer vsync callback with the frame timestamp in
     * nanoseconds.
     *
     * Must be called on the main thread (or a thread with a [Choreographer] looper).
     */
    override fun requestFrame(onFrame: (frameTimeNanos: Long) -> Unit) {
        Choreographer.getInstance().postFrameCallback { onFrame(it) }
    }

    /**
     * Installs this clock (once per process; hosts call it) and follows the system's animator
     * duration scale: developer options' slow animations slow Crow's too, and "remove animations"
     * (scale 0, also an accessibility setting) makes every animation jump to its end.
     */
    internal fun install(context: android.content.Context) {
        if (Motion.clock == null) {
            Motion.clock = this
            crow.ui.LoopingPhaseDriver.clockInstalled()
        }
        val scale =
            if (Build.VERSION.SDK_INT >= 26) {
                ValueAnimator.getDurationScale()
            } else {
                Settings.Global.getFloat(
                    context.contentResolver,
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                )
            }
        Motion.timeScale = if (scale <= 0f) 0f else 1f / scale
    }
}
