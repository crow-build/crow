package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Canvas
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.background
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.drawWithContent
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Custom drawing: `drawBehind`, `drawWithContent` and `Canvas`, tracked by a reaction. */
@RunWith(RobolectricTestRunner::class)
class DrawTest {
    private val Red = 0xFFFF0000.toInt()
    private val Blue = 0xFF0000FF.toInt()
    private val Green = 0xFF00FF00.toInt()

    private fun HeadlessApp.pixels(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(AndroidCanvas(bitmap))
        return bitmap
    }

    @Test
    fun aDrawingFillsTheBoxAtItsPlaceInTheChain() {
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Column {
                    // Before padding: covers it. After padding: only the inner box.
                    Box(Modifier.drawBehind { drawRect(Red) }.padding(all = 10.dp).size(10.dp))
                    Box(Modifier.padding(all = 10.dp).drawBehind { drawRect(Blue) }.size(10.dp))
                }
            }
            .use { app ->
                app.settle()
                val px = app.pixels()
                assertEquals(Red, px.getPixel(2, 2)) // in the first box's padding
                assertEquals(Red, px.getPixel(15, 15))
                assertEquals(0, px.getPixel(2, 32)) // in the second box's padding: not painted
                assertEquals(Blue, px.getPixel(15, 45))
            }
    }

    @Test
    fun aDrawBlockReRecordsOnlyWhenWhatItReadChanges() {
        var color by signal(Red)
        var unrelated by signal(0)
        var runs = 0
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Canvas(Modifier.size(20.dp)) {
                    runs++
                    drawCircle(color)
                }
            }
            .use { app ->
                app.settle()
                assertEquals(Red, app.pixels().getPixel(10, 10))
                val before = runs

                unrelated = 1
                app.settle()
                app.pixels()
                assertEquals(before + 1, runs) // only the test's own redraw ran it

                color = Blue
                app.settle()
                assertEquals(before + 2, runs) // the change re-recorded it on the next frame
                assertEquals(Blue, app.pixels().getPixel(10, 10))
            }
    }

    @Test
    fun drawWithContentDecidesWhereTheChildrenGo() {
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Column {
                    Box(
                        Modifier.size(20.dp).drawWithContent {
                            drawContent()
                            drawRect(Green, right = width / 2)
                        }
                    ) {
                        Box(Modifier.size(20.dp).background(Red))
                    }
                    Box(
                        Modifier.size(20.dp).drawWithContent { drawRect(Blue) }
                    ) { // content left out: hidden
                        Box(Modifier.size(20.dp).background(Red))
                    }
                }
            }
            .use { app ->
                app.settle()
                val px = app.pixels()
                assertEquals(Green, px.getPixel(5, 10)) // drawn over the child
                assertEquals(Red, px.getPixel(15, 10)) // the child, where nothing covers it
                assertEquals(Blue, px.getPixel(15, 30))
            }
    }

    @Test
    fun bothKindsOfBlockOnOneNodeKeepTrackingWhatTheyRead() {
        var behindColor by signal(Red)
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Box(
                    Modifier.size(20.dp)
                        .drawBehind { drawRect(behindColor) }
                        .drawWithContent {
                            drawContent()
                            drawRect(Green, top = height / 2)
                        }
                )
            }
            .use { app ->
                app.settle()
                assertEquals(Red, app.pixels().getPixel(10, 5))
                behindColor = Blue // read only by drawBehind
                app.settle()
                val px = app.pixels()
                assertEquals(Blue, px.getPixel(10, 5))
                assertEquals(Green, px.getPixel(10, 15))
            }
    }

    @Test
    fun drawContentKeepsTheChildrenInPlaceAfterPadding() {
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Column {
                    Box(Modifier.padding(all = 10.dp).drawWithContent { drawContent() }) {
                        Box(Modifier.size(10.dp).background(Red))
                    }
                }
            }
            .use { app ->
                app.settle()
                val px = app.pixels()
                assertEquals(Red, px.getPixel(15, 15)) // where the child is laid out
                assertEquals(0, px.getPixel(25, 25)) // not shifted by the padding again
            }
    }

    @Test
    fun severalDrawingsStackAndOneBeforeTheBackgroundIsUnderIt() {
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Column {
                    Box(
                        Modifier.size(20.dp)
                            .drawBehind { drawRect(Red) }
                            .drawBehind { drawRect(Blue, right = width / 2) }
                    )
                    Box(
                        Modifier.size(20.dp).drawBehind { drawRect(Red) }.background(Green)
                    ) // the background covers it
                    Box(
                        Modifier.size(20.dp).background(Green).drawBehind {
                            drawRect(Red, right = width / 2)
                        }
                    ) // over it
                }
            }
            .use { app ->
                app.settle()
                val px = app.pixels()
                assertEquals(Blue, px.getPixel(5, 10))
                assertEquals(Red, px.getPixel(15, 10))
                assertEquals(Green, px.getPixel(10, 30))
                assertEquals(Red, px.getPixel(5, 50))
                assertEquals(Green, px.getPixel(15, 50))
            }
    }
}
