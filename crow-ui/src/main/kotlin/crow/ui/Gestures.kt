package crow.ui

import crow.motion.Animatable
import crow.motion.Spring
import crow.signals.Lane
import crow.signals.externalSignal
import crow.style.Interaction
import crow.ui.node.Drag2DHandler
import crow.ui.node.DragHandler
import crow.ui.node.LNode
import crow.ui.node.addOnHoveredChangedWithOwner
import crow.ui.node.anchorSurface
import crow.ui.node.clickLabel
import crow.ui.node.clickOwner
import crow.ui.node.doubleClickLabel
import crow.ui.node.hapticOnLongClick
import crow.ui.node.longClickLabel
import crow.ui.node.onDoubleClick
import crow.ui.node.setClickStage
import crow.ui.node.setClickable
import crow.ui.node.setCombinedClickOptions
import crow.ui.node.setDrag2DHandler
import crow.ui.node.setDragHandler
import kotlin.math.abs

// --- Combined clickable (click, long-press, double-tap) -------------------------------------

internal class CombinedClickableModifier(
    outer: Modifier,
    private val enabled: Boolean,
    private val onClickLabel: String?,
    private val onLongClickLabel: String?,
    private val onDoubleClickLabel: String?,
    private val onLongClick: (() -> Unit)?,
    private val onDoubleClick: (() -> Unit)?,
    private val hapticFeedbackEnabled: Boolean,
    private val onClick: () -> Unit,
    private val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val resolvedOwner = owner ?: crow.signals.currentOwner()
        val stage = node.anchorSurface()
        node.setClickable(onClick = onClick, owner = resolvedOwner)
        node.setClickStage(stage)
        node.setCombinedClickOptions(
            enabled = enabled,
            clickLabel = onClickLabel,
            onLongClick = onLongClick,
            longClickLabel = onLongClickLabel,
            onDoubleClick = onDoubleClick,
            doubleClickLabel = onDoubleClickLabel,
            hapticOnLongClick = hapticFeedbackEnabled,
            owner = resolvedOwner,
        )
    }
}

/**
 * Makes this node respond to single taps ([onClick]), long presses ([onLongClick]), and double taps
 * ([onDoubleClick]) on the UI thread (RFC §8.5).
 *
 * - **Long press:** fires once after the platform long-press timeout, triggers platform long-press
 *   haptic feedback when [hapticFeedbackEnabled] is `true`, cancels if the pointer moves beyond
 *   touch slop or enters a drag, and suppresses [onClick] on release.
 * - **Double tap:** when [onDoubleClick] is non-null, a tap waits up to the platform double-tap
 *   timeout for a second tap within double-tap slop before dispatching [onClick]; when
 *   [onDoubleClick] is `null`, [onClick] dispatches immediately on release with zero added latency.
 * - **Accessibility:** exposes `ACTION_CLICK` (with [onClickLabel]), `ACTION_LONG_CLICK` (with
 *   [onLongClickLabel]) when [onLongClick] is non-null, and a custom double-tap action (with
 *   [onDoubleClickLabel]) when [onDoubleClick] is non-null.
 *
 * All parameters (including [enabled]) are read once at mount.
 */
public fun Modifier.combinedClickable(
    enabled: Boolean = true,
    onClickLabel: String? = null,
    onLongClickLabel: String? = null,
    onDoubleClickLabel: String? = null,
    onLongClick: (() -> Unit)? = null,
    onDoubleClick: (() -> Unit)? = null,
    hapticFeedbackEnabled: Boolean = true,
    onClick: () -> Unit,
): Modifier =
    CombinedClickableModifier(
        outer = this,
        enabled = enabled,
        onClickLabel = onClickLabel,
        onLongClickLabel = onLongClickLabel,
        onDoubleClickLabel = onDoubleClickLabel,
        onLongClick = onLongClick,
        onDoubleClick = onDoubleClick,
        hapticFeedbackEnabled = hapticFeedbackEnabled,
        onClick = onClick,
    )

// --- Additive long press and pointer hover observers ----------------------------------------

