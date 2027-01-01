package crow.ui.node

import crow.ui.node.LNode.Companion.F_BOX
import crow.ui.node.LNode.Companion.F_CLIP
import crow.ui.node.LNode.Companion.F_HAS_BG
import crow.ui.node.LNode.Companion.F_HAS_INTRINSIC
import crow.ui.node.LNode.Companion.F_MARGIN_RELATIVE
import crow.ui.node.LNode.Companion.F_PADDING_RELATIVE
import crow.ui.node.LNode.Companion.INFINITE
import crow.ui.node.LNode.Companion.SHAPE_CIRCLE
import crow.ui.node.LNode.Companion.SHAPE_ROUNDED
import crow.ui.node.LNode.Companion.UNSPECIFIED
import crow.ui.node.LNode.Companion.WRAP
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Compose-compatible order (applied outer to inner):
// - Common case (no layout chain): padding before the box is established becomes outer margin
//   (unpainted, not clickable); padding after is inner padding. Zero extra allocations.
// - Order-dependent chains (e.g. `background(...).statusBarsPadding().height(64.dp)`, multiple
//   sizes, or a surface after inner padding): lazily promoted to `NodeExt.layoutChain`, a list
//   of `LayoutOp`s evaluated outer-to-inner during `measure()` (constraints forward, sizes and
//   per-stage rects backward), matching Compose's layout modifier chain exactly.

/**
 * The box a scroll container's children scroll within, in this node's coordinates, as `[left, top,
 * right, bottom]` into [out]: inside the margins, or (with a layout chain) the stage after the last
 * size, so `size(…).padding(…)` scrolls inside the padding as in Compose.
 */
internal fun LNode.scrollViewport(out: IntArray) {
    val e = extOrNull
    val chain = e?.layoutChain
    if (chain == null) {
        out[0] = marginLeft
        out[1] = marginTop
        out[2] = measuredWidth - marginRight
        out[3] = measuredHeight - marginBottom
    } else {
        val s = scrollViewportStage(chain)
        out[0] = stageLeft(e, s)
        out[1] = stageTop(e, s)
        out[2] = stageRight(e, s)
        out[3] = stageBottom(e, s)
    }
}

/**
 * Whether this node uses an order-dependent layout chain instead of the flat margin/box/padding
 * fast path.
 */
internal val LNode.hasLayoutChain: Boolean
    get() = extOrNull?.layoutChain != null

internal val LNode.contentInsetLeft: Int
    get() {
        val e = extOrNull
        val chain = e?.layoutChain
        if (chain != null) {
            val b = e.stageBounds ?: return 0
            return b[chain.size * 4]
        }
        val pl = if (has(F_PADDING_RELATIVE) && effectiveRtl()) paddingRight else paddingLeft
        return if (e == null) pl else marginLeft + pl
    }

internal val LNode.contentInsetTop: Int
    get() {
        val e = extOrNull ?: return paddingTop
        val chain = e.layoutChain ?: return e.marginTop + paddingTop
        val b = e.stageBounds ?: return 0
        return b[chain.size * 4 + 1]
    }

internal val LNode.contentInsetRight: Int
    get() {
        val e = extOrNull
        val chain = e?.layoutChain
        if (chain != null) {
            val b = e.stageBounds ?: return 0
            return measuredWidth - b[chain.size * 4 + 2]
        }
        val pr = if (has(F_PADDING_RELATIVE) && effectiveRtl()) paddingLeft else paddingRight
        return if (e == null) pr else marginRight + pr
    }

internal val LNode.contentInsetBottom: Int
    get() {
        val e = extOrNull ?: return paddingBottom
        val chain = e.layoutChain ?: return e.marginBottom + paddingBottom
        val b = e.stageBounds ?: return 0
        return measuredHeight - b[chain.size * 4 + 3]
    }

/**
 * Adds logical [start]/[end] padding (in pixels) at the current position in the modifier chain.
 * Keeps single-stage logical padding on the zero-allocation flat fast path (flipping
 * `paddingLeft`/`paddingRight` against [effectiveRtl] on read), promoting to the layout chain only
 * when mixed with physical asymmetric padding, dynamic padding, or a prior clip.
 */
