package crow.ui

import android.util.DisplayMetrics
import androidx.test.core.app.ApplicationProvider
import crow.motion.FrameClock
import crow.motion.Motion
import crow.runtime.BackDispatcher
import crow.runtime.BackEdge
import crow.runtime.BackEvent
import crow.runtime.BackStack
import crow.runtime.DisplayCorners
import crow.runtime.LocalBack
import crow.runtime.LocalNavTransition
import crow.runtime.NavHost
import crow.runtime.ScreenChange
import crow.runtime.invokeUi
import crow.runtime.navDepth
import crow.signals.Read
import crow.signals.flush
import crow.signals.root
import crow.ui.node.CrowView
import crow.ui.node.LNode
import crow.ui.node.dragHandlerFor
import crow.ui.node.layerCameraDistance
import crow.ui.node.layerCornerTopLeft
import crow.ui.node.layerEdgeShadowAlpha
import crow.ui.node.layerPivotX
import crow.ui.node.layerRotationY
import crow.ui.node.layerScrimAlpha
import crow.ui.node.layerTranslationX
import crow.ui.node.layerTranslationY
import crow.ui.node.layerZIndex
import crow.ui.node.measure
import crow.ui.node.nestedScrollConnections
import crow.ui.node.place
import crow.ui.test.headless
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SpatialTransitionsTest {

    private class ManualClock : FrameClock {
        var nowNanos: Long = 1_000_000_000L
        private val pending = ArrayList<(Long) -> Unit>()

        override fun requestFrame(onFrame: (Long) -> Unit) {
            pending += onFrame
        }

        fun step(ms: Long = 16L) {
            nowNanos += ms * 1_000_000L
            val batch = pending.toList()
            pending.clear()
            for (cb in batch) cb(nowNanos)
            flush()
        }

        fun settle(maxFrames: Int = 240): Int {
            var count = 0
            while (pending.isNotEmpty() && count < maxFrames) {
                step(16L)
                count++
            }
            return count
        }
    }

    private var previousClock: FrameClock? = null
    private lateinit var clock: ManualClock

    @Before
    fun setUp() {
        previousClock = Motion.clock
        clock = ManualClock()
        Motion.clock = clock
        Motion.timeScale = 1f
    }

    @After
    fun tearDown() {
        Motion.clock = previousClock
    }

    private fun testEnv(widthPx: Int = 400, heightPx: Int = 800, density: Float = 2f): UiEnv {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dm =
            DisplayMetrics().apply {
                this.density = density
                this.widthPixels = widthPx
                this.heightPixels = heightPx
            }
        return UiEnv(dm, ctx).also {
            it.host = CrowView(ctx)
            it.updateWindowSize(widthPx, heightPx)
        }
    }

    private fun makeRegion(env: UiEnv, rtl: Boolean = false): Pair<NodeRegion, LNode> {
        val parent = LNode(LNode.BOX).apply { isRtl = rtl }
        val scope = UiNodeScope(parent, env, null, null, 0)
        val region = scope.openRegion() as NodeRegion
        val node =
            LNode(LNode.BOX).apply {
                width = env.widthPx
                height = env.heightPx
            }
        attach(region.scope as UiNodeScope, node)
        parent.measure(env.widthPx, env.heightPx)
        parent.place()
        return region to node
    }

    private fun assertApprox(expected: Float, actual: Float, eps: Float = 0.02f, msg: String = "") {
        assertTrue(
            abs(expected - actual) <= eps,
            "$msg: expected=$expected actual=$actual (eps=$eps)",
        )
    }

    // --- SettlePolicy velocity projection -------------------------------------------------------

    @Test
    fun spatialPosesCanRequestACompositingLayerAndReleaseItOnTheNextSample() {
        val (region, node) = makeRegion(testEnv())
        val transition = spatialTransition { p ->
            if (p.depth < -0.25f) compositingStrategy = CompositingStrategy.Offscreen
        }
        transition.seekDepth(region, 0f, false, BackEvent(0.5f))
        assertTrue(node.extOrNull?.layerOffscreen == true)
        transition.seekDepth(region, 0f, false, BackEvent(0.1f))
        assertFalse(node.extOrNull?.layerOffscreen == true)
        transition.reset(region)
    }

    @Test
    fun roundedStackedCardsReleaseTheirBufferWhenSettled() {
        val (region, node) = makeRegion(testEnv())
        val transition = StackedCardsTransition()
        transition.seekDepth(region, 1f, false, BackEvent(0.5f))
        assertTrue(node.extOrNull?.layerOffscreen == true)
        transition.animateDepth(region, 0f, 1f, false) {}
        clock.settle()
        assertFalse(node.extOrNull?.layerOffscreen == true)
        transition.reset(region)
    }

    @Test
    fun eachSeekAppliesOnePoseEvenWhenOnlyTouchGeometryChanges() {
        val (region, _) = makeRegion(testEnv())
        val samples = mutableListOf<Float?>()
        val transition =
            spatialTransition(visibleDepth = 3) { p -> samples += p.gestureEvent?.touchY }
        for (y in listOf(120f, 150f, 160f)) {
            transition.seekDepth(region, 0f, false, BackEvent(0.5f, touchY = y))
            flush()
            assertEquals(listOf<Float?>(y), samples)
            samples.clear()
        }
        transition.reset(region)
    }

    @Test
    fun retainedRegionUpdatesDirectionOnEnterCoverAndReveal() {
        val (region, _) = makeRegion(testEnv())
        val directions = mutableListOf<Boolean>()
        val transition = spatialTransition(visibleDepth = 3) { p -> directions += p.appearing }
        fun move(from: Float, to: Float, appearing: Boolean) {
            directions.clear()
            transition.animateDepth(region, to, from, false) {}
            clock.settle()
            assertEquals(listOf(appearing), directions.distinct())
        }
        move(-1f, 0f, true)
        move(0f, 1f, false)
        move(1f, 0f, true)
        transition.reset(region)
    }

    @Test
    fun containerSeekPublishesBothDepthsOnceIncludingLateReveal() {
        val env = testEnv()
        val (above, _) = makeRegion(env)
        val (below, _) = makeRegion(env)
        val top = mutableListOf<Float>()
        val bottom = mutableListOf<Float>()
        val transition = ContainerTransformNavTransition()
        transition.bindDepth(above) { top += it }
        transition.bindDepth(below) { bottom += it }
        for (p in listOf(0.25f, 0.5f, 0.75f)) {
            transition.seek(above, ScreenChange.Exit, false, BackEvent(p))
            transition.seek(below, ScreenChange.Reveal, false, BackEvent(p))
            assertEquals(listOf(1f - p), bottom)
            flush()
            assertEquals(listOf(-p), top)
            assertEquals(listOf(1f - p), bottom)
            top.clear()
            bottom.clear()
        }
        transition.reset(above)
    }

    @Test
    fun settlePolicyProjectsVelocityAndHonorsFlickThresholds() {
        val policy =
            SettlePolicy(
                distanceThreshold = 0.38f,
                velocityThresholdDpPerSec = 450f,
                projectionSeconds = 0.12f,
            )
        // Brisk forward flick at just 12% distance commits (500 dp/s > 450 dp/s).
        assertTrue(
            policy.shouldCommit(
                progress = 0.12f,
                velocityPxPerSec = 1000f,
                spanPx = 400f,
                density = 2f,
            )
        )
        // Dragged to 70% then briskly flicked back cancels (-500 dp/s < -450 dp/s).
        assertFalse(
            policy.shouldCommit(
                progress = 0.70f,
                velocityPxPerSec = -1000f,
                spanPx = 400f,
                density = 2f,
            )
        )
        // Slow release past 38% commits; below 38% cancels.
        assertTrue(
            policy.shouldCommit(
                progress = 0.40f,
                velocityPxPerSec = 0f,
                spanPx = 400f,
                density = 2f,
            )
        )
        assertFalse(
            policy.shouldCommit(
                progress = 0.30f,
                velocityPxPerSec = 0f,
                spanPx = 400f,
                density = 2f,
            )
        )
        // Moderate velocity projects 0.28 + (500 / 400) * 0.12 = 0.43 >= 0.38 -> commits!
        assertTrue(
            policy.shouldCommit(
                progress = 0.28f,
                velocityPxPerSec = 500f,
                spanPx = 400f,
                density = 2f,
            )
        )
    }

    // --- CupertinoSlideTransition (BackStackParallax perfected) ---------------------------------

    @Test
    fun transitionsRoundTheirPagesByWhatTheWindowReports() {
        for (transition in
            listOf(CupertinoSlideTransition(), StackedCardsTransition(cardCornerDp = 0f))) {
            val stack = BackStack("list")
            headless(widthDp = 360, heightDp = 640, density = 1f) {
                    LocalNavTransition(transition) {
                        NavHost(stack) { Box(Modifier.fillMaxSize()) {} }
                    }
                }
                .use { app ->
                    app.settle()
                    app.appHost.setDisplayCorners(DisplayCorners.uniform(48f))
                    stack.push("detail")
                    app.settle()
                    val back = checkNotNull(app.host.backDispatcher)
                    assertTrue(back.startGesture(BackEvent(0f, edge = BackEdge.Start)))
                    back.gestureProgress(BackEvent(0.3f, edge = BackEdge.Start))
                    app.settle()
                    fun largest(n: LNode): Float =
                        maxOf(
                            n.layerCornerTopLeft,
                            n.children?.maxOfOrNull { largest(it) } ?: 0f,
                        )
                    val root = checkNotNull(app.host.root)
                    assertTrue(largest(root) > 10f, "${transition.visibleDepth} deep: square pages")
                    back.cancelGesture()
                }
        }
    }

    @Test
    fun aSlidingPageHasTheDisplaysCornersOnlyWhileItMoves() {
        val transition = CupertinoSlideTransition(displayCorners = { DisplayCorners.uniform(32f) })
        val env = testEnv(widthPx = 400, density = 2f)
        val (top, topNode) = makeRegion(env)
        val (behind, behindNode) = makeRegion(env)
        fun seek(progress: Float) {
            val event = BackEvent(progress, edge = BackEdge.Start)
            transition.seek(top, ScreenChange.Exit, modal = false, event = event)
            transition.seek(behind, ScreenChange.Reveal, modal = false, event = event)
        }
        seek(0.5f)
        assertApprox(32f, topNode.layerCornerTopLeft, msg = "the page that moves")
        assertApprox(0f, behindNode.layerCornerTopLeft, msg = "the one behind fills the display")
        seek(0f)
        assertApprox(0f, topNode.layerCornerTopLeft, msg = "nothing to clip at rest")
    }

    @Test
    fun cupertinoSlideUsesScrimAndLeadingEdgeShadowWithoutAlphaWashAndMirrorsRtl() {
        val env = testEnv(widthPx = 400, density = 2f)
        val transition =
            CupertinoSlideTransition(parallax = 0.30f, coveredScrim = 0.18f, edgeShadow = 0.18f)

        // LTR check
        val (enterRegion, enterNode) = makeRegion(env, rtl = false)
        val (coverRegion, coverNode) = makeRegion(env, rtl = false)
        transition.animate(coverRegion, ScreenChange.Cover, modal = false) {}
        transition.animate(enterRegion, ScreenChange.Enter, modal = false) {}

        // Mid-swipe check via seek
        transition.seek(
            enterRegion,
            ScreenChange.Exit,
            modal = false,
            event = BackEvent(0.5f, edge = BackEdge.Start),
        )
        transition.seek(
            coverRegion,
            ScreenChange.Reveal,
            modal = false,
            event = BackEvent(0.5f, edge = BackEdge.Start),
        )
        assertApprox(1f, enterNode.layerProperties()[0], msg = "Cupertino top stays fully opaque")
        assertApprox(200f, enterNode.layerTranslationX, msg = "Cupertino top at 50% width")
        assertTrue(
            enterNode.layerEdgeShadowAlpha > 0.10f,
            "Cupertino top casts leading-edge shadow",
        )
        assertApprox(
            1f,
            coverNode.layerProperties()[0],
            msg = "Cupertino covered NEVER lowers alpha",
        )
        assertApprox(
            -60f,
            coverNode.layerTranslationX,
            msg = "Cupertino covered parallax -15% at mid-swipe",
        )
        assertApprox(
            0.09f,
            coverNode.layerScrimAlpha,
            msg = "Cupertino covered uses black scrim at 50%",
        )

        // RTL flips slide & parallax direction!
        val (rtlTop, rtlTopNode) = makeRegion(env, rtl = true)
        val (rtlBehind, rtlBehindNode) = makeRegion(env, rtl = true)
        transition.seek(
            rtlTop,
            ScreenChange.Exit,
            modal = false,
            event = BackEvent(0.5f, edge = BackEdge.Start),
        )
        transition.seek(
            rtlBehind,
            ScreenChange.Reveal,
            modal = false,
            event = BackEvent(0.5f, edge = BackEdge.Start),
        )
        assertApprox(-200f, rtlTopNode.layerTranslationX, msg = "RTL top slides negative X")
        assertApprox(60f, rtlBehindNode.layerTranslationX, msg = "RTL covered parallax positive X")
    }

    // --- StackedCardsTransition (BackStack3D perfected) -----------------------------------------

    @Test
    fun stackedCardsPositionsThreeDepthLayersAndSeeksAllInLockstep() {
        val env = testEnv(widthPx = 400, heightPx = 800, density = 2f)
        val transition =
            StackedCardsTransition(
                visibleDepth = 3,
                cardCornerDp = 16f,
                stepOffsetDp = 16f,
                stepScale = 0.055f,
            )
        val stack = BackStack("A")
        val back = BackDispatcher()
        val container = LNode(LNode.BOX)
        val nodesByRoute = HashMap<String, LNode>()
        val depthsByRoute = HashMap<String, Read<Float>>()

        root {
            LocalBack(back) {
                invokeUi(
                    {
                        NavHost(stack, keepAlive = 3, transition = transition) { route ->
                            depthsByRoute[route] = navDepth()
                            Box(Modifier.fillMaxSize()) {}
                        }
                    },
                    UiNodeScope(container, env, null, null, 0),
                )
            }
        }
        flush()
        stack.push("B")
        flush()
        clock.settle()
        stack.push("C")
        flush()
        clock.settle()

        // Collect each screen's Box node (non-anchor children in order A, B, C).
        val screenNodes = container.children!!.filter { !it.isAnchor }
        assertEquals(3, screenNodes.size)
        nodesByRoute["A"] = screenNodes[0]
        nodesByRoute["B"] = screenNodes[1]
        nodesByRoute["C"] = screenNodes[2]

        // At rest with 3 cards: C at depth 0 (scale=1.0, ty=64px), B at depth 1 (scale=0.945,
        // ty=32px), A at depth 2 (scale=0.89, ty=0px).
        assertApprox(1.0f, nodesByRoute["C"]!!.layerProperties()[3], msg = "Top card scale")
        assertApprox(64f, nodesByRoute["C"]!!.layerTranslationY, msg = "Top card offset")
        assertApprox(0.945f, nodesByRoute["B"]!!.layerProperties()[3], msg = "Depth-1 card scale")
        assertApprox(
            32f,
            nodesByRoute["B"]!!.layerTranslationY,
            msg = "Depth-1 card peeks 16dp higher",
        )
        assertApprox(0.89f, nodesByRoute["A"]!!.layerProperties()[3], msg = "Depth-2 card scale")
        assertApprox(
            0f,
            nodesByRoute["A"]!!.layerTranslationY,
            msg = "Depth-2 card peeks 32dp higher",
        )
        assertTrue(nodesByRoute["C"]!!.layerZIndex > nodesByRoute["B"]!!.layerZIndex)
        assertTrue(nodesByRoute["B"]!!.layerZIndex > nodesByRoute["A"]!!.layerZIndex)
        assertTrue(
            nodesByRoute["B"]!!.layerScrimAlpha > 0f &&
                nodesByRoute["A"]!!.layerScrimAlpha > nodesByRoute["B"]!!.layerScrimAlpha
        )

        // Interactive drag-down preview (progress = 0.5): top card drops by 50% height while B & A
        // rise smoothly!
        assertTrue(back.startGesture())
        flush()
        back.gestureProgress(BackEvent(progress = 0.5f, edge = BackEdge.Top, velocityY = 1200f))
        assertApprox(-0.5f, depthsByRoute["C"]!!.value)
        assertApprox(0.5f, depthsByRoute["B"]!!.value)
        assertApprox(1.5f, depthsByRoute["A"]!!.value)
        assertApprox(
            64f + 400f,
            nodesByRoute["C"]!!.layerTranslationY,
            eps = 1f,
            msg = "Top card dragged halfway down",
        )
        assertApprox(
            48f,
            nodesByRoute["B"]!!.layerTranslationY,
            eps = 1f,
            msg = "Depth-1 card rose halfway to top",
        )

        // Commit pops C and settles B to top (depth 0) and A to depth 1.
        back.commitGesture()
        flush()
        clock.settle()
        assertEquals(2, stack.entries.size)
        assertApprox(0f, depthsByRoute["B"]!!.value)
        assertApprox(1f, depthsByRoute["A"]!!.value)
    }

    // --- MaterialPredictiveTransition (BackEvent edge/touchY + DisplayCorners) ------------------

    @Test
    fun materialPredictiveTracksEdgeTouchYAndHardwareDisplayCorners() {
        val env = testEnv(widthPx = 400, heightPx = 800, density = 2f)
        val bezel = DisplayCorners.uniform(32f)
        val base =
            MaterialPredictiveTransition(
                minScale = 0.90f,
                cornerRadiusDp = 28f,
                coveredScrim = 0.25f,
            )
        // Use explicit corners provider via spatialTransition wrapper / test transition directly
        val transition =
            spatialTransition(
                visibleDepth = 1,
                displayCorners = { bezel },
            ) { p ->
                // Verify bezel reaches TransitionPose cleanly
                setCornerRadii(p.displayCorners)
            }
        val (r0, n0) = makeRegion(env)
        transition.seek(r0, ScreenChange.Exit, modal = false, event = BackEvent(0.5f))
        assertApprox(32f, n0.layerCornerTopLeft, msg = "DisplayCorners forwarded to TransitionPose")

        // Full MaterialPredictiveTransition geometry test with Start vs End edge & touchY
        val (topR, topNode) = makeRegion(env)
        val (belowR, belowNode) = makeRegion(env)
        base.seek(
            topR,
            ScreenChange.Exit,
            modal = false,
            event = BackEvent(progress = 1f, edge = BackEdge.Start, touchY = 600f, startY = 400f),
        )
        base.seek(
            belowR,
            ScreenChange.Reveal,
            modal = false,
            event = BackEvent(progress = 1f, edge = BackEdge.Start, touchY = 600f, startY = 400f),
        )
        assertApprox(
            0.90f,
            topNode.layerProperties()[3],
            msg = "M3 shrinks to 0.90x at full progress",
        )
        assertTrue(topNode.layerTranslationX > 0f, "Start-edge swipe shifts screen right")
        assertTrue(topNode.layerTranslationY > 0f, "Downward thumb delta shifts screen down")
        assertApprox(56f, topNode.layerCornerTopLeft, msg = "M3 rounds corners to 28dp (56px @ 2x)")
        assertApprox(0f, belowNode.layerScrimAlpha, msg = "Underlying scrim clears at progress=1")

        // Swiping from End edge shifts screen left (negative X)
        base.seek(
            topR,
            ScreenChange.Exit,
            modal = false,
            event = BackEvent(progress = 0.5f, edge = BackEdge.End, touchY = 300f, startY = 400f),
        )
        assertTrue(topNode.layerTranslationX < 0f, "End-edge swipe shifts screen left")
        assertTrue(topNode.layerTranslationY < 0f, "Upward thumb delta shifts screen up")
    }

    // --- Cube3D & DepthZoom ---------------------------------------------------------------------

    @Test
    fun cube3DAndDepthZoomApplyExpectedPerspectiveAndScale() {
        val env = testEnv(widthPx = 400, heightPx = 800, density = 2f)
        val cube = Cube3DTransition(cameraDistance = 12f, faceScrim = 0.35f)
        val (topR, topNode) = makeRegion(env)
        val (belowR, belowNode) = makeRegion(env)
        cube.seek(topR, ScreenChange.Exit, modal = false, event = BackEvent(0.5f))
        cube.seek(belowR, ScreenChange.Reveal, modal = false, event = BackEvent(0.5f))
        assertApprox(45f, topNode.layerRotationY, msg = "Cube top rotates +45 deg at 50%")
        assertApprox(-45f, belowNode.layerRotationY, msg = "Cube behind rotates -45 deg at 50%")
        assertApprox(12f, topNode.layerCameraDistance, msg = "Cube camera distance")
        assertApprox(0f, topNode.layerPivotX, msg = "Cube top hinged on start edge")
        assertApprox(1f, belowNode.layerPivotX, msg = "Cube behind hinged on end edge")

        val zoom = DepthZoomTransition(visibleDepth = 2, enterScale = 0.86f, coveredScale = 1.08f)
        val (zTop, zTopNode) = makeRegion(env)
        val (zBelow, zBelowNode) = makeRegion(env)
        zoom.seekDepth(zTop, baseDepth = 0f, modal = false, event = BackEvent(0.5f))
        zoom.seekDepth(zBelow, baseDepth = 1f, modal = false, event = BackEvent(0.5f))
        assertApprox(0.93f, zTopNode.layerProperties()[3], msg = "DepthZoom top midpoint scale")
        assertApprox(
            1.04f,
            zBelowNode.layerProperties()[3],
            msg = "DepthZoom behind midpoint scale",
        )
    }

    // --- CardDeck component (Appyx CardsVisualisation perfected) --------------------------------

    @Test
    fun cardDeckSwipesAdvancesAndUndoesWithSpring() {
        val env = testEnv(widthPx = 400, heightPx = 600, density = 2f)
        val swiped = ArrayList<Pair<String, SwipeDirection>>()
        val deck =
            DeckState(listOf("One", "Two", "Three", "Four")) { item, dir -> swiped += item to dir }
        val container = LNode(LNode.BOX)

        root {
            invokeUi(
                {
                    CardDeck(deck, Modifier.fillMaxSize(), visibleDepth = 3) { item ->
                        Box(Modifier.fillMaxSize()) { Text(item) }
                    }
                },
                UiNodeScope(container, env, null, null, 0),
            )
        }
        flush()
        assertEquals("One", deck.topItem)
        assertEquals(4, deck.remainingCount)
        assertFalse(deck.canUndo)

        // Programmatic swipe right advances to Two and records callback.
        assertTrue(deck.swipe(SwipeDirection.Right))
        clock.settle()
        assertEquals("Two", deck.topItem)
        assertEquals(3, deck.remainingCount)
        assertEquals(listOf("One" to SwipeDirection.Right), swiped)
        assertTrue(deck.canUndo)

        // Undo springs "One" smoothly back onto top!
        assertTrue(deck.undo())
        clock.settle()
        assertEquals("One", deck.topItem)
        assertEquals(4, deck.remainingCount)
        assertFalse(deck.canUndo)
    }

    // --- Interactive Navigation Gesture + Nested Scroll Cooperation -----------------------------

    @Test
    fun interactiveNavGestureHonorsEdgeZoneAndVelocitySettle() {
        val env = testEnv(widthPx = 400, heightPx = 800, density = 2f)
        val back = BackDispatcher()
        val stack = BackStack("A")
        stack.push("B")
        val transition = CupertinoSlideTransition()
        val container = LNode(LNode.BOX)

        root {
            LocalBack(back) {
                invokeUi(
                    {
                        Box(Modifier.fillMaxSize().interactiveNavGesture(transition, back)) {
                            NavHost(stack, keepAlive = 2, transition = transition) { _ ->
                                Box(Modifier.fillMaxSize()) {}
                            }
                        }
                    },
                    UiNodeScope(container, env, null, null, 0),
                )
            }
        }
        container.measure(400, 800)
        container.place()
        flush()

        val gestureBox = container.children!!.first()
        val drag = gestureBox.dragHandlerFor(horizontal = true)
        assertTrue(drag != null, "CupertinoSlideTransition registers a horizontal drag handler")

        // Mid-screen touch (x=200 > 28dp=56px) must be rejected by Edge zone.
        drag.onDragStarted?.invoke(Offset(200f, 400f))
        assertEquals(0f, drag.onDelta(80f))
        drag.onDragStopped?.invoke(1500f)
        assertEquals(2, stack.entries.size)

        // Start-edge touch (x=12 <= 56px) drags 20% and releases slowly -> cancels back to B.
        drag.onDragStarted?.invoke(Offset(12f, 400f))
        assertEquals(80f, drag.onDelta(80f))
        drag.onDragStopped?.invoke(0f)
        flush()
        clock.settle()
        assertEquals(2, stack.entries.size)
        assertEquals("B", stack.top.route)

        // Start-edge touch drags only 15% (60px) but flicks briskly (1200px/s = 600dp/s > 450dp/s)
        // -> commits pop!
        drag.onDragStarted?.invoke(Offset(10f, 400f))
        assertEquals(60f, drag.onDelta(60f))
        drag.onDragStopped?.invoke(1200f)
        flush()
        clock.settle()
        assertEquals(1, stack.entries.size)
        assertEquals("A", stack.top.route)
    }

    @Test
    fun interactiveNavGestureCooperationWithNestedScrollBoundary() {
        val env = testEnv(widthPx = 400, heightPx = 800, density = 2f)
        val back = BackDispatcher()
        val stack = BackStack("Root")
        stack.push("SheetCard")
        val transition = StackedCardsTransition(visibleDepth = 3)
        val container = LNode(LNode.BOX)

        root {
            LocalBack(back) {
                invokeUi(
                    {
                        Box(Modifier.fillMaxSize().interactiveNavGesture(transition, back)) {
                            NavHost(stack, keepAlive = 3, transition = transition) { _ ->
                                Box(Modifier.fillMaxSize()) {}
                            }
                        }
                    },
                    UiNodeScope(container, env, null, null, 0),
                )
            }
        }
        container.measure(400, 800)
        container.place()
        flush()

        val gestureBox = container.children!!.first()
        val conn = gestureBox.nestedScrollConnections?.singleOrNull()
        assertTrue(conn != null, "StackedCardsTransition registers nested scroll cooperation")

        // Inner list hits top edge and passes 360px unconsumed downward overscroll -> starts &
        // drives pop preview!
        val consumed1 = conn.onPostScroll(Offset.Zero, Offset(0f, 360f), NestedScrollSource.Drag)
        assertApprox(360f, consumed1.y, msg = "Boundary overscroll consumed into stacked card pull")

        // Dragging back up 60px shrinks the preview via onPreScroll before inner list scrolls!
        val consumedBack = conn.onPreScroll(Offset(0f, -60f), NestedScrollSource.Drag)
        assertApprox(-60f, consumedBack.y, msg = "Reverse drag shrinks preview in onPreScroll")

        // Release fling commits the pop via SettlePolicy!
        val flung = conn.onPreFling(Velocity(0f, 1200f))
        assertApprox(1200f, flung.y)
        flush()
        clock.settle()
        assertEquals(1, stack.entries.size)
        assertEquals("Root", stack.top.route)
    }

    @Test
    fun seekableSharedElementFollowsBackProgressAndLandsCleanly() {
        val host = CrowView(ApplicationProvider.getApplicationContext())
        val back = BackDispatcher()
        val stack = BackStack("Grid")
        val transition = CupertinoSlideTransition()

        host.setContent {
            LocalBack(back) {
                Box(Modifier.fillMaxSize()) {
                    NavHost(stack, keepAlive = 2, transition = transition) { route ->
                        if (route == "Grid") {
                            Box(Modifier.fillMaxSize()) {
                                Box(Modifier.size(80.dp, 80.dp).sharedElement("hero")) {}
                            }
                        } else {
                            Box(Modifier.fillMaxSize()) {
                                Box(Modifier.size(200.dp, 200.dp).sharedElement("hero")) {}
                            }
                        }
                    }
                }
            }
        }
        val wSpec =
            android.view.View.MeasureSpec.makeMeasureSpec(
                400,
                android.view.View.MeasureSpec.EXACTLY,
            )
        val hSpec =
            android.view.View.MeasureSpec.makeMeasureSpec(
                800,
                android.view.View.MeasureSpec.EXACTLY,
            )
        host.measure(wSpec, hSpec)
        host.layout(0, 0, 400, 800)
        flush()

        stack.push("Detail")
        flush()
        host.measure(wSpec, hSpec)
        host.layout(0, 0, 400, 800)
        clock.settle()
        assertEquals(0, host.overlays.size, "Shared element overlay cleans up after push settles")

        // Predictive back scrub attaches seekable shared-element flight overlay!
        assertTrue(back.startGesture())
        flush()
        host.measure(wSpec, hSpec)
        host.layout(0, 0, 400, 800)
        back.gestureProgress(BackEvent(progress = 0.5f, edge = BackEdge.Start))
        assertEquals(
            1,
            host.overlays.size,
            "Seekable shared element overlay active during back scrub",
        )

        // Commit lands cleanly and removes overlay without leaking.
        back.commitGesture()
        flush()
        clock.settle()
        assertEquals(0, host.overlays.size, "Seekable shared element overlay cleaned up on settle")
        assertEquals("Grid", stack.top.route)
    }

    @Test
    fun cupertinoSlideAtRestLeavesZeroEdgeShadowAndZeroZIndex() {
        val env = testEnv(widthPx = 400, heightPx = 800)
        val (region, node) = makeRegion(env)
        val transition = CupertinoSlideTransition()
        var done = false
        transition.animate(region, ScreenChange.Enter, modal = false) { done = true }
        clock.settle()
        assertTrue(done)
        assertApprox(0f, node.layerTranslationX, msg = "Settled top screen at rest")
        assertApprox(0f, node.layerEdgeShadowAlpha, msg = "No lingering edge shadow at rest")
        assertApprox(0f, node.layerZIndex, msg = "No lingering custom zIndex at rest")
    }

    @Test
    fun switchingFromStackedCardsToSlideNavTransitionNeverThrowsAndCleansUpMotion() {
        val host = CrowView(ApplicationProvider.getApplicationContext())
        val stack = BackStack("A")
        val stacked = StackedCardsTransition(visibleDepth = 3)
        val slide = SlideNavTransition()
        val activeTransition = crow.signals.signal<crow.runtime.NavTransition>(stacked)
        val switchable =
            object : crow.runtime.NavTransition {
                override val visibleDepth: Int
                    get() = activeTransition.peek().visibleDepth

                override fun animate(
                    region: crow.runtime.UiRegion,
                    change: crow.runtime.ScreenChange,
                    modal: Boolean,
                    done: () -> Unit,
                ) = activeTransition.peek().animate(region, change, modal, done)

                override fun seek(
                    region: crow.runtime.UiRegion,
                    change: crow.runtime.ScreenChange,
                    modal: Boolean,
                    event: BackEvent,
                ) = activeTransition.peek().seek(region, change, modal, event)

                override fun animateDepth(
                    region: crow.runtime.UiRegion,
                    targetDepth: Float,
                    initialDepth: Float,
                    modal: Boolean,
                    done: () -> Unit,
                ) =
                    activeTransition
                        .peek()
                        .animateDepth(region, targetDepth, initialDepth, modal, done)

                override fun seekDepth(
                    region: crow.runtime.UiRegion,
                    baseDepth: Float,
                    modal: Boolean,
                    event: BackEvent,
                ) = activeTransition.peek().seekDepth(region, baseDepth, modal, event)

                override fun bindDepth(region: crow.runtime.UiRegion, onDepth: (Float) -> Unit) =
                    activeTransition.peek().bindDepth(region, onDepth)

                override fun reset(region: crow.runtime.UiRegion) =
                    activeTransition.peek().reset(region)
            }
        host.setContent {
            Box(Modifier.fillMaxSize()) {
                NavHost(stack, keepAlive = 2, transition = switchable) { route ->
                    Box(Modifier.fillMaxSize()) { Text(route) }
                }
            }
        }
        val wSpec =
            android.view.View.MeasureSpec.makeMeasureSpec(
                400,
                android.view.View.MeasureSpec.EXACTLY,
            )
        val hSpec =
            android.view.View.MeasureSpec.makeMeasureSpec(
                800,
                android.view.View.MeasureSpec.EXACTLY,
            )
        host.measure(wSpec, hSpec)
        host.layout(0, 0, 400, 800)
        flush()

        // Push B under StackedCards (keeps RegionMotion attached to A and B).
        stack.push("B")
        flush()
        clock.settle()

        // Switch transition to SlideNavTransition and push C / pop C — must not throw
        // ClassCastException.
        activeTransition.value = slide
        stack.push("C")
        flush()
        clock.settle()
        stack.pop()
        flush()
        clock.settle()
        assertEquals("B", stack.top.route)
    }
}
