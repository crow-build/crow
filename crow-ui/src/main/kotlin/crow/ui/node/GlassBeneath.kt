package crow.ui.node

/**
 * Where the picture beneath a glass surface ends, looking back from the glass: after [until] comes
 * nothing that paints, except plain colors over the whole window ([veils], a sheet's scrim).
 *
 * A blurred picture with a plain color over it is the same as the blur of both, so the glass can
 * blur the page alone and put the color on after. Then a sheet on its way up, whose scrim darkens
 * on every frame, blurs its page once. (The page has to be opaque: at the window's edge the blur
 * runs out of both, and how much is left of the page there has to tell for the color too.) Whatever
 * holds the glass may move without changing the picture, as long as it comes after [until].
 */
internal class GlassBeneath {
    /**
     * The first node, in the order of painting, that the picture doesn't need; its parent is the
     * last that may paint into it.
     */
    var until: LNode? = null
        private set

    /** The colors over the picture, the topmost first. */
    val veils = ArrayList<LNode>(2)

    private val at = FloatArray(2)

    /** Looks back from [glass]. Without [canVeil] a color over the window is in the picture. */
    fun find(glass: LNode, canVeil: Boolean) {
        look(glass, canVeil)
        if (veils.isNotEmpty() && !isPageOpaque()) look(glass, canVeil = false)
    }

    private fun look(glass: LNode, canVeil: Boolean) {
        veils.clear()
        var c = glass
        while (true) {
            until = c
            val p = c.parent ?: return
            val siblings = p.children ?: return
            for (i in siblings.indexOf(c) - 1 downTo 0) {
                val s = siblings[i]
                val found = veils.size
                if (!isSeenThrough(s, canVeil)) {
                    while (veils.size > found) veils.removeAt(veils.size - 1)
                    return
                }
                until = s
            }
            if (p.parent == null || p.paintsItself()) return
            c = p
        }
    }

    /** Whether an opaque color fills the window before [until]. */
    private fun isPageOpaque(): Boolean {
        var c = until ?: return false
        while (true) {
            val p = c.parent ?: return false
            val root = p.originInRoot(at)
            if (p.background ushr 24 == 255 && p.fills(at[0], at[1], root)) return true
            val x = at[0] - if (p.offsetsChildrenX) p.childScrollOffsetX else 0
            val y = at[1] - if (p.offsetsChildrenY) p.scrollY else 0
            val siblings = p.children ?: return false
            for (i in siblings.indexOf(c) - 1 downTo 0) if (siblings[i].isOpaqueOver(x, y, root))
                return true
            c = p
        }
    }

    /** Whether nothing in [node] paints but veils, which it adds. */
    private fun isSeenThrough(node: LNode, canVeil: Boolean): Boolean {
        if (
            node.has(LNode.F_HIDDEN) ||
                node.has(LNode.F_DORMANT) ||
                node.isUnplaced ||
                node.isConcealed ||
                node.isLayerInvisible
        )
            return true
        if (canVeil && node.isVeil()) {
            veils.add(node)
            return true
        }
        if (node.paintsItself()) return false
        val list = node.children ?: return true
        val found = veils.size
        for (i in list.indices.reversed()) if (!isSeenThrough(list[i], canVeil)) return false
        return veils.size == found ||
            !node.changesChildren() && (node.extOrNull?.layerAlpha ?: 1f) == 1f
    }
}

/** A plain color over the whole window, whatever its opacity. */
private fun LNode.isVeil(): Boolean {
    if (background ushr 24 == 0 || isCustom() || !children.isNullOrEmpty()) return false
    val e = extOrNull
    if (e != null && (e.paintsMoreThanColor() || changesChildren())) return false
    val at = FloatArray(2)
    val root = originInRoot(at)
    return fills(at[0], at[1], root)
}

