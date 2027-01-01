package crow.motion

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * An analytic spring specification, parameterized by perceptual `duration` and `bounce` (RFC §12,
 * following SwiftUI and Rune).
 *
 * Springs are the default for motion because they are *interruptible*: retargeting mid-flight
 * starts the new spring from the current position **and velocity**, so a gesture or a reversed
 * navigation never jerks. The motion is solved analytically (exact at any frame time, so dropped
 * frames never alter the trajectory).
 *
 * @param duration Period of the undamped oscillation (must be strictly positive); roughly the
 *   perceived time to visibly settle.
 * @param bounce Amount of overshoot in `(-1f, 1f)`: `0f` is critically damped (no overshoot),
 *   positive values up to `< 1f` add playful bounce, and negative values down to `> -1f` are
 *   overdamped and sluggish.
 */
public class Spring(
    public val duration: Duration = 300.milliseconds,
    public val bounce: Float = 0f,
) {
    init {
        require(duration > Duration.ZERO) { "A spring's duration must be positive, was $duration" }
        require(bounce > -1f && bounce < 1f) {
            "bounce must be in (-1, 1) (<= -1 diverges or divides by zero; >= 1 oscillates forever), was $bounce"
        }
    }

    /** Natural angular frequency (rad/s) of a unit mass. */
    internal val omega: Double = 2 * PI / (duration.inWholeNanoseconds / 1e9)

    /** Damping ratio: 1 critical, < 1 bouncy, > 1 overdamped. */
    internal val zeta: Double = if (bounce >= 0f) 1.0 - bounce else 1.0 / (1.0 + bounce)

    /**
     * Position (as displacement from the target) and velocity after [t] seconds, starting at
     * displacement [x0] with velocity [v0]. Written into [out] as `[x, v]`.
     */
    internal fun solve(x0: Double, v0: Double, t: Double, out: DoubleArray) {
        val w = omega
        val z = zeta
        when {
            abs(z - 1.0) < 1e-6 -> {
                val c = v0 + w * x0
                val e = exp(-w * t)
                out[0] = e * (x0 + c * t)
                out[1] = e * (v0 - w * c * t)
            }
            z < 1.0 -> {
                val sigma = z * w
                val wd = w * sqrt(1 - z * z)
                val a = x0
                val b = (v0 + sigma * x0) / wd
                val e = exp(-sigma * t)
                val c = cos(wd * t)
                val s = sin(wd * t)
                out[0] = e * (a * c + b * s)
                out[1] = e * ((b * wd - sigma * a) * c + (-a * wd - sigma * b) * s)
            }
            else -> {
                val root = sqrt(z * z - 1)
                val r1 = -w * (z - root)
                val r2 = -w * (z + root)
                val c2 = (v0 - r1 * x0) / (r2 - r1)
                val c1 = x0 - c2
                val e1 = exp(r1 * t)
                val e2 = exp(r2 * t)
                out[0] = c1 * e1 + c2 * e2
                out[1] = r1 * c1 * e1 + r2 * c2 * e2
            }
        }
    }

    /** Standard spring presets tuned for common UI roles. */
    public companion object {
        /** Quick and precise: toggles, presses, small moves (Rune's "snappy"). */
        public val Snappy: Spring = Spring(250.milliseconds)

        /** The default for UI movement. */
        public val Default: Spring = Spring(300.milliseconds)

        /** Unhurried: large surfaces, theme changes, route transitions. */
        public val Calm: Spring = Spring(400.milliseconds)

        /**
         * Playful overshoot for expressive spatial transitions: button releases, popping badges,
         * springy cards, and shared-element landings. Avoid for colors or opacity (effects should
         * not overshoot).
         */
        public val Bouncy: Spring = Spring(400.milliseconds, bounce = 0.25f)

        /**
         * Critically damped and unhurried (zero overshoot, slower than [Calm]): data bars, progress
         * fills, ambient shifts, and large layout expansions where abrupt motion would distract.
         */
        public val Gentle: Spring = Spring(500.milliseconds)
    }
}

/**
 * A non-reactive, time-sampled spring state machine for renderers that animate their own node
 * fields frame by frame (such as colors and layer transforms) without allocating signals or
 * flushing the reactive graph (RFC §12). Use [Animatable] when reactive bindings need to observe
 * the value.
 *
 * Starts idle at `0f`. Retarget with [start] at any time: the motion continues smoothly from the
 * current [value] and [velocity]. Not thread-safe; call on the UI/render thread.
 */
public class SpringMotion {
    private var spring: Spring = Spring.Default
    private var from = 0.0
    private var startVelocity = 0.0
    private var startNanos = -1L
    private val out = DoubleArray(2)

    /** Where the motion is heading. */
    public var target: Float = 0f
        private set

    /** The value at the last [sample]. */
    public var value: Float = 0f
        private set

    /** Velocity (units per second) at the last [sample]. */
    public var velocity: Float = 0f
        private set

    /** Whether the last [sample] found the motion still moving. */
    public var isRunning: Boolean = false
        private set

    /** Jumps to [value], at rest. */
    public fun snap(value: Float) {
        this.value = value
        target = value
        velocity = 0f
        isRunning = false
    }

    /**
     * Heads to [target] on [spring], starting from the current value and velocity; the first
     * [sample] fixes the start time. [threshold] is the smallest change anyone could see.
     * [velocity] is for a motion picked up from something else, such as a finger; by default it
     * goes on at its own.
     */
    public fun start(
        target: Float,
        spring: Spring,
        threshold: Float = 0.001f,
        velocity: Float = this.velocity,
    ) {
        this.velocity = velocity
        this.target = target
        this.spring = spring
        this.threshold = threshold
        from = value.toDouble()
        startVelocity = velocity.toDouble()
        startNanos = -1L
        isRunning =
            kotlin.math.abs(value - target) >= threshold ||
                kotlin.math.abs(velocity) >= threshold * 10
        if (!isRunning) snap(target)
    }

    private var threshold = 0.001f

    /**
     * Samples the motion at [frameNanos] (monotonic), scaled by [timeScale]; returns whether it is
     * still running. The first sample after [start] counts as one frame in, so motion starts at
     * once.
     */
    public fun sample(frameNanos: Long, timeScale: Float = Motion.timeScale): Boolean {
        if (!isRunning) return false
        if (timeScale <= 0f) {
            snap(target)
            return false
        }
        if (startNanos < 0) startNanos = frameNanos - FRAME_NANOS
        val t = (frameNanos - startNanos) / 1e9 * timeScale
        spring.solve(from - target, startVelocity, t, out)
        if (kotlin.math.abs(out[0]) < threshold && kotlin.math.abs(out[1]) < threshold * 10) {
            snap(target)
            return false
        }
        value = (target + out[0]).toFloat()
        velocity = out[1].toFloat()
        return true
    }

    private companion object {
        const val FRAME_NANOS = 16_666_667L
    }
}
