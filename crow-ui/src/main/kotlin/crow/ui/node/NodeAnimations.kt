package crow.ui.node

import crow.motion.CrowMotionSpi
import crow.motion.Motion
import crow.motion.MotionSpi
import crow.motion.Spring
import crow.motion.SpringMotion
import kotlin.math.cbrt
import kotlin.math.pow

/**
 * Animations a node runs on its own fields (RFC §12): colors and layer properties springing to new
 * targets frame by frame, with no reactive graph involved. A style's binding fires once when a
 * state changes and hands the node its targets; the node interpolates (colors in OKLab, so mixes
 * stay vivid instead of going muddy through gray) and redraws only itself. Frames come from
 * [Motion.clock] (the Choreographer on Android, a hand-stepped clock in tests).
 */
internal class NodeAnimator(private val node: LNode) : NodeMotion {
    private val background = ColorMotion()
    private val overlay = ColorMotion()
    private val alpha = SpringMotion()
    private val scale = SpringMotion()
    private val tx = SpringMotion()
    private val ty = SpringMotion()
    private val elevation = SpringMotion()
    private var elevationStarted = false

    fun snapElevation(px: Float) = elevation.snap(px)

    fun animateElevation(target: Float, spring: Spring) {
        if (!elevationStarted) {
            elevation.snap(node.elevationPx)
            elevationStarted = true
        }
        if (elevation.headTo(target, spring, threshold = 0.25f)) NodeAnimations.add(this)
    }

    private var layerAnimated = false

    /** Stops a running background animation at [color] (a direct write wins over an animation). */
    fun snapBackground(color: Int) = background.snap(color)

    fun snapOverlay(color: Int) = overlay.snap(color)

    fun snapLayer(alphaValue: Float, scaleValue: Float, x: Float, y: Float) {
        alpha.snap(alphaValue)
        scale.snap(scaleValue)
        tx.snap(x)
        ty.snap(y)
    }

    /** The node went away: stop everything now rather than when the springs settle. */
    fun cancel() {
        background.snap(node.background)
        overlay.snap(node.overlayColor)
        alpha.snap(alpha.value)
        scale.snap(scale.value)
        tx.snap(tx.value)
        ty.snap(ty.value)
        elevation.snap(elevation.value)
        NodeAnimations.remove(this)
    }

    fun animateBackground(target: Int, spring: Spring) {
        if (background.start(node.background, target, spring)) NodeAnimations.add(this)
    }

    fun animateOverlay(target: Int, spring: Spring) {
        if (overlay.start(node.overlayColor, target, spring)) NodeAnimations.add(this)
    }

    fun animateLayer(
        targetAlpha: Float,
        targetScale: Float,
        x: Float,
        y: Float,
        alphaSpring: Spring,
        spatialSpring: Spring,
    ) {
        val now = node.layerProperties()
        if (!layerAnimated) {
            alpha.snap(now[0])
            tx.snap(now[1])
            ty.snap(now[2])
            scale.snap(now[3])
            layerAnimated = true
        }
        var started = alpha.headTo(targetAlpha, alphaSpring, threshold = 1f / 512)
        started = scale.headTo(targetScale, spatialSpring, threshold = 1f / 2048) or started
        started =
            tx.headTo(x, spatialSpring, threshold = 0.25f) or
                started // px: a quarter pixel is invisible
        started = ty.headTo(y, spatialSpring, threshold = 0.25f) or started
        if (started) NodeAnimations.add(this)
    }

    /**
     * Starts this motion toward [target] unless it is already heading there, and returns whether it
     * now runs from this call. A style binding can re-fire with unchanged targets on every layout;
     * restarting would report a fresh animation to `MotionSpi` each time, and an agent step's
     * settle would wait on animations nobody started.
     */
    private fun SpringMotion.headTo(target: Float, spring: Spring, threshold: Float): Boolean {
        if (isRunning && this.target == target) return false
        start(target, spring, threshold)
        return isRunning
    }

