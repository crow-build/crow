package crow.ui.node

/**
 * One overlay in the host's overlay layer: a full-window box (so its outside-tap catcher and scrim
 * cover the window) that places its content itself. A dialog's content fills it; an anchored
 * popup's content goes where [placer] says, which the overlay host also calls before each draw so
 * the popup follows its anchor through scrolls, which move nodes without a layout pass, in the same
 * frame.
 */
internal class OverlayEntryNode : LNode(BOX) {
    init {
        width = FILL
        height = FILL
    }

    /**
     * Where the content (measured) goes, written into `out` as x and y in this node; null for
     * content that fills the window.
     */
    var placer: ((content: LNode, out: IntArray) -> Unit)? = null

    /** Accessibility pane title from `OverlayProperties.paneTitle`, or null. */
    var paneTitle: String? = null

    /** Structural pane kind (`Dialog`, `Sheet`, `Popup`, `Menu`), or null for generic overlays. */
    var paneKind: crow.ui.PaneKind? = null

    /** Whether this overlay is a modal pane (exposed as a pane container even without a title). */
    var isModalPane: Boolean = false

    private val at = IntArray(2)

    override val placesOwnChildren: Boolean
        get() = true

    override fun placeCustomChildren(left: Int, top: Int) {
        for (i in 0 until childCount) {
            val c = child(i)
            moveContent(c, left, top)
            c.place()
        }
    }

    /**
     * Places the content again without a layout pass (its anchor moved): dirties the drawing only
     * if it moved.
     */
    fun followAnchor() {
        if (placer == null || isDormant) return
        for (i in 0 until childCount) {
            val c = child(i)
            if (c !is OverlayCatcherNode) moveContent(c, 0, 0)
        }
    }

    private fun moveContent(c: LNode, left: Int, top: Int) {
        val p = placer
        if (c is OverlayCatcherNode || p == null) {
            c.moveTo(left, top)
        } else {
            p(c, at)
            c.moveTo(left + at[0], top + at[1])
        }
    }
}

/**
 * Draws the anchor an overlay stands in for ([isConcealed]) over that overlay, so an icon fades
 * into the menu its button became. Its glass isn't drawn: the overlay's own glass starts in its
 * shape.
 */
internal class AnchorGhostNode(private val anchor: () -> LNode?) : LNode(BOX) {
    /** Takes the anchor's size, so its layer is no bigger than what it shows. */
    fun fit() {
        val a = anchor()
        width = a?.measuredWidth ?: 0
        height = a?.measuredHeight ?: 0
    }

    override fun drawContent(canvas: PlatformCanvas, ox: Float, oy: Float) {
        anchor()?.platformDrawSelf(canvas, ox, oy)
    }
}

/** The radius (px) of this node's roundest corner as drawn: its glass, clip or background. */
internal fun LNode.drawnCornerRadius(): Float {
    var n = this
    // A plain box around the one thing drawn (a button's layout) looks as round as that thing.
    while (true) {
        val glass = n.glassSurface
        if (glass != null) return glass.cornerRadius
        n.fillVisualCornerRadiiPx(
            Float.NaN,
            (n.measuredWidth - n.marginLeft - n.marginRight).toFloat(),
            (n.measuredHeight - n.marginTop - n.marginBottom).toFloat(),
            radiiScratch,
        )
        val r = radiiScratch.max()
        if (r > 0f || n.background != 0) return r
        val only = n.singleShownChild() ?: return 0f
        if (only.measuredWidth != n.measuredWidth || only.measuredHeight != n.measuredHeight)
            return 0f
        n = only
    }
}

private val radiiScratch = FloatArray(8)

private fun LNode.singleShownChild(): LNode? {
    var only: LNode? = null
    for (i in 0 until childCount) {
        val c = child(i)
        if (c.isAnchor || c.isHidden || c.isDormant) continue
        if (only != null) return null
        only = c
    }
    return only
}

/**
 * The full-window layer under an overlay's content that takes taps outside it (to dismiss it, or
 * just to keep them from the content below) and holds its scrim. Decorative for accessibility: its
 * subtree is never exposed (dismissal is back, as for platform dialogs).
 */
internal class OverlayCatcherNode : LNode(BOX) {
    init {
        width = FILL
        height = FILL
    }
}

/**
 * This node's bounds in root coordinates as they are drawn: after the scroll offsets of the
 * containers around it and the translations of their layers (a screen sliding in, a header
 * collapsing in the layer phase), written into [out] as left, top, right, bottom. Returns whether
 * any of it is visible: attached, not hidden or dormant, and not entirely clipped away by an
 * enclosing scroll container or clip. Scale is not applied (a pressed button that shrinks keeps its
 * popup where it was).
 */
internal fun LNode.visibleBoundsInRoot(out: IntArray): Boolean {
    var x = 0f
    var y = 0f
    var node: LNode? = this
    var attached = false
    while (node != null) {
        if (node.isHidden || node.isDormant || node.isUnplaced) return false
        x += node.x + node.offsetX + node.layerTranslationX
        y += node.y + node.offsetY + node.layerTranslationY
        val p = node.parent
        if (p == null) {
            attached = node.host != null
        } else {
            if (p.offsetsChildrenX) x -= p.childScrollOffsetX
            if (p.offsetsChildrenY) y -= p.scrollY
        }
        node = p
    }
    val left = (x + marginLeft).toInt()
    val top = (y + marginTop).toInt()
    val right = (x + measuredWidth - marginRight).toInt()
    val bottom = (y + measuredHeight - marginBottom).toInt()
    out[0] = left
    out[1] = top
    out[2] = right
    out[3] = bottom
    if (!attached) return false
    // Intersect with every clipping ancestor's own drawn bounds.
    var visibleL = left
    var visibleT = top
    var visibleR = right
    var visibleB = bottom
    var a = parent
    val bounds = IntArray(4)
    while (a != null) {
        if (a.isScrollContainer || a.isClipped) {
            a.unclippedBoundsInRoot(bounds)
            visibleL = maxOf(visibleL, bounds[0])
            visibleT = maxOf(visibleT, bounds[1])
            visibleR = minOf(visibleR, bounds[2])
            visibleB = minOf(visibleB, bounds[3])
        }
        a = a.parent
    }
    return visibleR > visibleL && visibleB > visibleT
}

private fun LNode.unclippedBoundsInRoot(out: IntArray) {
    var x = 0f
    var y = 0f
    var node: LNode? = this
    while (node != null) {
        x += node.x + node.offsetX + node.layerTranslationX
        y += node.y + node.offsetY + node.layerTranslationY
        val p = node.parent
        if (p != null) {
            if (p.offsetsChildrenX) x -= p.childScrollOffsetX
            if (p.offsetsChildrenY) y -= p.scrollY
        }
        node = p
    }
    out[0] = (x + marginLeft).toInt()
    out[1] = (y + marginTop).toInt()
    out[2] = (x + measuredWidth - marginRight).toInt()
    out[3] = (y + measuredHeight - marginBottom).toInt()
}
