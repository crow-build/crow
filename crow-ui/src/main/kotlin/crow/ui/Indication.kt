package crow.ui

import crow.motion.FrameClock
import crow.motion.Motion
import crow.signals.Context
import crow.signals.Lane
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.reaction
import crow.signals.renderEffect
import crow.style.Interaction
import crow.ui.node.LNode
import crow.ui.node.anchorSurface
import crow.ui.node.hasIndication
import crow.ui.node.hostIsVisible
import crow.ui.node.hostRoot
import crow.ui.node.platformClipCanvasToShape
import crow.ui.node.setIndication

/**
 * Draws visual feedback for a node's interaction states (press, hover, focus) in the node's draw
 * phase, with no extra nodes and no remounts (RFC §8.4 & §13.1).
 *
 * A single [Indication] instance may be shared across many nodes (for example through
 * [LocalIndication]): keep any per-node animation state on [InteractionState.indicationData], never
 * on the [Indication] itself. [draw] runs on the UI thread inside the node's tracked draw pass, so
 * any signal read on `state` (flags, press position, timing, content color) re-records only this
 * node when it changes. Call [InteractionState.requestFrame] while an animation is in flight to
 * advance [InteractionState.timeSeconds] on the next vsync frame; stop calling it once settled.
 */
public interface Indication {
    /** Paints interaction feedback into [scope] for [state] on the UI thread. */
    public fun draw(scope: DrawScope, state: InteractionState)

    /** Built-in [Indication] constants. */
    public companion object {
        /**
         * An indication that draws nothing. Pass to [Modifier.indication] to opt out of
         * [LocalIndication].
         */
        public val None: Indication =
            object : Indication {
                override fun draw(scope: DrawScope, state: InteractionState) {}
            }
    }
}

/**
 * The default [Indication] applied by interactive unstyled components ([ButtonBase], [ToggleBase])
 * in this subtree when the caller did not set one explicitly with [Modifier.indication]. `null` by
 * default so core has no visual opinion; optional design systems provide their own (such as a
 * ripple or highlight overlay).
 */
public val LocalIndication: Context<Indication?> = contextOf(null)

/**
 * Per-node reactive interaction state passed to [Indication.draw].
 *
 * All interaction flags, the local press position, and transition timestamps are signal-backed so
 * reading them inside [Indication.draw] subscribes only that node's draw pass. Coordinates
 * ([pressX], [pressY]) are in the indication's [DrawScope] pixel space (or `Float.NaN` when a press
 * originated without pointer coordinates, such as keyboard or accessibility activation).
 */
