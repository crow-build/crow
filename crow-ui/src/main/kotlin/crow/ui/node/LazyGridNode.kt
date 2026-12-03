package crow.ui.node

import crow.runtime.LazyGridLayout
import crow.runtime.LazyItems

/**
 * Virtualized vertical grid container node (RFC §11.1).
 *
 * Only items intersecting the viewport—plus already-mounted items retained within half a viewport
 * of either edge—exist as child nodes. During each layout pass (which requires a bounded height
 * constraint), [layout] asks [items] to mount and measure needed entries, places each mounted node
 * at its column and scroll offset, and unmounts items outside the retain window. Scrolling shifts
 * [layout]'s anchor and invalidates layout on this node only.
 *
 * Main-thread only; constructed and wired by the UI layer's `LazyVerticalGrid`.
 */
public class LazyGridNode
internal constructor(
    columns: Int,
    horizontalSpacingPx: Int = 0,
    verticalSpacingPx: Int = 0,
) : LNode(LAZY) {
    /**
     * The underlying [LazyGridLayout] tracking scroll anchor, viewport bounds, and placed item
     * coordinates.
     */
    public val layout: LazyGridLayout =
        LazyGridLayout(
            columns = columns,
            horizontalSpacing = horizontalSpacingPx,
            verticalSpacing = verticalSpacingPx,
        )

    /** Item mount/unmount callback bridge provided by the UI layer's lazy grid component. */
    public var items: LazyItems? = null

    /** Currently mounted item nodes keyed by stable item key, maintained by [items]. */
    public val nodes: HashMap<Any?, LNode> = HashMap()

    /**
     * Called after each layout pass so [crow.ui.LazyGridState] publishes reactive position and
     * layout info.
     */
    internal var onLayoutUpdated: (() -> Unit)? = null

    /** Viewport size along the scroll axis as of the last layout, in px. */
    internal var lastViewportSize: Int = 0
        private set

    /**
     * Content padding, px (see LazyGridLayout.padStart): cross-axis sides inset the grid, main-axis
     * ones scroll.
     */
    internal var padLeft: Int = 0
    internal var padTop: Int = 0
    internal var padRight: Int = 0
    internal var padBottom: Int = 0

    /** Sets the content padding (px); a layout of this grid only. */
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
        check(maxHeight != INFINITE) {
            "A lazy grid needs a bounded height: give it a fixed height, or fillMaxSize()/fillMaxHeight()/weight() inside a bounded parent (not inside a VerticalScroll)"
        }
        // Nothing is mounted ahead (the first frame builds only what is visible); items already
        // mounted stay within half a viewport, so a change of direction doesn't rebuild them.
        layout.retain = maxHeight / 2
        layout.padStart = padTop
        layout.padEnd = padBottom
        lastViewportSize = maxHeight
        items?.let { layout.layout(it, maxHeight, maxOf(0, maxWidth - padLeft - padRight)) }
        contentWidth = maxWidth
        contentHeight = maxHeight
        onLayoutUpdated?.invoke()
    }

    override fun placeCustomChildren(left: Int, top: Int) {
        val rtl = effectiveRtl()
        for (p in layout.placed) {
            val node = nodes[p.key] ?: continue
            val x =
                if (rtl) {
                    left + contentWidth - padLeft - p.crossOffset - p.crossSize
                } else {
                    left + padLeft + p.crossOffset
                }
            node.moveTo(x, top + p.offset)
            node.placeInternal(rtl)
        }
    }

    /**
     * Scrolls the grid vertically by [dy] pixels (positive scrolls toward the end) and invalidates
     * layout on this node.
     *
     * Returns `0` if [dy] is zero or the grid cannot scroll further in that direction; otherwise
     * returns [dy] (clamping to content bounds happens during the next layout pass). Main-thread
     * only.
     */
    override fun scrollBy(dy: Int): Int {
        if (dy == 0 || !canScroll(dy)) return 0
        layout.scrollBy(dy)
        invalidateLayout()
        return dy // clamped by the next layout
    }

    /**
     * Returns `true` if the grid can scroll further toward the end (`direction > 0`) or start
     * (`direction <= 0`).
     */
    override fun canScroll(direction: Int): Boolean =
        if (direction > 0) !layout.atEnd else !layout.atStart

    /**
     * Measures a mounted item [node] with an exact column width of [crossSize] px and unbounded
     * height, returning its measured height in pixels. Called by [items] during layout.
     */
    public fun measureItem(node: LNode, crossSize: Int): Int {
        node.measure(crossSize, INFINITE, exactWidth = true)
        return node.measuredHeight
    }
}
