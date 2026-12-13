package crow.ui.test

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.GlassStyle
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Text
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.glass
import crow.ui.size
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Glass on a software canvas (the harness, old devices): the frosted fallback under the node's
 * children; and glass never takes input from what's beneath unless it is clickable itself. The
 * hardware path (blur and lens) is verified on a device; see docs/proposal/LENS.md.
 */
@RunWith(RobolectricTestRunner::class)
class GlassTest {
    @Test
    fun fallbackRimFadesAtBothEndsAndPicksUpTheFill() {
        fun render(color: Int): Bitmap {
            val out = java.io.File.createTempFile("rim", ".png")
            try {
                headless(widthDp = 160, heightDp = 60, density = 1f) {
                    Box(
                        Modifier.size(160.dp, 60.dp)
                            .glass(
                                GlassStyle(fallback = color, rimWidth = 2.dp, shadow = null),
                                RoundedCornerShape(30.dp),
                            )
                    )
                }.use { app ->
                    app.settle()
                    app.png(out)
                }
                return BitmapFactory.decodeFile(out.path)
            } finally {
                out.delete()
            }
        }
        fun lift(level: Int): Int {
            val color = android.graphics.Color.rgb(level, level, level)
            val bmp = render(color)
            for (x in listOf(0, 159)) assertEquals(level, bmp.getPixel(x, 30) and 255)
            for (y in listOf(0, 59)) {
                assertTrue((bmp.getPixel(80, y) and 255) > level)
            }
            return (bmp.getPixel(80, 0) and 255) - level
        }
        assertTrue(lift(100) > lift(30))
    }

    @Test
    fun withoutAPlatformBlurGlassIsAFrostedFillUnderItsChildren() {
        val out = java.io.File.createTempFile("glass", ".png")
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize().background(0xFFFF0000.toInt())) {
                    Box(
                        Modifier.size(100.dp, 100.dp)
                            .glass(
                                GlassStyle(fallback = 0xFF00FF00.toInt(), shadow = null),
                                RoundedCornerShape(8.dp),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("On glass")
                    }
                }
            }
            .use { app ->
                app.settle()
                app.find("On glass")
                app.png(out)
            }
        val bmp: Bitmap = BitmapFactory.decodeFile(out.path)
        assertEquals(0xFF00FF00.toInt(), bmp.getPixel(10, 50), "the frost covers the surface")
        assertEquals(0xFFFF0000.toInt(), bmp.getPixel(150, 150), "outside, what's beneath shows")
        assertTrue(bmp.getPixel(1, 1) != 0xFF00FF00.toInt(), "the rounded corner is cut")
    }

    @Test
    fun tapsGoThroughGlassThatIsNotClickableAndToGlassThatIs() {
        var below by signal(0)
        var onGlass = 0
        headless(widthDp = 300, heightDp = 300) {
                Box(Modifier.fillMaxSize().clickable { below++ }) {
                    Box(Modifier.size(100.dp, 100.dp).glass())
                }
            }
            .use { app ->
                app.settle()
                app.tap(50f, 50f)
                assertEquals(1, below)
            }
        headless(widthDp = 300, heightDp = 300) {
                Box(Modifier.fillMaxSize().clickable { below++ }) {
                    Box(Modifier.size(100.dp, 100.dp).glass().clickable { onGlass++ })
                }
            }
            .use { app ->
                app.settle()
                app.tap(50f, 50f)
                assertEquals(1, onGlass)
                assertEquals(1, below)
            }
    }
}
