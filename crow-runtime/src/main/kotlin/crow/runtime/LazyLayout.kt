package crow.runtime

/**
 * The items of a lazy list, as its layout sees them (RFC §11.1). Implemented by a UI layer's lazy
 * list: [measure] mounts the item if needed and returns its size along the scroll axis.
 */
public interface LazyItems {
    /** Number of items. */
    public val count: Int

    /** The key of item [index] (stable across list changes; unique). */
    public fun key(index: Int): Any?

    /** The index of the item with [key], or -1 when it is not in the list any more. */
    public fun indexOf(key: Any?): Int

    /** Mounts item [index] if it isn't, measures it for [crossSize], returns its main-axis size. */
    public fun measure(index: Int, crossSize: Int): Int

    /** Whether item [index] is mounted (it can be kept placed without new mounting work). */
    public fun isMounted(index: Int): Boolean

    /** Unmounts every mounted item whose key is not in [keep]. */
    public fun retainOnly(keep: Set<Any?>)

    /** Tells a placed item whether it is in the viewport (off-screen kept items can pause). */
    public fun setVisible(key: Any?, visible: Boolean) {}
}

/**
 * One placed item produced by [LazyListLayout.layout].
 *
 * @param index Zero-based index of the item in [LazyItems].
 * @param key Stable key returned by [LazyItems.key].
 * @param offset Main-axis offset in pixels from the viewport start (negative when partially above).
 * @param size Measured main-axis size in pixels.
 */
public class LazyPlaced
internal constructor(
    public val index: Int,
    public val key: Any?,
    public val offset: Int,
    public val size: Int,
)

/**
 * Lays out a lazy list along its scroll axis (RFC §11.1): decides which items exist and where they
 * sit, given a scroll position. Renderer-agnostic and allocation-light; Crow UI's lazy list node
 * drives it during the layout/measure phase.
 *
 * The scroll position is tracked as an *anchor*: an item (followed by key, so visible content stays
 * still when items are prepended above it) and its offset from the padded viewport start. No prefix
 * sums are maintained, so unknown and changing item sizes are supported.
 *
 * **Threading:** Not thread-safe; driven on the UI/layout thread.
 *
 * @param prefetch Distance in pixels beyond the viewport to eagerly mount ahead of time (`0` by
 *   default so the first frame mounts only visible items).
 * @param retain Distance in pixels beyond the viewport within which *already mounted* items are
 *   kept alive so small scroll reversals avoid remounting.
 */
public class LazyListLayout(public var prefetch: Int = 0, public var retain: Int = 0) {
    private var anchorKey: Any? = null
    private var anchorIndex = 0
    private var anchorOffset = 0
    private var scrollPending = false

    /**
     * Start content padding along the scroll axis in pixels: item `0` rests [padStart] past the
     * viewport start while items scroll through the padding (edge-to-edge under translucent bars).
     */
    public var padStart: Int = 0

    /**
     * End content padding along the scroll axis in pixels: the last item rests [padEnd] before the
     * viewport end while items scroll through the padding.
     */
    public var padEnd: Int = 0

    /**
     * When `true`, [layout] pins the end of the last item to `viewport - padEnd` within the same
     * layout pass (top-aligning at [padStart] when all items fit inside the viewport). Eliminates
     * single-frame lag during live streaming, IME animations, and opening a thread at the bottom.
     */
    public var pinToEnd: Boolean = false

    /**
     * When `true` (and [pinToEnd] is `false`), [layout] preserves the viewport offset of the
     * visible reading anchor across in-place height changes or item replacements above or inside
     * the viewport when no scroll occurred since the last pass.
     */
    public var preserveAnchor: Boolean = false

    /**
     * Exact scroll distance from the start of the list in pixels as of the last [layout] while item
     * `0` is placed, or `-1` otherwise (when scrolled farther than item `0`'s size plus
     * [padStart]).
     */
    public var exactScrollOffset: Int = 0
        private set

    /** The items placed by the last [layout], in index order. */
    public val placed: List<LazyPlaced>
        get() = items

    private var items: List<LazyPlaced> = emptyList()

    /**
     * `true` if the last [layout] reached the start of the list (no further scroll toward start).
     */
    public var atStart: Boolean = true
        private set

    /** `true` if the last [layout] reached the end of the list (no further scroll toward end). */
    public var atEnd: Boolean = true
        private set

    /** Index of the first item intersecting the padded viewport start as of the last [layout]. */
    public val firstVisibleIndex: Int
        get() = anchorIndex

    /**
     * How far the first visible item's start is scrolled past the padded viewport start in pixels
     * (`>= 0` once scrolled past [padStart]), as of the last [layout].
     */
    public val firstVisibleOffset: Int
        get() = -anchorOffset