internal class OnLongPressModifier(
    outer: Modifier,
    private val label: String?,
    private val haptic: Boolean,
    private val onLongPress: () -> Unit,
    private val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val resolvedOwner = owner ?: crow.signals.currentOwner()
        val existingClickOwner = node.clickOwner
        val boundLongPress: () -> Unit =
            if (
                resolvedOwner != null &&
                    existingClickOwner != null &&
                    resolvedOwner !== existingClickOwner
            ) {
                {
                    if (!resolvedOwner.isDisposed) {
                        crow.signals.runWithOwner(resolvedOwner) { onLongPress() }
                    } else {
                        onLongPress()
                    }
                }
            } else {
                onLongPress
            }
        val previous = node.onLongClick
        val chained: () -> Unit =
            if (previous != null) {
                {
                    previous()
                    boundLongPress()
                }
            } else {
                boundLongPress
            }
        node.setCombinedClickOptions(
            enabled = !node.isDisabled,
            clickLabel = node.clickLabel,
            onLongClick = chained,
            longClickLabel = label ?: node.longClickLabel,
            onDoubleClick = node.onDoubleClick,
            doubleClickLabel = node.doubleClickLabel,
            hapticOnLongClick = if (previous != null) node.hapticOnLongClick || haptic else haptic,
            owner = resolvedOwner,
        )
    }
}

/**
 * Adds a touch and accessibility long-press handler ([onLongPress]) to this node without making it
 * clickable: no click handler is attached, no semantics role is assigned, and ordinary taps still
 * pass through to any clickable ancestor.
 *
 * If the node already has a long-press handler (from an earlier [Modifier.onLongPress] or
 * [Modifier.combinedClickable]), both handlers run in attachment order (the earlier one first),
 * while any existing `onClick`, double-click handler, and accessibility labels are preserved.
 * TalkBack's `ACTION_LONG_CLICK` uses [label] (or retains the prior label when [label] is `null`).
 * When [haptic] is `true` (default), triggers platform long-press haptic feedback on touch.
 */
public fun Modifier.onLongPress(
    label: String? = null,
    haptic: Boolean = true,
    onLongPress: () -> Unit,
): Modifier = OnLongPressModifier(this, label, haptic, onLongPress)

internal class HoverChangedModifier(
    outer: Modifier,
    private val onHoverChanged: (Boolean) -> Unit,
    private val owner: crow.signals.Owner? = crow.signals.currentOwner(),
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.addOnHoveredChangedWithOwner(onHoverChanged, owner ?: crow.signals.currentOwner())
    }
}

/**
 * Invokes [onHoverChanged] on the UI thread whenever a pointer (mouse, trackpad, or stylus) enters
 * (`true`) or leaves (`false`) this node, without modifying or replacing the node's [Interaction].
 * Multiple observers may be attached to the same node; plain non-clickable nodes also receive hover
 * events when observed.
 *
 * **When to use this vs [Modifier.interaction]:** a component that owns the node reads hover state
 * from its own [Interaction] ([Interaction.HOVERED]); an add-on modifier that decorates someone
 * else's node (such as [Modifier.tooltipTrigger]) uses [onHoverChanged] so it does not detach the
 * control's [Interaction].
 */
public fun Modifier.onHoverChanged(onHoverChanged: (hovered: Boolean) -> Unit): Modifier =
    HoverChangedModifier(this, onHoverChanged)

// --- Orientation & Draggable ----------------------------------------------------------------

/** Axis along which a drag or anchored-drag gesture tracks pointer movement. */
public enum class Orientation {
    /** Vertical (Y axis; positive deltas move downward). */
    Vertical,

    /** Horizontal (X axis; positive deltas move rightward). */
    Horizontal,
}

/**
 * Consumer of single-axis drag deltas for [Modifier.draggable].
 *
 * Deltas are in pixels with Compose sign conventions (positive rightward for
 * [Orientation.Horizontal], positive downward for [Orientation.Vertical]). Returning the portion of
 * `delta` actually consumed allows leftover movement (e.g. past an anchor bound) to flow into
 * enclosing [NestedScrollConnection]s and same-axis ancestor scroll containers.
 */
public interface DraggableState {
    /**
     * Applies up to [delta] px of drag movement and returns the amount consumed (same sign as
     * [delta], with `|consumed| <= |delta|`).
     */
    public fun dispatchRawDelta(delta: Float): Float
}

/**
 * Creates a [DraggableState] that forwards every drag delta to [onDelta] and reports it as fully
 * consumed. Use this for unconstrained drags such as sliders and scrubbers.
 */
public fun DraggableState(onDelta: (delta: Float) -> Unit): DraggableState =
    object : DraggableState {
        override fun dispatchRawDelta(delta: Float): Float {
            onDelta(delta)
            return delta
        }
    }

