package crow.ui.node

import crow.ui.node.LNode.Companion.ALIGN_UNSET
import crow.ui.node.LNode.Companion.ARRANGE_START
import crow.ui.node.LNode.Companion.COLUMN
import crow.ui.node.LNode.Companion.F_DIR_EXPLICIT
import crow.ui.node.LNode.Companion.F_DORMANT
import crow.ui.node.LNode.Companion.F_DRAWN
import crow.ui.node.LNode.Companion.F_LAYOUT_DIRTY
import crow.ui.node.LNode.Companion.F_NEEDS_PLACE
import crow.ui.node.LNode.Companion.F_SCROLL_HORIZONTAL
import crow.ui.node.LNode.Companion.F_SCROLL_VERTICAL
import crow.ui.node.LNode.Companion.F_SIZE_CHANGED
import crow.ui.node.LNode.Companion.F_SUBTREE_GLOBAL_POS
import crow.ui.node.LNode.Companion.HSCROLL
import crow.ui.node.LNode.Companion.LAZY
import crow.ui.node.LNode.Companion.ROW
import crow.ui.node.LNode.Companion.SCROLL
import crow.ui.node.LNode.Companion.TEXT_FIELD
import crow.ui.node.LNode.Companion.alignOffsetX
import crow.ui.node.LNode.Companion.alignOffsetY
import crow.ui.node.LNode.Companion.arrangeBetween
import crow.ui.node.LNode.Companion.arrangeLead
import crow.ui.node.LNode.Companion.currentPlaceNode
import crow.ui.node.LNode.Companion.currentPlaceRtl
import crow.ui.node.LNode.Companion.measuringDepth
import crow.ui.node.LNode.Companion.placingDepth
import kotlin.math.max

// The place pass, and the size and position callbacks that run after it.

private var dispatchingCallbacks = false
internal val pendingSizeChanges = ArrayList<LNode>()
internal val pendingPlaced = ArrayList<LNode>()
internal val pendingGlobalPos = ArrayList<LNode>()
private val dispatchBatch = ArrayList<LNode>()
private val globalPosScratch = IntArray(2)

internal fun LNode.addOnSizeChanged(
    callback: (width: Int, height: Int) -> Unit,
    owner: crow.signals.Owner?,
) {
    val e = ext()
    val own = e.adoptHandlerOwner(owner)
    val bound: (Int, Int) -> Unit =
        if (own == null) callback else { w, h -> runOwned(own) { callback(w, h) } }
    val prev = e.onSizeChanged
    e.onSizeChanged =
        if (prev == null) bound
        else
            { w, h ->
                prev(w, h)
                bound(w, h)
            }
}

internal fun LNode.addOnPlaced(
    callback: (x: Int, y: Int, width: Int, height: Int) -> Unit,
    owner: crow.signals.Owner?,
) {
    val e = ext()
    val own = e.adoptHandlerOwner(owner)
    val bound: (Int, Int, Int, Int) -> Unit =
        if (own == null) callback else { px, py, w, h -> runOwned(own) { callback(px, py, w, h) } }
    val prev = e.onPlaced
    e.onPlaced =
        if (prev == null) bound
        else
            { px, py, w, h ->
                prev(px, py, w, h)
                bound(px, py, w, h)
            }
}

internal fun LNode.addOnGloballyPositioned(
    callback: (rootX: Int, rootY: Int, width: Int, height: Int) -> Unit,
    owner: crow.signals.Owner?,
) {
    val e = ext()
    val own = e.adoptHandlerOwner(owner)
    val bound: (Int, Int, Int, Int) -> Unit =
        if (own == null) callback else { rx, ry, w, h -> runOwned(own) { callback(rx, ry, w, h) } }
    val prev = e.onGloballyPositioned
    e.onGloballyPositioned =
        if (prev == null) bound
        else
            { rx, ry, w, h ->
                prev(rx, ry, w, h)
                bound(rx, ry, w, h)
            }
    if (prev == null) markSubtreeHasGlobalPos()
}

internal fun LNode.markSubtreeHasGlobalPos() {
    var n: LNode? = this
    while (n != null && !n.has(F_SUBTREE_GLOBAL_POS)) {
        n.set(F_SUBTREE_GLOBAL_POS, true)
        n = n.parent
    }
}

internal fun LNode.queuePlaced() {
    for (i in 0 until pendingPlaced.size) if (pendingPlaced[i] === this) return
    pendingPlaced.add(this)
}

private fun LNode.queueGlobalPosition() {
    for (i in 0 until pendingGlobalPos.size) if (pendingGlobalPos[i] === this) return
    pendingGlobalPos.add(this)
}

