package crow.signals

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** `Owner.coroutineScope` (docs/proposal/OWNER-SCOPE.md): lifetime, re-runs and error routing. */
class OwnerScopeTest {

    @Test
    fun disposingCancelsJobsBeforeCleanupsAndFinallyRunsOnALaterFlush() = reactiveTest {
        val events = ArrayList<String>()
        root { dispose ->
            val job =
                currentCoroutineScope().launch {
                    try {
                        awaitCancellation()
                    } finally {
                        events += "finally"
                    }
                }
            onCleanup { events += "cleanup:cancelled=${job.isCancelled}" }
            flush()
            assertTrue(job.isActive)
            dispose()
        }
        flush()
        assertEquals(listOf("cleanup:cancelled=true", "finally"), events)
    }

    @Test
    fun aDisposedOwnerHandsOutTheSharedCancelledScope() = reactiveTest {
        lateinit var owner: Owner
        root { dispose ->
            owner = currentOwner()!!
            dispose()
        }
        assertSame(CancelledScope, owner.coroutineScope)
        var ran = false
        owner.coroutineScope.launch { ran = true }
        flush()
        assertFalse(ran)
    }

    @Test
    fun reRunningAComputationCancelsThePreviousRunsJobs() = reactiveTest {
        val trigger = signal(0)
        val jobs = ArrayList<Job>()
        // A derived value is an owner while it runs (an effect's run half is not).
        val run = derived {
            trigger.value
            jobs += currentCoroutineScope().launch { awaitCancellation() }
            jobs.size
        }
        effect({ run.value }) { _, _ -> }
        flush()
        trigger.value = 1
        flush()
        assertEquals(2, jobs.size)
        assertTrue(jobs[0].isCancelled, "the first run's job must be cancelled by the re-run")
        assertTrue(jobs[1].isActive, "the current run's job keeps running")
    }

    @Test
    fun aFailureReachesTheNearestBoundaryOnTheGraphThread() = reactiveTest {
        val errors = ArrayList<String>()
        catchErrors({ errors += it.message.orEmpty() }) {
            currentCoroutineScope().launch { error("boom") }
        }
        flush()
        assertEquals(listOf("boom"), errors)
    }

    @Test
    fun anUndispatchedFailureOutsideAFlushStillReachesTheBoundary() = reactiveTest {
        val errors = ArrayList<String>()
        catchErrors({ errors += it.message.orEmpty() }) {
            // Like a click handler: starts and fails right here, with no flush running.
            currentCoroutineScope().launch(start = CoroutineStart.UNDISPATCHED) { error("now") }
        }
        assertEquals(emptyList(), errors, "routed on the graph thread, in a flush, not inline")
        flush()
        assertEquals(listOf("now"), errors)
    }

    @Test
    fun aFailureOffTheGraphThreadIsRoutedBackToIt() = reactiveTest {
        val errors = ArrayList<String>()
        lateinit var job: Job
        catchErrors({ errors += "${it.message}@${Thread.currentThread().name}" }) {
            job = currentCoroutineScope().launch(Dispatchers.IO) { error("io") }
        }
        runBlocking { job.join() }
        flush()
        assertEquals(listOf("io@${Thread.currentThread().name}"), errors)
    }

    @Test
    fun withNoBoundaryTheFailureIsThrownOutOfFlush() = reactiveTest {
        currentCoroutineScope().launch { error("uncaught") }
        val e = assertFailsWith<IllegalStateException> { flush() }
        assertEquals("uncaught", e.message)
    }

    @Test
    fun aFailureFromADisposedOwnerIsUncaughtNotDropped() = reactiveTest {
        val errors = ArrayList<String>()
        catchErrors({ errors += it.message.orEmpty() }) {
            root { dispose ->
                currentCoroutineScope().launch {
                    try {
                        awaitCancellation()
                    } finally {
                        error("from finally")
                    }
                }
                flush()
                dispose()
            }
        }
        val e = assertFailsWith<IllegalStateException> { flush() }
        assertEquals("from finally", e.message)
        assertEquals(emptyList(), errors, "a dead owner has no parent, so no boundary gets it")
    }