internal class DraggableModifier(
    outer: Modifier,
    private val state: DraggableState,
    private val orientation: Orientation,
    private val enabled: Boolean,
    private val reverseDirection: Boolean,
    private val interaction: Interaction?,
    private val onDragStarted: ((startedPosition: Offset) -> Unit)?,
    private val onDragStopped: ((velocity: Float) -> Unit)?,
    private val startDragImmediately: Boolean = false,
    private val enabledProvider: (() -> Boolean)? = null,
    private val onLeftover: ((Float) -> Unit)? = null,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.setDragHandler(
            horizontal = orientation == Orientation.Horizontal,
            handler =
                DragHandler(
                    onDelta = state::dispatchRawDelta,
                    onDragStarted = onDragStarted,
                    onDragStopped = onDragStopped,
                    enabled = enabled,
                    reverseDirection = reverseDirection,
                    interaction = interaction,
                    startImmediately = startDragImmediately,
                    enabledProvider = enabledProvider,
                    onLeftover = onLeftover,
                ),
        )
    }
}

/**
 * Recognizes single-axis pointer drags along [orientation] on the UI thread and feeds deltas into
 * [state] (RFC §8.5 & §9).
 *
 * Cooperates with scrolling and nested scroll:
 * - **Cross-axis:** a horizontal [Modifier.draggable] inside a vertical [VerticalScroll] or
 *   [LazyColumn] yields vertical movement to the list and locks horizontal movement to itself once
 *   touch slop is crossed (cancelling any pending click or long-press).
 * - **Same-axis & nested scroll:** each drag step offers its delta to enclosing
 *   [NestedScrollConnection.onPreScroll] (outermost first), passes the remainder to
 *   [DraggableState.dispatchRawDelta], and hands any unconsumed delta to enclosing
 *   [NestedScrollConnection.onPostScroll] and same-axis ancestor scroll containers (innermost
 *   first).
 * - When [interaction] is supplied, sets [Interaction.DRAGGED] while a drag is active.
 * - [onDragStarted] receives where the drag started, in this node's coordinates (from its top-left
 *   corner): where the finger was when it crossed the touch slop, or where it went down with
 *   [startDragImmediately].
 * - [onDragStopped] receives the release velocity in px/s along [orientation] (or `0f` if the
 *   gesture was cancelled).
 * - [startDragImmediately]: the drag starts at touch down without waiting for touch slop (so a
 *   slider's thumb jumps to the finger). Under a perpendicular scroll container (such as a slider
 *   in a list), it waits for touch slop so the list can still scroll, and a tap (lifting before
 *   slop) starts and stops a drag at the lift point.
 *
 * Configuration parameters (including [enabled] and [reverseDirection]) are read once at mount.
 */
public fun Modifier.draggable(
    state: DraggableState,
    orientation: Orientation,
    enabled: Boolean = true,
    reverseDirection: Boolean = false,
    interaction: Interaction? = null,
    startDragImmediately: Boolean = false,
    onDragStarted: ((startedPosition: Offset) -> Unit)? = null,
    onDragStopped: ((velocity: Float) -> Unit)? = null,
): Modifier =
    DraggableModifier(
        outer = this,
        state = state,
        orientation = orientation,
        enabled = enabled,
        reverseDirection = reverseDirection,
        interaction = interaction,
        onDragStarted = onDragStarted,
        onDragStopped = onDragStopped,
        startDragImmediately = startDragImmediately,
    )

internal fun Modifier.draggableDynamic(
    state: DraggableState,
    orientation: Orientation,
    enabled: () -> Boolean,
    onDragStarted: ((startedPosition: Offset) -> Unit)? = null,
    onDragStopped: ((velocity: Float) -> Unit)? = null,
): Modifier =
    DraggableModifier(
        outer = this,
        state = state,
        orientation = orientation,
        enabled = true,
        reverseDirection = false,
        interaction = null,
        onDragStarted = onDragStarted,
        onDragStopped = onDragStopped,
        enabledProvider = enabled,
    )

// --- 2D Single-Finger Draggable -------------------------------------------------------------

/**
 * Consumer of single-finger 2D drag deltas for [Modifier.draggable2D].
 *
 * Deltas are in pixels (positive X rightward, positive Y downward).
 */
public interface Draggable2DState {
    /** Applies up to [delta] px of 2D pointer movement and returns the consumed portion. */
    public fun dispatchRawDelta(delta: Offset): Offset
}

/**
 * Creates a [Draggable2DState] that forwards every 2D drag delta to [onDelta] and reports it as
 * fully consumed. Ideal for floating orbs, physics pucks, color pickers, and interactive canvases.
 */
public fun Draggable2DState(onDelta: (delta: Offset) -> Unit): Draggable2DState =
    object : Draggable2DState {
        override fun dispatchRawDelta(delta: Offset): Offset {
            onDelta(delta)
            return delta
        }
    }

