package crow.ui.node

import crow.ui.node.LNode.Companion.COLUMN
import crow.ui.node.LNode.Companion.FILL
import crow.ui.node.LNode.Companion.F_CHILDREN_CLEAN
import crow.ui.node.LNode.Companion.F_DIR_EXPLICIT
import crow.ui.node.LNode.Companion.F_DORMANT
import crow.ui.node.LNode.Companion.F_HAS_INTRINSIC
import crow.ui.node.LNode.Companion.F_HIDDEN
import crow.ui.node.LNode.Companion.F_LAST_EXACT
import crow.ui.node.LNode.Companion.F_LAYOUT_DIRTY
import crow.ui.node.LNode.Companion.F_NEEDS_PLACE
import crow.ui.node.LNode.Companion.F_SCROLL_HORIZONTAL
import crow.ui.node.LNode.Companion.F_SIZE_CHANGED
import crow.ui.node.LNode.Companion.F_WEIGHTED_CHILDREN
import crow.ui.node.LNode.Companion.F_WEIGHT_WRAP
import crow.ui.node.LNode.Companion.HSCROLL
import crow.ui.node.LNode.Companion.INFINITE
import crow.ui.node.LNode.Companion.MAX_DIRTY_CHILDREN
import crow.ui.node.LNode.Companion.ROW
import crow.ui.node.LNode.Companion.SCROLL
import crow.ui.node.LNode.Companion.UNSPECIFIED
import crow.ui.node.LNode.Companion.currentMeasureNode
import crow.ui.node.LNode.Companion.currentMeasureRtl
import crow.ui.node.LNode.Companion.measuringDepth
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// The measure pass, with incremental layout for columns.

/**
 * Measures this node within [maxWidth] x [maxHeight] ([INFINITE] height allowed). With
 * [exactWidth], the node takes exactly [maxWidth] (weighted children). A clean node measured with
 * the same constraints as last time keeps its size without visiting its subtree.
 */
