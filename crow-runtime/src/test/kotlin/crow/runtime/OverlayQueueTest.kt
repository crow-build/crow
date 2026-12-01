package crow.runtime

import crow.signals.Crow
import crow.signals.flush
import crow.signals.renderEffect
import crow.signals.root
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Deterministic virtual clock for [OverlayQueueState] tests (no real wall-clock waits). */
private class TestClock {
    private class Waiter(val deadlineMs: Long, val signal: CompletableDeferred<Unit>)

    var nowMs: Long = 0L
        private set

    private val waiters = ArrayList<Waiter>()

    suspend fun delay(duration: Duration) {
        val ms = duration.inWholeMilliseconds
        if (ms <= 0L) return
        val waiter = Waiter(nowMs + ms, CompletableDeferred())
        waiters += waiter
        try {
            waiter.signal.await()
        } finally {
            waiters.remove(waiter)
        }
    }

    fun advanceBy(duration: Duration) {
        val target = nowMs + duration.inWholeMilliseconds
        while (true) {
            val next =
                waiters.filter { it.deadlineMs <= target }.minByOrNull { it.deadlineMs } ?: break
            nowMs = next.deadlineMs
            waiters.remove(next)
            next.signal.complete(Unit)
            flush()
        }
        nowMs = target
        flush()
    }

    val pendingTimerCount: Int
        get() = waiters.size
}

class OverlayQueueTest {
    private val scope = CoroutineScope(Dispatchers.Crow)

    @Test
    fun singleItemShowsAndDismissesWithResult() {
        val queue = OverlayQueueState<String>()
        var result: QueueResult? = null

        val job =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                result = queue.show("Saved", duration = null)
            }
        assertEquals("Saved", queue.current.value)
        assertNull(result)

        queue.dismiss(QueueResult.ActionPerformed)
        flush()