internal fun LNode.addRelativePadding(start: Int, top: Int, end: Int, bottom: Int) {
    if (start == 0 && top == 0 && end == 0 && bottom == 0) return
    if (start == end) {
        addPadding(start, top, end, bottom)
        return
    }
    val existing = extOrNull?.layoutChain
    if (existing != null) {
        existing.add(LayoutOp.Pad(start, top, end, bottom, relative = true))
        return
    }
    val hasPhysicalAsym = !has(F_PADDING_RELATIVE) && paddingLeft != paddingRight
    val hasDynInSlot = extOrNull?.dynamicPaddings?.any { !it.inMargin } == true
    if (hasPhysicalAsym || hasDynInSlot || has(F_CLIP)) {
        if (!has(F_BOX)) establishBox()
        promoteToLayoutChain().add(LayoutOp.Pad(start, top, end, bottom, relative = true))
        return
    }
    set(F_PADDING_RELATIVE, true)
    paddingLeft += start
    paddingTop += top
    paddingRight += end
    paddingBottom += bottom
}

/**
 * Adds min/max size bounds ([UNSPECIFIED] leaves a bound unconstrained) at the current position in
 * the modifier chain, promoting to a layout chain so bounds compose with surrounding padding and
 * sizes as in Compose (`widthIn`, `heightIn`, `sizeIn`).
 */
internal fun LNode.addSizeIn(minWidth: Int, maxWidth: Int, minHeight: Int, maxHeight: Int) {
    if (
        minWidth == UNSPECIFIED &&
            maxWidth == UNSPECIFIED &&
            minHeight == UNSPECIFIED &&
            maxHeight == UNSPECIFIED
    )
        return
    appendLayoutOp(LayoutOp.SizeIn(minWidth, maxWidth, minHeight, maxHeight))
}

/**
 * Adds default minimum bounds applied only when the incoming minimum on that axis is 0 (Compose's
 * `defaultMinSize`).
 */
internal fun LNode.addDefaultMinSize(minWidth: Int, minHeight: Int) {
    if (minWidth == UNSPECIFIED && minHeight == UNSPECIFIED) return
    appendLayoutOp(LayoutOp.DefaultMinSize(minWidth, minHeight))
}

/**
 * Adds required exact size bounds that ignore incoming constraints on each specified axis and
 * center the content when they disagree (Compose's `requiredSize`, `requiredWidth`,
 * `requiredHeight`).
 */
internal fun LNode.addRequiredSize(width: Int, height: Int) {
    if (width == UNSPECIFIED && height == UNSPECIFIED) return
    appendLayoutOp(LayoutOp.RequiredSize(width, height))
}

/**
 * Relaxes minimum constraints (and max constraints when [unbounded]) on the specified axes and
 * aligns the measured content within the incoming bounds (Compose's `wrapContent*`).
 */
internal fun LNode.addWrapContent(
    horizontal: Boolean,
    vertical: Boolean,
    horizontalBias: Float,
    verticalBias: Float,
    unbounded: Boolean,
) {
    if (!horizontal && !vertical) return
    appendLayoutOp(
        LayoutOp.WrapContent(horizontal, vertical, horizontalBias, verticalBias, unbounded)
    )
}

/**
 * Constrains this node's width-to-height ratio to [ratio] (`width / height`), matching Compose's
 * `Modifier.aspectRatio` constraint-resolution priority.
 */
internal fun LNode.addAspectRatio(ratio: Float, matchHeightConstraintsFirst: Boolean) {
    require(ratio > 0f && ratio.isFinite()) { "aspectRatio $ratio must be > 0 and finite" }
    appendLayoutOp(LayoutOp.AspectRatio(ratio, matchHeightConstraintsFirst))
}

/**
 * Queries this node's inner minimum or maximum intrinsic width and enforces it as an exact width
 * (clamped to incoming constraints) during measure (Compose's `Modifier.width(IntrinsicSize)`).
 */
internal fun LNode.addIntrinsicWidth(max: Boolean) {
    set(F_HAS_INTRINSIC, true)
    appendLayoutOp(LayoutOp.Intrinsic(horizontal = true, max = max))
}

/**
 * Queries this node's inner minimum or maximum intrinsic height and enforces it as an exact height
 * (clamped to incoming constraints) during measure (Compose's `Modifier.height(IntrinsicSize)`).
 */
internal fun LNode.addIntrinsicHeight(max: Boolean) {
    set(F_HAS_INTRINSIC, true)
    appendLayoutOp(LayoutOp.Intrinsic(horizontal = false, max = max))
}

