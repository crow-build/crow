package crow.ui

import crow.motion.Spring
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.ui.node.LNode
import kotlin.math.abs

/**
 * Reactive state coordinator for signal-native drag-to-reorder lists ([Modifier.reorderableItem]).
 *
 * Tracks each item's laid-out bounds along [orientation], exposes the currently dragged
 * [draggingKey] and its live displacement [dragOffsetPx], detects neighbor midpoint crossings
 * during drags, and invokes [onMove] with `(fromKey, toKey)` while compensating the drag anchor so
 * the dragged item stays pinned under the finger with zero visual jump.
 *
 * Also supports programmatic and accessibility-driven reordering via [moveRelative], which powers
 * automatic TalkBack `"Move earlier"` / `"Move later"` custom actions on every reorderable item.
 *
 * @param orientation Drag and slot axis ([Orientation.Vertical] for `Column`/`LazyColumn`,
 *   [Orientation.Horizontal] for `Row`/`LazyRow`).
 * @param onMove Called on the UI thread whenever the dragged item crosses into `toKey`'s slot.
 *   Callers should reorder their backing list signal so `fromKey` moves to `toKey`'s position.
 */
public class ReorderableState<K : Any>(
    public val orientation: Orientation = Orientation.Vertical,
    private val onMove: (fromKey: K, toKey: K) -> Unit,
) {
    private data class SlotBounds(var originPx: Int, var sizePx: Int)

    private val slots = LinkedHashMap<K, SlotBounds>()
    private val draggingKeySignal = externalSignal<K?>(null, lane = Lane.Immediate)
    private val dragOffsetSignal = externalSignal(0f, lane = Lane.Immediate)

    private var activeKey: K? = null
    private var accumulatedOffset: Float = 0f

    /** Currently dragged item key, or `null` when idle. Tracked on the immediate lane. */
    public val draggingKey: Read<K?>
        get() = draggingKeySignal

    /** Current pixel displacement of the actively dragged item along [orientation]. Tracked. */
    public val dragOffsetPx: Read<Float>
        get() = dragOffsetSignal

    /** `true` when [key] is the item currently being dragged. Tracked. */
    public fun isDragging(key: K): Boolean = draggingKeySignal.value == key

    internal fun registerSlot(key: K, originPx: Int, sizePx: Int) {
        val existing = slots[key]
        if (existing != null) {
            existing.originPx = originPx
            existing.sizePx = sizePx
        } else {
            slots[key] = SlotBounds(originPx, sizePx)
        }
    }

    internal fun unregisterSlot(key: K) {
        slots.remove(key)
        if (activeKey == key) {
            cancelDrag()
        }
    }

    /** Ordered snapshot of registered item keys sorted by laid-out axis position. */
    internal fun orderedKeys(): List<K> =
        slots.entries.sortedBy { it.value.originPx }.map { it.key }

    /**
     * Begins a drag session for [key]. Automatically called by [Modifier.reorderableItem] pointer
     * gestures; also callable directly in tests or custom drag handles.
     */
    public fun beginDrag(key: K): Boolean {
        if (key !in slots) return false
        activeKey = key
        accumulatedOffset = 0f
        draggingKeySignal.value = key
        dragOffsetSignal.value = 0f
        return true
    }

    /**
     * Advances the active drag by [deltaPx] along [orientation], invoking [onMove] whenever the
     * dragged item's midpoint crosses an adjacent slot's midpoint. Returns `true` if a reorder swap
     * occurred on this step.
     */
    public fun dragBy(deltaPx: Float): Boolean {
        val key = activeKey ?: return false
        val currentSlot = slots[key] ?: return false
        accumulatedOffset += deltaPx
        dragOffsetSignal.value = accumulatedOffset

        val visualCenter = currentSlot.originPx + currentSlot.sizePx * 0.5f + accumulatedOffset
        var moved = false

        val sorted = slots.entries.sortedBy { it.value.originPx }
        val idx = sorted.indexOfFirst { it.key == key }
        if (idx < 0) return false

        if (accumulatedOffset > 0f && idx + 1 < sorted.size) {
            val next = sorted[idx + 1]
            val nextMid = next.value.originPx + next.value.sizePx * 0.5f
            if (visualCenter > nextMid) {
                val shift =
                    (next.value.originPx + next.value.sizePx) -
                        (currentSlot.originPx + currentSlot.sizePx)
                val effectiveShift = if (shift != 0) shift else next.value.sizePx
                // Optimistically swap recorded origins so rapid continuous drags never
                // double-trigger
                // before the next layout pass completes.
                val oldNextOrigin = next.value.originPx
                next.value.originPx = currentSlot.originPx
                currentSlot.originPx = oldNextOrigin + (next.value.sizePx - currentSlot.sizePx)
                accumulatedOffset -= effectiveShift.toFloat()
                dragOffsetSignal.value = accumulatedOffset
                onMove(key, next.key)
                moved = true
            }
        } else if (accumulatedOffset < 0f && idx - 1 >= 0) {
            val prev = sorted[idx - 1]
            val prevMid = prev.value.originPx + prev.value.sizePx * 0.5f
            if (visualCenter < prevMid) {
                val shift = currentSlot.originPx - prev.value.originPx
                val effectiveShift = if (shift != 0) shift else prev.value.sizePx
                val oldCurOrigin = currentSlot.originPx
                currentSlot.originPx = prev.value.originPx
                prev.value.originPx = oldCurOrigin + (currentSlot.sizePx - prev.value.sizePx)
                accumulatedOffset += effectiveShift.toFloat()
                dragOffsetSignal.value = accumulatedOffset
                onMove(key, prev.key)
                moved = true
            }
        }
        return moved
    }

    /** Ends the active drag session cleanly, settling the dragged item into its current slot. */
    public fun endDrag() {
        activeKey = null
        accumulatedOffset = 0f
        draggingKeySignal.value = null
        dragOffsetSignal.value = 0f
    }

    /** Cancels any active drag session and resets drag displacement to zero. */
    public fun cancelDrag() {
        endDrag()
    }

    /**
     * Programmatically moves [key] by [deltaSlots] (`-1` = earlier/up, `+1` = later/down) using
     * current laid-out slot order. Returns `true` if a neighbor existed and [onMove] was invoked.
     */
    public fun moveRelative(key: K, deltaSlots: Int): Boolean {
        if (deltaSlots == 0) return false
        val ordered = orderedKeys()
        val idx = ordered.indexOf(key)
        if (idx < 0) return false
        val targetIdx = (idx + deltaSlots).coerceIn(0, ordered.lastIndex)
        if (targetIdx == idx) return false
        onMove(key, ordered[targetIdx])
        return true
    }
}