    @Test
    fun aDisposedBoundaryNeverReceivesItsOwnLateFailure() = reactiveTest {
        val errors = ArrayList<String>()
        root { dispose ->
            // The scope belongs to the boundary's own owner, which is disposed before the failure.
            catchErrors({ errors += it.message.orEmpty() }) {
                currentCoroutineScope().launch {
                    try {
                        awaitCancellation()
                    } finally {
                        error("late")
                    }
                }
            }
            flush()
            dispose()
        }
        assertFailsWith<IllegalStateException> { flush() }
        assertEquals(emptyList(), errors, "a dead boundary must not receive the failure")
    }

    @Test
    fun aSiblingKeepsRunningAndCancellationIsNotAnError() = reactiveTest {
        val errors = ArrayList<String>()
        lateinit var sibling: Job
        lateinit var cancelled: Job
        catchErrors({ errors += it.message.orEmpty() }) {
            val scope = currentCoroutineScope()
            sibling = scope.launch { awaitCancellation() }
            cancelled = scope.launch { awaitCancellation() }
            scope.launch { error("one") }
        }
        flush()
        cancelled.cancel()
        flush()
        assertEquals(listOf("one"), errors)
        assertTrue(sibling.isActive)
    }

    @Test
    fun aWriteAfterASuspensionIsAppliedInTheFlushThatResumesIt() = reactiveTest {
        val source = signal(0)
        val seen = ArrayList<Int>()
        effect({ source.value }) { value, _ -> seen += value }
        val gate = CompletableDeferred<Unit>()
        currentCoroutineScope().launch {
            gate.await()
            source.value = 1
        }
        flush()
        gate.complete(Unit) // resumes on the graph dispatcher: queued for the next flush
        flush()
        assertEquals(listOf(0, 1), seen)
    }

    @Test
    fun currentCoroutineScopeNeedsAnOwner() {
        resetRuntime()
        assertFailsWith<NoOwnerException> { currentCoroutineScope() }
    }

    /**
     * Random owner trees with jobs, disposed and re-run in random order: no job outlives its owner.
     */
    @Test
    fun noJobOutlivesItsOwnerInRandomTrees() {
        repeat(200) { seed ->
            reactiveTest {
                val random = Random(seed)
                val owners = ArrayList<Pair<Owner, () -> Unit>>()
                val jobsOf = HashMap<Owner, MutableList<Job>>()
                repeat(random.nextInt(2, 12)) {
                    val parent =
                        if (owners.isEmpty() || random.nextBoolean()) null
                        else owners.random(random).first
                    runWithOwner(parent ?: currentOwner()) {
                        root { dispose ->
                            val owner = currentOwner()!!
                            owners += owner to dispose
                            jobsOf[owner] =
                                MutableList(random.nextInt(0, 3)) {
                                    owner.coroutineScope.launch { awaitCancellation() }
                                }
                        }
                    }
                }
                flush()
                repeat(random.nextInt(1, owners.size + 1)) {
                    val (owner, dispose) = owners.random(random)
                    if (random.nextBoolean()) dispose() else owner.disposeChildrenAndCleanups()
                    if (!owner.isDisposed) {
                        jobsOf.getOrPut(owner) { ArrayList() } +=
                            owner.coroutineScope.launch { awaitCancellation() }
                    }
                }
                flush()
                for ((owner, _) in owners) {
                    val jobs = jobsOf[owner].orEmpty()
                    if (owner.isDisposed) {
                        assertTrue(
                            jobs.all { it.isCancelled },
                            "seed $seed: a disposed owner's job survived",
                        )
                    } else {
                        assertTrue(
                            jobs.isEmpty() || jobs.last().isActive,
                            "seed $seed: a live owner's newest job died",
                        )
                    }
                }
            }
        }
    }
}