internal fun LNode.measure(maxWidth: Int, maxHeight: Int, exactWidth: Boolean = false) {
    if (has(F_DORMANT)) {
        // Stays dirty: measured for real when it wakes.
        measuredWidth = 0
        measuredHeight = 0
        return
    }
    activeMountProbe?.onMeasureEntered(this)
    extOrNull?.measureHooks?.let { hooks -> for (i in hooks.indices) hooks[i]() }
    val chain = extOrNull?.layoutChain
    if (chain == null) {
        check(!offsetsChildrenY || height >= 0 || maxHeight != INFINITE) {
            "A VerticalScroll needs a bounded height: give it a fixed height, or fillMaxSize()/fillMaxHeight()/weight() inside a bounded parent (it can't scroll if it grows to fit its content)"
        }
        check(!offsetsChildrenX || width >= 0 || maxWidth != INFINITE) {
            "A HorizontalScroll needs a bounded width: inside a Row give it weight(), or a size (it can't scroll if it grows to fit its content)"
        }
    }
    val sameConstraints =
        maxWidth == cachedMaxWidth &&
            maxHeight == cachedMaxHeight &&
            exactWidth == has(F_LAST_EXACT)
    if (!has(F_LAYOUT_DIRTY) && sameConstraints) return
    activeMountProbe?.onMeasureExecuted(this)
    val prevMeasureNode = currentMeasureNode
    val prevMeasureRtl = currentMeasureRtl
    val rtlForSelf =
        when {
            has(F_DIR_EXPLICIT) -> if (extOrNull?.explicitRtl == true) 1 else 0
            prevMeasureRtl >= 0 -> prevMeasureRtl
            else -> if (resolveEffectiveRtl()) 1 else 0
        }
    currentMeasureNode = this
    currentMeasureRtl = rtlForSelf
    measuringDepth++
    val prevWidth = measuredWidth
    val prevHeight = measuredHeight
    try {
        if (sameConstraints && isLinear && remeasureDirtyChildren(maxWidth, exactWidth)) {
            set(F_LAYOUT_DIRTY, false)
            return
        }
        cachedMaxWidth = maxWidth
        cachedMaxHeight = maxHeight
        set(F_LAST_EXACT, exactWidth)
        set(F_NEEDS_PLACE, true)
        if (chain != null) {
            // ext is non-null because chain was read from ext?.layoutChain above.
            measureChain(extOrNull!!, chain, maxWidth, maxHeight, exactWidth)
        } else {
            val e = extOrNull
            if (e == null) {
                measureBox(maxWidth, maxHeight, exactWidth)
            } else {
                val mh = e.marginLeft + e.marginRight
                val mv = e.marginTop + e.marginBottom
                measureBox(
                    boxMax(maxWidth, mh),
                    boxMax(maxHeight, mv),
                    exactWidth,
                )
                measuredWidth += mh
                measuredHeight += mv
            }
        }
        noteSizeMeasured()
        measured() // before hiding: hidden content still learns its real size (images start
        // loading)
        if (has(F_HIDDEN)) {
            measuredWidth = 0
            measuredHeight = 0
        }
        // A layer is recorded at its node's size, and a frame may have recorded it after the
        // change that asked for this layout but before the layout ran (a size computed from
        // onSizeChanged): record it again at the new size.
        val ownLayer = extOrNull?.layer
        if (
            ownLayer != null &&
                (measuredWidth != prevWidth || measuredHeight != prevHeight) &&
                (!layerMatchesSize(ownLayer, measuredWidth, measuredHeight) ||
                    !layerHasDisplayList(ownLayer))
        ) {
            markLayerDirty(this)?.hostInvalidateOnce()
        }
        set(F_LAYOUT_DIRTY, false)
        if (isLinear) {
            // A flag, not NodeExt state: most columns have no ext at their first measure, and
            // the
            // first child change must still be recorded as dirty (found by crow-ui tests).
            set(F_CHILDREN_CLEAN, true)
            extOrNull?.dirtyChildren?.clear()
        }
    } finally {
        measuringDepth--
        currentMeasureNode = prevMeasureNode
        currentMeasureRtl = prevMeasureRtl
    }
}

/**
 * Queues [onSizeChanged] if this measure changed the node's box size; dispatched after placement.
 */
private fun LNode.noteSizeMeasured() {
    val e = extOrNull ?: return
    if (e.onSizeChanged == null) return
    val w: Int
    val h: Int
    if (e.layoutChain != null && e.sizeChangedStage >= 0) {
        val s = e.sizeChangedStage
        w = stageRight(e, s) - stageLeft(e, s)
        h = stageBottom(e, s) - stageTop(e, s)
    } else {
        w = measuredWidth - marginLeft - marginRight
        h = measuredHeight - marginTop - marginBottom
    }
    e.pendingWidth = w
    e.pendingHeight = h
    if ((w != e.lastSizeWidth || h != e.lastSizeHeight) && !has(F_SIZE_CHANGED)) {
        set(F_SIZE_CHANGED, true)
        pendingSizeChanges.add(this)
    }
}

private fun boxMax(max: Int, margins: Int): Int =
    if (max == INFINITE) INFINITE else max(0, max - margins)

/**
 * Measures this node through its ordered [LayoutOp] chain (outer-to-inner constraint pass, content
 * measure, inner-to-outer size & per-stage rect pass), matching Compose's layout modifier chain
 * semantics.
 */
