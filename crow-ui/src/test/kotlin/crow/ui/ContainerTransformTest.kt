@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import crow.motion.Spring
import crow.runtime.BackEdge
import crow.runtime.BackEvent
import crow.runtime.BackStack
import crow.runtime.DisplayCorners
import crow.runtime.LocalNavTransition
import crow.runtime.NavHost
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.node.LNode
import crow.ui.test.headless
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * Verification suite for `Modifier.sharedContainer`, single-overlay
 * [ContainerTransformNavTransition], and uniform-crop shared-element flights
 * (`docs/proposal/CONTAINER-TRANSFORM.md` §4).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ContainerTransformTest {

    private class ScaleRecordingCanvas(bitmap: Bitmap) : Canvas(bitmap) {
        val scales = ArrayList<Pair<Float, Float>>()

        override fun scale(sx: Float, sy: Float) {
            scales += sx to sy
            super.scale(sx, sy)
        }
    }

    private fun assertApprox(expected: Float, actual: Float, tol: Float = 0.01f, msg: String = "") {
        assertTrue(
            abs(expected - actual) <= tol,
            "$msg expected=$expected actual=$actual (tol=$tol)",
        )
    }

    /**
     * Test-only modifier that captures the underlying [LNode] (and optionally [UiEnv]) on mount.
     */
    private class NodeCaptureModifier(
        outer: Modifier,
        private val onCapture: (LNode, UiEnv) -> Unit,
    ) : Modifier(outer) {
        override fun applySelf(node: LNode, env: UiEnv) {
            onCapture(node, env)
        }
    }

    private fun Modifier.captureNode(onCapture: (LNode, UiEnv) -> Unit): Modifier =
        NodeCaptureModifier(this, onCapture)

    private fun steadyBytesPerFrame(windows: Int = 3, samples: Int = 60, step: () -> Unit): Long {
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        @Suppress("DEPRECATION")
        fun allocatedBytes(): Long = threads.getThreadAllocatedBytes(Thread.currentThread().id)
        return (1..windows).minOf {
            val before = allocatedBytes()
            repeat(samples) { step() }
            (allocatedBytes() - before) / samples
        }
    }

    // --- 1. Pure frame function tests -----------------------------------------------------------

    @Test
    fun frameFunctionComputesRectRadiiUniformScaleAndAlphaWindows() {
        val srcRect = floatArrayOf(20f, 100f, 320f, 160f) // 2:1 card
        val srcRadii = FloatArray(8) { 24f }
        val dstRect = floatArrayOf(0f, 0f, 360f, 640f) // 9:16 screen
        val dstRadii = FloatArray(8)
        SharedTransitionDraw.fillDisplayCornerRadiiPx(
            DisplayCorners(topStart = 40f, topEnd = 40f, bottomEnd = 48f, bottomStart = 48f),
            isRtl = false,
            outRadii = dstRadii,
        )
        val scrimColor = 0x64000000 // alpha = 100
        val out = ContainerFrameState()

        // p = 0: matches source card exactly, arriving screen invisible, scrim invisible.
        computeContainerFrame(
            0f,
            true,
            srcRect,
            srcRadii,
            dstRect,
            dstRadii,
            scrimColor,
            0.3f,
            0.88f,
            out,
        )
        assertApprox(20f, out.containerRect[0], msg = "p=0 x")
        assertApprox(100f, out.containerRect[1], msg = "p=0 y")
        assertApprox(320f, out.containerRect[2], msg = "p=0 w")
        assertApprox(160f, out.containerRect[3], msg = "p=0 h")
        assertApprox(24f, out.containerRadii[0], msg = "p=0 tl")
        assertApprox(24f, out.containerRadii[4], msg = "p=0 br")
        assertEquals(0, out.scrimAlpha, "p=0 scrim")
        assertApprox(1f, out.sourceScale, msg = "p=0 sourceScale")
        assertApprox(320f / 360f, out.arrivingScale, msg = "p=0 arrivingScale")
        assertApprox(0f, out.arrivingAlpha, msg = "p=0 arrivingAlpha")
        assertTrue(out.drawSource)
        assertFalse(out.drawArriving)

        // p = 0.15 (halfway through fadeEnd = 0.3): arriving alpha = 0.5.
        computeContainerFrame(
            0.15f,
            true,
            srcRect,
            srcRadii,
            dstRect,
            dstRadii,
            scrimColor,
            0.3f,
            0.88f,
            out,
        )
        assertApprox(0.5f, out.arrivingAlpha, msg = "p=0.15 arrivingAlpha")
        assertTrue(out.drawSource)
        assertTrue(out.drawArriving)

        // p = 0.3 (at fadeEnd): arriving alpha reaches 1.0.
        computeContainerFrame(
            0.3f,
            true,
            srcRect,
            srcRadii,
            dstRect,
            dstRadii,
            scrimColor,
            0.3f,
            0.88f,
            out,
        )
        assertApprox(1f, out.arrivingAlpha, msg = "p=0.3 arrivingAlpha")

        // p = 0.5: midpoint rect and radii, scrim = 50, arriving fully opaque.
        computeContainerFrame(
            0.5f,
            true,
            srcRect,
            srcRadii,
            dstRect,
            dstRadii,
            scrimColor,
            0.3f,
            0.88f,
            out,
        )
        assertApprox(10f, out.containerRect[0], msg = "p=0.5 x")
        assertApprox(50f, out.containerRect[1], msg = "p=0.5 y")
        assertApprox(340f, out.containerRect[2], msg = "p=0.5 w")
        assertApprox(400f, out.containerRect[3], msg = "p=0.5 h")
        assertApprox(32f, out.containerRadii[0], msg = "p=0.5 tl (lerp 24..40)")
        assertApprox(36f, out.containerRadii[4], msg = "p=0.5 br (lerp 24..48)")
        assertEquals(50, out.scrimAlpha, "p=0.5 scrim")
        assertApprox(340f / 320f, out.sourceScale, msg = "p=0.5 sourceScale")
        assertApprox(340f / 360f, out.arrivingScale, msg = "p=0.5 arrivingScale")
        assertApprox(1f, out.arrivingAlpha, msg = "p=0.5 arrivingAlpha")

        // p = 1: matches target viewport and physical display corners exactly.
        computeContainerFrame(
            1f,
            true,
            srcRect,
            srcRadii,
            dstRect,
            dstRadii,
            scrimColor,
            0.3f,
            0.88f,
            out,
        )
        assertApprox(0f, out.containerRect[0], msg = "p=1 x")
        assertApprox(0f, out.containerRect[1], msg = "p=1 y")
        assertApprox(360f, out.containerRect[2], msg = "p=1 w")
        assertApprox(640f, out.containerRect[3], msg = "p=1 h")
        assertApprox(40f, out.containerRadii[0], msg = "p=1 tl")
        assertApprox(40f, out.containerRadii[2], msg = "p=1 tr")
        assertApprox(48f, out.containerRadii[4], msg = "p=1 br")
        assertApprox(48f, out.containerRadii[6], msg = "p=1 bl")
        assertEquals(100, out.scrimAlpha, "p=1 scrim")
        assertApprox(1f, out.arrivingScale, msg = "p=1 arrivingScale")
        assertApprox(1f, out.arrivingAlpha, msg = "p=1 arrivingAlpha")
    }

    @Test
    fun frameFunctionFallbackWithoutKeyUsesCenteredFallbackScaleAndDisplayCorners() {
        val zeroRect = FloatArray(4)
        val zeroRadii = FloatArray(8)
        val dstRect = floatArrayOf(0f, 0f, 400f, 800f)
        val dstRadii = FloatArray(8)
        SharedTransitionDraw.fillDisplayCornerRadiiPx(
            DisplayCorners(topStart = 12f, topEnd = 24f, bottomEnd = 36f, bottomStart = 48f),
            isRtl = true,
            outRadii = dstRadii,
        )
        // RTL swaps start/end into physical TL/TR/BR/BL.
        assertApprox(24f, dstRadii[0], msg = "RTL physical TL = topEnd")
        assertApprox(12f, dstRadii[2], msg = "RTL physical TR = topStart")
        assertApprox(48f, dstRadii[4], msg = "RTL physical BR = bottomStart")
        assertApprox(36f, dstRadii[6], msg = "RTL physical BL = bottomEnd")

        val out = ContainerFrameState()
        computeContainerFrame(
            0f,
            false,
            zeroRect,
            zeroRadii,
            dstRect,
            dstRadii,
            0x52000000,
            0.3f,
            0.85f,
            out,
        )
        assertFalse(out.drawSource, "Fallback draws no source content")
        assertFalse(out.drawArriving, "Fallback at p=0 has zero arriving alpha")
        assertApprox(30f, out.containerRect[0], msg = "Centered x at 0.85 scale")
        assertApprox(60f, out.containerRect[1], msg = "Centered y at 0.85 scale")
        assertApprox(340f, out.containerRect[2], msg = "Width at 0.85 scale")
        assertApprox(680f, out.containerRect[3], msg = "Height at 0.85 scale")
        assertApprox(0.85f, out.arrivingScale, msg = "Uniform arrivingScale = fallbackScale")
        assertApprox(24f, out.containerRadii[0], msg = "Fallback keeps DisplayCorners TL")

        computeContainerFrame(
            0.5f,
            false,
            zeroRect,
            zeroRadii,
            dstRect,
            dstRadii,
            0x52000000,
            0.3f,
            0.85f,
            out,
        )
        assertFalse(out.drawSource)
        assertTrue(out.drawArriving)
        assertApprox(0.925f, out.arrivingScale, msg = "Midpoint fallback arrivingScale")
        assertApprox(1f, out.arrivingAlpha, msg = "Midpoint fallback arrivingAlpha")
    }

    // --- 2. Canvas spy: uniform scaleX == scaleY on EVERY draw call -----------------------------

    @Test
    fun everyCanvasScaleCallIsUniformAcrossContainerTransformAndFlights() {
        // A. ContainerTransformNavTransition (with sharedContainer)
        run {
            val stack = BackStack("list")
            headless(widthDp = 360, heightDp = 640, density = 1f) {
                    LocalNavTransition(
                        ContainerTransformNavTransition(spring = Spring(600.milliseconds))
                    ) {
                        NavHost(stack) { route ->
                            if (route == "list") {
                                Box(Modifier.fillMaxSize().padding(24.dp)) {
                                    Box(
                                        Modifier.size(260.dp, 120.dp)
                                            .clip(RoundedCornerShape(20.dp))
                                            .background(0xFF1D4ED8.toInt())
                                            .sharedContainer("hero")
                                    ) {
                                        Text("Card")
                                    }
                                }
                            } else {
                                Box(
                                    Modifier.fillMaxSize()
                                        .background(0xFF0F172A.toInt())
                                        .sharedContainer("hero")
                                ) {
                                    Text("Detail")
                                }
                            }
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    app.appHost.setDisplayCorners(DisplayCorners.uniform(32f))
                    stack.push("detail")
                    app.frame(16L)
                    val bmp = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
                    val spy = ScaleRecordingCanvas(bmp)
                    repeat(12) {
                        app.frame(32L)
                        for (overlay in app.host.overlays) overlay(spy)
                    }
                    assertTrue(
                        spy.scales.isNotEmpty(),
                        "Expected container transform overlay scale calls",
                    )
                    for ((sx, sy) in spy.scales) {
                        assertApprox(
                            sx,
                            sy,
                            tol = 1e-5f,
                            msg = "ContainerTransform scale must be uniform",
                        )
                    }
                    bmp.recycle()
                    app.settle()
                }
        }

        // B. SlideNavTransition.Flight and SpatialNavTransition.SeekableFlight (square -> 16:9
        // hero)
        val flightTransitions =
            listOf(
                "SlideNavTransition" to SlideNavTransition(spring = Spring(600.milliseconds)),
                "FadeThroughTransition" to FadeThroughTransition(spring = Spring(600.milliseconds)),
                "CupertinoSlideTransition" to
                    CupertinoSlideTransition(spring = Spring(600.milliseconds)),
            )
        for ((name, transition) in flightTransitions) {
            val stack = BackStack("grid")
            headless(widthDp = 360, heightDp = 640, density = 1f) {
                    NavHost(stack, transition = transition) { route ->
                        if (route == "grid") {
                            Box(Modifier.fillMaxSize().padding(16.dp)) {
                                Box(
                                    Modifier.size(80.dp, 80.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(0xFF7C3AED.toInt())
                                        .sharedElement("thumb")
                                ) {}
                            }
                        } else {
                            Box(Modifier.fillMaxSize()) {
                                Box(
                                    Modifier.size(320.dp, 180.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(0xFF0EA5E9.toInt())
                                        .sharedElement("thumb")
                                ) {}
                            }
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    stack.push("hero")
                    app.frame(16L)
                    val bmp = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
                    val spy = ScaleRecordingCanvas(bmp)
                    repeat(10) {
                        app.frame(32L)
                        for (overlay in app.host.overlays) overlay(spy)
                    }
                    assertTrue(spy.scales.isNotEmpty(), "$name expected shared flight scale calls")
                    for ((sx, sy) in spy.scales) {
                        assertApprox(
                            sx,
                            sy,
                            tol = 1e-5f,
                            msg = "$name flight scale must be uniform",
                        )
                    }
                    bmp.recycle()
                    app.settle()
                }
        }
    }

    // --- 3. Re-resolving source after it moved & fallback without key & seek monotonicity -------

    @Test
    fun popAndPredictiveBackReResolveMovedSourceContainer() {
        val stack = BackStack("list")
        var cardTopDp by signal(40f)
        val containerColor =
            0xFF00FF00.toInt() // distinctive pure green fill to locate container rect

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LocalNavTransition(
                    ContainerTransformNavTransition(
                        spring = Spring.Snappy,
                        sharedKey = "moved-card",
                        scrimColor = 0,
                        containerColor = containerColor,
                        fadeEnd = 0.5f,
                    )
                ) {
                    NavHost(stack) { route ->
                        if (route == "list") {
                            Column(Modifier.fillMaxSize().background(0xFF000000.toInt())) {
                                Spacer(Modifier.height { cardTopDp.dp })
                                Box(
                                    Modifier.padding(start = 30.dp)
                                        .size(200.dp, 100.dp)
                                        .background(0xFF00FF00.toInt(), RoundedCornerShape(16.dp))
                                        .sharedContainer("moved-card", cornerRadius = 16.dp)
                                ) {}
                            }
                        } else {
                            Box(Modifier.fillMaxSize().background(0xFF0000FF.toInt())) {}
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                stack.push("detail")
                app.settle()

                // Move the card down from y=40 to y=320 while covered (simulating
                // relayout/scroll/rotation).
                cardTopDp = 320f
                app.frame(0L)

                // Predictive back seek to 1.0 (p = 0.0 -> collapsed onto the card's NEW position!).
                val back = checkNotNull(app.host.backDispatcher)
                assertTrue(back.startGesture(BackEvent(progress = 0f, edge = BackEdge.Start)))
                back.gestureProgress(BackEvent(progress = 1f, edge = BackEdge.Start))
                app.frame(16L)

                val outFile =
                    File("build/container-transform-test/moved-source.png").apply {
                        parentFile?.mkdirs()
                    }
                app.png(outFile)
                val bmp = BitmapFactory.decodeFile(outFile.absolutePath)
                // Old location (x=130, y=90) must be black background, NOT green card!
                assertEquals(
                    0xFF000000.toInt(),
                    bmp.getPixel(130, 90),
                    "Old card position should be uncovered",
                )
                // New location (x=130, y=370) must be the green card container!
                assertEquals(
                    0xFF00FF00.toInt(),
                    bmp.getPixel(130, 370),
                    "Container must land on moved card y=320..420",
                )
                bmp.recycle()

                assertTrue(back.commitGesture())
                app.settle()
            }
    }

    @Test
    fun seekIsMonotonicCancelRestoresAndCommitDisposesWithoutLeaks() {
        val stack = BackStack("list")
        val detailSig = signal(42)

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LocalNavTransition(
                    ContainerTransformNavTransition(
                        spring = Spring.Snappy,
                        sharedKey = "seek-card",
                        scrimColor = 0,
                        containerColor = 0xFFFF0000.toInt(),
                        fadeEnd = 0.3f,
                    )
                ) {
                    NavHost(stack) { route ->
                        if (route == "list") {
                            Box(Modifier.fillMaxSize().background(0xFF000000.toInt())) {
                                Box(
                                    Modifier.padding(start = 60.dp, top = 220.dp)
                                        .size(240.dp, 120.dp)
                                        .background(0xFFFF0000.toInt(), RoundedCornerShape(20.dp))
                                        .sharedContainer("seek-card")
                                ) {
                                    Text("Card")
                                }
                            }
                        } else {
                            Box(Modifier.fillMaxSize().background(0xFFFF0000.toInt())) {
                                Text("Detail ${detailSig.value}")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                stack.push("detail")
                app.settle()
                assertTrue(subscriberCount(detailSig) > 0)
                assertEquals(0, app.host.overlays.size, "Overlay removed after push settle")

                val back = checkNotNull(app.host.backDispatcher)
                assertTrue(back.startGesture(BackEvent(progress = 0f, edge = BackEdge.Start)))

                var prevHeight = Int.MAX_VALUE
                val outDir = File("build/container-transform-test").apply { mkdirs() }
                for (step in listOf(0.0f, 0.25f, 0.5f, 0.75f, 1.0f)) {
                    back.gestureProgress(BackEvent(progress = step, edge = BackEdge.Start))
                    app.frame(16L)
                    assertEquals(
                        1,
                        app.host.overlays.size,
                        "Single overlay active during seek=$step",
                    )
                    val f = app.png(File(outDir, "seek-$step.png"))
                    val bmp = BitmapFactory.decodeFile(f.absolutePath)
                    val redHeight = verticalSpanOfColor(bmp, x = 180, targetRed = 255, maxBlue = 40)
                    bmp.recycle()
                    assertTrue(
                        redHeight <= prevHeight,
                        "Container height must shrink monotonically with back progress: step=$step h=$redHeight prev=$prevHeight",
                    )
                    prevHeight = redHeight
                }
                assertTrue(
                    prevHeight in 115..125,
                    "At back progress=1, container height matches 120px card; got $prevHeight",
                )

                // Cancel restores detail cleanly.
                back.cancelGesture()
                app.settle()
                assertEquals(0, app.host.overlays.size, "Overlay removed after cancel settle")
                assertNotNull(app.findOrNull("Detail 42"))

                // Seek again and commit -> pops cleanly with zero leaks!
                assertTrue(back.startGesture(BackEvent(progress = 0f, edge = BackEdge.Start)))
                back.gestureProgress(BackEvent(progress = 0.5f, edge = BackEdge.Start))
                app.frame(16L)
                assertTrue(back.commitGesture())
                app.settle()
                assertEquals(0, app.host.overlays.size, "Overlay removed after commit settle")
                assertNull(app.findOrNull("Detail 42"))
                assertEquals(
                    0,
                    subscriberCount(detailSig),
                    "Popped detail must leak zero subscribers",
                )
            }
    }

    @Test
    fun fallbackWithoutSharedKeyAnimatesAndSettlesCleanly() {
        val stack = BackStack("home")
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LocalNavTransition(ContainerTransformNavTransition(spring = Spring.Snappy)) {
                    NavHost(stack) { route ->
                        if (route == "home") {
                            Box(Modifier.fillMaxSize().background(0xFF111827.toInt())) {
                                Text("Home")
                            }
                        } else {
                            Box(Modifier.fillMaxSize().background(0xFF1E293B.toInt())) {
                                Text("Fallback Detail")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.appHost.setDisplayCorners(DisplayCorners.uniform(28f))
                stack.push("detail")
                app.frame(16L)
                assertEquals(
                    1,
                    app.host.overlays.size,
                    "Fallback uses single overlay while running",
                )
                app.settle()
                assertEquals(0, app.host.overlays.size, "Fallback overlay cleans up on settle")
                assertNotNull(app.findOrNull("Fallback Detail"))
                assertTrue(app.back())
                app.settle()
                assertNotNull(app.findOrNull("Home"))
            }
    }

    // --- 4. No-stretch circle pixel test (width/height within 2% at mid-transition) -------------

    @Test
    fun circleInsideArrivingScreenStaysRoundAtMidTransitionFromTwoToOneCard() {
        val stack = BackStack("list")
        val circleColor = 0xFFFF2D55.toInt() // bright rose circle on dark navy background

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                LocalNavTransition(
                    ContainerTransformNavTransition(
                        spring = Spring.Snappy,
                        sharedKey = "circle-card",
                        scrimColor = 0x52000000,
                        containerColor = 0xFF0F172A.toInt(),
                        fadeEnd = 0.25f,
                    )
                ) {
                    NavHost(stack) { route ->
                        if (route == "list") {
                            Box(Modifier.fillMaxSize().background(0xFF111827.toInt())) {
                                // 2:1 aspect ratio card (280 x 140 dp)
                                Box(
                                    Modifier.padding(start = 40.dp, top = 260.dp)
                                        .size(280.dp, 140.dp)
                                        .clip(RoundedCornerShape(24.dp))
                                        .background(0xFF1E3A8A.toInt())
                                        .sharedContainer("circle-card", cornerRadius = 24.dp)
                                ) {}
                            }
                        } else {
                            Box(
                                Modifier.fillMaxSize()
                                    .background(0xFF0F172A.toInt())
                                    .sharedContainer("circle-card")
                            ) {
                                // Square container (240 x 240 dp) with a centered circle drawn
                                // inside it.
                                Box(
                                    Modifier.padding(start = 60.dp, top = 60.dp)
                                        .size(240.dp, 240.dp)
                                        .background(0xFF1E293B.toInt())
                                        .drawBehind {
                                            val r = minOf(width, height) * 0.42f
                                            drawCircle(color = circleColor, radius = r)
                                        }
                                ) {}
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.appHost.setDisplayCorners(DisplayCorners.uniform(44f))
                stack.push("detail")
                app.settle()

                // Seek to mid-transition (back progress = 0.5 -> container progress p = 0.5).
                val back = checkNotNull(app.host.backDispatcher)
                assertTrue(back.startGesture(BackEvent(progress = 0f, edge = BackEdge.Start)))
                back.gestureProgress(BackEvent(progress = 0.5f, edge = BackEdge.Start))
                app.frame(16L)

                val outFile =
                    File("build/container-transform-test/circle-mid-transition.png").apply {
                        parentFile?.mkdirs()
                    }
                app.png(outFile)
                val bmp = BitmapFactory.decodeFile(outFile.absolutePath)
                val bounds = colorBoundingBox(bmp, targetColor = circleColor, tolerance = 24)
                bmp.recycle()

                assertNotNull(bounds, "Circle must be visible in mid-transition PNG")
                val w = bounds[2] - bounds[0] + 1
                val h = bounds[3] - bounds[1] + 1
                val ratio = w.toFloat() / h.toFloat()
                println("CONTAINER_TRANSFORM_CIRCLE_CHECK: w=$w h=$h ratio=$ratio")
                assertTrue(
                    w > 100 && h > 100,
                    "Rendered circle should be substantial (got ${w}x$h)",
                )
                assertTrue(
                    abs(ratio - 1f) <= 0.02f,
                    "Circle must stay round at mid-transition (width/height within 2%), got ${w}x$h (ratio=$ratio)",
                )
                back.cancelGesture()
                app.settle()
            }
    }

    // --- 5. PNG snapshots at p = 0, 0.25, 0.5, 1 ------------------------------------------------

    @Test
    fun rendersCardToScreenSnapshotsAtKeyProgresses() {
        val stack = BackStack("list")
        val badgeColor = 0xFF38BDF8.toInt()
        val outDir = File("build/container-transform-snapshots").apply { mkdirs() }

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                LocalNavTransition(
                    ContainerTransformNavTransition(
                        spring = Spring.Snappy,
                        sharedKey = "snapshot-card",
                        scrimColor = 0x66000000,
                        containerColor = 0xFF0B1120.toInt(),
                        fadeEnd = 0.3f,
                    )
                ) {
                    NavHost(stack) { route ->
                        if (route == "list") {
                            Column(
                                Modifier.fillMaxSize()
                                    .background(0xFF090D16.toInt())
                                    .padding(horizontal = 20.dp, vertical = 28.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                Text(
                                    "Explore",
                                    style =
                                        TextStyle(fontSizeSp = 28f, fontWeight = FontWeight.Bold),
                                    color = 0xFFF8FAFC.toInt(),
                                )
                                Box(
                                    Modifier.fillMaxWidth()
                                        .height(110.dp)
                                        .clip(RoundedCornerShape(22.dp))
                                        .background(0xFF1E293B.toInt())
                                        .padding(18.dp)
                                ) {
                                    Text("Other Card", color = 0xFFCBD5E1.toInt())
                                }
                                // Distinctive 2.2:1 aspect ratio hero card
                                Box(
                                    Modifier.fillMaxWidth()
                                        .height(145.dp)
                                        .clip(RoundedCornerShape(24.dp))
                                        .background(
                                            Brush.linearGradient(
                                                listOf(0xFF1D4ED8.toInt(), 0xFF06B6D4.toInt())
                                            ),
                                            RoundedCornerShape(24.dp),
                                        )
                                        .sharedContainer("snapshot-card", cornerRadius = 24.dp)
                                        .padding(20.dp)
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(
                                            "FEATURED STUDIO",
                                            style =
                                                TextStyle(
                                                    fontSizeSp = 11f,
                                                    fontWeight = FontWeight.Bold,
                                                ),
                                            color = 0xFFE0F2FE.toInt(),
                                        )
                                        Text(
                                            "Parallax & Scroll",
                                            style =
                                                TextStyle(
                                                    fontSizeSp = 22f,
                                                    fontWeight = FontWeight.Bold,
                                                ),
                                            color = 0xFFFFFFFF.toInt(),
                                        )
                                        Text(
                                            "Wide card morphing uniformly into full screen",
                                            style = TextStyle(fontSizeSp = 13f),
                                            color = 0xD9FFFFFF.toInt(),
                                        )
                                    }
                                }
                                Box(
                                    Modifier.fillMaxWidth()
                                        .height(110.dp)
                                        .clip(RoundedCornerShape(22.dp))
                                        .background(0xFF1E293B.toInt())
                                        .padding(18.dp)
                                ) {
                                    Text("Lower Card", color = 0xFFCBD5E1.toInt())
                                }
                            }
                        } else {
                            Column(
                                Modifier.fillMaxSize()
                                    .background(0xFF0B1120.toInt())
                                    .sharedContainer("snapshot-card")
                            ) {
                                Box(
                                    Modifier.fillMaxWidth()
                                        .height(220.dp)
                                        .background(
                                            Brush.linearGradient(
                                                listOf(
                                                    0xFF0F172A.toInt(),
                                                    0xFF1D4ED8.toInt(),
                                                    0xFF06B6D4.toInt(),
                                                )
                                            )
                                        )
                                        .padding(24.dp)
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Text(
                                            "Parallax Studio",
                                            style =
                                                TextStyle(
                                                    fontSizeSp = 28f,
                                                    fontWeight = FontWeight.Bold,
                                                ),
                                            color = 0xFFFFFFFF.toInt(),
                                        )
                                        Text(
                                            "Zero stretch — uniform scale + morphing clip",
                                            style = TextStyle(fontSizeSp = 14f),
                                            color = 0xE6FFFFFF.toInt(),
                                        )
                                    }
                                }
                                Box(
                                    Modifier.fillMaxWidth()
                                        .padding(24.dp)
                                        .height(140.dp)
                                        .clip(RoundedCornerShape(20.dp))
                                        .background(0xFF1E293B.toInt())
                                        .drawBehind {
                                            drawCircle(
                                                color = badgeColor,
                                                radius = height * 0.34f,
                                                centerX = width * 0.8f,
                                                centerY = centerY,
                                            )
                                        }
                                        .padding(20.dp)
                                ) {
                                    Text(
                                        "Round orb stays round",
                                        style =
                                            TextStyle(
                                                fontSizeSp = 16f,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                        color = 0xFFF8FAFC.toInt(),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.appHost.setDisplayCorners(DisplayCorners.uniform(48f))
                stack.push("detail")
                app.settle()

                val back = checkNotNull(app.host.backDispatcher)
                assertTrue(back.startGesture(BackEvent(progress = 0f, edge = BackEdge.Start)))

                val samples =
                    listOf(
                        0.0f to "p0_00.png",
                        0.25f to "p0_25.png",
                        0.5f to "p0_50.png",
                        1.0f to "p1_00.png",
                    )
                for ((p, filename) in samples) {
                    back.gestureProgress(BackEvent(progress = 1f - p, edge = BackEdge.Start))
                    app.frame(16L)
                    val png = app.png(File(outDir, filename))
                    assertTrue(
                        png.isFile && png.length() > 1000L,
                        "Snapshot $filename must be rendered",
                    )
                }
                back.cancelGesture()
                app.settle()
            }
    }

    // --- 6. Hot-path zero-allocation guard over 60 frames ---------------------------------------

    @Test
    fun runningContainerTransformAllocatesZeroBytesPerFrameAfterWarmup() {
        // Baseline: plain Robolectric redraw frame of the same two screens without a running
        // transition.
        val baseline =
            headless(widthDp = 360, heightDp = 640, density = 1f) {
                    Box(Modifier.fillMaxSize().background(0xFF0F172A.toInt())) {
                        Box(
                            Modifier.padding(24.dp)
                                .size(260.dp, 120.dp)
                                .background(0xFF1D4ED8.toInt(), RoundedCornerShape(20.dp))
                        ) {}
                    }
                }
                .use { app ->
                    app.settle()
                    repeat(60) {
                        app.host.invalidate()
                        app.frame(16L)
                    }
                    steadyBytesPerFrame {
                        app.host.invalidate()
                        app.frame(16L)
                    }
                }

        // Running ContainerTransformNavTransition with a long spring so it stays active across
        // warmup + 3x60 frames.
        val stack = BackStack("list")
        var totalPerFrame = 0L
        var overlayDrawBytesPerFrame = -1L
        var active = false
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LocalNavTransition(
                    ContainerTransformNavTransition(
                        spring = Spring(10_000.milliseconds, bounce = 0f),
                        sharedKey = "alloc-card",
                        scrimColor = 0x52000000,
                        containerColor = 0xFF0F172A.toInt(),
                        fadeEnd = 0.3f,
                    )
                ) {
                    NavHost(stack) { route ->
                        if (route == "list") {
                            Box(Modifier.fillMaxSize().background(0xFF111827.toInt())) {
                                Box(
                                    Modifier.padding(start = 24.dp, top = 120.dp)
                                        .size(260.dp, 120.dp)
                                        .clip(RoundedCornerShape(20.dp))
                                        .background(0xFF1D4ED8.toInt())
                                        .sharedContainer("alloc-card", cornerRadius = 20.dp)
                                ) {}
                            }
                        } else {
                            Box(
                                Modifier.fillMaxSize()
                                    .background(0xFF0F172A.toInt())
                                    .sharedContainer("alloc-card")
                            ) {
                                Box(
                                    Modifier.padding(24.dp)
                                        .size(200.dp, 200.dp)
                                        .background(0xFF1E293B.toInt(), RoundedCornerShape(16.dp))
                                ) {}
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.appHost.setDisplayCorners(DisplayCorners.uniform(32f))
                stack.push("detail")
                repeat(60) { app.frame(16L) }
                totalPerFrame = steadyBytesPerFrame { app.frame(16L) }
                active = app.host.overlays.isNotEmpty()

                // Also measure the overlay drawAt(canvas) hot path directly over 60 frames: must be
                // 0 B/frame!
                val overlay = app.host.overlays.single()
                val bmp = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                repeat(60) { overlay(canvas) }
                overlayDrawBytesPerFrame = steadyBytesPerFrame { overlay(canvas) }
                bmp.recycle()
            }

        val net = totalPerFrame - baseline
        println(
            "CONTAINER_TRANSFORM_ALLOC: total=$totalPerFrame B, baseline=$baseline B, net=$net B, drawAt=$overlayDrawBytesPerFrame B"
        )
        assertTrue(
            active,
            "Transition must remain active throughout the 60-frame measurement window",
        )
        assertEquals(
            0L,
            overlayDrawBytesPerFrame,
            "ContainerTransformNavTransition drawAt hot path must allocate 0 B/frame after warmup",
        )
        assertTrue(
            net <= 512L,
            "ContainerTransformNavTransition full-frame allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=512)",
        )
    }

    // --- 7. Review round 1: mutation-killing tests ----------------------------------------------

    @Test
    fun displayCornersFromHostClipContainerNearFullExpansion() {
        val stack = BackStack("list")
        val coveredGreen = 0xFF00FF00.toInt()
        val containerRed = 0xFFFF0000.toInt()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LocalNavTransition(
                    ContainerTransformNavTransition(
                        spring = Spring.Snappy,
                        sharedKey = "corner-card",
                        scrimColor = 0x80000000.toInt(),
                        containerColor = containerRed,
                        fadeEnd = 0.3f,
                    )
                ) {
                    NavHost(stack) { route ->
                        if (route == "list") {
                            Box(Modifier.fillMaxSize().background(coveredGreen)) {
                                Box(
                                    Modifier.padding(start = 80.dp, top = 260.dp)
                                        .size(200.dp, 100.dp)
                                        .background(0xFF0000FF.toInt(), RoundedCornerShape(8.dp))
                                        .sharedContainer("corner-card", cornerRadius = 8.dp)
                                ) {}
                            }
                        } else {
                            Box(
                                Modifier.fillMaxSize()
                                    .background(containerRed)
                                    .sharedContainer("corner-card")
                            ) {}
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.appHost.setDisplayCorners(DisplayCorners.uniform(48f))
                stack.push("detail")
                app.settle()

                // Hold predictive back at progress = 0 (p = 1.0) so the overlay draws at full
                // viewport
                // size with the host's 48 px display corners applied to the container clip.
                val back = checkNotNull(app.host.backDispatcher)
                assertTrue(back.startGesture(BackEvent(progress = 0f, edge = BackEdge.Start)))
                back.gestureProgress(BackEvent(progress = 0f, edge = BackEdge.Start))
                app.frame(16L)
                assertEquals(1, app.host.overlays.size, "Overlay must be active at p=1 seek")

                val outFile =
                    File("build/container-transform-test/display-corners.png").apply {
                        parentFile?.mkdirs()
                    }
                app.png(outFile)
                val bmp = BitmapFactory.decodeFile(outFile.absolutePath)
                try {
                    // Center pixel must show the red container fill / arriving screen.
                    val centerPx = bmp.getPixel(180, 320)
                    assertTrue(
                        ((centerPx shr 16) and 0xFF) >= 240,
                        "Center pixel must be red container fill, got 0x${centerPx.toUInt().toString(16)}",
                    )
                    assertTrue(
                        ((centerPx shr 8) and 0xFF) <= 15,
                        "Center pixel must not be green, got 0x${centerPx.toUInt().toString(16)}",
                    )

                    // Outer corner pixels are outside the 48 px rounded clip, so they must reveal
                    // the
                    // 50% black scrim over the pure green covered screen (~0xFF007F00), NOT red
                    // fill.
                    for ((cx, cy) in listOf(2 to 2, 357 to 2, 357 to 637, 2 to 637)) {
                        val px = bmp.getPixel(cx, cy)
                        val r = (px shr 16) and 0xFF
                        val g = (px shr 8) and 0xFF
                        val b = px and 0xFF
                        assertTrue(
                            r <= 15 && g in 100..155 && b <= 15,
                            "Corner ($cx,$cy) must show scrim over covered green screen (displayCorners=48px), got rgba=($r,$g,$b) hex=0x${px.toUInt().toString(16)}",
                        )
                    }
                } finally {
                    bmp.recycle()
                }

                back.cancelGesture()
                app.settle()
            }
    }

    @Test
    fun fillVisualCornerRadiiPxFallsBackToBackgroundShapeAndRespectsExplicitOverride() {
        var env: UiEnv? = null
        var bgRoundedNode: LNode? = null
        var bgCircleNode: LNode? = null
        var explicitOverRoundedNode: LNode? = null
        var explicitOverClipAndCircleNode: LNode? = null
        var clipOverBgNode: LNode? = null
        var plainRectNode: LNode? = null

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                Column(Modifier.fillMaxSize()) {
                    // Rounded only via background shape (no clip, no explicit cornerRadius).
                    Box(
                        Modifier.size(160.dp, 80.dp)
                            .background(0xFF1D4ED8.toInt(), RoundedCornerShape(24.dp))
                            .sharedContainer("bg-rounded")
                            .captureNode { node, e ->
                                bgRoundedNode = node
                                env = e
                            }
                    ) {}
                    // Circle only via background shape (no clip, no explicit cornerRadius).
                    Box(
                        Modifier.size(160.dp, 80.dp)
                            .background(0xFF1D4ED8.toInt(), CircleShape)
                            .sharedContainer("bg-circle")
                            .captureNode { node, e ->
                                bgCircleNode = node
                                env = e
                            }
                    ) {}
                    // Explicit cornerRadius must win over rounded background.
                    Box(
                        Modifier.size(160.dp, 80.dp)
                            .background(0xFF1D4ED8.toInt(), RoundedCornerShape(24.dp))
                            .sharedContainer("explicit-over-rounded", cornerRadius = 10.dp)
                            .captureNode { node, e ->
                                explicitOverRoundedNode = node
                                env = e
                            }
                    ) {}
                    // Explicit cornerRadius must win over both clip and circle background.
                    Box(
                        Modifier.size(160.dp, 80.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(0xFF1D4ED8.toInt(), CircleShape)
                            .sharedContainer("explicit-over-both", cornerRadius = 12.dp)
                            .captureNode { node, e ->
                                explicitOverClipAndCircleNode = node
                                env = e
                            }
                    ) {}
                    // Clip shape wins over background shape when explicit cornerRadius is
                    // unspecified.
                    Box(
                        Modifier.size(160.dp, 80.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(0xFF1D4ED8.toInt(), RoundedCornerShape(24.dp))
                            .sharedContainer("clip-over-bg")
                            .captureNode { node, e ->
                                clipOverBgNode = node
                                env = e
                            }
                    ) {}
                    // Unrounded background falls back to 0.
                    Box(
                        Modifier.size(160.dp, 80.dp)
                            .background(0xFF1D4ED8.toInt())
                            .sharedContainer("plain-rect")
                            .captureNode { node, e ->
                                plainRectNode = node
                                env = e
                            }
                    ) {}
                }
            }
            .use { app ->
                app.settle()
                val capturedEnv = checkNotNull(env)
                val posScratch = IntArray(2)
                val rect = FloatArray(4)
                val insets = FloatArray(2)
                val radii = FloatArray(8)

                fun assertAllRadii(node: LNode, expectedPx: Float, label: String) {
                    SharedTransitionDraw.captureNodeGeometry(
                        node,
                        capturedEnv,
                        posScratch,
                        rect,
                        insets,
                        radii,
                    )
                    for (i in 0 until 8) {
                        assertApprox(expectedPx, radii[i], tol = 0.01f, msg = "$label radii[$i]")
                    }
                }

                val rounded = checkNotNull(bgRoundedNode)
                assertFalse(rounded.isClipped, "bg-rounded must not rely on Modifier.clip")
                assertAllRadii(
                    rounded,
                    expectedPx = 48f,
                    label = "background RoundedCornerShape(24.dp) at 2x",
                )

                val circle = checkNotNull(bgCircleNode)
                assertFalse(circle.isClipped, "bg-circle must not rely on Modifier.clip")
                // 160x80 dp at 2x = 320x160 px -> min(w, h) / 2 = 80 px.
                assertAllRadii(
                    circle,
                    expectedPx = 80f,
                    label = "background CircleShape min(320,160)/2",
                )

                assertAllRadii(
                    checkNotNull(explicitOverRoundedNode),
                    expectedPx = 20f,
                    label =
                        "explicit cornerRadius(10.dp) wins over RoundedCornerShape(24.dp) background",
                )
                assertAllRadii(
                    checkNotNull(explicitOverClipAndCircleNode),
                    expectedPx = 24f,
                    label = "explicit cornerRadius(12.dp) wins over clip + CircleShape background",
                )
                assertAllRadii(
                    checkNotNull(clipOverBgNode),
                    expectedPx = 28f,
                    label = "clip(14.dp) wins over background(24.dp) when explicit is unspecified",
                )
                assertAllRadii(
                    checkNotNull(plainRectNode),
                    expectedPx = 0f,
                    label = "plain rectangle background falls back to 0",
                )
            }
    }

    @Test
    fun sourceContainerIsHiddenDuringPushAndSeekAndRestoredAfterSettleCancelAndUnmount() {
        val stack = BackStack("list")
        var showNav by signal(true)
        var sourceNode: LNode? = null

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                if (showNav) {
                    LocalNavTransition(
                        ContainerTransformNavTransition(
                            spring = Spring(600.milliseconds),
                            sharedKey = "hide-card",
                        )
                    ) {
                        NavHost(stack) { route ->
                            if (route == "list") {
                                Box(Modifier.fillMaxSize().background(0xFF111827.toInt())) {
                                    Box(
                                        Modifier.padding(start = 40.dp, top = 160.dp)
                                            .size(240.dp, 120.dp)
                                            .background(
                                                0xFF1D4ED8.toInt(),
                                                RoundedCornerShape(20.dp),
                                            )
                                            .sharedContainer("hide-card")
                                            .captureNode { node, _ -> sourceNode = node }
                                    ) {
                                        Text("Card")
                                    }
                                }
                            } else {
                                Box(
                                    Modifier.fillMaxSize()
                                        .background(0xFF0F172A.toInt())
                                        .sharedContainer("hide-card")
                                ) {
                                    Text("Detail")
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val src = checkNotNull(sourceNode)
                assertApprox(1f, src.layerProperties()[0], msg = "Source alpha at rest")

                // 1. Push: source hidden while running, restored to 1 on settle.
                stack.push("detail")
                app.frame(16L)
                assertEquals(1, app.host.overlays.size, "Overlay active during push")
                assertApprox(
                    0f,
                    src.layerProperties()[0],
                    msg = "Source alpha must be 0 during push",
                )

                app.settle()
                assertEquals(0, app.host.overlays.size, "Overlay cleared after push settle")
                assertApprox(
                    1f,
                    src.layerProperties()[0],
                    msg = "Source alpha must restore to 1 after push settle",
                )

                // 2. Predictive-back seek: source hidden while seeking, restored to 1 after cancel.
                val back = checkNotNull(app.host.backDispatcher)
                assertTrue(back.startGesture(BackEvent(progress = 0f, edge = BackEdge.Start)))
                back.gestureProgress(BackEvent(progress = 0.4f, edge = BackEdge.Start))
                app.frame(16L)
                assertEquals(1, app.host.overlays.size, "Overlay active during seek")
                assertApprox(
                    0f,
                    src.layerProperties()[0],
                    msg = "Source alpha must be 0 during predictive-back seek",
                )

                back.cancelGesture()
                app.settle()
                assertEquals(0, app.host.overlays.size, "Overlay cleared after cancel settle")
                assertApprox(
                    1f,
                    src.layerProperties()[0],
                    msg = "Source alpha must restore to 1 after seek cancel",
                )

                // 3. Unmounting NavHost mid-seek must restore source alpha to 1 and clear overlay.
                assertTrue(back.startGesture(BackEvent(progress = 0f, edge = BackEdge.Start)))
                back.gestureProgress(BackEvent(progress = 0.5f, edge = BackEdge.Start))
                app.frame(16L)
                assertEquals(1, app.host.overlays.size, "Overlay active before mid-seek unmount")
                assertApprox(
                    0f,
                    src.layerProperties()[0],
                    msg = "Source alpha must be 0 before mid-seek unmount",
                )

                showNav = false
                app.frame(0L)
                assertEquals(
                    0,
                    app.host.overlays.size,
                    "Overlay must be removed when NavHost unmounts mid-seek",
                )
                assertApprox(
                    1f,
                    src.layerProperties()[0],
                    msg = "Source alpha must restore to 1 when NavHost unmounts mid-seek",
                )

                // 4. Unmounting NavHost mid-push must also restore source alpha to 1 and clear
                // overlay.
                stack.pop()
                sourceNode = null
                showNav = true
                app.settle()
                val src2 = checkNotNull(sourceNode)
                assertApprox(1f, src2.layerProperties()[0], msg = "Remounted source alpha at rest")
                stack.push("detail")
                app.frame(16L)
                assertEquals(1, app.host.overlays.size, "Overlay active before mid-push unmount")
                assertApprox(
                    0f,
                    src2.layerProperties()[0],
                    msg = "Source alpha must be 0 before mid-push unmount",
                )

                showNav = false
                app.frame(0L)
                assertEquals(
                    0,
                    app.host.overlays.size,
                    "Overlay must be removed when NavHost unmounts mid-push",
                )
                assertApprox(
                    1f,
                    src2.layerProperties()[0],
                    msg = "Source alpha must restore to 1 when NavHost unmounts mid-push",
                )
            }
    }

    @Test
    fun popReResolvesReplacedSourceNodeUnderSameKey() {
        val stack = BackStack("list")
        var generation by signal(0)
        val capturedNodes = HashMap<Int, LNode>()
        val containerGreen = 0xFF00FF00.toInt()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LocalNavTransition(
                    ContainerTransformNavTransition(
                        spring = Spring(400.milliseconds, bounce = 0f),
                        sharedKey = "replaced-card",
                        scrimColor = 0,
                        containerColor = containerGreen,
                        fadeEnd = 0.5f,
                    )
                ) {
                    NavHost(stack) { route ->
                        if (route == "list") {
                            Box(Modifier.fillMaxSize().background(0xFF000000.toInt())) {
                                when {
                                    generation == 0 ->
                                        Box(
                                            Modifier.padding(start = 30.dp, top = 40.dp)
                                                .size(200.dp, 100.dp)
                                                .background(
                                                    containerGreen,
                                                    RoundedCornerShape(16.dp),
                                                )
                                                .sharedContainer(
                                                    "replaced-card",
                                                    cornerRadius = 16.dp,
                                                )
                                                .captureNode { node, _ -> capturedNodes[0] = node }
                                        ) {}
                                    generation == 1 ->
                                        Box(
                                            Modifier.padding(start = 30.dp, top = 260.dp)
                                                .size(200.dp, 100.dp)
                                                .background(
                                                    containerGreen,
                                                    RoundedCornerShape(16.dp),
                                                )
                                                .sharedContainer(
                                                    "replaced-card",
                                                    cornerRadius = 16.dp,
                                                )
                                                .captureNode { node, _ -> capturedNodes[1] = node }
                                        ) {}
                                    else ->
                                        Box(
                                            Modifier.padding(start = 30.dp, top = 440.dp)
                                                .size(200.dp, 100.dp)
                                                .background(
                                                    containerGreen,
                                                    RoundedCornerShape(16.dp),
                                                )
                                                .sharedContainer(
                                                    "replaced-card",
                                                    cornerRadius = 16.dp,
                                                )
                                                .captureNode { node, _ -> capturedNodes[2] = node }
                                        ) {}
                                }
                            }
                        } else {
                            Box(Modifier.fillMaxSize().background(0xFF0000FF.toInt())) {}
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val node0 = checkNotNull(capturedNodes[0])

                // Push detail and settle.
                stack.push("detail")
                app.settle()

                // Replace the source card under the same key while the pushed screen is up
                // (simulating
                // a covered LazyColumn recycling/re-creating the item). Because the covered
                // screen's
                // Owner is paused while dormant, the branch swap runs when pop wakes the list —
                // right
                // after Reveal initially attached to node0.
                generation = 1
                app.frame(0L)

                // Pop: must re-resolve to the newly mounted node1, hide node1 (and restore node0),
                // and
                // collapse into node1's bounds (y=260..360), not node0's stale bounds (y=40..140).
                assertTrue(stack.pop())
                app.frame(16L)
                val node1 = checkNotNull(capturedNodes[1])
                assertTrue(node1 !== node0, "Generation 1 must mount a distinct LNode")
                assertNull(node0.parent, "Replaced node0 must be detached from the tree")
                assertEquals(1, app.host.overlays.size, "Pop overlay must be active")
                assertApprox(
                    0f,
                    node1.layerProperties()[0],
                    msg = "New source node1 must be hidden during pop",
                )
                assertApprox(
                    1f,
                    node0.layerProperties()[0],
                    msg = "Detached node0 must not remain hidden",
                )

                // Advance near the end of the 400 ms pop while the overlay is still running so the
                // container has collapsed tightly onto the target card rect.
                repeat(18) { app.frame(16L) }
                assertEquals(
                    1,
                    app.host.overlays.size,
                    "Pop overlay should still be active near end of 400ms spring",
                )
                val popFile =
                    File("build/container-transform-test/replaced-source-pop.png").apply {
                        parentFile?.mkdirs()
                    }
                app.png(popFile)
                val popBmp = BitmapFactory.decodeFile(popFile.absolutePath)
                try {
                    assertEquals(
                        0xFF000000.toInt(),
                        popBmp.getPixel(130, 90),
                        "Old node0 location (y=40..140) must be uncovered",
                    )
                    val targetPx = popBmp.getPixel(130, 310)
                    val targetG = (targetPx shr 8) and 0xFF
                    assertTrue(
                        targetG >= 180,
                        "Container must collapse onto new node1 (y=260..360), got 0x${targetPx.toUInt().toString(16)}",
                    )
                } finally {
                    popBmp.recycle()
                }

                app.settle()
                assertApprox(
                    1f,
                    node1.layerProperties()[0],
                    msg = "node1 alpha must restore to 1 after pop settle",
                )

                // Also verify mid-seek replacement: push again, start predictive back (binding
                // node1),
                // replace with node2 while the seek session is active, and seek to progress = 1 (p
                // = 0).
                stack.push("detail")
                app.settle()
                val back = checkNotNull(app.host.backDispatcher)
                assertTrue(back.startGesture(BackEvent(progress = 0f, edge = BackEdge.Start)))
                back.gestureProgress(BackEvent(progress = 0.5f, edge = BackEdge.Start))
                app.frame(16L)
                assertApprox(0f, node1.layerProperties()[0], msg = "node1 hidden when seek starts")

                generation = 2
                back.gestureProgress(BackEvent(progress = 1f, edge = BackEdge.Start))
                app.frame(16L)
                val node2 = checkNotNull(capturedNodes[2])
                assertTrue(node2 !== node1, "Generation 2 must mount a distinct LNode")
                assertNull(node1.parent, "Replaced node1 must be detached from the tree")
                assertApprox(
                    0f,
                    node2.layerProperties()[0],
                    msg = "New source node2 must be hidden after mid-seek replacement",
                )
                assertApprox(
                    1f,
                    node1.layerProperties()[0],
                    msg = "Replaced node1 alpha must be restored to 1",
                )

                val seekFile =
                    File("build/container-transform-test/replaced-source-seek.png").apply {
                        parentFile?.mkdirs()
                    }
                app.png(seekFile)
                val seekBmp = BitmapFactory.decodeFile(seekFile.absolutePath)
                try {
                    assertEquals(
                        0xFF000000.toInt(),
                        seekBmp.getPixel(130, 310),
                        "Old node1 location (y=260..360) must be uncovered",
                    )
                    assertEquals(
                        containerGreen,
                        seekBmp.getPixel(130, 490),
                        "Container must collapse onto new node2 (y=440..540)",
                    )
                } finally {
                    seekBmp.recycle()
                }

                assertTrue(back.commitGesture())
                app.settle()
                assertApprox(
                    1f,
                    node2.layerProperties()[0],
                    msg = "node2 alpha must restore to 1 after commit settle",
                )
            }
    }

    @Test
    fun crowViewOverlayLoopAllocatesZeroBytesPerFrame() {
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                Box(Modifier.fillMaxSize().background(0xFF0F172A.toInt())) {}
            }
            .use { app ->
                app.settle()
                val bmp = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                try {
                    // Baseline: draw the host to a canvas with no overlays registered.
                    repeat(60) { app.host.draw(canvas) }
                    val baseline =
                        steadyBytesPerFrame(windows = 3, samples = 60) {
                            app.host.draw(canvas)
                        }

                    // Register one active no-op overlay and warm up so overlaySnapshot grows once.
                    val invocations = IntArray(1)
                    val noopOverlay: (Canvas) -> Unit = { invocations[0]++ }
                    app.host.overlays.add(noopOverlay)
                    try {
                        repeat(60) { app.host.draw(canvas) }
                        val withOverlay =
                            steadyBytesPerFrame(windows = 3, samples = 60) {
                                app.host.draw(canvas)
                            }
                        val net = withOverlay - baseline
                        println(
                            "CROW_VIEW_OVERLAY_ALLOC: withOverlay=$withOverlay B, baseline=$baseline B, net=$net B, calls=${invocations[0]}"
                        )
                        assertTrue(
                            invocations[0] >= 240,
                            "No-op overlay must run on every drawn frame",
                        )
                        assertEquals(
                            0L,
                            net,
                            "CrowView.onDraw overlay loop must add 0 B/frame (withOverlay=$withOverlay B, baseline=$baseline B)",
                        )
                    } finally {
                        app.host.overlays.remove(noopOverlay)
                    }
                } finally {
                    bmp.recycle()
                }
            }
    }

    private fun verticalSpanOfColor(bmp: Bitmap, x: Int, targetRed: Int, maxBlue: Int): Int {
        var minY = Int.MAX_VALUE
        var maxY = -1
        for (y in 0 until bmp.height) {
            val px = bmp.getPixel(x, y)
            val r = (px shr 16) and 0xFF
            val b = px and 0xFF
            if (r >= targetRed - 16 && b <= maxBlue) {
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        return if (maxY >= minY) maxY - minY + 1 else 0
    }

    private fun colorBoundingBox(bmp: Bitmap, targetColor: Int, tolerance: Int): IntArray? {
        val tr = (targetColor shr 16) and 0xFF
        val tg = (targetColor shr 8) and 0xFF
        val tb = targetColor and 0xFF
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = -1
        var maxY = -1
        for (y in 0 until bmp.height) {
            for (x in 0 until bmp.width) {
                val px = bmp.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                if (
                    abs(r - tr) <= tolerance && abs(g - tg) <= tolerance && abs(b - tb) <= tolerance
                ) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (maxX >= minX && maxY >= minY) intArrayOf(minX, minY, maxX, maxY) else null
    }
}
