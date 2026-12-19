package crow.build.headless

import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Deterministic tests (fake clock + synchronous wait/pass latches, no sleeps) for
 * [HeadlessSessionManager]'s background K2 warm-up policy:
 * - Single-core hosts (`availableProcessors <= 1`) default to 0 warm-up passes and spawn no thread.
 * - Multi-core hosts keep the 4-pass default so the first real hot reload stays warm.
 * - Warm-up waits until no tool call is in flight and the idle window has elapsed before starting
 *   each pass; tool calls arriving during a pass defer subsequent passes until idle again.
 * - Back-to-back passes run without extra idle delay while the session stays quiet.
 * - Cancellation, checkpoint/reload cancellation, and `close()` wake a waiting warm-up thread
 *   immediately, run cleanup, and leave no warm-up thread behind.
 */
class HeadlessHotReloadWarmupPolicyTest {

    @Test
    fun singleCoreHostDisablesDefaultWarmupAndSpawnsNoThread() {
        val manager =
            HeadlessSessionManager().apply {
                availableProcessorsProvider = { 1 }
            }
        try {
            assertEquals(0, manager.effectiveWarmupPasses())
            val ran = AtomicInteger(0)
            val started = manager.startWarmupLoop(manager.effectiveWarmupPasses()) { ran.incrementAndGet() }
            assertFalse(started, "Single-core default policy must not spawn a warm-up thread")
            assertFalse(manager.isWarmupInFlight())
            assertEquals(0, ran.get())
            assertEquals(0, manager.completedWarmupPasses())
        } finally {
            manager.close()
        }
    }

    @Test
    fun multiCoreHostUsesDefaultFourPasses() {
        val manager = HeadlessSessionManager()
        try {
            manager.availableProcessorsProvider = { 2 }
            assertEquals(
                HeadlessSessionManager.DEFAULT_HOT_RELOAD_WARMUP_PASSES,
                manager.effectiveWarmupPasses(),
            )
            manager.availableProcessorsProvider = { 8 }
            assertEquals(
                HeadlessSessionManager.DEFAULT_HOT_RELOAD_WARMUP_PASSES,
                manager.effectiveWarmupPasses(),
            )
            manager.hotReloadWarmupEnabled = false
            assertEquals(0, manager.effectiveWarmupPasses())
        } finally {
            manager.close()
        }
    }

