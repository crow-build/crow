package crow.ui.test

import android.graphics.BitmapFactory
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Symbol
import crow.ui.SymbolEffect
import crow.ui.SymbolStyle
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.svgSymbol
import crow.ui.vectorSymbol
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Icons on a real host: vector symbols drawn, tinted, weighted, swapped and imported from SVG. */
@RunWith(RobolectricTestRunner::class)
class IconTest {
    private val square = vectorSymbol("square", "M4,4H20V20H4Z")
    private val bar = vectorSymbol("bar", "M11,2H13V22H11Z")

    private fun render(
        content: @crow.runtime.Ui () -> Unit,
        frames: Int = 0,
        before: (HeadlessApp) -> Unit = {},
    ): android.graphics.Bitmap {
        val out = java.io.File.createTempFile("icon", ".png")
        headless(widthDp = 48, heightDp = 48, density = 1f) {
                Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) { content() }
            }
            .use { app ->
                app.settle()
                before(app)
                if (frames > 0) app.frames(frames) else app.settle()
                app.png(out)
            }
        return BitmapFactory.decodeFile(out.path)
    }

    private fun ink(b: android.graphics.Bitmap): Int {
        var n = 0
        for (y in 0 until b.height) for (x in 0 until b.width) if (
            b.getPixel(x, y) != 0xFFFFFFFF.toInt()
        )
            n++
        return n
    }

    @Test
    fun anIconDrawsItsSymbolTintedAndScaledToItsSize() {
        val b = render({ Icon(square, size = 48.dp, tint = 0xFFFF0000.toInt()) })
        assertEquals(0xFFFF0000.toInt(), b.getPixel(24, 24), "inside the square")
        assertEquals(0xFFFFFFFF.toInt(), b.getPixel(2, 2), "the 4/24 margin, scaled to 8 px")
    }

    @Test
    fun aHeavierWeightDrawsMoreInkAndSoftDrawsRoundedCorners() {
        val regular = ink(render({ Icon(bar, size = 48.dp, tint = 0xFF000000.toInt()) }))
        val bold =
            ink(
                render({
                    Icon(bar, size = 48.dp, tint = 0xFF000000.toInt(), style = SymbolStyle.Bold)
                })
            )
        assertTrue(bold > regular * 1.2, "bold $bold vs regular $regular")
        val soft =
            render({
                Icon(square, size = 48.dp, tint = 0xFF000000.toInt(), style = SymbolStyle.Soft)
            })
        assertTrue(
            soft.getPixel(8, 8) != 0xFF000000.toInt(),
            "the soft style rounds the sharp corner",
        )
    }

    @Test
    fun changingTheSymbolSwapsItThroughATransitionAndEndsOnTheNewOne() {
        var symbol: Symbol by signal(square)
        val b =
            render({ Icon(symbol, size = 48.dp, tint = 0xFF000000.toInt()) }) { app ->
                symbol = bar
                app.frames(3)
                symbol = bar
            }
        assertEquals(0xFFFFFFFF.toInt(), b.getPixel(12, 24), "the square is gone")
        assertEquals(0xFF000000.toInt(), b.getPixel(24, 24), "the bar is drawn")
    }

    @Test
    fun anImportedSvgDrawsStrokesAndFillsAsTheSvgSays() {
        // Lucide's style: attributes on the root, a stroked circle.
        val ring =
            svgSymbol(
                """<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="9"/></svg>""",
                "ring",
            )
        val b = render({ Icon(ring, size = 48.dp, tint = 0xFF0000FF.toInt()) })
        assertEquals(0xFFFFFFFF.toInt(), b.getPixel(24, 24), "a stroke, not a fill")
        assertEquals(0xFF0000FF.toInt(), b.getPixel(24, 6), "the ring, 9/24 from the center")
        val filled =
            svgSymbol(
                """<svg viewBox="0 0 24 24"><rect x="2" y="2" width="20" height="20" rx="4"/></svg>"""
            )
        val f = render({ Icon(filled, size = 48.dp, tint = 0xFF00AA00.toInt()) })
        assertEquals(0xFF00AA00.toInt(), f.getPixel(24, 24))
        assertTrue(f.getPixel(5, 5) != 0xFF00AA00.toInt(), "rounded corner")
    }

    @Test
    fun aOneShotEffectPlaysOnATriggerChangeAndComesBackToRest() {
        var pokes by signal(0)
        val rest =
            render({
                Icon(
                    square,
                    size = 48.dp,
                    tint = 0xFF000000.toInt(),
                    effect = SymbolEffect.Wiggle,
                    trigger = pokes,
                )
            })
        val after =
            render({
                Icon(
                    square,
                    size = 48.dp,
                    tint = 0xFF000000.toInt(),
                    effect = SymbolEffect.Wiggle,
                    trigger = pokes,
                )
            }) { app ->
                pokes++
                app.frames(4)
            }
        assertEquals(ink(rest), ink(after), "back at rest after the wiggle")
    }
}