/**
 * Queues every non-dormant descendant (and optionally [includeSelf]) with an [onGloballyPositioned]
 * callback, pruning subtrees with no listeners. Returns true if any listener still exists in this
 * subtree (used to lazily clear [F_SUBTREE_GLOBAL_POS] after removals).
 */
internal fun LNode.queueSubtreeGlobalPositions(includeSelf: Boolean): Boolean {
    if (!has(F_SUBTREE_GLOBAL_POS)) return false
    if (has(F_DORMANT)) return true
    var any = false
    if (extOrNull?.onGloballyPositioned != null) {
        any = true
        if (includeSelf) queueGlobalPosition()
    }
    val list = children
    if (list != null) {
        for (i in 0 until list.size) {
            val c = list[i]
            if (c.has(F_SUBTREE_GLOBAL_POS) && c.queueSubtreeGlobalPositions(includeSelf = true)) {
                any = true
            }
        }
    }
    if (!any) set(F_SUBTREE_GLOBAL_POS, false)
    return any
}

internal fun LNode.notifyScrollGlobalPositions() {
    if (!has(F_SUBTREE_GLOBAL_POS)) return
    queueSubtreeGlobalPositions(includeSelf = false)
    if (measuringDepth == 0 && placingDepth == 0 && pendingGlobalPos.isNotEmpty()) {
        dispatchLayoutCallbacks()
    }
}

/** Positions children (relative to this node). Only descends into re-measured subtrees. */
internal fun LNode.place() {
    placeInternal(effectiveRtl())
}

