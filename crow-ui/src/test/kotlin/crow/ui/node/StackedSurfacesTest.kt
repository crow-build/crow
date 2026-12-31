package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import crow.runtime.LayoutDirection
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.style
import crow.ui.Box
import crow.ui.Brush
import crow.ui.CircleShape
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.VerticalGradient
import crow.ui.WithLayoutDirection
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Several backgrounds or borders in one chain: each is drawn at its place, as in Compose. */
@RunWith(RobolectricTestRunner::class)
class StackedSurfacesTest {
    private val Red = 0xFFFF0000.toInt()
    private val Blue = 0xFF0000FF.toInt()
    private val Green = 0xFF00FF00.toInt()

    private fun HeadlessApp.pixels(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(AndroidCanvas(bitmap))
        return bitmap
    }

    private fun drawn(content: @Ui () -> Unit): Bitmap =
        headless(widthDp = 100, heightDp = 100, density = 1f, content = content).use {
            it.settle()
            it.pixels()
        }

    @Test
    fun everyBorderIsDrawnAtItsPlaceInTheChain() {
        val px = drawn {
            Box(Modifier.border(4.dp, Red).padding(all = 10.dp).border(4.dp, Blue).size(40.dp))
        }
        assertEquals(Red, px.getPixel(2, 30))
        assertEquals(0, px.getPixel(7, 30)) // the padding between them
        assertEquals(Blue, px.getPixel(12, 30))
        assertEquals(0, px.getPixel(30, 30))
    }

    @Test
    fun theOuterOfTwoBordersOnOneBoxIsOnTop() {
        val px = drawn { Box(Modifier.border(4.dp, Red).border(8.dp, Blue).size(40.dp)) }
        assertEquals(Red, px.getPixel(2, 20))
        assertEquals(Blue, px.getPixel(6, 20))
    }

    @Test
    fun everyBackgroundIsDrawnInItsOwnShape() {
        val px = drawn {
            Box(
                Modifier.background(Red)
                    .padding(all = 10.dp)
                    .background(Blue, CircleShape)
                    .size(40.dp)
            )
        }
        assertEquals(Red, px.getPixel(2, 2))
        assertEquals(Red, px.getPixel(11, 11)) // outside the circle
        assertEquals(Blue, px.getPixel(30, 30))
    }

    @Test
    fun aLaterBackgroundCoversADrawingBeforeIt() {
        val px = drawn {
            Box(
                Modifier.background(Red)
                    .drawBehind { drawRect(Green) }
                    .padding(all = 10.dp)
                    .background(Blue)
                    .size(20.dp)
            )
        }
        assertEquals(Green, px.getPixel(5, 5))
        assertEquals(Blue, px.getPixel(20, 20))
    }

    @Test
    fun gradientsAndBrushesStackToo() {
        val px = drawn {
            Box(
                Modifier.background(Red)
                    .padding(all = 10.dp)
                    .background(VerticalGradient(Green, Green))
                    .padding(all = 10.dp)
                    .background(Brush.solid(Blue))
                    .size(20.dp)
            )
        }
        assertEquals(Red, px.getPixel(5, 5))
        assertEquals(Green, px.getPixel(15, 15))
        assertEquals(Blue, px.getPixel(30, 30))
    }

    @Test
    fun aClipCutsOnlyWhatComesAfterIt() {
        val px = drawn {
            Box(
                Modifier.background(Red)
                    .background(Blue)
                    .border(2.dp, Red)
                    .clip(CircleShape)
                    .background(Green)
                    .border(4.dp, Blue)
                    .size(40.dp)
            )
        }
        assertEquals(Red, px.getPixel(1, 1)) // the border before the clip keeps its corner
        assertEquals(Blue, px.getPixel(4, 4)) // so does the background before it
        assertEquals(Green, px.getPixel(20, 20))
        assertEquals(Blue, px.getPixel(3, 20)) // the second border, inside the first
    }

    @Test
    fun roundedCornersOfAStackedSurfaceFollowTheLayoutDirection() {
        val shape = RoundedCornerShape(topStart = 20.dp)
        val px = drawn {
            WithLayoutDirection(LayoutDirection.Rtl) {
                Box(Modifier.background(Red).background(Blue, shape).size(40.dp))
            }
        }
        val left = if (px.getPixel(5, 5) == 0) 60 else 0 // where the box is in the window
        assertEquals(Blue, px.getPixel(left + 1, 1))
        assertEquals(Red, px.getPixel(left + 38, 1)) // start is on the right
    }

    @Test
    fun colorsOfStackedSurfacesStayLive() {
        var on by signal(false)
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Box(
                    Modifier.background(if (on) Green else Red)
                        .border(4.dp, if (on) Red else Green)
                        .padding(all = 10.dp)
                        .background(if (on) Red else Blue)
                        .border(4.dp, if (on) Blue else Red)
                        .size(40.dp)
                )
            }
            .use { app ->
                app.settle()
                app.pixels().let { px ->
                    assertEquals(
                        listOf(Green, Red, Red, Blue),
                        listOf(2, 7, 12, 30).map { px.getPixel(it, 30) },
                    )
                }
                on = true
                app.settle()
                app.pixels().let { px ->
                    assertEquals(
                        listOf(Red, Green, Blue, Red),
                        listOf(2, 7, 12, 30).map { px.getPixel(it, 30) },
                    )
                }
            }
    }

    /** State the compiler binds straight to its target, behind a chain it can't see into. */
    @Ui
    private fun Selectable(modifier: Modifier, onToggle: (() -> Unit) -> Unit) {
        var on by signal(false)
        onToggle { on = !on }
        Box(
            modifier
                .background(if (on) Green else Blue)
                .border(4.dp, if (on) Blue else Green)
                .size(20.dp)
        )
    }

    @Test
    fun aComponentsOwnStateRecolorsItsOwnSurfaceNotTheCallers() {
        var toggle = {}
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Selectable(
                    Modifier.background(Red).border(2.dp, Red).padding(all = 10.dp),
                    onToggle = { toggle = it },
                )
            }
            .use { app ->
                fun row() = app.pixels().let { px -> listOf(1, 5, 12, 20).map { px.getPixel(it, 20) } }
                app.settle()
                assertEquals(listOf(Red, Red, Green, Blue), row())
                toggle()
                app.settle()
                assertEquals(listOf(Red, Red, Blue, Green), row())
            }
    }

    @Test
    fun aStylesBorderDoesNotReplaceTheOneBeforeIt() {
        val px = drawn {
            Box(
                Modifier.border(4.dp, Red)
                    .padding(all = 10.dp)
                    .style(style { border(4.dp, Blue) })
                    .size(20.dp)
            )
        }
        assertEquals(Red, px.getPixel(2, 20))
        assertEquals(Blue, px.getPixel(12, 20))
    }
}
