package crow.ui.node

import kotlin.math.max

/**
 * Multi-line flow container backing [crow.ui.FlowRow] (`horizontal = true`) and
 * [crow.ui.FlowColumn] (`horizontal = false`).
 *
 * Measures children in order and wraps onto a new line whenever adding the next visible child would
 * exceed the available main-axis space or `maxItemsInEachLine`. Region anchors and hidden or
 * dormant children are still measured (so `Loading` regions work) but take no space, trigger no
 * wraps, and contribute no gaps.
 */
@PublishedApi
internal class FlowNode
@PublishedApi
internal constructor(
    private val horizontal: Boolean,
    private val mainArrangement: Int,
    private val mainSpacing: Int,
    private val crossArrangement: Int,
    private val crossSpacing: Int,
    private val itemCrossAlign: Int,
    private val maxItemsInEachLine: Int,
) : LNode(BOX) {
    init {
        require(maxItemsInEachLine > 0) {
            "maxItemsInEachRow / maxItemsInEachColumn must be > 0 (was $maxItemsInEachLine)"
        }
    }

    override val placesOwnChildren: Boolean
        get() = true

    // Reusable per-line layout metadata (zero allocation in steady state).
    private var lineCount = 0
    private var lineStart = IntArray(4)
    private var lineEnd = IntArray(4)
    private var lineVisible = IntArray(4)
    private var lineMainSize = IntArray(4)
    private var lineCrossSize = IntArray(4)

    private fun ensureLineCapacity(needed: Int) {
        if (needed <= lineStart.size) return
        val newSize = max(needed, lineStart.size * 2)
        lineStart = lineStart.copyOf(newSize)
        lineEnd = lineEnd.copyOf(newSize)
        lineVisible = lineVisible.copyOf(newSize)
        lineMainSize = lineMainSize.copyOf(newSize)
        lineCrossSize = lineCrossSize.copyOf(newSize)
    }

    private fun recordLine(start: Int, end: Int, visible: Int, mainSize: Int, crossSize: Int) {
        val idx = lineCount++
        ensureLineCapacity(lineCount)
        lineStart[idx] = start
        lineEnd[idx] = end
        lineVisible[idx] = visible
        lineMainSize[idx] = mainSize
        lineCrossSize[idx] = crossSize
    }

    override fun intrinsicContentWidth(max: Boolean, maxHeight: Int): Int =
        if (horizontal) flowMain(max) else flowCross(max, maxHeight)

    override fun intrinsicContentHeight(max: Boolean, maxWidth: Int): Int =
        if (horizontal) flowCross(max, maxWidth) else flowMain(max)

    private fun flowMain(wantMax: Boolean): Int {
        val list = children ?: return 0
        if (!wantMax) {
            // Minimum main-axis size: every item can wrap onto its own line, so take the widest
            // child.
            var best = 0
            for (i in 0 until list.size) {
                val c = list[i]
                if (c.isExcludedFromArrangement) continue
                val itemMain =
                    if (horizontal) c.minIntrinsicWidth(INFINITE)
                    else c.minIntrinsicHeight(INFINITE)
                if (itemMain > best) best = itemMain
            }
            return best
        }
        var maxLineMain = 0
        var curMain = 0
        var curVisible = 0
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.isExcludedFromArrangement) continue
            val itemMain =
                if (horizontal) c.maxIntrinsicWidth(INFINITE) else c.maxIntrinsicHeight(INFINITE)
            if (curVisible >= maxItemsInEachLine) {
                if (curMain > maxLineMain) maxLineMain = curMain
                curMain = 0
                curVisible = 0
            }
            if (curVisible > 0) curMain += mainSpacing
            curMain += itemMain
            curVisible++
        }
        if (curMain > maxLineMain) maxLineMain = curMain
        return maxLineMain
    }

    private fun flowCross(wantMax: Boolean, mainMax: Int): Int {
        val list = children ?: return 0
        var totalCross = 0
        var lines = 0
        var curVisible = 0
        var curMain = 0
        var curCross = 0
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.isExcludedFromArrangement) continue
            val rawMain =
                if (horizontal) c.maxIntrinsicWidth(INFINITE) else c.maxIntrinsicHeight(INFINITE)
            val itemMain = if (mainMax == INFINITE) rawMain else minOf(rawMain, mainMax)
            val itemCross =
                if (horizontal) {
                    if (wantMax) c.maxIntrinsicHeight(mainMax) else c.minIntrinsicHeight(mainMax)
                } else {
                    if (wantMax) c.maxIntrinsicWidth(mainMax) else c.minIntrinsicWidth(mainMax)
                }
            if (curVisible > 0) {
                val nextMain = curMain + mainSpacing + itemMain
                if (
                    curVisible >= maxItemsInEachLine || (mainMax != INFINITE && nextMain > mainMax)
                ) {
                    if (lines > 0) totalCross += crossSpacing
                    totalCross += curCross
                    lines++
                    curVisible = 0
                    curMain = 0
                    curCross = 0
                }
            }
            if (curVisible > 0) curMain += mainSpacing
            curMain += itemMain
            if (itemCross > curCross) curCross = itemCross
            curVisible++
        }
        if (curVisible > 0) {
            if (lines > 0) totalCross += crossSpacing
            totalCross += curCross
        }
        return totalCross
    }

    override fun measureContent(maxWidth: Int, maxHeight: Int) {
        val list = children
        lineCount = 0
        if (list == null || list.isEmpty()) {
            contentWidth = 0
            contentHeight = 0
            return
        }

        val mainMax = if (horizontal) maxWidth else maxHeight
        var curStart = 0
        var curVisible = 0
        var curMain = 0
        var curCross = 0

        for (i in 0 until list.size) {
            val c = list[i]
            c.measure(maxWidth, maxHeight)
            if (c.isExcludedFromArrangement) continue

            val itemMain = if (horizontal) c.measuredWidth else c.measuredHeight
            val itemCross = if (horizontal) c.measuredHeight else c.measuredWidth

            if (curVisible > 0) {
                val nextMain = curMain + mainSpacing + itemMain
                if (
                    curVisible >= maxItemsInEachLine || (mainMax != INFINITE && nextMain > mainMax)
                ) {
                    recordLine(curStart, i, curVisible, curMain, curCross)
                    curStart = i
                    curVisible = 0
                    curMain = 0
                    curCross = 0
                }
            }

            if (curVisible > 0) curMain += mainSpacing
            curMain += itemMain
            if (itemCross > curCross) curCross = itemCross
            curVisible++
        }

        if (curVisible > 0) {
            recordLine(curStart, list.size, curVisible, curMain, curCross)
        }

        var maxLineMain = 0
        var totalCross = 0
        for (l in 0 until lineCount) {
            if (lineMainSize[l] > maxLineMain) maxLineMain = lineMainSize[l]
            totalCross += lineCrossSize[l]
        }
        if (lineCount > 1) totalCross += crossSpacing * (lineCount - 1)

        if (horizontal) {
            contentWidth = maxLineMain
            contentHeight = totalCross
        } else {
            contentWidth = totalCross
            contentHeight = maxLineMain
        }
    }

    override fun placeCustomChildren(left: Int, top: Int) {
        val list = children ?: return
        val rtl = currentPlaceRtl
        val innerW = measuredWidth - left - contentInsetRight
        val innerH = measuredHeight - top - contentInsetBottom

        if (lineCount == 0) {
            for (c in list) {
                c.moveTo(left, top)
                c.placeInternal(rtl)
            }
            return
        }

        // Place any leading excluded children (anchors/hidden) before line 0.
        for (i in 0 until lineStart[0]) {
            val c = list[i]
            c.moveTo(left, top)
            c.placeInternal(rtl)
        }

        var totalCrossUsed = 0
        for (l in 0 until lineCount) totalCrossUsed += lineCrossSize[l]
        if (lineCount > 1) totalCrossUsed += crossSpacing * (lineCount - 1)

        if (horizontal) {
            val crossFree = max(0, innerH - totalCrossUsed)
            val crossLead = arrangeLead(crossArrangement, crossFree, lineCount)
            val crossBetween = arrangeBetween(crossArrangement, crossFree, lineCount)
            var cy = top + crossLead

            for (l in 0 until lineCount) {
                if (l > 0) cy += crossSpacing + crossBetween
                val lineH = lineCrossSize[l]
                val n = lineVisible[l]
                val mainFree = max(0, innerW - lineMainSize[l])
                val mainLead = arrangeLead(mainArrangement, mainFree, n)
                val mainBetween = arrangeBetween(mainArrangement, mainFree, n)
                var cx = if (rtl) left + innerW - mainLead else left + mainLead
                var placed = 0

                for (i in lineStart[l] until lineEnd[l]) {
                    val c = list[i]
                    if (c.isExcludedFromArrangement) {
                        c.moveTo(cx, cy)
                        c.placeInternal(rtl)
                        continue
                    }
                    if (placed > 0) {
                        if (rtl) cx -= mainSpacing + mainBetween
                        else cx += mainSpacing + mainBetween
                    }
                    val alignCode =
                        c.childAlignVerticalOverride.takeIf { it != ALIGN_UNSET } ?: itemCrossAlign
                    val itemY = cy + alignOffsetY(alignCode, c.measuredHeight, lineH)
                    if (rtl) {
                        cx -= c.measuredWidth
                        c.moveTo(cx, itemY)
                    } else {
                        c.moveTo(cx, itemY)
                        cx += c.measuredWidth
                    }
                    placed++
                    c.placeInternal(rtl)
                }
                cy += lineH
            }
        } else {
            val crossFree = max(0, innerW - totalCrossUsed)
            val crossLead = arrangeLead(crossArrangement, crossFree, lineCount)
            val crossBetween = arrangeBetween(crossArrangement, crossFree, lineCount)
            var cx = if (rtl) left + innerW - crossLead else left + crossLead

            for (l in 0 until lineCount) {
                if (l > 0) {
                    if (rtl) cx -= crossSpacing + crossBetween
                    else cx += crossSpacing + crossBetween
                }
                val lineW = lineCrossSize[l]
                if (rtl) cx -= lineW
                val n = lineVisible[l]
                val mainFree = max(0, innerH - lineMainSize[l])
                val mainLead = arrangeLead(mainArrangement, mainFree, n)
                val mainBetween = arrangeBetween(mainArrangement, mainFree, n)
                var cy = top + mainLead
                var placed = 0

                for (i in lineStart[l] until lineEnd[l]) {
                    val c = list[i]
                    if (c.isExcludedFromArrangement) {
                        c.moveTo(cx, cy)
                        c.placeInternal(rtl)
                        continue
                    }
                    if (placed > 0) cy += mainSpacing + mainBetween
                    val alignCode =
                        c.childAlignHorizontalOverride.takeIf { it != ALIGN_UNSET }
                            ?: itemCrossAlign
                    val itemX = cx + alignOffsetX(alignCode, c.measuredWidth, lineW, rtl)
                    c.moveTo(itemX, cy)
                    cy += c.measuredHeight
                    placed++
                    c.placeInternal(rtl)
                }
                if (!rtl) cx += lineW
            }
        }
    }
}