internal class Draggable2DModifier(
    outer: Modifier,
    private val state: Draggable2DState,
    private val enabled: Boolean,
    private val interaction: Interaction?,
    private val startDragImmediately: Boolean,
    private val onDragStarted: ((startedPosition: Offset) -> Unit)?,
    private val onDragStopped: ((velocity: Velocity) -> Unit)?,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        node.setDrag2DHandler(
            Drag2DHandler(
                onDelta = state::dispatchRawDelta,
                onDragStarted = onDragStarted,
                onDragStopped = onDragStopped,
                enabled = enabled,
                interaction = interaction,
                startImmediately = startDragImmediately,
            )
        )
    }
}

/**
 * Recognizes free 2D single-finger pointer drags on the UI thread and feeds `(dx, dy)` pixel deltas
 * into [state].
 *
 * Unlike [Modifier.transformable] (which requires two fingers for pinch/zoom/rotate) and
 * single-axis [Modifier.draggable], [Modifier.draggable2D] tracks one finger smoothly across both
 * axes at once, hands release velocity `(vx, vy)` into [onDragStopped], and preserves interactive
 * Liquid Glass touch swell while dragging.
 */
public fun Modifier.draggable2D(
    state: Draggable2DState,
    enabled: Boolean = true,
    interaction: Interaction? = null,
    startDragImmediately: Boolean = false,
    onDragStarted: ((startedPosition: Offset) -> Unit)? = null,
    onDragStopped: ((velocity: Velocity) -> Unit)? = null,
): Modifier =
    Draggable2DModifier(
        outer = this,
        state = state,
        enabled = enabled,
        interaction = interaction,
        startDragImmediately = startDragImmediately,
        onDragStarted = onDragStarted,
        onDragStopped = onDragStopped,
    )

// --- AnchoredDraggable ----------------------------------------------------------------------

/**
 * Maps discrete anchor values of type [T] to pixel offsets along a drag axis.
 *
 * Construct with [DraggableAnchors] (`DraggableAnchors { Settled at 0f; Dismissed at -width }`) or
 * directly from a `Map<T, Float>`.
 *
 * @param anchors Mapping from each anchor value to its pixel offset along the drag axis.
 */
public class DraggableAnchors<T>(private val anchors: Map<T, Float>) {
    /** Number of defined anchors. */
    public val size: Int
        get() = anchors.size

    /** Pixel offset for [value], or [Float.NaN] when [value] has no anchor. */
    public fun positionOf(value: T): Float = anchors[value] ?: Float.NaN

    /** Whether [value] has a defined anchor position. */
    public fun hasAnchorFor(value: T): Boolean = anchors.containsKey(value)

    /** Smallest offset among all anchors, or [Float.NaN] when empty. */
    public fun minAnchor(): Float = anchors.values.minOrNull() ?: Float.NaN

    /** Largest offset among all anchors, or [Float.NaN] when empty. */
    public fun maxAnchor(): Float = anchors.values.maxOrNull() ?: Float.NaN

    /**
     * Returns the anchor closest to [position], or null when empty.
     *
     * When [searchUpwards] is non-null, prefers anchors at or above (`true`) or at or below
     * (`false`) [position], falling back to the closest anchor overall if none lie in that
     * direction.
     */
    public fun closestAnchor(position: Float, searchUpwards: Boolean? = null): T? {
        if (anchors.isEmpty()) return null
        if (searchUpwards == null) {
            return anchors.minByOrNull { abs(position - it.value) }?.key
        }
        var bestKey: T? = null
        var bestDist = Float.POSITIVE_INFINITY
        for ((key, anchorPos) in anchors) {
            val delta = if (searchUpwards) anchorPos - position else position - anchorPos
            if (delta >= 0f && delta < bestDist) {
                bestDist = delta
                bestKey = key
            }
        }
        return bestKey ?: anchors.minByOrNull { abs(position - it.value) }?.key
    }

    /**
     * Returns the closest anchor strictly above (`searchUpwards = true`) or strictly below
     * (`searchUpwards = false`) [position], or null if none exist in that direction.
     */
    internal fun closestAnchorStrict(position: Float, searchUpwards: Boolean): T? {
        var bestKey: T? = null
        var bestDist = Float.POSITIVE_INFINITY
        for ((key, anchorPos) in anchors) {
            val delta = if (searchUpwards) anchorPos - position else position - anchorPos
            if (delta > 0f && delta < bestDist) {
                bestDist = delta
                bestKey = key
            }
        }
        return bestKey
    }

    override fun equals(other: Any?): Boolean =
        other is DraggableAnchors<*> && anchors == other.anchors

    override fun hashCode(): Int = anchors.hashCode()

    override fun toString(): String = "DraggableAnchors($anchors)"
}

