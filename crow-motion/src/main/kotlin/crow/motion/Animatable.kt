package crow.motion

import crow.signals.Disposable
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Owner
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.untrack
import kotlin.math.abs

/**
 * Delivers frame callbacks to running animations (RFC §12).
 *
 * A renderer installs its platform clock into [Motion.clock] (Crow UI installs a
 * Choreographer-backed clock); unit tests install a manual clock they step deterministically.
 */
public fun interface FrameClock {
    /**
     * Schedules [onFrame] to run once on the next frame, receiving the monotonic frame timestamp in
     * nanoseconds. Must invoke [onFrame] on the UI/graph thread.
     */
    public fun requestFrame(onFrame: (frameTimeNanos: Long) -> Unit)
}

/**
 * Global motion settings shared by all [Animatable] instances (RFC §12).
 *
 * Read and mutated on the UI/graph thread.
 */
public object Motion {
    /**
     * Frame source for running animations; installed by the renderer host. When `null`, animations
     * snap immediately to their targets instead of advancing frame by frame.
     */
    public var clock: FrameClock? = null

    /**
     * Speed multiplier applied to every animation's elapsed time: `1f` is real time, `0.25f` is
     * quarter-speed slow motion for debugging, and `<= 0f` settles animations immediately (matching
     * the system's "remove animations" accessibility preference).
     */
    public var timeScale: Float = 1f
}

/**
 * A float that moves toward its targets on analytic springs, frame by frame, outside the reactive
 * graph's transitions (RFC §12): its value is backed by an immediate-lane external signal, so a
 * held transition never freezes an animation and an `action { }` never stages one.
 *
 * Read it in a binding (for example `Modifier.graphicsLayer(alpha = fade.value)`): each frame
 * writes the new value and only those bindings run, in the cheapest render phase they need (layer
 * properties update without re-recording drawing or re-measuring layout).
 *
 * **Threading & lifetime:** Call all methods on the UI/graph thread. Unlike [animateFloat], a raw
 * [Animatable] is not tied to a [crow.signals.Owner]—call [bindToOwner] (or [snapTo] in an
 * [crow.signals.onCleanup] callback) if you create one directly inside a component and want
 * in-flight frames to stop on dormancy and disposal.
 *
 * @param initial Starting value (at rest, with zero velocity).
 * @param threshold How close to its target (in value units, and `threshold * 10` in units/s for
 *   velocity) the spring must be to count as settled: pick the smallest visible change (for example
 *   `1f / 255f` for alpha, `0.5f` for pixel positions).
 */
public class Animatable(initial: Float, private val threshold: Float = 0.001f) : Read<Float> {
    private val state = externalSignal(initial, lane = Lane.Immediate)
    private var runningValue: Boolean = false
    private var runningSignal: crow.signals.Signal<Boolean>? = null

    private fun setRunning(next: Boolean) {
        if (runningValue == next && runningSignal == null) return
        runningValue = next
        runningSignal?.value = next
    }

    /**
     * Current velocity in units per second (what a retargeted [animateTo] continues from).
     * Untracked; read on the UI/graph thread.
     */
    public var velocity: Float = 0f
        private set

    /**
     * The value this animatable is heading toward (equals [value] when idle). Untracked; read on
     * the UI/graph thread.
     */
    public var target: Float = initial
        private set

    // Owned by Driver. A canceled animation immediately gives up its place in the current frame.
    internal var driverIndex: Int = -1

    private var spring: Spring = Spring.Default
    private var startValue = 0.0
    private var startVelocity = 0.0
    private var elapsed = 0.0
    private var onEnd: ((finished: Boolean) -> Unit)? = null
    private var boundOwner: Owner? = null
    private var ownerBinding: Disposable? = null

    /** The current animated value. Tracked on the immediate lane. */
    override val value: Float
        get() = state.value

    /** Returns the current animated value without subscribing the current observer. */
    override fun peek(): Float = state.peek()

    /**
     * `true` while a spring is actively stepping toward [target]. Tracked on the immediate lane.
     */
    public val isRunning: Boolean
        get() =
            (runningSignal
                    ?: externalSignal(runningValue, Equality.Structural, Lane.Immediate).also {
                        runningSignal = it
                    })
                .value