    /**
     * Advances every running motion to [frameNanos] and writes the node; returns whether any still
     * runs.
     */
    override fun tick(frameNanos: Long, timeScale: Float): Boolean {
        if (timeScale > 0f && node.isInactiveInTree()) {
            finish()
            return false
        }
        var running = false
        if (background.isRunning) {
            running = background.sample(frameNanos, timeScale) or running
            node.setBackgroundColor(background.color)
        }
        if (overlay.isRunning) {
            running = overlay.sample(frameNanos, timeScale) or running
            node.setOverlayColor(overlay.color)
        }
        if (alpha.isRunning || scale.isRunning || tx.isRunning || ty.isRunning) {
            if (alpha.isRunning) running = alpha.sample(frameNanos, timeScale) or running
            if (scale.isRunning) running = scale.sample(frameNanos, timeScale) or running
            if (tx.isRunning) running = tx.sample(frameNanos, timeScale) or running
            if (ty.isRunning) running = ty.sample(frameNanos, timeScale) or running
            node.setLayerProperties(alpha.value, tx.value, ty.value, scale.value, scale.value)
        }
        if (elevation.isRunning) {
            running = elevation.sample(frameNanos, timeScale) or running
            node.setElevation(elevation.value.coerceAtLeast(0f))
        }
        return running
    }

    /**
     * Snaps every running motion straight to its target (when no clock is installed or timeScale <=
     * 0).
     */
    override fun finish() {
        tick(0L, timeScale = 0f)
    }

    val isRunning: Boolean
        get() =
            elevation.isRunning ||
                background.isRunning ||
                overlay.isRunning ||
                alpha.isRunning ||
                scale.isRunning ||
                tx.isRunning ||
                ty.isRunning
}

/** A color springing from one value to another through OKLab (and alpha linearly). */
private class ColorMotion {
    private val progress = SpringMotion()
    private var from = 0
    private var to = 0

    var color: Int = 0
        private set

    val isRunning: Boolean
        get() = progress.isRunning

    fun snap(target: Int) {
        to = target
        color = target
        progress.snap(1f)
    }

    private val fromLab = FloatArray(3)
    private val toLab = FloatArray(3)

    /** Heads to [target]; returns whether this call started or retargeted the motion. */
    fun start(current: Int, target: Int, spring: Spring): Boolean {
        if (target == to && progress.isRunning) return false
        val start = if (progress.isRunning) color else current
        if (!progress.isRunning && start == target)
            return false // nothing changes: no animation, no frames
        from = start
        to = target
        Oklab.endpoints(from, to, fromLab, toLab) // once per animation, not per frame
        progress.snap(0f)
        progress.start(1f, spring, threshold = 1f / 512)
        color = from
        return progress.isRunning
    }

    fun sample(frameNanos: Long, timeScale: Float = Motion.timeScale): Boolean {
        val running = progress.sample(frameNanos, timeScale)
        color =
            if (running)
                Oklab.mix(fromLab, toLab, from ushr 24, to ushr 24, progress.value.coerceIn(0f, 1f))
            else to
        return running
    }
}

/** A motion [NodeAnimations] steps once per frame. */
internal interface NodeMotion {
    /** Advances to [frameNanos]; returns whether it still runs. */
    fun tick(frameNanos: Long, timeScale: Float = Motion.timeScale): Boolean

    /** Jumps to the end: there are no frames to come. */
    fun finish()
}

/** Drives running node animations from [Motion.clock], one frame request for all of them. */
internal object NodeAnimations {
    private val active = LinkedHashSet<NodeMotion>()
    private val scratch = ArrayList<NodeMotion>()
    /**
     * The clock a frame was requested from, until it ticks (a swapped clock gets its own request).
     */
    private var requestedOn: crow.motion.FrameClock? = null
    private val onFrame: (Long) -> Unit = ::tick

    @OptIn(CrowMotionSpi::class)
    private fun reportMotion(animator: NodeMotion, running: Boolean, retarget: Boolean = false) {
        if (MotionSpi.hasObservers) MotionSpi.report(animator, running, retarget)
    }

    fun add(animator: NodeMotion) {
        val retarget = !active.add(animator)
        val clock = Motion.clock
        if (clock == null || Motion.timeScale <= 0f) {
            finishAll()
            return
        }
        reportMotion(animator, running = true, retarget = retarget)
        request()
    }

    fun remove(animator: NodeMotion) {
        if (active.remove(animator)) {
            reportMotion(animator, running = false)
        }
    }

