package crow.ui

import android.graphics.BitmapFactory
import crow.runtime.BackEvent
import crow.runtime.BackStack
import crow.runtime.NavHost
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * Shared elements under a photo-viewer style transition: a multi-depth screen pushed over one that
 * arrived under another transition, a key with an off-screen copy (a pager's neighbour page), and a
 * drag that carries the element with the finger.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedFlightTest {

    private val red = 0xFFFF0000.toInt()
    private val green = 0xFF00FF00.toInt()

    /** Two layers visible, a vertical drag, and the shared element following the finger. */
    private val viewer =
        spatialTransition(
            visibleDepth = 2,
            gesture = NavGesture.Drag(Orientation.Vertical, zone = GestureZone.FullScreen),
            settle = SettlePolicy(distanceThreshold = 0.15f),
            sharedFollowsDrag = true,
        ) { pose ->
            if (pose.depth < 0f) alpha = (1f + pose.depth).coerceIn(0f, 1f)
        }

    private fun app(stack: BackStack<String>): HeadlessApp =
        headless(widthDp = 360, heightDp = 640, density = 1f) {
            NavHost(
                stack,
                transition = CupertinoSlideTransition(),
                // The grid arrives under the slide; only the viewer uses the multi-depth
                // transition.
                transitionFor = { from, to ->
                    if (from == "viewer" || to == "viewer") viewer else null
                },
            ) { route ->
                if (route == "grid") {
                    Box(Modifier.fillMaxSize().background(0xFF000000.toInt())) {
                        // An off-screen copy registered first, the way a pager keeps a neighbour
                        // page.
                        Box(Modifier.graphicsLayer { translationX = 2000f }) {
                            Box(
                                Modifier.padding(start = 40.dp, top = 40.dp)
                                    .size(80.dp)
                                    .background(green)
                                    .sharedElement("hero")
                            ) {}
                        }
                        Box(
                            Modifier.padding(start = 40.dp, top = 40.dp)
                                .size(80.dp)
                                .background(red)
                                .sharedElement("hero")
                        ) {}
                    }
                } else {
                    Box(Modifier.fillMaxSize().background(0xFF000000.toInt())) {
                        Box(
                            Modifier.padding(start = 80.dp, top = 220.dp)
                                .size(200.dp)
                                .background(red)
                                .sharedElement("hero")
                        ) {}
                    }
                }
            }
        }

    private fun HeadlessApp.pixels(name: String): android.graphics.Bitmap {
        val file = File("build/shared-flight-test/$name.png").apply { parentFile?.mkdirs() }
        png(file)
        return BitmapFactory.decodeFile(file.absolutePath)
    }

    @Test
    fun aMultiDepthPushFliesTheVisibleCopyFromTheScreenItCovers() {
        val stack = BackStack("grid")
        app(stack).use { app ->
            app.settle()
            stack.push("viewer")
            app.frame(16L)
            assertEquals(1, app.host.overlays.size, "the push flies the shared element")
            val bmp = app.pixels("push")
            var greenPixels = 0
            for (y in 0 until bmp.height step 4) for (x in 0 until bmp.width step 4) if (
                bmp.getPixel(x, y) == green
            )
                greenPixels++
            bmp.recycle()
            assertEquals(0, greenPixels, "the off-screen copy never flies")
            app.settle()
            assertEquals(0, app.host.overlays.size, "the flight lands")
        }
    }

    @Test
    fun aDragCarriesTheElementWithTheFingerThenFliesHomeOrSpringsBack() {
        val stack = BackStack("grid")
        app(stack).use { app ->
            app.settle()
            stack.push("viewer")
            app.settle()
            val back = checkNotNull(app.host.backDispatcher)

            // 30% down: the 200 px square shrinks to 170 px about its centre and moves 200 px down.
            assertTrue(back.startGesture(BackEvent(progress = 0f)))
            back.gestureProgress(
                BackEvent(
                    progress = 0.3f,
                    touchX = 180f,
                    touchY = 500f,
                    startX = 180f,
                    startY = 300f,
                )
            )
            app.frame(16L)
            val held = app.pixels("held")
            assertEquals(
                red,
                held.getPixel(180, 590),
                "the element is under the finger, below where it rests",
            )
            assertEquals(
                0xFF000000.toInt(),
                held.getPixel(180, 230),
                "and has left its resting place",
            )
            held.recycle()

            // Let go too early: it springs back and the viewer stays.
            back.cancelGesture()
            app.frame(16L)
            assertEquals(1, app.host.overlays.size, "it springs back in a flight, not a jump")
            app.settle()
            assertEquals("viewer", stack.top.route)
            assertEquals(0, app.host.overlays.size)

            // Pull again and let go: it flies home.
            assertTrue(back.startGesture(BackEvent(progress = 0f)))
            back.gestureProgress(
                BackEvent(
                    progress = 0.3f,
                    touchX = 180f,
                    touchY = 500f,
                    startX = 180f,
                    startY = 300f,
                )
            )
            app.frame(16L)
            back.commitGesture()
            app.frame(16L)
            assertEquals(1, app.host.overlays.size, "it flies home from under the finger")
            app.settle()
            assertEquals("grid", stack.top.route)
            assertEquals(0, app.host.overlays.size, "the flight lands")
        }
    }
}
