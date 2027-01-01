package crow.ui

import crow.motion.Spring
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.currentEntry
import crow.runtime.onRouteExit
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.ui.node.addSemanticsActions
import crow.ui.node.expanded
import crow.ui.node.notifyAccessibilityChange
import kotlin.time.Duration.Companion.milliseconds

/**
 * Resting height stop for [SheetBase] (RFC §13.1). [Large] covers nearly the full window (leaving
 * the status bar plus a 10 dp peek), [Medium] covers half the window, and [Fraction] / [Height]
 * specify custom proportional or fixed heights.
 */
public sealed class SheetDetent {
    internal abstract fun top(windowHeight: Float, topInset: Float, density: Float): Float

    /** Nearly the whole window: the status bar plus a 10 dp peek stay visible. */
    public data object Large : SheetDetent() {
        override fun top(windowHeight: Float, topInset: Float, density: Float): Float =
            topInset + 10f * density
    }

    /** Half the window height. */
    public data object Medium : SheetDetent() {
        override fun top(windowHeight: Float, topInset: Float, density: Float): Float =
            windowHeight * 0.5f
    }

    /**
     * Covers a proportional fraction of the window height (clamped to `0f..1f`, never above the top
     * status bar inset).
     *
     * @param fraction Fraction of the window height in `0f..1f`.
     */
    public data class Fraction(val fraction: Float) : SheetDetent() {
        override fun top(windowHeight: Float, topInset: Float, density: Float): Float =
            maxOf(topInset, windowHeight * (1f - fraction.coerceIn(0f, 1f)))
    }

    /**
     * Fixed sheet height in dp (clamped so the top never rises above the status bar inset).
     *
     * @param height Desired sheet height in dp.
     */
    public data class Height(val height: Dp) : SheetDetent() {
        override fun top(windowHeight: Float, topInset: Float, density: Float): Float =
            maxOf(topInset, windowHeight - height.value * density)
    }

    /** Not shown (the sheet's resting place below the window). */
    internal data object Hidden : SheetDetent() {
        override fun top(windowHeight: Float, topInset: Float, density: Float): Float = windowHeight
    }
}

/**
 * Reactive state holder for [SheetBase] (RFC §13.1): tracks which of `detents` the sheet rests at,
 * whether it is visible, and continuous layer-phase progress signals ([openness], [expansion]).
 *
 * Open with [show] and close with [hide] on the UI thread; dragging or flinging settles to the
 * nearest detent (or in the fling direction), and dragging below the lowest detent dismisses the
 * sheet when `dismissible` is `true`. Throws [IllegalArgumentException] if `detents` is empty.
 *
 * @param detents Non-empty list of allowed resting [SheetDetent]s.
 * @param dismissible Whether the user can drag the sheet away (and, with default
 *   [OverlayProperties], dismiss it via back or outside taps).
 */
