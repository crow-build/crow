package crow.guide

import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.anchor
import crow.ui.balloonBackground
import crow.ui.clickable
import crow.ui.dp
import crow.ui.size
import crow.ui.test.headless
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class TipCenterTest {
    @Before
    fun setUp() {
        Reactivity.scheduler = Scheduler.Manual
    }

    @Test
    fun eventRulesStateRulesMaxDisplaysNotBeforeAndInvalidationWorkReactively() {
        var nowMs = 1_000_000L
        val searched = TipEvent("searched")
        var hasDrafts by signal(false)

        val filterTip =
            Tip(
                id = "filter",
                rules =
                    tipRules {
                        event(searched) { count >= 3 && countWithin(1.hours) >= 2 }
                        state { !hasDrafts }
                        maxDisplays(1)
                        notBefore(1.days, sinceInstall = true)
                    },
            )
        val center =
            TipCenter(
                store = InMemoryTipStore(),
                clock = { nowMs },
                maxTipsPerSession = 5,
            )

        // Not enough events or elapsed time since install yet.
        assertFalse(center.isEligible(filterTip))

        center.record(searched)
        nowMs += 24 * 60 * 60 * 1000L // +1 day
        center.record(searched)
        assertFalse(center.isEligible(filterTip)) // only 2 events

        center.record(searched)
        assertTrue(center.isEligible(filterTip))

        // Reactive StateRule flips eligibility live when the signal changes.
        hasDrafts = true
        assertFalse(center.isEligible(filterTip))
        hasDrafts = false
        assertTrue(center.isEligible(filterTip))

        // Marking displayed respects maxDisplays(1).
        center.markDisplayed(filterTip)
        assertFalse(center.isEligible(filterTip))
        assertEquals(1, center.tipRecord(filterTip).displayCount)

        // Override modes work for tests/QA and reset clears all records.
        center.overrideMode = TipOverride.ShowAll
        assertTrue(center.isEligible(filterTip))
        center.overrideMode = TipOverride.HideAll
        assertFalse(center.isEligible(filterTip))
        center.reset()
        assertEquals(0, center.eventCount(searched))
        assertEquals(0, center.tipRecord(filterTip).displayCount)
    }

    @Test
    fun priorityArbitrationAndFileTipStorePersistenceRoundTrip() {
        val dir = kotlin.io.path.createTempDirectory("crow-guide-test").toFile()
        try {
            val file = File(dir, "tips.dat")
            var nowMs = 5_000L
            val low = Tip("low", priority = 1)
            val high = Tip("high", priority = 10)
            val center =
                TipCenter(
                    store = FileTipStore(file),
                    clock = { nowMs },
                    maxTipsPerSession = 5,
                )

            val unregLow = center.registerMounted(low)
            val unregHigh = center.registerMounted(high)
            try {
                assertTrue(center.shouldShow(high))
                assertFalse(center.shouldShow(low))

                // Retiring the higher-priority tip promotes the lower-priority tip immediately.
                center.invalidate(high, InvalidationReason.ActionPerformed)
                assertFalse(center.shouldShow(high))
                assertTrue(center.shouldShow(low))
            } finally {
                unregLow()
                unregHigh()
            }

            // Reload from disk in a brand-new TipCenter (startup preload): invalidation survives.
            val reloaded =
                TipCenter(store = FileTipStore(file), clock = { nowMs }, maxTipsPerSession = 5)
            assertEquals(
                InvalidationReason.ActionPerformed,
                reloaded.tipRecord(high).invalidatedReason,
            )
            assertFalse(reloaded.isEligible(high))
            assertTrue(reloaded.isEligible(low))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun inlineTipRendersInFlowAndRetiresOnDismiss() {
        var ready by signal(false)
        val inlineTip = Tip("inline-hint", rules = tipRules { state { ready } })
        val center = TipCenter(maxTipsPerSession = 3)

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                LocalTipCenter(center) {
                    Column {
                        InlineTip(inlineTip) {
                            Box(Modifier.size(160.dp, 40.dp).clickable { dismiss() }) {
                                Text("Try swipe to archive")
                            }
                        }
                        Text("Body content")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNull(app.findOrNull("Try swipe to archive"))

                ready = true
                app.settle()
                assertTrue(app.findOrNull("Try swipe to archive") != null)
                assertEquals(1, center.tipRecord(inlineTip).displayCount)

                app.tap("Try swipe to archive")
                app.settle()
                assertNull(app.findOrNull("Try swipe to archive"))
                assertEquals(
                    InvalidationReason.Dismissed,
                    center.tipRecord(inlineTip).invalidatedReason,
                )
            }
    }

    @Test
    fun tipBalloonWaitsForAnchorAttachmentAndRespectsQuietWindow() {
        var uptimeMs = 1_000L
        var mountAnchor by signal(false)
        val anchor = AnchorRef()
        val tip = Tip("filter-balloon")
        val center =
            TipCenter(
                uptimeClock = { uptimeMs },
                quietWindowMs = 500L,
                maxTipsPerSession = 3,
            )

        headless(widthDp = 320, heightDp = 240, density = 1f) {
                LocalTipCenter(center) {
                    Box(Modifier.size(320.dp, 240.dp)) {
                        if (mountAnchor) {
                            Box(Modifier.size(60.dp, 40.dp).anchor(anchor)) {
                                Text("Filter")
                            }
                        }
                        TipBalloon(
                            tip = tip,
                            anchor = anchor,
                            surface = { Modifier.balloonBackground(it, 0xFF1C1C1E.toInt()) },
                        ) {
                            Text("Filter items here")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                // Anchor is not attached yet -> balloon must not flash at (0, 0).
                assertNull(app.findOrNull("Filter items here"))
                assertEquals(0, center.tipRecord(tip).displayCount)

                // Simulate a recent touch (quiet window active), then mount the anchor.
                uptimeMs = android.os.SystemClock.uptimeMillis()
                app.tap(10f, 10f)
                mountAnchor = true
                app.settle()
                assertNull(
                    app.findOrNull("Filter items here"),
                    "TipBalloon must wait for the gesture quiet window",
                )

                // Advance past the quiet window and idle the looper.
                uptimeMs += 600L
                ShadowLooper.idleMainLooper(600L, TimeUnit.MILLISECONDS)
                app.settle()
                assertTrue(app.findOrNull("Filter items here") != null)
                assertEquals(1, center.tipRecord(tip).displayCount)
            }
    }

    @Test
    fun inlineTipStaysVisibleAfterMarkingDisplayWithDefaultSessionQuota() {
        val tip = Tip("welcome", rules = tipRules { maxDisplays(1) })
        // Default maxTipsPerSession = 1: marking this tip displayed must not immediately self-hide
        // it.
        val center = TipCenter(store = InMemoryTipStore())

        headless(widthDp = 320, heightDp = 240, density = 1f) {
                LocalTipCenter(center) {
                    InlineTip(tip) {
                        Text("Welcome tip")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(
                    app.findOrNull("Welcome tip") != null,
                    "InlineTip must stay visible after markDisplayed",
                )
                assertEquals(1, center.tipRecord(tip).displayCount)
                center.invalidate(tip, InvalidationReason.Dismissed)
                app.settle()
                assertNull(app.findOrNull("Welcome tip"), "InlineTip must hide once invalidated")
            }
    }
}