    @Test
    fun warmupWaitsForIdleWindowDefersDuringInFlightCallAndResetsAfterCallFinishes() {
        val fakeNowMs = AtomicLong(0L)
        val waitRequests = LinkedBlockingQueue<Long>()
        val manager =
            HeadlessSessionManager().apply {
                availableProcessorsProvider = { 4 }
                hotReloadWarmupIdleMs = 1_000L
                warmupClockNanos = { fakeNowMs.get() * 1_000_000L }
                warmupAwait = { condition, timeoutMs ->
                    waitRequests.put(timeoutMs)
                    condition.await()
                }
            }
        try {
            val passesStarted = AtomicInteger(0)
            val pass0Entered = CountDownLatch(1)
            val allowPass0Finish = CountDownLatch(1)
            val pass1Entered = CountDownLatch(1)

            assertTrue(
                manager.startWarmupLoop(targetPasses = 2) { passIdx ->
                    passesStarted.incrementAndGet()
                    if (passIdx == 0) {
                        pass0Entered.countDown()
                        assertTrue(allowPass0Finish.await(5, TimeUnit.SECONDS))
                    } else if (passIdx == 1) {
                        pass1Entered.countDown()
                    }
                }
            )

            // 1. Immediately after start (t=0): waits full 1000ms idle window, 0 passes started.
            assertEquals(1_000L, waitRequests.poll(5, TimeUnit.SECONDS))
            assertEquals(0, passesStarted.get())

            // 2. Partial idle (t=600ms): waits remaining 400ms, still 0 passes started.
            fakeNowMs.set(600L)
            manager.notifyWarmupStateChanged()
            assertEquals(400L, waitRequests.poll(5, TimeUnit.SECONDS))
            assertEquals(0, passesStarted.get())

            // 3. Tool call starts at t=600ms: waits indefinitely (0ms timeout) while in flight.
            manager.onToolCallStarted()
            assertEquals(0L, waitRequests.poll(5, TimeUnit.SECONDS))

            // 4. Even if clock advances well past idle window while call is in flight, pass must NOT start.
            fakeNowMs.set(5_000L)
            manager.notifyWarmupStateChanged()
            assertEquals(0L, waitRequests.poll(5, TimeUnit.SECONDS))
            assertEquals(0, passesStarted.get())

            // 5. Tool call finishes at t=5000ms: idle window resets to full 1000ms from t=5000ms.
            manager.onToolCallFinished()
            assertEquals(1_000L, waitRequests.poll(5, TimeUnit.SECONDS))
            assertEquals(0, passesStarted.get())

            // 6. 1ms before idle window expires (t=5999ms): still waits 1ms, 0 passes started.
            fakeNowMs.set(5_999L)
            manager.notifyWarmupStateChanged()
            assertEquals(1L, waitRequests.poll(5, TimeUnit.SECONDS))
            assertEquals(0, passesStarted.get())

            // 7. Idle window expires at t=6000ms: pass 0 begins.
            fakeNowMs.set(6_000L)
            manager.notifyWarmupStateChanged()
            assertTrue(pass0Entered.await(5, TimeUnit.SECONDS), "Pass 0 should start once idle")
            assertEquals(1, passesStarted.get())

            // 8. A tool call runs during pass 0 and ends at t=6200ms; pass 1 must wait 1000ms after it.
            manager.onToolCallStarted()
            fakeNowMs.set(6_200L)
            manager.onToolCallFinished()
            allowPass0Finish.countDown()

            assertEquals(1_000L, waitRequests.poll(5, TimeUnit.SECONDS))
            assertEquals(1, passesStarted.get())

            // 9. Advance past idle window after that call (t=7200ms): pass 1 runs and loop finishes.
            fakeNowMs.set(7_200L)
            manager.notifyWarmupStateChanged()
            assertTrue(pass1Entered.await(5, TimeUnit.SECONDS), "Pass 1 should start after idle")
            assertTrue(manager.awaitHotReloadWarmup(5_000L), "Warm-up loop must exit cleanly")
            assertEquals(2, manager.completedWarmupPasses())
            assertFalse(manager.isWarmupInFlight())
        } finally {
            manager.close()
        }
    }

    @Test
    fun idleBackToBackPassesRunWithoutExtraDelayWhenSessionStaysQuiet() {
        val fakeNowMs = AtomicLong(0L)
        val waitRequests = LinkedBlockingQueue<Long>()
        val manager =
            HeadlessSessionManager().apply {
                availableProcessorsProvider = { 4 }
                hotReloadWarmupIdleMs = 1_000L
                warmupClockNanos = { fakeNowMs.get() * 1_000_000L }
                warmupAwait = { condition, timeoutMs ->
                    waitRequests.put(timeoutMs)
                    condition.await()
                }
            }
        try {
            val executed = ArrayList<Int>()
            assertTrue(
                manager.startWarmupLoop(targetPasses = 3) { passIdx ->
                    executed += passIdx
                }
            )
            assertEquals(1_000L, waitRequests.poll(5, TimeUnit.SECONDS))

            fakeNowMs.set(1_000L)
            manager.notifyWarmupStateChanged()

            assertTrue(manager.awaitHotReloadWarmup(5_000L))
            assertEquals(listOf(0, 1, 2), executed)
            assertEquals(3, manager.completedWarmupPasses())
            assertTrue(
                waitRequests.isEmpty(),
                "Subsequent passes must not wait again when no tool call arrived: $waitRequests",
            )
        } finally {
            manager.close()
        }
    }

