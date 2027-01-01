package crow.guide

import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.Modifier
import crow.ui.SpotlightShape
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TourTest {
    @Before
    fun setUp() {
        Reactivity.scheduler = Scheduler.Manual
    }

    @Test
    fun tourStepsThroughBlockAdvanceOnTargetAndPassThroughAndHandlesBack() {
        var passThroughClicks = 0
        var blockClicks = 0
        val visited = ArrayList<Any>()
        var finished = false

        val onboarding =
            tour("onboarding") {
                step(
                    "search",
                    title = "Search",
                    body = "Find anything",
                    interaction = TourInteraction.Block,
                )
                step(
                    "filter",
                    title = "Filter",
                    body = "Tap to advance",
                    shape = SpotlightShape.Capsule,
                    interaction = TourInteraction.AdvanceOnTarget,
                )
                step(
                    "share",
                    title = "Share",
                    body = "Tap live button",
                    shape = SpotlightShape.Circle,
                    interaction = TourInteraction.PassThrough,
                )
            }
        val center = TipCenter(store = InMemoryTipStore())
        val controller =
            TourController(
                tour = onboarding,
                tipCenter = center,
                dispatcher = Dispatchers.Unconfined,
                onStep = { step, _ -> visited += step.id },
                onFinish = { finished = true },
            )

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        Box(
                            Modifier.size(120.dp, 44.dp)
                                .tourTarget(controller, "search")
                                .clickable { blockClicks++ }
                        ) {
                            Text("SearchBtn")
                        }
                        Box(Modifier.size(120.dp, 44.dp).tourTarget(controller, "filter")) {
                            Text("FilterBtn")
                        }
                        Box(
                            Modifier.size(120.dp, 44.dp).tourTarget(controller, "share").clickable {
                                passThroughClicks++
                            }
                        ) {
                            Text("ShareBtn")
                        }
                    }
                    TourHost(controller)
                }
            }
            .use { app ->
                app.settle()
                assertTrue(controller.startIfNeeded())
                app.settle()

                // Step 0 (Block): balloon shows, tapping target does not click underlying button.
                assertEquals(0, controller.currentStepIndex)
                assertTrue(app.findOrNull("Find anything") != null)
                val searchBounds = app.find("SearchBtn")
                app.tap(searchBounds.centerX, searchBounds.centerY)
                app.settle()
                assertEquals(0, blockClicks)
                assertEquals(0, controller.currentStepIndex)

                // Tap Next on tour card -> Step 1 (AdvanceOnTarget).
                app.tap("Next")
                app.settle()
                assertEquals(1, controller.currentStepIndex)
                assertTrue(app.findOrNull("Tap to advance") != null)

                // Back returns to Step 0!
                app.back()
                app.settle()
                assertEquals(0, controller.currentStepIndex)

                // Advance to Step 1, then tap directly inside the spotlight cutout to advance to
                // Step 2.
                controller.next()
                app.settle()
                assertEquals(1, controller.currentStepIndex)
                val filterBounds = app.find("FilterBtn")
                app.tap(filterBounds.centerX, filterBounds.centerY)
                app.settle()
                assertEquals(2, controller.currentStepIndex)
                assertTrue(app.findOrNull("Tap live button") != null)

                // Step 2 (PassThrough): tapping inside cutout clicks live ShareBtn while tour stays
                // open!
                val shareBounds = app.find("ShareBtn")
                app.tap(shareBounds.centerX, shareBounds.centerY)
                app.settle()
                assertEquals(1, passThroughClicks)
                assertTrue(controller.isRunning)

                // Tap Done to complete tour and persist completion.
                app.tap("Done")
                app.settle()
                assertFalse(controller.isRunning)
                assertTrue(finished)
                assertTrue(center.tourRecord("onboarding").completed)
                assertFalse(
                    controller.startIfNeeded(),
                    "Completed tour must not restart on startIfNeeded()",
                )
                assertEquals(listOf<Any>("search", "filter", "search", "filter", "share"), visited)
                controller.dispose()
            }
    }

    @Test
    fun tourScrollsOffscreenTargetIntoViewAndSupportsPrepareAndResume() {
        var mountDeferred by signal(false)
        val store = InMemoryTipStore()
        val center = TipCenter(store = store)
        val guide =
            tour("scroll-tour") {
                step("bottom", title = "Bottom Item", body = "Scrolled into view")
                step(
                    id = "deferred",
                    title = "Deferred Item",
                    body = "Mounted by prepare",
                    prepare = { mountDeferred = true },
                )
            }
        val controller =
            TourController(
                tour = guide,
                tipCenter = center,
                dispatcher = Dispatchers.Unconfined,
                pollIntervalMs = 1L,
            )

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    VerticalScroll(Modifier.size(300.dp, 200.dp)) {
                        Column {
                            Box(Modifier.size(300.dp, 500.dp)) { Text("Spacer") }
                            Box(Modifier.size(120.dp, 40.dp).tourTarget(controller, "bottom")) {
                                Text("BottomTarget")
                            }
                            if (mountDeferred) {
                                Box(
                                    Modifier.size(120.dp, 40.dp).tourTarget(controller, "deferred")
                                ) {
                                    Text("DeferredTarget")
                                }
                            }
                        }
                    }
                    TourHost(controller)
                }
            }
            .use { app ->
                app.settle()
                val targetAnchor = controller.anchorFor("bottom")
                assertFalse(targetAnchor.isVisible(), "Target starts below the 200dp viewport")

                controller.start()
                app.settle()
                assertTrue(targetAnchor.isVisible(), "Tour must bring off-screen target into view")
                assertEquals(0, controller.currentStepIndex)

                // Step 1 runs prepare() which mounts DeferredTarget, then settles cleanly.
                controller.next()
                app.settle()
                // Allow prepare's signal write to flush and mount the node if needed.
                Thread.sleep(15)
                app.settle()
                assertEquals(1, controller.currentStepIndex)
                assertTrue(controller.isStepReady)
                assertTrue(app.findOrNull("Mounted by prepare") != null)

                // Simulate process death at step 1: a fresh controller with the same store resumes
                // at step 1.
                controller.dispose()
                val reloadedCenter = TipCenter(store = store)
                val resumedController =
                    TourController(
                        tour = guide,
                        tipCenter = reloadedCenter,
                        dispatcher = Dispatchers.Unconfined,
                    )
                assertTrue(resumedController.resume())
                assertEquals(1, resumedController.currentStepIndex)
                resumedController.dispose()
            }
    }

    @Test
    fun tourNeverStrandsOnMissingTargetAndPausesTimeoutWhileLoading() {
        var routeLoading by signal(true)
        var polls = 0 // what the tour counts its time in, 5 ms each
        val skipped = ArrayList<Pair<Any, StepSkipReason>>()
        var finished = false
        val guide =
            tour("timeout-tour") {
                step("missing", title = "Missing", targetTimeoutMs = 30L)
                step("present", title = "Present", body = "Reached safely")
            }
        // The polling loop resumes from `delay` on another thread. Crow's runtime is
        // single-threaded, so run the loop on this thread, only when the test drains it.
        val loop = TestThreadDispatcher()
        val controller =
            TourController(
                tour = guide,
                isRouteLoading = {
                    polls++
                    routeLoading
                },
                dispatcher = loop,
                pollIntervalMs = 5L,
                onStepSkipped = { step, _, reason -> skipped += step.id to reason },
                onFinish = { finished = true },
            )

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.size(100.dp, 40.dp).tourTarget(controller, "present")) {
                        Text("Here")
                    }
                    TourHost(controller)
                }
            }
            .use { app ->
                app.settle()
                controller.start()
                // While loading is true, waiting longer than targetTimeoutMs must NOT skip the
                // step.
                loop.runUntil { polls > 20 }
                app.settle()
                assertEquals(0, controller.currentStepIndex)
                assertTrue(skipped.isEmpty())

                // Once loading settles, missing target times out and advances cleanly to "present".
                routeLoading = false
                flush() // before the loop looks
                // The time spent loading didn't count: the step's 30 ms start only now.
                polls = 0
                loop.runUntil { polls == 4 }
                app.settle()
                assertEquals(0, controller.currentStepIndex)
                assertTrue(skipped.isEmpty())
                loop.runUntil { skipped.isNotEmpty() }
                app.settle()
                assertEquals(
                    listOf<Pair<Any, StepSkipReason>>(
                        "missing" to StepSkipReason.TargetMissingTimeout
                    ),
                    skipped,
                )
                assertEquals(1, controller.currentStepIndex)
                assertTrue(controller.isStepReady)
                assertFalse(finished)
                controller.dispose()
            }
    }

    @Test
    fun tourOverOpenDialogRendersAboveDialogAndTakesBackFirst() {
        var dialogOpen by signal(true)
        var dialogDismissed = false
        val guide =
            tour("dialog-tour") {
                step("confirm", title = "Confirm action", body = "Above the dialog")
            }
        val controller = TourController(tour = guide, dispatcher = Dispatchers.Unconfined)

        headless(widthDp = 360, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    DialogBase(
                        open = dialogOpen,
                        onDismissRequest = {
                            dialogDismissed = true
                            dialogOpen = false
                        },
                    ) {
                        Box(Modifier.size(120.dp, 44.dp).tourTarget(controller, "confirm")) {
                            Text("Confirm")
                        }
                    }
                    TourHost(controller)
                }
            }
            .use { app ->
                app.settle()
                controller.start()
                app.settle()
                assertTrue(controller.isRunning)
                assertTrue(app.findOrNull("Above the dialog") != null)

                // Back must end the tour (SpotlightOrTour tier) BEFORE dismissing the dialog
                // (SheetOrDialog tier).
                app.back()
                app.settle()
                assertFalse(controller.isRunning)
                assertTrue(dialogOpen)
                assertFalse(dialogDismissed)
                controller.dispose()
            }
    }
}

/** Queues dispatched work and runs it on the test thread for [runFor] wall-clock milliseconds. */
private class TestThreadDispatcher : CoroutineDispatcher() {
    private val queue = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.add(block)
    }

    /** Until [done], or for so long that only a broken loop takes it: a busy machine is slow. */
    fun runUntil(done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done() && System.nanoTime() < end) {
            val block = queue.poll()
            if (block != null) block.run() else Thread.sleep(1)
        }
    }
}