    /**
     * Animates to [target] on [spring], continuing from the current value and [velocity] (a running
     * animation is retargeted smoothly, never restarted from rest).
     *
     * [onEnd] runs on the UI/graph thread when the spring settles (`finished = true`) or if this
     * animation is interrupted by another [animateTo] or [snapTo] (`finished = false`). When
     * [Motion.clock] is `null`, [Motion.timeScale] `<= 0f`, [target] is non-finite, or the value is
     * already within `threshold` of [target], finishes synchronously and invokes `onEnd(true)`.
     */
    public fun animateTo(
        target: Float,
        spring: Spring = Spring.Default,
        onEnd: ((finished: Boolean) -> Unit)? = null,
    ) {
        val previous = this.onEnd
        this.onEnd = null
        previous?.invoke(false)
        this.target = target
        this.spring = spring
        startValue = state.peek().toDouble()
        startVelocity = velocity.toDouble()
        elapsed = 0.0
        this.onEnd = onEnd
        if (
            Motion.clock == null ||
                Motion.timeScale <= 0f ||
                boundOwner?.isActive == false ||
                !target.isFinite() ||
                settled(startValue - target, startVelocity)
        ) {
            finish()
            return
        }
        val wasRunning = runningValue
        if (!wasRunning) {
            setRunning(true)
            Driver.add(this)
        }
        reportMotion(running = true, retarget = wasRunning)
    }

    /**
     * Jumps to [value] and stops. [velocity] is what the next [animateTo] starts from: zero for a
     * plain jump, the finger's speed when a gesture drives the value frame by frame (so letting go
     * continues the motion instead of starting from rest).
     */
    public fun snapTo(value: Float, velocity: Float = 0f) {
        val previous = onEnd
        onEnd = null
        target = value
        this.velocity = velocity
        state.value = value
        if (runningValue) {
            setRunning(false)
            Driver.remove(this)
            reportMotion(running = false)
        }
        previous?.invoke(false)
    }

    private fun settled(displacement: Double, v: Double): Boolean =
        abs(displacement) < threshold && abs(v) < threshold * 10

    /** Advances by [dt] seconds of animation time; returns whether it is still running. */
    internal fun step(dt: Double, scratch: DoubleArray): Boolean {
        elapsed += dt
        spring.solve(startValue - target, startVelocity, elapsed, scratch)
        val x = scratch[0]
        val v = scratch[1]
        if (settled(x, v)) {
            finish()
            return false
        }
        velocity = v.toFloat()
        state.value = (target + x).toFloat()
        return true
    }

    internal fun finish() {
        velocity = 0f
        state.value = target
        if (runningValue) {
            setRunning(false)
            Driver.remove(this)
            reportMotion(running = false)
        }
        val end = onEnd
        onEnd = null
        end?.invoke(true)
    }

    internal fun bindOwner(owner: Owner?): Animatable {
        if (owner == null || boundOwner === owner) return this
        val previousBinding = ownerBinding
        ownerBinding = null
        boundOwner = owner
        previousBinding?.dispose()
        if (owner.isDisposed) {
            if (runningValue) snapTo(target)
            return this
        }
        if (!owner.isActive && runningValue) snapTo(target)
        runWithOwner(owner) {
            ownerBinding = root { dispose ->
                renderEffect({ owner.active.value }) { active, _ ->
                    if (!active && runningValue) snapTo(target)
                }
                onCleanup {
                    if (boundOwner === owner) snapTo(target)
                }
                Disposable { dispose() }
            }
        }
        return this
    }

    @OptIn(CrowMotionSpi::class)
    private fun reportMotion(running: Boolean, retarget: Boolean = false) {
        if (MotionSpi.hasObservers) MotionSpi.report(this, running, retarget)
    }
}

/**
 * Binds this [Animatable] to [owner]: snaps to [target] when [owner] becomes inactive or is
 * disposed, and prevents starting new frames while inactive. Defaults to [currentOwner].
 *
 * Use when driving an [Animatable] directly inside a `@Ui` component or reactive scope so
 * in-flight springs stop ticking while the screen is covered or backgrounded, and clean up on
 * disposal. Passing `null` leaves the animatable unbound and returns `this`.
 */
public fun Animatable.bindToOwner(owner: Owner? = currentOwner()): Animatable = bindOwner(owner)

