package crow.ui

import crow.motion.Motion
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.node.LNode
import crow.ui.node.TextChange
import crow.ui.node.TextNode
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [Modifier.animateText]: which glyphs stay, which roll, and what the layout sees meanwhile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AnimatedTextTest {
    private fun texts(node: LNode): List<TextNode> =
        if (node is TextNode) listOf(node)
        else (0 until node.childCount).flatMap { texts(node.child(it)) }

    private fun HeadlessApp.line(): TextNode = texts(root).first()

    /** Old and new, as the pairs of glyphs the match found: `9>0`, `+1`, `-4`, `7` unchanged. */
    private fun changes(old: String, new: String): String {
        val a = TextChange.cells(old)
        val b = TextChange.cells(new)
        val pairs = TextChange.match(a, b)
        val kept = pairs.toSet()
        val gone = a.indices.filter { it !in kept }.joinToString("") { "-${a[it].text}" }
        return b.indices
            .joinToString(" ") { i ->
                val from = pairs[i].takeIf { it >= 0 }?.let { a[it].text }
                when (from) {
                    null -> "+${b[i].text}"
                    b[i].text -> b[i].text
                    else -> "$from>${b[i].text}"
                }
            }
            .plus(if (gone.isEmpty()) "" else " $gone")
    }

    @Test
    fun digitsAreMatchedByPlace() {
        assertEquals("1 , 2>3 4>3 9>6", changes("1,249", "1,336"))
        assertEquals("+1 +, 9>0 9>0 9>0", changes("999", "1,000"))
        assertEquals("+1 9>0 . 5>2 +5", changes("9.5", "10.25"))
        assertEquals("1 9 -1", changes("119", "19"), "the hundred goes, not the ten")
        assertEquals("1>2 2>3 3>1", changes("123", "231"), "digits never move sideways")
        assertEquals("$ +1 5>2 . 0 0", changes("$5.00", "$12.00"))
        assertEquals("1>2 : 5>0 9>0", changes("1:59", "2:00"))
        assertEquals("1 . 2 3>4 4 , 5", changes("1.234,5", "1.244,5"), "marks the other way round")
        assertEquals("+\u06F1 \u06F9>\u06F0", changes("\u06F9", "\u06F1\u06F0"), "Persian digits")
    }

    @Test
    fun theDirectionFollowsTheNumberThatChanged() {
        assertFalse(TextChange.countsDown("1,249", "1,336"))
        assertTrue(TextChange.countsDown("1,000", "999"))
        assertTrue(TextChange.countsDown("0:10", "0:09"))
        assertTrue(TextChange.countsDown("2 of 10", "1 of 20"), "the first that differs")
        assertTrue(TextChange.countsDown("-1", "-2"))
        assertFalse(TextChange.countsDown("-1°", "3°"))
        assertTrue(TextChange.countsDown("1.5", "1.25"))
        assertFalse(TextChange.countsDown("Play", "Pause"))
    }

    @Test
    fun anyTwoTextsMatchInOrderAndOnlyWhereTheyMay() {
        val random = Random(7)
        val alphabet = "0123456789,.: abé-"
        repeat(3_000) {
            val (a, b) =
                List(2) {
                    String(CharArray(random.nextInt(1, 12)) { alphabet[random.nextInt(alphabet.length)] })
                }
            val from = TextChange.cells(a)
            val to = TextChange.cells(b)
            val pairs = TextChange.match(from, to)
            assertEquals(a, from.joinToString("") { it.text })
            var last = -1
            for ((i, p) in pairs.withIndex()) {
                if (p < 0) continue
                assertTrue(p > last, "$a to $b: glyphs cross")
                last = p
                assertEquals(from[p].place, to[i].place, "$a to $b: a digit left its place")
            }
            if (a == b) assertTrue(pairs.indices.all { pairs[it] == it })
        }
    }

    @Test
    fun aChangeRollsWhatDiffersAndEndsAsPlainText() {
        var value by signal("1,249")
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                Text(value, modifier = Modifier.animateText())
            }
            .use { app ->
                app.settle()
                val line = app.line()
                val change = checkNotNull(line.textChange)
                assertFalse(change.isRunning, "nothing moves on the first frame")

                value = "1,336"
                app.frame(dtMillis = 16L)
                assertEquals(listOf("(2)", "(4)", "(9)", "1", ",", "3", "3", "6"), change.describe())
                assertEquals("1,336", line.text.toString(), "screen readers get it at once")
                repeat(5) { app.frame(dtMillis = 16L) }
                val shown = change.shown()
                assertEquals(1f, shown[3], "the thousand doesn't move")
                assertTrue(shown[5] > shown[6] && shown[6] > shown[7], "one after another: $shown")

                app.settle()
                assertFalse(change.isRunning)
            }
    }

    @Test
    fun whatIsNextToItMovesAlongWithTheWidth() {
        var value by signal("99")
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                Row {
                    Text(value, modifier = Modifier.animateText())
                    Text("items")
                }
            }
            .use { app ->
                app.settle()
                val before = app.find("items").left
                value = "10,000,000"
                app.frame(dtMillis = 16L)
                app.frame(dtMillis = 16L)
                val during = app.find("items").left
                app.settle()
                val after = app.find("items").left
                assertTrue(during > before, "$before to $during")
                assertTrue(during < after, "$during to $after: on its way, not there at once")

                value = "99"
                app.settle()
                assertEquals(before, app.find("items").left)
            }
    }

    @Test
    fun aValueThatChangesEveryFrameStaysReadable() {
        var value by signal(100)
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                Text("$value", modifier = Modifier.animateText())
            }
            .use { app ->
                app.settle()
                val change = checkNotNull(app.line().textChange)
                repeat(40) {
                    value += 1
                    app.frame(dtMillis = 16L)
                }
                val live = change.describe().zip(change.shown()).filter { !it.first.startsWith("(") }
                assertEquals("140", live.joinToString("") { it.first })
                assertEquals(1f, change.shown().last(), "the ones are sharp")
                assertEquals(listOf("1", "4", "0"), change.describe(), "no ghosts")
                app.settle()
                assertFalse(change.isRunning)
            }
    }

    @Test
    fun whatCannotRollChangesAtOnce() {
        var value by signal("12")
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                Text(value, modifier = Modifier.animateText())
            }
            .use { app ->
                app.settle()
                val change = checkNotNull(app.line().textChange)
                for (next in listOf("two\nlines", "13", "", "14", "سلام دنیا", "15", "x".repeat(80))) {
                    value = next
                    app.frame(dtMillis = 16L)
                    assertFalse(change.isRunning, "to \"${next.take(12)}\"")
                    app.settle()
                }
                val scale = Motion.timeScale
                value = "20"
                app.settle()
                try {
                    Motion.timeScale = 0f
                    value = "21"
                    app.frame(dtMillis = 16L)
                    assertFalse(change.isRunning, "with animations turned off")
                } finally {
                    Motion.timeScale = scale
                }
            }
    }
}