private fun LNode.appendLayoutOp(op: LayoutOp) {
    val existing = extOrNull?.layoutChain
    if (existing != null) {
        existing.add(op)
        return
    }
    if (!has(F_BOX)) establishBox()
    promoteToLayoutChain().add(op)
}

/**
 * Runs [hook] at the start of every measure of this node, before the clean check: a value the node
 * lays out with that was computed earlier in the same layout pass (a scaffold measures its bars,
 * then its content reads their sizes) is pulled fresh instead of a frame late. A hook that changes
 * something calls [invalidateLayout] as usual.
 */
internal fun LNode.addMeasureHook(hook: () -> Unit) {
    val e = ext()
    (e.measureHooks ?: ArrayList<() -> Unit>(1).also { e.measureHooks = it }).add(hook)
}

/**
 * Like [addDynamicPadding], but treats the first and third sides of [DynamicPadding.set] as logical
 * `start` and `end`, resolved against [effectiveRtl] at layout time.
 */
internal fun LNode.addRelativeDynamicPadding(): DynamicPadding {
    if (!has(F_BOX)) establishBox()
    val chain = promoteToLayoutChain()
    val e = ext()
    val pad = DynamicPadding(this, inMargin = false, inChain = true, relative = true)
    (e.dynamicPaddings ?: ArrayList<DynamicPadding>(1).also { e.dynamicPaddings = it }).add(pad)
    chain.add(LayoutOp.DynamicPad(pad))
    return pad
}

/**
 * Anchors a surface modifier (`background`, `border`, `clip`, `shadow`, `clickable`,
 * `onSizeChanged`) at the current position in the chain. Returns the stage index when the node is
 * using a layout chain, or `-1` when the flat fast path suffices.
 */
internal fun LNode.anchorSurface(): Int {
    val existing = extOrNull?.layoutChain
    if (existing != null) return existing.size
    if (!has(F_BOX)) {
        establishBox()
        return -1
    }
    if (!hasInnerPadding()) return -1
    return promoteToLayoutChain().size
}

internal fun LNode.hasInnerPadding(): Boolean {
    if ((paddingLeft or paddingTop or paddingRight or paddingBottom) != 0) return true
    val dyns = extOrNull?.dynamicPaddings ?: return false
    for (i in 0 until dyns.size) {
        if (!dyns[i].inMargin) return true
    }
    return false
}

/**
 * Converts the flat margin / box / inner-padding fields into an ordered [LayoutOp] list so
 * subsequent sizes, paddings and surfaces compose in exact chain order.
 */
