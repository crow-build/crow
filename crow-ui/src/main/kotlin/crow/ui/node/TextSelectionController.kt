package crow.ui.node

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.icu.text.BreakIterator
import crow.signals.Read
import crow.ui.TextSelectionColors
import kotlin.math.max
import kotlin.math.min

/**
 * One text selection over every [TextNode] inside [container], in reading order.
 *
 * The texts are found when they're needed (a long press, a drag), so text that can be selected
 * costs nothing until someone selects it. Which gesture does what, the menu and the magnifier are
 * the host's part ([TextSelectionTouch]).
 */
internal class TextSelectionController(
    val container: LNode,
    private val colors: Read<TextSelectionColors>?,
    /** Runs after every change; the flag is false when the app itself set the selection. */
    private val onChange: (byPerson: Boolean) -> Unit,
) {
    /** One end of the selection: before character [offset] of [node]. */
    class End(val node: TextNode, val offset: Int) {
        override fun equals(other: Any?): Boolean =
            other is End && other.node === node && other.offset == offset

        override fun hashCode(): Int = System.identityHashCode(node) * 31 + offset
    }

    var start: End? = null
        private set

    var end: End? = null
        private set

    val isActive: Boolean
        get() = start != null

    /** Called with the word a long press picked (`SelectableText(copyOnLongPress = true)`). */
    var onWordSelected: ((String) -> Unit)? = null

    /** Sets up what only a selection needs; run once, at the first. Most text never has one. */
    var onFirstSelection: (() -> Unit)? = null

    private var selected: List<TextNode> = emptyList()

    // --- Finding text ---------------------------------------------------------------------

    /** Every text that can be selected, in reading order. */
    fun texts(): List<TextNode> = ArrayList<TextNode>().also { collect(container, it) }

    private fun collect(node: LNode, out: ArrayList<TextNode>) {
        if (node.isDormant || node.isUnplaced || node is TextFieldNode) return
        if (node !== container) {
            if (node.selectionDisabled || node.textSelection != null) return
            // A button's label isn't part of the text around it.
            if (node.onClick != null && node !is TextNode) return
        }
        if (node is TextNode) {
            if (node.text.isNotEmpty() && node.measuredHeight > 0) out += node
            return
        }
        val children = node.children ?: return
        if (node is LazyListNode) {
            // A lazy list keeps its items in the order they were composed, not the one on screen.
            for (child in children.sortedWith(compareBy({ it.y }, { it.x }))) collect(child, out)
        } else {
            for (i in children.indices) collect(children[i], out)
        }
    }

    /** The place in the text nearest to ([x], [y]) in the host, or null when there's no text. */
    fun endAt(x: Float, y: Float): End? {
        val pos = IntArray(2)
        var best: TextNode? = null
        var bestDy = Float.MAX_VALUE
        var bestDx = Float.MAX_VALUE
        for (node in texts()) {
            node.positionInRoot(pos)
            val dy = distance(y, pos[1].toFloat(), pos[1] + node.measuredHeight.toFloat())
            val dx = distance(x, pos[0].toFloat(), pos[0] + node.measuredWidth.toFloat())
            if (dy < bestDy || (dy == bestDy && dx < bestDx)) {
                best = node
                bestDy = dy
                bestDx = dx
            }
        }
        val node = best ?: return null
        node.positionInRoot(pos)
        return End(node, node.selectionOffsetAt(x - pos[0], y - pos[1]))
    }

    private fun distance(at: Float, from: Float, to: Float): Float =
        when {
            at < from -> from - at
            at > to -> at - to
            else -> 0f
        }

    /** The word at [at], or the one before it when it's on a space; null when there's neither. */
    fun wordAt(at: End): Pair<End, End>? {
        val text = at.node.text.toString()
        val words = BreakIterator.getWordInstance()
        words.setText(text)
        var probe = at.offset.coerceIn(0, text.length)
        while (true) {
            val end = if (probe >= text.length) text.length else words.following(probe)
            val start = if (end > 0) words.preceding(end).coerceAtLeast(0) else 0
            if (start >= end) return null
            if (text.substring(start, end).isNotBlank()) {
                return End(at.node, start) to End(at.node, end)
            }
            if (start == 0) return null
            probe = start - 1
        }
    }

    /** Whether [a] and [b] are on the same row: a list's number and its item, two table cells. */
    private fun sideBySide(a: TextNode, b: TextNode): Boolean {
        val pos = IntArray(2)
        a.positionInRoot(pos)
        val aTop = pos[1] + a.contentInsetTop
        val aBottom = pos[1] + a.measuredHeight - a.contentInsetBottom
        b.positionInRoot(pos)
        val bTop = pos[1] + b.contentInsetTop
        val bBottom = pos[1] + b.measuredHeight - b.contentInsetBottom
        return (min(aBottom, bBottom) - max(aTop, bTop)) * 2 > min(aBottom - aTop, bBottom - bTop)
    }

    /** Which of [a] and [b] comes first in the text (negative: [a]); 0 for the same place. */
    fun compare(a: End, b: End): Int {
        if (a.node === b.node) return a.offset.compareTo(b.offset)
        val texts = texts()
        return texts.indexOf(a.node).compareTo(texts.indexOf(b.node))
    }

    // --- Changing the selection -----------------------------------------------------------

    /** Selects from [from] to [to], which come in that order. Returns whether anything changed. */
    fun select(from: End, to: End, byPerson: Boolean): Boolean {
        if (from == start && to == end) return false
        val texts = texts()
        val first = texts.indexOf(from.node)
        val last = texts.indexOf(to.node)
        if (first < 0 || last < first) return false
        val next = texts.subList(first, last + 1).toList()
        for (node in selected) if (next.none { it === node }) node.setSelection(null, 0, 0)
        for ((i, node) in next.withIndex()) {
            node.setSelection(
                this,
                if (i == 0) from.offset else 0,
                if (i == next.lastIndex) to.offset else node.text.length,
            )
        }
        val wasActive = isActive
        selected = next
        start = from
        end = to
        container.invalidateDraw()
        if (!wasActive) {
            onFirstSelection?.invoke()
            onFirstSelection = null
            (container.hostOf(container) as? CrowView)?.textSelectionTouch()?.activate(this)
        }
        onChange(byPerson)
        return true
    }

    fun selectAll(byPerson: Boolean): Boolean {
        val texts = texts()
        val first = texts.firstOrNull() ?: return false
        val last = texts.last()
        return select(End(first, 0), End(last, last.text.length), byPerson)
    }

    /** Selects the first place that reads [text] and scrolls to it. */
    fun find(text: String): Boolean {
        if (text.isEmpty()) return false
        for (node in texts()) {
            val at = node.text.indexOf(text, ignoreCase = true)
            if (at < 0) continue
            select(End(node, at), End(node, at + text.length), byPerson = false)
            (container.hostOf(container) as? CrowView)?.textSelectionTouch()?.reveal(this)
            return true
        }
        return false
    }

    /** Scrolls what's selected to a third of the way down, unless it's in view already. */
    fun scrollToSelection(view: CrowView) {
        val at = Rect()
        if (!bounds(at)) return
        val pos = IntArray(2)
        var node = container.parent
        while (node != null) {
            if (node.isScrollContainer && !node.scrollsHorizontally) {
                node.positionInRoot(pos)
                // Content padding is where a list's bars are, which would cover the text.
                val list = node as? LazyListNode
                val top = pos[1] + (list?.padTop ?: 0)
                val bottom = pos[1] + node.measuredHeight - (list?.padBottom ?: 0)
                if (at.top < top || at.bottom > bottom) {
                    val by = at.top - (top + (bottom - top) / 3)
                    if (by != 0 && node.canScroll(by)) {
                        view.scrollForDrag(node, by)
                        at.offset(0, -by)
                    }
                }
            }
            node = node.parent
        }
    }

    fun clear(byPerson: Boolean) {
        if (!isActive) return
        for (node in selected) node.setSelection(null, 0, 0)
        selected = emptyList()
        start = null
        end = null
        container.invalidateDraw()
        (container.hostOf(container) as? CrowView)?.textSelectionTouch()?.deactivate(this)
        onChange(byPerson)
    }

    /**
     * Whether the selection still fits its text: a text that streams or changes can shrink under it
     * (it's shortened to fit) or go away (false: nothing left to select).
     */
    fun revalidate(): Boolean {
        val from = start ?: return true
        val to = end ?: return true
        if (!isInContainer(from.node) || !isInContainer(to.node)) return false
        val fitFrom = min(from.offset, from.node.text.length)
        val fitTo = min(to.offset, to.node.text.length)
        if (fitFrom == from.offset && fitTo == to.offset) return true
        if (from.node === to.node && fitFrom >= fitTo) return false
        select(End(from.node, fitFrom), End(to.node, fitTo), byPerson = false)
        return true
    }

    private fun isInContainer(node: LNode): Boolean {
        var at: LNode? = node
        while (at != null) {
            if (at === container) return container.hostOf(container) != null
            at = at.parent
        }
        return false
    }

    /**
     * The selected text as it reads on screen: a line break between texts below each other, a blank
     * line where there's a gap between them, a space between texts side by side (a list's number
     * and its item). The rows of a list or a table stay together, whatever the gap between them.
     */
    fun text(): String {
        val from = start ?: return ""
        val to = end ?: return ""
        val pos = IntArray(2)
        val all = texts()
        val first = all.indexOf(from.node)
        // A text beside another is part of a row, even when the other isn't selected.
        fun inRow(at: Int): Boolean =
            (at > 0 && sideBySide(all[at - 1], all[at])) ||
                (at in 0 until all.lastIndex && sideBySide(all[at], all[at + 1]))
        var previousBottom = 0
        return buildString {
            for ((i, node) in selected.withIndex()) {
                val text = node.text
                val begin = if (i == 0) min(from.offset, text.length) else 0
                val stop = if (i == selected.lastIndex) min(to.offset, text.length) else text.length
                node.positionInRoot(pos)
                val top = pos[1] + node.contentInsetTop
                val bottom = pos[1] + node.measuredHeight - node.contentInsetBottom
                if (i > 0) {
                    val gap = (top - previousBottom) * 3 >= node.style.lineHeight
                    append(
                        when {
                            sideBySide(selected[i - 1], node) -> " "
                            first >= 0 && inRow(first + i - 1) && inRow(first + i) -> "\n"
                            gap -> "\n\n"
                            else -> "\n"
                        }
                    )
                }
                if (begin < stop) append(text.subSequence(begin, stop))
                previousBottom = bottom
            }
        }
    }

    // --- Drawing and where things are ------------------------------------------------------

    fun highlightColor(node: TextNode): Int =
        colors?.peek()?.selection ?: ((node.color and 0x00FFFFFF) or 0x40000000)

    /** What's selected, in the host's coordinates: what the menu keeps clear of. */
    fun bounds(out: Rect): Boolean {
        val from = start ?: return false
        val to = end ?: return false
        val pos = IntArray(2)
        val edge = FloatArray(3)
        from.node.positionInRoot(pos)
        from.node.selectionEdge(from.offset, false, edge)
        val startX = pos[0] + edge[0]
        val top = pos[1] + edge[1]
        val firstBottom = pos[1] + edge[2]
        to.node.positionInRoot(pos)
        to.node.selectionEdge(to.offset, true, edge)
        val endX = pos[0] + edge[0]
        val bottom = pos[1] + edge[2]
        if (bottom <= firstBottom) {
            out.set(
                min(startX, endX).toInt(),
                top.toInt(),
                max(startX, endX).toInt(),
                bottom.toInt(),
            )
        } else {
            container.positionInRoot(pos)
            out.set(pos[0], top.toInt(), pos[0] + container.measuredWidth, bottom.toInt())
        }
        return true
    }

    /**
     * Where a handle is, in the host's coordinates: `out[0]`, `out[1]` its center, `out[2]` its
     * radius. False when nothing is selected.
     */
    fun handle(isStart: Boolean, density: Float, out: FloatArray): Boolean {
        val at = (if (isStart) start else end) ?: return false
        val pos = IntArray(2)
        val edge = FloatArray(3)
        at.node.positionInRoot(pos)
        at.node.selectionEdge(at.offset, !isStart, edge)
        val radius = SelectionHandles.radius(density)
        out[0] = SelectionHandles.centerX(pos[0] + edge[0], radius, hangsLeft(at.node, isStart))
        out[1] = pos[1] + edge[2] + radius
        out[2] = radius
        return true
    }

    private fun hangsLeft(node: TextNode, isStart: Boolean): Boolean =
        isStart != node.isParagraphRtl

    /** The handle a finger covers while the magnifier shows what's under it. */
    var hiddenHandle: End? = null
        set(value) {
            if (field == value) return
            field = value
            container.invalidateDraw()
        }

    /** Draws both handles; ([originX], [originY]) is where the host's (0, 0) is on [canvas]. */
    fun drawHandles(canvas: Canvas, originX: Float, originY: Float) {
        val from = start ?: return
        val density = container.hostOf(container)?.resources?.displayMetrics?.density ?: return
        val color = colors?.peek()?.caret ?: from.node.color
        val at = FloatArray(3)
        for (isStart in booleanArrayOf(true, false)) {
            if (!handle(isStart, density, at)) continue
            val edge = (if (isStart) from else end) ?: continue
            if (edge == hiddenHandle) continue
            val node = edge.node
            SelectionHandles.draw(
                canvas,
                originX + at[0],
                originY + at[1],
                at[2],
                hangsLeft(node, isStart),
                color,
            )
        }
    }
}

/** The drop-shaped handles at the ends of a selection, whose point touches the text's edge. */
internal object SelectionHandles {
    private const val RADIUS_DP = 10f
    private const val TOUCH_SLOP_DP = 14f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun radius(density: Float): Float = RADIUS_DP * density

    /** How far from a handle's center a touch still takes it. */
    fun reach(density: Float): Float = (RADIUS_DP + TOUCH_SLOP_DP) * density

    fun centerX(edgeX: Float, radius: Float, hangsLeft: Boolean): Float =
        if (hangsLeft) edgeX - radius else edgeX + radius

    fun draw(canvas: Canvas, cx: Float, cy: Float, radius: Float, hangsLeft: Boolean, color: Int) {
        DrawReach.current?.add(canvas, cx - radius, cy - radius, cx + radius, cy + radius)
        paint.color = color
        canvas.drawCircle(cx, cy, radius, paint)
        // The square corner that points at the text.
        if (hangsLeft) canvas.drawRect(cx, cy - radius, cx + radius, cy, paint)
        else canvas.drawRect(cx - radius, cy - radius, cx, cy, paint)
    }
}