internal fun LNode.placeInternal(parentRtl: Boolean) {
    val rtl = if (has(F_DIR_EXPLICIT)) extOrNull?.explicitRtl == true else parentRtl
    placingDepth++
    val prevNode = currentPlaceNode
    val prevRtl = currentPlaceRtl
    currentPlaceNode = this
    currentPlaceRtl = rtl
    try {
        if (!has(F_NEEDS_PLACE)) return
        set(F_NEEDS_PLACE, false)
        activeMountProbe?.onPlaceExecuted(this)
        if (!has(F_DORMANT)) {
            val eSelf = extOrNull
            if (eSelf != null) {
                if (eSelf.onPlaced != null) queuePlaced()
                if (eSelf.onGloballyPositioned != null) queueGlobalPosition()
            }
        }
        val list = children
        if (
            list == null &&
                !placesOwnChildren &&
                !has(F_SCROLL_VERTICAL) &&
                !has(F_SCROLL_HORIZONTAL)
        ) {
            return
        }
        val left = contentInsetLeft
        val top = contentInsetTop
        val right = contentInsetRight
        val bottom = contentInsetBottom
        val innerW = measuredWidth - left - right
        val innerH = measuredHeight - top - bottom
        if (list == null) {
            if (placesOwnChildren) placeCustomChildren(left, top)
        } else
            when (kind) {
                ROW -> {
                    val e = extOrNull
                    val spacing = e?.spacing ?: 0
                    val arrangement = e?.arrangement ?: ARRANGE_START
                    val lead: Int
                    val between: Int
                    if (arrangement == ARRANGE_START) {
                        lead = 0
                        between = 0
                    } else {
                        var visibleCount = 0
                        var used = 0
                        for (i in 0 until list.size) {
                            val c = list[i]
                            if (!c.isExcludedFromArrangement) {
                                visibleCount++
                                used += c.measuredWidth
                            }
                        }
                        used += spacing * maxOf(0, visibleCount - 1)
                        val free = maxOf(0, innerW - used)
                        lead = arrangeLead(arrangement, free, visibleCount)
                        between = arrangeBetween(arrangement, free, visibleCount)
                    }
                    var cx = if (rtl) left + innerW - lead else left + lead
                    var placedVisible = 0
                    for (i in 0 until list.size) {
                        val c = list[i]
                        if (c.isExcludedFromArrangement) {
                            c.moveTo(cx, top)
                            c.placeInternal(rtl)
                            continue
                        }
                        if (placedVisible > 0) {
                            if (rtl) cx -= spacing + between else cx += spacing + between
                        }
                        val alignCode =
                            c.extOrNull?.childAlignVertical?.takeIf { it != ALIGN_UNSET }
                                ?: contentAlignment
                        val cy = top + alignOffsetY(alignCode, c.measuredHeight, innerH)
                        if (rtl) {
                            cx -= c.measuredWidth
                            c.moveTo(cx, cy)
                        } else {
                            c.moveTo(cx, cy)
                            cx += c.measuredWidth
                        }
                        placedVisible++
                        c.placeInternal(rtl)
                    }
                }
                COLUMN -> {
                    val e = extOrNull
                    val spacing = e?.spacing ?: 0
                    val arrangement = e?.arrangement ?: ARRANGE_START
                    val lead: Int
                    val between: Int
                    if (arrangement == ARRANGE_START) {
                        lead = 0
                        between = 0
                    } else {
                        var visibleCount = 0
                        var used = 0
                        for (i in 0 until list.size) {
                            val c = list[i]
                            if (!c.isExcludedFromArrangement) {
                                visibleCount++
                                used += c.measuredHeight
                            }
                        }
                        used += spacing * maxOf(0, visibleCount - 1)
                        val free = maxOf(0, innerH - used)
                        lead = arrangeLead(arrangement, free, visibleCount)
                        between = arrangeBetween(arrangement, free, visibleCount)
                    }
                    var cy = top + lead
                    var placedVisible = 0
                    for (i in 0 until list.size) {
                        val c = list[i]
                        if (c.isExcludedFromArrangement) {
                            c.moveTo(left, cy)
                            c.placeInternal(rtl)
                            continue
                        }
                        if (placedVisible > 0) cy += spacing + between
                        val alignCode =
                            c.extOrNull?.childAlignHorizontal?.takeIf { it != ALIGN_UNSET }
                                ?: contentAlignment
                        val cx = left + alignOffsetX(alignCode, c.measuredWidth, innerW, rtl)
                        c.moveTo(cx, cy)
                        cy += c.measuredHeight
                        placedVisible++
                        c.placeInternal(rtl)
                    }
                }
                SCROLL -> {
                    var cy = top
                    for (i in 0 until list.size) {
                        val c = list[i]
                        c.moveTo(left, cy)
                        cy += c.measuredHeight
                        c.placeInternal(rtl)
                    }
                    val max = maxOf(0, cy + bottom - measuredHeight)
                    if (max != maxScrollY) {
                        ext().maxScrollY = max
                        if (scrollY > max) scrollY = max // content shrank (also notifies listener)
                        else extOrNull?.onScrollChange?.invoke(scrollY, max)
                    }
                }
                HSCROLL -> {
                    val totalW: Int
                    if (rtl) {
                        var cx = left + innerW
                        for (i in 0 until list.size) {
                            val c = list[i]
                            cx -= c.measuredWidth
                            c.moveTo(cx, top)
                            c.placeInternal(rtl)
                        }
                        totalW = left + innerW - cx
                    } else {
                        var cx = left
                        for (i in 0 until list.size) {
                            val c = list[i]
                            c.moveTo(cx, top)
                            cx += c.measuredWidth
                            c.placeInternal(rtl)
                        }
                        totalW = cx - left
                    }
                    val max = maxOf(0, totalW - innerW)
                    if (max != maxScrollX) {
                        ext().maxScrollX = max
                        if (scrollX > max) scrollX = max // content shrank (also notifies listener)
                        else extOrNull?.onScrollChange?.invoke(scrollX, max)
                    }
                }
                LAZY,
                TEXT_FIELD -> placeCustomChildren(left, top)
                else ->
                    if (placesOwnChildren) placeCustomChildren(left, top)
                    else
                        for (i in 0 until list.size) {
                            val c = list[i]
                            val alignCode =
                                c.extOrNull?.childAlignBox?.takeIf { it != ALIGN_UNSET }
                                    ?: contentAlignment
                            val cx = left + alignOffsetX(alignCode, c.measuredWidth, innerW, rtl)
                            val cy = top + alignOffsetY(alignCode, c.measuredHeight, innerH)
                            c.moveTo(cx, cy)
                            c.placeInternal(rtl)
                        }
            }
        if (has(F_SCROLL_VERTICAL) && kind != SCROLL) {
            val max = maxOf(0, contentHeight - innerH)
            if (max != maxScrollY) {
                ext().maxScrollY = max
                if (scrollY > max) scrollY = max
                else extOrNull?.onScrollChange?.invoke(scrollY, max)
            }
        }
        if (has(F_SCROLL_HORIZONTAL) && kind != HSCROLL) {
            val max = maxOf(0, contentWidth - innerW)
            if (max != maxScrollX) {
                ext().maxScrollX = max
                if (scrollX > max) scrollX = max
                else extOrNull?.onScrollChange?.invoke(scrollX, max)
            }
        }
    } finally {
        currentPlaceNode = prevNode
        currentPlaceRtl = prevRtl
        if (
            --placingDepth == 0 &&
                measuringDepth == 0 &&
                (pendingSizeChanges.isNotEmpty() ||
                    pendingPlaced.isNotEmpty() ||
                    pendingGlobalPos.isNotEmpty())
        ) {
            dispatchLayoutCallbacks()
        }
    }
}