/** Builder receiver for [DraggableAnchors]. */
public class DraggableAnchorsConfig<T> {
    internal val anchors: LinkedHashMap<T, Float> = LinkedHashMap()

    /** Maps this anchor value to [position] in pixels. */
    public infix fun T.at(position: Float) {
        anchors[this] = position
    }
}

/** Builds a [DraggableAnchors] mapping using `AnchorValue at offsetPx` syntax. */
public fun <T> DraggableAnchors(
    builder: DraggableAnchorsConfig<T>.() -> Unit
): DraggableAnchors<T> = DraggableAnchors(DraggableAnchorsConfig<T>().apply(builder).anchors)

/**
 * State holder for [Modifier.anchoredDraggable] — drives swipe-to-dismiss rows, drawers, bottom
 * sheets, and snackbars (RFC §8.5 & §9).
 *
 * [offset] is backed by an immediate-lane [Animatable], so reading it inside
 * [Modifier.graphicsLayer] (which [Modifier.anchoredDraggable] wires by default) updates only the
 * node's layer transform per frame with zero layout or draw re-recording. On release, [settle]
 * picks the target anchor from `positionalThreshold` and `velocityThreshold`, checks
 * `confirmValueChange` (vetoing springs back to [currentValue]), and animates to the chosen anchor
 * on `spring` carrying the release velocity.
 *
 * Mutating methods ([updateAnchors], [snapTo], [animateTo], [dispatchRawDelta], [settle]) must be
 * called on the UI thread.
 *
 * @param initialValue Anchor value the state starts at.
 * @param anchors Initial anchor-to-pixel mapping; may be empty and populated later via
 *   [updateAnchors] (for example, from [Modifier.onSizeChanged]).
 * @param positionalThreshold Distance in px past an anchor required to advance when released below
 *   `velocityThreshold`, given the total distance between adjacent anchors. Defaults to 50%.
 * @param velocityThreshold Release speed in px/s above which the gesture flings to the next anchor
 *   in the velocity's direction regardless of distance.
 * @param spring Spring used to settle to anchors after release or programmatic [animateTo].
 * @param elastic Whether a drag past the first or last anchor still moves it a little, less and
 *   less the further it goes, and springs back on release. Anything around it that can scroll the
 *   same way gets the drag first. Without it a drag stops at the last anchor.
 * @param confirmValueChange Veto callback invoked before settling to a new anchor; returning
 *   `false` rejects the change and springs back to [currentValue].
 */
