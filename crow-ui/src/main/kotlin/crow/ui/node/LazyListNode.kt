package crow.ui.node

import crow.runtime.LazyItems
import crow.runtime.LazyListLayout

/**
 * Virtualized single-axis list container node (RFC §11.1), supporting vertical (`LazyColumn`) and
 * horizontal (`LazyRow`) scrolling.
 *
 * Only items intersecting the viewport—plus already-mounted items retained within half a viewport
 * of either edge—exist as child nodes. During each layout pass (which requires a bounded main-axis
 * constraint), [layout] asks [items] to mount and measure needed entries, places them at their
 * scrolled offsets, and unmounts items outside the retain window. Scrolling shifts [layout]'s
 * anchor and invalidates layout on this node only.
 *
 * Main-thread only; constructed and wired by the UI layer's `LazyColumn` / `LazyRow`.
 */
public class LazyListNode
internal constructor(
    /** Whether this list scrolls horizontally (`true`) or vertically (`false`). */
    public val horizontal: Boolean = false,
    /**
     * Whether items lay out from the end edge toward the start edge (`true` puts index `0` at the
     * bottom of a vertical list / end of a horizontal list — ideal for chat and streaming feeds).
     */
    public val reverseLayout: Boolean = false,
) : LNode(LAZY) {
    /**
     * The underlying [LazyListLayout] tracking scroll anchor, viewport bounds, and placed item
     * offsets.
     */
    public val layout: LazyListLayout = LazyListLayout()

    /** Item mount/unmount callback bridge provided by the UI layer's lazy list component. */
    public var items: LazyItems? = null

    /** Currently mounted item nodes keyed by stable item key, maintained by [items]. */
    public val nodes: HashMap<Any?, LNode> = HashMap()

    /**
     * Called right before each layout pass so [crow.ui.LazyListState] can sync pinning/anchoring
     * flags.
     */
    internal var onBeforeLayout: (() -> Unit)? = null

    /**
     * Called after each layout pass so [crow.ui.LazyListState] publishes reactive position and
     * layout info.
     */
    internal var onLayoutUpdated: (() -> Unit)? = null

    /** Viewport size along the scroll axis as of the last layout, in px. */
    internal var lastViewportSize: Int = 0
        private set

    /**
     * Returns [horizontal]: `true` when this list scrolls along the X axis, `false` for the Y axis.
     */
    override val scrollsHorizontally: Boolean
        get() = horizontal

    /**
     * Whether items lay out from the physical end edge toward the physical start edge
     * (right-to-left for horizontal lists, bottom-to-top for vertical lists). For horizontal lists,
     * [reverseLayout] composes with [effectiveRtl] via XOR, matching Jetpack Compose.
     */
    internal val reversePhysicalAxis: Boolean
        get() = if (horizontal) reverseLayout != effectiveRtl() else reverseLayout

    override fun logicalForwardScrollDirection(): Int = if (reversePhysicalAxis) -1 else 1

    /**
     * Content padding, px (see LazyListLayout.padStart): cross-axis sides inset the items,
     * main-axis ones scroll.
     */
    internal var padLeft: Int = 0
    internal var padTop: Int = 0
    internal var padRight: Int = 0
    internal var padBottom: Int = 0

    /** Sets the content padding (px); a layout of this list only. */
    internal fun setContentPadding(left: Int, top: Int, right: Int, bottom: Int) {
        if (left == padLeft && top == padTop && right == padRight && bottom == padBottom) return
        padLeft = left
        padTop = top
        padRight = right
        padBottom = bottom
        invalidateLayout()
    }

    override fun scrollOffsetFromStart(): Int {
        val exact = layout.exactScrollOffset
        return if (exact >= 0) exact else Int.MAX_VALUE / 4
    }

    init {
        width = FILL
    }

    override fun measureContent(maxWidth: Int, maxHeight: Int) {
        onBeforeLayout?.invoke()
        if (horizontal) {
            check(maxWidth != INFINITE) {
                "A LazyRow needs a bounded width: give it a size, fillMaxWidth() or weight()"
            }
            layout.retain = maxWidth / 2
            layout.padStart = if (reverseLayout) padRight else padLeft
            layout.padEnd = if (reverseLayout) padLeft else padRight
            lastViewportSize = maxWidth
            val cross =
                if (maxHeight == INFINITE) INFINITE else maxOf(0, maxHeight - padTop - padBottom)
            items?.let { layout.layout(it, maxWidth, cross) }
            var maxChildHeight = 0
            for (p in layout.placed) {
                val child = nodes[p.key] ?: continue
                if (child.measuredHeight > maxChildHeight) maxChildHeight = child.measuredHeight
            }
            contentWidth = maxWidth
            contentHeight =
                if (maxHeight == INFINITE) maxChildHeight + padTop + padBottom
                else minOf(maxChildHeight + padTop + padBottom, maxHeight)
        } else {
            check(maxHeight != INFINITE) {
                "A lazy list needs a bounded height: give it a fixed height, or fillMaxSize()/fillMaxHeight()/weight() inside a bounded parent (not inside a VerticalScroll)"
            }
            // Nothing is mounted ahead (the first frame builds only what is visible); items already
            // mounted stay within half a viewport, so a change of direction doesn't rebuild them.
            layout.retain = maxHeight / 2
            layout.padStart = if (reverseLayout) padBottom else padTop
            layout.padEnd = if (reverseLayout) padTop else padBottom
            lastViewportSize = maxHeight
            items?.let { layout.layout(it, maxHeight, maxOf(0, maxWidth - padLeft - padRight)) }
            contentWidth = maxWidth
            contentHeight = maxHeight
        }
        onLayoutUpdated?.invoke()
    }

    override fun placeCustomChildren(left: Int, top: Int) {
        val viewport = lastViewportSize
        val rtl = effectiveRtl()
        val reversePhysical = reversePhysicalAxis
        for (p in layout.placed) {
            val node = nodes[p.key] ?: continue
            if (horizontal) {
                val x =
                    if (reversePhysical) left + viewport - p.offset - node.measuredWidth
                    else left + p.offset
                node.moveTo(x, top + padTop)
            } else {
                val y =
                    if (reversePhysical) top + viewport - p.offset - node.measuredHeight
                    else top + p.offset
                // padLeft/padRight hold the start/end padding: in RTL an item sits against the
                // start (right) edge, whatever its width.
                val x =
                    if (rtl) left + contentWidth - padLeft - node.measuredWidth else left + padLeft
                node.moveTo(x, y)
            }
            node.placeInternal(rtl)
        }
    }

    /**
     * Scrolls directly in layout-index space (`> 0` toward higher item indices, `< 0` toward index
     * `0`), independent of [reverseLayout]. Used by programmatic animations
     * (`animateScrollToItem`).
     */
    internal fun scrollLayoutBy(delta: Int): Int {
        if (delta == 0) return 0
        if (delta > 0 && layout.atEnd) return 0
        if (delta < 0 && layout.atStart) return 0
        layout.scrollBy(delta)
        invalidateLayout()
        return delta
    }

    /**
     * Scrolls the list along its scroll axis by [dy] pixels (positive scrolls toward the end in
     * normal layout, or toward older items in [reverseLayout]) and invalidates layout on this node.
     *
     * Returns `0` if [dy] is zero or the list cannot scroll further in that direction; otherwise
     * returns [dy] (clamping to content bounds happens during the next layout pass). Main-thread
     * only.
     */
    override fun scrollBy(dy: Int): Int {
        if (dy == 0 || !canScroll(dy)) return 0
        val effectiveDy = if (reversePhysicalAxis) -dy else dy
        layout.scrollBy(effectiveDy)
        invalidateLayout()
        return dy // clamped by the next layout
    }

    /** Returns `true` if the list can scroll further in [direction] (`> 0` downward/rightward). */
    override fun canScroll(direction: Int): Boolean {
        val towardEnd = if (reversePhysicalAxis) direction < 0 else direction > 0
        return if (towardEnd) !layout.atEnd else !layout.atStart
    }

    /**
     * Measures a mounted item [node] against the list's [crossSize] constraint (exact width for
     * vertical lists, bounded max height for horizontal lists) with an unbounded main axis,
     * returning the item's measured main-axis size in pixels. Called by [items] during layout.
     */
    public fun measureItem(node: LNode, crossSize: Int): Int =
        if (horizontal) {
            node.measure(INFINITE, crossSize)
            node.measuredWidth
        } else {
            node.measure(crossSize, INFINITE, exactWidth = true)
            node.measuredHeight
        }
}