    @Test
    fun cancelAndCloseWakeWaitingWarmupImmediatelyAndLeaveNoThreadBehind() {
        val fakeNowMs = AtomicLong(0L)
        val waitRequests = LinkedBlockingQueue<Long>()
        val cleanupCalled = AtomicBoolean(false)
        val manager =
            HeadlessSessionManager().apply {
                availableProcessorsProvider = { 4 }
                hotReloadWarmupIdleMs = 60_000L
                warmupClockNanos = { fakeNowMs.get() * 1_000_000L }
                warmupAwait = { condition, timeoutMs ->
                    waitRequests.put(timeoutMs)
                    condition.await()
                }
            }
        try {
            val passesRun = AtomicInteger(0)
            assertTrue(
                manager.startWarmupLoop(
                    targetPasses = 4,
                    onCleanup = { cleanupCalled.set(true) },
                ) {
                    passesRun.incrementAndGet()
                }
            )
            assertEquals(60_000L, waitRequests.poll(5, TimeUnit.SECONDS))

            val thread1 = assertNotNull(manager.activeWarmupThread())
            // Cancel while parked in idle wait: must exit immediately without advancing clock.
            manager.cancelHotReloadWarmup()
            assertTrue(manager.awaitHotReloadWarmup(5_000L), "Cancelled warm-up thread hung")
            thread1.join(5_000L)
            assertFalse(thread1.isAlive, "Cancelled warm-up thread must terminate")
            assertEquals(0, passesRun.get())
            assertEquals(0, manager.completedWarmupPasses())
            assertFalse(manager.isWarmupInFlight())
            assertTrue(cleanupCalled.get(), "Cleanup hook must run on cancellation")

            // Start again and verify close() wakes waiting thread immediately and blocks restarts.
            cleanupCalled.set(false)
            assertTrue(
                manager.startWarmupLoop(
                    targetPasses = 4,
                    onCleanup = { cleanupCalled.set(true) },
                ) {
                    passesRun.incrementAndGet()
                }
            )
            assertEquals(60_000L, waitRequests.poll(5, TimeUnit.SECONDS))
            val thread2 = assertNotNull(manager.activeWarmupThread())

            manager.close()
            assertTrue(manager.awaitHotReloadWarmup(5_000L), "Closed warm-up thread hung")
            thread2.join(5_000L)
            assertFalse(thread2.isAlive, "Warm-up thread must terminate after close()")
            assertEquals(0, passesRun.get())
            assertFalse(manager.isWarmupInFlight())
            assertTrue(cleanupCalled.get(), "Cleanup hook must run on close")
            assertFalse(
                manager.startWarmupLoop(targetPasses = 4) { passesRun.incrementAndGet() },
                "startWarmupLoop must refuse to start after close()",
            )
        } finally {
            manager.close()
        }
    }

    @Test
    fun cancelDuringActivePassPreventsNextPassFromStarting() {
        val fakeNowMs = AtomicLong(1_000L)
        val pass0Entered = CountDownLatch(1)
        val allowPass0Finish = CountDownLatch(1)
        val cleanupCalled = AtomicBoolean(false)
        val passesRun = AtomicInteger(0)
        val manager =
            HeadlessSessionManager().apply {
                availableProcessorsProvider = { 4 }
                hotReloadWarmupIdleMs = 0L
                warmupClockNanos = { fakeNowMs.get() * 1_000_000L }
            }
        try {
            assertTrue(
                manager.startWarmupLoop(
                    targetPasses = 4,
                    onCleanup = { cleanupCalled.set(true) },
                ) { passIdx ->
                    passesRun.incrementAndGet()
                    if (passIdx == 0) {
                        pass0Entered.countDown()
                        assertNotNull(allowPass0Finish.await(5, TimeUnit.SECONDS))
                    }
                }
            )
            assertTrue(pass0Entered.await(5, TimeUnit.SECONDS))
            manager.cancelHotReloadWarmup()
            allowPass0Finish.countDown()

            assertTrue(manager.awaitHotReloadWarmup(5_000L))
            assertEquals(1, passesRun.get(), "No pass after the active one may start after cancel")
            assertEquals(1, manager.completedWarmupPasses())
            assertTrue(cleanupCalled.get())
            assertFalse(manager.isWarmupInFlight())
        } finally {
            manager.close()
        }
    }
}
