@file:OptIn(crow.signals.SignalInspection::class)

package crow.runtime

import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.currentOwner
import crow.signals.flush
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.signal
import crow.signals.subscriberCount
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SplashHoldTest {
    /** Deterministic fake timer/clock with zero threads and zero Android dependencies. */
    private class FakeClock {
        private var nowMs: Long = 0L
        private var nextId: Long = 0L

        private class Scheduled(
            val id: Long,
            val fireAtMs: Long,
            val action: () -> Unit,
            var cancelled: Boolean = false,
        )

        private val queue = ArrayList<Scheduled>()

        val pendingCount: Int
            get() = queue.count { !it.cancelled }

        fun schedule(delayMs: Long, onTimeout: () -> Unit): () -> Unit {
            val task = Scheduled(id = ++nextId, fireAtMs = nowMs + delayMs, action = onTimeout)
            queue += task
            return {
                task.cancelled = true
                queue.remove(task)
            }
        }

        fun advanceBy(duration: Duration) {
            val target = nowMs + duration.inWholeMilliseconds
            while (true) {
                val next =
                    queue
                        .filter { !it.cancelled && it.fireAtMs <= target }
                        .minWithOrNull(compareBy<Scheduled>({ it.fireAtMs }, { it.id })) ?: break
                queue.remove(next)
                nowMs = next.fireAtMs
                if (!next.cancelled) next.action()
            }
            nowMs = target
        }
    }

    @BeforeTest
    fun manualScheduler() {
        Reactivity.scheduler = Scheduler.Manual
    }

    @Test
    fun singleHoldKeepsSplashUpUntilSignalFlipsAndFlushSettlesWithZeroLeaks() = root { dispose ->
        val clock = FakeClock()
        val warnings = ArrayList<Duration>()
        val model =
            WindowStateModel(
                scheduleSplashTimeout = clock::schedule,
                onSplashTimeout = { warnings += it },
            )
        val ready = signal(false)

        assertFalse(model.hasSplashHold)
        assertFalse(model.isSplashHeld.value)

        model.registerSplashHold(currentOwner(), timeout = 3.seconds) { ready.value }

        assertTrue(model.hasSplashHold)
        assertTrue(model.isSplashHeld.value)
        assertEquals(1, subscriberCount(ready))
        assertEquals(1, clock.pendingCount)

        // Flipping the signal alone does not release before flush settles.
        ready.value = true
        assertTrue(model.isSplashHeld.value)

        flush()
        assertFalse(model.isSplashHeld.value)
        assertEquals(
            0,
            subscriberCount(ready),
            "All reactive subscriptions must detach after release",
        )
        assertEquals(0, clock.pendingCount, "Timer must be cancelled after release")

        // Advancing past the original timeout must not warn after release.
        clock.advanceBy(10.seconds)
        assertTrue(warnings.isEmpty())
        dispose()
    }

    @Test
    fun multipleHoldsReleaseOnlyWhenEveryHoldIsTrue() = root { dispose ->
        val clock = FakeClock()
        val model = WindowStateModel(scheduleSplashTimeout = clock::schedule)
        val aReady = signal(false)
        val bReady = signal(false)

        model.registerSplashHold(currentOwner(), timeout = 5.seconds) { aReady.value }
        model.registerSplashHold(currentOwner(), timeout = 5.seconds) { bReady.value }
        flush()
        assertTrue(model.isSplashHeld.value)

        // First hold flips true; second still false -> remains held.
        aReady.value = true
        flush()
        assertTrue(model.isSplashHeld.value)

        // First hold flips back false before second flips true -> still held!
        aReady.value = false
        flush()
        bReady.value = true
        flush()
        assertTrue(model.isSplashHeld.value)

        // Now both are true -> releases after flush with zero leaks.
        aReady.value = true
        flush()
        assertFalse(model.isSplashHeld.value)
        assertEquals(0, subscriberCount(aReady))
        assertEquals(0, subscriberCount(bReady))
        assertEquals(0, clock.pendingCount)
        dispose()
    }

    @Test
    fun chainedHoldMountedInSameFlushAsFirstHoldFlipKeepsSplashUp() = root { dispose ->
        val clock = FakeClock()
        val model = WindowStateModel(scheduleSplashTimeout = clock::schedule)
        val authReady = signal(false)
        val feedReady = signal(false)
        var screenMounted = false

        // Register first hold BEFORE the screen-mounting renderEffect so the hold's reaction ID
        // runs earlier in the same flush than the screen mount.
        model.registerSplashHold(currentOwner(), timeout = 3.seconds) { authReady.value }
        renderEffect({ authReady.value }) { ready, _ ->
            if (ready && !screenMounted) {
                screenMounted = true
                model.registerSplashHold(currentOwner(), timeout = 3.seconds) { feedReady.value }
            }
        }
        flush()
        assertTrue(model.isSplashHeld.value)

        // Flip authReady -> mounts screen with feedReady hold in the same flush.
        authReady.value = true
        flush()
        assertTrue(screenMounted)
        assertTrue(
            model.isSplashHeld.value,
            "Splash must stay up when a second hold mounts in the same flush",
        )

        // Flipping feedReady releases both together.
        feedReady.value = true
        flush()
        assertFalse(model.isSplashHeld.value)
        // Only the test's own screen-mounting renderEffect remains subscribed to authReady;
        // both splash holds have detached completely.
        assertEquals(1, subscriberCount(authReady))
        assertEquals(0, subscriberCount(feedReady))
        dispose()
        assertEquals(0, subscriberCount(authReady))
    }

    @Test
    fun disposingOwnerReleasesHoldAndCancelsTimer() = root { dispose ->
        val clock = FakeClock()
        val warnings = ArrayList<Duration>()
        val model =
            WindowStateModel(
                scheduleSplashTimeout = clock::schedule,
                onSplashTimeout = { warnings += it },
            )
        val ready = signal(false)

        val disposeChild = root { d ->
            model.registerSplashHold(currentOwner(), timeout = 3.seconds) { ready.value }
            d
        }
        flush()
        assertTrue(model.isSplashHeld.value)
        assertEquals(1, subscriberCount(ready))
        assertEquals(1, clock.pendingCount)

        // Disposing the owner unsubscribes, cancels timer, and releases after flush.
        disposeChild()
        assertEquals(0, subscriberCount(ready))
        assertEquals(0, clock.pendingCount)

        flush()
        assertFalse(model.isSplashHeld.value)
        clock.advanceBy(5.seconds)
        assertTrue(warnings.isEmpty())
        dispose()
    }

    @Test
    fun oneShotLatchIgnoresLaterHoldsAfterNormalReleaseOrTimeout() = root { dispose ->
        // Case 1: after normal release.
        run {
            val clock = FakeClock()
            val model = WindowStateModel(scheduleSplashTimeout = clock::schedule)
            val first = signal(false)
            val late = signal(false)

            model.registerSplashHold(currentOwner(), timeout = 3.seconds) { first.value }
            flush()
            assertTrue(model.isSplashHeld.value)

            first.value = true
            flush()
            assertFalse(model.isSplashHeld.value)

            // Later hold does nothing, subscribes to nothing, schedules no timer.
            model.registerSplashHold(currentOwner(), timeout = 3.seconds) { late.value }
            flush()
            assertFalse(model.isSplashHeld.value)
            assertEquals(0, subscriberCount(late))
            assertEquals(0, clock.pendingCount)
        }

        // Case 2: after timeout.
        run {
            val clock = FakeClock()
            val warnings = ArrayList<Duration>()
            val model =
                WindowStateModel(
                    scheduleSplashTimeout = clock::schedule,
                    onSplashTimeout = { warnings += it },
                )
            val stuck = signal(false)
            val late = signal(false)

            model.registerSplashHold(currentOwner(), timeout = 1500.milliseconds) { stuck.value }
            flush()
            assertTrue(model.isSplashHeld.value)

            clock.advanceBy(1499.milliseconds)
            assertTrue(model.isSplashHeld.value)
            assertTrue(warnings.isEmpty())

            clock.advanceBy(1.milliseconds)
            assertFalse(model.isSplashHeld.value)
            assertEquals(listOf(1500.milliseconds), warnings)
            assertEquals(0, subscriberCount(stuck))

            // Later hold after timeout also does nothing.
            model.registerSplashHold(currentOwner(), timeout = 3.seconds) { late.value }
            flush()
            assertFalse(model.isSplashHeld.value)
            assertEquals(0, subscriberCount(late))
            assertEquals(0, clock.pendingCount)
        }

        dispose()
    }

    @Test
    fun perHoldTimeoutReleasesTimedOutHoldWhileLongerSiblingHoldsUntilReadyOrItsOwnTimeout() =
        root { dispose ->
            val clock = FakeClock()
            val warnings = ArrayList<Duration>()
            val model =
                WindowStateModel(
                    scheduleSplashTimeout = clock::schedule,
                    onSplashTimeout = { warnings += it },
                )
            val shortStuck = signal(false)
            val longHold = signal(false)

            model.registerSplashHold(currentOwner(), timeout = 1.seconds) { shortStuck.value }
            model.registerSplashHold(currentOwner(), timeout = 4.seconds) { longHold.value }
            flush()
            assertTrue(model.isSplashHeld.value)

            // At 1s, shortStuck times out with a warning, but longHold keeps the splash up.
            clock.advanceBy(1.seconds)
            assertTrue(model.isSplashHeld.value)
            assertEquals(listOf(1.seconds), warnings)
            assertEquals(0, subscriberCount(shortStuck))
            assertEquals(1, subscriberCount(longHold))

            // At 2.5s, longHold becomes ready -> releases without a second warning.
            clock.advanceBy(1500.milliseconds)
            longHold.value = true
            flush()
            assertFalse(model.isSplashHeld.value)
            assertEquals(listOf(1.seconds), warnings)
            assertEquals(0, subscriberCount(longHold))
            assertEquals(0, clock.pendingCount)

            // Advancing past 4s does not warn because longHold already succeeded.
            clock.advanceBy(5.seconds)
            assertEquals(listOf(1.seconds), warnings)
            dispose()
        }

    @Test
    fun holdAlreadyReadyOnMountDoesNotPrematurelyBlockSiblingRegisteredBeforeFlush() =
        root { dispose ->
            val clock = FakeClock()
            val model = WindowStateModel(scheduleSplashTimeout = clock::schedule)
            val second = signal(false)

            model.registerSplashHold(currentOwner(), timeout = 3.seconds) { true }
            model.registerSplashHold(currentOwner(), timeout = 3.seconds) { second.value }
            flush()

            assertTrue(model.hasSplashHold)
            assertTrue(model.isSplashHeld.value)

            second.value = true
            flush()
            assertFalse(model.isSplashHeld.value)
            dispose()
        }

    @Test
    fun releaseSplashSealsSessionWhenNoHoldWasRegistered() = root { dispose ->
        val clock = FakeClock()
        val model = WindowStateModel(scheduleSplashTimeout = clock::schedule)
        val late = signal(false)

        assertFalse(model.hasSplashHold)
        assertFalse(model.isSplashHeld.value)

        model.releaseSplash()

        model.registerSplashHold(currentOwner(), timeout = 3.seconds) { late.value }
        flush()
        assertFalse(model.hasSplashHold)
        assertFalse(model.isSplashHeld.value)
        assertEquals(0, subscriberCount(late))
        dispose()
    }
}
