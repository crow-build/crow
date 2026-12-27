package crow.ui.node

import android.os.SystemClock
import android.view.MotionEvent
import crow.motion.FrameClock
import crow.motion.Motion
import crow.motion.Spring
import crow.signals.flush
import crow.signals.untrack
import crow.ui.Box
import crow.ui.BringIntoViewRequester
import crow.ui.HorizontalScroll
import crow.ui.Modifier
import crow.ui.ScrollState
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.bringIntoViewRequester
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.size
import crow.ui.test.headless
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScrollStateTest {
    private val previousClock = Motion.clock
    private val previousTimeScale = Motion.timeScale

    @After
    fun tearDown() {
        Motion.clock = previousClock
        Motion.timeScale = previousTimeScale
    }

    /**
     * The platform lays out before it draws, so a fling moved while drawing shows one refresh late.
     * No draw and no [CrowView.computeScroll] call here: the frame clock alone must move it.
     */
    @Test
    fun aFlingMovesOnTheFrameClockBeforeLayoutAndDraw() {
        val state = ScrollState()
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize(), state = state) {
                    repeat(40) { Box(Modifier.fillMaxWidth().height(50.dp)) }
                }
            }
            .use { app ->
                app.frames(2)
                val harnessClock = Motion.clock
                val due = ArrayList<(Long) -> Unit>()
                Motion.clock = FrameClock { due.add(it) }
                try {
                    app.fling(200f, 340f, 200f, 200f, durationMs = 60L)
                    var last = untrack { state.value }
                    repeat(3) {
                        ShadowLooper.idleMainLooper(16L, TimeUnit.MILLISECONDS)
                        val now = due.toList()
                        due.clear()
                        assertEquals(1, now.size, "one step per frame")
                        now.forEach { it(0L) }
                        val value = untrack { state.value }
                        assertTrue(value > last, "the clock must move the fling: $last -> $value")
                        last = value
                    }
                } finally {
                    Motion.clock = harnessClock
                }
            }
    }

    @Test
    fun valueFollowsDragsAndFlings() {
        val vState = ScrollState()
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize(), state = vState) {
                    repeat(40) { i ->
                        Box(Modifier.fillMaxWidth().height(50.dp)) { Text("Row $i") }
                    }
                }
            }
            .use { app ->
                app.frames(2)
                assertEquals(0, untrack { vState.value })
                assertEquals(1600, untrack { vState.maxValue }) // 40 * 50 - 400

                // Drag down (finger moves up) -> scroll value increases.
                app.drag(200f, 320f, 200f, 120f, steps = 8)
                val afterDrag = untrack { vState.value }
                assertTrue(
                    afterDrag > 100,
                    "Expected scroll value > 100 after drag, got $afterDrag",
                )

                // Fling further down -> scroll value continues increasing over frames.
                app.fling(200f, 340f, 200f, 60f, durationMs = 60L)
                val afterFling = untrack { vState.value }
                assertTrue(
                    afterFling > afterDrag,
                    "Expected fling to increase scroll value ($afterFling > $afterDrag)",
                )
            }
    }

    @Test
    fun horizontalScrollStateTracksDragsAndInitialOffset() {
        val hState = ScrollState(initial = 120)
        headless(widthDp = 300, heightDp = 100, density = 1f) {
                HorizontalScroll(Modifier.fillMaxSize(), state = hState) {
                    repeat(20) { i ->
                        Box(Modifier.size(50.dp, 100.dp)) { Text("Col $i") }
                    }
                }
            }
            .use { app ->
                app.frames(2)
                assertEquals(700, untrack { hState.maxValue }) // 20 * 50 - 300
                assertEquals(
                    120,
                    untrack { hState.value },
                    "Initial offset should apply after first layout",
                )

                hState.scrollTo(350)
                app.frames(1)
                assertEquals(350, untrack { hState.value })

                // Clamped to maxValue.
                hState.scrollTo(9999)
                app.frames(1)
                assertEquals(700, untrack { hState.value })
            }
    }

    @Test
    fun animateScrollToLandsExactlyAndYieldsToTouch() {
        var pendingFrame: ((Long) -> Unit)? = null
        var clockNanos = 1_000_000_000L
        val manualClock = FrameClock { cb -> pendingFrame = cb }
        fun stepFrame(dtMs: Long = 16L) {
            clockNanos += dtMs * 1_000_000L
            val cb = pendingFrame ?: return
            pendingFrame = null
            cb(clockNanos)
        }

        val state = ScrollState()
        var clickedDuringInterrupt = false
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize(), state = state) {
                    repeat(40) { i ->
                        Box(
                            Modifier.fillMaxWidth().height(50.dp).clickable {
                                clickedDuringInterrupt = true
                            }
                        ) {
                            Text("Item $i")
                        }
                    }
                }
            }
            .use { app ->
                app.frames(2)
                Motion.clock = manualClock
                Motion.timeScale = 1f

                // Animate from 0 to 500: should move over multiple frames and land on exactly 500.
                state.animateScrollTo(500, spring = Spring.Default)
                assertTrue(untrack { state.isScrollInProgress })

                stepFrame(16L)
                val mid = untrack { state.value }
                assertTrue(mid in 1..499, "Expected mid-flight value in 1..499, got $mid")

                repeat(120) {
                    if (pendingFrame == null) return@repeat
                    stepFrame(16L)
                }
                assertFalse(untrack { state.isScrollInProgress }, "Spring should have settled")
                assertEquals(
                    500,
                    untrack { state.value },
                    "animateScrollTo must land exactly on target",
                )

                // Start another animation back to 0, then interrupt it mid-flight with a touch.
                state.animateScrollTo(0, spring = Spring.Default)
                assertTrue(untrack { state.isScrollInProgress })
                stepFrame(16L)
                stepFrame(16L)
                val beforeTouch = untrack { state.value }
                assertTrue(
                    beforeTouch in 1..499,
                    "Expected mid-flight return value, got $beforeTouch",
                )

                // Dispatch ACTION_DOWN + ACTION_UP inside the scroll container.
                val now = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 200f, 200f, 0)
                val up = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_UP, 200f, 200f, 0)
                app.host.dispatchTouchEvent(down)
                app.host.dispatchTouchEvent(up)
                down.recycle()
                up.recycle()
                flush()

                assertFalse(
                    untrack { state.isScrollInProgress },
                    "Touch must interrupt animateScrollTo",
                )
                assertFalse(
                    clickedDuringInterrupt,
                    "Interrupting touch must not click a passing item (same as fling)",
                )

                // Further clock ticks must not move the stopped scroll position.
                repeat(10) { stepFrame(16L) }
                assertEquals(beforeTouch, untrack { state.value })
            }
    }

    @Test
    fun readingScrollValueInGraphicsLayerDoesNotRelayout() {
        val state = ScrollState()
        var headerNode: LNode? = null
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    VerticalScroll(Modifier.fillMaxSize(), state = state) {
                        repeat(30) { i ->
                            Box(Modifier.fillMaxWidth().height(50.dp)) { Text("Row $i") }
                        }
                    }
                    Box(
                        Modifier.fillMaxWidth().height(40.dp).graphicsLayer {
                            alpha = (state.value / 100f).coerceIn(0f, 1f)
                        }
                    ) {
                        Text("Fading Header")
                    }
                }
            }
            .use { app ->
                app.frames(2)
                // Find the header box node (second child of root box).
                headerNode = app.root.children?.get(0)?.children?.get(1)
                val header = requireNotNull(headerNode)
                assertEquals(0f, header.layerProperties()[0], 0.001f)

                // Scroll and verify layerAlpha updates without dirtying layout.
                state.scrollTo(50)
                flush()
                assertEquals(0.5f, header.layerProperties()[0], 0.001f)
                assertFalse(
                    app.host.isLayoutRequested,
                    "Layer-phase scroll read must not request layout",
                )
            }
    }

    @Test
    fun bringIntoViewScrollsTwoNestedVerticalContainersJustEnough() {
        val outerState = ScrollState()
        val innerState = ScrollState()
        val requester = BringIntoViewRequester()

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize(), state = outerState) {
                    Box(
                        Modifier.fillMaxWidth().height(400.dp)
                    ) // pushes inner scroll container to y=400
                    VerticalScroll(Modifier.fillMaxWidth().height(200.dp), state = innerState) {
                        Box(
                            Modifier.fillMaxWidth().height(300.dp)
                        ) // pushes target to y=300 inside inner
                        Box(
                            Modifier.fillMaxWidth().height(50.dp).bringIntoViewRequester(requester)
                        ) {
                            Text("Target")
                        }
                        Box(Modifier.fillMaxWidth().height(200.dp))
                    }
                    Box(Modifier.fillMaxWidth().height(200.dp))
                }
            }
            .use { app ->
                app.frames(2)
                assertEquals(0, untrack { outerState.value })
                assertEquals(0, untrack { innerState.value })

                // Target is at [300..350] inside inner (viewport 200) -> inner scrolls to 150.
                // Inner is at [400..600] inside outer (viewport 200), with target now at [150..200]
                // inside inner
                // -> target is at [550..600] inside outer -> outer scrolls to 400.
                requester.bringIntoView()
                flush()
                assertEquals(150, untrack { innerState.value })
                assertEquals(400, untrack { outerState.value })

                // Calling again while already visible is a no-op.
                requester.bringIntoView()
                flush()
                assertEquals(150, untrack { innerState.value })
                assertEquals(400, untrack { outerState.value })
            }
    }

    @Test
    fun bringIntoViewScrollsHorizontalInsideVertical() {
        val vState = ScrollState()
        val hState = ScrollState()
        val requester = BringIntoViewRequester()

        headless(widthDp = 200, heightDp = 200, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize(), state = vState) {
                    Box(Modifier.fillMaxWidth().height(300.dp))
                    HorizontalScroll(Modifier.fillMaxWidth().height(80.dp), state = hState) {
                        Box(Modifier.size(350.dp, 80.dp))
                        Box(Modifier.size(60.dp, 80.dp).bringIntoViewRequester(requester)) {
                            Text("Corner")
                        }
                        Box(Modifier.size(100.dp, 80.dp))
                    }
                }
            }
            .use { app ->
                app.frames(2)
                requester.bringIntoView()
                flush()
                // Horizontal: target [350..410] in 200px viewport -> scrollX = 210.
                // Vertical: target [300..380] in 200px viewport -> scrollY = 180.
                assertEquals(210, untrack { hState.value })
                assertEquals(180, untrack { vState.value })
            }
    }

    @OptIn(crow.signals.SignalInspection::class)
    @Test
    fun unobservedScrollStateCreatesZeroSignalsAndTracksLateSubscribers() {
        var signalsCreated = 0
        val inspector =
            object : crow.signals.SignalInspector {
                override fun onSignalCreated(
                    signal: crow.signals.Read<*>,
                    owner: crow.signals.Owner?,
                ) {
                    signalsCreated++
                }
            }
        lateinit var state: ScrollState
        crow.signals.installSignalInspector(inspector)
        try {
            headless(widthDp = 200, heightDp = 200, density = 1f) {
                    signalsCreated = 0
                    state = ScrollState()
                    VerticalScroll(Modifier.fillMaxSize(), state = state) {
                        Box(Modifier.fillMaxWidth().height(800.dp))
                    }
                }
                .use { app ->
                    app.frames(2)
                    assertEquals(
                        0,
                        signalsCreated,
                        "unobserved ScrollState must create 0 signals at mount",
                    )
                    state.scrollTo(150)
                    app.frames(1)
                    assertEquals(
                        0,
                        signalsCreated,
                        "imperative scrollTo on unobserved ScrollState must still create 0 signals",
                    )
                    // Late reads see the current scroll position and maxValue.
                    assertEquals(150, untrack { state.value })
                    assertEquals(600, untrack { state.maxValue })
                }
        } finally {
            crow.signals.uninstallSignalInspector()
        }

        // Observe isScrollInProgress BEFORE animateScrollTo is ever called, then animate.
        val animState = ScrollState()
        val runningLog = ArrayList<Boolean>()
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                crow.signals.renderEffect({ animState.isScrollInProgress }) { r, _ ->
                    runningLog += r
                }
                VerticalScroll(Modifier.fillMaxSize(), state = animState) {
                    Box(Modifier.fillMaxWidth().height(800.dp))
                }
            }
            .use { app ->
                app.frames(2)
                assertEquals(listOf(false), runningLog)
                animState.animateScrollTo(300)
                app.frames(2)
                assertTrue(true in runningLog, "expected isScrollInProgress=true during animation")
                app.settle()
                assertEquals(false, runningLog.last())
                assertEquals(300, untrack { animState.value })
            }
    }
}