internal class ReorderableItemModifier<K : Any>(
    outer: Modifier,
    private val key: K,
    private val state: ReorderableState<K>,
    private val spring: Spring,
    private val enabled: Boolean,
    private val dragScale: Float,
    private val dragElevationDp: Float,
    private val moveEarlierLabel: String,
    private val moveLaterLabel: String,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val horizontal = state.orientation == Orientation.Horizontal
        val haptics = HapticFeedback(env)

        node.onPlaced { x, y, w, h ->
            state.registerSlot(
                key = key,
                originPx = if (horizontal) x else y,
                sizePx = if (horizontal) w else h,
            )
        }
        onCleanup {
            state.unregisterSlot(key)
        }

        // Smooth sibling displacement in hardware layer phase (additive boundsTx/boundsTy). The
        // dragged item itself follows the finger: its swaps are already in the drag offset.
        val bounds = BoundsAnimationControl(absorbWhile = { state.draggingKey.peek() == key })
        AnimateBoundsModifier(Modifier, spring, bounds).applyTo(node, env)

        // Elevated live transform while this item is actively dragged.
        val dragElevPx = dragElevationDp * env.density
        Modifier.graphicsLayer {
                val active = state.draggingKey.value == key
                if (active) {
                    val offset = state.dragOffsetPx.value
                    translationX = if (horizontal) offset else 0f
                    translationY = if (horizontal) 0f else offset
                    scaleX = dragScale
                    scaleY = dragScale
                    shadowElevation = dragElevPx
                } else {
                    translationX = 0f
                    translationY = 0f
                    scaleX = 1f
                    scaleY = 1f
                    shadowElevation = 0f
                }
            }
            .applyTo(node, env)

        // Pointer drag handling along the reorder axis.
        if (enabled) {
            val dragState = DraggableState { delta ->
                if (state.draggingKey.peek() != key) {
                    state.beginDrag(key)
                }
                val swapped = state.dragBy(delta)
                if (swapped) {
                    haptics.perform(HapticType.Selection)
                }
            }
            Modifier.draggable(
                    state = dragState,
                    orientation = state.orientation,
                    enabled = true,
                    onDragStarted = {
                        if (state.beginDrag(key)) {
                            haptics.perform(HapticType.Heavy)
                        }
                    },
                    onDragStopped = { _ ->
                        if (state.draggingKey.peek() == key) {
                            // Settle into the slot from where the finger left the item, not with a
                            // jump.
                            val left = state.dragOffsetPx.peek()
                            state.endDrag()
                            if (horizontal) bounds.springFrom(left, 0f)
                            else bounds.springFrom(0f, left)
                        }
                    },
                )
                .applyTo(node, env)
        }

        // TalkBack custom reorder actions so screen-reader users can reorder without touch drag.
        Modifier.semantics {
                action(moveEarlierLabel) {
                    if (!enabled) return@action false
                    val moved = state.moveRelative(key, -1)
                    if (moved) haptics.perform(HapticType.Selection)
                    moved
                }
                action(moveLaterLabel) {
                    if (!enabled) return@action false
                    val moved = state.moveRelative(key, +1)
                    if (moved) haptics.perform(HapticType.Selection)
                    moved
                }
            }
            .applyTo(node, env)
    }
}

