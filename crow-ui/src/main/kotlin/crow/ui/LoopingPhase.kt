package crow.ui

import crow.motion.FrameClock
import crow.motion.Motion
import crow.runtime.LocalAppHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Lane
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.renderEffect
import kotlin.time.Duration

/**
 * Returns a reactive [Read] float that advances linearly from `0f` toward `1f` and wraps every
 * [period], driven by [Motion.clock] on the immediate signal lane with zero per-frame allocations.
 *
 * Designed for continuous indeterminate animations (progress bars, spinners, skeletons) so design
 * systems can apply their own easing on top while sharing one lifecycle- and accessibility-safe
 * loop:
 * - Pauses automatically while the owning [crow.signals.Owner] is inactive (`owner.active`),
 *   holding its current phase and resuming smoothly when active again.
 * - Holds [reducedMotionPhase] (and schedules no frames) while reduced motion is active — read live
 *   from [LocalAppHost]'s `config.reducedMotion`, or when [Motion.clock] is `null` or
 *   [Motion.timeScale] `<= 0f`.
 * - Stops immediately when the owning scope is disposed (`onCleanup`).
 *
 * Must be called on the UI thread inside a `@Ui` scope.
 *
 * @param period Duration of one full `0f..1f` cycle; must be positive (`@Once`).
 * @param reducedMotionPhase Static phase in `0f..1f` held when reduced motion is active (`@Once`).
 */
@Ui
public fun loopingPhase(
    @Once period: Duration,
    @Once reducedMotionPhase: Float = 0f,
): Read<Float> {
    require(period > Duration.ZERO) { "loopingPhase period must be positive, got $period" }
    return attachLoopingPhase(
        period = period,
        reducedMotionPhase = reducedMotionPhase.coerceIn(0f, 1f),
        enabled = null,
        onTick = null,
    )
}

internal fun attachLoopingPhase(
    period: Duration,
    reducedMotionPhase: Float,
    enabled: (() -> Boolean)?,
    onTick: (() -> Unit)?,
): LoopingPhaseRunner {
    val runner =
        LoopingPhaseRunner(period.inWholeNanoseconds.toDouble(), reducedMotionPhase, onTick)
    val owner = currentOwner()
    val reducedMotionRead = LocalAppHost.current?.config?.reducedMotion
    renderEffect({
        // No clock yet is not reduced motion: a host installs its clock after the first
        // composition, and nothing would re-check a plain field. The driver starts on install.
        val reduced = (reducedMotionRead?.value == true) || Motion.timeScale <= 0f
        when {
            reduced -> STATE_REDUCED
            enabled != null && !enabled() -> STATE_DISABLED
            owner != null && !owner.active.value -> STATE_PAUSED
            else -> STATE_RUNNING
        }
    }) { state, _ ->
        when (state) {
            STATE_RUNNING -> runner.start()
            STATE_PAUSED -> runner.pause()
            STATE_DISABLED -> runner.disable()
            else -> runner.holdReducedMotion()
        }
    }
    onCleanup { runner.dispose() }
    return runner
}

private const val STATE_RUNNING = 0
private const val STATE_PAUSED = 1
private const val STATE_REDUCED = 2
private const val STATE_DISABLED = 3