/**
 * Creates a tracked [Read] float that follows [target] on [spring] (RFC §12): whenever the signals
 * read by [target] change, it smoothly retargets from its current value and velocity. The initial
 * value is shown immediately with no first-frame animation.
 *
 * **Owner & lifetime:** Must be called on the UI/graph thread inside an active [crow.signals.Owner]
 * (such as a `@Ui` component or `root { }`). Registers an [crow.signals.onCleanup] that snaps and
 * stops any running spring when the owner is disposed.
 *
 * ```
 * val alpha by animateFloat { if (expanded) 1f else 0f }
 * Box(Modifier.graphicsLayer(alpha = alpha)) { … }
 * ```
 *
 * @param spring Spring physics used when retargeting.
 * @param threshold Settling threshold passed to the backing [Animatable].
 * @param target Tracked expression producing the desired float value.
 */
public fun animateFloat(
    spring: Spring = Spring.Default,
    threshold: Float = 0.001f,
    target: () -> Float,
): Read<Float> {
    val owner = currentOwner()
    val anim = Animatable(untrack(target), threshold).bindToOwner(owner)
    renderEffect({ target() }) { value, previous ->
        if (previous != null) {
            // While the owning scope is dormant (covered screen / offscreen item), snap directly so
            // no frame ticks burn CPU/GPU for invisible UI.
            if (owner != null && !owner.isActive) anim.snapTo(value)
            else anim.animateTo(value, spring)
        }
    }
    return anim
}

/**
 * Ticks running animations once per frame, then flushes so their bindings apply in the same frame.
 */
internal object Driver {
    private val active = ArrayList<Animatable?>()
    private var firstHole = Int.MAX_VALUE

    /**
     * The clock a frame was requested from, until it ticks. Remembering which clock (not just that
     * one was asked) means swapping `Motion.clock` before the frame arrives (a test, a new host)
     * asks the new clock instead of waiting forever on the old one.
     */
    private var requestedOn: FrameClock? = null
    private var lastFrame = -1L
    private val scratch = DoubleArray(2)
    private val onFrame: (Long) -> Unit = ::tick

    fun add(anim: Animatable) {
        anim.driverIndex = active.size
        active += anim
        request()
    }

    fun remove(anim: Animatable) {
        val index = anim.driverIndex
        if (index < 0) return
        anim.driverIndex = -1
        active[index] = null
        firstHole = minOf(firstHole, index)
    }

    // Preserve callback order without shifting the tail once per completed spring.
    private fun compact() {
        if (firstHole == Int.MAX_VALUE) return
        var write = firstHole
        for (read in firstHole + 1 until active.size) {
            val anim = active[read] ?: continue
            anim.driverIndex = write
            active[write++] = anim
        }
        while (active.size > write) active.removeAt(active.lastIndex)
        firstHole = Int.MAX_VALUE
    }

    private fun request() {
        val clock = Motion.clock ?: return
        if (requestedOn === clock) return
        requestedOn = clock
        clock.requestFrame(onFrame)
    }

    private fun tick(frameTimeNanos: Long) {
        requestedOn = null
        if (active.isEmpty()) {
            lastFrame = -1L
            return
        }
        // The first frame of a run advances by one nominal frame, so motion starts at once.
        val dt =
            if (lastFrame < 0) FRAME_SECONDS
            else ((frameTimeNanos - lastFrame) / 1e9).coerceIn(0.0, MAX_STEP_SECONDS)
        lastFrame = frameTimeNanos
        val scale = Motion.timeScale
        val scaled = dt * scale
        // Freeze the upper bound, not the entries. A callback can cancel a sibling before its
        // turn. A restarted spring gets a new slot and first advances on the next frame.
        val end = active.size
        try {
            for (i in 0 until end) {
                val anim = active[i] ?: continue
                if (scale <= 0f) anim.finish() else anim.step(scaled, scratch)
            }
        } finally {
            compact()
            if (active.isNotEmpty()) request() else lastFrame = -1L
        }
        flush()
    }

    /** Test support: forget timing state between tests. */
    fun reset() {
        for (anim in active) anim?.driverIndex = -1
        active.clear()
        firstHole = Int.MAX_VALUE
        requestedOn = null
        lastFrame = -1L
    }

    private const val FRAME_SECONDS = 1.0 / 60
    private const val MAX_STEP_SECONDS = 0.1 // a long stall resumes smoothly instead of jumping
}
