package crow.material3

import android.view.View
import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.fillMaxSize
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Deterministic virtual clock for testing [SnackbarHostState] and [NotificationBannerHostState]
 * timeouts and accessibility multipliers without wall-clock sleeps.
 */
private class VirtualClock {
    private class Timer(val deadlineMs: Long, val deferred: CompletableDeferred<Unit>)

    var nowMs: Long = 0L
        private set

    private val timers = ArrayList<Timer>()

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

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SnackbarBannerTest {
    @Test
    fun snackbarQueueShowsItemsInStrictFifoOrder() {
        val clock = VirtualClock()
        val hostState = SnackbarHostState(delay = clock::delay)
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        SnackbarHost(hostState)
                    }
                }
            }
            .use { app ->
                app.settle()
                val first =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showSnackbar(
                            "First message",
                            duration = SnackbarDuration.Indefinite,
                        )
                    }
                val second =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showSnackbar(
                            "Second message",
                            duration = SnackbarDuration.Indefinite,
                        )
                    }
                val third =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showSnackbar(
                            "Third message",
                            duration = SnackbarDuration.Indefinite,
                        )
                    }
                app.settle()

                assertEquals("First message", hostState.currentSnackbarData?.visuals?.message)
                assertNotNull(app.findOrNull("First message"))
                assertNull(app.findOrNull("Second message"))

                hostState.currentSnackbarData?.dismiss()
                app.settle()
                assertTrue(first.isCompleted)
                assertEquals(SnackbarResult.Dismissed, first.getCompleted())
                assertEquals("Second message", hostState.currentSnackbarData?.visuals?.message)
                assertNotNull(app.findOrNull("Second message"))

                hostState.currentSnackbarData?.dismiss()
                app.settle()
                assertEquals(SnackbarResult.Dismissed, second.getCompleted())
                assertEquals("Third message", hostState.currentSnackbarData?.visuals?.message)
                assertNotNull(app.findOrNull("Third message"))

                hostState.currentSnackbarData?.dismiss()
                app.settle()
                assertEquals(SnackbarResult.Dismissed, third.getCompleted())
                assertNull(hostState.currentSnackbarData)
            }
        scope.cancel()
    }

    @Test
    fun snackbarTimeoutRespectsAccessibilityMultiplierAndHasControls() {
        val clock = VirtualClock()
        val recordedCalls = ArrayList<Pair<Duration, Boolean>>()
        val hostState =
            SnackbarHostState(
                timeoutScaler = { duration, hasControls ->
                    recordedCalls += duration to hasControls
                    duration * 2
                },
                delay = clock::delay,
            )
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        SnackbarHost(hostState)
                    }
                }
            }
            .use { app ->
                app.settle()
                // Short (4000 ms) scaled 2x -> 8000 ms, hasControls = false.
                val plain =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showSnackbar("Saved draft", duration = SnackbarDuration.Short)
                    }
                app.settle()
                assertEquals(listOf(4_000.milliseconds to false), recordedCalls)

                clock.advanceBy(7_999L)
                assertFalse(
                    plain.isCompleted,
                    "Should still be visible before scaled timeout elapses",
                )
                assertEquals("Saved draft", hostState.currentSnackbarData?.visuals?.message)

                clock.advanceBy(1L)
                app.settle()
                assertTrue(plain.isCompleted)
                assertEquals(SnackbarResult.Dismissed, plain.getCompleted())
                assertNull(hostState.currentSnackbarData)

                // With an action button, hasControls must be true.
                val withAction =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showSnackbar(
                            message = "Archived",
                            actionLabel = "Undo",
                            duration = SnackbarDuration.Short,
                        )
                    }
                app.settle()
                assertEquals(4_000.milliseconds to true, recordedCalls.last())

                clock.advanceBy(8_000L)
                app.settle()
                assertEquals(SnackbarResult.Dismissed, withAction.getCompleted())
            }
        scope.cancel()
    }

    @Test
    fun snackbarActionAndDismissIconReturnExpectedResults() {
        val clock = VirtualClock()
        val hostState = SnackbarHostState(delay = clock::delay)
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        SnackbarHost(hostState)
                    }
                }
            }
            .use { app ->
                app.settle()
                val actionDeferred =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showSnackbar(
                            message = "Item deleted",
                            actionLabel = "Undo",
                            withDismissAction = true,
                            duration = SnackbarDuration.Indefinite,
                        )
                    }
                app.settle()

                app.tap("Undo")
                app.settle()
                assertTrue(actionDeferred.isCompleted)
                assertEquals(SnackbarResult.ActionPerformed, actionDeferred.getCompleted())

                val dismissDeferred =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showSnackbar(
                            message = "Connection restored",
                            withDismissAction = true,
                            duration = SnackbarDuration.Indefinite,
                        )
                    }
                app.settle()

                val dismissBtn = app.findAll { it.contentDescription == "Dismiss" }.single()
                app.tap(dismissBtn.centerX, dismissBtn.centerY)
                app.settle()
                assertTrue(dismissDeferred.isCompleted)
                assertEquals(SnackbarResult.Dismissed, dismissDeferred.getCompleted())
            }
        scope.cancel()
    }

    @Test
    fun snackbarHorizontalSwipeDismissesAndPromotesNextQueuedItem() {
        val clock = VirtualClock()
        val hostState = SnackbarHostState(delay = clock::delay)
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        SnackbarHost(hostState)
                    }
                }
            }
            .use { app ->
                app.settle()
                val first =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showSnackbar(
                            "Swipe me away",
                            duration = SnackbarDuration.Indefinite,
                        )
                    }
                val second =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showSnackbar(
                            "Next in queue",
                            duration = SnackbarDuration.Indefinite,
                        )
                    }
                app.settle()

                val bounds = app.find("Swipe me away")
                val startX = bounds.centerX
                val startY = bounds.centerY
                // Drag horizontally past 40% of the snackbar's width.
                app.drag(fromXDp = startX, fromYDp = startY, toXDp = startX + 200f, toYDp = startY)
                app.settle()

                assertTrue(first.isCompleted, "Horizontal swipe should dismiss the active snackbar")
                assertEquals(SnackbarResult.Dismissed, first.getCompleted())
                assertEquals("Next in queue", hostState.currentSnackbarData?.visuals?.message)
                assertNotNull(app.findOrNull("Next in queue"))
                assertFalse(second.isCompleted)

                hostState.currentSnackbarData?.dismiss()
                app.settle()
                assertEquals(SnackbarResult.Dismissed, second.getCompleted())
            }
        scope.cancel()
    }

    @Test
    fun snackbarIsNonModalAndExposesPoliteLiveRegion() {
        val clock = VirtualClock()
        val hostState = SnackbarHostState(delay = clock::delay)
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        var clicks by signal(0)

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Button(onClick = { clicks++ }) { Text("Underlying Action") }
                        SnackbarHost(hostState)
                    }
                }
            }
            .use { app ->
                app.settle()
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    hostState.showSnackbar(
                        "Background sync finished",
                        duration = SnackbarDuration.Indefinite,
                    )
                }
                app.settle()

                // Non-modal: tapping the button behind the overlay still works.
                app.tap("Underlying Action")
                app.settle()
                assertEquals(1, clicks)

                // Accessibility: snackbar exposes polite live region through
                // AccessibilityNodeProvider.
                val provider = app.host.accessibilityNodeProvider
                val infos =
                    provider
                        .findAccessibilityNodeInfosByText(
                            "Background sync finished",
                            AccessibilityNodeProvider.HOST_VIEW_ID,
                        )
                        .orEmpty()
                val hasPolite =
                    infos.any { it.liveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE } ||
                        hasPoliteLiveRegion(provider)
                assertTrue(hasPolite, "Snackbar must expose ACCESSIBILITY_LIVE_REGION_POLITE")
            }
        scope.cancel()
    }

    @Test
    fun notificationBannerStacksUpToThreeWithLatestOnTopAndPromotesOverflow() {
        val clock = VirtualClock()
        val hostState = NotificationBannerHostState(delay = clock::delay)
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        NotificationBannerHost(hostState)
                    }
                }
            }
            .use { app ->
                app.settle()
                val b1 =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showBanner(
                            "First",
                            "Body 1",
                            duration = NotificationBannerDuration.Indefinite,
                        )
                    }
                val b2 =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showBanner(
                            "Second",
                            "Body 2",
                            duration = NotificationBannerDuration.Indefinite,
                        )
                    }
                val b3 =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showBanner(
                            "Third",
                            "Body 3",
                            duration = NotificationBannerDuration.Indefinite,
                        )
                    }
                val b4 =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showBanner(
                            "Fourth",
                            "Body 4",
                            duration = NotificationBannerDuration.Indefinite,
                        )
                    }
                app.settle()

                assertEquals(4, hostState.banners.value.size)
                assertEquals(
                    listOf("Fourth", "Third", "Second"),
                    hostState.visibleBanners.map { it.visuals.title },
                )
                assertNotNull(app.findOrNull("Fourth"))
                assertNotNull(app.findOrNull("+3"))
                assertNull(app.findOrNull("First"))

                // Dismiss the newest banner -> "First" enters the top-3 visible stack.
                hostState.visibleBanners.first().dismiss()
                app.settle()
                assertEquals(NotificationBannerResult.Dismissed, b4.getCompleted())
                assertEquals(
                    listOf("Third", "Second", "First"),
                    hostState.visibleBanners.map { it.visuals.title },
                )
                assertNotNull(app.findOrNull("First"))

                hostState.dismissAll()
                app.settle()
                assertEquals(NotificationBannerResult.Dismissed, b1.getCompleted())
                assertEquals(NotificationBannerResult.Dismissed, b2.getCompleted())
                assertEquals(NotificationBannerResult.Dismissed, b3.getCompleted())
                assertTrue(hostState.banners.value.isEmpty())
            }
        scope.cancel()
    }

    @Test
    fun notificationBannerExpandsOnTapAndInvokesAction() {
        val clock = VirtualClock()
        val hostState = NotificationBannerHostState(delay = clock::delay)
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        NotificationBannerHost(hostState)
                    }
                }
            }
            .use { app ->
                app.settle()
                val bannerResult =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showBanner(
                            title = "Build succeeded",
                            message = "Release APK ready",
                            detail = "All 142 unit tests and hygiene checks passed in 48s.",
                            actionLabel = "Inspect",
                            duration = NotificationBannerDuration.Indefinite,
                        )
                    }
                app.settle()

                assertFalse(hostState.isExpanded)
                assertNull(app.findOrNull("All 142 unit tests and hygiene checks passed in 48s."))

                // Tap banner to expand and reveal detail text.
                app.tap("Build succeeded")
                app.settle()
                assertTrue(hostState.isExpanded)
                assertNotNull(
                    app.findOrNull("All 142 unit tests and hygiene checks passed in 48s.")
                )

                // Tap action button inside the expanded banner.
                app.tap("Inspect")
                app.settle()
                assertTrue(bannerResult.isCompleted)
                assertEquals(NotificationBannerResult.ActionPerformed, bannerResult.getCompleted())
                assertFalse(hostState.isExpanded)
            }
        scope.cancel()
    }

    @Test
    fun notificationBannerSwipeUpDismissesAndExposesPoliteAccessibility() {
        val clock = VirtualClock()
        val recordedCalls = ArrayList<Pair<Duration, Boolean>>()
        val hostState =
            NotificationBannerHostState(
                timeoutScaler = { duration, hasControls ->
                    recordedCalls += duration to hasControls
                    duration * 3
                },
                delay = clock::delay,
            )
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        NotificationBannerHost(hostState)
                    }
                }
            }
            .use { app ->
                app.settle()
                val swiped =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showBanner(
                            title = "Swipe up to dismiss",
                            message = "Drag upward past threshold",
                            duration = NotificationBannerDuration.Short,
                        )
                    }
                app.settle()
                assertEquals(listOf(4_000.milliseconds to false), recordedCalls)

                // Verify polite live region via AccessibilityNodeProvider.
                val provider = app.host.accessibilityNodeProvider
                val infos =
                    provider
                        .findAccessibilityNodeInfosByText(
                            "Swipe up to dismiss",
                            AccessibilityNodeProvider.HOST_VIEW_ID,
                        )
                        .orEmpty()
                assertTrue(
                    infos.any { it.liveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE },
                    "NotificationBanner must expose ACCESSIBILITY_LIVE_REGION_POLITE",
                )

                // Drag upward (negative Y) past dismiss threshold.
                val bounds = app.find("Swipe up to dismiss")
                val cx = bounds.centerX
                val startY = bounds.centerY
                app.drag(fromXDp = cx, fromYDp = startY, toXDp = cx, toYDp = startY - 120f)
                app.settle()

                assertTrue(swiped.isCompleted, "Upward swipe should dismiss the banner")
                assertEquals(NotificationBannerResult.Dismissed, swiped.getCompleted())
                assertTrue(hostState.banners.value.isEmpty())

                // Verify scaled timeout (4s * 3 = 12s) also dismisses automatically.
                val timed =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        hostState.showBanner(
                            title = "Timed notice",
                            actionLabel = "Open",
                            duration = NotificationBannerDuration.Short,
                        )
                    }
                app.settle()
                assertEquals(4_000.milliseconds to true, recordedCalls.last())
                clock.advanceBy(11_999L)
                assertFalse(timed.isCompleted)
                clock.advanceBy(1L)
                app.settle()
                assertEquals(NotificationBannerResult.Dismissed, timed.getCompleted())
            }
        scope.cancel()
    }

    private fun hasPoliteLiveRegion(provider: AccessibilityNodeProvider): Boolean {
        val root =
            provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
                ?: return false
        val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.liveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE) return true
            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) queue.add(child)
            }
        }
        return false
    }
}