public class AnchoredDraggableState<T>(
    initialValue: T,
    anchors: DraggableAnchors<T> = DraggableAnchors(emptyMap()),
    public val positionalThreshold: (totalDistance: Float) -> Float = { it * 0.5f },
    public val velocityThreshold: () -> Float = { DEFAULT_VELOCITY_THRESHOLD_PX },
    public val spring: Spring = Spring.Default,
    public val elastic: Boolean = false,
    public val confirmValueChange: (newValue: T) -> Boolean = { true },
) : DraggableState {
    /** Where a drag begins to give instead of moving freely, when that's before the last anchor. */
    internal var elasticEnd: Float = Float.NaN

    private val anchorsSignal = externalSignal(anchors, lane = Lane.Immediate)
    private val currentValueSignal = externalSignal(initialValue, lane = Lane.Immediate)
    private val targetValueSignal = externalSignal(initialValue, lane = Lane.Immediate)
    private val settledValueSignal = externalSignal(initialValue, lane = Lane.Immediate)
    private val draggingSignal = externalSignal(false, lane = Lane.Immediate)

    private val offsetAnim =
        Animatable(
            initial = anchors.positionOf(initialValue),
            threshold = 0.5f,
        )

    /** Current anchor mapping. Tracked. */
    public val anchors: DraggableAnchors<T>
        get() = anchorsSignal.value

    /**
     * Current drag offset in pixels, or [Float.NaN] before an anchor for [currentValue] has been
     * registered. Tracked (immediate lane): read inside `Modifier.graphicsLayer` for layer-only
     * per-frame updates.
     */
    public val offset: Float
        get() = offsetAnim.value

    /**
     * Current anchor value (updates when a settle or programmatic transition finishes). Tracked.
     */
    public val currentValue: T
        get() = currentValueSignal.value

    /** Anchor value currently targeted by an in-progress drag or settle animation. Tracked. */
    public val targetValue: T
        get() = targetValueSignal.value

    /** Last anchor value the state has settled at. Tracked. */
    public val settledValue: T
        get() = settledValueSignal.value

    /** True while a pointer drag is actively driving this state. Tracked. */
    public val isDragging: Boolean
        get() = draggingSignal.value

    /** True while a settle or [animateTo] spring is running. Tracked. */
    public val isAnimationRunning: Boolean
        get() = offsetAnim.isRunning

    /** Returns [offset], throwing [IllegalStateException] if anchors have not been initialized. */
    public fun requireOffset(): Float {
        val current = offset
        check(!current.isNaN()) {
            "AnchoredDraggableState offset is NaN; provide initial anchors or call updateAnchors() first."
        }
        return current
    }

    /**
     * Normalized progress in `[0f, 1f]` of [offset] from anchor [from] toward anchor [to]. Returns
     * `0f` if either anchor is missing, both share the same offset, or [offset] is `NaN`.
     */
    public fun progress(from: T, to: T): Float {
        val current = offset
        if (current.isNaN()) return 0f
        val currentAnchors = anchors
        val fromPos = currentAnchors.positionOf(from)
        val toPos = currentAnchors.positionOf(to)
        if (fromPos.isNaN() || toPos.isNaN() || fromPos == toPos) return 0f
        return ((current - fromPos) / (toPos - fromPos)).coerceIn(0f, 1f)
    }

    /**
     * Replaces the anchor mapping (typically from `Modifier.onSizeChanged` when layout dimensions
     * become known or change). When idle, snaps [offset] to [newTarget]'s new position; when
     * animating, retargets the running spring to [newTarget]'s new position.
     */
    public fun updateAnchors(
        newAnchors: DraggableAnchors<T>,
        newTarget: T = targetValueSignal.peek(),
    ) {
        if (anchorsSignal.peek() == newAnchors) return
        anchorsSignal.value = newAnchors
        if (draggingSignal.peek()) return
        val resolvedTarget =
            if (newAnchors.hasAnchorFor(newTarget)) {
                newTarget
            } else {
                val current = offsetAnim.peek()
                val fallback = if (!current.isNaN()) newAnchors.closestAnchor(current) else null
                fallback ?: return
            }
        val targetPos = newAnchors.positionOf(resolvedTarget)
        if (targetPos.isNaN()) return
        if (!offsetAnim.isRunning) {
            offsetAnim.snapTo(targetPos)
            currentValueSignal.value = resolvedTarget
            targetValueSignal.value = resolvedTarget
            settledValueSignal.value = resolvedTarget
        } else {
            targetValueSignal.value = resolvedTarget
            offsetAnim.animateTo(targetPos, spring) { finished ->
                if (finished) {
                    currentValueSignal.value = resolvedTarget
                    settledValueSignal.value = resolvedTarget
                }
            }
        }
    }

    /** Jumps immediately to [targetValue]'s anchor offset without animating. */
    public fun snapTo(targetValue: T) {
        val pos = anchorsSignal.peek().positionOf(targetValue)
        require(!pos.isNaN()) { "No anchor defined for $targetValue" }
        offsetAnim.snapTo(pos)
        currentValueSignal.value = targetValue
        targetValueSignal.value = targetValue
        settledValueSignal.value = targetValue
    }

    /**
     * Animates to [targetValue]'s anchor offset on [spring], starting from the current offset and
     * [velocity] (or the running animation's velocity when [velocity] is `0f` and a spring is
     * already running).
     */
    public fun animateTo(
        targetValue: T,
        velocity: Float = 0f,
        spring: Spring = this.spring,
    ) {
        val pos = anchorsSignal.peek().positionOf(targetValue)
        require(!pos.isNaN()) { "No anchor defined for $targetValue" }
        targetValueSignal.value = targetValue
        if (velocity != 0f) {
            val current = offsetAnim.peek().let { if (it.isNaN()) pos else it }
            offsetAnim.snapTo(current, velocity = velocity)
        }
        offsetAnim.animateTo(pos, spring) { finished ->
            if (finished) {
                currentValueSignal.value = targetValue
                settledValueSignal.value = targetValue
            }
        }
    }

    internal fun onDragStart() {
        draggingSignal.value = true
        // Catch an in-flight settle spring right where it is.
        if (offsetAnim.isRunning) {
            offsetAnim.snapTo(offsetAnim.peek())
        }
    }

    override fun dispatchRawDelta(delta: Float): Float {
        val currentAnchors = anchorsSignal.peek()
        val min = currentAnchors.minAnchor()
        if (min.isNaN()) return 0f
        val currentOffset = offsetAnim.peek().let { if (it.isNaN()) 0f else it }
        val max = dragEnd(currentOffset)
        val over = currentOffset - currentOffset.coerceIn(min, max)
        // Past an end (stretched there, or caught while it bounced): further out is the leftover's.
        if (over != 0f && (over > 0f) == (delta > 0f)) return 0f
        if (over != 0f && elastic) {
            // Back the way it came, so the finger finds it where it took it.
            val give = give()
            val finger = unstretch(over, give) + delta
            val bound = if (over > 0f) max else min
            moveTo(
                if ((finger > 0f) == (over > 0f)) bound + stretch(finger, give)
                else (bound + finger).coerceIn(min, max)
            )
            return delta
        }
        val newOffset =
            if (over > 0f) maxOf(min, currentOffset + delta)
            else if (over < 0f) minOf(max, currentOffset + delta)
            else (currentOffset + delta).coerceIn(min, max)
        val consumed = newOffset - currentOffset
        if (consumed != 0f) moveTo(newOffset)
        return consumed
    }

    private fun moveTo(offset: Float) {
        offsetAnim.snapTo(offset)
        targetValueSignal.value = computeTarget(offset, currentValueSignal.peek(), 0f)
    }

    /** A drag step nothing wanted: an [elastic] state at its end gives to it. */
    internal fun stretchBy(delta: Float) {
        if (!elastic) return
        val min = anchorsSignal.peek().minAnchor()
        val current = offsetAnim.peek()
        if (min.isNaN() || current.isNaN()) return
        val max = dragEnd(current)
        val bound = if (delta > 0f) max else min
        val over = current - bound
        // Only at the end the step points to: anywhere else a parent held the step back on purpose.
        if (if (delta > 0f) over < -0.5f else over > 0.5f) return
        val give = give()
        moveTo(bound + stretch(unstretch(over, give) + delta, give))
    }

    /** The furthest this can be pulled past an end: a share of the whole way it has. */
    private fun give(): Float {
        val all = anchorsSignal.peek()
        return ((all.maxAnchor() - all.minAnchor()) * 0.12f).coerceAtLeast(1f)
    }

    /** The last offset a drag at [offset] moves freely to. */
    private fun dragEnd(offset: Float): Float {
        val currentAnchors = anchorsSignal.peek()
        val last = currentAnchors.maxAnchor()
        val end = elasticEnd
        // Already further out than it can be pulled: it was caught on its way there.
        val free = end.isNaN() || offset > end + give()
        return if (free) last else minOf(last, end)
    }

    /** How fast the value moves when the finger leaves at [velocity]: an end it pushes on holds. */
    private fun releaseVelocity(offset: Float, velocity: Float): Float {
        val min = anchorsSignal.peek().minAnchor()
        val max = dragEnd(offset)
        val atEnd = if (velocity > 0f) offset >= max else offset <= min
        if (!atEnd) return velocity
        if (!elastic) return 0f
        val give = give()
        val left = 1f - (abs(offset - offset.coerceIn(min, max)) / give).coerceAtMost(1f)
        return velocity * Stretchiness * left * left
    }

    /**
     * Settles from the current [offset] with fling [velocity] (px/s) to the target anchor chosen by
     * [velocityThreshold] and [positionalThreshold], respecting [confirmValueChange].
     *
     * Called automatically by [Modifier.anchoredDraggable] when a drag ends or is cancelled; may
     * also be called directly by nested-scroll bridges (e.g. a sheet's `onPostFling`).
     */
    public fun settle(velocity: Float) {
        draggingSignal.value = false
        val currentAnchors = anchorsSignal.peek()
        val currentOffset = offsetAnim.peek()
        if (currentOffset.isNaN() || currentAnchors.size == 0) return

        val previousAnchor = currentValueSignal.peek()
        val candidate = computeTarget(currentOffset, previousAnchor, velocity)
        val target =
            if (candidate != previousAnchor && !confirmValueChange(candidate)) {
                previousAnchor
            } else {
                candidate
            }

        val targetPos = currentAnchors.positionOf(target)
        if (targetPos.isNaN()) return

        targetValueSignal.value = target
        // Hand the finger's velocity into the analytic spring so motion continues seamlessly.
        offsetAnim.snapTo(currentOffset, velocity = releaseVelocity(currentOffset, velocity))
        offsetAnim.animateTo(targetPos, spring) { finished ->
            if (finished) {
                currentValueSignal.value = target
                settledValueSignal.value = target
            }
        }
    }

    internal fun computeTarget(offset: Float, currentAnchor: T, velocity: Float): T {
        val currentAnchors = anchorsSignal.peek()
        val currentAnchorOffset = currentAnchors.positionOf(currentAnchor)
        val vThreshold = abs(velocityThreshold())

        if (currentAnchorOffset.isNaN()) {
            return currentAnchors.closestAnchor(offset) ?: currentAnchor
        }

        if (currentAnchorOffset == offset) {
            return when {
                velocity >= vThreshold ->
                    currentAnchors.closestAnchorStrict(offset, searchUpwards = true)
                        ?: currentAnchor
                velocity <= -vThreshold ->
                    currentAnchors.closestAnchorStrict(offset, searchUpwards = false)
                        ?: currentAnchor
                else -> currentAnchor
            }
        }

        val movingPositive = offset > currentAnchorOffset
        if (movingPositive) {
            if (velocity >= vThreshold) {
                return currentAnchors.closestAnchor(offset, searchUpwards = true) ?: currentAnchor
            }
            if (velocity <= -vThreshold) {
                return currentAnchors.closestAnchor(offset, searchUpwards = false) ?: currentAnchor
            }
            val upper = currentAnchors.closestAnchor(offset, searchUpwards = true) ?: currentAnchor
            val lower = currentAnchors.closestAnchor(offset, searchUpwards = false) ?: currentAnchor
            if (upper == lower) return upper
            val lowerPos = currentAnchors.positionOf(lower)
            val upperPos = currentAnchors.positionOf(upper)
            val threshold = abs(positionalThreshold(abs(upperPos - lowerPos)))
            return if (offset >= lowerPos + threshold) upper else lower
        } else {
            if (velocity <= -vThreshold) {
                return currentAnchors.closestAnchor(offset, searchUpwards = false) ?: currentAnchor
            }
            if (velocity >= vThreshold) {
                return currentAnchors.closestAnchor(offset, searchUpwards = true) ?: currentAnchor
            }
            val lower = currentAnchors.closestAnchor(offset, searchUpwards = false) ?: currentAnchor
            val upper = currentAnchors.closestAnchor(offset, searchUpwards = true) ?: currentAnchor
            if (upper == lower) return lower
            val lowerPos = currentAnchors.positionOf(lower)
            val upperPos = currentAnchors.positionOf(upper)
            val threshold = abs(positionalThreshold(abs(upperPos - lowerPos)))
            return if (offset <= upperPos - threshold) lower else upper
        }
    }

    /** Constants for [AnchoredDraggableState]. */
    public companion object {
        /** Default fling velocity threshold in px/s when callers don't supply one. */
        public const val DEFAULT_VELOCITY_THRESHOLD_PX: Float = 400f
    }
}