internal fun LNode.promoteToLayoutChain(): ArrayList<LayoutOp> {
    val e = ext()
    e.layoutChain?.let {
        return it
    }
    activeMountProbe?.onLayoutChainPromoted(this)
    val chain = ArrayList<LayoutOp>(4)

    // Separate static margins/paddings from dynamic ones (which already added their current
    // values into margin*/padding*) so dynamic paddings are read live without double-counting.
    var dynML = 0
    var dynMT = 0
    var dynMR = 0
    var dynMB = 0
    var dynPL = 0
    var dynPT = 0
    var dynPR = 0
    var dynPB = 0
    val dyns = e.dynamicPaddings
    if (dyns != null) {
        for (i in 0 until dyns.size) {
            val d = dyns[i]
            if (d.inMargin) {
                dynML += d.left
                dynMT += d.top
                dynMR += d.right
                dynMB += d.bottom
            } else {
                dynPL += d.left
                dynPT += d.top
                dynPR += d.right
                dynPB += d.bottom
            }
        }
    }
    val staticML = e.marginLeft - dynML
    val staticMT = e.marginTop - dynMT
    val staticMR = e.marginRight - dynMR
    val staticMB = e.marginBottom - dynMB
    val marginRelative = has(F_MARGIN_RELATIVE)
    if (marginRelative) set(F_MARGIN_RELATIVE, false)
    if ((staticML or staticMT or staticMR or staticMB) != 0) {
        chain.add(LayoutOp.Pad(staticML, staticMT, staticMR, staticMB, relative = marginRelative))
    }
    if (dyns != null) {
        for (i in 0 until dyns.size) {
            val d = dyns[i]
            if (d.inMargin) {
                d.inChain = true
                chain.add(LayoutOp.DynamicPad(d))
            }
        }
    }
    e.marginLeft = 0
    e.marginTop = 0
    e.marginRight = 0
    e.marginBottom = 0

    val boxStage = chain.size
    if (has(F_HAS_BG) || background != 0 || e.hasGradient || e.brushBackground != null)
        e.bgStage = boxStage
    if (e.glass != null && e.glassStage < 0) e.glassStage = boxStage
    if (e.elevation > 0f) e.shadowStage = boxStage
    if (has(F_CLIP)) e.clipStage = boxStage
    if (e.borderWidth > 0f) e.borderStage = boxStage
    if (e.onClick != null) e.clickStage = boxStage
    if (e.onSizeChanged != null) e.sizeChangedStage = boxStage
    if (e.onPlaced != null) e.placedStage = boxStage
    if (e.onGloballyPositioned != null) e.globalPosStage = boxStage
    if (e.drawWithContent != null && e.contentStage < 0) e.contentStage = boxStage
    if (e.indication != null && e.indicationStage < 0) e.indicationStage = boxStage
    e.drawEntries?.let { entries ->
        for (i in 0 until entries.size) {
            if (entries[i].stage < 0) entries[i].stage = boxStage
        }
    }
    e.stackedBorders?.let { borders ->
        for (i in 0 until borders.size) {
            if (borders[i].stage < 0) borders[i].stage = boxStage
        }
    }
    if (width != WRAP || height != WRAP) {
        chain.add(LayoutOp.Size(width, height, e.widthFraction))
        width = WRAP
        height = WRAP
        e.widthFraction = 1f
    }

    val staticPL = paddingLeft - dynPL
    val staticPT = paddingTop - dynPT
    val staticPR = paddingRight - dynPR
    val staticPB = paddingBottom - dynPB
    val padRelative = has(F_PADDING_RELATIVE)
    if (padRelative) set(F_PADDING_RELATIVE, false)
    if ((staticPL or staticPT or staticPR or staticPB) != 0) {
        chain.add(LayoutOp.Pad(staticPL, staticPT, staticPR, staticPB, relative = padRelative))
    }
    if (dyns != null) {
        for (i in 0 until dyns.size) {
            val d = dyns[i]
            if (!d.inMargin) {
                d.inChain = true
                chain.add(LayoutOp.DynamicPad(d))
            }
        }
    }
    paddingLeft = 0
    paddingTop = 0
    paddingRight = 0
    paddingBottom = 0

    e.layoutChain = chain
    return chain
}

/** Stage index for the scroll viewport clip when a scroll container has a layout chain. */
internal fun LNode.scrollViewportStage(chain: ArrayList<LayoutOp>): Int {
    for (i in chain.size - 1 downTo 0) {
        if (chain[i] !is LayoutOp.Pad && chain[i] !is LayoutOp.DynamicPad) return i + 1
    }
    return 0
}

internal fun LNode.stageLeft(e: NodeExt?, stage: Int): Int =
    if (e?.layoutChain != null && stage >= 0) e.stageBounds?.get(stage * 4) ?: 0 else marginLeft

internal fun LNode.stageTop(e: NodeExt?, stage: Int): Int =
    if (e?.layoutChain != null && stage >= 0) e.stageBounds?.get(stage * 4 + 1) ?: 0 else marginTop

internal fun LNode.stageRight(e: NodeExt?, stage: Int): Int =
    if (e?.layoutChain != null && stage >= 0) e.stageBounds?.get(stage * 4 + 2) ?: measuredWidth
    else measuredWidth - marginRight

internal fun LNode.stageBottom(e: NodeExt?, stage: Int): Int =
    if (e?.layoutChain != null && stage >= 0) e.stageBounds?.get(stage * 4 + 3) ?: measuredHeight
    else measuredHeight - marginBottom

internal val LNode.glassLeft: Int
    get() = extOrNull.let { stageLeft(it, it?.glassStage ?: -1) }

internal val LNode.glassTop: Int
    get() = extOrNull.let { stageTop(it, it?.glassStage ?: -1) }

internal val LNode.glassRight: Int
    get() = extOrNull.let { stageRight(it, it?.glassStage ?: -1) }

internal val LNode.glassBottom: Int
    get() = extOrNull.let { stageBottom(it, it?.glassStage ?: -1) }

internal fun LNode.setGlassStage(stage: Int) {
    if (stage >= 0) ext().glassStage = stage
}