public class InteractionState
internal constructor(
    /** The underlying bitmask [Interaction] driving this node. */
    public val interaction: Interaction,
    internal var node: LNode?,
    private val contentColorRead: Read<Int>?,
) {
    private val rawPressX = externalSignal(Float.NaN, lane = Lane.Immediate)
    private val rawPressY = externalSignal(Float.NaN, lane = Lane.Immediate)
    private val timeSignal = externalSignal(0f, lane = Lane.Immediate)
    private val pressStartSignal = externalSignal(-1f, lane = Lane.Immediate)
    private val pressEndSignal = externalSignal(-1f, lane = Lane.Immediate)
    private val pressCountSignal = externalSignal(0, lane = Lane.Immediate)
    private val hoverChangeSignal = externalSignal(-1f, lane = Lane.Immediate)
    private val focusChangeSignal = externalSignal(-1f, lane = Lane.Immediate)

    /**
     * Offset of the indication's draw stage relative to the node's top-left, set before each draw.
     */
    internal var stageOffsetX: Float = 0f
    internal var stageOffsetY: Float = 0f

    /** Pending pointer coordinates captured right before `Interaction.PRESSED` flips true. */
    private var pendingPressX: Float = Float.NaN
    private var pendingPressY: Float = Float.NaN
    private var hasPendingPressPoint: Boolean = false

    /** Monotonic clock tracking for [IndicationClock]. */
    private var lastFrameNanos: Long = -1L
    private var drawnRoot: LNode? = null
    internal var inClock: Boolean = false

    /**
     * Per-node scratch state owned by the active [Indication] (allocated once on first use and
     * reused every frame so steady-state draws allocate nothing). Cleared if the node's indication
     * is replaced.
     */
    public var indicationData: Any? = null

    /** Whether the node is currently pressed. Tracked. */
    public val isPressed: Boolean
        get() = interaction.has(Interaction.PRESSED)

    /** Whether a pointer is currently hovering over the node. Tracked. */
    public val isHovered: Boolean
        get() = interaction.has(Interaction.HOVERED)

    /** Whether the node currently holds focus. Tracked. */
    public val isFocused: Boolean
        get() = interaction.has(Interaction.FOCUSED)

    /** Whether focus should be shown visually (keyboard navigation). Tracked. */
    public val isFocusVisible: Boolean
        get() = interaction.has(Interaction.FOCUS_VISIBLE)

    /** Whether the node is currently dragged. Tracked. */
    public val isDragged: Boolean
        get() = interaction.has(Interaction.DRAGGED)

    /** Whether the node is currently selected or checked. Tracked. */
    public val isSelected: Boolean
        get() = interaction.has(Interaction.SELECTED)

    /** Whether the node is currently disabled. Tracked. */
    public val isDisabled: Boolean
        get() = interaction.has(Interaction.DISABLED)

    /**
     * X coordinate of the most recent press in the indication's [DrawScope] pixel space, or
     * `Float.NaN` if the press had no pointer position. Tracked.
     */
    public val pressX: Float
        get() = rawPressX.value - stageOffsetX

    /**
     * Y coordinate of the most recent press in the indication's [DrawScope] pixel space, or
     * `Float.NaN` if the press had no pointer position. Tracked.
     */
    public val pressY: Float
        get() = rawPressY.value - stageOffsetY

    /**
     * True when the most recent press carried a finite pointer position ([pressX], [pressY]).
     * Tracked.
     */
    public val hasPressPosition: Boolean
        get() = rawPressX.value.isFinite() && rawPressY.value.isFinite()

    /**
     * Monotonic indication clock in seconds, advanced while [requestFrame] is called and paused
     * while idle. Tracked.
     */
    public val timeSeconds: Float
        get() = timeSignal.value

    /** [timeSeconds] when the most recent press began, or `-1f` before the first press. Tracked. */
    public val pressStartTime: Float
        get() = pressStartSignal.value

    /**
     * [timeSeconds] when the most recent press ended, or `-1f` before the first release. Tracked.
     */
    public val pressEndTime: Float
        get() = pressEndSignal.value

    /**
     * Monotonically increasing counter incremented on each new press. Reading this lets an
     * [Indication] catch quick taps that press and release within a single frame. Tracked.
     */
    public val pressCount: Int
        get() = pressCountSignal.value

    /** [timeSeconds] when [isHovered] last changed, or `-1f` before the first change. Tracked. */
    public val hoverChangeTime: Float
        get() = hoverChangeSignal.value

    /** [timeSeconds] when [isFocused] last changed, or `-1f` before the first change. Tracked. */
    public val focusChangeTime: Float
        get() = focusChangeSignal.value

    /**
     * Current content color from [LocalContentColor] at the node's site, or [Unspecified] if none
     * was provided. Tracked so theme and state color switches recolor active indications live.
     */
    public val contentColor: Int
        get() = contentColorRead?.value ?: Unspecified

    /**
     * Requests another draw on the next animation frame so [timeSeconds] advances. Call from
     * [Indication.draw] only while an animation is running; omitting it parks the clock with zero
     * per-frame work.
     */
    public fun requestFrame() {
        val n = node ?: return
        drawnRoot = rootOf(n)
        if (isShownAndActive()) {
            IndicationClock.arm(this)
        } else {
            pause()
        }
    }

    /**
     * Clips [scope]'s canvas to this node's current shape (`Rectangle`, `Circle`, or
     * `RoundedCornerShape`, including per-corner radii) while running [block], reusing the node's
     * cached path so bounded indications allocate nothing per frame.
     */
    public inline fun clipToShape(scope: DrawScope, block: DrawScope.() -> Unit) {
        val count = saveAndClipShape(scope)
        try {
            block(scope)
        } finally {
            restoreShapeClip(scope, count)
        }
    }

    @PublishedApi
    internal fun saveAndClipShape(scope: DrawScope): Int {
        val n = node ?: return -1
        val canvas = scope.recorder
        val count = canvas.save()
        n.platformClipCanvasToShape(canvas, scope.width, scope.height)
        return count
    }

    @PublishedApi
    internal fun restoreShapeClip(scope: DrawScope, count: Int) {
        if (count >= 0) scope.recorder.restoreToCount(count)
    }

    /** Records pointer coordinates for the press about to be set on [interaction]. */
    internal fun setPendingPressPoint(localX: Float, localY: Float) {
        pendingPressX = localX
        pendingPressY = localY
        hasPendingPressPoint = true
    }

    /**
     * Called by `Interaction.set` whenever [Interaction.PRESSED], [Interaction.HOVERED], or
     * [Interaction.FOCUSED] transitions.
     */
    internal fun onInteractionFlagChanged(flag: Int, on: Boolean) {
        val now = timeSignal.peek()
        when (flag) {
            Interaction.PRESSED -> {
                if (on) {
                    if (hasPendingPressPoint) {
                        rawPressX.value = pendingPressX
                        rawPressY.value = pendingPressY
                        hasPendingPressPoint = false
                    } else {
                        rawPressX.value = Float.NaN
                        rawPressY.value = Float.NaN
                    }
                    pressStartSignal.value = now
                    pressCountSignal.value = pressCountSignal.peek() + 1
                } else {
                    hasPendingPressPoint = false
                    pressEndSignal.value = now
                }
            }
            Interaction.HOVERED -> hoverChangeSignal.value = now
            Interaction.FOCUSED -> focusChangeSignal.value = now
        }
    }

    internal fun isShownAndActive(): Boolean {
        var cur: LNode? = node
        var root: LNode? = null
        while (cur != null) {
            if (cur.isDormant || cur.isHidden) return false
            val o = cur.directOwner()
            if (o != null && !o.isActive) return false
            val p = cur.parent
            if (p == null) root = cur
            cur = p
        }
        if (root == null || root !== drawnRoot) return false
        val h = root.host
        if (h != null && (h.hostRoot !== root || !h.hostIsVisible)) return false
        return true
    }

    internal fun advance(frameNanos: Long) {
        val dt =
            if (lastFrameNanos < 0L) {
                FRAME_SECONDS
            } else {
                ((frameNanos - lastFrameNanos) / 1e9).coerceIn(0.0, MAX_STEP_SECONDS)
            }
        lastFrameNanos = frameNanos
        timeSignal.value = timeSignal.peek() + (dt * Motion.timeScale).toFloat()
    }

    internal fun pause() {
        lastFrameNanos = -1L
        IndicationClock.remove(this)
    }

    private fun rootOf(from: LNode): LNode {
        var cur = from
        while (true) cur = cur.parent ?: return cur
    }

    private companion object {
        const val FRAME_SECONDS = 1.0 / 60.0
        const val MAX_STEP_SECONDS = 0.1
    }
}

