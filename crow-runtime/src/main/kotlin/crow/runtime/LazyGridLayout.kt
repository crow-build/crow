package crow.runtime

/**
 * One placed item produced by [LazyGridLayout.layout].
 *
 * @param index Zero-based item index in [LazyItems].
 * @param key Stable key returned by [LazyItems.key].
 * @param line Zero-based row (line) index (`index / columns`).
 * @param column Zero-based column index within [line] (`index % columns`).
 * @param offset Main-axis offset in pixels from the viewport start (negative when partially above).
 * @param crossOffset Cross-axis offset in pixels from the viewport start.
 * @param size Measured main-axis size of this item in pixels.
 * @param crossSize Column width allocated to this item in pixels.
 * @param lineSize Main-axis size of the tallest item in [line], in pixels.
 */
public class LazyGridPlaced
internal constructor(
    public val index: Int,
    public val key: Any?,
    public val line: Int,
    public val column: Int,
    public val offset: Int,
    public val crossOffset: Int,
    public val size: Int,
    public val crossSize: Int,
    public val lineSize: Int,
)

/**
 * Lays out a fixed-column lazy grid along its scroll axis (RFC §11.1): decides which items exist
 * and where they sit, given a scroll position. Renderer-agnostic and allocation-light; Crow UI's
 * lazy grid node drives it during the layout/measure phase.
 *
 * Items are grouped into lines of `columns` consecutive items (`line = index / columns`, `column =
 * index % columns`). Each column has equal width (`maxOf(0, crossSize - horizontalSpacing *
 * (columns - 1)) / columns`), a line's height is its tallest item's, and consecutive lines are
 * separated by `verticalSpacing`.
 *
 * The scroll position is tracked as an *anchor*: an item (followed by key) and the offset of its
 * line's top from the padded viewport start. Inserting a whole number of lines above the anchor
 * keeps visible content still; inserting a non-multiple of `columns` keeps the anchor item at its
 * line offset while subsequent items wrap by at most one line.
 *
 * **Threading:** Not thread-safe; driven on the UI/layout thread.
 *
 * @param columns Initial number of columns per line (must be `>= 1`).
 * @param horizontalSpacing Initial horizontal spacing between adjacent columns in pixels (`>= 0`).
 * @param verticalSpacing Initial vertical spacing between consecutive lines in pixels (`>= 0`).
 * @param prefetch Distance in pixels beyond the viewport to eagerly mount lines ahead of time.
 * @param retain Distance in pixels beyond the viewport within which already-mounted lines stay
 *   alive across small scroll reversals.
 */