// The share of a pull that shows at first; it goes toward nothing as the pull grows.
private const val Stretchiness = 0.55f

/** How far something moves that gives at most [give] to a finger [pull] px past its end. */
internal fun stretch(pull: Float, give: Float): Float {
    val moved = (1f - 1f / (abs(pull) * Stretchiness / give + 1f)) * give
    return if (pull < 0f) -moved else moved
}

/** The pull that [stretch]es to [moved]. */
internal fun unstretch(moved: Float, give: Float): Float {
    // At `give` itself the pull would be endless.
    val share = (abs(moved) / give).coerceAtMost(0.98f)
    val pull = (1f / (1f - share) - 1f) * give / Stretchiness
    return if (moved < 0f) -pull else pull
}

/**
 * Enables dragging this node between the discrete anchors of [state] along [orientation], settling
 * on release with the fling velocity via [AnchoredDraggableState.spring].
 *
 * When [applyTranslation] is `true` (the default), automatically binds
 * [AnchoredDraggableState.offset] to `translationX` (for [Orientation.Horizontal]) or
 * `translationY` (for [Orientation.Vertical]) in the layer phase via [Modifier.graphicsLayer] —
 * moving the node per frame with zero relayout or re-recording. Pass `applyTranslation = false` if
 * you apply `Modifier.graphicsLayer { ... }` yourself on the same node (e.g. to combine translation
 * with alpha or scale).
 */
public fun <T> Modifier.anchoredDraggable(
    state: AnchoredDraggableState<T>,
    orientation: Orientation,
    enabled: Boolean = true,
    reverseDirection: Boolean = false,
    interaction: Interaction? = null,
    applyTranslation: Boolean = true,
): Modifier {
    val dragged =
        DraggableModifier(
            outer = this,
            state = state,
            orientation = orientation,
            enabled = enabled,
            reverseDirection = reverseDirection,
            interaction = interaction,
            onDragStarted = { state.onDragStart() },
            onDragStopped = { velocity -> state.settle(velocity) },
            onLeftover = if (state.elastic) state::stretchBy else null,
        )
    if (!applyTranslation) return dragged
    return dragged.graphicsLayer {
        val o = state.offset
        if (!o.isNaN()) {
            if (orientation == Orientation.Horizontal) {
                translationX = o
            } else {
                translationY = o
            }
        }
    }
}