private fun LNode.measureChain(
    e: NodeExt,
    chain: ArrayList<LayoutOp>,
    maxWidth: Int,
    maxHeight: Int,
    exactWidth: Boolean,
) {
    val n = chain.size
    val neededConstraints = n * 4
    var constraints = e.stageConstraints
    if (constraints == null || constraints.size < neededConstraints) {
        constraints = IntArray(neededConstraints)
        e.stageConstraints = constraints
    }
    val neededBounds = (n + 1) * 4
    var bounds = e.stageBounds
    if (bounds == null || bounds.size < neededBounds) {
        bounds = IntArray(neededBounds)
        e.stageBounds = bounds
    }

    // Forward pass: propagate constraints outer-to-inner.
    var minW = if (exactWidth) maxWidth else 0
    var maxW = maxWidth
    var minH = if (fillsWeightedHeight && maxHeight != INFINITE) maxHeight else 0
    var maxH = maxHeight

    for (i in 0 until n) {
        val ci = i * 4
        constraints[ci] = minW
        constraints[ci + 1] = maxW
        constraints[ci + 2] = minH
        constraints[ci + 3] = maxH

        when (val op = chain[i]) {
            is LayoutOp.Pad -> {
                val h = op.left + op.right
                val v = op.top + op.bottom
                minW = max(0, minW - h)
                maxW = if (maxW == INFINITE) INFINITE else max(0, maxW - h)
                minH = max(0, minH - v)
                maxH = if (maxH == INFINITE) INFINITE else max(0, maxH - v)
            }
            is LayoutOp.DynamicPad -> {
                val p = op.pad
                val h = p.left + p.right
                val v = p.top + p.bottom
                minW = max(0, minW - h)
                maxW = if (maxW == INFINITE) INFINITE else max(0, maxW - h)
                minH = max(0, minH - v)
                maxH = if (maxH == INFINITE) INFINITE else max(0, maxH - v)
            }
            is LayoutOp.Size -> {
                if (op.width >= 0) {
                    val tw = op.width.coerceIn(minW, maxW)
                    minW = tw
                    maxW = tw
                } else if (op.width == FILL && maxW != INFINITE) {
                    val tw = (maxW * op.widthFraction).toInt().coerceIn(minW, maxW)
                    minW = tw
                    maxW = tw
                }
                if (op.height >= 0) {
                    val th = op.height.coerceIn(minH, maxH)
                    minH = th
                    maxH = th
                } else if (op.height == FILL && maxH != INFINITE) {
                    val th = maxH.coerceIn(minH, maxH)
                    minH = th
                    maxH = th
                }
            }
            is LayoutOp.SizeIn -> {
                val tMaxW = if (op.maxWidth == UNSPECIFIED) INFINITE else op.maxWidth
                val tMinW =
                    if (op.minWidth == UNSPECIFIED || op.minWidth == INFINITE) 0
                    else min(op.minWidth, tMaxW)
                val tMaxH = if (op.maxHeight == UNSPECIFIED) INFINITE else op.maxHeight
                val tMinH =
                    if (op.minHeight == UNSPECIFIED || op.minHeight == INFINITE) 0
                    else min(op.minHeight, tMaxH)
                val nMinW = tMinW.coerceIn(minW, maxW)
                val nMaxW = tMaxW.coerceIn(minW, maxW)
                val nMinH = tMinH.coerceIn(minH, maxH)
                val nMaxH = tMaxH.coerceIn(minH, maxH)
                minW = nMinW
                maxW = nMaxW
                minH = nMinH
                maxH = nMaxH
            }
            is LayoutOp.DefaultMinSize -> {
                if (op.minWidth != UNSPECIFIED && op.minWidth != INFINITE && minW == 0) {
                    minW = min(op.minWidth, maxW)
                }
                if (op.minHeight != UNSPECIFIED && op.minHeight != INFINITE && minH == 0) {
                    minH = min(op.minHeight, maxH)
                }
            }
            is LayoutOp.RequiredSize -> {
                if (op.width == INFINITE) {
                    minW = 0
                    maxW = INFINITE
                } else if (op.width >= 0) {
                    minW = op.width
                    maxW = op.width
                }
                if (op.height == INFINITE) {
                    minH = 0
                    maxH = INFINITE
                } else if (op.height >= 0) {
                    minH = op.height
                    maxH = op.height
                }
            }
            is LayoutOp.WrapContent -> {
                if (op.horizontal) {
                    minW = 0
                    if (op.unbounded) maxW = INFINITE
                }
                if (op.vertical) {
                    minH = 0
                    if (op.unbounded) maxH = INFINITE
                }
            }
            is LayoutOp.AspectRatio -> {
                val target =
                    findAspectRatioSize(
                        op.ratio,
                        op.matchHeightConstraintsFirst,
                        minW,
                        maxW,
                        minH,
                        maxH,
                    )
                if (target != 0L) {
                    val tw = (target ushr 32).toInt()
                    val th = target.toInt()
                    minW = tw
                    maxW = tw
                    minH = th
                    maxH = th
                }
            }
            is LayoutOp.Intrinsic -> {
                if (op.horizontal) {
                    if (minW != maxW) {
                        val tw =
                            intrinsicChain(
                                    chain,
                                    i + 1,
                                    horizontal = true,
                                    max = op.max,
                                    crossMax = maxH,
                                )
                                .coerceIn(minW, maxW)
                        minW = tw
                        maxW = tw
                    }
                } else {
                    if (minH != maxH) {
                        val th =
                            intrinsicChain(
                                    chain,
                                    i + 1,
                                    horizontal = false,
                                    max = op.max,
                                    crossMax = maxW,
                                )
                                .coerceIn(minH, maxH)
                        minH = th
                        maxH = th
                    }
                }
            }
        }
    }

    check(!offsetsChildrenY || maxH != INFINITE) {
        "A VerticalScroll needs a bounded height: give it a fixed height, or fillMaxSize()/fillMaxHeight()/weight() inside a bounded parent (it can't scroll if it grows to fit its content)"
    }
    check(!offsetsChildrenX || maxW != INFINITE) {
        "A HorizontalScroll needs a bounded width: inside a Row give it weight(), or a size (it can't scroll if it grows to fit its content)"
    }

    e.lastInnerMaxW = maxW
    measureContent(maxW, maxH)

    // Backward pass: compute each stage's (w, h) in bounds[bi+2..bi+3] and the relative
    // placement offset (dx, dy) of stage i+1 inside stage i in bounds[(i+1)*4..(i+1)*4+1].
    var curW = contentWidth.coerceIn(minW, maxW)
    var curH = contentHeight.coerceIn(minH, maxH)
    val lastB = n * 4
    bounds[lastB + 2] = curW
    bounds[lastB + 3] = curH

    for (i in n - 1 downTo 0) {
        val ci = i * 4
        val inMinW = constraints[ci]
        val inMaxW = constraints[ci + 1]
        val inMinH = constraints[ci + 2]
        val inMaxH = constraints[ci + 3]
        val dx: Int
        val dy: Int

        when (val op = chain[i]) {
            is LayoutOp.Pad -> {
                val rtl = op.relative && effectiveRtl()
                val l = if (rtl) op.right else op.left
                val r = if (rtl) op.left else op.right
                curW = (curW + l + r).coerceIn(inMinW, inMaxW)
                curH = (curH + op.top + op.bottom).coerceIn(inMinH, inMaxH)
                dx = l
                dy = op.top
            }
            is LayoutOp.DynamicPad -> {
                val p = op.pad
                val rtl = p.relative && effectiveRtl()
                val l = if (rtl) p.right else p.left
                val r = if (rtl) p.left else p.right
                curW = (curW + l + r).coerceIn(inMinW, inMaxW)
                curH = (curH + p.top + p.bottom).coerceIn(inMinH, inMaxH)
                dx = l
                dy = p.top
            }
            is LayoutOp.Size,
            is LayoutOp.SizeIn,
            is LayoutOp.DefaultMinSize,
            is LayoutOp.AspectRatio,
            is LayoutOp.Intrinsic -> {
                curW = curW.coerceIn(inMinW, inMaxW)
                curH = curH.coerceIn(inMinH, inMaxH)
                dx = 0
                dy = 0
            }
            is LayoutOp.RequiredSize -> {
                val outerW = curW.coerceIn(inMinW, inMaxW)
                val outerH = curH.coerceIn(inMinH, inMaxH)
                // Matches Compose's Placeable.apparentToRealOffset: integer division toward 0.
                dx = (outerW - curW) / 2
                dy = (outerH - curH) / 2
                curW = outerW
                curH = outerH
            }
            is LayoutOp.WrapContent -> {
                val outerW = curW.coerceIn(inMinW, inMaxW)
                val outerH = curH.coerceIn(inMinH, inMaxH)
                // Matches Compose's BiasAlignment.align rounding, mirroring horizontal bias in
                // RTL.
                val hBias =
                    if (op.horizontal && effectiveRtl()) -op.horizontalBias else op.horizontalBias
                dx = if (op.horizontal) ((outerW - curW) / 2f * (1f + hBias)).roundToInt() else 0
                dy =
                    if (op.vertical) ((outerH - curH) / 2f * (1f + op.verticalBias)).roundToInt()
                    else 0
                curW = outerW
                curH = outerH
            }
        }
        val nextB = (i + 1) * 4
        bounds[nextB] = dx
        bounds[nextB + 1] = dy
        val bi = i * 4
        bounds[bi + 2] = curW
        bounds[bi + 3] = curH
    }

    // Prefix-sum pass: convert (dx, dy, w, h) into absolute [left, top, right, bottom] per
    // stage,
    // and track the union bounding box across all stages (for hit-testing overflowing stages).
    var offX = 0
    var offY = 0
    bounds[0] = 0
    bounds[1] = 0
    var minX = 0
    var minY = 0
    var maxX = bounds[2]
    var maxY = bounds[3]
    for (i in 0..n) {
        val bi = i * 4
        if (i > 0) {
            offX += bounds[bi]
            offY += bounds[bi + 1]
            bounds[bi] = offX
            bounds[bi + 1] = offY
        }
        val r = offX + bounds[bi + 2]
        val b = offY + bounds[bi + 3]
        bounds[bi + 2] = r
        bounds[bi + 3] = b
        if (offX < minX) minX = offX
        if (offY < minY) minY = offY
        if (r > maxX) maxX = r
        if (b > maxY) maxY = b
    }
    e.chainMinX = minX
    e.chainMinY = minY
    e.chainMaxX = maxX
    e.chainMaxY = maxY

    measuredWidth = curW
    measuredHeight = curH
}