public class SheetState(
    public val detents: List<SheetDetent> = listOf(SheetDetent.Medium, SheetDetent.Large),
    /** Can the user drag it away (and tap outside to close it, with the default properties)? */
    public val dismissible: Boolean = true,
) {
    init {
        require(detents.isNotEmpty()) { "A sheet needs at least one detent" }
    }

    internal val drag =
        AnchoredDraggableState<SheetDetent>(
            initialValue = SheetDetent.Hidden,
            positionalThreshold = { it * 0.5f },
            spring = SheetSpring,
            elastic = true,
            confirmValueChange = { it != SheetDetent.Hidden || dismissible },
        )

    private var pending: SheetDetent? by signal(null)

    /** The window height the anchors were made for (0 before the sheet's first layout). */
    internal var windowHeight: Float = 0f

    /** Whether the sheet is shown or on its way in or out (its overlay is mounted). */
    public val isVisible: Boolean
        get() =
            pending != null ||
                drag.currentValue != SheetDetent.Hidden ||
                drag.targetValue != SheetDetent.Hidden ||
                drag.isAnimationRunning

    /** The detent the sheet rests at, or null while hidden. */
    public val current: SheetDetent?
        get() = drag.settledValue.takeIf { it != SheetDetent.Hidden }

    /** How far up the sheet is: 0 hidden, 1 at its lowest detent (what a scrim fades with). */
    public val openness: Float
        get() = progressTo(detents.minByOrNull { it.order() } ?: SheetDetent.Large)

    /**
     * From its lowest to its highest detent, 0 to 1 (a glass sheet turns solid toward the top). A
     * sheet with a single detent has no way between: 1 when that is [SheetDetent.Large], which
     * covers the screen however it got there, and 0 for a lower one.
     */
    public val expansion: Float
        get() {
            val sorted = detents.sortedBy { it.order() }
            if (sorted.size < 2) return if (sorted.firstOrNull() == SheetDetent.Large) 1f else 0f
            val lo = drag.anchors.positionOf(sorted.first())
            val hi = drag.anchors.positionOf(sorted.last())
            val o = drag.offset
            if (lo.isNaN() || hi.isNaN() || o.isNaN() || lo == hi) return 0f
            return ((lo - o) / (lo - hi)).coerceIn(0f, 1f)
        }

    /**
     * How much of the panel (px) hangs below the window: none at the highest detent, the rest of it
     * at a lower one (the panel is moved, never resized). A surface drawn shorter by this shows as
     * a whole card, bottom corners included. Dragged below the lowest detent the panel leaves as it
     * is, so this stays what it was there.
     */
    public val overhang: Float
        get() {
            val hi = detents.minOf { drag.anchors.positionOf(it).orZero() }
            val lo = detents.maxOf { drag.anchors.positionOf(it).orZero() }
            return (drag.offset.orZero().coerceAtMost(lo) - hi).coerceAtLeast(0f)
        }

    private fun Float.orZero(): Float = if (isNaN()) 0f else this

    private fun progressTo(detent: SheetDetent): Float {
        val hidden = drag.anchors.positionOf(SheetDetent.Hidden)
        val at = drag.anchors.positionOf(detent)
        val o = drag.offset
        if (hidden.isNaN() || at.isNaN() || o.isNaN() || hidden == at) return 0f
        return ((hidden - o) / (hidden - at)).coerceIn(0f, 1f)
    }

    // Lower on screen first: Medium before Large, custom detents by their size.
    private fun SheetDetent.order(): Float = -top(1000f, 0f, 1f)

    /** Shows the sheet at [detent] (its lowest detent by default), springing up from below. */
    public fun show(detent: SheetDetent = detents.minByOrNull { it.order() } ?: detents.first()) {
        require(detent in detents) { "$detent isn't one of this sheet's detents" }
        hideRequested = false
        hiding = false
        if (drag.anchors.hasAnchorFor(detent)) drag.animateTo(detent) else pending = detent
    }

    /** Hides the sheet (sliding it down; its content leaves once it's out of sight). */
    public fun hide() {
        pending = null
        hideRequested = true
        hiding = true
        if (drag.anchors.hasAnchorFor(SheetDetent.Hidden)) drag.animateTo(SheetDetent.Hidden)
    }

    /**
     * Set by [hide], so a sheet that ends up hidden by a drag (not by code) asks to be dismissed.
     */
    internal var hideRequested: Boolean = false

    /**
     * Reactive flag set as soon as [hide] begins and cleared on [show] or once fully hidden, so
     * [SheetBase] releases inertness of the screen beneath immediately instead of waiting for the
     * slide-out spring to finish.
     */
    internal var hiding: Boolean by signal(false)
        private set

    internal val isHiding: Boolean
        get() = hiding || (drag.targetValue == SheetDetent.Hidden && drag.isAnimationRunning)

    /** Moves to the highest detent. */
    public fun expand(): Unit = show(detents.maxByOrNull { it.order() } ?: detents.last())

    /** Moves to the lowest detent. */
    public fun collapse(): Unit = show(detents.minByOrNull { it.order() } ?: detents.first())

    /**
     * Whether it rests at its highest detent (read live: an accessibility "Collapse" is offered
     * then).
     */
    public val isExpanded: Boolean
        get() = current == detents.maxByOrNull { it.order() }

    /** Whether it rests at its lowest detent and has a higher one ("Expand" is offered then). */
    public val canExpand: Boolean
        get() = detents.size > 1 && current != null && !isExpanded

    /**
     * Lays the anchors out for a window [height] px tall, and plays a [show] that waited for them.
     */
    internal fun layout(height: Float, topInset: Float, density: Float) {
        if (height == windowHeight) return
        windowHeight = height
        val anchors = DraggableAnchors {
            SheetDetent.Hidden at SheetDetent.Hidden.top(height, topInset, density)
            for (d in detents) d at d.top(height, topInset, density)
        }
        drag.updateAnchors(anchors)
        // One that can't be dragged away gives below its lowest detent instead of following.
        if (!dismissible) drag.elasticEnd = detents.maxOf { anchors.positionOf(it) }
        val waiting = pending
        if (waiting != null) {
            pending = null
            drag.snapTo(SheetDetent.Hidden)
            drag.animateTo(waiting)
        }
    }

    /**
     * Lets a list inside the sheet and the sheet share one gesture, as on iOS: dragging up expands
     * the sheet before the list scrolls; once the list is back at its top, dragging down moves the
     * sheet; flings settle the sheet by their velocity.
     */
    internal val nestedScroll: NestedScrollConnection =
        object : NestedScrollConnection {
            // Whether this gesture moved the sheet through a list: then its end settles the sheet.
            private var moved = false

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val dy = available.y
                if (dy < 0f && source == NestedScrollSource.Drag) {
                    val consumed = drag.dispatchRawDelta(dy)
                    if (consumed != 0f) moved = true
                    return Offset(0f, consumed)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source != NestedScrollSource.Drag) return Offset.Zero
                val taken = drag.dispatchRawDelta(available.y)
                if (taken != 0f) moved = true
                return Offset(0f, taken)
            }

            override fun onPreFling(available: Velocity): Velocity {
                val top = drag.anchors.minAnchor()
                val o = drag.offset
                // Flung up while the sheet isn't at its top, or after the list moved the sheet: the
                // sheet takes the fling and settles by it.
                if (moved || (available.y < 0f && !o.isNaN() && o > top + 0.5f)) {
                    moved = false
                    drag.settle(available.y)
                    return available
                }
                return Velocity.Zero
            }

            override fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (!moved) return Velocity.Zero
                moved = false
                drag.settle(available.y)
                return available
            }
        }
}

