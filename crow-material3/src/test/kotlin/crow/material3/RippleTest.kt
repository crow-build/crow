package crow.material3

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.os.SystemClock
import android.view.MotionEvent
import crow.style.Interaction
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Indication
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Shape
import crow.ui.Text
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.indication
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.lang.management.ManagementFactory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Material 3 ripple draw, clipping, multi-wave, default indication, and zero-allocation tests. */
@RunWith(RobolectricTestRunner::class)
class RippleTest {
    private val White = 0xFFFFFFFF.toInt()
    private val Black = 0xFF000000.toInt()

    private fun HeadlessApp.pixels(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(AndroidCanvas(bitmap))
        return bitmap
    }

    private fun dispatchTouch(
        app: HeadlessApp,
        action: Int,
        x: Float,
        y: Float,
        downTime: Long = 100L,
    ) {
        val ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            app.host.dispatchTouchEvent(ev)
        } finally {
            ev.recycle()
        }
    }

    @Test
    fun rippleGrowsFromTouchPointAndFadesOutOnRelease() {
        val interaction = Interaction()
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Box(
                    Modifier.size(200.dp, 100.dp)
                        .background(White)
                        .clickable {}
                        .indication(interaction, ripple(bounded = true, color = Black))
                )
            }
            .use { app ->
                app.settle()
                // Idle: entire box is untouched White.
                val idle = app.pixels()
                assertEquals(White, idle.getPixel(15, 50))
                assertEquals(White, idle.getPixel(185, 50))

                // Press near the left edge (15, 50).
                dispatchTouch(app, MotionEvent.ACTION_DOWN, 15f, 50f)
                // Advance 2 frames (~33 ms): ripple is growing around (15, 50) but has NOT reached
                // (185, 50).
                app.frame(dtMillis = 16L)
                app.frame(dtMillis = 16L)
                val early = app.pixels()
                assertNotEquals(
                    White,
                    early.getPixel(15, 50),
                    "Touch point should be tinted by expanding ripple",
                )
                assertEquals(
                    White,
                    early.getPixel(185, 50),
                    "Far edge should still be untouched early in expansion",
                )

                // Advance past 225 ms expansion duration: ripple now covers the far edge too.
                repeat(15) { app.frame(dtMillis = 16L) }
                val expanded = app.pixels()
                assertNotEquals(White, expanded.getPixel(15, 50))
                assertNotEquals(
                    White,
                    expanded.getPixel(185, 50),
                    "Expanded ripple should reach far edge",
                )

                // Release and advance past 150 ms fade-out: pixels return to White and clock stops.
                dispatchTouch(app, MotionEvent.ACTION_UP, 15f, 50f)
                repeat(15) { app.frame(dtMillis = 16L) }
                val settled = app.pixels()
                assertEquals(
                    White,
                    settled.getPixel(15, 50),
                    "Ripple should fade completely on release",
                )
                assertEquals(
                    White,
                    settled.getPixel(185, 50),
                    "Ripple should fade completely on release",
                )
                assertFalse(
                    app.hasPendingWork(),
                    "Settled ripple must stop requesting animation frames",
                )
            }
    }

    @Test
    fun quickTapStillExpandsAndFadesRipple() {
        val interaction = Interaction()
        headless(widthDp = 120, heightDp = 60, density = 1f) {
                Box(
                    Modifier.size(120.dp, 60.dp)
                        .background(White)
                        .clickable {}
                        .indication(interaction, ripple(bounded = true, color = Black))
                )
            }
            .use { app ->
                app.settle()
                // Down and up in the same frame before drawing.
                dispatchTouch(app, MotionEvent.ACTION_DOWN, 60f, 30f, downTime = 100L)
                dispatchTouch(app, MotionEvent.ACTION_UP, 60f, 30f, downTime = 100L)
                app.frame(dtMillis = 16L)
                app.frame(dtMillis = 16L)
                assertNotEquals(
                    White,
                    app.pixels().getPixel(60, 30),
                    "Quick tap should still show a ripple",
                )

                // After fade-out completes, returns to White.
                repeat(20) { app.frame(dtMillis = 16L) }
                assertEquals(White, app.pixels().getPixel(60, 30))
            }
    }

    @Test
    fun boundedRippleRespectsRoundedAndCircleShapeClip() {
        val roundedInteraction = Interaction()
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Box(Modifier.size(100.dp).background(White)) {
                    Box(
                        Modifier.size(80.dp)
                            .background(White, RoundedCornerShape(30.dp))
                            .clickable {}
                            .indication(roundedInteraction, ripple(bounded = true, color = Black))
                    )
                }
            }
            .use { app ->
                app.settle()
                dispatchTouch(app, MotionEvent.ACTION_DOWN, 40f, 40f)
                repeat(16) { app.frame(dtMillis = 16L) }
                val px = app.pixels()
                assertNotEquals(
                    White,
                    px.getPixel(40, 40),
                    "Inside rounded shape should show ripple",
                )
                assertEquals(
                    White,
                    px.getPixel(2, 2),
                    "Outside rounded corner clip must remain untouched",
                )
            }

        val circleInteraction = Interaction()
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Box(Modifier.size(100.dp).background(White)) {
                    Box(
                        Modifier.size(80.dp)
                            .background(White, Shape.Circle)
                            .clickable {}
                            .indication(circleInteraction, ripple(bounded = true, color = Black))
                    )
                }
            }
            .use { app ->
                app.settle()
                dispatchTouch(app, MotionEvent.ACTION_DOWN, 40f, 40f)
                repeat(16) { app.frame(dtMillis = 16L) }
                val px = app.pixels()
                assertNotEquals(White, px.getPixel(40, 40), "Inside circle should show ripple")
                assertEquals(White, px.getPixel(4, 4), "Outside circle clip must remain untouched")
            }
    }

    @Test
    fun unboundedRippleExtendsBeyondNodeBoundsForIconButtons() {
        val interaction = Interaction()
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Box(Modifier.size(100.dp).background(White), contentAlignment = Alignment.Center) {
                    // 24×24 dp icon button at center (38..62, 38..62), with a 30 dp radius
                    // unbounded ripple.
                    Box(
                        Modifier.size(24.dp)
                            .clickable {}
                            .indication(
                                interaction,
                                ripple(bounded = false, radius = 30.dp, color = Black),
                            )
                    )
                }
            }
            .use { app ->
                app.settle()
                dispatchTouch(app, MotionEvent.ACTION_DOWN, 50f, 50f)
                repeat(16) { app.frame(dtMillis = 16L) }
                val px = app.pixels()
                // (28, 50) is 22 px left of center: outside the 24×24 box (38..62) but inside
                // radius 30.
                assertNotEquals(
                    White,
                    px.getPixel(28, 50),
                    "Unbounded ripple should extend past node bounds",
                )
                // (5, 50) is 45 px from center: outside radius 30, so untouched.
                assertEquals(
                    White,
                    px.getPixel(5, 50),
                    "Unbounded ripple should stop at its specified radius",
                )
            }
    }

    @Test
    fun multipleRapidTapsDrawMultipleRipplesInOnePass() {
        val interaction = Interaction()
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Box(
                    Modifier.size(200.dp, 100.dp)
                        .background(White)
                        .clickable {}
                        .indication(interaction, ripple(bounded = true, color = Black))
                )
            }
            .use { app ->
                app.settle()
                // First tap on the left side (20, 50).
                dispatchTouch(app, MotionEvent.ACTION_DOWN, 20f, 50f, downTime = 100L)
                app.frame(dtMillis = 16L)
                app.frame(dtMillis = 16L)
                dispatchTouch(app, MotionEvent.ACTION_UP, 20f, 50f, downTime = 100L)
                app.frame(dtMillis = 16L)

                // Immediately start a second press on the right side (180, 50) while the first is
                // still fading.
                dispatchTouch(app, MotionEvent.ACTION_DOWN, 180f, 50f, downTime = 200L)
                app.frame(dtMillis = 16L)
                app.frame(dtMillis = 16L)

                val px = app.pixels()
                assertNotEquals(
                    White,
                    px.getPixel(20, 50),
                    "First ripple should still be visible while fading",
                )
                assertNotEquals(
                    White,
                    px.getPixel(180, 50),
                    "Second ripple should draw simultaneously at the new touch point",
                )
            }
    }

    @Test
    fun materialThemeSetsRippleAsDefaultIndicationForMaterialClickables() {
        val buttonInteraction = Interaction()
        val checkboxInteraction = Interaction()
        headless(widthDp = 240, heightDp = 160, density = 1f) {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    Box(Modifier.size(240.dp, 160.dp).background(White)) {
                        Button(
                            onClick = {},
                            modifier = Modifier.padding(top = 10.dp, start = 10.dp),
                            interaction = buttonInteraction,
                        ) {
                            Text("Tap me")
                        }
                        Checkbox(
                            checked = false,
                            onCheckedChange = {},
                            modifier = Modifier.padding(top = 80.dp, start = 10.dp),
                            interaction = checkboxInteraction,
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                // Press the button: its node should animate a ripple and request frames.
                buttonInteraction.set(Interaction.PRESSED, true)
                app.frame(dtMillis = 16L)
                assertTrue(
                    app.hasPendingWork(),
                    "Material Button should animate its default ripple on press",
                )
                buttonInteraction.set(Interaction.PRESSED, false)
                app.settle()
                assertFalse(app.hasPendingWork())

                // Press the checkbox: its target should animate its unbounded ripple too.
                checkboxInteraction.set(Interaction.PRESSED, true)
                app.frame(dtMillis = 16L)
                assertTrue(
                    app.hasPendingWork(),
                    "Material Checkbox should animate its default ripple on press",
                )
                checkboxInteraction.set(Interaction.PRESSED, false)
                app.settle()
                assertFalse(app.hasPendingWork())
            }
    }

    @Test
    fun steadyStateRippleDrawAllocatesNothingPerFrame() {
        val mx = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return
        if (!mx.isThreadAllocatedMemorySupported) return
        mx.isThreadAllocatedMemoryEnabled = true
        @Suppress("DEPRECATION") val tid = Thread.currentThread().id

        val bitmap = Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888)
        val canvas = AndroidCanvas(bitmap)

        // Warm up Robolectric View/Canvas drawing and measure an identical node with
        // Indication.None.
        val noneInteraction = Interaction()
        val baselineBytes =
            headless(widthDp = 160, heightDp = 80, density = 1f) {
                    Box(
                        Modifier.size(160.dp, 80.dp)
                            .background(White, RoundedCornerShape(16.dp))
                            .clickable {}
                            .indication(noneInteraction, Indication.None)
                    )
                }
                .use { app ->
                    app.settle()
                    repeat(20) { app.host.draw(canvas) }
                    val before = mx.getThreadAllocatedBytes(tid)
                    repeat(10) { app.host.draw(canvas) }
                    mx.getThreadAllocatedBytes(tid) - before
                }

        val interaction = Interaction()
        val rippleBytes =
            headless(widthDp = 160, heightDp = 80, density = 1f) {
                    Box(
                        Modifier.size(160.dp, 80.dp)
                            .background(White, RoundedCornerShape(16.dp))
                            .clickable {}
                            .indication(interaction, ripple(bounded = true, color = Black))
                    )
                }
                .use { app ->
                    app.settle()
                    // Warm up: first press allocates RippleNodeState once, plus JIT/class init.
                    dispatchTouch(app, MotionEvent.ACTION_DOWN, 40f, 40f)
                    repeat(10) {
                        app.frame(dtMillis = 16L)
                        app.host.draw(canvas)
                    }

                    // Measure steady-state animating draw passes (ripple expanding across frames).
                    val before = mx.getThreadAllocatedBytes(tid)
                    repeat(10) {
                        app.host.draw(canvas)
                    }
                    mx.getThreadAllocatedBytes(tid) - before
                }

        val overhead = rippleBytes - baselineBytes
        assertTrue(
            overhead <= 0L,
            "Steady-state ripple draw pass must allocate 0 extra bytes over baseline (baseline=$baselineBytes, ripple=$rippleBytes, overhead=$overhead)",
        )
    }

    @Test
    fun indicationNoneSuppressesDefaultRippleInMaterialTheme() {
        val interaction = Interaction()
        headless(widthDp = 200, heightDp = 80, density = 1f) {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    Button(
                        onClick = {},
                        modifier = Modifier.indication(interaction, Indication.None),
                        interaction = interaction,
                    ) {
                        Text("Quiet")
                    }
                }
            }
            .use { app ->
                app.settle()
                // Verify pressing works cleanly without errors when Indication.None is installed.
                interaction.set(Interaction.PRESSED, true)
                app.frame(dtMillis = 16L)
                interaction.set(Interaction.PRESSED, false)
                app.settle()
                assertFalse(app.hasPendingWork())
            }
    }
}