/** Measures the box (without margins) within [maxWidth] x [maxHeight]. */
private fun LNode.measureBox(maxWidth: Int, maxHeight: Int, exactWidth: Boolean) {
    val outerW =
        when {
            exactWidth -> maxWidth
            width >= 0 -> min(width, maxWidth)
            width == FILL && maxWidth != INFINITE -> (maxWidth * widthFraction).toInt()
            else -> maxWidth
        }
    val innerMaxW =
        if (outerW == INFINITE) INFINITE else max(0, outerW - paddingLeft - paddingRight)
    val outerH = if (height >= 0) min(height, maxHeight) else maxHeight
    val innerMaxH =
        if (outerH == INFINITE) INFINITE else max(0, outerH - paddingTop - paddingBottom)
    measureContent(innerMaxW, innerMaxH)
    measuredWidth =
        when {
            exactWidth || width >= 0 -> outerW
            width == FILL && maxWidth != INFINITE -> outerW
            else -> min(contentWidth + paddingLeft + paddingRight, maxWidth)
        }
    measuredHeight =
        when {
            height >= 0 -> outerH
            height == FILL && maxHeight != INFINITE -> maxHeight
            fillsWeightedHeight && maxHeight != INFINITE -> maxHeight
            else -> min(contentHeight + paddingTop + paddingBottom, maxHeight)
        }
}