/** Writes `[left, top, right, bottom]` of the background rect in node coordinates into [out]. */
internal fun LNode.backgroundRect(out: IntArray) {
    val e = extOrNull
    val s = e?.bgStage ?: -1
    out[0] = stageLeft(e, s)
    out[1] = stageTop(e, s)
    out[2] = stageRight(e, s)
    out[3] = stageBottom(e, s)
}

/**
 * Writes this node's visual surface bounds in root px (`[x, y, width, height]`) into [outRect],
 * accounting for outer margin or layout-chain padding before [preferredStage] (falling back to
 * clip/background stage when `preferredStage < 0`). Optionally writes `[insetLeft, insetTop]` in
 * node-local px into [outInsets] so overlay drawing aligns `platformDrawSelf` flush with the
 * surface rect. Allocation-free.
 */
internal fun LNode.fillSurfaceBoundsInRoot(
    preferredStage: Int,
    posScratch: IntArray,
    outRect: FloatArray,
    outInsets: FloatArray? = null,
) {
    val e = extOrNull
    val stage =
        when {
            preferredStage >= 0 -> preferredStage
            e != null && e.clipStage >= 0 -> e.clipStage
            e != null && e.bgStage >= 0 -> e.bgStage
            else -> -1
        }
    var l: Int
    var t: Int
    var r: Int
    var b: Int
    if (e?.layoutChain != null && stage >= 0) {
        l = stageLeft(e, stage)
        t = stageTop(e, stage)
        r = stageRight(e, stage)
        b = stageBottom(e, stage)
    } else {
        l = marginLeft
        t = marginTop
        r = measuredWidth - marginRight
        b = measuredHeight - marginBottom
    }
    if (r <= l || b <= t) {
        l = 0
        t = 0
        r = measuredWidth
        b = measuredHeight
    }
    positionInRoot(posScratch)
    outRect[0] = (posScratch[0] + l).toFloat()
    outRect[1] = (posScratch[1] + t).toFloat()
    outRect[2] = (r - l).toFloat().coerceAtLeast(0f)
    outRect[3] = (b - t).toFloat().coerceAtLeast(0f)
    if (outInsets != null) {
        outInsets[0] = l.toFloat()
        outInsets[1] = t.toFloat()
    }
}

/**
 * Writes this node's physical corner radii (`[tlX, tlY, trX, trY, brX, brY, blX, blY]` in px,
 * matching `Path.addRoundRect`, and how smooth they are, see [cornersOf]) into [outRadii]. Uses
 * [explicitRadiusPx] when finite, else the node's own clip shape/radii, else its background
 * shape/radii, else `0f`. Allocation-free.
 */
internal fun LNode.fillVisualCornerRadiiPx(
    explicitRadiusPx: Float,
    surfaceW: Float,
    surfaceH: Float,
    outRadii: FloatArray,
) {
    outRadii.setSmoothness(0f)
    if (!explicitRadiusPx.isNaN()) {
        val r = if (explicitRadiusPx > 0f) explicitRadiusPx else 0f
        for (i in 0 until 8) outRadii[i] = r
        return
    }
    val e = extOrNull
    if (has(F_CLIP) && e != null) {
        when (e.clipShape) {
            SHAPE_CIRCLE -> {
                val r = (min(surfaceW, surfaceH) * 0.5f).coerceAtLeast(0f)
                for (i in 0 until 8) outRadii[i] = r
                return
            }
            SHAPE_ROUNDED -> {
                val src = e.clipRadii
                if (src != null && src.size >= 8) {
                    copyResolvedRadii(src, effectiveRtl(), outRadii)
                    return
                }
            }
        }
    }
    when (backgroundShape) {
        SHAPE_CIRCLE -> {
            val r = (min(surfaceW, surfaceH) * 0.5f).coerceAtLeast(0f)
            for (i in 0 until 8) outRadii[i] = r
            return
        }
        SHAPE_ROUNDED -> {
            val src = e?.cornerRadii
            if (src != null && src.size >= 8) {
                copyResolvedRadii(src, effectiveRtl(), outRadii)
                return
            }
            val u = e?.uniformCornerRadius ?: 0f
            if (u > 0f) {
                for (i in 0 until 8) outRadii[i] = u
                return
            }
        }
    }
    for (i in 0 until 8) outRadii[i] = 0f
}

