package crow.ui.node

import crow.ui.node.LNode.Companion.F_BLOCKS_HITS
import crow.ui.node.LNode.Companion.F_CLIP
import crow.ui.node.LNode.Companion.F_DORMANT
import crow.ui.node.LNode.Companion.F_HIDDEN
import crow.ui.node.LNode.Companion.F_INERT_ANY
import crow.ui.node.LNode.Companion.F_SCROLL_DISABLED
import crow.ui.node.LNode.Companion.scratchPoint

// Finding the node under a point: taps, hovers, drags, scrolls and transforms, including expanded
// touch targets and layer clips.

private class HitCandidate {
    var node: LNode? = null
    var distSq: Long = Long.MAX_VALUE
    var localX: Int = 0
    var localY: Int = 0

    fun reset() {
        node = null
        distSq = Long.MAX_VALUE
        localX = 0
        localY = 0
    }
}

private val touchViewport = IntArray(4)
private val hitBoundsScratch = IntArray(4)
private val hitCandidate = HitCandidate()

/**
 * Minimum interactive touch target size in px (0 = no expansion; `Modifier.minimumTouchTarget`).
 */
internal val LNode.minTouchTargetPx: Int
    get() = extOrNull?.minTouchTargetPx ?: 0

internal fun LNode.setMinTouchTarget(px: Int) {
    if (px <= 0) return
    val e = ext()
    if (px > e.minTouchTargetPx) {
        e.minTouchTargetPx = px
        markSubtreeHasTouchExpansion()
        notifyAccessibilityChange()
    }
}

internal fun LNode.markSubtreeHasTouchExpansion() {
    var n: LNode? = this
    while (n != null) {
        val ne = n.ext()
        if (ne.subtreeTouchExpansion) break
        ne.subtreeTouchExpansion = true
        n = n.parent
    }
}

/** Writes this node's real hit box `[left, top, right, bottom]` in local coordinates into [out]. */
internal fun LNode.realHitBounds(out: IntArray, stage: Int = -1) {
    val e = extOrNull
    if (e?.layoutChain != null) {
        out[0] = stageLeft(e, stage)
        out[1] = stageTop(e, stage)
        out[2] = stageRight(e, stage)
        out[3] = stageBottom(e, stage)
    } else {
        out[0] = marginLeft
        out[1] = marginTop
        out[2] = measuredWidth - marginRight
        out[3] = measuredHeight - marginBottom
    }
}

/**
 * Writes this node's own box `[left, top, right, bottom]` in local coordinates into [out]: in a
 * layout chain, the surface that is the node to a user (its click, clip or background stage, in
 * that order) rather than the outer chain bounds, which include outer padding.
 */
internal fun LNode.ownBox(out: IntArray) {
    val e = extOrNull
    val stage =
        when {
            e?.layoutChain == null -> -1
            e.clickStage >= 0 -> e.clickStage
            e.clipStage >= 0 -> e.clipStage
            e.bgStage >= 0 -> e.bgStage
            else -> -1
        }
    realHitBounds(out, stage)
}

/**
 * Squared pixel distance from ([px], [py]) to this node's real hit box at [stage] if ([px], [py])
 * lies within its expanded touch target, or `-1L` if outside the expanded target.
 */
private fun LNode.expandedHitDistSq(px: Int, py: Int, stage: Int = -1): Long {
    val box = hitBoundsScratch
    realHitBounds(box, stage)
    val l = box[0]
    val t = box[1]
    val r = box[2]
    val b = box[3]
    if (px >= l && py >= t && px < r && py < b) return 0L
    val minPx = extOrNull?.minTouchTargetPx ?: 0
    if (minPx <= 0) return -1L
    var el = l
    var er = r
    val w = r - l
    if (w < minPx) {
        val extra = minPx - w
        val leftPad = extra / 2
        el -= leftPad
        er += extra - leftPad
    }
    var et = t
    var eb = b
    val h = b - t
    if (h < minPx) {
        val extra = minPx - h
        val topPad = extra / 2
        et -= topPad
        eb += extra - topPad
    }
    if (px < el || py < et || px >= er || py >= eb) return -1L
    val dx =
        when {
            px < l -> l - px
            px >= r -> px - (if (r > l) r - 1 else l)
            else -> 0
        }
    val dy =
        when {
            py < t -> t - py
            py >= b -> py - (if (b > t) b - 1 else t)
            else -> 0
        }
    return dx.toLong() * dx + dy.toLong() * dy
}

/**
 * True when ([px], [py]) is outside this node's outer box and no unclipped expanded descendant can
 * reach it.
 */