/**
 * A weighted child of a column fills its share of the height, as Compose's `weight` does (rows
 * already measure weighted children at an exact width): an empty `Box(Modifier.weight(1f))` is a
 * spacer, not nothing.
 */
private val LNode.fillsWeightedHeight: Boolean
    get() = weight > 0f && !has(F_WEIGHT_WRAP) && parent?.kind == COLUMN

/** `weight(…, fill = false)`: the share is a maximum, and the node wraps its content within it. */
internal var LNode.weightWraps: Boolean
    get() = has(F_WEIGHT_WRAP)
    set(value) {
        set(F_WEIGHT_WRAP, value)
    }

// Incremental linear layout (RFC §8.3). A column remembers which children changed since its
// last measure. Measured again with the same constraints, it re-measures only those; if none
// of them changed size, nothing else moves, so it keeps its size and places just them. On a
// real phone this turned an update of one row in a 1,000-row column from a walk over all
// 1,000 children into a visit of one.

internal val LNode.isLinear: Boolean
    get() = kind == COLUMN || kind == SCROLL

/**
 * Collects the text nodes the next measure will shape, visiting only the part of the tree that is
 * dirty (through linear containers' dirty-child lists), for `ParallelShaper`.
 *
 * Propagates an upper bound on available content width ([availWidth]) and the resolved layout
 * direction ([parentRtl]) top-down so [TextNode] skips per-node parent-chain RTL walks and avoids
 * pre-shaping wrapping paragraphs that cannot fit on a single line.
 */