/** Sets the position; a node that was already drawn and moves dirties its enclosing recording. */
internal fun LNode.moveTo(nx: Int, ny: Int) {
    if (nx == x && ny == y) return
    x = nx
    y = ny
    if (has(F_DRAWN)) markEnclosingDirty(this)
    if (!has(F_DORMANT)) {
        if (extOrNull?.onPlaced != null) queuePlaced()
        if (has(F_SUBTREE_GLOBAL_POS)) queueSubtreeGlobalPositions(includeSelf = true)
    }
}

internal fun dispatchLayoutCallbacks() {
    if (dispatchingCallbacks) return
    dispatchingCallbacks = true
    try {
        while (
            pendingSizeChanges.isNotEmpty() ||
                pendingPlaced.isNotEmpty() ||
                pendingGlobalPos.isNotEmpty()
        ) {
            if (pendingSizeChanges.isNotEmpty()) {
                dispatchBatch.clear()
                dispatchBatch.addAll(pendingSizeChanges)
                pendingSizeChanges.clear()
                for (i in 0 until dispatchBatch.size) {
                    val node = dispatchBatch[i]
                    node.set(F_SIZE_CHANGED, false)
                    val e = node.extOrNull ?: continue
                    val cb = e.onSizeChanged ?: continue
                    val w = e.pendingWidth
                    val h = e.pendingHeight
                    if (w != e.lastSizeWidth || h != e.lastSizeHeight) {
                        e.lastSizeWidth = w
                        e.lastSizeHeight = h
                        node.invokeHandler { cb(w, h) }
                        postRelayoutIfDirty(node)
                    }
                }
                dispatchBatch.clear()
            }
            if (pendingPlaced.isNotEmpty()) {
                dispatchBatch.clear()
                dispatchBatch.addAll(pendingPlaced)
                pendingPlaced.clear()
                for (i in 0 until dispatchBatch.size) {
                    val node = dispatchBatch[i]
                    if (node.has(F_DORMANT)) continue
                    val e = node.extOrNull ?: continue
                    val cb = e.onPlaced ?: continue
                    val s = e.placedStage
                    val bl = node.stageLeft(e, s)
                    val bt = node.stageTop(e, s)
                    val w = maxOf(0, node.stageRight(e, s) - bl)
                    val h = maxOf(0, node.stageBottom(e, s) - bt)
                    val px = node.x + node.offsetX + bl
                    val py = node.y + node.offsetY + bt
                    val rtl = node.effectiveRtl()
                    if (
                        px != e.lastPlacedX ||
                            py != e.lastPlacedY ||
                            w != e.lastPlacedW ||
                            h != e.lastPlacedH ||
                            rtl != e.lastPlacedRtl
                    ) {
                        e.lastPlacedX = px
                        e.lastPlacedY = py
                        e.lastPlacedW = w
                        e.lastPlacedH = h
                        e.lastPlacedRtl = rtl
                        node.invokeHandler { cb(px, py, w, h) }
                        postRelayoutIfDirty(node)
                    }
                }
                dispatchBatch.clear()
            }
            if (pendingGlobalPos.isNotEmpty()) {
                dispatchBatch.clear()
                dispatchBatch.addAll(pendingGlobalPos)
                pendingGlobalPos.clear()
                for (i in 0 until dispatchBatch.size) {
                    val node = dispatchBatch[i]
                    if (node.has(F_DORMANT)) continue
                    val e = node.extOrNull ?: continue
                    val cb = e.onGloballyPositioned ?: continue
                    val s = e.globalPosStage
                    val bl = node.stageLeft(e, s)
                    val bt = node.stageTop(e, s)
                    val w = maxOf(0, node.stageRight(e, s) - bl)
                    val h = maxOf(0, node.stageBottom(e, s) - bt)
                    node.positionInRoot(globalPosScratch)
                    val rx = globalPosScratch[0] + bl
                    val ry = globalPosScratch[1] + bt
                    if (
                        rx != e.lastGlobalX ||
                            ry != e.lastGlobalY ||
                            w != e.lastGlobalW ||
                            h != e.lastGlobalH
                    ) {
                        e.lastGlobalX = rx
                        e.lastGlobalY = ry
                        e.lastGlobalW = w
                        e.lastGlobalH = h
                        node.invokeHandler { cb(rx, ry, w, h) }
                        postRelayoutIfDirty(node)
                    }
                }
                dispatchBatch.clear()
            }
        }
    } finally {
        dispatchBatch.clear()
        dispatchingCallbacks = false
    }
}

private fun postRelayoutIfDirty(node: LNode) {
    val host = node.hostOf(node)
    if (host != null && host.hostIsLayoutRequested && host.hostRoot?.has(F_LAYOUT_DIRTY) == true) {
        host.hostPost {
            if (host.hostRoot?.has(F_LAYOUT_DIRTY) == true) {
                host.hostRequestLayoutOnce()
                host.hostInvalidateOnce()
            }
        }
    }
}