private fun LNode.copyResolvedRadii(src: FloatArray, rtl: Boolean, outRadii: FloatArray) {
    outRadii.setSmoothness(src.smoothness)
    if (!rtl) {
        for (i in 0 until 8) outRadii[i] = src[i]
    } else {
        outRadii[0] = src[2]
        outRadii[1] = src[3]
        outRadii[2] = src[0]
        outRadii[3] = src[1]
        outRadii[4] = src[6]
        outRadii[5] = src[7]
        outRadii[6] = src[4]
        outRadii[7] = src[5]
    }
}

internal fun LNode.setShadowStage(stage: Int) {
    if (stage >= 0) ext().shadowStage = stage
}

internal fun LNode.setClipStage(stage: Int) {
    if (stage >= 0) ext().clipStage = stage
}

internal fun LNode.setBorderStage(stage: Int) {
    if (stage >= 0) ext().borderStage = stage
}

internal fun LNode.setClickStage(stage: Int) {
    if (stage >= 0) ext().clickStage = stage
}

internal fun LNode.setSizeChangedStage(stage: Int) {
    if (stage >= 0) ext().sizeChangedStage = stage
}

internal fun LNode.setPlacedStage(stage: Int) {
    if (stage >= 0) ext().placedStage = stage
}

internal fun LNode.setGlobalPosStage(stage: Int) {
    if (stage >= 0) ext().globalPosStage = stage
}

/**
 * Resolves a target `(width, height)` packed in a `Long` for `Modifier.aspectRatio`, matching
 * Compose's `AspectRatioNode.findSize` priority. Returns `0L` when constraints are completely
 * unbounded and cannot determine a size.
 */
internal fun findAspectRatioSize(
    ratio: Float,
    matchHeightConstraintsFirst: Boolean,
    minW: Int,
    maxW: Int,
    minH: Int,
    maxH: Int,
): Long {
    if (!matchHeightConstraintsFirst) {
        tryAspectMaxWidth(ratio, minW, maxW, minH, maxH, true).let {
            if (it != 0L) return it
        }
        tryAspectMaxHeight(ratio, minW, maxW, minH, maxH, true).let {
            if (it != 0L) return it
        }
        tryAspectMinWidth(ratio, minW, maxW, minH, maxH, true).let {
            if (it != 0L) return it
        }
        tryAspectMinHeight(ratio, minW, maxW, minH, maxH, true).let {
            if (it != 0L) return it
        }
        tryAspectMaxWidth(ratio, minW, maxW, minH, maxH, false).let {
            if (it != 0L) return it
        }
        tryAspectMaxHeight(ratio, minW, maxW, minH, maxH, false).let {
            if (it != 0L) return it
        }
        tryAspectMinWidth(ratio, minW, maxW, minH, maxH, false).let {
            if (it != 0L) return it
        }
        tryAspectMinHeight(ratio, minW, maxW, minH, maxH, false).let {
            if (it != 0L) return it
        }
    } else {
        tryAspectMaxHeight(ratio, minW, maxW, minH, maxH, true).let {
            if (it != 0L) return it
        }
        tryAspectMaxWidth(ratio, minW, maxW, minH, maxH, true).let {
            if (it != 0L) return it
        }
        tryAspectMinHeight(ratio, minW, maxW, minH, maxH, true).let {
            if (it != 0L) return it
        }
        tryAspectMinWidth(ratio, minW, maxW, minH, maxH, true).let {
            if (it != 0L) return it
        }
        tryAspectMaxHeight(ratio, minW, maxW, minH, maxH, false).let {
            if (it != 0L) return it
        }
        tryAspectMaxWidth(ratio, minW, maxW, minH, maxH, false).let {
            if (it != 0L) return it
        }
        tryAspectMinHeight(ratio, minW, maxW, minH, maxH, false).let {
            if (it != 0L) return it
        }
        tryAspectMinWidth(ratio, minW, maxW, minH, maxH, false).let {
            if (it != 0L) return it
        }
    }
    return 0L
}

private fun tryAspectMaxWidth(
    ratio: Float,
    minW: Int,
    maxW: Int,
    minH: Int,
    maxH: Int,
    enforce: Boolean,
): Long {
    if (maxW == INFINITE) return 0L
    val h = (maxW / ratio).roundToInt()
    if (h <= 0) return 0L
    if (!enforce || (maxW in minW..maxW && h in minH..maxH)) {
        return (maxW.toLong() shl 32) or (h.toLong() and 0xFFFFFFFFL)
    }
    return 0L
}