internal fun LNode.collectTextToShape(
    out: ArrayList<TextNode>,
    availWidth: Int = INFINITE,
    parentRtl: Boolean = false,
) {
    if (!has(F_LAYOUT_DIRTY) || has(F_DORMANT)) return
    val rtl = if (has(F_DIR_EXPLICIT)) extOrNull?.explicitRtl == true else parentRtl
    val e = extOrNull
    val innerAvailW =
        if (e?.layoutChain != null || e?.measureHooks != null || has(F_SCROLL_HORIZONTAL)) {
            INFINITE
        } else {
            val boxMaxW =
                if (availWidth == INFINITE) INFINITE
                else if (e == null) availWidth
                else max(0, availWidth - e.marginLeft - e.marginRight)
            val rowWeighted = weight > 0f && parent?.kind == ROW
            val outerW =
                when {
                    rowWeighted -> boxMaxW
                    width >= 0 -> min(width, boxMaxW)
                    width == FILL && boxMaxW != INFINITE ->
                        (boxMaxW * widthFraction.coerceIn(0f, 1f)).toInt()
                    else -> boxMaxW
                }
            if (outerW == INFINITE) INFINITE else max(0, outerW - paddingLeft - paddingRight)
        }
    if (this is TextNode) {
        if (needsShapingFor(innerAvailW, rtl)) {
            pendingShapeRtl = rtl
            out.add(this)
        }
        return
    }
    val childAvailW =
        if (kind == HSCROLL || scrollsHorizontally || placesOwnChildren) INFINITE else innerAvailW
    val dirty = e?.dirtyChildren
    if (isLinear && e != null && has(F_CHILDREN_CLEAN) && dirty != null) {
        for (i in 0 until dirty.size) dirty[i].collectTextToShape(out, childAvailW, rtl)
    } else {
        val list = children ?: return
        for (i in 0 until list.size) list[i].collectTextToShape(out, childAvailW, rtl)
    }
}

internal fun LNode.noteDirtyChild(child: LNode) {
    if (!has(F_CHILDREN_CLEAN)) return
    val e = ext()
    val list = e.dirtyChildren ?: ArrayList<LNode>(4).also { e.dirtyChildren = it }
    for (c in list) if (c === child) return
    if (list.size >= MAX_DIRTY_CHILDREN) {
        set(F_CHILDREN_CLEAN, false)
        list.clear()
        return
    }
    list.add(child)
}

