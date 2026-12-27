package crow.ui.node

import crow.ui.node.LNode.Companion.FILL
import crow.ui.node.LNode.Companion.F_DORMANT
import crow.ui.node.LNode.Companion.F_HIDDEN
import crow.ui.node.LNode.Companion.F_LAYOUT_DIRTY
import crow.ui.node.LNode.Companion.INFINITE
import crow.ui.node.LNode.Companion.INTRINSIC_CACHE_EMPTY
import crow.ui.node.LNode.Companion.UNSPECIFIED
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Answers minimum/maximum width or height queries without laying out the subtree or mutating
// measure/draw state. Results are cached on layout-clean nodes only (see
// NodeExt.intrinsicCache).

internal fun LNode.clearIntrinsicCache() {
    val cache = extOrNull?.intrinsicCache ?: return
    cache[0] = INTRINSIC_CACHE_EMPTY
    cache[2] = INTRINSIC_CACHE_EMPTY
    cache[4] = INTRINSIC_CACHE_EMPTY
    cache[6] = INTRINSIC_CACHE_EMPTY
}

/** Minimum width (px) at which this node can still render its content properly given [height]. */
internal fun LNode.minIntrinsicWidth(height: Int): Int =
    queryIntrinsic(horizontal = true, max = false, crossMax = height)

/** Natural preferred width (px) of this node without wrapping or clipping given [height]. */
internal fun LNode.maxIntrinsicWidth(height: Int): Int =
    queryIntrinsic(horizontal = true, max = true, crossMax = height)

/** Minimum height (px) at which this node can still render its content properly given [width]. */
internal fun LNode.minIntrinsicHeight(width: Int): Int =
    queryIntrinsic(horizontal = false, max = false, crossMax = width)

/** Natural preferred height (px) of this node given [width]. */
internal fun LNode.maxIntrinsicHeight(width: Int): Int =
    queryIntrinsic(horizontal = false, max = true, crossMax = width)

private fun LNode.queryIntrinsic(horizontal: Boolean, max: Boolean, crossMax: Int): Int {
    if (has(F_DORMANT) || has(F_HIDDEN) || isAnchor) return 0
    activeMountProbe?.onIntrinsicQuery(this)
    val cross = if (crossMax == INFINITE) INFINITE else max(0, crossMax)
    val slot = (if (horizontal) 0 else 2) + (if (max) 1 else 0)
    val clean = !has(F_LAYOUT_DIRTY)
    if (clean) {
        val cache = extOrNull?.intrinsicCache
        if (cache != null && cache[slot * 2] == cross) return cache[slot * 2 + 1]
    }
    val chain = extOrNull?.layoutChain
    val result =
        if (chain != null) {
                intrinsicChain(chain, 0, horizontal, max, cross)
            } else {
                intrinsicFlat(horizontal, max, cross)
            }
            .coerceAtLeast(0)
    if (clean) {
        val e = ext()
        val cache =
            e.intrinsicCache ?: IntArray(8) { INTRINSIC_CACHE_EMPTY }.also { e.intrinsicCache = it }
        cache[slot * 2] = cross
        cache[slot * 2 + 1] = result
    }
    return result
}

private fun LNode.intrinsicFlat(horizontal: Boolean, max: Boolean, crossMax: Int): Int {
    val mW = marginLeft + marginRight
    val mH = marginTop + marginBottom
    val pW = paddingLeft + paddingRight
    val pH = paddingTop + paddingBottom
    return if (horizontal) {
        if (width >= 0) {
            mW + width
        } else {
            val boxCrossH = if (crossMax == INFINITE) INFINITE else max(0, crossMax - mH)
            val outerH = if (height >= 0) min(height, boxCrossH) else boxCrossH
            val innerCrossH = if (outerH == INFINITE) INFINITE else max(0, outerH - pH)
            mW + pW + intrinsicContentWidth(max, innerCrossH)
        }
    } else {
        if (height >= 0) {
            mH + height
        } else {
            val boxCrossW = if (crossMax == INFINITE) INFINITE else max(0, crossMax - mW)
            val outerW =
                when {
                    width >= 0 -> min(width, boxCrossW)
                    width == FILL && boxCrossW != INFINITE -> (boxCrossW * widthFraction).toInt()
                    else -> boxCrossW
                }
            val innerCrossW = if (outerW == INFINITE) INFINITE else max(0, outerW - pW)
            mH + pH + intrinsicContentHeight(max, innerCrossW)
        }
    }
}

