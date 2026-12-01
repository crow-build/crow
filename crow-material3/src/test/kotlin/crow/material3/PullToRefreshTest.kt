package crow.material3

import android.os.SystemClock
import android.view.MotionEvent
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Column
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.test.headless
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless tests for [PullToRefreshBox], [PullToRefreshState], and
 * [PullToRefreshDefaults.Indicator]: threshold triggering, below-threshold cancellation, upward
 * retraction, refreshing state lifecycle, fling hand-off, layer-phase updates, and compatibility
 * with both [VerticalScroll] and [LazyColumn].
 */
@RunWith(RobolectricTestRunner::class)
class PullToRefreshTest {
    @Test
    fun indicatorOffsetAndScaleFollowMaterialCurve() {
        val threshold = 80f
        val size = 40f

        // Hidden at rest.
        assertEquals(-size, indicatorOffsetPx(0f, threshold, size), 1e-4f)
        assertEquals(-size, indicatorOffsetPx(-0.5f, threshold, size), 1e-4f)
        assertEquals(0f, indicatorScale(0f, isRefreshing = false), 1e-4f)

        // Halfway to threshold: top edge enters container.
        assertEquals(0f, indicatorOffsetPx(0.5f, threshold, size), 1e-4f)
        assertEquals(0.6f, indicatorScale(0.5f, isRefreshing = false), 1e-4f)

        // At threshold: resting refresh position.
        assertEquals(threshold - size, indicatorOffsetPx(1f, threshold, size), 1e-4f)
        assertEquals(1f, indicatorScale(1f, isRefreshing = false), 1e-4f)
        assertEquals(1f, indicatorScale(1f, isRefreshing = true), 1e-4f)

        // Over-pull applies elastic resistance and saturates at 2 * threshold - size.
        val atDouble = indicatorOffsetPx(2f, threshold, size)
        assertEquals(threshold + threshold * 0.75f - size, atDouble, 1e-4f)
        val atTriple = indicatorOffsetPx(3f, threshold, size)
        val atTen = indicatorOffsetPx(10f, threshold, size)
        assertEquals(2f * threshold - size, atTriple, 1e-4f)
        assertEquals(atTriple, atTen, 1e-4f)
    }

