package crow.ui

import android.graphics.RenderNode
import crow.runtime.BackStack
import crow.runtime.NavHost
import crow.runtime.NavTransition
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.node.LNode
import crow.ui.node.MountProbe
import crow.ui.node.TextNode
import crow.ui.node.activeMountProbe
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DormancyWakeAndMountPrimeTest {

    private fun HeadlessApp.drawHardware() {
        val rn = RenderNode("dormancy-wake-test-hw")
        rn.setPosition(0, 0, widthPx, heightPx)
        val c = rn.beginRecording()
        try {
            host.draw(c)
        } finally {
            rn.endRecording()
        }
    }

    private fun HeadlessApp.hardwareFrame() {
        crow.signals.flush()
        host.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(widthPx, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(heightPx, android.view.View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, widthPx, heightPx)
        drawHardware()
    }

    @Test
    fun wakingCleanDormantScreenSkipsTextReshapingAndLayerRerecording() {
        var label by signal("Single line title")
        headless(widthDp = 240, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.fillMaxSize().graphicsLayer { alpha = 0.99f }
                    ) {
                        Text(label)
                        Text(
                            "A longer wrapped paragraph that spans multiple lines inside the 240 dp container so it takes the StaticLayout path.",
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                app.hardwareFrame()

                val screenLayer = app.root.child(0).child(0)
                val singleText = screenLayer.child(0) as TextNode
                val multiText = screenLayer.child(1) as TextNode
                assertTrue(singleText.drawsShapedRuns, "single-line text should use shaped fast path")
                assertFalse(multiText.drawsShapedRuns, "wrapped paragraph should use StaticLayout")
                val initialShapes = singleText.shapeCount

                // Going dormant and waking with nothing changed must skip re-shaping, re-measuring
                // StaticLayout line widths, and re-recording the clean hardware layer.
                screenLayer.isDormant = true
                app.hardwareFrame()

                var layersRecorded = 0
                var lineWidthCalls = 0
                val probe =
                    object : MountProbe {
                        override fun onLayerRecorded(node: LNode) {
                            if (node === screenLayer) layersRecorded++
                        }

                        override fun onTextLineWidthMeasured(node: TextNode, lines: Int) {
                            if (node === multiText) lineWidthCalls++
                        }
                    }
                val prevProbe = activeMountProbe
                activeMountProbe = probe
                try {
                    screenLayer.isDormant = false
                    app.hardwareFrame()
                } finally {
                    activeMountProbe = prevProbe
                }

                assertEquals(
                    initialShapes,
                    singleText.shapeCount,
                    "waking clean dormant single-line text must reuse cached width without re-shaping",
                )
                assertEquals(
                    0,
                    lineWidthCalls,
                    "waking clean dormant multi-line text must reuse cached StaticLayout width",
                )
                assertEquals(
                    0,
                    layersRecorded,
                    "waking clean dormant layer at unchanged size must not re-record its RenderNode",
                )
                assertEquals(240, screenLayer.measuredWidth)
                assertEquals(400, screenLayer.measuredHeight)

                // A dormant layer that WAS invalidated while dormant must still re-record on wake.
                screenLayer.isDormant = true
                app.hardwareFrame()
                label = "Changed while dormant"
                app.hardwareFrame()

                layersRecorded = 0
                activeMountProbe = probe
                try {
                    screenLayer.isDormant = false
                    app.hardwareFrame()
                } finally {
                    activeMountProbe = prevProbe
                }
                assertTrue(
                    layersRecorded > 0,
                    "waking a layer modified while dormant must re-record it",
                )
                assertTrue(
                    singleText.shapeCount > initialShapes,
                    "modified single-line text must re-shape on wake",
                )

                // Resizing the host while dormant must re-record the layer at the new size on wake.
                screenLayer.isDormant = true
                app.hardwareFrame()
                app.resize(widthDp = 300, heightDp = 400)
                app.hardwareFrame()

                layersRecorded = 0
                activeMountProbe = probe
                try {
                    screenLayer.isDormant = false
                    app.hardwareFrame()
                } finally {
                    activeMountProbe = prevProbe
                }
                assertTrue(
                    layersRecorded > 0,
                    "waking a dormant layer after a size change must re-record it",
                )
                assertEquals(300, screenLayer.measuredWidth)
            }
    }

    private fun screenNodes(root: LNode): List<LNode> =
        (0 until root.childCount).map { root.child(it) }.filter { it.childCount > 0 }

    @Test
    fun transitionsPrimeNewlyMountedScreenBeforeStartingSpring() {
        val transitions: List<Pair<String, () -> NavTransition>> =
            listOf(
                "SlideNavTransition" to { SlideNavTransition() },
                "SlideOverTransition" to { SlideOverTransition() },
                "SpatialNavTransition" to { CupertinoSlideTransition() },
            )
        for ((name, factory) in transitions) {
            val stack = BackStack("home")
            headless(widthDp = 360, heightDp = 640, density = 1f) {
                    NavHost(stack, transition = factory()) { route ->
                        Box(Modifier.fillMaxSize()) {
                            Text(if (route == "home") "Home screen" else "Detail screen")
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    app.hardwareFrame()

                    val homeBox = screenNodes(app.root).single()
                    assertEquals(0f, homeBox.layerProperties()[1], 0.01f, "$name home at rest")

                    stack.push("detail")

                    // Frame 0 (mount prime): detail mounts, measures, and draws at its off-screen
                    // start pose while home stays at rest; afterDraw schedules the spring for V1.
                    app.frame(16L)
                    val screens = screenNodes(app.root)
                    assertEquals(2, screens.size, "$name detail mounted on frame 0")
                    val detailBox = screens[1]
                    assertEquals(360, detailBox.measuredWidth, "$name detail measured on frame 0")
                    assertTrue(detailBox.hasDrawn, "$name detail drawn on frame 0")
                    assertEquals(
                        360f,
                        detailBox.layerProperties()[1],
                        0.5f,
                        "$name detail must hold start pose during mount frame",
                    )
                    assertEquals(
                        0f,
                        homeBox.layerProperties()[1],
                        0.5f,
                        "$name home must stay stationary during mount frame",
                    )
                    assertTrue(
                        app.host.afterDraw.isEmpty(),
                        "$name afterDraw hook must drain after frame 0",
                    )

                    // Frame 1 (first animated frame): pure layer movement, zero measure/layout work.
                    var measuresExecuted = 0
                    val probe =
                        object : MountProbe {
                            override fun onMeasureExecuted(node: LNode) {
                                measuresExecuted++
                            }
                        }
                    val prevProbe = activeMountProbe
                    activeMountProbe = probe
                    try {
                        app.frame(16L)
                    } finally {
                        activeMountProbe = prevProbe
                    }
                    assertEquals(
                        0,
                        measuresExecuted,
                        "$name first animated frame must not re-measure",
                    )
                    val detailTx = detailBox.layerProperties()[1]
                    val homeTx = homeBox.layerProperties()[1]
                    assertTrue(
                        detailTx > 0f && detailTx < 360f,
                        "$name detail should advance on frame 1 (tx=$detailTx)",
                    )
                    assertTrue(
                        homeTx < 0f,
                        "$name home should parallax left on frame 1 (tx=$homeTx)",
                    )

                    app.settle()
                    assertEquals(0f, detailBox.layerProperties()[1], 0.5f, "$name detail settled")
                    assertTrue(homeBox.isDormant, "$name home dormant after push settles")
                }
        }
    }

    @Test
    fun immediatePopBeforeDrawCancelsMountPrimeWithoutLeakingHooks() {
        val stack = BackStack("home")
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                NavHost(stack, transition = SlideNavTransition()) { route ->
                    Box(Modifier.fillMaxSize()) { Text(route) }
                }
            }
            .use { app ->
                app.settle()
                stack.push("detail")
                crow.signals.flush()
                assertTrue(
                    app.host.afterDraw.isNotEmpty(),
                    "push must queue mount-prime afterDraw hook before draw runs",
                )
                stack.pop()
                crow.signals.flush()
                assertTrue(
                    app.host.afterDraw.isEmpty(),
                    "popping before mount frame draws must cancel pending prime hooks",
                )
                app.settle()
                val screens = screenNodes(app.root)
                assertEquals(1, screens.size)
                assertEquals(0f, screens[0].layerProperties()[1], 0.5f)
            }
    }

    @Test
    fun rtlFlipInvalidatesCachedSingleLineWidthAndReshapes() {
        headless(widthDp = 240, heightDp = 120, density = 1f) {
                Box(Modifier.fillMaxSize()) { Text("123!") }
            }
            .use { app ->
                app.settle()
                app.hardwareFrame()
                val box = app.root.child(0)
                val text = box.child(0) as TextNode
                val shapesAfterLtr = text.shapeCount
                assertFalse(text.needsShaping, "cached single-line text should not need shaping")

                box.setExplicitRtl(true)
                assertTrue(text.needsShaping, "RTL flip must invalidate cached single-line shaping")
                app.hardwareFrame()
                assertTrue(
                    text.shapeCount > shapesAfterLtr,
                    "RTL flip must re-shape single-line text",
                )
            }
    }

    @Test
    fun plainLtrStaticLayoutFastDrawMatchesLayoutDrawPixelForPixel() {
        val text =
            "Line 0 (drag to scroll, tap to select) wrapping cleanly across multiple lines with numbers 12345 and punctuation!"
        for (style in listOf(
            crow.ui.node.TextNodeStyle(sizePx = 28f, color = 0xFF1A1A1A.toInt(), lineHeightPx = 40f),
            crow.ui.node.TextNodeStyle(
                sizePx = 28f,
                color = 0xFF1A1A1A.toInt(),
                strikethrough = true,
                letterSpacingEm = 0.05f,
            ),
        )) {
            val node = TextNode(text, style).apply { width = LNode.WRAP }
            node.measure(maxWidth = 260, maxHeight = LNode.INFINITE)
            val layout = checkNotNull(node.currentLayout)
            assertTrue(layout.lineCount >= 3, "text must wrap across multiple lines")

            val w = 280
            val h = node.measuredHeight + 20
            val bmpFast =
                android.graphics.Bitmap.createBitmap(
                    w,
                    h,
                    android.graphics.Bitmap.Config.ARGB_8888,
                )
            val bmpRef =
                android.graphics.Bitmap.createBitmap(
                    w,
                    h,
                    android.graphics.Bitmap.Config.ARGB_8888,
                )
            try {
                node.drawContent(android.graphics.Canvas(bmpFast), 0f, 0f)
                layout.paint.color = style.color
                layout.draw(android.graphics.Canvas(bmpRef))
                val pFast = IntArray(w * h)
                val pRef = IntArray(w * h)
                bmpFast.getPixels(pFast, 0, w, 0, 0, w, h)
                bmpRef.getPixels(pRef, 0, w, 0, 0, w, h)
                assertTrue(
                    pFast.contentEquals(pRef),
                    "plain LTR StaticLayout fast draw must match Layout.draw pixel-for-pixel",
                )
            } finally {
                bmpFast.recycle()
                bmpRef.recycle()
            }
        }
    }

    @Test
    fun redrawingSingleLineTextAfterHardwareReleaseSkipsReshapingAndMatchesPixels() {
        val style = crow.ui.node.TextNodeStyle(sizePx = 28f, color = 0xFF1A1A1A.toInt())
        for (sample in listOf("Open details →", "Hello مرحبا 123")) {
            val node = TextNode(sample, style)
            node.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
            assertTrue(node.drawsShapedRuns)
            val shapesAfterMeasure = node.shapeCount

            val w = (node.measuredWidth + 20).coerceAtLeast(64)
            val h = (node.measuredHeight + 20).coerceAtLeast(48)
            val bmpWithMt =
                android.graphics.Bitmap.createBitmap(
                    w,
                    h,
                    android.graphics.Bitmap.Config.ARGB_8888,
                )
            val bmpAfterRelease =
                android.graphics.Bitmap.createBitmap(
                    w,
                    h,
                    android.graphics.Bitmap.Config.ARGB_8888,
                )
            val rn = RenderNode("single-line-release-test")
            rn.setPosition(0, 0, w, h)
            try {
                // Draw while MeasuredText is still resident.
                node.drawContent(android.graphics.Canvas(bmpWithMt), 0f, 0f)
                assertEquals(shapesAfterMeasure, node.shapeCount)

                // Hardware recording releases `measured = null`.
                val rec = rn.beginRecording()
                try {
                    node.drawContent(rec, 0f, 0f)
                } finally {
                    rn.endRecording()
                }
                assertEquals(shapesAfterMeasure, node.shapeCount)

                // Subsequent re-draw (e.g. after HWUI frees a dormant screen's display list)
                // must draw directly without calling shape() again, and match pixel-for-pixel.
                node.drawContent(android.graphics.Canvas(bmpAfterRelease), 0f, 0f)
                assertEquals(
                    shapesAfterMeasure,
                    node.shapeCount,
                    "re-drawing '$sample' after hardware release must not re-shape",
                )
                val p1 = IntArray(w * h)
                val p2 = IntArray(w * h)
                bmpWithMt.getPixels(p1, 0, w, 0, 0, w, h)
                bmpAfterRelease.getPixels(p2, 0, w, 0, 0, w, h)
                assertTrue(
                    p1.contentEquals(p2),
                    "re-drawing '$sample' without MeasuredText must match pixel-for-pixel",
                )
            } finally {
                rn.discardDisplayList()
                bmpWithMt.recycle()
                bmpAfterRelease.recycle()
            }
        }
    }
}
