package crow.ui.node

import android.content.Context
import android.view.ViewConfiguration
import android.view.animation.AnimationUtils
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * A fling along one axis, on Android's own friction curve (the physics of the platform's
 * `OverScroller`, which Compose uses too), so lists coast exactly as far and as long as elsewhere
 * on the phone.
 *
 * Not `OverScroller` itself: Qualcomm builds hook it to draw frames ahead of the display during a
 * fling. That leaves an extra frame queued, often through the next drag as well, so everything on
 * screen follows the finger one refresh late.
 */
internal class Fling(context: Context) {
    // Friction times gravity in px/s², at the screen's density (inches per metre × dpi).
    private val drag =
        ViewConfiguration.getScrollFriction() *
            (GRAVITY * 39.37f * context.resources.displayMetrics.density * 160f * 0.84f)
    private var start = 0L
    private var duration = 0
    private var distance = 0f

    var isFinished: Boolean = true
        private set

    /** How far it has moved, in px from where it began. */
    var position: Int = 0
        private set

    /** Its speed now in px/s, never negative. */
    var speed: Float = 0f
        private set

    fun start(velocity: Float) {
        position = 0
        speed = abs(velocity)
        isFinished = velocity == 0f
        if (isFinished) return
        start = AnimationUtils.currentAnimationTimeMillis()
        val l = ln(INFLEXION * abs(velocity) / drag)
        duration = (1000.0 * exp(l / (DECELERATION - 1.0))).toInt()
        // Whole pixels, as the platform's.
        distance = (drag * exp(DECELERATION / (DECELERATION - 1.0) * l)).toInt() * sign(velocity)
    }

    /** Moves to the current frame's time. Returns false when the fling had already ended. */
    fun advance(): Boolean {
        if (isFinished) return false
        val elapsed = AnimationUtils.currentAnimationTimeMillis() - start
        if (elapsed > duration) {
            position = distance.roundToInt()
            speed = 0f
            isFinished = true
            return true
        }
        val t = elapsed.coerceAtLeast(0L).toFloat() / duration
        // The curve is a Bézier in (time, distance): find the parameter at this time.
        var low = 0f
        var high = 1f
        repeat(16) {
            val mid = (low + high) / 2f
            if (bezier(mid, TIME_1, TIME_2) < t) low = mid else high = mid
        }
        val a = (low + high) / 2f
        position = (bezier(a, DISTANCE_1, DISTANCE_2) * distance).roundToInt()
        speed =
            slope(a, DISTANCE_1, DISTANCE_2) / slope(a, TIME_1, TIME_2) * abs(distance) /
                duration * 1000f
        return true
    }

    fun stop() {
        isFinished = true
    }

    private fun bezier(a: Float, p1: Float, p2: Float): Float =
        3f * a * (1f - a) * ((1f - a) * p1 + a * p2) + a * a * a

    private fun slope(a: Float, p1: Float, p2: Float): Float {
        val b = 1f - a
        return 3f * b * b * p1 + 6f * a * b * (p2 - p1) + 3f * a * a * (1f - p2)
    }

    private companion object {
        const val GRAVITY = 9.80665f
        val DECELERATION = ln(0.78) / ln(0.9)
        // Where the curve turns from its steep start into its long tail.
        const val INFLEXION = 0.35f
        const val DISTANCE_1 = 0.5f
        const val DISTANCE_2 = 1f
        const val TIME_1 = DISTANCE_1 * INFLEXION
        const val TIME_2 = 1f - DISTANCE_2 * (1f - INFLEXION)
    }
}
