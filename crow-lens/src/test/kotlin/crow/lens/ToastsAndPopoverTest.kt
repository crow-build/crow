package crow.lens

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.Read
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.BalloonGeometry
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.PopupSide
import crow.ui.Text
import crow.ui.anchor
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.height
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import crow.ui.width
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Deterministic virtual clock for testing [ToasterState] timeouts and touch-pause behavior. */
private class ToastVirtualClock {
    private class Timer(val deadlineMs: Long, val deferred: CompletableDeferred<Unit>)

    var nowMs: Long = 1_000L
        private set

    private val timers = ArrayList<Timer>()

    val activeTimerCount: Int
        get() = timers.size

    fun nowMillis(): Long = nowMs

    suspend fun delay(duration: Duration) {
        val ms = duration.inWholeMilliseconds
        if (ms <= 0L) return
        val deferred = CompletableDeferred<Unit>()
        val timer = Timer(nowMs + ms, deferred)
        timers.add(timer)
        try {
            deferred.await()
        } finally {
            timers.remove(timer)
        }
    }

    fun advanceBy(ms: Long) {
        nowMs += ms
        while (true) {
            val ready =
                timers.filter { it.deadlineMs <= nowMs }.minByOrNull { it.deadlineMs } ?: break
            timers.remove(ready)
            ready.deferred.complete(Unit)
        }
        flush()
    }
}

@RunWith(RobolectricTestRunner::class)
class ToastsAndPopoverTest {