private fun LNode.prunedByBounds(px: Int, py: Int, e: NodeExt?): Boolean {
    val inBox =
        if (e?.layoutChain == null) {
            px >= marginLeft &&
                py >= marginTop &&
                px < measuredWidth - marginRight &&
                py < measuredHeight - marginBottom
        } else {
            px >= e.chainMinX && py >= e.chainMinY && px < e.chainMaxX && py < e.chainMaxY
        }
    if (!inBox) {
        if (has(F_CLIP) || isScrollContainer) return true
        if (e?.subtreeTouchExpansion != true) return true
    }
    return outsideLayerClip(px, py)
}

/**
 * The innermost node containing ([px], [py]) (in this node's coordinates) that matches [predicate],
 * or null; [local] receives the point in that node's coordinates. Respects
 * `Modifier.minimumTouchTarget`, resolving overlapping expanded areas to the nearest real bounds.
 */
internal fun LNode.nodeAt(
    px: Int,
    py: Int,
    local: IntArray,
    predicate: (LNode) -> Boolean,
): LNode? {
    val best = hitCandidate
    best.reset()
    nodeAtInternal(px, py, predicate, best)
    val winner = best.node ?: return null
    local[0] = best.localX
    local[1] = best.localY
    return winner
}

private fun LNode.nodeAtInternal(
    px: Int,
    py: Int,
    predicate: (LNode) -> Boolean,
    best: HitCandidate,
): Boolean {
    if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return false
    val e = extOrNull
    if (prunedByBounds(px, py, e)) return false
    var childMatched = false
    children?.let { list ->
        val offsetX = childScrollOffsetX
        val offsetY = if (offsetsChildrenY) scrollY else 0
        for (i in list.indices.reversed()) {
            val c = list[i]
            if (
                c.nodeAtInternal(
                    px + offsetX - c.x - c.offsetX,
                    py + offsetY - c.y - c.offsetY,
                    predicate,
                    best,
                )
            ) {
                childMatched = true
                if (best.distSq == 0L) return true
            }
        }
    }
    if (childMatched) return true
    val distSq = expandedHitDistSq(px, py)
    if (distSq < 0L || !predicate(this)) return false
    if (distSq < best.distSq) {
        best.node = this
        best.distSq = distSq
        best.localX = px
        best.localY = py
    }
    return true
}

/**
 * The innermost scrollable node for the given axis ([horizontal]) containing ([px], [py]) in this
 * node's coordinates, or null.
 */
internal fun LNode.scrollableAt(px: Int, py: Int, horizontal: Boolean = false): LNode? {
    if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return null
    val e = extOrNull
    val chain = e?.layoutChain
    if (chain == null) {
        if (
            px < marginLeft ||
                py < marginTop ||
                px >= measuredWidth - marginRight ||
                py >= measuredHeight - marginBottom
        )
            return null
    } else {
        if (px < e.chainMinX || py < e.chainMinY || px >= e.chainMaxX || py >= e.chainMaxY)
            return null
    }
    if (outsideLayerClip(px, py)) return null
    children?.let { list ->
        val offsetX = childScrollOffsetX
        val offsetY = if (offsetsChildrenY) scrollY else 0
        for (i in list.indices.reversed()) {
            val c = list[i]
            c.scrollableAt(
                    px + offsetX - c.x - c.offsetX,
                    py + offsetY - c.y - c.offsetY,
                    horizontal,
                )
                ?.let {
                    return it
                }
        }
    }
    if (chain != null) {
        val s = scrollViewportStage(chain)
        if (
            px < stageLeft(e, s) ||
                py < stageTop(e, s) ||
                px >= stageRight(e, s) ||
                py >= stageBottom(e, s)
        )
            return null
    }
    return if (
        isScrollContainer && scrollsHorizontally == horizontal && (canScroll(1) || canScroll(-1))
    ) {
        this
    } else {
        null
    }
}

/** Returns the deepest enabled, uncovered node under ([px], [py]) that owns a [Drag2DHandler]. */
internal fun LNode.drag2DTargetAt(px: Int, py: Int): LNode? {
    val best = hitCandidate
    best.reset()
    drag2DTargetAtInternal(px, py, best)
    return best.node
}