private val SheetSpring = Spring(420.milliseconds, bounce = 0.08f)

/**
 * Creates and shows a [SheetState] synchronized with the enclosing [crow.runtime.NavHost] or
 * [crow.router.RouterHost] entry.
 *
 * Dismissing the sheet by drag, scrim tap, Escape, or back finishes only this entry once hidden
 * (leaving any lower modal intact on the stack). Popping the route programmatically (via
 * `router.back()`, `router.dismiss()`, `stack.pop()`, or a reactive route guard) animates the sheet
 * down before disposing the entry and immediately unblocks the screen underneath. Popping before
 * the first layout disposes cleanly with no leaked ghost.
 *
 * Call during mount inside a modal route destination; throws [IllegalStateException] outside a
 * navigation host.
 */
public fun routeSheetState(
    detents: List<SheetDetent> = listOf(SheetDetent.Medium, SheetDetent.Large),
    dismissible: Boolean = true,
): SheetState {
    val entry = currentEntry()
    val state = SheetState(detents = detents, dismissible = dismissible)
    state.show()
    var exitDone: (() -> Unit)? = null
    renderEffect({ state.isVisible }) { visible, prev ->
        if (!visible) {
            val done = exitDone
            if (done != null) {
                exitDone = null
                done()
            } else if (prev == true && untrack { entry.isInStack }) {
                entry.finish()
            }
        }
    }
    onRouteExit { done ->
        if (!untrack { state.isVisible }) {
            done()
        } else {
            exitDone = done
            state.hide()
            if (!untrack { state.isVisible } && exitDone != null) {
                exitDone = null
                done()
            }
        }
    }
    onCleanup { exitDone = null }
    return state
}

/**
 * Headless bottom sheet (RFC §13.1): displays [content] on a draggable panel that rises from the
 * bottom of the window to [state]'s detents, coordinates drags seamlessly with scrollable lists
 * inside it, settles with release velocity, and dims behind it with [scrim]. Design systems provide
 * the panel's surface, shape, and drag handle via [modifier] and [content].
 *
 * Built on [Overlay]: stacks cleanly with dialogs and popups, supports predictive-back preview
 * (sinking smoothly under the finger), requests dismissal on outside taps or drag-away, and traps
 * focus/accessibility inside while open.
 *
 * ```kotlin
 * val sheet = SheetState()
 * Button(onClick = { sheet.show() }) { Text("Details") }
 * SheetBase(sheet, onDismissRequest = { sheet.hide() }) { Column { … } }
 * ```
 *
 * The panel is sized to the highest detent and moves exclusively in the layer phase via
 * [Modifier.offset] (dragging causes zero re-measures). All parameters are `@Once` and read at
 * mount. Must be called on the UI thread inside a `@Ui` scope.
 */
