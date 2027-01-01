package crow.ui.node

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.MaskFilter
import android.graphics.Paint
import crow.motion.Motion
import crow.motion.Spring
import crow.motion.SpringMotion
import crow.ui.TextRoll
import java.text.Bidi
import java.text.BreakIterator
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Animates one line of text from what it said to what it says now ([crow.ui.animateText]): glyphs
 * both texts share slide to their new places, the others leave and arrive rolling, blurred and
 * fading. Digits are matched by place value, so 999 to 1,000 rolls three digits and brings in a
 * fourth, and 1,249 to 1,336 leaves the thousand alone.
 *
 * Everything between two texts is drawing, except a wrapped text's width, which the layout around
 * it has to follow. At rest this holds nothing and the node draws as if it weren't here.
 */
internal class TextChange(
    private val node: TextNode,
    private val spring: Spring,
    private val roll: TextRoll,
) : NodeMotion {
    /** A glyph on its way: to a new place, in, or out. */
    private class Glyph(var text: String, var start: Int, var end: Int) {
        val x = SpringMotion()

        /** 0 gone, 1 fully there; a bouncy spring goes a little past. */
        val shown = SpringMotion()
        var leaving = false
        var rollsUp = true
        var delayNanos = 0L
        var beganNanos = NOT_BEGUN
        var goal = 1f

        /** The frame it last became another glyph; [LONG_AGO] for one that was there at rest. */
        var changedNanos = LONG_AGO
    }

    private var frame = 0L

    // Leaving never bounces (a glyph can't be less than gone) and is over a little sooner, so the
    // new text isn't read through the old one's tail.
    private val leaveSpring = Spring(spring.duration * 0.8)
    private val glyphs = ArrayList<Glyph>()
    private val width = SpringMotion()
    private var widthKnown = false

    val isRunning: Boolean
        get() = glyphs.isNotEmpty()

    /** The line's width on its way to [target], for measuring; what it is now starts the way. */
    fun widthToward(target: Float): Float {
        if (!isRunning) return target
        if (!widthKnown || width.target != target) {
            widthKnown = true
            width.start(target, spring, threshold = 0.5f)
        }
        return width.value
    }

    /** The line's width as drawn now. */
    val drawnWidth: Float
        get() = width.value

    /**
     * The node's text is about to go from [old] to [new]. [oldWidth] is the line's width on screen.
     */
    fun begin(old: String, new: String, oldWidth: Float, rtl: Boolean) {
        if (Motion.clock == null || Motion.timeScale <= 0f || !fits(old, rtl) || !fits(new, rtl)) {
            stop()
            return
        }
        val paint = node.style.paint
        if (!isRunning) {
            for (cell in cells(old)) {
                glyphs +=
                    Glyph(old, cell.start, cell.end).apply {
                        x.snap(advance(paint, old, cell.start))
                        shown.snap(1f)
                    }
            }
            width.snap(oldWidth)
        }
        widthKnown = false
        retarget(old, new, paint)
        NodeAnimations.add(this)
    }

    private fun retarget(old: String, new: String, paint: Paint) {
        val live = glyphs.filterTo(ArrayList()) { !it.leaving }
        val from = cells(old)
        val to = cells(new)
        // The live glyphs are the old text's cells, one for one: every text got here through begin.
        check(live.size == from.size) { "${live.size} glyphs for ${from.size} cells of the text" }
        val up =
            when (roll) {
                TextRoll.Up -> true
                TextRoll.Down -> false
                else -> !countsDown(old, new)
            }
        val pairs = match(from, to) // for each new cell, the old one it takes over, or -1
        val newX = FloatArray(to.size) { advance(paint, new, to[it].start) }
        val moved = FloatArray(to.size) { Float.NaN } // how far a cell with a past has to go
        for (i in to.indices) if (pairs[i] >= 0) moved[i] = newX[i] - live[pairs[i]].x.value

        val next = ArrayList<Glyph>(to.size)
        val taken = BooleanArray(from.size)
        var changes = 0
        for (i in to.indices) {
            val cell = to[i]
            val source =
                pairs[i]
                    .takeIf { it >= 0 }
                    ?.let {
                        taken[it] = true
                        live[it]
                    }
            val same = source != null && from[pairs[i]].text == cell.text
            if (source != null && (same || source.shown.value < READABLE || source.isFresh())) {
                // Unchanged, or changed a moment ago: a value that changes every frame swaps its
                // glyphs in place, so a fast counter stays sharp instead of never landing.
                if (!same) source.changedNanos = NOT_BEGUN
                source.text = new
                source.start = cell.start
                source.end = cell.end
                source.x.start(newX[i], spring, X_THRESHOLD)
                next += source
                continue
            }
            val delay = min(changes++ * STAGGER_NANOS, MAX_STAGGER_NANOS)
            val shift = if (source != null) moved[i] else nearest(moved, i)
            if (source != null) leave(source, newX[i], up, delay)
            next +=
                Glyph(new, cell.start, cell.end).apply {
                    x.snap(newX[i] - shift)
                    x.start(newX[i], spring, X_THRESHOLD)
                    shown.snap(0f)
                    rollsUp = up
                    delayNanos = delay
                    changedNanos = NOT_BEGUN
                }
        }
        for (i in from.indices) {
            if (taken[i]) continue
            // Nothing takes its place: it goes along with the neighbour that stays.
            var shift = 0f
            for (j in to.indices) if (pairs[j] > i) {
                shift = moved[j]
                break
            }
            val delay = min(changes++ * STAGGER_NANOS, MAX_STAGGER_NANOS)
            leave(live[i], live[i].x.value + shift, up, delay)
        }
        // Leaving ones are drawn first, under what arrives.
        glyphs.removeAll { !it.leaving }
        while (glyphs.size > MAX_LEAVING) glyphs.removeAt(0)
        glyphs += next
    }

    private fun Glyph.isFresh(): Boolean =
        changedNanos == NOT_BEGUN || frame - changedNanos < FRESH_NANOS

    private fun leave(glyph: Glyph, toX: Float, up: Boolean, delay: Long) {
        glyph.leaving = true
        glyph.rollsUp = up
        glyph.goal = 0f
        glyph.delayNanos = delay
        glyph.beganNanos = NOT_BEGUN
        glyph.x.start(toX, spring, X_THRESHOLD)
    }

    /** How far the closest cell to [i] that has a past is moving, looking right first. */
    private fun nearest(moved: FloatArray, i: Int): Float {
        for (j in i + 1 until moved.size) if (!moved[j].isNaN()) return moved[j]
        for (j in i - 1 downTo 0) if (!moved[j].isNaN()) return moved[j]
        return 0f
    }

    override fun tick(frameNanos: Long, timeScale: Float): Boolean {
        if (timeScale <= 0f || node.isInactiveInTree()) {
            finish()
            return false
        }
        frame = frameNanos
        var running = false
        var i = 0
        while (i < glyphs.size) {
            val g = glyphs[i]
            if (g.beganNanos == NOT_BEGUN) g.beganNanos = frameNanos
            if (g.changedNanos == NOT_BEGUN) g.changedNanos = frameNanos
            // Settled, but the next change may be a frame away: remember that it is one of many.
            if (g.isFresh()) running = true
            if (g.shown.target != g.goal) {
                if ((frameNanos - g.beganNanos) * timeScale >= g.delayNanos) {
                    val s = if (g.leaving) leaveSpring else spring
                    g.shown.start(g.goal, s, SHOWN_THRESHOLD)
                }
                running = true
            }
            if (g.shown.isRunning) running = g.shown.sample(frameNanos, timeScale) or running
            if (g.x.isRunning) running = g.x.sample(frameNanos, timeScale) or running
            if (g.leaving && g.shown.target == 0f && !g.shown.isRunning) glyphs.removeAt(i) else i++
        }
        if (width.isRunning) {
            val before = ceil(width.value).toInt()
            running = width.sample(frameNanos, timeScale) or running
            if (ceil(width.value).toInt() != before && node.wrapsWidth) node.invalidateLayout()
        }
        if (!running) stop()
        node.invalidateDraw()
        return running
    }

    override fun finish() {
        if (!isRunning) return
        stop()
        node.invalidateLayout()
        node.invalidateDraw()
    }

    /** Drops the animation; the caller lays out and redraws. */
    fun stop() {
        if (!isRunning) return
        glyphs.clear()
        width.snap(width.target)
        NodeAnimations.remove(this)
    }

    /** Notes how far [draw] with the same arguments reaches (see [DrawReach]). */
    fun reaches(canvas: Canvas, x: Float, baseline: Float, paint: Paint) {
        val reach = DrawReach.current ?: return
        if (!reach.isCounting) return
        val em = paint.textSize
        for (i in 0 until glyphs.size) {
            val g = glyphs[i]
            val gx = x + g.x.value
            // A glyph travels, blurs and hangs out less than an em each.
            val w = em * (g.end - g.start) * 1.25f
            reach.add(canvas, gx - em, baseline - 3f * em, gx + w + em, baseline + 2f * em)
        }
    }

    /** Draws the line with its left edge at [x]; [paint] has the node's fill. */
    fun draw(canvas: Canvas, x: Float, baseline: Float, paint: Paint) {
        val alpha = paint.alpha
        val travel = if (roll == TextRoll.None) 0f else paint.textSize * TRAVEL_EM
        try {
            for (i in 0 until glyphs.size) {
                val g = glyphs[i]
                val shown = g.shown.value
                if (shown <= 0.004f) continue
                val gx = x + g.x.value
                val full = g.text.length
                if (shown == 1f) {
                    paint.alpha = alpha
                    canvas.drawTextRun(g.text, g.start, g.end, 0, full, gx, baseline, false, paint)
                    continue
                }
                val away = 1f - shown
                val from = if (g.leaving == g.rollsUp) -travel else travel
                paint.alpha = (alpha * shown.coerceIn(0f, 1f)).roundToInt()
                // Blur and scale move together in steps, so a glyph is rasterized a few times on
                // its way, not once per frame.
                val step = (away * STEPS).roundToInt().coerceIn(0, STEPS)
                paint.maskFilter = blur(paint.textSize * BLUR_EM * step / STEPS)
                val scale = 1f - SHRINK * step / STEPS
                val saved = canvas.save()
                val middle = gx + paint.measureText(g.text, g.start, g.end) / 2f
                canvas.scale(scale, scale, middle, baseline - paint.textSize * 0.35f)
                canvas.drawTextRun(
                    g.text,
                    g.start,
                    g.end,
                    0,
                    full,
                    gx,
                    baseline + from * away,
                    false,
                    paint,
                )
                canvas.restoreToCount(saved)
                paint.maskFilter = null
            }
        } finally {
            paint.maskFilter = null
            paint.alpha = alpha
        }
    }

    /** The glyphs on their way, leaving ones in parentheses (for tests). */
    internal fun describe(): List<String> = glyphs.map {
        val t = it.text.substring(it.start, it.end)
        if (it.leaving) "($t)" else t
    }

    /** How present each glyph is, leaving ones included, in drawing order (for tests). */
    internal fun shown(): List<Float> = glyphs.map { it.shown.value }

    /** A piece of text that moves as one: a grapheme, with what place a digit holds. */
    internal class Cell(val text: String, val start: Int, val end: Int, val place: Int)

    internal companion object {
        private const val NOT_BEGUN = Long.MIN_VALUE
        private const val LONG_AGO = Long.MIN_VALUE / 2

        /** A glyph that changes again this soon is part of a run of changes, not news. */
        private const val FRESH_NANOS = 160_000_000L
        private const val STAGGER_NANOS = 28_000_000L
        private const val MAX_STAGGER_NANOS = 140_000_000L
        private const val X_THRESHOLD = 0.25f
        private const val SHOWN_THRESHOLD = 1f / 256

        /** From here on a glyph can be read, so replacing it deserves its own roll. */
        private const val READABLE = 0.5f

        /** Glyphs still leaving at once; older ones are cut. */
        private const val MAX_LEAVING = 32
        private const val TRAVEL_EM = 0.42f
        private const val BLUR_EM = 0.11f
        private const val SHRINK = 0.16f
        private const val STEPS = 16

        /** Longer lines change at once: nobody reads sixty glyphs rolling. */
        private const val MAX_CHARS = 64

        /** No place in a number. */
        const val NO_PLACE: Int = Int.MIN_VALUE

        private val blurs = HashMap<Int, MaskFilter>()

        /** Blur masks by quarter pixel, shared: each is a native object. Main thread only. */
        internal fun blur(radiusPx: Float): MaskFilter? {
            val quarters = (radiusPx * 4f).roundToInt()
            if (quarters <= 0) return null
            if (blurs.size > 96) blurs.clear()
            return blurs.getOrPut(quarters) {
                BlurMaskFilter(quarters / 4f, BlurMaskFilter.Blur.NORMAL)
            }
        }

        private fun advance(paint: Paint, text: String, at: Int): Float =
            if (at == 0) 0f
            else paint.getRunAdvance(text, 0, text.length, 0, text.length, false, at)

        /** One line that reads left to right throughout (numbers do, in every script). */
        private fun fits(text: String, rtl: Boolean): Boolean {
            if (text.isEmpty() || text.length > MAX_CHARS || text.indexOf('\n') >= 0) return false
            if (!rtl && text.all { it < '\u0590' }) return true
            val bidi =
                Bidi(
                    text,
                    if (rtl) Bidi.DIRECTION_DEFAULT_RIGHT_TO_LEFT
                    else Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT,
                )
            return bidi.runCount == 1 && bidi.getRunLevel(0) % 2 == 0
        }

        /** [text] in graphemes, digits and the marks between them with their place. */
        fun cells(text: String): List<Cell> {
            val places = places(text)
            val out = ArrayList<Cell>(text.length)
            if (text.all { it < '\u0300' }) {
                for (i in text.indices) out += Cell(text[i].toString(), i, i + 1, places[i])
                return out
            }
            val breaks = BreakIterator.getCharacterInstance()
            breaks.setText(text)
            var start = breaks.first()
            var end = breaks.next()
            while (end != BreakIterator.DONE) {
                out += Cell(text.substring(start, end), start, end, places[start])
                start = end
                end = breaks.next()
            }
            return out
        }

        private fun isGrouping(c: Char) =
            c == ',' || c == '\u066C' || c == '\u00A0' || c == '\u202F' || c == '\u2019'

        /** Inside a number: a digit, or one mark with a digit on both sides. */
        private fun inNumber(text: String, i: Int): Boolean =
            text[i].isDigit() ||
                ((text[i] == '.' || text[i] == '\u066B' || isGrouping(text[i])) &&
                    i > 0 &&
                    i < text.length - 1 &&
                    text[i - 1].isDigit() &&
                    text[i + 1].isDigit())

        /** The end of the whole part of the number in `[start, end)`. */
        private fun wholeEnd(text: String, start: Int, end: Int): Int {
            var last = -1
            var marks = 0
            for (i in start until end) {
                if (text[i].isDigit()) continue
                if (last >= 0 && text[last] == text[i]) marks++ else marks = 1
                last = i
            }
            if (last < 0 || marks > 1) return end // none, or a mark repeated: it groups
            val mixed = (start until last).any { !text[it].isDigit() }
            // 1,234 groups; 1.234 and 1,5 don't.
            if (!mixed && isGrouping(text[last]) && end - last - 1 == 3) return end
            return last
        }

        /**
         * For each character, its place in the number it belongs to: 0 for ones, 1 for tens, -1 for
         * tenths; a mark has the place of the digit on its left. [NO_PLACE] outside numbers.
         */
        internal fun places(text: String): IntArray {
            val out = IntArray(text.length) { NO_PLACE }
            var i = 0
            while (i < text.length) {
                if (!text[i].isDigit()) {
                    i++
                    continue
                }
                var end = i + 1
                while (end < text.length && inNumber(text, end)) end++
                val whole = wholeEnd(text, i, end)
                var place = 0
                for (j in whole - 1 downTo i) out[j] = if (text[j].isDigit()) place++ else place
                place = 0
                for (j in whole until end) out[j] = if (text[j].isDigit()) --place else place
                i = end
            }
            return out
        }

        private const val GAP = 10
        private const val DIGIT = 10
        private const val LETTER = 15
        private const val NEVER = 100_000

        private fun cost(a: Cell, b: Cell): Int {
            if (a.place != b.place) return NEVER
            if (a.text == b.text) return 0
            if (a.place == NO_PLACE)
                return if (a.text.isBlank() || b.text.isBlank()) NEVER else LETTER
            return if (a.text[0].isDigit() && b.text[0].isDigit()) DIGIT else NEVER
        }

        /**
         * Which old cell each new one continues, or -1: the cheapest way to turn [from] into [to],
         * aligned to the right where several cost the same, as numbers are.
         */
        internal fun match(from: List<Cell>, to: List<Cell>): IntArray {
            val n = from.size
            val m = to.size
            val w = m + 1
            val best = IntArray((n + 1) * w)
            for (i in 1..n) best[i * w] = i * GAP
            for (j in 1..m) best[j] = j * GAP
            for (i in 1..n) {
                for (j in 1..m) {
                    best[i * w + j] =
                        minOf(
                            best[(i - 1) * w + j - 1] + cost(from[i - 1], to[j - 1]),
                            best[(i - 1) * w + j] + GAP,
                            best[i * w + j - 1] + GAP,
                        )
                }
            }
            val out = IntArray(m) { -1 }
            var i = n
            var j = m
            while (i > 0 && j > 0) {
                val here = best[i * w + j]
                when (here) {
                    best[(i - 1) * w + j - 1] + cost(from[i - 1], to[j - 1]) -> out[--j] = --i
                    best[(i - 1) * w + j] + GAP -> i--
                    else -> j--
                }
            }
            return out
        }

        /** The numbers in [text], in order, with a minus sign right before one counted. */
        private fun numbers(text: String): List<Double> {
            val places = places(text)
            val out = ArrayList<Double>()
            var i = 0
            while (i < text.length) {
                if (places[i] == NO_PLACE) {
                    i++
                    continue
                }
                val start = i
                var value = 0.0
                // A place never grows inside one number, so "12:30" can't run together here either:
                // its colon has none.
                while (i < text.length && places[i] != NO_PLACE) {
                    if (text[i].isDigit()) {
                        value += Character.digit(text[i], 10) * Math.pow(10.0, places[i].toDouble())
                    }
                    i++
                }
                val negative = start > 0 && (text[start - 1] == '-' || text[start - 1] == '\u2212')
                out += if (negative) -value else value
            }
            return out
        }

        /** Whether the first number that differs got smaller. */
        internal fun countsDown(old: String, new: String): Boolean {
            val a = numbers(old)
            val b = numbers(new)
            for (i in 0 until min(a.size, b.size)) if (a[i] != b[i]) return b[i] < a[i]
            return false
        }
    }
}
