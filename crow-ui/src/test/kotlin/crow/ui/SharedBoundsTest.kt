package crow.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import crow.motion.Motion
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.node.LNode
import crow.ui.node.isConcealed
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** [Modifier.sharedBounds]: one element in two places of a screen, moving between them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedBoundsTest {
    private lateinit var env: UiEnv

    @Suppress("UnusedReceiverParameter") // reads better at the call
    private fun HeadlessApp.match(): SharedBoundsMatch? = env.sharedBounds["card"]

    private fun concealed(node: LNode): Int =
        (if (node.isConcealed) 1 else 0) + (0 until node.childCount).sumOf { concealed(node.child(it)) }

    private val small = listOf(0f, 0f, 40f, 40f)
    private val large = listOf(0f, 100f, 200f, 120f)

    @Ui
    private fun Card(@Once big: Boolean) {
        env = (currentUiScope() as UiNodeScope).env
        Box(Modifier.fillMaxSize()) {
            Box(
                Modifier.padding(top = if (big) 100.dp else 0.dp)
                    .sharedBounds("card")
                    .size(if (big) 200.dp else 40.dp, if (big) 120.dp else 40.dp)
                    .background(0xFF336699.toInt(), RoundedCornerShape(if (big) 30.dp else 20.dp))
            ) {}
        }
    }

    private fun assertBetween(rect: FloatArray) {
        assertTrue(rect[1] > small[1] && rect[1] < large[1] + 8f, "y ${rect[1]}")
        assertTrue(rect[2] > small[2] && rect[2] < large[2] + 16f, "w ${rect[2]}")
    }

    @Test
    fun anElementGoesFromTheNodeThatLeftToTheOneThatCame() {
        var big by signal(false)
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                if (big) Card(true) else Card(false)
            }
            .use { app ->
                app.settle()
                assertNull(app.match()?.drawnRect(), "at rest it is just a node")
                assertEquals(0, concealed(app.root))

                big = true
                app.frame(dtMillis = 16L)
                val first = checkNotNull(app.match()?.drawnRect()) { "drawn from the first frame" }
                assertTrue(abs(first[2] - 40f) < 12f, "setting off from the old size: ${first[2]}")
                assertEquals(1, concealed(app.root), "the node itself waits")
                repeat(5) { app.frame(dtMillis = 16L) }
                assertBetween(checkNotNull(app.match()?.drawnRect()))

                app.settle()
                assertNull(app.match()?.drawnRect())
                assertEquals(0, concealed(app.root), "and takes over when it lands")
            }
    }

    @Test
    fun turningBackGoesOnFromWhereTheElementIs() {
        var big by signal(false)
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                AnimatedContent(big) { now -> Card(now) }
            }
            .use { app ->
                app.settle()
                big = true
                repeat(7) { app.frame(dtMillis = 16L) }
                val halfway = checkNotNull(app.match()?.drawnRect())
                assertBetween(halfway)
                assertEquals(2, concealed(app.root), "the exit ghost is part of the same element")

                big = false // revives the ghost: nothing new is mounted
                app.frame(dtMillis = 16L)
                val after = checkNotNull(app.match()?.drawnRect())
                assertTrue(
                    after[2] > halfway[2] - 20f,
                    "it has speed the other way, so it can't have jumped back: ${halfway[2]} to ${after[2]}",
                )
                app.settle()
                assertNull(app.match()?.drawnRect())
                assertEquals(0, concealed(app.root))
            }
    }

    @Test
    fun anElementGoesBetweenTwoThatShowAndHide() {
        var big by signal(false)
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                AnimatedVisibility(!big) { Card(false) }
                AnimatedVisibility(big) { Card(true) }
            }
            .use { app ->
                app.settle()
                big = true
                repeat(6) { app.frame(dtMillis = 16L) }
                val halfway = checkNotNull(app.match()?.drawnRect())
                assertBetween(halfway)

                big = false // the first one is still there, on its way out, and comes back
                repeat(3) { app.frame(dtMillis = 16L) }
                val turned = checkNotNull(app.match()?.drawnRect())
                repeat(5) { app.frame(dtMillis = 16L) }
                val back = checkNotNull(app.match()?.drawnRect())
                assertTrue(back[2] < turned[2], "on its way back: ${turned[2]} to ${back[2]}")
                app.settle()
                assertNull(app.match()?.drawnRect())
                assertEquals(0, concealed(app.root))
            }
    }

    @Test
    fun anElementThatOnlyLeavesLeavesNothingBehind() {
        var shown by signal(true)
        headless(widthDp = 320, heightDp = 480, density = 1f) { if (shown) Card(false) }
            .use { app ->
                app.settle()
                shown = false
                app.settle()
                assertNull(app.match(), "the key is forgotten")
                shown = true
                app.frame(dtMillis = 16L)
                assertNull(app.match()?.drawnRect(), "coming later is arriving, not moving")
                app.settle()
                assertEquals(0, concealed(app.root))
            }
    }

    @Test
    fun withoutAnimationsTheChangeIsImmediate() {
        var big by signal(false)
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                if (big) Card(true) else Card(false)
            }
            .use { app ->
                app.settle()
                val scale = Motion.timeScale
                try {
                    Motion.timeScale = 0f
                    big = true
                    app.frame(dtMillis = 16L)
                    assertNull(app.match()?.drawnRect())
                    assertEquals(0, concealed(app.root))
                } finally {
                    Motion.timeScale = scale
                }
            }
    }

    /** What the element in flight draws, on a clear bitmap. */
    private fun HeadlessApp.flight(): Bitmap {
        val bitmap = Bitmap.createBitmap(320, 480, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        for (overlay in host.overlays.toList()) overlay(canvas)
        return bitmap
    }

    @Test
    fun aTranslucentContainerIsOneEvenSurface() {
        var big by signal(false)
        val glass = 0x40000000
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                AnimatedContent(big) { now ->
                    env = (currentUiScope() as UiNodeScope).env
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            Modifier.sharedBounds("card")
                                .size(200.dp, if (now) 300.dp else 40.dp)
                                .background(glass)
                        ) {
                            Box(Modifier.size(1.dp)) {}
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                big = true
                repeat(7) { app.frame(dtMillis = 16L) }
                val rect = checkNotNull(app.match()?.drawnRect())
                assertTrue(rect[3] > 80f && rect[3] < 290f, "halfway: ${rect[3]}")
                val seen = app.flight()
                val column = (4 until rect[3].toInt() - 4).map { seen.getPixel(100, it) ushr 24 }
                assertEquals(listOf(0x40), column.distinct(), "both backgrounds on top of each other")
            }
    }

    @Test
    fun aPictureInFlightHasOneSetOfCorners() {
        var big by signal(false)
        headless(widthDp = 320, heightDp = 480, density = 1f) {
                AnimatedContent(big) { now ->
                    env = (currentUiScope() as UiNodeScope).env
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            Modifier.sharedBounds("card")
                                .size(if (now) 200.dp else 40.dp)
                                .background(
                                    0xFF336699.toInt(),
                                    RoundedCornerShape(if (now) 0.dp else 20.dp),
                                )
                        ) {}
                    }
                }
            }
            .use { app ->
                app.settle()
                big = true
                repeat(5) { app.frame(dtMillis = 16L) }
                val side = checkNotNull(app.match()?.drawnRect())[2]
                assertTrue(side > 60f && side < 190f, "halfway: $side")
                // Inside the moving shape's corner (under 20 px by now), outside the old circle's,
                // which would be half of the side.
                val seen = app.flight().getPixel(8, 8)
                assertEquals(0xFF, seen ushr 24, "the old corners show through at $side px")
            }
    }
}