/** Where this node's box is in the root, as it is drawn, into [out]; returns the root. */
private fun LNode.originInRoot(out: FloatArray): LNode {
    out.fill(0f)
    var n = this
    while (true) {
        val p = n.parent ?: return n
        out[0] += n.x + n.offsetX + n.layerTranslationX
        out[1] += n.y + n.offsetY + n.layerTranslationY
        if (p.offsetsChildrenX) out[0] -= p.childScrollOffsetX
        if (p.offsetsChildrenY) out[1] -= p.scrollY
        n = p
    }
}

/** Whether the background is a plain box over all of [root], with this node's box at [x], [y]. */
private fun LNode.fills(x: Float, y: Float, root: LNode): Boolean {
    if (backgroundShape != LNode.SHAPE_RECT || this === groundless) return false
    val e = extOrNull
    val stage = e?.bgStage?.toInt() ?: -1
    return x + stageLeft(e, stage) <= 0f &&
        y + stageTop(e, stage) <= 0f &&
        x + stageRight(e, stage) >= root.measuredWidth &&
        y + stageBottom(e, stage) >= root.measuredHeight
}

/** Whether an opaque color in this node fills [root]; its parent's children start at [x], [y]. */
private fun LNode.isOpaqueOver(x: Float, y: Float, root: LNode): Boolean {
    if (
        has(LNode.F_HIDDEN) ||
            has(LNode.F_DORMANT) ||
            isUnplaced ||
            isConcealed ||
            (extOrNull?.layerAlpha ?: 1f) != 1f ||
            changesChildren()
    )
        return false
    val l = x + this.x + offsetX + layerTranslationX
    val t = y + this.y + offsetY + layerTranslationY
    // Only boxes as big as the window are looked into: it costs nothing, and pages are.
    if (l > 0f || t > 0f || l + measuredWidth < root.measuredWidth) return false
    if (t + measuredHeight < root.measuredHeight) return false
    if (background ushr 24 == 255 && fills(l, t, root)) return true
    val list = children ?: return false
    for (i in list.indices) if (list[i].isOpaqueOver(l, t, root)) return true
    return false
}

/** [LNode.isVeil]'s color with its layer's opacity. */
internal fun LNode.veilColor(): Int {
    val alpha = (background ushr 24) * (extOrNull?.layerAlpha ?: 1f)
    return (alpha + 0.5f).toInt().coerceIn(0, 255) shl 24 or (background and 0xFFFFFF)
}

/** Whether the node paints anything but its children; true when in doubt. */
private fun LNode.paintsItself(): Boolean =
    background ushr 24 != 0 || isCustom() || extOrNull?.paintsMoreThanColor() == true

/** Any but the plain containers may draw content of its own. */
private fun LNode.isCustom(): Boolean =
    !(javaClass == LNode::class.java &&
        (kind == LNode.BOX || kind == LNode.ROW || kind == LNode.COLUMN)) &&
        this !is OverlayEntryNode &&
        this !is OverlayCatcherNode

private fun NodeExt.paintsMoreThanColor(): Boolean =
    glass != null ||
        hasGradient ||
        brushBackground != null ||
        overlayColor ushr 24 != 0 ||
        (borderWidth > 0f && borderColor != 0) ||
        stackedBorders != null ||
        drawEntries != null ||
        drawWithContent != null ||
        indication != null ||
        overscroll != null ||
        elevation > 0f ||
        layerShadowElevation > 0f ||
        layerScrimAlpha > 0f ||
        layerEdgeShadowAlpha > 0f ||
        layerRenderEffect != null

/** Whether what is in the node shows cut, bent or in another place than its layout has it. */
private fun LNode.changesChildren(): Boolean {
    if (has(LNode.F_CLIP) || isScrollContainer || hasLayerScale) return true
    val e = extOrNull ?: return false
    return e.hasLayerProps &&
        (e.hasLayerClip ||
            e.hasLayerCorners ||
            e.layerBlurRadiusPx > 0f ||
            e.boundsTx != 0f ||
            e.boundsTy != 0f ||
            e.placeDx != 0 ||
            e.placeDy != 0)
}