internal fun LNode.intrinsicChain(
    chain: ArrayList<LayoutOp>,
    index: Int,
    horizontal: Boolean,
    max: Boolean,
    crossMax: Int,
): Int {
    if (index >= chain.size) {
        return if (horizontal) intrinsicContentWidth(max, crossMax)
        else intrinsicContentHeight(max, crossMax)
    }
    return when (val op = chain[index]) {
        is LayoutOp.Pad -> {
            val mainPad = if (horizontal) op.left + op.right else op.top + op.bottom
            val crossPad = if (horizontal) op.top + op.bottom else op.left + op.right
            val innerCross = if (crossMax == INFINITE) INFINITE else max(0, crossMax - crossPad)
            mainPad + intrinsicChain(chain, index + 1, horizontal, max, innerCross)
        }
        is LayoutOp.DynamicPad -> {
            val p = op.pad
            val mainPad = if (horizontal) p.left + p.right else p.top + p.bottom
            val crossPad = if (horizontal) p.top + p.bottom else p.left + p.right
            val innerCross = if (crossMax == INFINITE) INFINITE else max(0, crossMax - crossPad)
            mainPad + intrinsicChain(chain, index + 1, horizontal, max, innerCross)
        }
        is LayoutOp.Size -> {
            if (horizontal) {
                if (op.width >= 0) {
                    op.width
                } else {
                    val innerCross = if (op.height >= 0) min(op.height, crossMax) else crossMax
                    intrinsicChain(chain, index + 1, true, max, innerCross)
                }
            } else {
                if (op.height >= 0) {
                    op.height
                } else {
                    val innerCross =
                        when {
                            op.width >= 0 -> min(op.width, crossMax)
                            op.width == FILL && crossMax != INFINITE ->
                                (crossMax * op.widthFraction).toInt()
                            else -> crossMax
                        }
                    intrinsicChain(chain, index + 1, false, max, innerCross)
                }
            }
        }
        is LayoutOp.SizeIn -> {
            val mainMax = if (horizontal) op.maxWidth else op.maxHeight
            val mainMin = if (horizontal) op.minWidth else op.minHeight
            val crossCap = if (horizontal) op.maxHeight else op.maxWidth
            val tMax = if (mainMax == UNSPECIFIED) INFINITE else mainMax
            val tMin = if (mainMin == UNSPECIFIED || mainMin == INFINITE) 0 else min(mainMin, tMax)
            if (tMin == tMax && tMax != INFINITE) {
                tMax
            } else {
                val innerCross = if (crossCap == UNSPECIFIED) crossMax else min(crossMax, crossCap)
                intrinsicChain(chain, index + 1, horizontal, max, innerCross).coerceIn(tMin, tMax)
            }
        }
        is LayoutOp.DefaultMinSize -> {
            val minBound = if (horizontal) op.minWidth else op.minHeight
            val resolvedMin = if (minBound == UNSPECIFIED || minBound == INFINITE) 0 else minBound
            max(intrinsicChain(chain, index + 1, horizontal, max, crossMax), resolvedMin)
        }
        is LayoutOp.RequiredSize -> {
            val mainVal = if (horizontal) op.width else op.height
            if (mainVal >= 0 && mainVal != INFINITE) {
                mainVal
            } else {
                val crossVal = if (horizontal) op.height else op.width
                val innerCross =
                    when {
                        crossVal == INFINITE -> INFINITE
                        crossVal >= 0 -> crossVal
                        else -> crossMax
                    }
                intrinsicChain(chain, index + 1, horizontal, max, innerCross)
            }
        }
        is LayoutOp.WrapContent -> {
            val crossUnbounded = op.unbounded && if (horizontal) op.vertical else op.horizontal
            val innerCross = if (crossUnbounded) INFINITE else crossMax
            intrinsicChain(chain, index + 1, horizontal, max, innerCross)
        }
        is LayoutOp.AspectRatio -> {
            if (crossMax >= 0 && crossMax != INFINITE) {
                if (horizontal) (crossMax * op.ratio).roundToInt()
                else (crossMax / op.ratio).roundToInt()
            } else {
                intrinsicChain(chain, index + 1, horizontal, max, INFINITE)
            }
        }
        is LayoutOp.Intrinsic -> {
            val effectiveMax = if (op.horizontal == horizontal) op.max else max
            intrinsicChain(chain, index + 1, horizontal, effectiveMax, crossMax)
        }
    }
}