/**
 * Makes a list item draggable to reorder within a [ReorderableState].
 *
 * While dragged, this item follows the pointer smoothly in the hardware layer phase (`scale`,
 * `elevation`, `translation`) while siblings spring-animate into their displaced slots via
 * [Modifier.animateBounds]. Fires subtle haptic ticks on drag start and each slot crossing, and
 * automatically exposes TalkBack `"Move earlier"` / `"Move later"` custom accessibility actions.
 *
 * @param key Stable unique identifier for this item (matching the key used in `For` or
 *   `LazyColumn`).
 * @param state Shared [ReorderableState] coordinating slot bounds and [ReorderableState.onMove].
 * @param spring Spring physics for displaced sibling placement animations.
 * @param enabled Whether pointer dragging and accessibility reorder actions are enabled.
 * @param dragScale Subtle scale factor applied while this item is actively lifted (`1.02f`
 *   default).
 * @param dragElevation Visual elevation applied while lifted (`8.dp` default).
 * @param moveEarlierLabel Accessibility label for moving the item toward index 0.
 * @param moveLaterLabel Accessibility label for moving the item toward the end of the list.
 */
public fun <K : Any> Modifier.reorderableItem(
    key: K,
    state: ReorderableState<K>,
    spring: Spring = Spring.Snappy,
    enabled: Boolean = true,
    dragScale: Float = 1.02f,
    dragElevation: Dp = 8.dp,
    moveEarlierLabel: String =
        if (state.orientation == Orientation.Horizontal) "Move left" else "Move up",
    moveLaterLabel: String =
        if (state.orientation == Orientation.Horizontal) "Move right" else "Move down",
): Modifier =
    ReorderableItemModifier(
        outer = this,
        key = key,
        state = state,
        spring = spring,
        enabled = enabled,
        dragScale = if (abs(dragScale - 1f) < 1e-4f) 1f else dragScale,
        dragElevationDp = dragElevation.value.coerceAtLeast(0f),
        moveEarlierLabel = moveEarlierLabel,
        moveLaterLabel = moveLaterLabel,
    )