/** Returns false (nothing done that matters) when a full measure is needed. */
private fun LNode.remeasureDirtyChildren(maxWidth: Int, exactWidth: Boolean): Boolean {
    val e = extOrNull ?: return false
    val list = e.dirtyChildren
    // Weighted children share the leftover height, and intrinsic sizing derives inner bounds
    // from children's intrinsics: any child change can alter the container's own inner
    // width/height.
    if (
        !has(F_CHILDREN_CLEAN) ||
            list == null ||
            list.isEmpty() ||
            has(F_HIDDEN) ||
            has(F_WEIGHTED_CHILDREN) ||
            has(F_HAS_INTRINSIC)
    )
        return false
    val innerMaxW =
        if (e.layoutChain != null) {
            e.lastInnerMaxW
        } else {
            val boxMaxW = boxMax(maxWidth, marginLeft + marginRight)
            val outerW =
                when {
                    exactWidth -> boxMaxW
                    width >= 0 -> min(width, boxMaxW)
                    else -> boxMaxW
                }
            max(0, outerW - paddingLeft - paddingRight)
        }
    for (c in list) {
        if (c.parent !== this) return false
        val w = c.measuredWidth
        val h = c.measuredHeight
        c.measure(innerMaxW, INFINITE)
        if (c.measuredWidth != w || c.measuredHeight != h) return false // others move: full pass
    }
    // Same sizes: every position is unchanged; lay out the insides of the changed children
    // only.
    for (c in list) c.place()
    list.clear()
    return true
}

/**
 * Whether this column currently has weighted or height-filling children (disabling the O(k)
 * incremental linear relayout shortcut). Exposed internally for layout invariant tests.
 */
internal val LNode.hasWeightedChildren: Boolean
    get() = has(F_WEIGHTED_CHILDREN)

/**
 * Whether this node fills its incoming height (via `Modifier.fillMaxHeight()` or
 * `Modifier.fillMaxSize()`), walking any layout chain outer-to-inner so an outer fixed height,
 * `requiredHeight`, finite `heightIn(max = …)`, unbounded `wrapContentHeight`, or vertical
 * intrinsic size takes precedence over an inner fill.
 */
private fun LNode.fillsMaxHeight(): Boolean {
    val chain = extOrNull?.layoutChain ?: return height == FILL
    for (i in 0 until chain.size) {
        when (val op = chain[i]) {
            is LayoutOp.Size ->
                when {
                    op.height == FILL -> return true
                    op.height >= 0 -> return false
                }
            is LayoutOp.RequiredSize -> if (op.height >= 0 || op.height == INFINITE) return false
            is LayoutOp.SizeIn ->
                if (op.maxHeight != UNSPECIFIED && op.maxHeight != INFINITE) return false
            is LayoutOp.WrapContent -> if (op.vertical && op.unbounded) return false
            is LayoutOp.Intrinsic -> if (!op.horizontal) return false
            else -> Unit // Pad / DynamicPad / DefaultMinSize / AspectRatio
        }
    }
    return false
}

/**
 * Effective pass-2 weight for [child] inside a [COLUMN] with incoming [maxHeight]: explicit
 * `Modifier.weight` wins; otherwise, when [maxHeight] is bounded, an unweighted child that fills
 * its height (`fillMaxHeight()` / `fillMaxSize()`) acts as `weight(1f)`.
 */
internal fun LNode.effectiveColumnWeight(child: LNode, maxHeight: Int): Float =
    when {
        maxHeight == INFINITE || child.isExcludedFromArrangement -> 0f
        child.weight > 0f -> child.weight
        child.fillsMaxHeight() -> 1f
        else -> 0f
    }