internal fun LNode.intrinsicMaxChildWidth(
    list: ArrayList<LNode>,
    max: Boolean,
    maxHeight: Int,
): Int {
    var best = 0
    for (i in 0 until list.size) {
        val c = list[i]
        if (c.isExcludedFromArrangement) continue
        val w = if (max) c.maxIntrinsicWidth(maxHeight) else c.minIntrinsicWidth(maxHeight)
        if (w > best) best = w
    }
    return best
}

internal fun LNode.intrinsicMaxChildHeight(
    list: ArrayList<LNode>,
    max: Boolean,
    maxWidth: Int,
): Int {
    var best = 0
    for (i in 0 until list.size) {
        val c = list[i]
        if (c.isExcludedFromArrangement) continue
        val h = if (max) c.maxIntrinsicHeight(maxWidth) else c.minIntrinsicHeight(maxWidth)
        if (h > best) best = h
    }
    return best
}

internal fun LNode.intrinsicSumChildWidth(
    list: ArrayList<LNode>,
    max: Boolean,
    maxHeight: Int,
): Int {
    var sum = 0
    for (i in 0 until list.size) {
        val c = list[i]
        if (c.isExcludedFromArrangement) continue
        sum += if (max) c.maxIntrinsicWidth(maxHeight) else c.minIntrinsicWidth(maxHeight)
    }
    return sum
}

internal fun LNode.intrinsicSumChildHeight(
    list: ArrayList<LNode>,
    max: Boolean,
    maxWidth: Int,
): Int {
    var sum = 0
    for (i in 0 until list.size) {
        val c = list[i]
        if (c.isExcludedFromArrangement) continue
        sum += if (max) c.maxIntrinsicHeight(maxWidth) else c.minIntrinsicHeight(maxWidth)
    }
    return sum
}

/**
 * Main-axis intrinsic sum for [ROW][LNode.ROW] and [COLUMN][LNode.COLUMN], matching Compose's
 * weighted intrinsic rule: `fixed + (weightUnitSpace * totalWeight).roundToInt() + gaps`, where
 * `weightUnitSpace` is the maximum of `(childIntrinsic / child.weight).roundToInt()` across all
 * `weight > 0f` children (including `weight(fill = false)` children, matching
 * `measureRow`/`measureColumn`).
 */
internal fun LNode.intrinsicMainSum(
    list: ArrayList<LNode>,
    horizontal: Boolean,
    max: Boolean,
    crossMax: Int,
): Int {
    val spacing = extOrNull?.spacing ?: 0
    var visibleCount = 0
    var fixedSpace = 0
    var weightUnitSpace = 0
    var totalWeight = 0f
    for (i in 0 until list.size) {
        val c = list[i]
        if (c.isExcludedFromArrangement) continue
        visibleCount++
        val size =
            if (horizontal) {
                if (max) c.maxIntrinsicWidth(crossMax) else c.minIntrinsicWidth(crossMax)
            } else {
                if (max) c.maxIntrinsicHeight(crossMax) else c.minIntrinsicHeight(crossMax)
            }
        val w = if (horizontal) c.weight else effectiveColumnWeight(c, 0)
        if (w > 0f) {
            totalWeight += w
            val unit = (size / w).roundToInt()
            if (unit > weightUnitSpace) weightUnitSpace = unit
        } else {
            fixedSpace += size
        }
    }
    if (visibleCount == 0) return 0
    val gaps = spacing * (visibleCount - 1)
    return fixedSpace + (weightUnitSpace * totalWeight).roundToInt() + gaps
}

