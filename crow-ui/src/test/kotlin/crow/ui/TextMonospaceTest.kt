package crow.ui

import android.graphics.Typeface
import android.text.TextPaint
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.node.TextNodeStyle
import crow.ui.test.headless
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * `TextStyle.monospace` sets the typeface once on the base paint, and the typeface span stays cheap
 * when it runs per styled run on every measure and draw (docs/benchmarks/STREAM.md).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextMonospaceTest {

    private fun textNodes(root: LNode, out: MutableList<TextNode> = mutableListOf()): List<TextNode> {
        if (root is TextNode) out += root
        for (i in 0 until root.childCount) textNodes(root.child(i), out)
        return out
    }

    /** Counts `setTypeface` calls: the call a vendor hook can make expensive. */
    private class CountingPaint : TextPaint() {
        var sets = 0

        override fun setTypeface(typeface: Typeface?): Typeface? {
            sets++
            return super.setTypeface(typeface)
        }
    }

    @Test
    fun textStyleFactoryForwardsMonospace() {
        assertTrue(TextStyle(fontSize = 13.sp, monospace = true).monospace)
        assertFalse(TextStyle(fontSize = 13.sp).monospace)
    }

    @Test
    fun monospaceStyleSetsTheBaseTypefaceAndKeepsWeight() {
        assertSame(Typeface.MONOSPACE, TextNodeStyle(16f, 0, monospace = true).paint.typeface)
        val bold = TextNodeStyle(16f, 0, weight = 700, monospace = true).paint.typeface
        assertTrue(bold.isBold)
        assertNotSame(Typeface.MONOSPACE, bold)
        assertTrue(TextNodeStyle(16f, 0).paint.typeface.let { it == null || it == Typeface.DEFAULT })
    }

    @Test
    fun monospaceTextGivesEveryGlyphTheSameAdvance() {
        val mono = TextStyle(fontSize = 16.sp, monospace = true)
        val prop = TextStyle(fontSize = 16.sp)
        headless(widthDp = 400, heightDp = 200, density = 1f) {
                Column {
                    Text("iiiiiiii", style = mono)
                    Text("MMMMMMMM", style = mono)
                    Text("iiiiiiii", style = prop)
                    Text("MMMMMMMM", style = prop)
                }
            }
            .use { app ->
                val w = textNodes(app.root).map { it.measuredWidth }
                assertEquals(w[0], w[1], "monospace: i and M take the same width")
                assertTrue(w[2] < w[3], "proportional control: i is narrower than M")
            }
    }

    @Test
    fun typefaceSpanThatChangesNothingNeverSetsTheTypeface() {
        // Inline code inside a monospace code block: the base paint already is monospace.
        val mono = CountingPaint().apply { typeface = Typeface.MONOSPACE }
        mono.sets = 0
        SpanTypefaceMetricSpan(weight = null, italic = false, monospace = true).updateMeasureState(mono)
        assertSame(Typeface.MONOSPACE, mono.typeface)
        assertEquals(0, mono.sets)

        // Bold over bold.
        val bold = TextNodeStyle(16f, 0, weight = 700).paint.typeface
        val paint = CountingPaint().apply { typeface = bold }
        paint.sets = 0
        val boldSpan = SpanTypefaceMetricSpan(weight = 700, italic = false, monospace = false)
        boldSpan.updateMeasureState(paint)
        boldSpan.updateDrawState(paint)
        assertSame(bold, paint.typeface)
        assertEquals(0, paint.sets)

        // A span that does change the paint still sets it.
        SpanTypefaceMetricSpan(weight = null, italic = true, monospace = false).updateDrawState(paint)
        assertTrue(paint.typeface.isItalic && paint.typeface.isBold)
        assertEquals(1, paint.sets)
    }
}