    /**
     * Scrolls by [delta] (positive: towards the end); applied, and clamped, by the next [layout].
     */
    public fun scrollBy(delta: Int) {
        if (delta != 0) scrollPending = true
        anchorOffset -= delta
    }

    /**
     * Positions the list with item [index] at [offset] px past the viewport start plus [padStart]
     * (clamped by the next layout).
     */
    public fun scrollTo(index: Int, offset: Int = 0) {
        scrollPending = true
        anchorKey = null
        anchorIndex = index
        anchorOffset = -offset
    }

    /**
     * Lays out [list] in a viewport of [viewport] px along the scroll axis and [crossSize] across
     * it.
     */
    public fun layout(list: LazyItems, viewport: Int, crossSize: Int) {
        val wasScrollPending = scrollPending
        scrollPending = false
        val count = list.count
        if (count == 0) {
            items = emptyList()
            anchorKey = null
            anchorIndex = 0
            anchorOffset = 0
            atStart = true
            atEnd = true
            exactScrollOffset = 0
            list.retainOnly(emptySet())
            return
        }
        if (viewport <= 0) {
            items = emptyList()
            atStart = true
            atEnd = true
            exactScrollOffset = 0
            list.retainOnly(emptySet())
            return
        }

        val out = ArrayDeque<LazyPlaced>()
        val endLimit = viewport - padEnd

        if (pinToEnd) {
            var end = endLimit
            var start = end
            var previous = count - 1
            val next = count
            while (
                previous >= 0 &&
                    (start > -prefetch || (start > -retain && list.isMounted(previous)))
            ) {
                val size = list.measure(previous, crossSize)
                start -= size
                out.addFirst(LazyPlaced(previous, list.key(previous), start, size))
                previous--
            }
            if (previous < 0 && start > padStart) {
                val shift = padStart - start
                start += shift
                end += shift
                for (i in out.indices) {
                    val p = out[i]
                    out[i] = LazyPlaced(p.index, p.key, p.offset + shift, p.size)
                }
            }
            val first =
                out.firstOrNull { it.offset + it.size > padStart }
                    ?: out.firstOrNull { it.offset + it.size > 0 }
                    ?: out.last()
            anchorIndex = first.index
            anchorKey = first.key
            anchorOffset = first.offset - padStart
            atStart = previous < 0 && start >= padStart && out.first().index == 0
            atEnd = next >= count && end <= endLimit
            exactScrollOffset = if (out.first().index == 0) padStart - out.first().offset else -1
            items = out.toList()
            val keep = HashSet<Any?>(out.size)
            for (p in out) keep += p.key
            list.retainOnly(keep)
            for (p in out) list.setVisible(p.key, p.offset + p.size > 0 && p.offset < viewport)
            return
        }

        // Preserve the user's visible reading anchor across in-place height changes or replacements
        // above/inside the viewport when no scroll occurred since the last pass.
        if (preserveAnchor && !wasScrollPending && !atStart && items.isNotEmpty()) {
            selectPreservedAnchor(list, count, crossSize, endLimit)
        } else {
            // The anchor follows its key through list changes; a removed key keeps its position.
            val keyed = if (anchorKey != null) list.indexOf(anchorKey) else -1
            anchorIndex = (if (keyed >= 0) keyed else anchorIndex).coerceIn(0, count - 1)
        }

        // The window grows from the anchor: [start, end) covers items previous+1 until next. The
        // anchor's offset is kept from the padded start, so a fresh list rests inside its padding.
        var start = anchorOffset + padStart
        var end = start
        var previous = anchorIndex - 1
        var next = anchorIndex
        fun fillEnd() {
            while (
                next < count &&
                    (end < viewport + prefetch || (end < viewport + retain && list.isMounted(next)))
            ) {
                val size = list.measure(next, crossSize)
                out.addLast(LazyPlaced(next, list.key(next), end, size))
                end += size
                next++
            }
        }
        fun fillStart() {
            while (
                previous >= 0 &&
                    (start > -prefetch || (start > -retain && list.isMounted(previous)))
            ) {
                val size = list.measure(previous, crossSize)
                start -= size
                out.addFirst(LazyPlaced(previous, list.key(previous), start, size))
                previous--
            }
        }
        fun shiftAll(by: Int) {
            start += by
            end += by
            for (i in out.indices) {
                val p = out[i]
                out[i] = LazyPlaced(p.index, p.key, p.offset + by, p.size)
            }
        }
        fillEnd()
        // Items the scroll moved wholly before the window are not placed (after a long scroll,
        // possibly all of them: the end clamp below then fills back from the last item).
        while (
            out.isNotEmpty() && out.first().offset + out.first().size <= -maxOf(prefetch, retain)
        ) {
            val gone = out.removeFirst()
            start = gone.offset + gone.size
            previous = gone.index
        }
        fillStart()
        // The list's start can't be below the viewport start (plus its padding)...
        if (previous < 0 && start > padStart) {
            shiftAll(padStart - start)
            fillEnd()
        }
        // ...and its end can't be above the viewport end, unless the whole list is shorter.
        if (next >= count && end < endLimit) {
            shiftAll(endLimit - end)
            fillStart()
            if (previous < 0 && start > padStart) shiftAll(padStart - start)
        }
        // Items left wholly past the window after a long upward scroll or top clamp are not kept.
        val keepWindow = maxOf(prefetch, retain)
        while (out.size > 1 && out.last().offset >= viewport + keepWindow) {
            val gone = out.removeLast()
            next = gone.index
            end = out.last().offset + out.last().size
        }
        // The anchor becomes the first item intersecting the padded viewport start (so scrollTo(i,
        // 0)
        // reports firstVisibleIndex == i, firstVisibleOffset == 0 even when item i-1 sits in
        // padStart).
        val first =
            out.firstOrNull { it.offset + it.size > padStart }
                ?: out.firstOrNull { it.offset + it.size > 0 }
                ?: out.last()
        anchorIndex = first.index
        anchorKey = first.key
        anchorOffset = first.offset - padStart
        atStart = previous < 0 && start >= padStart && out.first().index == 0
        atEnd = next >= count && end <= endLimit
        exactScrollOffset = if (out.first().index == 0) padStart - out.first().offset else -1
        items = out.toList()
        val keep = HashSet<Any?>(out.size)
        for (p in out) keep += p.key
        list.retainOnly(keep)
        for (p in out) list.setVisible(p.key, p.offset + p.size > 0 && p.offset < viewport)
    }

