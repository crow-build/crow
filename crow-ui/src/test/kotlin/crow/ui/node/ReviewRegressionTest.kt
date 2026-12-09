package crow.ui.node

import android.content.Context
import android.graphics.Paint
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import crow.motion.CrowMotionSpi
import crow.motion.FrameClock
import crow.motion.Motion
import crow.motion.MotionSpi
import crow.motion.Spring
import crow.runtime.For
import crow.runtime.TextState
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Brush
import crow.ui.FocusRequester
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.TextField
import crow.ui.UiEnv
import crow.ui.applyBrushToPaint
import crow.ui.clearAndSetSemantics
import crow.ui.clickable
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.focusRequester
import crow.ui.fuseAspectRatio
import crow.ui.graphicsLayer
import crow.ui.rangeSemantics
import crow.ui.semantics
import crow.ui.setContent
import crow.ui.size
import crow.ui.test.headless
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class ReviewRegressionTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Reactivity.scheduler = Scheduler.Manual
        NodeAnimations.reset()
        Motion.clock = null
        Motion.timeScale = 1f
    }

    @After
    fun tearDown() {
        NodeAnimations.reset()
        Motion.clock = null
        Motion.timeScale = 1f
    }

    @Test
    fun nodeAnimationsWithoutClockSnapToExactTarget() {
        val node = LNode(LNode.BOX)
        node.width = 40
        node.height = 40
        node.measure(100, 100)
        node.place()
        // Mark drawn once so animateBackground enters NodeAnimator rather than first-frame snap.
        val bitmap =
            android.graphics.Bitmap.createBitmap(40, 40, android.graphics.Bitmap.Config.ARGB_8888)
        node.draw(android.graphics.Canvas(bitmap), 0f, 0f)
        bitmap.recycle()

        val target = 0xFF112233.toInt()
        node.animateBackground(target, Spring.Default)
        assertEquals(
            target,
            node.background,
            "Without a FrameClock, NodeAnimations must snap straight to target",
        )
        assertEquals(0xFF00FF00.toInt(), Oklab.mix(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 1.5f))
    }

    @OptIn(CrowMotionSpi::class)
    @Test
    fun nodeAnimationsReportOnlyMotionsThatChangeTarget() {
        val frames = ArrayList<(Long) -> Unit>()
        Motion.clock = FrameClock { frames += it }
        val node = LNode(LNode.BOX)
        node.width = 40
        node.height = 40
        node.measure(100, 100)
        node.place()
        val bitmap =
            android.graphics.Bitmap.createBitmap(40, 40, android.graphics.Bitmap.Config.ARGB_8888)
        node.draw(android.graphics.Canvas(bitmap), 0f, 0f)
        bitmap.recycle()

        val events = ArrayList<String>()
        val stop = MotionSpi.observe { _, running, retarget ->
            events += if (!running) "stop" else if (retarget) "retarget" else "start"
        }
        try {
            node.animateLayer(1f, 1f, 30f, 0f, Spring.Default, Spring.Default)
            assertEquals(listOf("start"), events)
            // A style binding re-firing with the same targets (every layout) is not a new motion.
            node.animateLayer(1f, 1f, 30f, 0f, Spring.Default, Spring.Default)
            assertEquals(listOf("start"), events)
            // A new target retargets the running spring.
            node.animateLayer(1f, 1f, 10f, 0f, Spring.Default, Spring.Default)
            assertEquals(listOf("start", "retarget"), events)

            var t = 0L
            while (frames.isNotEmpty() && t < 5_000_000_000L) {
                val pending = frames.toList()
                frames.clear()
                t += 16_666_667L
                pending.forEach { it(t) }
            }
            assertEquals(listOf("start", "retarget", "stop"), events)
            // At rest on its target, the same targets start nothing and request no frame.
            node.animateLayer(1f, 1f, 10f, 0f, Spring.Default, Spring.Default)
            assertEquals(listOf("start", "retarget", "stop"), events)
            assertTrue(frames.isEmpty())
        } finally {
            stop()
        }
    }

    @Test
    fun inputConnectionHandlesNegativeAndOverflowLengths() {
        val host = CrowView(context)
        val state = TextState("hello")
        state.setSelection(2, 3)
        val field =
            TextFieldNode(TextNodeStyle(16f, 0xFF000000.toInt())).apply { this.state = state }
        val ic = CrowInputConnection(host, field, state)

        assertEquals("", ic.getTextBeforeCursor(-1, 0))
        assertEquals("", ic.getTextAfterCursor(-5, 0))
        assertEquals("he", ic.getTextBeforeCursor(Int.MAX_VALUE, 0))
        assertEquals("lo", ic.getTextAfterCursor(Int.MAX_VALUE, 0))
    }

    @Test
    fun longPressOnEmptyTextFieldDoesNotCrash() {
        val state = TextState("")
        val app =
            headless(widthDp = 200, heightDp = 100, density = 1f) {
                TextField(state, modifier = Modifier.size(200.dp, 48.dp))
            }
        try {
            val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 50f, 20f, 0)
            app.host.dispatchTouchEvent(down)
            down.recycle()
            ShadowLooper.idleMainLooper(1_000L, TimeUnit.MILLISECONDS)
            val up = MotionEvent.obtain(0L, 1_000L, MotionEvent.ACTION_UP, 50f, 20f, 0)
            app.host.dispatchTouchEvent(up)
            up.recycle()
            assertEquals(0, state.selection.start)
        } finally {
            app.close()
        }
    }

    @Test
    fun clearAndSetSemanticsClearsRoleRangeAndLongClick() {
        val host = CrowView(context)
        val owner = host.setContent {
            Box(
                Modifier.size(40.dp)
                    .rangeSemantics(0f, 1f) { 0.5f }
                    .semantics {
                        role = LNode.ROLE_BUTTON
                        onLongClick("Hold") {}
                    }
                    .clearAndSetSemantics {
                        contentDescription = "Plain"
                    }
            )
        }
        try {
            flush()
            val box = host.root!!.child(0)
            assertEquals("Plain", box.contentDescription)
            assertEquals(LNode.ROLE_NONE, box.role)
            assertNull(box.onLongClick)
            assertNull(box.longClickLabel)
            assertNull(box.rangeInfo)
            assertEquals(LNode.NOT_CHECKABLE, box.checked)
            assertFalse(box.selected)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun rowSpacingIgnoresRegionAnchorsFromIfAndFor() {
        var showSecond by signal(false)
        val items = signal(listOf("a", "b"))
        val app =
            headless(widthDp = 300, heightDp = 100, density = 1f) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.size(20.dp))
                    if (showSecond) {
                        Box(Modifier.size(20.dp))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    For(items.value, key = { it }) { _ ->
                        Box(Modifier.size(20.dp))
                    }
                }
            }
        try {
            val ifRow = app.root.child(0)
            val forRow = app.root.child(1)
            // Only 1 visible child in ifRow -> width must be 20 (zero phantom gap for the region
            // anchor).
            assertEquals(20, ifRow.measuredWidth)
            // 2 visible items with 10px spacing -> 20 + 10 + 20 = 50 (not inflated by For's
            // start/end anchors).
            assertEquals(50, forRow.measuredWidth)

            showSecond = true
            app.frame()
            // 2 visible children + 10px gap -> 50 (no trailing gap for the anchor).
            assertEquals(50, ifRow.measuredWidth)
        } finally {
            app.close()
        }
    }

    @Test
    fun shaderCacheReusesEqualGradientsAndStaysBounded() {
        val node = LNode(LNode.BOX)
        val paint = Paint()
        val g1 = Brush.verticalGradient(listOf(0xFF111111.toInt(), 0xFF222222.toInt()))
        val g2 = Brush.verticalGradient(listOf(0xFF111111.toInt(), 0xFF222222.toInt()))
        applyBrushToPaint(node, paint, g1, 100f, 100f, hardwareAccelerated = false)
        val firstShader = paint.shader
        assertNotNull(firstShader)
        applyBrushToPaint(node, paint, g2, 100f, 100f, hardwareAccelerated = false)
        assertSame(
            firstShader,
            paint.shader,
            "Equal gradient brush instances should reuse the cached Shader",
        )

        // Eviction keeps cache bounded under dynamic gradient churn.
        for (i in 0 until 20) {
            val brush = Brush.verticalGradient(listOf(0xFF000000.toInt() + i, 0xFFFFFFFF.toInt()))
            applyBrushToPaint(node, paint, brush, 100f, 100f, hardwareAccelerated = false)
        }
        assertNull(
            node.obtainShaderCache().cachedShader(g1),
            "Old gradients should be evicted past cache cap",
        )
    }

    @Test
    fun textNodeSlotBorderDoesNotCollideWithSlotColor() {
        val initialTextColor = 0xFF112233.toInt()
        val borderColor = 0xFF445566.toInt()
        val updatedTextColor = 0xFF778899.toInt()
        val node = TextNode("hello", TextNodeStyle(16f, initialTextColor))

        node.applyInt(LNode.SLOT_BORDER, borderColor)
        assertEquals(borderColor, node.borderColor)
        assertEquals(initialTextColor, node.color)

        node.applyInt(TextNode.SLOT_COLOR, updatedTextColor)
        assertEquals(updatedTextColor, node.color)
        assertEquals(borderColor, node.borderColor)
    }

    @Test
    fun focusRequesterClearsNodeReferenceOnUnmount() {
        var mounted by signal(true)
        val requester = FocusRequester()
        val host = CrowView(context)
        val owner = host.setContent {
            if (mounted) {
                Box(Modifier.size(40.dp).focusRequester(requester))
            }
        }
        try {
            flush()
            assertNotNull(requester.node)

            mounted = false
            flush()
            assertNull(requester.node, "FocusRequester must release its detached node on unmount")
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun fuseAspectRatioRejectsNonPositiveAndNonFiniteRatios() {
        val node = LNode(LNode.BOX)
        val env = UiEnv(context.resources.displayMetrics, context)
        for (bad in
            floatArrayOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val threw =
                try {
                    fuseAspectRatio(node, env, bad, false)
                    false
                } catch (_: IllegalArgumentException) {
                    true
                }
            assertTrue(threw, "fuseAspectRatio must reject invalid ratio $bad")
        }
    }

    @Test
    fun drawBehindAndClickHandlersResolveOwnerContexts() {
        val localTag = crow.signals.contextOf("default")
        val drawnTags = ArrayList<String>()
        val clickedTags = ArrayList<String>()

        headless(widthDp = 200, heightDp = 100, density = 1f) {
                localTag("scoped") {
                    Box(
                        Modifier.size(80.dp)
                            .drawBehind { drawnTags += localTag.current }
                            .clickable { clickedTags += localTag.current }
                    )
                }
            }
            .use { app ->
                app.frame()
                assertTrue(
                    drawnTags.isNotEmpty() && drawnTags.all { it == "scoped" },
                    "drawBehind must resolve owner context: $drawnTags",
                )
                app.tap(40f, 40f)
                assertEquals(listOf("scoped"), clickedTags)
            }
    }

    @Test
    fun overlayTiersEnforceStrictZOrderAndBackPrecedence() {
        var openToast by signal(false)
        var openDialog by signal(false)
        var openBalloon by signal(false)
        var openTour by signal(false)
        val backLog = ArrayList<String>()

        headless(widthDp = 300, heightDp = 300, density = 1f) {
                Box(Modifier.size(300.dp))
                crow.ui.Overlay(
                    open = openToast,
                    onDismissRequest = {
                        backLog += "toast"
                        openToast = false
                    },
                    properties =
                        crow.ui.OverlayProperties(
                            modal = false,
                            dismissOnBack = true,
                            dismissOnOutsideTap = false,
                            consumeOutsideTaps = false,
                            tier = crow.ui.OverlayTier.ToastOrSnackbar,
                            paneTitle = "toast",
                        ),
                ) {
                    Box(Modifier.size(20.dp))
                }

                crow.ui.Overlay(
                    open = openDialog,
                    onDismissRequest = {
                        backLog += "dialog"
                        openDialog = false
                    },
                    properties =
                        crow.ui.OverlayProperties(
                            modal = true,
                            dismissOnBack = true,
                            tier = crow.ui.OverlayTier.SheetOrDialog,
                            paneTitle = "dialog",
                        ),
                ) {
                    Box(Modifier.size(20.dp))
                }

                crow.ui.Overlay(
                    open = openBalloon,
                    onDismissRequest = {
                        backLog += "balloon"
                        openBalloon = false
                    },
                    properties =
                        crow.ui.OverlayProperties(
                            modal = false,
                            dismissOnBack = true,
                            consumeOutsideTaps = false,
                            tier = crow.ui.OverlayTier.BalloonOrTooltip,
                            paneTitle = "balloon",
                        ),
                ) {
                    Box(Modifier.size(20.dp))
                }

                crow.ui.Overlay(
                    open = openTour,
                    onDismissRequest = {
                        backLog += "tour"
                        openTour = false
                    },
                    properties =
                        crow.ui.OverlayProperties(
                            modal = false,
                            dismissOnBack = true,
                            consumeOutsideTaps = false,
                            tier = crow.ui.OverlayTier.SpotlightOrTour,
                            paneTitle = "tour",
                        ),
                ) {
                    Box(Modifier.size(20.dp))
                }
            }
            .use { app ->
                // Open in scrambled order: Toast first, then Dialog, then Balloon, then Tour.
                openToast = true
                app.frame()
                openDialog = true
                app.frame()
                openBalloon = true
                app.frame()
                openTour = true
                app.frame()

                // Overlay layer children must be strictly ordered by OverlayTier.
                val overlayLayer = app.root.child(app.root.childCount - 1)
                val titles =
                    (0 until overlayLayer.childCount).map {
                        (overlayLayer.child(it) as OverlayEntryNode).paneTitle
                    }
                assertEquals(listOf("dialog", "tour", "balloon", "toast"), titles)

                // Back must unwind from highest tier to lowest tier regardless of open order.
                repeat(4) {
                    app.back()
                    app.settle()
                }
                assertEquals(listOf("toast", "balloon", "tour", "dialog"), backLog)
            }
    }

    @Test
    fun graphicsLayerAppliesTransformOriginToNodePivot() {
        var pivotX by signal(0f)
        var pivotY by signal(1f)
        val host = CrowView(context)
        val owner = host.setContent {
            Box(
                Modifier.size(80.dp).graphicsLayer {
                    scale = 0.8f
                    transformOriginX = pivotX
                    transformOriginY = pivotY
                }
            )
        }
        try {
            flush()
            val box = host.root!!.child(0)
            assertEquals(0f, box.layerPivotX)
            assertEquals(1f, box.layerPivotY)

            pivotX = 0.25f
            pivotY = 0.75f
            flush()
            assertEquals(0.25f, box.layerPivotX)
            assertEquals(0.75f, box.layerPivotY)
        } finally {
            owner.dispose()
        }
    }
}