/**
 * Shared vsync driver for active [InteractionState] animations on [Motion.clock]. Uses two swapped
 * [ArrayList]s and an intrusive [InteractionState.inClock] flag so steady-state animation ticks
 * allocate zero objects per frame.
 */
internal object IndicationClock {
    private var armed = ArrayList<InteractionState>(8)
    private var scratch = ArrayList<InteractionState>(8)
    private var requestedOn: FrameClock? = null
    private val tickCallback: (Long) -> Unit = ::tick

    internal val hasArmed: Boolean
        get() = armed.isNotEmpty()

    fun arm(state: InteractionState) {
        if (!state.inClock) {
            state.inClock = true
            armed.add(state)
        }
        request()
    }

    fun remove(state: InteractionState) {
        if (!state.inClock) return
        state.inClock = false
        armed.remove(state)
    }

    private fun request() {
        if (armed.isEmpty()) return
        val clock = Motion.clock ?: return
        if (Motion.timeScale <= 0f) return
        if (requestedOn === clock) return
        requestedOn = clock
        clock.requestFrame(tickCallback)
    }

    private fun tick(frameNanos: Long) {
        requestedOn = null
        if (armed.isEmpty()) return
        val batch = armed
        armed = scratch
        scratch = batch
        armed.clear()
        for (i in 0 until batch.size) {
            val state = batch[i]
            state.inClock = false
            if (state.isShownAndActive()) {
                state.advance(frameNanos)
                state.node?.invalidateDraw()
            } else {
                state.pause()
            }
        }
        batch.clear()
    }

    internal fun reset() {
        for (i in 0 until armed.size) {
            armed[i].inClock = false
        }
        armed.clear()
        scratch.clear()
        requestedOn = null
    }
}

internal class IndicationModifier(
    outer: Modifier,
    private val interaction: Interaction,
    private val indication: Indication,
    private val onlyIfUnset: Boolean = false,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) =
        applyIndication(node, env, interaction, indication, onlyIfUnset)
}

internal fun applyIndication(
    node: LNode,
    env: UiEnv,
    interaction: Interaction,
    indication: Indication,
    onlyIfUnset: Boolean = false,
) {
    if (onlyIfUnset && node.hasIndication) return
    feedInteraction(node, interaction)
    val stage = node.anchorSurface()
    val state = InteractionState(interaction, node, LocalContentColor.current)
    interaction.attachInteractionState(state)
    val owner = currentOwner()
    if (owner != null) {
        // Every clock tick checks isShownAndActive(), so only waking needs a nudge: a redraw
        // re-arms the clock.
        renderEffect({ owner.active.value }) { active, prev ->
            if (active && prev == false) node.invalidateDraw()
        }
    }
    onCleanup {
        state.pause()
        interaction.detachInteractionState(state)
    }
    node.setIndication(indication, state, stage, env.density) {
        reaction { node.invalidateDraw() }
    }
}

/**
 * Draws [indication] in this node's draw phase in response to [interaction] (press position,
 * pressed/hovered/focused flags, and timing; RFC §8.4 & §13.1). No extra nodes are created and
 * nothing remounts while the indication animates; animation clocks pause and detach automatically
 * when the owning owner disposes.
 *
 * Also wires this node's press, hover, and focus events into [interaction] if
 * [Modifier.interaction] has not already done so. Pass [Indication.None] to suppress
 * [LocalIndication] on a headless component.
 */
public fun Modifier.indication(interaction: Interaction, indication: Indication): Modifier =
    IndicationModifier(this, interaction, indication, onlyIfUnset = false)

/**
 * Applies [indication] only when no earlier [Modifier.indication] was set on this node, allowing
 * unstyled components to honor [LocalIndication] without overriding an explicit caller choice.
 */
public fun Modifier.defaultIndication(interaction: Interaction, indication: Indication): Modifier =
    IndicationModifier(this, interaction, indication, onlyIfUnset = true)
