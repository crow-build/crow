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
import crow.ui.node.measure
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

    @Test
    fun mountPrimeHoldsDepartingScreenWhenFlushedBeforeVsync() {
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

                    // Match Android input-event -> flush -> next-vsync order.
                    stack.push("detail")
                    crow.signals.flush()
                    app.frame(16L)

                    val screens = screenNodes(app.root)
                    assertEquals(2, screens.size, "$name detail mounted on frame 0")
                    val detailBox = screens[1]
                    assertEquals(
                        360f,
                        detailBox.layerProperties()[1],
                        0.5f,
                        "$name detail must hold start pose on mount frame when flushed before vsync",
                    )
                    assertEquals(
                        0f,
                        homeBox.layerProperties()[1],
                        0.5f,
                        "$name home must ALSO hold start pose on mount frame when flushed before vsync",
                    )

                    app.frame(16L)
                    val detailTx = detailBox.layerProperties()[1]
                    val homeTx = homeBox.layerProperties()[1]
                    assertTrue(
                        detailTx > 0f && detailTx < 360f,
                        "$name detail should start sliding on frame 1 (tx=$detailTx)",
                    )
                    assertTrue(
                        homeTx < 0f,
                        "$name home should start parallaxing on frame 1 (tx=$homeTx)",
                    )
                    app.settle()
                }
        }
    }

    @Test
    fun softHyphenWrappedStringMatchesLayoutDrawPixelForPixel() {
        val style = crow.ui.node.TextNodeStyle(sizePx = 28f, color = 0xFF1A1A1A.toInt())
        val text = "super\u00ADcali\u00ADfragilistic\u00ADexpialidocious"
        val node = TextNode(text, style).apply { width = LNode.WRAP }
        node.measure(maxWidth = 140, maxHeight = LNode.INFINITE)
        val layout = checkNotNull(node.currentLayout)
        assertTrue(layout.lineCount >= 2, "soft-hyphen word must wrap")

        val w = 180
        val h = node.measuredHeight + 20
        val bmpFast =
            android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val bmpRef =
            android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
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
                "soft-hyphenated wrapped text must match Layout.draw pixel-for-pixel",
            )
        } finally {
            bmpFast.recycle()
            bmpRef.recycle()
        }
    }

    @Test
    fun dynamicAppendFollowedByWidthExpansionReshapesInsteadOfUsingStaleMeasuredText() {
        val style = crow.ui.node.TextNodeStyle(sizePx = 28f, color = 0xFF1A1A1A.toInt())
        val node = TextNode("Hello", style).apply { width = LNode.WRAP }
        node.measure(maxWidth = 220, maxHeight = LNode.INFINITE)
        assertTrue(node.drawsShapedRuns)

        // First append sets appendSeen=true; short enough for single-line check to call shape()
        // and leave measured != null, yet wider than 220 so it builds a DynamicLayout.
        node.setText("Hello world wrapping")
        node.measure(maxWidth = 220, maxHeight = LNode.INFINITE)
        assertFalse(node.drawsShapedRuns, "wrapped text should be on layout path")

        // Second append hits tryAppendDynamic (which clears measuredTextWidth = -1f).
        node.setText("Hello world wrapping more")
        node.measure(maxWidth = 220, maxHeight = LNode.INFINITE)

        // Widening the container lets the appended text fit on a single line: must re-shape
        // the full appended text and report positive width matching a fresh TextNode.
        node.measure(maxWidth = 2000, maxHeight = LNode.INFINITE)
        val reference = TextNode("Hello world wrapping more", style).apply { width = LNode.WRAP }
        reference.measure(maxWidth = 2000, maxHeight = LNode.INFINITE)
        assertTrue(node.drawsShapedRuns)
        assertEquals(
            reference.measuredWidth,
            node.measuredWidth,
            "widened node after dynamic append must re-shape full appended text",
        )
    }

    @Test
    fun plainForMeasureMatchesStaticLayoutOnWrappedAndNewlineStrings() {
        val style = crow.ui.node.TextNodeStyle(sizePx = 24f, color = 0xFF1A1A1A.toInt())
        // Soft-wrapped lines (no '\n'): plainForMeasure matches StaticLayout.getLineWidth exactly.
        for (sample in listOf(
            "hello world wrapping nicely across several lines with spaces",
            "word1    word2    word3    word4",
        )) {
            val node = TextNode(sample, style).apply { width = LNode.WRAP }
            node.measure(maxWidth = 160, maxHeight = LNode.INFINITE)
            val layout = checkNotNull(node.currentLayout)
            var expectedMax = 0
            for (line in 0 until layout.lineCount) {
                expectedMax =
                    maxOf(expectedMax, kotlin.math.ceil(layout.getLineWidth(line)).toInt())
            }
            assertEquals(
                kotlin.math.min(expectedMax, 160),
                node.measuredWidth,
                "plainForMeasure contentWidth must match StaticLayout.getLineWidth for '$sample'",
            )
        }
        // Explicit '\n' lines: stripping '\n' avoids counting a phantom newline glyph advance
        // (matching Layout.getLineMax on '\n'-terminated lines).
        val nlSample = "hello   \nworld   \nlast"
        val nlNode = TextNode(nlSample, style).apply { width = LNode.WRAP }
        nlNode.measure(maxWidth = 160, maxHeight = LNode.INFINITE)
        val nlLayout = checkNotNull(nlNode.currentLayout)
        var expectedMax = 0
        for (line in 0 until nlLayout.lineCount) {
            expectedMax =
                maxOf(expectedMax, kotlin.math.ceil(nlLayout.getLineMax(line)).toInt())
        }
        assertEquals(
            kotlin.math.min(expectedMax, 160),
            nlNode.measuredWidth,
            "plainForMeasure must strip '\\n' and match visible line extent",
        )
    }

    @Test
    fun rtlBidiAndSpannedWrappedTextFallsBackAndMatchesLayoutDraw() {
        val style = crow.ui.node.TextNodeStyle(sizePx = 26f, color = 0xFF1A1A1A.toInt())
        val spanned =
            android.text.SpannableString("Bold and large spanned text wrapping across lines").apply {
                setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    0,
                    4,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                setSpan(
                    android.text.style.RelativeSizeSpan(1.4f),
                    9,
                    14,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                setSpan(
                    android.text.style.ForegroundColorSpan(0xFFD32F2F.toInt()),
                    15,
                    22,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        val samples: List<Pair<CharSequence, Boolean>> =
            listOf(
                "مرحبا بالعالم هذا نص عربي طويل يمتد على عدة أسطر متتالية" to false,
                "Hello مرحبا world this mixed bidi sentence wraps cleanly across lines" to false,
                "English text inside an explicit RTL layout direction wrapping nicely" to true,
                "Tab\tseparated\tcolumns\twrapping\tacross\tmultiple\tlines" to false,
                spanned to false,
            )
        for ((cs, rtl) in samples) {
            val node = TextNode(cs, style).apply { width = LNode.WRAP }
            if (rtl) node.setExplicitRtl(true)
            node.measure(maxWidth = 220, maxHeight = LNode.INFINITE)
            val layout = checkNotNull(node.currentLayout)
            assertTrue(layout.lineCount >= 2, "sample must wrap")

            val w = 240
            val h = node.measuredHeight + 20
            val bmpActual =
                android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val bmpRef =
                android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                node.drawContent(android.graphics.Canvas(bmpActual), 0f, 0f)
                val refCanvas = android.graphics.Canvas(bmpRef)
                // Replicate TextNode's linesAlignRight shift for RTL paragraphs in narrower WRAP boxes.
                val boxW = node.measuredWidth
                var allRight = true
                for (line in 0 until layout.lineCount) {
                    val rtlPara = layout.getParagraphDirection(line) == android.text.Layout.DIR_RIGHT_TO_LEFT
                    val alignRight =
                        when (layout.getParagraphAlignment(line)) {
                            android.text.Layout.Alignment.ALIGN_NORMAL -> rtlPara
                            android.text.Layout.Alignment.ALIGN_OPPOSITE -> !rtlPara
                            else -> false
                        }
                    if (!alignRight) allRight = false
                }
                if (allRight && boxW < layout.width) {
                    refCanvas.translate((boxW - layout.width).toFloat(), 0f)
                }
                layout.paint.color = style.color
                layout.draw(refCanvas)
                val pActual = IntArray(w * h)
                val pRef = IntArray(w * h)
                bmpActual.getPixels(pActual, 0, w, 0, 0, w, h)
                bmpRef.getPixels(pRef, 0, w, 0, 0, w, h)
                assertTrue(
                    pActual.contentEquals(pRef),
                    "RTL/bidi/tab/spanned wrapped text must match Layout.draw pixel-for-pixel (rtl=$rtl)",
                )
            } finally {
                bmpActual.recycle()
                bmpRef.recycle()
            }
        }
    }

    @Test
    fun widthChangeFontScaleAndPostReleaseTextChangeInvalidateFastPaths() {
        val baseStyle = crow.ui.node.TextNodeStyle(sizePx = 24f, color = 0xFF1A1A1A.toInt())
        val scaledStyle = crow.ui.node.TextNodeStyle(sizePx = 36f, color = 0xFF1A1A1A.toInt())

        // 1. Released single-line text: text change, font-scale change, and width narrowing.
        val node = TextNode("Short label", baseStyle).apply { width = LNode.WRAP }
        node.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
        assertTrue(node.drawsShapedRuns)
        val rn = RenderNode("release-invalidation")
        rn.setPosition(0, 0, 600, 100)
        try {
            val c = rn.beginRecording()
            try {
                node.drawContent(c, 0f, 0f)
            } finally {
                rn.endRecording()
            }

            // Text change after release must re-shape.
            val shapesBeforeText = node.shapeCount
            node.setText("Much longer replacement label text")
            node.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
            assertTrue(node.shapeCount > shapesBeforeText, "setText after release must re-shape")
            val refAfterText =
                TextNode("Much longer replacement label text", baseStyle).apply {
                    width = LNode.WRAP
                }
            refAfterText.measure(maxWidth = 600, maxHeight = LNode.INFINITE)
            assertEquals(refAfterText.measuredWidth, node.measuredWidth)

            // Release again, then simulate font-scale (sizePx 24 -> 36).
            val c2 = rn.beginRecording()
            try {
                node.drawContent(c2, 0f, 0f)
            } finally {
                rn.endRecording()
            }
            val shapesBeforeScale = node.shapeCount
            val widthBeforeScale = node.measuredWidth
            node.setStyle(scaledStyle)
            node.measure(maxWidth = 1000, maxHeight = LNode.INFINITE)
            assertTrue(node.shapeCount > shapesBeforeScale, "font-scale change must re-shape")
            assertTrue(
                node.measuredWidth > widthBeforeScale,
                "font-scale increase must grow measuredWidth",
            )

            // Narrow width so released single-line text must wrap to StaticLayout.
            val c3 = rn.beginRecording()
            try {
                node.drawContent(c3, 0f, 0f)
            } finally {
                rn.endRecording()
            }
            node.measure(maxWidth = 140, maxHeight = LNode.INFINITE)
            assertFalse(node.drawsShapedRuns, "narrowing width must fall back to StaticLayout")
            assertTrue(node.lineCount >= 2, "narrowed text must wrap across multiple lines")

            // Cached StaticLayout (TF_LAYOUT_MEASURED_W): WRAP -> FILL -> WRAP and font-scale change.
            val wrappedW = node.measuredWidth
            val wrappedH = node.measuredHeight
            node.width = LNode.FILL
            node.invalidateLayout()
            node.measure(maxWidth = 140, maxHeight = LNode.INFINITE)
            assertEquals(140, node.measuredWidth)
            node.width = LNode.WRAP
            node.invalidateLayout()
            node.measure(maxWidth = 140, maxHeight = LNode.INFINITE)
            assertEquals(wrappedW, node.measuredWidth)
            // Toggling keepLayout + querying caretX (editableLayout) must clear TF_LAYOUT_MEASURED_W.
            node.keepLayout = true
            node.caretX(0)
            node.measure(maxWidth = 140, maxHeight = LNode.INFINITE)
            assertEquals(wrappedW, node.measuredWidth)
            node.setStyle(baseStyle)
            node.measure(maxWidth = 140, maxHeight = LNode.INFINITE)
            assertTrue(
                node.measuredHeight < wrappedH,
                "font-scale decrease on cached StaticLayout must shrink height",
            )
        } finally {
            rn.discardDisplayList()
        }
    }

    @Test
    fun dormancyWakeHandlesDirtyNestedLayerRtlFlipAndFontScaleChange() {
        var fontSize by signal(15f)
        var cardTitle by signal("Card A")
        headless(widthDp = 240, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().graphicsLayer { alpha = 0.99f }) {
                        Text("Screen header", style = TextStyle(fontSizeSp = fontSize))
                        Box(Modifier.graphicsLayer { alpha = 0.98f }) {
                            Text(cardTitle)
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.hardwareFrame()

                val screenLayer = app.root.child(0).child(0)
                val cardLayer = screenLayer.child(1)

                // 1. Nested dirty layer inside clean dormant screen: only cardLayer re-records.
                screenLayer.isDormant = true
                app.hardwareFrame()
                cardTitle = "Card B"
                app.hardwareFrame()

                var screenRecorded = 0
                var cardRecorded = 0
                val probe =
                    object : MountProbe {
                        override fun onLayerRecorded(node: LNode) {
                            if (node === screenLayer) screenRecorded++
                            if (node === cardLayer) cardRecorded++
                        }
                    }
                val prev = activeMountProbe
                activeMountProbe = probe
                try {
                    screenLayer.isDormant = false
                    app.hardwareFrame()
                } finally {
                    activeMountProbe = prev
                }
                assertEquals(0, screenRecorded, "clean outer screen layer stays cached")
                assertTrue(cardRecorded > 0, "dirty nested card layer must re-record on wake")

                // 2. Font-size (style) change while dormant must re-record screenLayer on wake.
                screenLayer.isDormant = true
                app.hardwareFrame()
                fontSize = 24f
                app.hardwareFrame()

                screenRecorded = 0
                activeMountProbe = probe
                try {
                    screenLayer.isDormant = false
                    app.hardwareFrame()
                } finally {
                    activeMountProbe = prev
                }
                assertTrue(screenRecorded > 0, "font-size change while dormant must re-record layer")

                // 3. Host RTL flip while dormant must re-record screenLayer on wake.
                screenLayer.isDormant = true
                app.hardwareFrame()
                app.setLayoutDirection(crow.runtime.LayoutDirection.Rtl)
                app.hardwareFrame()

                screenRecorded = 0
                activeMountProbe = probe
                try {
                    screenLayer.isDormant = false
                    app.hardwareFrame()
                } finally {
                    activeMountProbe = prev
                }
                assertTrue(screenRecorded > 0, "RTL flip while dormant must re-record layer")
            }
    }

    @Test
    fun transitionInterruptedReversedChainedAndNestedSettleCleanly() {
        // 1. Mid-flight reversal (push -> frame 0 prime -> frame 1 slide -> pop mid-flight).
        for ((name, factory) in listOf<Pair<String, () -> NavTransition>>(
            "SlideNavTransition" to { SlideNavTransition() },
            "SlideOverTransition" to { SlideOverTransition() },
            "SpatialNavTransition" to { CupertinoSlideTransition() },
        )) {
            val stack = BackStack("home")
            headless(widthDp = 360, heightDp = 640, density = 1f) {
                    NavHost(stack, transition = factory()) { route ->
                        Box(Modifier.fillMaxSize()) { Text(route) }
                    }
                }
                .use { app ->
                    app.settle()
                    app.hardwareFrame()

                    stack.push("detail")
                    crow.signals.flush()
                    app.frame(16L) // frame 0: prime
                    app.frame(16L) // frame 1: mid-flight
                    stack.pop() // reverse mid-flight
                    crow.signals.flush()
                    app.settle()

                    val screens = screenNodes(app.root)
                    assertEquals(1, screens.size, "$name mid-flight reversal leaves 1 screen")
                    assertEquals(0f, screens[0].layerProperties()[1], 0.5f, "$name settled at 0")
                    assertTrue(app.host.afterDraw.isEmpty(), "$name leaked no afterDraw hooks")

                    // Chained push before frame 0 draws: push A -> flush -> push B -> settle.
                    stack.push("a")
                    crow.signals.flush()
                    stack.push("b")
                    crow.signals.flush()
                    app.settle()

                    val afterChain = screenNodes(app.root)
                    assertEquals(3, afterChain.size, "$name chained push keeps stack depth 3")
                    assertEquals(0f, afterChain.last().layerProperties()[1], 0.5f)
                    assertTrue(app.host.afterDraw.isEmpty(), "$name chained push leaked no hooks")
                }
        }

        // 2. Nested NavHosts: simultaneous outer + inner push, and inner push while outer is dormant.
        val outer = BackStack("outer1")
        val inner = BackStack("inner1")
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                NavHost(outer, transition = SlideNavTransition()) { oRoute ->
                    if (oRoute == "outer1") {
                        NavHost(inner, transition = SlideNavTransition()) { iRoute ->
                            Box(Modifier.fillMaxSize()) { Text("$oRoute/$iRoute") }
                        }
                    } else {
                        Box(Modifier.fillMaxSize()) { Text(oRoute) }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.hardwareFrame()

                // Simultaneous push on inner + outer before frame 0 draws.
                inner.push("inner2")
                outer.push("outer2")
                crow.signals.flush()
                assertTrue(app.host.afterDraw.isNotEmpty())
                app.settle()
                assertTrue(app.host.afterDraw.isEmpty(), "nested simultaneous push drained all hooks")
                assertTrue(app.findOrNull("outer2") != null)

                // Inner push while outer1 is dormant, then pop outer back to outer1.
                inner.push("inner3")
                crow.signals.flush()
                app.frame(16L)
                outer.pop()
                app.settle()
                assertTrue(app.host.afterDraw.isEmpty(), "nested dormant push drained all hooks")
                assertTrue(app.findOrNull("outer1/inner3") != null)
            }
    }

    @Test
    fun resizedLayerQueuesDirtyDuringMeasureBeforeDraw() {
        headless(widthDp = 240, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().graphicsLayer { alpha = 0.99f }) {
                        Text("Header")
                    }
                }
            }
            .use { app ->
                app.settle()
                app.hardwareFrame()
                val screenLayer = app.root.child(0).child(0)
                screenLayer.isDormant = true
                app.hardwareFrame()
                app.resize(widthDp = 300, heightDp = 400)
                app.hardwareFrame()

                // Wake and run ONLY measure/layout (not draw): LNode.measure() must detect the
                // size mismatch against the RenderNode and queue screenLayer in host.dirtyLayers.
                screenLayer.isDormant = false
                crow.signals.flush()
                app.host.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(
                        app.widthPx,
                        android.view.View.MeasureSpec.EXACTLY,
                    ),
                    android.view.View.MeasureSpec.makeMeasureSpec(
                        app.heightPx,
                        android.view.View.MeasureSpec.EXACTLY,
                    ),
                )
                assertTrue(
                    app.host.dirtyLayers.contains(screenLayer),
                    "measure() must queue resized dormant layer before draw runs",
                )
            }
    }

    @Test
    fun directMeasureAndDrawInvalidateReleasedSingleLineTextOnRtlFlip() {
        val style = crow.ui.node.TextNodeStyle(sizePx = 28f, color = 0xFF1A1A1A.toInt())
        val rn = RenderNode("rtl-direct-test")
        rn.setPosition(0, 0, 400, 100)
        try {
            // 1. Direct measureContent() (no ParallelShaper) after HW release + RTL flip.
            val nodeForMeasure = TextNode("123!", style).apply { width = LNode.WRAP }
            nodeForMeasure.measure(maxWidth = 400, maxHeight = LNode.INFINITE)
            val c1 = rn.beginRecording()
            try {
                nodeForMeasure.drawContent(c1, 0f, 0f)
            } finally {
                rn.endRecording()
            }
            val shapesBeforeMeasureFlip = nodeForMeasure.shapeCount
            nodeForMeasure.setExplicitRtl(true)
            nodeForMeasure.measure(maxWidth = 400, maxHeight = LNode.INFINITE)
            assertTrue(
                nodeForMeasure.shapeCount > shapesBeforeMeasureFlip,
                "measureContent() must re-shape released single-line text when RTL flips",
            )

            // 2. Direct drawContent() after HW release + RTL flip (before measure runs).
            val nodeForDraw = TextNode("123!", style).apply { width = LNode.WRAP }
            nodeForDraw.measure(maxWidth = 400, maxHeight = LNode.INFINITE)
            val c2 = rn.beginRecording()
            try {
                nodeForDraw.drawContent(c2, 0f, 0f)
            } finally {
                rn.endRecording()
            }
            val shapesBeforeDrawFlip = nodeForDraw.shapeCount
            nodeForDraw.setExplicitRtl(true)
            val bmp =
                android.graphics.Bitmap.createBitmap(200, 60, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                nodeForDraw.drawContent(android.graphics.Canvas(bmp), 0f, 0f)
            } finally {
                bmp.recycle()
            }
            assertTrue(
                nodeForDraw.shapeCount > shapesBeforeDrawFlip,
                "drawMeasured() must re-shape released single-line text when RTL flips before measure",
            )
        } finally {
            rn.discardDisplayList()
        }
    }

    @Test
    fun ellipsizedPlainStringDrawsEllipsisAndTabbedStringMeasuresTabStops() {
        val style = crow.ui.node.TextNodeStyle(sizePx = 28f, color = 0xFF1A1A1A.toInt())
        // 1. Ellipsized plain LTR String must NOT take drawStaticPlainLtr (must render ellipsis).
        val ellipNode =
            TextNode(
                    "This plain ASCII paragraph is long enough to overflow two lines and show a trailing ellipsis.",
                    style,
                )
                .apply {
                    width = LNode.WRAP
                    setMaxLines(2)
                    setOverflow(TextNode.OVERFLOW_ELLIPSIS)
                }
        ellipNode.measure(maxWidth = 220, maxHeight = LNode.INFINITE)
        val ellipLayout = checkNotNull(ellipNode.currentLayout)
        assertTrue(ellipLayout.getEllipsisCount(1) > 0, "line 1 must be ellipsized")
        val w = 240
        val h = ellipNode.measuredHeight + 20
        val bmpActual =
            android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val bmpRef =
            android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            ellipNode.drawContent(android.graphics.Canvas(bmpActual), 0f, 0f)
            ellipLayout.paint.color = style.color
            ellipLayout.draw(android.graphics.Canvas(bmpRef))
            val pActual = IntArray(w * h)
            val pRef = IntArray(w * h)
            bmpActual.getPixels(pActual, 0, w, 0, 0, w, h)
            bmpRef.getPixels(pRef, 0, w, 0, 0, w, h)
            assertTrue(
                pActual.contentEquals(pRef),
                "ellipsized plain LTR String must fall back to Layout.draw and render ellipsis",
            )
        } finally {
            bmpActual.recycle()
            bmpRef.recycle()
        }

        // 2. Wrapped plain String with tabs must NOT take plainForMeasure (must honor tab stops).
        val tabText = "A\t\t\tB\nX"
        val tabNode = TextNode(tabText, style).apply { width = LNode.WRAP }
        tabNode.measure(maxWidth = 400, maxHeight = LNode.INFINITE)
        val tabLayout = checkNotNull(tabNode.currentLayout)
        var expectedTabW = 0
        for (line in 0 until tabLayout.lineCount) {
            expectedTabW =
                maxOf(expectedTabW, kotlin.math.ceil(tabLayout.getLineWidth(line)).toInt())
        }
        assertEquals(
            kotlin.math.min(expectedTabW, 400),
            tabNode.measuredWidth,
            "tab-containing String must fall back from plainForMeasure to StaticLayout.getLineWidth",
        )
    }
}
