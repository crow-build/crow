package crow.ui.node

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/** Sub-stepped semi-implicit Euler spring used by glass shapes and spotlight morphing. */
internal class GlassSpring(var value: Float) {
    var target: Float = value
    private var velocity = 0f

    /** One frame of [dt] seconds; returns whether it is still moving. */
    fun step(dt: Float, stiffness: Float = 420f, damping: Float = 0.72f): Boolean {
        if (abs(target - value) < 0.05f && abs(velocity) < 0.5f) {
            value = target
            velocity = 0f
            return false
        }
        // Semi-implicit Euler, sub-stepped for stability at low frame rates.
        val c = 2f * damping * sqrt(stiffness)
        var t = dt
        while (t > 0f) {
            val h = min(t, 1f / 240f)
            velocity += (stiffness * (target - value) - c * velocity) * h
            value += velocity * h
            t -= h
        }
        return true
    }

    fun snap(v: Float) {
        value = v
        target = v
        velocity = 0f
    }
}