        assertNull(queue.current.value)
        assertEquals(QueueResult.ActionPerformed, result)
        assertTrue(job.isCompleted)
    }

    @Test
    fun dismissOnEmptyQueueIsNoOp() {
        val queue = OverlayQueueState<String>()
        queue.dismiss()
        queue.dismiss(QueueResult.ActionPerformed)
        assertNull(queue.current.value)

        var result: QueueResult? = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            result = queue.show("Next", duration = null)
        }
        assertEquals("Next", queue.current.value)
        assertNull(result)

        queue.dismiss()
        flush()
        assertEquals(QueueResult.Dismissed, result)
        assertNull(queue.current.value)
    }

    @Test
    fun fifoOrderAcrossMultipleCallers() {
        val queue = OverlayQueueState<String>()
        val results = HashMap<String, QueueResult>()

        scope.launch(start = CoroutineStart.UNDISPATCHED) { results["A"] = queue.show("A", null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { results["B"] = queue.show("B", null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { results["C"] = queue.show("C", null) }

        assertEquals("A", queue.current.value)
        assertTrue(results.isEmpty())

        queue.dismiss(QueueResult.Dismissed)
        flush()
        assertEquals("B", queue.current.value)
        assertEquals(mapOf("A" to QueueResult.Dismissed), results)

        queue.dismiss(QueueResult.ActionPerformed)
        flush()
        assertEquals("C", queue.current.value)
        assertEquals(QueueResult.ActionPerformed, results["B"])

        queue.dismiss(QueueResult.Dismissed)
        flush()
        assertNull(queue.current.value)
        assertEquals(QueueResult.Dismissed, results["C"])
    }

    @Test
    fun timeoutCompletesWithTimedOutAndAdvancesQueue() {
        val clock = TestClock()
        val queue = OverlayQueueState<String>(delay = clock::delay)
        val results = HashMap<String, QueueResult>()

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            results["A"] = queue.show("A", 2.seconds)
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            results["B"] = queue.show("B", 3.seconds)
        }

        assertEquals("A", queue.current.value)
        assertEquals(1, clock.pendingTimerCount)

        clock.advanceBy(1999.milliseconds)
        assertEquals("A", queue.current.value)
        assertTrue(results.isEmpty())

        clock.advanceBy(1.milliseconds)
        assertEquals(QueueResult.TimedOut, results["A"])
        assertEquals("B", queue.current.value)
        assertEquals(1, clock.pendingTimerCount)

        clock.advanceBy(2999.milliseconds)
        assertEquals("B", queue.current.value)
        assertNull(results["B"])

        clock.advanceBy(1.milliseconds)
        assertEquals(QueueResult.TimedOut, results["B"])
        assertNull(queue.current.value)
        assertEquals(0, clock.pendingTimerCount)
    }

    @Test
    fun dismissBeforeTimeoutCancelsTimer() {
        val clock = TestClock()
        val queue = OverlayQueueState<String>(delay = clock::delay)
        var firstResult: QueueResult? = null
        var secondResult: QueueResult? = null

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            firstResult = queue.show("A", 4.seconds)
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            secondResult = queue.show("B", 10.seconds)
        }

        clock.advanceBy(1.seconds)
        queue.dismiss(QueueResult.ActionPerformed)
        flush()

        assertEquals(QueueResult.ActionPerformed, firstResult)
        assertEquals("B", queue.current.value)
        assertEquals(1, clock.pendingTimerCount)

        // Advancing past A's original 4s deadline must not dismiss B.
        clock.advanceBy(5.seconds)
        assertEquals("B", queue.current.value)
        assertNull(secondResult)

        clock.advanceBy(5.seconds)
        assertEquals(QueueResult.TimedOut, secondResult)
        assertNull(queue.current.value)
        assertEquals(0, clock.pendingTimerCount)
    }

    @Test
    fun cancellingQueuedItemRemovesItWithoutDisturbingActive() {
        val queue = OverlayQueueState<String>()
        val results = HashMap<String, QueueResult>()
        var cancelledB = false

        scope.launch(start = CoroutineStart.UNDISPATCHED) { results["A"] = queue.show("A", null) }
        val jobB =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    results["B"] = queue.show("B", null)
                } catch (e: CancellationException) {
                    cancelledB = true
                    throw e
                }
            }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { results["C"] = queue.show("C", null) }

        assertEquals("A", queue.current.value)

        jobB.cancel()
        flush()
        assertTrue(cancelledB)
        assertEquals("A", queue.current.value)

        queue.dismiss()
        flush()
        // B was removed when cancelled, so C is promoted immediately.
        assertEquals("C", queue.current.value)
        assertNull(results["B"])

        queue.dismiss()
        flush()
        assertNull(queue.current.value)
        assertEquals(QueueResult.Dismissed, results["C"])
    }

    @Test
    fun cancellingActiveItemDismissesItAndPromotesNext() {
        val clock = TestClock()
        val queue = OverlayQueueState<String>(delay = clock::delay)
        var cancelledA = false
        var resultB: QueueResult? = null

        val jobA =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    queue.show("A", 4.seconds)
                } catch (e: CancellationException) {
                    cancelledA = true
                    throw e
                }
            }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            resultB = queue.show("B", 3.seconds)
        }

        assertEquals("A", queue.current.value)
        assertEquals(1, clock.pendingTimerCount)

        jobA.cancel()
        flush()

        assertTrue(cancelledA)
        assertEquals("B", queue.current.value)
        assertEquals(1, clock.pendingTimerCount)

        clock.advanceBy(3.seconds)
        assertEquals(QueueResult.TimedOut, resultB)
        assertNull(queue.current.value)
        assertEquals(0, clock.pendingTimerCount)
    }

    @Test
    fun preCancelledCallerDoesNotEnqueueOrChangeCurrent() {
        val queue = OverlayQueueState<String>()
        var threw = false
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    queue.show("Never", 1.seconds)
                } catch (e: CancellationException) {
                    threw = true
                    throw e
                }
            }
        job.cancel()
        flush()

        assertNull(queue.current.value)
        // A pre-cancelled LAZY coroutine doesn't enter its body; also verify ensureActive()
        // directly.
        val activeJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                kotlinx.coroutines.Job().also { it.cancel() }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Job().apply { cancel() }) {
                    assertFailsWith<CancellationException> {
                        queue.show("Never", 1.seconds)
                    }
                    threw = true
                }
            }
        flush()
        assertTrue(activeJob.isCompleted)
        assertNull(queue.current.value)
    }

    @Test
    fun timeoutScalerAppliesDurationAndHasControls() {
        val clock = TestClock()
        val scalerCalls = ArrayList<Pair<Duration, Boolean>>()
        val queue =
            OverlayQueueState<String>(
                timeoutScaler = { duration, hasControls ->
                    scalerCalls += duration to hasControls
                    if (hasControls) duration * 3 else duration * 2
                },
                delay = clock::delay,
            )

        var plainResult: QueueResult? = null
        var actionResult: QueueResult? = null

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            plainResult = queue.show("Plain", 2.seconds, hasControls = false)
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            actionResult = queue.show("WithAction", 2.seconds, hasControls = true)
        }

        // Plain scaled 2s -> 4s
        clock.advanceBy(3999.milliseconds)
        assertEquals("Plain", queue.current.value)
        clock.advanceBy(1.milliseconds)
        assertEquals(QueueResult.TimedOut, plainResult)
        assertEquals("WithAction", queue.current.value)

        // WithAction scaled 2s -> 6s
        clock.advanceBy(5999.milliseconds)
        assertEquals("WithAction", queue.current.value)
        clock.advanceBy(1.milliseconds)
        assertEquals(QueueResult.TimedOut, actionResult)
        assertNull(queue.current.value)

        assertEquals(listOf(2.seconds to false, 2.seconds to true), scalerCalls)
    }

    @Test
    fun timeoutScalerReturningInfiniteDisablesTimeout() {
        val clock = TestClock()
        val queue =
            OverlayQueueState<String>(
                timeoutScaler = { _, _ -> Duration.INFINITE },
                delay = clock::delay,
            )
        var result: QueueResult? = null

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            result = queue.show("Persistent", 2.seconds, hasControls = true)
        }

        clock.advanceBy(24.hours)
        assertEquals("Persistent", queue.current.value)
        assertNull(result)
        assertEquals(0, clock.pendingTimerCount)

        queue.dismiss(QueueResult.Dismissed)
        flush()
        assertEquals(QueueResult.Dismissed, result)
        assertNull(queue.current.value)
    }

    @Test
    fun infiniteAndNullDurationNeverTimeOutAndSkipScaler() {
        val clock = TestClock()
        var scalerCalls = 0
        val queue =
            OverlayQueueState<String>(
                timeoutScaler = { d, _ ->
                    scalerCalls++
                    d
                },
                delay = clock::delay,
            )

        var r1: QueueResult? = null
        var r2: QueueResult? = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) { r1 = queue.show("NullDur", null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            r2 = queue.show("InfDur", Duration.INFINITE)
        }

        clock.advanceBy(10.hours)
        assertEquals("NullDur", queue.current.value)
        assertEquals(0, clock.pendingTimerCount)

        queue.dismiss()
        flush()
        assertEquals(QueueResult.Dismissed, r1)
        assertEquals("InfDur", queue.current.value)

        clock.advanceBy(10.hours)
        assertEquals("InfDur", queue.current.value)
        assertEquals(0, clock.pendingTimerCount)

        queue.dismiss()
        flush()
        assertEquals(QueueResult.Dismissed, r2)
        assertNull(queue.current.value)
        assertEquals(0, scalerCalls)
    }

    @Test
    fun zeroAndNegativeDurationTimeOutImmediately() {
        val clock = TestClock()
        val queue = OverlayQueueState<String>(delay = clock::delay)
        var r1: QueueResult? = null
        var r2: QueueResult? = null

        scope.launch(start = CoroutineStart.UNDISPATCHED) { r1 = queue.show("Zero", Duration.ZERO) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            r2 = queue.show("Neg", (-500).milliseconds)
        }
        flush()

        assertEquals(QueueResult.TimedOut, r1)
        assertEquals(QueueResult.TimedOut, r2)
        assertNull(queue.current.value)
        assertEquals(0, clock.pendingTimerCount)
    }

    @Test
    fun dismissSpecificItemIgnoresStaleAndRemovesQueued() {
        val queue = OverlayQueueState<String>()
        val results = HashMap<String, QueueResult>()

        scope.launch(start = CoroutineStart.UNDISPATCHED) { results["A"] = queue.show("A", null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { results["B"] = queue.show("B", null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { results["C"] = queue.show("C", null) }

        // Dismiss queued C before it ever shows.
        queue.dismiss("C", QueueResult.ActionPerformed)
        flush()
        assertEquals(QueueResult.ActionPerformed, results["C"])
        assertEquals("A", queue.current.value)

        // Dismiss A, promoting B.
        queue.dismiss("A", QueueResult.Dismissed)
        flush()
        assertEquals(QueueResult.Dismissed, results["A"])
        assertEquals("B", queue.current.value)

        // A stale dismiss for A must not dismiss B.
        queue.dismiss("A", QueueResult.Dismissed)
        flush()
        assertEquals("B", queue.current.value)
        assertNull(results["B"])

        queue.dismiss("B", QueueResult.Dismissed)
        flush()
        assertEquals(QueueResult.Dismissed, results["B"])
        assertNull(queue.current.value)
    }

    @Test
    fun reactiveObserversSeeEveryTransitionIncludingDistinctEqualItems() {
        data class Message(val text: String)

        val queue = OverlayQueueState<Message>()
        val seen = ArrayList<Message?>()

        val owner = root {
            renderEffect({ queue.current.value }) { value, _ ->
                seen += value
            }
        }
        try {
            val first = Message("Copied")
            val second = Message("Copied")

            scope.launch(start = CoroutineStart.UNDISPATCHED) { queue.show(first, null) }
            flush()
            scope.launch(start = CoroutineStart.UNDISPATCHED) { queue.show(second, null) }
            flush()

            queue.dismiss()
            flush()

            queue.dismiss()
            flush()

            assertEquals(4, seen.size)
            assertNull(seen[0])
            assertTrue(seen[1] === first)
            assertTrue(seen[2] === second)
            assertNull(seen[3])
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun reentrantDismissFromObserverWorksCleanly() {
        val queue = OverlayQueueState<String>()
        var resultA: QueueResult? = null
        var resultB: QueueResult? = null

        val owner = root {
            renderEffect({ queue.current.value }) { value, _ ->
                if (value == "AutoDismiss") {
                    queue.dismiss(QueueResult.ActionPerformed)
                }
            }
        }
        try {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                resultA = queue.show("AutoDismiss", 5.seconds)
            }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                resultB = queue.show("Keep", null)
            }
            flush()

            assertEquals(QueueResult.ActionPerformed, resultA)
            assertEquals("Keep", queue.current.value)
            assertNull(resultB)

            queue.dismiss()
            flush()
            assertEquals(QueueResult.Dismissed, resultB)
            assertNull(queue.current.value)
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun randomOperationsPreserveFifoAndNeverLeakTimers() {
        data class Tracked(
            val id: Int,
            val durationMs: Long?,
            var job: kotlinx.coroutines.Job? = null,
            var result: QueueResult? = null,
            var cancelled: Boolean = false,
            var shownAtMs: Long? = null,
        )

        repeat(100) { seed ->
            val rng = Random(seed)
            val clock = TestClock()
            val queue = OverlayQueueState<Tracked>(delay = clock::delay)
            val model = ArrayDeque<Tracked>()
            var nextId = 0

            fun syncModelTimeouts() {
                // Verify active head matches model.
                assertEquals(model.firstOrNull(), queue.current.value, "seed=$seed")
            }

            repeat(40) {
                val op = rng.nextInt(5)
                when (op) {
                    0,
                    1 -> {
                        // Enqueue a new item (with or without timeout).
                        val dur = if (rng.nextBoolean()) (rng.nextInt(1, 6) * 500L) else null
                        val item = Tracked(nextId++, dur)
                        model.addLast(item)
                        if (model.size == 1) item.shownAtMs = clock.nowMs
                        item.job =
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    item.result = queue.show(item, dur?.milliseconds)
                                } catch (e: CancellationException) {
                                    item.cancelled = true
                                    throw e
                                }
                            }
                        flush()
                    }
                    2 -> {
                        // Dismiss current item.
                        val res =
                            if (rng.nextBoolean()) QueueResult.Dismissed
                            else QueueResult.ActionPerformed
                        val head = model.removeFirstOrNull()
                        queue.dismiss(res)
                        flush()
                        if (head != null) {
                            assertEquals(res, head.result, "seed=$seed id=${head.id}")
                        }
                        model.firstOrNull()?.let { it.shownAtMs = clock.nowMs }
                    }
                    3 -> {
                        // Cancel a random item in the model (either active or queued).
                        if (model.isNotEmpty()) {
                            val idx = rng.nextInt(model.size)
                            val target = model.removeAt(idx)
                            target.job?.cancel()
                            flush()
                            assertTrue(target.cancelled, "seed=$seed id=${target.id}")
                            assertNull(target.result, "seed=$seed id=${target.id}")
                            if (idx == 0) {
                                model.firstOrNull()?.let { it.shownAtMs = clock.nowMs }
                            }
                        }
                    }
                    4 -> {
                        // Advance clock by a step; drain any model items whose deadlines pass.
                        val step = rng.nextInt(1, 5) * 500L
                        val targetTime = clock.nowMs + step
                        while (true) {
                            val head = model.firstOrNull() ?: break
                            val dur = head.durationMs ?: break
                            val deadline = (head.shownAtMs ?: clock.nowMs) + dur
                            if (deadline > targetTime) break
                            clock.advanceBy((deadline - clock.nowMs).milliseconds)
                            model.removeFirst()
                            assertEquals(
                                QueueResult.TimedOut,
                                head.result,
                                "seed=$seed id=${head.id}",
                            )
                            model.firstOrNull()?.let { it.shownAtMs = clock.nowMs }
                        }
                        if (targetTime > clock.nowMs) {
                            clock.advanceBy((targetTime - clock.nowMs).milliseconds)
                        }
                    }
                }
                syncModelTimeouts()
            }

            // Drain remaining items.
            while (model.isNotEmpty()) {
                val head = model.removeFirst()
                queue.dismiss(QueueResult.Dismissed)
                flush()
                assertEquals(QueueResult.Dismissed, head.result, "seed=$seed drain id=${head.id}")
            }
            assertNull(queue.current.value, "seed=$seed end")
            assertEquals(0, clock.pendingTimerCount, "seed=$seed leaked timer")
        }
    }
}