private fun tryAspectMaxHeight(
    ratio: Float,
    minW: Int,
    maxW: Int,
    minH: Int,
    maxH: Int,
    enforce: Boolean,
): Long {
    if (maxH == INFINITE) return 0L
    val w = (maxH * ratio).roundToInt()
    if (w <= 0) return 0L
    if (!enforce || (w in minW..maxW && maxH in minH..maxH)) {
        return (w.toLong() shl 32) or (maxH.toLong() and 0xFFFFFFFFL)
    }
    return 0L
}

private fun tryAspectMinWidth(
    ratio: Float,
    minW: Int,
    maxW: Int,
    minH: Int,
    maxH: Int,
    enforce: Boolean,
): Long {
    val h = (minW / ratio).roundToInt()
    if (h <= 0) return 0L
    if (!enforce || (minW in minW..maxW && h in minH..maxH)) {
        return (minW.toLong() shl 32) or (h.toLong() and 0xFFFFFFFFL)
    }
    return 0L
}

private fun tryAspectMinHeight(
    ratio: Float,
    minW: Int,
    maxW: Int,
    minH: Int,
    maxH: Int,
    enforce: Boolean,
): Long {
    val w = (minH * ratio).roundToInt()
    if (w <= 0) return 0L
    if (!enforce || (w in minW..maxW && minH in minH..maxH)) {
        return (w.toLong() shl 32) or (minH.toLong() and 0xFFFFFFFFL)
    }
    return 0L
}

/** One layout-affecting modifier step in an order-dependent chain (see [LNode.measureChain]). */
internal sealed class LayoutOp {
    class Pad(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val relative: Boolean = false,
    ) : LayoutOp()

    class DynamicPad(val pad: DynamicPadding) : LayoutOp()

    /**
     * A fixed size, or a live one when a [DynamicSize] owns it (then [width] and [height] change).
     */
    class Size(var width: Int, var height: Int, val widthFraction: Float) : LayoutOp()

    class SizeIn(val minWidth: Int, val maxWidth: Int, val minHeight: Int, val maxHeight: Int) :
        LayoutOp()

    class DefaultMinSize(val minWidth: Int, val minHeight: Int) : LayoutOp()

    class RequiredSize(val width: Int, val height: Int) : LayoutOp()

    class WrapContent(
        val horizontal: Boolean,
        val vertical: Boolean,
        val horizontalBias: Float,
        val verticalBias: Float,
        val unbounded: Boolean,
    ) : LayoutOp()

    class AspectRatio(
        val ratio: Float,
        val matchHeightConstraintsFirst: Boolean,
    ) : LayoutOp()

    class Intrinsic(
        val horizontal: Boolean,
        val max: Boolean,
    ) : LayoutOp()
}

/**
 * A size of one node that can change after mount ([LNode.addDynamicSize]): [set] changes it and
 * re-measures, never remounts. [LNode.WRAP] leaves an axis to the content; [LNode.FILL] fills it.
 */
public class DynamicSize
internal constructor(private val node: LNode, private val op: LayoutOp.Size) {
    /** Sets the size in px (or [LNode.WRAP] / [LNode.FILL] per axis). */
    public fun set(width: Int, height: Int) {
        if (op.width == width && op.height == height) return
        op.width = width
        op.height = height
        node.invalidateLayout()
    }
}

/**
 * Padding of one node that can change after mount (window insets): [set] moves the node's padding
 * (or, once its box was established after this padding, its margin) by the difference, or updates
 * its stage in the node's order-dependent layout chain and invalidates layout.
 */
public class DynamicPadding
internal constructor(
    private val node: LNode,
    internal var inMargin: Boolean,
    internal var inChain: Boolean = false,
    internal val relative: Boolean = false,
) {
    internal var left: Int = 0
    internal var top: Int = 0
    internal var right: Int = 0
    internal var bottom: Int = 0

    /** Sets this padding's amount, in px. */
    public fun set(left: Int, top: Int, right: Int, bottom: Int) {
        val dl = left - this.left
        val dt = top - this.top
        val dr = right - this.right
        val db = bottom - this.bottom
        if (dl == 0 && dt == 0 && dr == 0 && db == 0) return
        this.left = left
        this.top = top
        this.right = right
        this.bottom = bottom
        if (!inChain) {
            if (inMargin) {
                node.addMargin(dl, dt, dr, db)
            } else {
                node.paddingLeft += dl
                node.paddingTop += dt
                node.paddingRight += dr
                node.paddingBottom += db
            }
        }
        node.invalidateLayout()
    }
}