public class LazyGridLayout(
    columns: Int,
    horizontalSpacing: Int = 0,
    verticalSpacing: Int = 0,
    public var prefetch: Int = 0,
    public var retain: Int = 0,
) {
    /** Number of columns per line (at least 1). */
    public var columns: Int = columns
        set(value) {
            require(value >= 1) { "LazyGridLayout requires columns >= 1, got $value" }
            field = value
        }

    /** Horizontal spacing between adjacent columns, in px. */
    public var horizontalSpacing: Int = horizontalSpacing
        set(value) {
            require(value >= 0) { "LazyGridLayout requires horizontalSpacing >= 0, got $value" }
            field = value
        }

    /** Vertical spacing between consecutive lines, in px. */
    public var verticalSpacing: Int = verticalSpacing
        set(value) {
            require(value >= 0) { "LazyGridLayout requires verticalSpacing >= 0, got $value" }
            field = value
        }

    init {
        require(columns >= 1) { "LazyGridLayout requires columns >= 1, got $columns" }
        require(horizontalSpacing >= 0) {
            "LazyGridLayout requires horizontalSpacing >= 0, got $horizontalSpacing"
        }
        require(verticalSpacing >= 0) {
            "LazyGridLayout requires verticalSpacing >= 0, got $verticalSpacing"
        }
    }

    private var anchorKey: Any? = null
    private var anchorIndex = 0
    private var anchorOffset = 0

    /**
     * Start content padding along the scroll axis in pixels: line `0` rests [padStart] past the
     * viewport start while lines scroll through the padding.
     */
    public var padStart: Int = 0

    /**
     * End content padding along the scroll axis in pixels: the last line rests [padEnd] before the
     * viewport end while lines scroll through the padding.
     */
    public var padEnd: Int = 0

    /**
     * How far the grid has scrolled from its start, px, exact as of the last layout while line 0 is
     * placed; -1 otherwise (then it is at least line 0's height plus [padStart]).
     */
    public var exactScrollOffset: Int = 0
        private set

    /** The items placed by the last layout, in index order. */
    public val placed: List<LazyGridPlaced>
        get() = items

    private var items: List<LazyGridPlaced> = emptyList()

    /**
     * Whether the last layout showed the start of the grid (nothing to scroll towards the start).
     */
    public var atStart: Boolean = true
        private set

    /** Whether the last layout showed the end of the grid (nothing to scroll towards the end). */
    public var atEnd: Boolean = true
        private set

    /** Index of the first item in the first visible line as of the last [layout]. */
    public val firstVisibleIndex: Int
        get() = anchorIndex

    /**
     * How far the first visible line's top is scrolled past the padded viewport start in pixels
     * (may be negative when a [verticalSpacing] gap sits at the padded start), as of the last
     * [layout].
     */
    public val firstVisibleOffset: Int
        get() = -anchorOffset

    /**
     * Scrolls by [delta] (positive: towards the end); applied, and clamped, by the next [layout].
     */
    public fun scrollBy(delta: Int) {
        anchorOffset -= delta
    }

    /**
     * Positions the grid with the line containing item [index] at [offset] px past the viewport
     * start plus [padStart] (clamped by the next layout).
     */
    public fun scrollTo(index: Int, offset: Int = 0) {
        anchorKey = null
        anchorIndex = index
        anchorOffset = -offset
    }

    private class PlacedLine(
        val lineIndex: Int,
        var offset: Int,
        val lineSize: Int,
        val slotSize: Int,
        val firstItem: Int,
        val keys: Array<Any?>,
        val sizes: IntArray,
    )

    /**
     * Lays out [list] in a viewport of [viewport] px along the scroll axis and [crossSize] across
     * it.
     */
    public fun layout(list: LazyItems, viewport: Int, crossSize: Int) {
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
        val cols = columns
        val hSpacing = horizontalSpacing
        val vSpacing = verticalSpacing
        val columnWidth = maxOf(0, crossSize - hSpacing * (cols - 1)) / cols
        val lineCount = (count + cols - 1) / cols

        // The anchor follows its key through list changes; a removed key keeps its index.
        val keyed = if (anchorKey != null) list.indexOf(anchorKey) else -1
        anchorIndex = (if (keyed >= 0) keyed else anchorIndex).coerceIn(0, count - 1)
        val anchorLine = anchorIndex / cols

        fun isLineMounted(line: Int): Boolean {
            val from = line * cols
            val to = minOf(from + cols, count)
            for (i in from until to) if (!list.isMounted(i)) return false
            return true
        }

        fun measureLine(line: Int, offset: Int): PlacedLine {
            val from = line * cols
            val len = minOf(cols, count - from)
            val keys = arrayOfNulls<Any?>(len)
            val sizes = IntArray(len)
            var maxH = 0
            for (c in 0 until len) {
                val idx = from + c
                keys[c] = list.key(idx)
                val h = list.measure(idx, columnWidth)
                sizes[c] = h
                if (h > maxH) maxH = h
            }
            // Every line except the last owns the verticalSpacing gap after it as part of its slot,
            // so upward/downward fills and the end clamp all stay contiguous with no trailing gap.
            val slotSize = if (line < lineCount - 1) maxH + vSpacing else maxH
            return PlacedLine(line, offset, maxH, slotSize, from, keys, sizes)
        }

        val out = ArrayDeque<PlacedLine>()
        // The window grows from the anchor line: [start, end) covers lines previousLine+1 until
        // nextLine.
        // The anchor's offset is kept from the padded start, so a fresh grid rests inside its
        // padding.
        var start = anchorOffset + padStart
        var end = start
        var previousLine = anchorLine - 1
        var nextLine = anchorLine

        fun fillEnd() {
            while (
                nextLine < lineCount &&
                    (end < viewport + prefetch ||
                        (end < viewport + retain && isLineMounted(nextLine)))
            ) {
                val line = measureLine(nextLine, end)
                out.addLast(line)
                end += line.slotSize
                nextLine++
            }
        }

        fun fillStart() {
            while (
                previousLine >= 0 &&
                    (start > -prefetch || (start > -retain && isLineMounted(previousLine)))
            ) {
                val line = measureLine(previousLine, 0)
                start -= line.slotSize
                line.offset = start
                out.addFirst(line)
                previousLine--
            }
        }

        fun shiftAll(by: Int) {
            start += by
            end += by
            for (line in out) line.offset += by
        }

        fillEnd()
        // Lines the scroll moved wholly before the window are not placed (after a long scroll,
        // possibly all of them: the end clamp below then fills back from the last line).
        val keepWindow = maxOf(prefetch, retain)
        while (out.isNotEmpty() && out.first().offset + out.first().slotSize <= -keepWindow) {
            val gone = out.removeFirst()
            start = gone.offset + gone.slotSize
            previousLine = gone.lineIndex
        }
        fillStart()
        // The grid's start can't be below the viewport start (plus its padding)...
        if (previousLine < 0 && start > padStart) {
            shiftAll(padStart - start)
            fillEnd()
        }
        // ...and its end can't be above the viewport end (minus its padding), unless the whole grid
        // is shorter.
        val endLimit = viewport - padEnd
        if (nextLine >= lineCount && end < endLimit) {
            shiftAll(endLimit - end)
            fillStart()
            if (previousLine < 0 && start > padStart) shiftAll(padStart - start)
        }
        // Lines left wholly past the window after a long upward scroll or top clamp are not kept.
        while (out.size > 1 && out.last().offset >= viewport + keepWindow) {
            val gone = out.removeLast()
            nextLine = gone.lineIndex
            end = out.last().offset + out.last().slotSize
        }

        // The anchor becomes the first line intersecting the padded viewport start (or, if the
        // padded start sits wholly inside a spacing gap, the line whose slot covers it).
        val first =
            out.firstOrNull { it.offset + it.lineSize > padStart && it.offset < viewport }
                ?: out.firstOrNull { it.offset + it.slotSize > padStart }
                ?: out.firstOrNull { it.offset + it.lineSize > 0 && it.offset < viewport }
                ?: out.firstOrNull { it.offset + it.slotSize > 0 }
                ?: out.last()
        anchorIndex = first.firstItem
        anchorKey = first.keys[0]
        anchorOffset = first.offset - padStart
        atStart = previousLine < 0 && start >= padStart && out.first().lineIndex == 0
        atEnd = nextLine >= lineCount && end <= endLimit
        exactScrollOffset = if (out.first().lineIndex == 0) padStart - out.first().offset else -1

        var totalPlaced = 0
        for (line in out) totalPlaced += line.keys.size
        val placedList = ArrayList<LazyGridPlaced>(totalPlaced)
        val keep = HashSet<Any?>(totalPlaced)
        for (line in out) {
            val lineOffset = line.offset
            val lineSize = line.lineSize
            for (c in line.keys.indices) {
                val key = line.keys[c]
                val size = line.sizes[c]
                val crossOffset = c * (columnWidth + hSpacing)
                placedList.add(
                    LazyGridPlaced(
                        index = line.firstItem + c,
                        key = key,
                        line = line.lineIndex,
                        column = c,
                        offset = lineOffset,
                        crossOffset = crossOffset,
                        size = size,
                        crossSize = columnWidth,
                        lineSize = lineSize,
                    )
                )
                keep += key
            }
        }
        items = placedList
        list.retainOnly(keep)
        for (p in placedList) list.setVisible(p.key, p.offset + p.size > 0 && p.offset < viewport)
    }
}
