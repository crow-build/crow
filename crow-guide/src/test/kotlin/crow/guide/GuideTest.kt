package crow.guide

import crow.signals.flush
import crow.signals.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers

class GuideTest {

    @Test
    fun tipCenterEvaluatesEventStateAndMaxDisplayRules() {
        var now = 1_000_000L
        val store = InMemoryTipStore()
        val center = TipCenter(store = store, clock = { now }, maxTipsPerSession = 5)
        val searched = TipEvent("searched")
        val loggedIn = signal(false)

        val tip =
            Tip(
                id = "filter_tip",
                priority = 10,
                rules =
                    tipRules {
                        event(searched) { count >= 2 }
                        state { loggedIn.value }
                        maxDisplays(2)
                        notBefore(5.seconds, sinceInstall = true)
                    },
            )

        assertFalse(center.isEligible(tip))

        center.record(searched)
        center.record(searched)
        loggedIn.value = true
        flush()
        // Still blocked by notBefore(5s).
        assertFalse(center.isEligible(tip))

        now += 6_000L
        assertTrue(center.isEligible(tip))
        assertTrue(center.shouldShow(tip))

        center.markDisplayed(tip)
        assertEquals(1, center.tipRecord(tip).displayCount)
        assertTrue(center.isEligible(tip))

        center.markDisplayed(tip)
        assertEquals(2, center.tipRecord(tip).displayCount)
        assertFalse(center.isEligible(tip), "maxDisplays(2) reached")

        // Override ShowAll forces eligibility; HideAll suppresses.
        center.overrideMode = TipOverride.ShowAll
        assertTrue(center.isEligible(tip))
        center.overrideMode = TipOverride.HideAll
        assertFalse(center.isEligible(tip))
        center.overrideMode = TipOverride.None

        // Snapshot encoding/decoding round-trips losslessly.
        val encoded = encodeTipSnapshot(store.load())
        val decoded = decodeTipSnapshot(encoded)
        assertEquals(store.load(), decoded)
    }

    @Test
    fun tourControllerTracksProgressSkipAndPersistence() {
        val store = InMemoryTipStore()
        val center = TipCenter(store = store, clock = { 10_000L })
        val guideTour =
            tour("onboarding") {
                step("welcome", title = "Welcome", body = "Start here")
                step("actions", title = "Actions", body = "Run commands")
            }

        var finished = false
        val controller =
            TourController(
                tour = guideTour,
                tipCenter = center,
                dispatcher = Dispatchers.Unconfined,
                onFinish = { finished = true },
            )
        try {
            assertTrue(controller.startIfNeeded())
            assertTrue(controller.isRunning)
            assertEquals(0, controller.currentStepIndex)
            assertTrue(controller.hasNext)
            assertFalse(controller.hasPrevious)

            controller.next()
            assertEquals(1, controller.currentStepIndex)
            assertTrue(controller.hasPrevious)
            assertFalse(controller.hasNext)

            controller.next()
            assertFalse(controller.isRunning)
            assertTrue(finished)
            assertTrue(center.tourRecord("onboarding").completed)
            assertFalse(
                controller.startIfNeeded(),
                "Completed tour should not restart via startIfNeeded",
            )
        } finally {
            controller.dispose()
        }
    }
}