    private fun selectPreservedAnchor(
        list: LazyItems,
        count: Int,
        crossSize: Int,
        endLimit: Int,
    ) {
        val viewportMid = padStart + (endLimit - padStart) / 2
        var bestItem: LazyPlaced? = null
        var bestNewIdx = -1
        var bestDist = Int.MAX_VALUE
        val surviving = ArrayList<Pair<LazyPlaced, Int>>(items.size)
        for (p in items) {
            if (p.offset + p.size <= padStart || p.offset >= endLimit) continue
            val newIdx = list.indexOf(p.key)
            if (newIdx < 0) continue
            surviving.add(p to newIdx)
            val dist =
                when {
                    viewportMid < p.offset -> p.offset - viewportMid
                    viewportMid >= p.offset + p.size -> viewportMid - (p.offset + p.size)
                    else -> 0
                }
            if (dist < bestDist) {
                bestDist = dist
                bestItem = p
                bestNewIdx = newIdx
            }
        }
        if (bestItem == null) {
            val keyed = if (anchorKey != null) list.indexOf(anchorKey) else -1
            anchorIndex = (if (keyed >= 0) keyed else anchorIndex).coerceIn(0, count - 1)
            return
        }

        val newSize = list.measure(bestNewIdx, crossSize)
        if (newSize == bestItem.size) {
            anchorIndex = bestNewIdx
            anchorKey = bestItem.key
            anchorOffset = bestItem.offset - padStart
            return
        }

        // The midpoint item itself changed height.
        if (bestItem.offset < padStart) {
            // Tall item whose top is scrolled off-screen above the viewport: keep its bottom edge
            // fixed when content collapses/expands above, unless it's the trailing item growing
            // downward (streaming while the user reads its upper text).
            val isTrailingGrowing = bestNewIdx == count - 1 && newSize > bestItem.size
            anchorIndex = bestNewIdx
            anchorKey = bestItem.key
            anchorOffset =
                if (isTrailingGrowing) {
                    bestItem.offset - padStart
                } else {
                    bestItem.offset + (bestItem.size - newSize) - padStart
                }
            return
        }

        // If the changed item sits strictly in the upper half and an unchanged visible item sits
        // below it, anchor to that unchanged item so the reading area below stays fixed.
        if (bestItem.offset + bestItem.size <= viewportMid) {
            for ((cand, candIdx) in surviving) {
                if (cand.index <= bestItem.index) continue
                if (list.measure(candIdx, crossSize) == cand.size) {
                    anchorIndex = candIdx
                    anchorKey = cand.key
                    anchorOffset = cand.offset - padStart
                    return
                }
            }
        }

        anchorIndex = bestNewIdx
        anchorKey = bestItem.key
        anchorOffset = bestItem.offset - padStart
    }
}