internal class LoopingPhaseRunner(
    private val periodNanos: Double,
    private val reducedMotionPhase: Float,
    private val onTick: (() -> Unit)? = null,
) : Read<Float> {
    private val phaseSignal =
        if (onTick == null) externalSignal(0f, lane = Lane.Immediate) else null
    private var phase: Double = 0.0
    private var running: Boolean = false
    private var inactive: Boolean = false
    private var disposed: Boolean = false

    override val value: Float
        get() = phaseSignal?.value ?: activePhase

    override fun peek(): Float = phaseSignal?.peek() ?: activePhase

    /**
     * Unboxed phase in `0f..1f` while active, or `-1f` when disabled, disposed, or in reduced
     * motion.
     */
    internal val activePhase: Float
        get() = if (inactive || disposed) -1f else phase.toFloat()

    fun start() {
        if (disposed) return
        val wasInactive = inactive
        inactive = false
        if (!running) {
            running = true
            LoopingPhaseDriver.add(this)
        }
        if (wasInactive) onTick?.invoke()
    }

    fun pause() {
        if (!running) return
        running = false
        LoopingPhaseDriver.remove(this)
    }

    fun disable() {
        if (running) {
            running = false
            LoopingPhaseDriver.remove(this)
        }
        if (!inactive) {
            inactive = true
            onTick?.invoke()
        }
    }

    fun holdReducedMotion() {
        if (running) {
            running = false
            LoopingPhaseDriver.remove(this)
        }
        phase = if (reducedMotionPhase >= 0f) reducedMotionPhase.toDouble() else 0.0
        val cb = onTick
        if (cb != null) {
            if (!inactive) {
                inactive = true
                cb.invoke()
            }
        } else {
            val sig = phaseSignal ?: return
            if (sig.peek() != reducedMotionPhase) {
                sig.value = reducedMotionPhase
            }
        }
    }

    fun dispose() {
        disposed = true
        if (running) {
            running = false
            LoopingPhaseDriver.remove(this)
        }
    }

    fun onReset() {
        running = false
    }

    fun step(dtNanos: Double) {
        if (!running || disposed) return
        val next = (phase + dtNanos / periodNanos) % 1.0
        phase = if (next < 0.0) next + 1.0 else next
        val cb = onTick
        if (cb != null) {
            cb.invoke()
        } else {
            phaseSignal?.value = phase.toFloat()
        }
    }
}

/**
 * Single shared [FrameClock] driver for all active [loopingPhase] runners. Pre-allocates its frame
 * callback and scratch list so ticking allocates nothing per frame.
 */
internal object LoopingPhaseDriver {
    private val active = ArrayList<LoopingPhaseRunner>()
    private val scratch = ArrayList<LoopingPhaseRunner>()
    private var requestedOn: FrameClock? = null
    private var lastFrameNanos: Long = -1L
    private val onFrame: (Long) -> Unit = ::tick

    fun add(runner: LoopingPhaseRunner) {
        if (!active.contains(runner)) active.add(runner)
        request()
    }

    /** Called when a host installs [Motion.clock]: runners mounted before it start now. */
    fun clockInstalled() {
        if (active.isNotEmpty()) request()
    }

    fun remove(runner: LoopingPhaseRunner) {
        active.remove(runner)
        if (active.isEmpty()) lastFrameNanos = -1L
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
            lastFrameNanos = -1L
            return
        }
        scratch.clear()
        for (i in 0 until active.size) scratch.add(active[i])
        if (Motion.timeScale <= 0f) {
            for (i in 0 until scratch.size) scratch[i].holdReducedMotion()
            scratch.clear()
            lastFrameNanos = -1L
            flush()
            return
        }
        val dtNanos =
            if (lastFrameNanos < 0L) {
                FRAME_NANOS
            } else {
                (frameTimeNanos - lastFrameNanos).coerceIn(0L, MAX_STEP_NANOS).toDouble()
            }
        lastFrameNanos = frameTimeNanos
        val scaledNanos = dtNanos * Motion.timeScale
        for (i in 0 until scratch.size) scratch[i].step(scaledNanos)
        scratch.clear()
        if (active.isNotEmpty()) request() else lastFrameNanos = -1L
        flush()
    }

    fun reset() {
        for (i in 0 until active.size) active[i].onReset()
        active.clear()
        scratch.clear()
        requestedOn = null
        lastFrameNanos = -1L
    }

    private const val FRAME_NANOS = 1_000_000_000.0 / 60.0
    private const val MAX_STEP_NANOS = 100_000_000L // 0.1 s clamp so long stalls resume smoothly
}
