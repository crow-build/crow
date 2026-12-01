package crow.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import crow.motion.Spring
import crow.runtime.BackEvent
import crow.runtime.BackStack
import crow.runtime.NavHost
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * Shared-element flights interrupted by the user: a drag while an open is still flying, and an open
 * while a close is still landing. Two heroes, red and blue, each with its own viewer.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedFlightInterruptTest {

    private val black = 0xFF000000.toInt()
    private val red = 0xFFFF0000.toInt()
    private val blue = 0xFF0000FF.toInt()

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
                transitionFor = { from, to ->
                    if (from != "grid" || to != "grid") viewer else null
                },
            ) { route ->
                Box(Modifier.fillMaxSize().background(black)) {
                    when (route) {
                        "grid" -> {
                            Box(
                                Modifier.padding(start = 40.dp, top = 40.dp)
                                    .size(80.dp)
                                    .background(red)
                                    .sharedElement("red")
                            ) {}
                            Box(
                                Modifier.padding(start = 160.dp, top = 40.dp)
                                    .size(80.dp)
                                    .background(blue)
                                    .sharedElement("blue")
                            ) {}
                        }
                        "viewerRed" ->
                            Box(
                                Modifier.padding(start = 80.dp, top = 220.dp)
                                    .size(200.dp)
                                    .background(red)
                                    .sharedElement("red")
                            ) {}
                        else ->
                            Box(
                                Modifier.padding(start = 80.dp, top = 220.dp)
                                    .size(200.dp)
                                    .background(blue)
                                    .sharedElement("blue")
                            ) {}
                    }
                }
            }
        }

    private fun HeadlessApp.pixels(name: String): Bitmap {
        val file = File("build/shared-flight-interrupt/$name.png").apply { parentFile?.mkdirs() }
        png(file)
        return BitmapFactory.decodeFile(file.absolutePath)
    }

    @Test
    fun aDragDuringTheOpenTurnsTheImageAroundWhereItIs() {
        val stack = BackStack("grid")
        app(stack).use { app ->
            app.settle()
            stack.push("viewerRed")
            app.frames(6) // the open is still in the air, between the thumbnail and the viewer
            val back = checkNotNull(app.host.backDispatcher)
            assertTrue(back.startGesture(BackEvent(progress = 0f)))
            back.gestureProgress(
                BackEvent(
                    progress = 0.05f,
                    touchX = 180f,
                    touchY = 330f,
                    startX = 180f,
                    startY = 300f,
                )
            )
            app.frame(16L)
            val held = app.pixels("held")
            // Taken over at its spot in the open, nudged 30 px down: not back at the 80 px
            // thumbnail.
            assertEquals(black, held.getPixel(50, 85), "it didn't jump back to the thumbnail")
            assertEquals(black, held.getPixel(270, 400), "nor ahead to the full viewer size")
            assertEquals(1, app.host.overlays.size, "one flight, the drag's")
            held.recycle()

            // Still held after the open's own spring would have ended: that spring must not land
            // anything (it would show the viewer's image again under the one being dragged).
            app.frames(40)
            val stillHeld = app.pixels("still-held")
            assertEquals(
                black,
                stillHeld.getPixel(270, 400),
                "the viewer's own image stays hidden while dragged",
            )
            stillHeld.recycle()

            back.commitGesture()
            app.settle()
            assertEquals("grid", stack.top.route)
            assertEquals(0, app.host.overlays.size, "everything landed")
            val after = app.pixels("after")
            assertEquals(red, after.getPixel(80, 80), "the thumbnail is shown again")
            assertEquals(black, after.getPixel(180, 320), "nothing is left where the viewer was")
            after.recycle()
        }
    }

    @Test
    fun anOpenWhileACloseIsLandingStillFlies() {
        val stack = BackStack("grid")
        app(stack).use { app ->
            app.settle()
            stack.push("viewerRed")
            app.settle()
            stack.pop()
            app.frames(6) // red is still flying home
            assertEquals(1, app.host.overlays.size)
            stack.push("viewerBlue")
            app.frame(16L)
            assertEquals(2, app.host.overlays.size, "blue flies open while red lands")
            app.settle()
            assertEquals(0, app.host.overlays.size)
            val open = app.pixels("open")
            assertEquals(blue, open.getPixel(180, 320), "the blue viewer is up")
            open.recycle()
        }
    }

    @Test
    fun aFlightTurnedAroundNeverLandsAgainUnderTheNextOne() {
        // Both flight engines: a push interrupted by a pop turns its flight around; the push's own
        // spring runs out while the pop's flight still flies, and must not land anything.
        turnAround(FadeTransition(Spring(400.milliseconds)))
        turnAround(SlideNavTransition(Spring(400.milliseconds)))
    }

    private fun turnAround(transition: crow.runtime.NavTransition) {
        val stack = BackStack("grid")
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                NavHost(stack, transition = transition) { route ->
                    Box(Modifier.fillMaxSize().background(black)) {
                        if (route == "grid") {
                            Box(
                                Modifier.padding(start = 40.dp, top = 40.dp)
                                    .size(80.dp)
                                    .background(red)
                                    .sharedElement("red")
                            ) {}
                        } else {
                            Box(
                                Modifier.padding(start = 80.dp, top = 220.dp)
                                    .size(200.dp)
                                    .background(red)
                                    .sharedElement("red")
                            ) {}
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                stack.push("viewer")
                app.frames(6)
                stack.pop()
                // Every frame the pop's flight is in the air, the thumbnail it flies to stays
                // hidden,
                // including after the interrupted push's own spring has run out.
                val thumbnail =
                    checkNotNull(findSized(app.root, 120)) { "no thumbnail (80 px, 40 px padding)" }
                var flying = 0
                repeat(60) {
                    app.frame(16L)
                    if (app.host.overlays.isNotEmpty()) {
                        flying++
                        assertEquals(
                            0f,
                            thumbnail.layerProperties()[0],
                            "${transition::class.simpleName} frame $it: the thumbnail showed under the flight",
                        )
                    }
                }
                assertTrue(flying > 20, "the pop flew ($flying frames)")
                app.settle()
                assertEquals(0, app.host.overlays.size)
            }
    }

    private fun findSized(node: crow.ui.node.LNode, px: Int): crow.ui.node.LNode? {
        if (node.measuredWidth == px && node.measuredHeight == px) return node
        for (i in 0 until node.childCount) findSized(node.child(i), px)?.let {
            return it
        }
        return null
    }
}