    @Test
    fun stackOrderIsNewestFirstAndCappedAtThree() {
        val clock = ToastVirtualClock()
        val state = ToasterState(nowMillis = clock::nowMillis, delay = clock::delay)

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Toaster(state)
                    }
                }
            }
            .use { app ->
                app.settle()
                state.toast("First", duration = Duration.INFINITE)
                state.toast("Second", duration = Duration.INFINITE)
                state.toast("Third", duration = Duration.INFINITE)
                val fourthId = state.toast("Fourth", duration = Duration.INFINITE)
                app.settle()

                assertEquals(4, state.toasts.size)
                assertEquals(
                    listOf("Fourth", "Third", "Second"),
                    state.visibleToasts.map { it.message },
                )
                assertNotNull(app.findOrNull("Fourth"))
                assertNotNull(app.findOrNull("Third"))
                assertNotNull(app.findOrNull("Second"))
                assertNull(
                    app.findOrNull("First"),
                    "4th toast should be capped out of the visible stack",
                )

                // Dismissing the front toast reveals the 4th toast at the back of the 3-card stack.
                state.dismiss(fourthId)
                app.settle()
                assertEquals(
                    listOf("Third", "Second", "First"),
                    state.visibleToasts.map { it.message },
                )
                assertNotNull(app.findOrNull("First"))
            }
    }

    @Test
    fun promiseToastUpdatesInPlaceForSuccessAndError() {
        val clock = ToastVirtualClock()
        val state = ToasterState(nowMillis = clock::nowMillis, delay = clock::delay)

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Toaster(state)
                    }
                }
            }
            .use { app ->
                app.settle()
                val okJob = CompletableDeferred<String>()
                val okId =
                    state.promise(
                        job = okJob,
                        loading = "Uploading photo…",
                        success = { "Uploaded $it" },
                        error = { "Failed: ${it.message}" },
                        duration = 3_000.milliseconds,
                    )
                // Loading toast renders a live spinning ActivityIndicator, so advance frames
                // instead of settle().
                app.frames(10)

                assertEquals(1, state.toasts.size)
                assertEquals(ToastVariant.Loading, state.toasts.single().variant)
                assertNotNull(app.findOrNull("Uploading photo…"))

                // Loading toasts do not time out while work is still in flight.
                clock.advanceBy(15_000L)
                app.frames(10)
                assertEquals(1, state.toasts.size)

                // Resolve the promise: same toast ID updates in place.
                okJob.complete("IMG_0042.jpg")
                flush()
                app.settle()
                assertEquals(1, state.toasts.size)
                assertEquals(okId, state.toasts.single().id)
                assertEquals(ToastVariant.Success, state.toasts.single().variant)
                assertNotNull(app.findOrNull("Uploaded IMG_0042.jpg"))
                assertNull(app.findOrNull("Uploading photo…"))

                // Now auto-dismisses after the configured duration.
                clock.advanceBy(3_000L)
                app.settle()
                assertTrue(state.toasts.isEmpty())

                // Error path updates in place too.
                val failJob = CompletableDeferred<String>()
                val failId =
                    state.promise(
                        job = failJob,
                        loading = "Syncing…",
                        success = { "Synced" },
                        error = { "Sync failed: ${it.message}" },
                        duration = 2_000.milliseconds,
                    )
                app.frames(10)
                assertNotNull(app.findOrNull("Syncing…"))

                failJob.completeExceptionally(IllegalStateException("offline"))
                flush()
                app.settle()
                assertEquals(1, state.toasts.size)
                assertEquals(failId, state.toasts.single().id)
                assertEquals(ToastVariant.Error, state.toasts.single().variant)
                assertNotNull(app.findOrNull("Sync failed: offline"))

                clock.advanceBy(2_000L)
                app.settle()
                assertTrue(state.toasts.isEmpty())
            }
    }

    @Test
    fun swipeSidewaysAndDownDismissToastsAndShortDragSnapsBack() {
        val clock = ToastVirtualClock()
        val state = ToasterState(nowMillis = clock::nowMillis, delay = clock::delay)

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Toaster(state, position = ToastPosition.Bottom)
                    }
                }
            }
            .use { app ->
                app.settle()
                state.toast("First toast", duration = Duration.INFINITE)
                state.toast("Second toast", duration = Duration.INFINITE)
                app.settle()

                // A small slow drag sideways does not dismiss.
                val frontBounds = app.find("Second toast")
                app.drag(
                    fromXDp = frontBounds.centerX,
                    fromYDp = frontBounds.centerY,
                    toXDp = frontBounds.centerX + 20f,
                    toYDp = frontBounds.centerY,
                    steps = 10,
                    durationMs = 500L,
                )
                app.settle()
                assertEquals(2, state.toasts.size, "Short slow drag should snap back")

                // Swipe sideways past threshold dismisses the front toast.
                val b2 = app.find("Second toast")
                app.drag(
                    fromXDp = b2.centerX,
                    fromYDp = b2.centerY,
                    toXDp = b2.centerX + 200f,
                    toYDp = b2.centerY,
                )
                app.settle()
                assertEquals(listOf("First toast"), state.toasts.map { it.message })

                // Swipe down dismisses the remaining toast.
                val b1 = app.find("First toast")
                app.drag(
                    fromXDp = b1.centerX,
                    fromYDp = b1.centerY,
                    toXDp = b1.centerX,
                    toYDp = b1.centerY + 120f,
                )
                app.settle()
                assertTrue(state.toasts.isEmpty(), "Swiping down should dismiss the toast")
            }
    }

    @Test
    fun timeoutIsScaledByAccessibilityAndPausedWhileTouched() {
        val clock = ToastVirtualClock()
        val scalerCalls = ArrayList<Pair<Duration, Boolean>>()
        val state =
            ToasterState(
                timeoutScaler = { duration, hasControls ->
                    scalerCalls += duration to hasControls
                    duration * 2
                },
                nowMillis = clock::nowMillis,
                delay = clock::delay,
            )

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Toaster(state)
                    }
                }
            }
            .use { app ->
                app.settle()
                // 4000 ms scaled 2x -> 8000 ms, hasControls = false.
                state.toast("Saved changes", duration = 4_000.milliseconds)
                app.settle()
                assertEquals(listOf(4_000.milliseconds to false), scalerCalls)

                // Let 3000 ms elapse (5000 ms remaining).
                clock.advanceBy(3_000L)
                assertEquals(1, state.toasts.size)

                // Touch and hold the toast card (small upward movement past touch slop engages
                // touch/drag
                // without dismissing, since CrowView's deferred showPress uses View.postDelayed
                // which only runs when attached to a window).
                val bounds = app.find("Saved changes")
                val px = bounds.centerX * app.density
                val py = bounds.centerY * app.density
                val downTime = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0)
                app.host.dispatchTouchEvent(down)
                down.recycle()
                val move =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 32L,
                        MotionEvent.ACTION_MOVE,
                        px,
                        py - 24f * app.density,
                        0,
                    )
                app.host.dispatchTouchEvent(move)
                move.recycle()
                app.settle()
                assertTrue(state.isPaused, "Touching a toast should pause auto-dismiss timers")

                // Advancing the clock far past the original timeout does not dismiss while touched.
                clock.advanceBy(20_000L)
                app.settle()
                assertEquals(1, state.toasts.size, "Timer must stay paused while toast is touched")

                // Release touch: timer resumes with the remaining ~5000 ms.
                val up =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 200L,
                        MotionEvent.ACTION_UP,
                        px,
                        py - 24f * app.density,
                        0,
                    )
                app.host.dispatchTouchEvent(up)
                up.recycle()
                app.settle()
                assertFalse(state.isPaused, "Releasing touch should resume timers")

                clock.advanceBy(4_999L)
                assertEquals(
                    1,
                    state.toasts.size,
                    "Should remain visible until remaining time elapses",
                )

                clock.advanceBy(1L)
                app.settle()
                assertTrue(
                    state.toasts.isEmpty(),
                    "Should dismiss once remaining duration finishes",
                )

                // Verify hasControls = true when a toast has an action button.
                state.toast(
                    "Archived",
                    action = ToastAction("Undo") {},
                    duration = 4_000.milliseconds,
                )
                assertEquals(4_000.milliseconds to true, scalerCalls.last())
            }
    }

    @Test
    fun stackFansOutWhileTouched() {
        val clock = ToastVirtualClock()
        val state = ToasterState(nowMillis = clock::nowMillis, delay = clock::delay)

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Toaster(state, position = ToastPosition.Bottom)
                    }
                }
            }
            .use { app ->
                app.settle()
                state.toast("Toast 1", duration = Duration.INFINITE)
                state.toast("Toast 2", duration = Duration.INFINITE)
                state.toast("Toast 3", duration = Duration.INFINITE)
                app.settle()

                val collapsedDump = app.dump()
                // In collapsed state, the 2nd and 3rd cards are scaled to 0.95 and 0.90.
                assertTrue(
                    collapsedDump.contains("scale=0.95"),
                    "Expected 2nd toast scaled to 0.95:\n$collapsedDump",
                )
                assertTrue(
                    collapsedDump.contains("scale=0.90") || collapsedDump.contains("scale=0.9"),
                    "Expected 3rd toast scaled to 0.90:\n$collapsedDump",
                )

                val front = app.find("Toast 3")
                val px = front.centerX * app.density
                val py = front.centerY * app.density
                val downTime = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0)
                app.host.dispatchTouchEvent(down)
                down.recycle()
                val move =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 32L,
                        MotionEvent.ACTION_MOVE,
                        px,
                        py - 24f * app.density,
                        0,
                    )
                app.host.dispatchTouchEvent(move)
                move.recycle()
                app.settle()

                val expandedDump = app.dump()
                assertFalse(
                    expandedDump.contains("scale=0.95"),
                    "Fanned-out stack should scale cards to 1.0:\n$expandedDump",
                )
                assertFalse(
                    expandedDump.contains("scale=0.90"),
                    "Fanned-out stack should scale cards to 1.0:\n$expandedDump",
                )

                val up =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 200L,
                        MotionEvent.ACTION_UP,
                        px,
                        py - 24f * app.density,
                        0,
                    )
                app.host.dispatchTouchEvent(up)
                up.recycle()
                app.settle()
            }
    }

    @Test
    fun touchesReachContentBelowAndToastActionInvokesAndDismisses() {
        val clock = ToastVirtualClock()
        val state = ToasterState(nowMillis = clock::nowMillis, delay = clock::delay)
        var backgroundTaps = 0
        var undoTaps = 0

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            Modifier.fillMaxSize().padding(top = 40.dp),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            Button(onClick = { backgroundTaps++ }) { Text("Behind") }
                        }
                        Toaster(state, position = ToastPosition.Bottom)
                    }
                }
            }
            .use { app ->
                app.settle()
                state.toast(
                    message = "Draft deleted",
                    description = "Moved to trash",
                    action = ToastAction("Undo") { undoTaps++ },
                    duration = Duration.INFINITE,
                )
                app.settle()

                // Touches outside the toast card pass through to content below.
                app.tap("Behind")
                app.settle()
                assertEquals(
                    1,
                    backgroundTaps,
                    "Touches outside the toast must reach content below",
                )

                // Verify polite live region on the toast's accessibility node.
                val provider = app.host.accessibilityNodeProvider
                assertNotNull(provider)
                val infos =
                    provider
                        .findAccessibilityNodeInfosByText(
                            "Draft deleted",
                            AccessibilityNodeProvider.HOST_VIEW_ID,
                        )
                        .orEmpty()
                assertTrue(
                    infos.any { it.liveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE },
                    "Toast should expose LiveRegion.Polite for TalkBack",
                )

                // Tapping the action runs its callback and dismisses the toast.
                app.tap("Undo")
                app.settle()
                assertEquals(1, undoTaps)
                assertTrue(state.toasts.isEmpty())
            }
    }

    @Test
    fun popoverSizesToContentUpTo320DpAndDismissesOnOutsideTapAndBack() {
        var expanded by signal(false)
        var behindTaps = 0
        val anchor = AnchorRef()

        headless(widthDp = 400, heightDp = 640, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            Modifier.fillMaxSize().padding(top = 40.dp),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            Button(onClick = { behindTaps++ }) { Text("Behind") }
                        }
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Button(
                                onClick = { expanded = true },
                                modifier = Modifier.anchor(anchor),
                            ) {
                                Text("Open Popover")
                            }
                        }
                        Popover(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                            anchor = anchor,
                        ) {
                            Column(Modifier.width(360.dp)) {
                                Text("Popover Title")
                                Text("Content clamped to 320 dp")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNull(app.findOrNull("Popover Title"))

                app.tap("Open Popover")
                app.settle()
                val titleBounds = app.find("Popover Title")
                assertTrue(
                    titleBounds.width <= 320.5f,
                    "Popover width should be capped at 320 dp, was ${titleBounds.width}",
                )

                // Outside tap dismisses the popover and is consumed (doesn't activate Behind).
                app.tap("Behind")
                app.settle()
                assertFalse(expanded, "Outside tap should dismiss popover")
                assertEquals(0, behindTaps, "Outside tap on popover should be consumed")

                // Reopen and dismiss via back.
                app.tap("Open Popover")
                app.settle()
                assertTrue(expanded)
                app.back()
                app.settle()
                assertFalse(expanded, "Back should dismiss popover")
            }
    }

    @Test
    fun popoverFlipsPlacementNearScreenEdges() {
        var bottomExpanded by signal(false)
        var topExpanded by signal(false)
        val bottomAnchor = AnchorRef()
        val topAnchor = AnchorRef()

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            Modifier.fillMaxSize().padding(top = 12.dp),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            Button(
                                onClick = { topExpanded = true },
                                modifier = Modifier.anchor(topAnchor),
                            ) {
                                Text("Top Anchor")
                            }
                        }
                        Box(
                            Modifier.fillMaxSize().padding(bottom = 12.dp),
                            contentAlignment = Alignment.BottomCenter,
                        ) {
                            Button(
                                onClick = { bottomExpanded = true },
                                modifier = Modifier.anchor(bottomAnchor),
                            ) {
                                Text("Bottom Anchor")
                            }
                        }
                        Popover(
                            expanded = bottomExpanded,
                            onDismissRequest = { bottomExpanded = false },
                            anchor = bottomAnchor,
                            side = PopupSide.Below,
                        ) {
                            Box(Modifier.width(180.dp).height(120.dp)) {
                                Text("Flipped Above")
                            }
                        }
                        Popover(
                            expanded = topExpanded,
                            onDismissRequest = { topExpanded = false },
                            anchor = topAnchor,
                            side = PopupSide.Above,
                        ) {
                            Box(Modifier.width(180.dp).height(120.dp)) {
                                Text("Flipped Below")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val bottomAnchorBounds = app.find("Bottom Anchor")
                app.tap("Bottom Anchor")
                app.settle()
                val aboveBounds = app.find("Flipped Above")
                assertTrue(
                    aboveBounds.bottom <= bottomAnchorBounds.top,
                    "Popover anchored near bottom should flip above (popover bottom=${aboveBounds.bottom}, anchor top=${bottomAnchorBounds.top})",
                )
                bottomExpanded = false
                app.settle()

                val topAnchorBounds = app.find("Top Anchor")
                app.tap("Top Anchor")
                app.settle()
                val belowBounds = app.find("Flipped Below")
                assertTrue(
                    belowBounds.top >= topAnchorBounds.bottom,
                    "Popover anchored near top should flip below (popover top=${belowBounds.top}, anchor bottom=${topAnchorBounds.bottom})",
                )
            }
    }

    @Test
    fun popoverArrowCentersOverAnchorAndUses18x9Dimensions() {
        var expanded by signal(false)
        val anchor = AnchorRef()
        var geometry: Read<BalloonGeometry?>? = null

        headless(widthDp = 400, heightDp = 640, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Button(
                                onClick = { expanded = true },
                                modifier = Modifier.anchor(anchor),
                            ) {
                                Text("Center Anchor")
                            }
                        }
                        Popover(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                            anchor = anchor,
                            side = PopupSide.Below,
                        ) {
                            geometry = LocalPopoverGeometry.current
                            Box(Modifier.size(200.dp, 80.dp)) {
                                Text("Centered Popover")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val anchorBounds = app.find("Center Anchor")
                app.tap("Center Anchor")
                app.settle()

                val g =
                    assertNotNull(geometry?.peek(), "Arrowed popover should expose BalloonGeometry")
                assertEquals(PopupSide.Below, g.side)
                assertEquals(18f * app.density, g.arrowWidth, 0.01f, "Arrow width should be 18 dp")
                assertEquals(9f * app.density, g.arrowHeight, 0.01f, "Arrow height should be 9 dp")

                // The popover content sits inside BalloonBase's inset (9 dp) + Popover's padding
                // (16 dp).
                val contentBounds = app.find("Centered Popover")
                val balloonLeftDp = contentBounds.left - 16f - g.inset / app.density
                val arrowCenterWindowX = balloonLeftDp + g.arrowCenter / app.density
                assertTrue(
                    abs(arrowCenterWindowX - anchorBounds.centerX) < 1.5f,
                    "Arrow centre ($arrowCenterWindowX dp) should align with anchor centre (${anchorBounds.centerX} dp)",
                )
                // Centered popover: arrow is also at the midpoint of the balloon.
                assertTrue(
                    abs(g.arrowCenter - g.width / 2f) < 2f,
                    "Arrow should be centred on the balloon when not shifted (arrowCenter=${g.arrowCenter}, halfWidth=${g.width / 2f})",
                )
            }
    }

    @Test
    fun popoverArrowSlidesWhenShiftedAtScreenEdges() {
        var rightExpanded by signal(false)
        var leftExpanded by signal(false)
        val rightAnchor = AnchorRef()
        val leftAnchor = AnchorRef()
        var rightGeometry: Read<BalloonGeometry?>? = null
        var leftGeometry: Read<BalloonGeometry?>? = null

        headless(widthDp = 400, heightDp = 640, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        // Anchor near the right edge: a 240 dp popover must shift left to stay on
                        // screen.
                        Box(Modifier.padding(start = 320.dp, top = 260.dp)) {
                            Text(
                                "Right Edge",
                                modifier = Modifier.size(64.dp, 36.dp).anchor(rightAnchor),
                            )
                        }
                        // Anchor near the left edge: a 240 dp popover must shift right to stay on
                        // screen.
                        Box(Modifier.padding(start = 16.dp, top = 260.dp)) {
                            Text(
                                "Left Edge",
                                modifier = Modifier.size(64.dp, 36.dp).anchor(leftAnchor),
                            )
                        }
                        Popover(
                            expanded = rightExpanded,
                            onDismissRequest = { rightExpanded = false },
                            anchor = rightAnchor,
                            side = PopupSide.Below,
                        ) {
                            rightGeometry = LocalPopoverGeometry.current
                            Box(Modifier.size(240.dp, 60.dp)) {
                                Text("Right Popover")
                            }
                        }
                        Popover(
                            expanded = leftExpanded,
                            onDismissRequest = { leftExpanded = false },
                            anchor = leftAnchor,
                            side = PopupSide.Below,
                        ) {
                            leftGeometry = LocalPopoverGeometry.current
                            Box(Modifier.size(240.dp, 60.dp)) {
                                Text("Left Popover")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val rightAnchorBounds = app.find("Right Edge")
                rightExpanded = true
                app.settle()

                val rg = assertNotNull(rightGeometry?.peek(), "Right-edge popover geometry")
                val rightContent = app.find("Right Popover")
                val rightBalloonLeftDp = rightContent.left - 16f - rg.inset / app.density
                val rightArrowX = rightBalloonLeftDp + rg.arrowCenter / app.density
                assertTrue(
                    rg.arrowCenter > rg.width / 2f + 20f * app.density,
                    "Arrow should slide right of centre when popover shifts left (arrowCenter=${rg.arrowCenter}, half=${rg.width / 2f})",
                )
                val rightMaxClamp = rg.width - rg.inset - rg.cornerRadius - rg.arrowWidth / 2f
                assertTrue(
                    abs(rightArrowX - rightAnchorBounds.centerX) < 2f ||
                        rg.arrowCenter >= rightMaxClamp - 1f,
                    "Right-edge arrow ($rightArrowX dp) should point at anchor (${rightAnchorBounds.centerX} dp) or clamp cleanly",
                )
                rightExpanded = false
                app.settle()

                val leftAnchorBounds = app.find("Left Edge")
                leftExpanded = true
                app.settle()

                val lg = assertNotNull(leftGeometry?.peek(), "Left-edge popover geometry")
                val leftContent = app.find("Left Popover")
                val leftBalloonLeftDp = leftContent.left - 16f - lg.inset / app.density
                val leftArrowX = leftBalloonLeftDp + lg.arrowCenter / app.density
                assertTrue(
                    lg.arrowCenter < lg.width / 2f - 20f * app.density,
                    "Arrow should slide left of centre when popover shifts right (arrowCenter=${lg.arrowCenter}, half=${lg.width / 2f})",
                )
                val leftMinClamp = lg.inset + lg.cornerRadius + lg.arrowWidth / 2f
                assertTrue(
                    abs(leftArrowX - leftAnchorBounds.centerX) < 2f ||
                        lg.arrowCenter <= leftMinClamp + 1f,
                    "Left-edge arrow ($leftArrowX dp) should point at anchor (${leftAnchorBounds.centerX} dp) or clamp cleanly",
                )
            }
    }

    @Test
    fun popoverArrowFlipsWithSideAndArrowFalseUsesArrowlessPanel() {
        var bottomExpanded by signal(false)
        var topExpanded by signal(false)
        var plainExpanded by signal(false)
        val bottomAnchor = AnchorRef()
        val topAnchor = AnchorRef()
        val plainAnchor = AnchorRef()
        var bottomGeometry: Read<BalloonGeometry?>? = null
        var topGeometry: Read<BalloonGeometry?>? = null
        var plainGeometry: Read<BalloonGeometry?>? = null

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            Modifier.fillMaxSize().padding(top = 12.dp),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            Button(
                                onClick = { topExpanded = true },
                                modifier = Modifier.anchor(topAnchor),
                            ) {
                                Text("Top Arrow Anchor")
                            }
                        }
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Button(
                                onClick = { plainExpanded = true },
                                modifier = Modifier.anchor(plainAnchor),
                            ) {
                                Text("Plain Anchor")
                            }
                        }
                        Box(
                            Modifier.fillMaxSize().padding(bottom = 12.dp),
                            contentAlignment = Alignment.BottomCenter,
                        ) {
                            Button(
                                onClick = { bottomExpanded = true },
                                modifier = Modifier.anchor(bottomAnchor),
                            ) {
                                Text("Bottom Arrow Anchor")
                            }
                        }
                        Popover(
                            expanded = bottomExpanded,
                            onDismissRequest = { bottomExpanded = false },
                            anchor = bottomAnchor,
                            side = PopupSide.Below,
                        ) {
                            bottomGeometry = LocalPopoverGeometry.current
                            Box(Modifier.size(180.dp, 120.dp)) {
                                Text("Arrow Flipped Above")
                            }
                        }
                        Popover(
                            expanded = topExpanded,
                            onDismissRequest = { topExpanded = false },
                            anchor = topAnchor,
                            side = PopupSide.Above,
                        ) {
                            topGeometry = LocalPopoverGeometry.current
                            Box(Modifier.size(180.dp, 120.dp)) {
                                Text("Arrow Flipped Below")
                            }
                        }
                        Popover(
                            expanded = plainExpanded,
                            onDismissRequest = { plainExpanded = false },
                            anchor = plainAnchor,
                            arrow = false,
                        ) {
                            plainGeometry = LocalPopoverGeometry.current
                            Box(Modifier.size(180.dp, 80.dp)) {
                                Text("Arrowless Popover")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.tap("Bottom Arrow Anchor")
                app.settle()
                val bg = assertNotNull(bottomGeometry?.peek())
                assertEquals(
                    PopupSide.Above,
                    bg.side,
                    "Arrow side should flip to Above near bottom edge",
                )
                val triAbove = FloatArray(6)
                bg.arrowTriangle(triAbove)
                assertEquals(
                    bg.height,
                    triAbove[5],
                    0.01f,
                    "When placed Above, arrow tip should sit at bottom edge of balloon",
                )
                bottomExpanded = false
                app.settle()

                app.tap("Top Arrow Anchor")
                app.settle()
                val tg = assertNotNull(topGeometry?.peek())
                assertEquals(
                    PopupSide.Below,
                    tg.side,
                    "Arrow side should flip to Below near top edge",
                )
                val triBelow = FloatArray(6)
                tg.arrowTriangle(triBelow)
                assertEquals(
                    0f,
                    triBelow[5],
                    0.01f,
                    "When placed Below, arrow tip should sit at top edge of balloon",
                )
                topExpanded = false
                app.settle()

                app.tap("Plain Anchor")
                app.settle()
                assertNotNull(app.findOrNull("Arrowless Popover"))
                assertNull(
                    plainGeometry,
                    "arrow = false should use PopupBase without BalloonGeometry",
                )
                app.back()
                app.settle()
                assertFalse(plainExpanded, "Back should dismiss arrowless popover")
            }
    }

    @Test
    fun toasterStateCloseCancelsTimersAndPromiseJobsIsIdempotentAndRejectsLaterToasts() {
        val clock = ToastVirtualClock()
        var timerCompletedNormally = false
        var promiseCancelled = false
        val gate = CompletableDeferred<String>()
        val state =
            ToasterState(
                nowMillis = clock::nowMillis,
                delay = { d ->
                    clock.delay(d)
                    timerCompletedNormally = true
                },
            )

        state.toast("Expiring", duration = 2_000.milliseconds)
        assertEquals(1, clock.activeTimerCount, "Pending timer should be registered before close")

        state.promise(
            job = {
                try {
                    gate.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    promiseCancelled = true
                    throw e
                }
            },
            loading = "Uploading…",
            success = { "Uploaded $it" },
        )
        assertEquals(2, state.toasts.size)

        state.close()
        flush()
        assertEquals(0, state.toasts.size, "close() must clear active toasts")
        assertEquals(0, clock.activeTimerCount, "close() must cancel pending timers")
        assertTrue(promiseCancelled, "close() must cancel in-flight promise jobs")

        // Advancing virtual clock past the original deadline must not fire anything.
        clock.advanceBy(10_000L)
        assertFalse(timerCompletedNormally, "Cancelled timer must never fire after close")
        assertEquals(0, state.toasts.size)

        // Second close() is an idempotent no-op.
        state.close()

        // Enqueueing any toast after close() throws IllegalStateException.
        kotlin.test.assertFailsWith<IllegalStateException> { state.toast("After close") }
        kotlin.test.assertFailsWith<IllegalStateException> { state.success("After close") }
        kotlin.test.assertFailsWith<IllegalStateException> { state.error("After close") }
        kotlin.test.assertFailsWith<IllegalStateException> {
            state.promise(job = { "x" }, loading = "x", success = { it })
        }
    }

    @Test
    fun unmountingToasterDoesNotCloseCallerOwnedToasterState() {
        val clock = ToastVirtualClock()
        val state = ToasterState(nowMillis = clock::nowMillis, delay = clock::delay)
        var mounted by signal(true)

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme {
                    if (mounted) {
                        Toaster(state)
                    }
                }
            }
            .use { app ->
                app.settle()
                mounted = false
                app.settle()
                // State is still open and usable after Toaster unmounts.
                state.toast("Still open", duration = Duration.INFINITE)
                assertEquals(1, state.toasts.size)
            }
        state.close()
    }
}