@Ui
public fun SheetBase(
    @Once state: SheetState,
    @Once onDismissRequest: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once
    properties: OverlayProperties =
        OverlayProperties(
            dismissOnOutsideTap = state.dismissible,
            dismissOnBack = state.dismissible,
            paneKind = PaneKind.Sheet,
        ),
    @Once scrim: (@Ui () -> Unit)? = { SheetScrim(state) },
    @Once content: @Ui () -> Unit,
) {
    val density = displayDensity()
    val insets = windowInsets()
    val resolvedProperties = properties.withDefaultPaneKind(PaneKind.Sheet)
    // Dragged or flung away (not hidden by code): the caller hears it, as from a tap outside.
    renderEffect({ state.drag.settledValue }) { v, prev ->
        if (
            v == SheetDetent.Hidden &&
                prev != null &&
                prev != SheetDetent.Hidden &&
                !state.hideRequested
        )
            onDismissRequest()
    }
    Overlay(state.isVisible, onDismissRequest, resolvedProperties, OverlayPlacement.Window, scrim) {
        val overlay = LocalOverlay.current
        if (overlay != null) {
            // Release inertness of the screen beneath as soon as the sheet starts hiding.
            renderEffect({ state.isHiding }) { hidingNow, _ ->
                overlay.entry.setReleasing(hidingNow)
            }
            overlay.entry.node?.let { entryNode ->
                entryNode.addSemanticsActions(
                    buildList {
                        add(
                            crow.ui.node.SemanticsAction(
                                id = 0x00040000,
                                label = null,
                                available = { state.canExpand },
                                perform = {
                                    state.expand()
                                    true
                                },
                            )
                        )
                        add(
                            crow.ui.node.SemanticsAction(
                                id = 0x00080000,
                                label = null,
                                available = { state.isExpanded && state.detents.size > 1 },
                                perform = {
                                    state.collapse()
                                    true
                                },
                            )
                        )
                        if (
                            state.dismissible &&
                                !resolvedProperties.dismissOnBack &&
                                !resolvedProperties.dismissOnOutsideTap
                        ) {
                            add(
                                crow.ui.node.SemanticsAction(
                                    id = 0x00100000,
                                    label = null,
                                    available = { state.dismissible && !state.isHiding },
                                    perform = {
                                        onDismissRequest()
                                        true
                                    },
                                )
                            )
                        }
                    }
                )
                renderEffect({ state.isExpanded to state.canExpand }) { (exp, _), prev ->
                    entryNode.expanded =
                        if (state.detents.size > 1) {
                            if (exp) crow.ui.node.LNode.EXPANDED else crow.ui.node.LNode.COLLAPSED
                        } else {
                            crow.ui.node.LNode.NOT_EXPANDABLE
                        }
                    if (prev != null) entryNode.notifyAccessibilityChange()
                }
            }
        }
        var windowHeight by signal(0)
        Box(
            Modifier.fillMaxSize().onSizeChanged { _, h ->
                windowHeight = h
                state.layout(
                    h.toFloat(),
                    crow.signals.untrack { insets.top(WindowInsetsType.StatusBars) }.toFloat(),
                    density,
                )
            }
        ) {
            // The panel spans from the highest detent to the bottom; it's moved, never resized.
            Box(
                modifier
                    .fillMaxWidth()
                    .height {
                        (maxOf(
                                0f,
                                windowHeight -
                                    topOf(
                                        state,
                                        windowHeight.toFloat(),
                                        insets.top(WindowInsetsType.StatusBars).toFloat(),
                                        density,
                                    ),
                            ) / density)
                            .dp
                    }
                    .offset {
                        val o =
                            state.drag.offset.let { if (it.isNaN()) windowHeight.toFloat() else it }
                        // A predictive back gesture sinks the sheet a little under the finger.
                        val back = (overlay?.backProgress?.value ?: 0f) * 64f * density
                        val top = state.drag.anchors.minAnchor()
                        Offset(0f, (if (top.isNaN()) o else maxOf(o, top)) + back)
                    }
                    .graphicsLayer {
                        // Pulled above its highest detent it stretches: moved, it would show the
                        // screen under its lower edge.
                        val over = state.drag.anchors.minAnchor() - state.drag.offset
                        val tall = windowHeight - state.drag.anchors.minAnchor()
                        if (over > 0f && tall > 0f) {
                            scaleY = 1f + over / tall
                            transformOriginY = 1f
                        }
                    }
                    .anchoredDraggable(state.drag, Orientation.Vertical, applyTranslation = false)
                    .nestedScroll(state.nestedScroll)
                    .consumeTouches()
            ) {
                content()
            }
        }
    }
}

private fun topOf(state: SheetState, windowHeight: Float, topInset: Float, density: Float): Float {
    if (windowHeight <= 0f) return 0f
    return state.detents.minOf { it.top(windowHeight, topInset, density) }
}

/**
 * The dim behind a sheet, fading in with how far up it is; [color] is live (a theme switch recolors
 * it).
 */
@Ui
public fun SheetScrim(@Once state: SheetState, color: Int = 0x52000000) {
    // A background, not a drawing: the sheet's glass knows it for a plain color (see GlassBeneath).
    Box(Modifier.fillMaxSize().background(color).graphicsLayer { alpha = state.openness })
}