/**
 * Cross-axis intrinsic height for [ROW][LNode.ROW] given [maxWidth], allocating nothing: pass 1
 * measures fixed children against the running remaining width and totals weights; pass 2 assigns
 * each weighted child (including `weight(fill = false)`) its proportional share of what remains.
 */
internal fun LNode.intrinsicRowHeight(list: ArrayList<LNode>, max: Boolean, maxWidth: Int): Int {
    if (maxWidth == INFINITE) return intrinsicMaxChildHeight(list, max, INFINITE)
    var visibleCount = 0
    for (i in 0 until list.size) if (!list[i].isExcludedFromArrangement) visibleCount++
    if (visibleCount == 0) return 0
    val gaps = (extOrNull?.spacing ?: 0) * (visibleCount - 1)
    var used = gaps
    var totalWeight = 0f
    var best = 0
    for (i in 0 until list.size) {
        val c = list[i]
        if (c.isExcludedFromArrangement) continue
        if (c.weight > 0f) {
            totalWeight += c.weight
            continue
        }
        val avail = max(0, maxWidth - used)
        val w = min(c.maxIntrinsicWidth(INFINITE), avail)
        used += w
        val h = if (max) c.maxIntrinsicHeight(w) else c.minIntrinsicHeight(w)
        if (h > best) best = h
    }
    if (totalWeight > 0f) {
        val remaining = max(0, maxWidth - used)
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.weight <= 0f || c.isExcludedFromArrangement) continue
            val share = (remaining * (c.weight / totalWeight)).toInt()
            val h = if (max) c.maxIntrinsicHeight(share) else c.minIntrinsicHeight(share)
            if (h > best) best = h
        }
    }
    return best
}

/**
 * Cross-axis intrinsic width for [COLUMN][LNode.COLUMN] given [maxHeight], matching
 * [measureColumn]: unweighted non-filling children receive `INFINITE` height, while weighted
 * children and unweighted height-filling children split the remaining height proportionally.
 */
internal fun LNode.intrinsicColumnWidth(list: ArrayList<LNode>, max: Boolean, maxHeight: Int): Int {
    if (maxHeight == INFINITE) return intrinsicMaxChildWidth(list, max, INFINITE)
    var visibleCount = 0
    var totalWeight = 0f
    for (i in 0 until list.size) {
        val c = list[i]
        if (c.isExcludedFromArrangement) continue
        visibleCount++
        totalWeight += effectiveColumnWeight(c, maxHeight)
    }
    if (visibleCount == 0) return 0
    if (totalWeight <= 0f) return intrinsicMaxChildWidth(list, max, INFINITE)
    val gaps = (extOrNull?.spacing ?: 0) * (visibleCount - 1)
    var used = gaps
    var best = 0
    for (i in 0 until list.size) {
        val c = list[i]
        if (c.isExcludedFromArrangement || effectiveColumnWeight(c, maxHeight) > 0f) continue
        used += c.maxIntrinsicHeight(INFINITE)
        val w = if (max) c.maxIntrinsicWidth(INFINITE) else c.minIntrinsicWidth(INFINITE)
        if (w > best) best = w
    }
    val remaining = max(0, maxHeight - used)
    for (i in 0 until list.size) {
        val c = list[i]
        val cw = effectiveColumnWeight(c, maxHeight)
        if (cw <= 0f) continue
        val share = (remaining * (cw / totalWeight)).toInt()
        val w = if (max) c.maxIntrinsicWidth(share) else c.minIntrinsicWidth(share)
        if (w > best) best = w
    }
    return best
}