    @Test
    fun dragPastThresholdTriggersRefreshHoldsAtThresholdAndSpringsBackWhenDone() {
        var refreshing by signal(false)
        var refreshCount = 0
        val state = PullToRefreshState()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                MaterialTheme {
                    PullToRefreshBox(
                        isRefreshing = refreshing,
                        onRefresh = {
                            refreshCount++
                            refreshing = true
                        },
                        modifier = Modifier.fillMaxSize(),
                        state = state,
                    ) {
                        VerticalScroll(Modifier.fillMaxSize()) {
                            Column(Modifier.fillMaxWidth()) {
                                repeat(20) { i ->
                                    Box(Modifier.fillMaxWidth().height(60.dp).padding(12.dp)) {
                                        Text("Row $i")
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(0f, state.distanceFraction, 1e-3f)
                assertEquals(0, refreshCount)

                // Drag down 220 dp (> 160 dp needed for 80 dp threshold at 0.5x multiplier).
                app.drag(fromXDp = 180f, fromYDp = 100f, toXDp = 180f, toYDp = 320f)
                assertEquals(1, refreshCount, "Pulling past threshold must invoke onRefresh once")
                assertTrue(refreshing)

                // Step frames so the settle spring lands at 1f (indeterminate spinner keeps
                // ticking, so use frames()).
                app.frames(45)
                assertEquals(1f, state.distanceFraction, 0.02f)

                // Indeterminate progress indicator is mounted while refreshing (role=progress
                // without range=).
                val refreshingDump = app.dump()
                assertTrue(
                    "role=progress" in refreshingDump,
                    "Expected progress role while refreshing:\n$refreshingDump",
                )
                assertFalse(
                    "range=" in refreshingDump,
                    "Indeterminate spinner should not expose a determinate range:\n$refreshingDump",
                )

                // End refresh: indicator springs back to 0f and settles completely (no active
                // loop).
                refreshing = false
                app.settle()
                assertEquals(0f, state.distanceFraction, 1e-3f)
                assertFalse(state.isAnimating)
            }
    }

    @Test
    fun dragBelowThresholdCancelsAndSpringsBackWithoutCallingOnRefresh() {
        var refreshing by signal(false)
        var refreshCount = 0
        val state = PullToRefreshState()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                MaterialTheme {
                    PullToRefreshBox(
                        isRefreshing = refreshing,
                        onRefresh = {
                            refreshCount++
                            refreshing = true
                        },
                        modifier = Modifier.fillMaxSize(),
                        state = state,
                    ) {
                        VerticalScroll(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxWidth().height(1200.dp))
                        }
                    }
                }
            }
            .use { app ->
                app.settle()

                // Start a pull below threshold (~100 dp drag -> ~50 dp effective < 80 dp
                // threshold).
                val t0 = SystemClock.uptimeMillis()
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 180f, 100f, 0)
                )
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0 + 16, MotionEvent.ACTION_MOVE, 180f, 130f, 0)
                )
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0 + 32, MotionEvent.ACTION_MOVE, 180f, 200f, 0)
                )
                app.frame(dtMillis = 0L)

                val midFraction = state.distanceFraction
                assertTrue(
                    midFraction in 0.25f..0.9f,
                    "Expected partial distanceFraction mid-drag, got $midFraction",
                )
                assertFalse(
                    app.host.isLayoutRequested,
                    "Pulling must update only the layer/draw phase, never request layout",
                )

                // Release: below threshold -> no refresh, springs back to 0f.
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0 + 250, MotionEvent.ACTION_MOVE, 180f, 200f, 0)
                )
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0 + 266, MotionEvent.ACTION_UP, 180f, 200f, 0)
                )
                app.frame(dtMillis = 0L)

                assertEquals(0, refreshCount, "Releasing below threshold must not call onRefresh")
                assertTrue(state.isAnimating || state.distanceFraction == 0f)
                app.settle()
                assertEquals(0f, state.distanceFraction, 1e-3f)
            }
    }

    @Test
    fun draggingBackUpRetractsIndicatorBeforeScrollingChildList() {
        var refreshCount = 0
        val state = PullToRefreshState()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                MaterialTheme {
                    PullToRefreshBox(
                        isRefreshing = false,
                        onRefresh = { refreshCount++ },
                        modifier = Modifier.fillMaxSize(),
                        state = state,
                    ) {
                        VerticalScroll(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxWidth().height(1200.dp))
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }

                // Pull down past touch slop (to 140f), then pull 100 px (to 240f), then retract 100
                // px back to 140f.
                val t0 = SystemClock.uptimeMillis()
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 180f, 100f, 0)
                )
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0 + 16, MotionEvent.ACTION_MOVE, 180f, 140f, 0)
                )
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0 + 32, MotionEvent.ACTION_MOVE, 180f, 240f, 0)
                )
                app.frame(dtMillis = 0L)
                assertTrue(
                    state.distanceFraction > 0.5f,
                    "Indicator should be pulled out before retracting",
                )

                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0 + 48, MotionEvent.ACTION_MOVE, 180f, 180f, 0)
                )
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0 + 64, MotionEvent.ACTION_MOVE, 180f, 140f, 0)
                )
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0 + 280, MotionEvent.ACTION_MOVE, 180f, 140f, 0)
                )
                app.host.dispatchTouchEvent(
                    MotionEvent.obtain(t0, t0 + 296, MotionEvent.ACTION_UP, 180f, 140f, 0)
                )
                app.settle()

                assertEquals(0, scroll.scrollY, "Upward retraction must not scroll the child list")
                assertEquals(0f, state.distanceFraction, 1e-3f)
                assertEquals(0, refreshCount)
            }
    }

    @Test
    fun worksOverLazyColumnAndDoesNotTriggerWhileScrolledDown() {
        var refreshing by signal(false)
        var refreshCount = 0
        val state = PullToRefreshState()
        val items = List(50) { "Item $it" }

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                MaterialTheme {
                    PullToRefreshBox(
                        isRefreshing = refreshing,
                        onRefresh = {
                            refreshCount++
                            refreshing = true
                        },
                        modifier = Modifier.fillMaxSize(),
                        state = state,
                    ) {
                        LazyColumn(
                            items = items,
                            modifier = Modifier.fillMaxSize(),
                        ) { label ->
                            Box(Modifier.fillMaxWidth().height(56.dp).padding(12.dp)) {
                                Text(label)
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()

                // Scroll down first so the LazyColumn is away from the top.
                app.drag(fromXDp = 180f, fromYDp = 450f, toXDp = 180f, toYDp = 150f)
                app.settle()

                // Drag down 120 dp: consumed by LazyColumn scrolling back up, not pull-to-refresh.
                app.drag(fromXDp = 180f, fromYDp = 150f, toXDp = 180f, toYDp = 270f)
                app.settle()
                assertEquals(
                    0,
                    refreshCount,
                    "Scrolling up inside a LazyColumn must not trigger refresh",
                )
                assertEquals(0f, state.distanceFraction, 1e-3f)

                // Return to the top, then pull past threshold.
                app.drag(fromXDp = 180f, fromYDp = 100f, toXDp = 180f, toYDp = 350f)
                app.settle()
                // Ensure we're at top before the refresh pull.
                if (refreshCount == 0) {
                    app.drag(fromXDp = 180f, fromYDp = 100f, toXDp = 180f, toYDp = 330f)
                }
                assertEquals(
                    1,
                    refreshCount,
                    "Pulling past threshold at top of LazyColumn must trigger refresh",
                )
                assertTrue(refreshing)
                app.frames(45)
                assertEquals(1f, state.distanceFraction, 0.02f)

                refreshing = false
                app.settle()
                assertEquals(0f, state.distanceFraction, 1e-3f)
            }
    }

    @Test
    fun flingHandoffFromScrolledDownDoesNotTriggerRefreshWhileFlingAtTopDoes() {
        var refreshing by signal(false)
        var refreshCount = 0
        val state = PullToRefreshState()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                MaterialTheme {
                    PullToRefreshBox(
                        isRefreshing = refreshing,
                        onRefresh = {
                            refreshCount++
                            refreshing = true
                        },
                        modifier = Modifier.fillMaxSize(),
                        state = state,
                    ) {
                        VerticalScroll(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxWidth().height(1600.dp))
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val scroll = findFirst(app.root) { it.kind == LNode.SCROLL }

                // 1. Scroll down 300 dp, then fling downward to slam back into scrollY == 0.
                app.drag(fromXDp = 180f, fromYDp = 450f, toXDp = 180f, toYDp = 150f)
                app.settle()
                assertTrue(
                    scroll.scrollY > 200,
                    "Expected scrolled-down child, got ${scroll.scrollY}",
                )

                app.fling(fromXDp = 180f, fromYDp = 150f, toXDp = 180f, toYDp = 300f)
                app.settle()
                assertEquals(0, scroll.scrollY, "Downward fling should carry child back to top")
                assertEquals(
                    0,
                    refreshCount,
                    "A fling hitting the top must not trigger pull-to-refresh",
                )
                assertEquals(0f, state.distanceFraction, 1e-3f)

                // 2. From top, short downward fling below threshold -> springs back, no refresh.
                app.fling(fromXDp = 180f, fromYDp = 100f, toXDp = 180f, toYDp = 190f)
                app.settle()
                assertEquals(
                    0,
                    refreshCount,
                    "Short fling below threshold must not trigger refresh",
                )
                assertEquals(0f, state.distanceFraction, 1e-3f)

                // 3. From top, long downward fling past threshold -> triggers refresh and settles
                // at 1f.
                app.fling(fromXDp = 180f, fromYDp = 80f, toXDp = 180f, toYDp = 310f)
                app.frames(45)
                assertEquals(
                    1,
                    refreshCount,
                    "Downward fling past threshold from top must trigger refresh",
                )
                assertTrue(refreshing)
                assertTrue(
                    abs(state.distanceFraction - 1f) < 0.02f,
                    "Expected fraction ~1f, got ${state.distanceFraction}",
                )

                refreshing = false
                app.settle()
                assertEquals(0f, state.distanceFraction, 1e-3f)
            }
    }

    @Test
    fun initialAndProgrammaticRefreshingSyncsIndicatorState() {
        var refreshing by signal(true)
        val state = PullToRefreshState()

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                MaterialTheme {
                    PullToRefreshBox(
                        isRefreshing = refreshing,
                        onRefresh = {},
                        modifier = Modifier.fillMaxSize(),
                        state = state,
                    ) {
                        VerticalScroll(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxWidth().height(800.dp))
                        }
                    }
                }
            }
            .use { app ->
                // Initial refreshing=true snaps immediately to 1f (nothing animates on first
                // frame).
                app.frame(dtMillis = 0L)
                assertEquals(1f, state.distanceFraction, 1e-3f)

                // Programmatic false -> springs to 0f.
                refreshing = false
                app.settle()
                assertEquals(0f, state.distanceFraction, 1e-3f)

                // Programmatic true -> springs to 1f.
                refreshing = true
                app.frames(45)
                assertEquals(1f, state.distanceFraction, 0.02f)

                refreshing = false
                app.settle()
                assertEquals(0f, state.distanceFraction, 1e-3f)
            }
    }

    private fun findFirst(root: LNode, predicate: (LNode) -> Boolean): LNode {
        if (predicate(root)) return root
        for (i in 0 until root.childCount) {
            try {
                return findFirst(root.child(i), predicate)
            } catch (_: NoSuchElementException) {
                // continue
            }
        }
        throw NoSuchElementException("No node matched predicate")
    }
}