private fun LNode.drag2DTargetAtInternal(px: Int, py: Int, best: HitCandidate): Boolean {
    if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return false
    val e = extOrNull
    if (prunedByBounds(px, py, e)) return false
    var childMatched = false
    children?.let { list ->
        val offsetX = childScrollOffsetX
        val offsetY = if (offsetsChildrenY) scrollY else 0
        for (i in list.indices.reversed()) {
            val c = list[i]
            if (
                c.drag2DTargetAtInternal(
                    px + offsetX - c.x - c.offsetX,
                    py + offsetY - c.y - c.offsetY,
                    best,
                )
            ) {
                childMatched = true
                if (best.distSq == 0L) return true
            }
        }
    }
    if (childMatched) return true
    if (drag2DHandler == null) return false
    val distSq = expandedHitDistSq(px, py)
    if (distSq < 0L) return false
    if (distSq < best.distSq) {
        best.node = this
        best.distSq = distSq
    }
    return true
}

/**
 * The innermost node at ([px], [py]) that either has an enabled drag handler for [horizontal] or is
 * a scrollable container on that axis that can currently scroll.
 */
internal fun LNode.dragOrScrollTargetAt(px: Int, py: Int, horizontal: Boolean): LNode? {
    val best = hitCandidate
    best.reset()
    dragOrScrollTargetAtInternal(px, py, horizontal, best)
    return best.node
}

private fun LNode.dragOrScrollTargetAtInternal(
    px: Int,
    py: Int,
    horizontal: Boolean,
    best: HitCandidate,
): Boolean {
    if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return false
    val e = extOrNull
    if (prunedByBounds(px, py, e)) return false
    var childMatched = false
    children?.let { list ->
        val offsetX = childScrollOffsetX
        val offsetY = if (offsetsChildrenY) scrollY else 0
        for (i in list.indices.reversed()) {
            val c = list[i]
            if (
                c.dragOrScrollTargetAtInternal(
                    px + offsetX - c.x - c.offsetX - c.layerDx,
                    py + offsetY - c.y - c.offsetY - c.layerDy,
                    horizontal,
                    best,
                )
            ) {
                childMatched = true
                if (best.distSq == 0L) return true
            }
        }
    }
    if (childMatched) return true
    if (dragHandlerFor(horizontal) != null) {
        val distSq = expandedHitDistSq(px, py)
        if (distSq >= 0L) {
            if (distSq < best.distSq) {
                best.node = this
                best.distSq = distSq
            }
            return true
        }
        return false
    }
    val chain = e?.layoutChain
    if (chain != null) {
        val s = scrollViewportStage(chain)
        if (
            px < stageLeft(e, s) ||
                py < stageTop(e, s) ||
                px >= stageRight(e, s) ||
                py >= stageBottom(e, s)
        )
            return false
    } else {
        if (
            px < marginLeft ||
                py < marginTop ||
                px >= measuredWidth - marginRight ||
                py >= measuredHeight - marginBottom
        )
            return false
    }
    if (isScrollContainer && scrollsHorizontally == horizontal && (canScroll(1) || canScroll(-1))) {
        if (0L < best.distSq) {
            best.node = this
            best.distSq = 0L
        }
        return true
    }
    return false
}

/**
 * Fallback for [scrollableAt]: the innermost scroll container for [horizontal] at ([px], [py])
 * whose content currently fits (`!canScroll(1) && !canScroll(-1)`), when it or an ancestor carries
 * a [crow.ui.NestedScrollConnection] (so pull-to-refresh or a collapsing header still receives
 * drags and flings over a short list).
 */
internal fun LNode.nestedScrollContainerAt(px: Int, py: Int, horizontal: Boolean = false): LNode? {
    if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return null
    val e = extOrNull
    val chain = e?.layoutChain
    if (chain == null) {
        if (
            px < marginLeft ||
                py < marginTop ||
                px >= measuredWidth - marginRight ||
                py >= measuredHeight - marginBottom
        )
            return null
    } else {
        if (px < e.chainMinX || py < e.chainMinY || px >= e.chainMaxX || py >= e.chainMaxY)
            return null
    }
    if (outsideLayerClip(px, py)) return null
    children?.let { list ->
        val offsetX = childScrollOffsetX
        val offsetY = if (offsetsChildrenY) scrollY else 0
        for (i in list.indices.reversed()) {
            val c = list[i]
            c.nestedScrollContainerAt(
                    px + offsetX - c.x - c.offsetX,
                    py + offsetY - c.y - c.offsetY,
                    horizontal,
                )
                ?.let {
                    return it
                }
        }
    }
    if (chain != null) {
        val s = scrollViewportStage(chain)
        if (
            px < stageLeft(e, s) ||
                py < stageTop(e, s) ||
                px >= stageRight(e, s) ||
                py >= stageBottom(e, s)
        )
            return null
    }
    return if (
        isScrollContainer &&
            !has(F_SCROLL_DISABLED) &&
            scrollsHorizontally == horizontal &&
            hasNestedScrollConnectionInChain()
    ) {
        this
    } else {
        null
    }
}

