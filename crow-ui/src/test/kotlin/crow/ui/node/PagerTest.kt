package crow.ui.node

import android.view.KeyEvent
import crow.runtime.BackEdge
import crow.runtime.BackEvent
import crow.runtime.TextState
import crow.runtime.onBack
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.HorizontalPager
import crow.ui.HorizontalScroll
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.PagerState
import crow.ui.ScrollState
import crow.ui.Text
import crow.ui.TextField
import crow.ui.VerticalPager
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.focusController
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.semantics
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.width
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PagerTest {

    @Test
    fun horizontalPagerMountsLazilySwipesSnapsAndTracksOffsetFraction() {
        val mountedPages = linkedSetOf<Int>()
        val state = PagerState(initialPage = 0, pageCount = 10)
        var measuredScalePage0 = 1f

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                HorizontalPager(
                    state = state,
                    modifier = Modifier.size(300.dp, 200.dp),
                    beyondViewportPageCount = 1,
                    pageSpacing = 12.dp,
                ) { page ->
                    mountedPages += page
                    onCleanup { mountedPages -= page }
                    Box(
                        Modifier.fillMaxSize().graphicsLayer {
                            val off = state.offsetForPage(page)
                            if (page == 0)
                                measuredScalePage0 = 1f - 0.1f * abs(off).coerceIn(0f, 1f)
                        }
                    ) {
                        Text("Page $page")
                    }
                }
            }
            .use { app ->
                app.settle()
                // Lazy mounting: only page 0 and its 1 beyond-viewport neighbor (page 1) are
                // mounted.
                assertEquals(setOf(0, 1), mountedPages)
                assertEquals(0, state.currentPage)
                assertEquals(0, state.settledPage)
                assertEquals(0f, state.currentPageOffsetFraction, 0.001f)
                assertFalse(state.canScrollBackward)
                assertTrue(state.canScrollForward)
                assertNotNull(app.findOrNull("Page 0"))

                // Programmatic animated scroll to page 3 settles cleanly and disposes old pages.
                state.animateScrollToPage(3)
                app.settle()
                assertEquals(3, state.currentPage)
                assertEquals(3, state.settledPage)
                assertEquals(0f, state.currentPageOffsetFraction, 0.01f)
                assertEquals(setOf(2, 3, 4), mountedPages)
                assertNull(app.findOrNull("Page 0"))
                assertNotNull(app.findOrNull("Page 3"))

                // Swipe left > 50% of viewport width advances from page 3 to page 4.
                app.drag(fromXDp = 260f, fromYDp = 100f, toXDp = 40f, toYDp = 100f, steps = 8)
                app.settle()
                assertEquals(4, state.currentPage)
                assertEquals(4, state.settledPage)
                assertEquals(setOf(3, 4, 5), mountedPages)

                // Small drag (< 50%, slow release) snaps back to page 4.
                app.drag(fromXDp = 200f, fromYDp = 100f, toXDp = 160f, toYDp = 100f, steps = 10)
                app.settle()
                assertEquals(4, state.currentPage)
                assertEquals(4, state.settledPage)

                // Instant jump back to page 0 updates settledPage immediately.
                state.scrollToPage(0)
                app.settle()
                assertEquals(0, state.currentPage)
                assertEquals(0, state.settledPage)
                assertEquals(setOf(0, 1), mountedPages)
                assertEquals(1f, measuredScalePage0, 0.02f)
            }
    }

    @Test
    fun verticalPagerAndDynamicPageCountShrinkClampCleanly() {
        var count by signal(5)
        val state = PagerState(initialPage = 4) { count }
        val mounted = linkedSetOf<Int>()

        headless(widthDp = 240, heightDp = 300, density = 1f) {
                VerticalPager(
                    state = state,
                    modifier = Modifier.size(240.dp, 300.dp),
                    contentPadding = PaddingValues(vertical = 20.dp),
                    beyondViewportPageCount = 0,
                ) { page ->
                    mounted += page
                    onCleanup { mounted -= page }
                    Box(Modifier.fillMaxSize()) {
                        Text("Reel $page")
                    }
                }
            }
            .use { app ->
                app.settle()
                // beyondViewportPageCount = 0 mounts strictly the active page at rest.
                assertEquals(setOf(4), mounted)
                assertEquals(4, state.currentPage)
                assertFalse(state.canScrollForward)
                assertTrue(state.canScrollBackward)

                // Swipe down (positive Y drag) returns to page 3.
                app.drag(fromXDp = 120f, fromYDp = 50f, toXDp = 120f, toYDp = 260f, steps = 8)
                app.settle()
                assertEquals(3, state.currentPage)
                assertEquals(3, state.settledPage)

                // Dynamic pageCount shrink clamps currentPage and settledPage automatically.
                count = 2
                app.settle()
                assertEquals(1, state.currentPage)
                assertEquals(1, state.settledPage)
                assertEquals(setOf(1), mounted)

                // Hardware D-pad UP moves back to page 0.
                val pagerNode = app.root.child(0)
                assertTrue(
                    pagerNode.dispatchKeyEvent(
                        KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)
                    )
                )
                app.settle()
                assertEquals(0, state.currentPage)
                assertEquals(0, state.settledPage)
            }
    }

    @Test
    fun interactiveDragAnimationsCoupleLayerTransformsAndCrossPageInterpolation1To1() {
        val state = PagerState(initialPage = 0, pageCount = 3)
        val palette = listOf(0xFFFF0000.toInt(), 0xFF0000FF.toInt(), 0xFF00FF00.toInt())
        var customSeenOffset = 0f

        fun layerOf(app: HeadlessApp, desc: String): FloatArray {
            var hit: LNode? = null
            app.findAll {
                if (it.contentDescription == desc) hit = it
                false
            }
            return requireNotNull(hit) { "No node with contentDescription='$desc'" }
                .layerProperties()
        }

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                HorizontalPager(
                    state = state,
                    modifier = Modifier.size(300.dp, 200.dp),
                    beyondViewportPageCount = 1,
                ) { page ->
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            Modifier.fillMaxSize()
                                .pagerScale(minScale = 0.80f, minAlpha = 0.50f)
                                .semantics { contentDescription = "scale-$page" }
                        ) {}
                        Box(
                            Modifier.fillMaxSize().pagerParallax(factor = 0.50f).semantics {
                                contentDescription = "parallax-$page"
                            }
                        ) {}
                        Box(
                            Modifier.fillMaxSize()
                                .pagerDepth(minScale = 0.80f, minAlpha = 0.40f)
                                .semantics { contentDescription = "depth-$page" }
                        ) {}
                        Box(
                            Modifier.fillMaxSize().pagerTilt(maxDegrees = 20f).semantics {
                                contentDescription = "tilt-$page"
                            }
                        ) {}
                        Box(
                            Modifier.fillMaxSize().pagerTransition { off ->
                                if (page == 0) customSeenOffset = off
                                alpha = 1f - 0.5f * abs(off).coerceIn(0f, 1f)
                            }
                        ) {}
                    }
                }
            }
            .use { app ->
                app.settle()

                // At rest on page 0: full scale/alpha, zero parallax/tilt, exact page 0 color.
                val s0Rest = layerOf(app, "scale-0")
                assertEquals(1f, s0Rest[0], 0.001f) // alpha
                assertEquals(1f, s0Rest[3], 0.001f) // scaleX
                assertEquals(0f, layerOf(app, "parallax-0")[1], 0.001f)
                assertEquals(0f, layerOf(app, "tilt-0")[5], 0.001f)
                assertEquals(palette[0], state.interpolateColor { palette[it] })
                assertEquals(1f, state.indicatorProgress(0), 0.001f)
                assertEquals(0f, state.indicatorProgress(1), 0.001f)

                // Mid-drag 50% between page 0 and page 1 (scrollPosition = 0.5f):
                state.scrollToPage(0, pageOffsetFraction = 0.5f)
                app.settle()

                // Page 0: pageOffset = +0.5f, pageProgress = 0.5f
                val s0Mid = layerOf(app, "scale-0")
                assertEquals(0.75f, s0Mid[0], 0.01f) // alpha lerp(0.5, 1.0, 0.5)
                assertEquals(0.90f, s0Mid[3], 0.01f) // scaleX lerp(0.8, 1.0, 0.5)
                assertEquals(75f, layerOf(app, "parallax-0")[1], 1f) // +0.5 * 300 * 0.5
                assertEquals(-10f, layerOf(app, "tilt-0")[5], 0.1f) // -0.5 * 20 deg

                // Depth: outgoing page 0 counter-translates +150px and recedes to 0.90 scale / 0.70
                // alpha;
                // incoming page 1 stays full scale/alpha with 0 counter-translation on top.
                val d0Mid = layerOf(app, "depth-0")
                assertEquals(0.70f, d0Mid[0], 0.01f)
                assertEquals(150f, d0Mid[1], 1f)
                assertEquals(0.90f, d0Mid[3], 0.01f)
                val d1Mid = layerOf(app, "depth-1")
                assertEquals(1f, d1Mid[0], 0.01f)
                assertEquals(0f, d1Mid[1], 0.5f)
                assertEquals(1f, d1Mid[3], 0.01f)

                // Custom transition received exact signed offset.
                assertEquals(0.5f, customSeenOffset, 0.01f)

                // Cross-page interpolation at midpoint between Red (0xFFFF0000) and Blue
                // (0xFF0000FF):
                val midColor = state.interpolateColor { palette[it] }
                val r = (midColor ushr 16) and 0xFF
                val g = (midColor ushr 8) and 0xFF
                val b = midColor and 0xFF
                assertTrue(r in 126..129, "expected ~128 red channel, got $r")
                assertEquals(0, g)
                assertTrue(b in 126..129, "expected ~128 blue channel, got $b")

                val pair = state.betweenPages { from, to, t -> Triple(from, to, t) }
                assertEquals(0, pair.first)
                assertEquals(1, pair.second)
                assertEquals(0.5f, pair.third, 0.01f)
                assertEquals(0.5f, state.indicatorProgress(0), 0.01f)
                assertEquals(0.5f, state.indicatorProgress(1), 0.01f)
            }
    }

    @Test
    fun innerHorizontalScrollerScrollsFirstAndHandsOverToPagerAtEdge() {
        val pagerState = PagerState(initialPage = 1, pageCount = 3)
        val innerScroll = ScrollState()

        headless(widthDp = 300, heightDp = 240, density = 1f) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.size(300.dp, 240.dp),
                ) { page ->
                    if (page == 1) {
                        Box(Modifier.fillMaxSize()) {
                            HorizontalScroll(
                                modifier = Modifier.fillMaxWidth().height(120.dp),
                                state = innerScroll,
                            ) {
                                Box(Modifier.width(600.dp).height(120.dp)) {
                                    Text("Wide code block")
                                }
                            }
                        }
                    } else {
                        Box(Modifier.fillMaxSize()) {
                            Text("Page $page")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(1, pagerState.currentPage)
                assertEquals(0, innerScroll.value)
                assertEquals(300, innerScroll.maxValue)

                // 1. Dragging RIGHT while inner scroller is already at its leading edge (0) hands
                // straight to pager -> page 0.
                app.drag(fromXDp = 40f, fromYDp = 60f, toXDp = 260f, toYDp = 60f, steps = 10)
                app.settle()
                assertEquals(
                    0,
                    pagerState.currentPage,
                    "At inner left edge, dragging right must hand over to pager",
                )
                assertEquals(0, innerScroll.value)

                // Return to page 1.
                pagerState.scrollToPage(1)
                app.settle()
                assertEquals(1, pagerState.currentPage)

                // 2. Dragging LEFT by 120dp (< inner maxValue 300) scrolls inner scroller ONLY;
                // pager stays on page 1.
                app.drag(fromXDp = 240f, fromYDp = 60f, toXDp = 100f, toYDp = 60f, steps = 10)
                app.settle()
                assertTrue(
                    innerScroll.value > 50,
                    "Inner horizontal scroller must consume scroll first; got ${innerScroll.value}",
                )
                assertEquals(
                    1,
                    pagerState.currentPage,
                    "Pager must stay on page 1 while inner scroller has room",
                )

                // 3. Scroll inner scroller to its trailing edge, then drag LEFT further -> hands
                // over to pager -> page 2.
                innerScroll.scrollTo(innerScroll.maxValue)
                app.settle()
                assertEquals(300, innerScroll.value)
                app.drag(fromXDp = 260f, fromYDp = 60f, toXDp = 40f, toYDp = 60f, steps = 10)
                app.settle()
                assertEquals(
                    2,
                    pagerState.currentPage,
                    "At inner right edge, dragging left must hand over to pager",
                )
            }
    }

    @Test
    fun verticalListScrollingNeverPagesHorizontalPager() {
        val pagerState = PagerState(initialPage = 1, pageCount = 3)
        val rows = (0 until 30).map { "Row $it" }

        headless(widthDp = 300, heightDp = 300, density = 1f) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.size(300.dp, 300.dp),
                ) { page ->
                    if (page == 1) {
                        LazyColumn(items = rows, key = { it }, modifier = Modifier.fillMaxSize()) {
                            row ->
                            Box(Modifier.fillMaxWidth().height(50.dp)) {
                                Text(row)
                            }
                        }
                    } else {
                        Box(Modifier.fillMaxSize()) { Text("Page $page") }
                    }
                }
            }
            .use { app ->
                app.settle()
                // Mostly vertical drag with slight horizontal drift must scroll vertically and
                // never move pager.
                app.drag(fromXDp = 150f, fromYDp = 240f, toXDp = 170f, toYDp = 40f, steps = 10)
                app.settle()
                assertEquals(1, pagerState.currentPage)
                assertEquals(1f, pagerState.scrollPosition, 0.001f)
            }
    }

    @Test
    fun predictiveBackPreviewScrubsCancelsAndCommitsPagerAndFocusControllerClearsFocus() {
        val pagerState = PagerState(initialPage = 1, pageCount = 3)
        val input = TextState("draft")
        var focusedField = false

        headless(widthDp = 300, heightDp = 300, density = 1f) {
                val focus = focusController()
                onBack(
                    enabled = { pagerState.currentPage != 1 },
                    preview = { pagerState.backPreview(targetPage = 1) },
                ) {
                    pagerState.animateScrollToPage(1)
                }
                renderEffect({ pagerState.currentPage != 1 }) { leaving, _ ->
                    if (leaving) focus.clearFocus()
                }
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    if (page == 1) {
                        Box(Modifier.fillMaxSize()) {
                            TextField(
                                state = input,
                                modifier = Modifier.fillMaxWidth().height(48.dp),
                            )
                        }
                    } else {
                        Box(Modifier.fillMaxSize()) { Text("Page $page") }
                    }
                }
            }
            .use { app ->
                app.settle()
                // On page 1, back is NOT consumed (system default applies).
                assertFalse(app.back(), "On home page 1, pager back handler must be disabled")

                // Focus TextField on page 1, then navigate to page 0 -> focus clears automatically.
                val fieldBounds = app.findAll { it is TextFieldNode }.single()
                app.tap(fieldBounds.centerX, fieldBounds.centerY)
                app.settle()
                focusedField = app.host.focus.focused is TextFieldNode
                assertTrue(focusedField, "TextField should be focused after tapping")

                pagerState.animateScrollToPage(0)
                app.settle()
                assertEquals(0, pagerState.currentPage)
                assertNull(
                    app.host.focus.focused,
                    "Leaving page 1 must clear TextField focus / hide keyboard",
                )

                // Predictive back from page 0 -> scrubs toward page 1, then cancels back to page 0.
                val back = checkNotNull(app.host.backDispatcher)
                assertTrue(back.startGesture(BackEvent(progress = 0f, edge = BackEdge.Start)))
                back.gestureProgress(BackEvent(progress = 0.4f, edge = BackEdge.Start))
                app.frame(16L)
                assertEquals(0.4f, pagerState.scrollPosition, 0.02f)
                back.cancelGesture()
                app.settle()
                assertEquals(0, pagerState.currentPage)
                assertEquals(0, pagerState.settledPage)

                // Predictive back from page 0 -> scrubs 50%, then commits to page 1.
                assertTrue(back.startGesture(BackEvent(progress = 0f, edge = BackEdge.Start)))
                back.gestureProgress(BackEvent(progress = 0.5f, edge = BackEdge.Start))
                app.frame(16L)
                assertEquals(0.5f, pagerState.scrollPosition, 0.02f)
                assertTrue(back.commitGesture())
                app.settle()
                assertEquals(1, pagerState.currentPage)
                assertEquals(1, pagerState.settledPage)

                // Plain back from page 2 -> animates back to page 1.
                pagerState.scrollToPage(2)
                app.settle()
                assertTrue(app.back())
                app.settle()
                assertEquals(1, pagerState.currentPage)
                assertEquals(1, pagerState.settledPage)
            }
    }

    @Test
    fun draggingPastTheFirstOrLastPageRevealsNothingBeyond() {
        val state = PagerState(initialPage = 0, pageCount = 3)
        var lowest = 0f
        var highest = 0f
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                renderEffect({ state.scrollPosition }) { position, _ ->
                    lowest = minOf(lowest, position)
                    highest = maxOf(highest, position)
                }
                HorizontalPager(state = state, modifier = Modifier.fillMaxSize()) { page ->
                    Text("Page $page")
                }
            }
            .use { app ->
                app.settle()
                app.drag(40f, 100f, 260f, 100f) // pull right on the first page
                app.settle()
                assertEquals(0f, lowest, "the first page must not move right")
                state.scrollToPage(2)
                app.settle()
                app.drag(260f, 100f, 40f, 100f) // pull left on the last page
                app.settle()
                assertEquals(2f, highest, "the last page must not move left")
            }
    }

    @Test
    fun tapsReachTheVisiblePageNotAMountedNeighbourAtTheSamePlace() {
        val state = PagerState(initialPage = 0, pageCount = 3)
        val taps = mutableListOf<Int>()
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                HorizontalPager(state = state, modifier = Modifier.fillMaxSize()) { page ->
                    // Every page has a button in the same spot; neighbours are mounted but slid
                    // aside.
                    Box(Modifier.size(80.dp).clickable { taps += page })
                }
            }
            .use { app ->
                app.settle()
                app.tap(40f, 40f)
                state.scrollToPage(1)
                app.settle()
                app.tap(40f, 40f)
                assertEquals(listOf(0, 1), taps)
            }
    }

    @Test
    fun onlyTheCurrentPageIsInTheAccessibilityTree() {
        val state = PagerState(initialPage = 1, pageCount = 3)
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                HorizontalPager(state = state, modifier = Modifier.fillMaxSize()) { page ->
                    Text("Page $page")
                }
            }
            .use { app ->
                app.settle()
                assertEquals(
                    listOf("Page 1"),
                    a11yTexts(app),
                    "mounted neighbours must not reach a screen reader",
                )
                state.scrollToPage(2)
                app.settle()
                assertEquals(listOf("Page 2"), a11yTexts(app))
            }
    }

    @Test
    fun userScrollEnabledUpdatesTouchDraggingReactively() {
        val state = PagerState(initialPage = 0, pageCount = 3)
        val allowScroll = signal(false)

        headless(widthDp = 300, heightDp = 300, density = 1f) {
                HorizontalPager(
                    state = state,
                    modifier = Modifier.fillMaxSize(),
                    userScrollEnabled = allowScroll.value,
                ) { page ->
                    Box(Modifier.fillMaxSize()) { Text("Page $page") }
                }
            }
            .use { app ->
                app.settle()
                // Initially disabled: dragging must not turn the page.
                app.drag(fromXDp = 260f, fromYDp = 150f, toXDp = 40f, toYDp = 150f, steps = 10)
                app.settle()
                assertEquals(0, state.currentPage)

                // Flip signal to true at runtime: dragging now turns to page 1.
                allowScroll.value = true
                app.settle()
                app.drag(fromXDp = 260f, fromYDp = 150f, toXDp = 40f, toYDp = 150f, steps = 10)
                app.settle()
                assertEquals(1, state.currentPage)

                // Flip signal back to false: dragging is blocked again.
                allowScroll.value = false
                app.settle()
                app.drag(fromXDp = 260f, fromYDp = 150f, toXDp = 40f, toYDp = 150f, steps = 10)
                app.settle()
                assertEquals(1, state.currentPage)
            }
    }

    @Test
    @OptIn(crow.signals.SignalInspection::class)
    fun horizontalAndVerticalPagersDeactivateOffScreenNeighborPagesAndReactivateOnScroll() {
        fun verifyPager(vertical: Boolean) {
            val state = PagerState(initialPage = 0, pageCount = 3)
            val pageOwners = HashMap<Int, crow.signals.Owner>()
            val backHits = ArrayList<Int>()
            val targetSignal = signal(0f)
            val pageAnims = HashMap<Int, crow.signals.Read<Float>>()

            headless(widthDp = 300, heightDp = 300, density = 1f) {
                    val content: @crow.runtime.Ui crow.ui.PagerPageScope.(Int) -> Unit = { page ->
                        pageOwners[page] = crow.signals.currentOwner()!!
                        onBack { backHits += page }
                        pageAnims[page] =
                            crow.motion.animateFloat(crow.motion.Spring.Calm) { targetSignal.value }
                        Box(Modifier.fillMaxSize()) { Text("Page $page") }
                    }
                    if (vertical) {
                        VerticalPager(
                            state = state,
                            beyondViewportPageCount = 1,
                            modifier = Modifier.fillMaxSize(),
                            pageContent = content,
                        )
                    } else {
                        HorizontalPager(
                            state = state,
                            beyondViewportPageCount = 1,
                            modifier = Modifier.fillMaxSize(),
                            pageContent = content,
                        )
                    }
                }
                .use { app ->
                    app.settle()
                    // Page 0 and neighbor page 1 are mounted; only page 0 is active.
                    assertEquals(setOf(0, 1), pageOwners.keys)
                    assertTrue(pageOwners[0]!!.isActive, "Visible page 0 must be active")
                    assertFalse(
                        pageOwners[1]!!.isActive,
                        "Off-screen neighbor page 1 must be inactive",
                    )

                    // Back press must go to visible page 0, NOT off-screen neighbor page 1
                    // (even though page 1 mounted after page 0).
                    assertTrue(app.back())
                    assertEquals(listOf(0), backHits)

                    // Changing animateFloat target: page 0 animates smoothly, off-screen page 1
                    // snaps directly without running a spring.
                    targetSignal.value = 100f
                    app.frame(dtMillis = 16L)
                    assertTrue(
                        pageAnims[0]!!.peek() < 99f,
                        "Active page 0 should animate smoothly",
                    )
                    assertEquals(
                        100f,
                        pageAnims[1]!!.peek(),
                        "Inactive neighbor page 1 should snap directly",
                    )
                    app.settle()

                    // Scroll to page 1: page 1 activates, page 0 deactivates, new neighbor page 2
                    // starts inactive.
                    state.animateScrollToPage(1)
                    app.frame(dtMillis = 16L)
                    assertTrue(
                        pageOwners[1]!!.isActive,
                        "Target page 1 must activate as soon as scrolling toward it",
                    )
                    app.settle()

                    assertFalse(pageOwners[0]!!.isActive, "Off-screen page 0 must now be inactive")
                    assertTrue(pageOwners[1]!!.isActive, "Visible page 1 must be active")
                    assertFalse(
                        pageOwners[2]!!.isActive,
                        "Newly mounted off-screen neighbor page 2 must start inactive",
                    )

                    assertTrue(app.back())
                    assertEquals(listOf(0, 1), backHits)
                }

            assertEquals(0, crow.signals.subscriberCount(targetSignal))
            for ((page, owner) in pageOwners) {
                assertEquals(
                    0,
                    crow.signals.subscriberCount(owner.active),
                    "Page $page leaked owner.active subscribers",
                )
            }
        }

        verifyPager(vertical = false)
        verifyPager(vertical = true)
    }

    private fun a11yTexts(app: HeadlessApp): List<String> {
        val provider = checkNotNull(app.host.accessibilityNodeProvider)
        val getChildId =
            android.view.accessibility.AccessibilityNodeInfo::class
                .java
                .getMethod("getChildId", Int::class.javaPrimitiveType)
        val out = ArrayList<String>()
        fun walk(virtualId: Int) {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return
            info.text?.toString()?.let { out += it }
            for (i in 0 until info.childCount) {
                val childId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (childId != android.view.accessibility.AccessibilityNodeProvider.HOST_VIEW_ID)
                    walk(childId)
            }
        }
        walk(android.view.accessibility.AccessibilityNodeProvider.HOST_VIEW_ID)
        return out
    }
}