/**
 * A column's children get unbounded height, except weighted ones (`Modifier.weight`) and, when the
 * column's height is bounded, unweighted height-filling children (`fillMaxHeight()` /
 * `fillMaxSize()`, treated as implicit `weight(1f)`), which share what the others leave of a
 * bounded height: a child that fills its height takes its whole share, others at most theirs.
 */
internal fun LNode.measureColumn(list: ArrayList<LNode>?, maxWidth: Int, maxHeight: Int) {
    // Gaps (spacedBy) come out of the height first, so weighted children share what is left.
    // Region anchors and hidden/dormant children take no space and contribute no gaps.
    val spacing = extOrNull?.spacing ?: 0
    var gaps = 0
    if (spacing != 0 && list != null) {
        var visibleCount = 0
        for (i in 0 until list.size) {
            if (!list[i].isExcludedFromArrangement) visibleCount++
        }
        gaps = spacing * maxOf(0, visibleCount - 1)
    }
    var used = gaps
    var w = 0
    var totalWeight = 0f
    if (list != null) {
        val size = list.size
        for (i in 0 until size) {
            val c = list[i]
            val cw = effectiveColumnWeight(c, maxHeight)
            if (cw > 0f) {
                totalWeight += cw
                continue
            }
            c.measure(maxWidth, INFINITE)
            if (!c.isExcludedFromArrangement) {
                used += c.measuredHeight
                w = max(w, c.measuredWidth)
            }
        }
        if (totalWeight > 0f) {
            val remaining = max(0, maxHeight - used)
            for (i in 0 until size) {
                val c = list[i]
                val cw = effectiveColumnWeight(c, maxHeight)
                if (cw <= 0f) continue
                c.measure(maxWidth, (remaining * (cw / totalWeight)).toInt())
                used += c.measuredHeight
                w = max(w, c.measuredWidth)
            }
        }
    }
    set(
        F_WEIGHTED_CHILDREN,
        totalWeight > 0f,
    ) // a flag: a column without NodeExt must remember it too
    contentWidth = w
    contentHeight = used
}

internal fun LNode.measureRow(list: ArrayList<LNode>?, maxWidth: Int, maxHeight: Int) {
    // Gaps (spacedBy) come out of the width first, so weighted children share what is left.
    // Region anchors and hidden/dormant children take no space and contribute no gaps.
    val spacing = extOrNull?.spacing ?: 0
    var gaps = 0
    if (spacing != 0 && list != null) {
        var visibleCount = 0
        for (i in 0 until list.size) {
            val c = list[i]
            if (!c.isAnchor && !c.has(F_HIDDEN) && !c.has(F_DORMANT)) visibleCount++
        }
        gaps = spacing * maxOf(0, visibleCount - 1)
    }
    var used = gaps
    var totalWeight = 0f
    var h = 0
    if (list != null) {
        val size = list.size
        for (i in 0 until size) {
            val c = list[i]
            if (
                c.weight > 0f &&
                    maxWidth != INFINITE &&
                    !c.isAnchor &&
                    !c.has(F_HIDDEN) &&
                    !c.has(F_DORMANT)
            ) {
                totalWeight += c.weight
                continue
            }
            c.measure(
                if (maxWidth == INFINITE) INFINITE else max(0, maxWidth - used),
                maxHeight,
            )
            used += c.measuredWidth
            h = max(h, c.measuredHeight)
        }
        if (totalWeight > 0f) {
            val remaining = max(0, maxWidth - used)
            for (i in 0 until size) {
                val c = list[i]
                if (c.weight <= 0f || c.isAnchor || c.has(F_HIDDEN) || c.has(F_DORMANT)) continue
                c.measure(
                    (remaining * (c.weight / totalWeight)).toInt(),
                    maxHeight,
                    exactWidth = !c.has(F_WEIGHT_WRAP),
                )
                used += c.measuredWidth
                h = max(h, c.measuredHeight)
            }
        }
    }
    contentWidth = used
    contentHeight = h
}
