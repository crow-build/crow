package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas
import crow.runtime.LayoutDirection
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Single-line text with right-to-left characters takes the shaped fast path (one `drawTextRun` per
 * direction) and must look exactly as the platform `StaticLayout` path draws it
 * (docs/benchmarks/TEXT-RTL.md): every case renders twice, once on the fast path and once with
 * `keepLayout` forcing the layout, and the pictures are compared.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BidiFastPathTest {

    private val samples =
        listOf(
            "مرحبا بالعالم", // Arabic
            "שלום עולם", // Hebrew
            "Hello שלום world", // Hebrew inside an LTR paragraph
            "שלום Hello עולם", // Latin inside an RTL paragraph
            "مرحبا 123 (عالم)!", // digits, mirrored brackets, trailing neutral
            "السعر: ٣٤٥ ريال", // Arabic-Indic digits
            "\u200F123 abc", // RLM first: a right-to-left paragraph of Latin text
            "x \u202Eabc\u202C y", // RLO override: "cba"
            "123 - 456", // no strong character: the layout direction decides
            "Plain Latin", // control: one LTR run
        )

    private fun textNodes(
        root: LNode,
        out: MutableList<TextNode> = mutableListOf(),
    ): List<TextNode> {
        if (root is TextNode) out += root
        for (i in 0 until root.childCount) textNodes(root.child(i), out)
        return out
    }

    private fun render(app: HeadlessApp): Bitmap {
        val bmp = Bitmap.createBitmap(app.widthPx, app.heightPx, Bitmap.Config.ARGB_8888)
        app.host.draw(Canvas(bmp))
        return bmp
    }

    /** Ink (dark pixel) bounds of a row: left, right (exclusive), or null for an empty row. */
    private fun inkSpan(bmp: Bitmap, top: Int, height: Int = ROW): IntArray? {
        var left = Int.MAX_VALUE
        var right = -1
        for (y in top until minOf(bmp.height, top + height)) for (x in 0 until bmp.width) {
            if ((bmp.getPixel(x, y) and 0xFF) < 160) {
                left = minOf(left, x)
                right = maxOf(right, x + 1)
            }
        }
        return if (right < 0) null else intArrayOf(left, right)
    }

    /**
     * How differently two rows are inked, from 0 (same) to 1: per column, the darkness summed down
     * the row, compared from each row's own ink start. Glyphs or runs in another order give a
     * different profile; a sub-pixel shift barely changes it.
     */
    private fun profileDistance(
        a: Bitmap,
        aSpan: IntArray,
        b: Bitmap,
        bSpan: IntArray,
        top: Int,
    ): Float {
        val w = maxOf(aSpan[1] - aSpan[0], bSpan[1] - bSpan[0])
        var diff = 0f
        var total = 0f
        for (i in 0 until w) {
            var da = 0f
            var db = 0f
            for (y in top until top + ROW) {
                val xa = aSpan[0] + i
                val xb = bSpan[0] + i
                if (xa < a.width) da += 255 - (a.getPixel(xa, y) and 0xFF)
                if (xb < b.width) db += 255 - (b.getPixel(xb, y) and 0xFF)
            }
            diff += kotlin.math.abs(da - db)
            total += da + db
        }
        return if (total == 0f) 0f else diff / total
    }

    @Test
    fun bidiTextOnTheFastPathLooksLikeTheLayoutPath() {
        val failures = mutableListOf<String>()
        var bidiRuns = 0
        for (dir in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            for (align in listOf(TextAlign.Start, TextAlign.End, TextAlign.Center)) {
                for (fill in listOf(true, false)) {
                    val style =
                        TextStyle(fontSizeSp = 16f, color = 0xFF000000.toInt(), textAlign = align)
                    headless(
                            widthDp = 320,
                            heightDp = samples.size * ROW,
                            density = 1f,
                            layoutDirection = dir,
                        ) {
                            Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                                for (t in samples) {
                                    val m = Modifier.height(ROW.dp)
                                    Text(
                                        t,
                                        style = style,
                                        modifier = if (fill) m.fillMaxWidth() else m,
                                    )
                                }
                            }
                        }
                        .use { app ->
                            app.settle()
                            val nodes = textNodes(app.root)
                            assertEquals(samples.size, nodes.size)
                            for (node in nodes) {
                                assertTrue(node.drawsShapedRuns, "fast path: '${node.text}' $dir")
                                if (node.shapedRunCount > 1) bidiRuns++
                            }
                            val boxes = app.findAll { it is TextNode }
                            val fast = render(app)
                            nodes.forEach { it.keepLayout = true }
                            app.settle()
                            nodes.forEach { assertTrue(!it.drawsShapedRuns) }
                            val slow = render(app)
                            for ((i, t) in samples.withIndex()) {
                                val case = "$dir $align fill=$fill '$t'"
                                val top = i * ROW
                                val f = inkSpan(fast, top)
                                val sl = inkSpan(slow, top)
                                if (f == null || sl == null) {
                                    failures += "$case: no ink"
                                    continue
                                }
                                if (kotlin.math.abs((f[1] - f[0]) - (sl[1] - sl[0])) > 1) {
                                    failures +=
                                        "$case: ink width ${f[1] - f[0]} vs ${sl[1] - sl[0]}"
                                }
                                val d = profileDistance(fast, f, slow, sl, top)
                                if (d > MAX_PROFILE_DISTANCE) failures += "$case: profile $d"
                                if (fill || align == TextAlign.Start) {
                                    // Same box: the line lands where StaticLayout puts it.
                                    if (kotlin.math.abs(f[0] - sl[0]) > 1) {
                                        failures += "$case: at x=${f[0]}, layout at ${sl[0]}"
                                    }
                                } else {
                                    // End or Center in a wrap-content box: the layout path widens
                                    // the box to the full width, the fast path doesn't. The line
                                    // stays inside its own box.
                                    val b = boxes[i]
                                    if (f[0] < b.left.toInt() - 1 || f[1] > b.right.toInt() + 1) {
                                        failures +=
                                            "$case: ink ${f[0]}..${f[1]} outside ${b.left}..${b.right}"
                                    }
                                }
                            }
                        }
                }
            }
        }
        assertTrue(bidiRuns > 0, "some samples must draw several runs")
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    /**
     * The layout path (several lines here) keeps a wrap-content box's lines inside it. StaticLayout
     * lays out at the full width and puts a right-to-left paragraph's lines at its right edge;
     * before this test that drew Hebrew in an LTR layout outside its box.
     */
    @Test
    fun wrappedLinesStayInsideAWrapContentBox() {
        val cases =
            listOf(
                LayoutDirection.Ltr to "שלום עולם\nשלום", // all lines right-aligned: shifted
                LayoutDirection.Ltr to "Hello\nשלום עולם רב", // mixed: laid out again
                LayoutDirection.Rtl to "Hello there\nworld", // RTL layout: shifted, as before
                LayoutDirection.Rtl to "שלום\nHello world again", // mixed in an RTL layout
            )
        val failures = mutableListOf<String>()
        for ((dir, text) in cases) {
            headless(widthDp = 320, heightDp = 80, density = 1f, layoutDirection = dir) {
                    Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                        Text(text, style = TextStyle(fontSizeSp = 16f, color = 0xFF000000.toInt()))
                    }
                }
                .use { app ->
                    app.settle()
                    val node = textNodes(app.root).single()
                    assertTrue(!node.drawsShapedRuns && node.lineCount == 2, "layout path: $text")
                    val b = app.findAll { it is TextNode }.single()
                    assertTrue(b.right - b.left < 300f, "wrap-content box: $text")
                    val bmp = render(app)
                    for (line in 0 until 2) {
                        val top = node.lineTop(line) + b.top.toInt()
                        val span = inkSpan(bmp, top, node.lineBottom(line) - node.lineTop(line))
                        if (span == null) {
                            failures += "$dir '$text' line $line: no ink"
                        } else if (span[0] < b.left.toInt() - 1 || span[1] > b.right.toInt() + 1) {
                            failures +=
                                "$dir '$text' line $line: ink ${span[0]}..${span[1]} outside ${b.left}..${b.right}"
                        }
                    }
                }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    private companion object {
        const val ROW = 28
        const val MAX_PROFILE_DISTANCE = 0.1f
    }
}