/**
 * Optional local-coordinate hit-test filter; returning `false` lets touches pass through this node.
 */
internal fun LNode.setHitFilter(filter: ((Int, Int) -> Boolean)?) {
    if (filter == null && extOrNull == null) return
    ext().hitFilter = filter
}

/**
 * Whether ([px], [py]), in this node's coordinates, falls outside its layer clip ([setLayerClip]).
 */
private fun LNode.outsideLayerClip(px: Int, py: Int): Boolean {
    val e = extOrNull ?: return false
    if (!e.hasLayerClip) return false
    return px < e.layerClipLeft ||
        py < e.layerClipTop ||
        px >= measuredWidth - e.layerClipRight ||
        py >= measuredHeight - e.layerClipBottom
}

/**
 * Returns the deepest enabled, uncovered node under ([px], [py]) that owns a [TransformHandler].
 */
internal fun LNode.transformTargetAt(px: Int, py: Int): LNode? {
    if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return null
    val e = extOrNull
    val chain = e?.layoutChain
    if (chain == null) {
        if (
            px < marginLeft ||
                py < marginTop ||
                px >= measuredWidth - marginRight ||
                py >= measuredHeight - marginBottom
        )
            return null
    } else {
        if (px < e.chainMinX || py < e.chainMinY || px >= e.chainMaxX || py >= e.chainMaxY)
            return null
    }
    if (outsideLayerClip(px, py)) return null
    children?.let { list ->
        val offX = childScrollOffsetX
        val offY = if (offsetsChildrenY) scrollY else 0
        for (i in list.indices.reversed()) {
            val c = list[i]
            c.transformTargetAt(px + offX - c.x - c.offsetX, py + offY - c.y - c.offsetY)?.let {
                return it
            }
        }
    }
    val handler = extOrNull?.transformHandler
    return if (handler != null && handler.enabled) this else null
}

/**
 * The nodes listening for hover under ([px], [py]), deepest first, into [out] (cleared first): the
 * deepest node with hover listeners, then its ancestors that have them.
 */
internal fun LNode.hoverChainAt(px: Int, py: Int, out: ArrayList<LNode>) {
    out.clear()
    var node = nodeAt(px, py, scratchPoint) { it.hasHoverListeners }
    while (node != null) {
        if (node.hasHoverListeners) out += node
        node = node.parent
    }
}

/** The deepest clickable node containing ([px], [py]) in this node's coordinates. */
internal fun LNode.hitTest(px: Int, py: Int, outLocal: FloatArray? = null): LNode? {
    val best = hitCandidate
    best.reset()
    hitTestInternal(px, py, best)
    val winner = best.node ?: return null
    if (outLocal != null) {
        outLocal[0] = best.localX.toFloat()
        outLocal[1] = best.localY.toFloat()
    }
    return winner
}

private fun LNode.hitTestInternal(px: Int, py: Int, best: HitCandidate): Boolean {
    if (has(F_HIDDEN) || has(F_DORMANT) || has(F_INERT_ANY) || isUnplaced) return false
    val e = extOrNull
    if (prunedByBounds(px, py, e)) return false
    var childMatched = false
    val list = children
    if (list != null) {
        val offsetX = childScrollOffsetX
        val offsetY = if (offsetsChildrenY) scrollY else 0
        for (i in list.indices.reversed()) {
            val c = list[i]
            if (
                c.hitTestInternal(
                    px + offsetX - c.x - c.offsetX - c.layerDx,
                    py + offsetY - c.y - c.offsetY - c.layerDy,
                    best,
                )
            ) {
                childMatched = true
                if (best.distSq == 0L) return true
            }
        }
    }
    if (childMatched) return true
    val filter = e?.hitFilter
    if (filter != null && !filter(px, py)) return false
    if (onClick == null) {
        if (!has(F_BLOCKS_HITS)) return false
        val box = hitBoundsScratch
        realHitBounds(box)
        if (px < box[0] || py < box[1] || px >= box[2] || py >= box[3]) return false
        if (0L < best.distSq) {
            best.node = this
            best.distSq = 0L
            best.localX = px
            best.localY = py
        }
        return true
    }
    val stage = if (e != null && e.layoutChain != null) e.clickStage else -1
    val distSq = expandedHitDistSq(px, py, stage)
    if (distSq < 0L) return false
    if (distSq < best.distSq) {
        best.node = this
        best.distSq = distSq
        best.localX = px
        best.localY = py
    }
    return true
}