    private fun request() {
        if (active.isEmpty()) return
        val clock = Motion.clock
        if (clock == null || Motion.timeScale <= 0f) {
            finishAll()
            return
        }
        if (requestedOn === clock) return
        requestedOn = clock
        clock.requestFrame(onFrame)
    }

    private fun tick(frameNanos: Long) {
        requestedOn = null
        if (active.isEmpty()) return
        scratch.clear()
        scratch.addAll(active)
        for (i in 0 until scratch.size) {
            val animator = scratch[i]
            if (!animator.tick(frameNanos)) {
                if (active.remove(animator)) {
                    reportMotion(animator, running = false)
                }
            }
        }
        scratch.clear()
        request()
    }

    /** No clock (or animations removed): every motion jumps to its target. */
    private fun finishAll() {
        scratch.clear()
        scratch.addAll(active)
        active.clear()
        for (i in 0 until scratch.size) {
            val animator = scratch[i]
            animator.finish()
            reportMotion(animator, running = false)
        }
        scratch.clear()
    }

    /** Test support. */
    internal fun reset() {
        active.clear()
        scratch.clear()
        requestedOn = null
    }
}

/**
 * sRGB ↔ OKLab (Björn Ottosson's), for perceptual color interpolation: a mix of two saturated
 * colors keeps its saturation instead of passing through gray, as Rune and CSS `oklab` do.
 */
internal object Oklab {
    fun mix(from: Int, to: Int, t: Float): Int {
        if (t <= 0f) return from
        if (t >= 1f) return to
        val a = FloatArray(3)
        val b = FloatArray(3)
        endpoints(from, to, a, b)
        return mix(a, b, from ushr 24, to ushr 24, t)
    }

    /**
     * The OKLab endpoints of a mix from [from] to [to]. A fully transparent endpoint has no color
     * of its own, so it takes the other's: fading a translucent white overlay in from transparent
     * (black, as stored) stays white instead of passing through gray.
     */
    fun endpoints(from: Int, to: Int, outFrom: FloatArray, outTo: FloatArray) {
        val f = if (from ushr 24 == 0) to else from
        val t = if (to ushr 24 == 0) from else to
        toOklab(f, outFrom)
        toOklab(t, outTo)
    }

    fun mix(a: FloatArray, b: FloatArray, fromAlpha: Int, toAlpha: Int, t: Float): Int {
        val l = a[0] + (b[0] - a[0]) * t
        val aa = a[1] + (b[1] - a[1]) * t
        val bb = a[2] + (b[2] - a[2]) * t
        val alpha = (fromAlpha + (toAlpha - fromAlpha) * t).toInt().coerceIn(0, 255)
        return fromOklab(l, aa, bb, alpha)
    }

    private fun toLinear(c: Int): Float {
        val v = c / 255f
        return if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    }

    private fun toSrgb(v: Float): Int {
        val c = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
        return (c * 255f + 0.5f).toInt().coerceIn(0, 255)
    }

    fun toOklab(argb: Int): FloatArray = FloatArray(3).also { toOklab(argb, it) }

    fun toOklab(argb: Int, out: FloatArray) {
        val r = toLinear((argb shr 16) and 0xFF)
        val g = toLinear((argb shr 8) and 0xFF)
        val b = toLinear(argb and 0xFF)
        val l = cbrt(0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b)
        val m = cbrt(0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b)
        val s = cbrt(0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b)
        out[0] = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s
        out[1] = 1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s
        out[2] = 0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s
    }

    fun fromOklab(l: Float, a: Float, b: Float, alpha: Int): Int {
        val l1 = (l + 0.3963377774f * a + 0.2158037573f * b).let { it * it * it }
        val m1 = (l - 0.1055613458f * a - 0.0638541728f * b).let { it * it * it }
        val s1 = (l - 0.0894841775f * a - 1.2914855480f * b).let { it * it * it }
        val r = toSrgb(4.0767416621f * l1 - 3.3077115913f * m1 + 0.2309699292f * s1)
        val g = toSrgb(-1.2684380046f * l1 + 2.6097574011f * m1 - 0.3413193965f * s1)
        val bl = toSrgb(-0.0041960863f * l1 - 0.7034186147f * m1 + 1.7076147010f * s1)
        return (alpha shl 24) or (r shl 16) or (g shl 8) or bl
    }
}
