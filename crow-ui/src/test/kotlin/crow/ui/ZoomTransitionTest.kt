package crow.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import crow.runtime.BackEvent
import crow.runtime.BackStack
import crow.runtime.NavHost
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** [ZoomTransition]: a page that comes out of its card, and goes back into it with a finger. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ZoomTransitionTest {
    private val red = 0xFFFF0000.toInt()
    private val white = 0xFFFFFFFF.toInt()
    private val blue = 0xFF0000FF.toInt()

    /** A card at (40, 300) 100 x 100, and a page with the same red at (0, 50) 360 x 360. */
    private fun app(stack: BackStack<String>): HeadlessApp =
        headless(widthDp = 360, heightDp = 640, density = 1f) {
            NavHost(stack, transition = ZoomTransition()) { route ->
                if (route == "grid") {
                    Box(Modifier.fillMaxSize().background(blue)) {
                        Box(
                            Modifier.padding(start = 40.dp, top = 300.dp)
                                .sharedElement("hero")
                                .size(100.dp)
                                .background(red)
                        ) {}
                    }
                } else {
                    Box(Modifier.fillMaxSize().background(white)) {
                        Box(
                            Modifier.padding(top = 50.dp)
                                .sharedElement("hero")
                                .size(360.dp)
                                .background(red)
                        ) {}
                    }
                }
            }
        }

    /** The bounds `[left, top, right, bottom]` of the red in what flies over the screen. */
    private fun HeadlessApp.redInFlight(): IntArray? {
        val bitmap = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        for (overlay in host.overlays.toList()) overlay(canvas)
        var bounds: IntArray? = null
        for (y in 0 until 640) for (x in 0 until 360) {
            val c = bitmap.getPixel(x, y)
            if (c ushr 24 == 0xFF && c shr 16 and 0xFF > 200 && c and 0xFF < 90) {
                val b = bounds ?: intArrayOf(x, y, x, y).also { bounds = it }
                b[0] = minOf(b[0], x)
                b[1] = minOf(b[1], y)
                b[2] = maxOf(b[2], x)
                b[3] = maxOf(b[3], y)
            }
        }
        return bounds
    }

    private fun touch(x: Float, y: Float) =
        BackEvent(
            progress = (y - 200f) / 640f,
            touchX = x,
            touchY = y,
            startX = 180f,
            startY = 200f,
        )

    @Test
    fun theElementIsOnePictureFromTheCardToThePage() {
        val stack = BackStack("grid")
        app(stack).use { app ->
            app.settle()
            stack.push("page")
            app.frame(16L)
            var last = 0
            var frames = 0
            while (app.host.overlays.isNotEmpty() && frames < 200) {
                val b = checkNotNull(app.redInFlight()) { "always there, frame $frames" }
                val width = b[2] - b[0] + 1
                assertTrue(width >= last - 1, "it only grows: $last to $width")
                // Halfway from a 100 square to a 360 one it is still a square.
                assertTrue(
                    abs(width - (b[3] - b[1] + 1)) <= 3,
                    "one picture, not two: ${b.toList()} in frame $frames",
                )
                if (frames == 0) assertTrue(width < 200, "from the card: $width")
                last = width
                frames++
                app.frame(16L)
            }
            assertTrue(frames > 5 && last > 350, "$frames frames to $last px")
        }
    }

    @Test
    fun aFingerHasThePageInEveryDirectionAndCanPutItBack() {
        val stack = BackStack("grid")
        app(stack).use { app ->
            app.settle()
            stack.push("page")
            app.settle()
            val back = checkNotNull(app.host.backDispatcher)
            assertTrue(back.startGesture(touch(180f, 200f)))
            back.gestureProgress(touch(200f, 300f))
            app.frame(16L)
            val down = checkNotNull(app.redInFlight())
            val scale = (down[2] - down[0] + 1) / 360f
            assertTrue(scale > 0.7f && scale < 0.97f, "a little smaller: $scale")
            // (180, 200) on the page was touched: it is under the finger still.
            assertEquals(200f, down[0] + 180f * scale, 2f, "x under the finger")
            assertEquals(300f, down[1] + 150f * scale, 2f, "y under the finger")

            back.gestureProgress(touch(120f, 300f))
            app.frame(16L)
            // Its left edge is off the screen by now.
            val right = checkNotNull(app.redInFlight())[2]
            assertTrue(right < 340, "sideways too: $right")

            val file = File("build/zoom-transition-test/held.png").apply { parentFile?.mkdirs() }
            app.png(file)
            val screen = BitmapFactory.decodeFile(file.absolutePath)
            fun isBlue(x: Int, y: Int) =
                screen.getPixel(x, y).let { it and 0xFF > 150 && it shr 16 and 0xFF < 60 }
            assertTrue(isBlue(180, 40), "the grid is behind the page")
            assertFalse(isBlue(180, 8), "and stands back from the edges")

            back.cancelGesture()
            app.frame(16L)
            assertEquals(1, app.host.overlays.size, "it goes back in a motion, not a jump")
            app.settle()
            assertEquals(0, app.host.overlays.size)
            assertEquals("page", stack.top.route)
        }
    }

    @Test
    fun lettingGoSendsThePageIntoItsCard() {
        val stack = BackStack("grid")
        app(stack).use { app ->
            app.settle()
            stack.push("page")
            app.settle()
            val back = checkNotNull(app.host.backDispatcher)
            assertTrue(back.startGesture(touch(180f, 200f)))
            back.gestureProgress(touch(240f, 420f))
            app.frame(16L)
            val held = checkNotNull(app.redInFlight())
            back.commitGesture()
            app.frame(16L)
            val off = checkNotNull(app.redInFlight())
            assertTrue(abs(off[0] - held[0]) < 40, "from the finger: ${held[0]} to ${off[0]}")
            val grown = (off[3] - off[1]) - (held[3] - held[1])
            assertTrue(grown <= 2, "at the size it had, not $grown px taller")

            var end = off
            repeat(200) {
                app.redInFlight()?.let { end = it }
                app.frame(16L)
            }
            assertEquals("grid", stack.top.route)
            assertEquals(0, app.host.overlays.size, "landed")
            val card = intArrayOf(40, 300, 139, 399)
            for (i in 0..3) assertTrue(abs(end[i] - card[i]) <= 2, "on the card: ${end.toList()}")
        }
    }
}
