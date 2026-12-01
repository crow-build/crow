package crow.system

import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.subscriberCount
import crow.ui.test.TestProcessHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class WorkFakeTest {

    @Test
    fun workAndScheduleValidateConstraintsPeriodicMinimumPayloadAndNamesAtCallSite() {
        // Periodic interval must be >= 15 minutes.
        WorkSchedule.Periodic(15.minutes)
        assertFailsWith<IllegalArgumentException> { WorkSchedule.Periodic(14.minutes) }
        assertFailsWith<IllegalArgumentException> { WorkSchedule.Periodic(Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { WorkSchedule.Periodic((-1).minutes) }

        // Once delay cannot be negative, and expedited cannot have a non-zero delay.
        WorkSchedule.Once(delay = Duration.ZERO, expedited = true)
        WorkSchedule.Once(delay = 10.minutes, expedited = false)
        assertFailsWith<IllegalArgumentException> { WorkSchedule.Once(delay = (-1).seconds) }
        assertFailsWith<IllegalArgumentException> {
            WorkSchedule.Once(delay = 1.seconds, expedited = true)
        }

        // Expedited jobs cannot require charging or batteryNotLow, but network is allowed.
        Work(
            name = "urgent",
            handler = "urgent",
            schedule = WorkSchedule.Once(expedited = true),
            constraints = Constraints(network = Network.Connected),
        )
        assertFailsWith<IllegalArgumentException> {
            Work(
                name = "urgent",
                handler = "urgent",
                schedule = WorkSchedule.Once(expedited = true),
                constraints = Constraints(charging = true),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Work(
                name = "urgent",
                handler = "urgent",
                schedule = WorkSchedule.Once(expedited = true),
                constraints = Constraints(batteryNotLow = true),
            )
        }

        // Blank name / handler rejected.
        assertFailsWith<IllegalArgumentException> { Work(name = "  ", handler = "sync") }
        assertFailsWith<IllegalArgumentException> { Work(name = "sync", handler = "") }

        // 8 KB UTF-8 payload limit enforced at call site.
        Work(name = "ok", handler = "sync", payload = "a".repeat(MAX_PAYLOAD_BYTES))
        assertFailsWith<IllegalArgumentException> {
            Work(name = "too-big", handler = "sync", payload = "a".repeat(MAX_PAYLOAD_BYTES + 1))
        }
        // Multi-byte UTF-8 boundary: 2730 * 3 + 3 = 8193 bytes (> 8192).
        assertFailsWith<IllegalArgumentException> {
            Work(name = "utf8-over", handler = "sync", payload = "中".repeat(2730) + "abc")
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun fakeWorkAutoInstallsOnTestProcessHostSharesClockAndTracksReactiveStatus() {
        TestProcessHost().use { process ->
            val scheduler = process.work
            val fake = assertIs<FakeWork>(scheduler)
            assertSame(fake, process.work)
            assertSame(process.systemClock, fake.clock)

            val statusHistory = ArrayList<WorkStatus>()
            val statusRead = process.work.status("sync")
            runWithOwner(process.owner) {
                effect({ statusRead.value }) { s, _ -> statusHistory += s }
            }
            flush()
            assertEquals(listOf(WorkStatus.Idle), statusHistory)

            val received = ArrayList<String>()
            val gate = CompletableDeferred<WorkResult>()
            process.work.register("sync") { payload ->
                received += payload
                gate.await()
            }

            // Duplicate registration throws.
            assertFailsWith<IllegalArgumentException> {
                process.work.register("sync") { WorkResult.Success }
            }

            process.work.enqueue(
                Work(
                    name = "sync",
                    handler = "sync",
                    payload = "delta-1",
                    schedule = WorkSchedule.Once(delay = 10.minutes),
                )
            )
            assertEquals(0x4352_0000, fake.jobIdFor("sync"))
            assertEquals(listOf(WorkStatus.Idle, WorkStatus.Scheduled), statusHistory)

            // Not due yet at 9 minutes.
            fake.advanceBy(9.minutes)
            assertTrue(received.isEmpty())
            assertEquals(WorkStatus.Scheduled, statusRead.peek())

            // Due at 10 minutes -> enters Running and suspends on gate.
            fake.advanceBy(1.minutes)
            assertEquals(listOf("delta-1"), received)
            assertEquals(WorkStatus.Running, statusRead.peek())

            // Completes with Success -> returns to Idle.
            gate.complete(WorkResult.Success)
            flush()
            assertEquals(WorkStatus.Idle, statusRead.peek())
            assertEquals(
                listOf(WorkStatus.Idle, WorkStatus.Scheduled, WorkStatus.Running, WorkStatus.Idle),
                statusHistory,
            )
            assertTrue(fake.pendingWork.isEmpty())
        }
    }

    @Test
    fun fakeWorkHandlesRetriesWithExponentialBackoffAndPeriodicRuns() {
        TestProcessHost().use { process ->
            val fake = assertIs<FakeWork>(process.work)
            val startMillis = fake.clock.nowMillis
            val onceTimes = ArrayList<Long>()
            var onceAttempts = 0

            process.work.register("flaky") {
                onceTimes += fake.clock.nowMillis - startMillis
                onceAttempts++
                if (onceAttempts < 3) WorkResult.Retry else WorkResult.Success
            }

            process.work.enqueue(
                Work(
                    name = "flaky",
                    handler = "flaky",
                    schedule = WorkSchedule.Once(delay = 10.seconds),
                )
            )

            // Attempt 1 at +10s -> Retry (+30s = +40s)
            // Attempt 2 at +40s -> Retry (+60s = +100s)
            // Attempt 3 at +100s -> Success
            fake.advanceBy(39.seconds)
            assertEquals(listOf(10.seconds.inWholeMilliseconds), onceTimes)
            assertEquals(WorkStatus.Scheduled, process.work.status("flaky").peek())

            fake.advanceBy(1.seconds)
            assertEquals(
                listOf(10.seconds.inWholeMilliseconds, 40.seconds.inWholeMilliseconds),
                onceTimes,
            )

            fake.advanceBy(59.seconds)
            assertEquals(2, onceTimes.size)

            fake.advanceBy(1.seconds)
            assertEquals(
                listOf(
                    10.seconds.inWholeMilliseconds,
                    40.seconds.inWholeMilliseconds,
                    100.seconds.inWholeMilliseconds,
                ),
                onceTimes,
            )
            assertEquals(WorkStatus.Idle, process.work.status("flaky").peek())

            // Periodic job: runs every 6 hours, supports Retry then resumes 6h cadence.
            val periodicTimes = ArrayList<Long>()
            val periodicStart = fake.clock.nowMillis
            var periodicCalls = 0
            process.work.register("nightly") {
                periodicTimes += fake.clock.nowMillis - periodicStart
                periodicCalls++
                if (periodicCalls == 2) WorkResult.Retry else WorkResult.Success
            }
            process.work.enqueue(
                Work(
                    name = "nightly",
                    handler = "nightly",
                    schedule = WorkSchedule.Periodic(every = 6.hours),
                )
            )
            assertEquals(WorkStatus.Scheduled, process.work.status("nightly").peek())

            fake.advanceBy(6.hours)
            assertEquals(listOf(6.hours.inWholeMilliseconds), periodicTimes)
            assertEquals(WorkStatus.Scheduled, process.work.status("nightly").peek())

            // Second tick at +12h returns Retry -> retries at +12h30s -> succeeds -> next tick
            // +18h30s.
            fake.advanceBy(6.hours + 30.seconds)
            assertEquals(
                listOf(
                    6.hours.inWholeMilliseconds,
                    12.hours.inWholeMilliseconds,
                    (12.hours + 30.seconds).inWholeMilliseconds,
                ),
                periodicTimes,
            )
            assertEquals(WorkStatus.Scheduled, process.work.status("nightly").peek())

            fake.advanceBy(6.hours)
            assertEquals(4, periodicTimes.size)
            assertEquals((18.hours + 30.seconds).inWholeMilliseconds, periodicTimes.last())
        }
    }

    @Test
    fun fakeWorkGatesOnConstraintsAndStopsRunningJobWhenConstraintsDrop() {
        TestProcessHost().use { process ->
            val fake = assertIs<FakeWork>(process.work)
            fake.setConstraints(
                network = Network.Connected,
                charging = false,
                batteryNotLow = false,
            )

            var starts = 0
            var cancellations = 0
            var gate = CompletableDeferred<WorkResult>()
            process.work.register("upload") {
                starts++
                try {
                    gate.await()
                } catch (ce: CancellationException) {
                    cancellations++
                    throw ce
                }
            }

            process.work.enqueue(
                Work(
                    name = "upload",
                    handler = "upload",
                    schedule = WorkSchedule.Once(delay = 1.minutes),
                    constraints =
                        Constraints(
                            network = Network.Unmetered,
                            charging = true,
                            batteryNotLow = true,
                        ),
                )
            )

            // Past due time, but constraints not met -> stays Scheduled.
            fake.advanceBy(5.minutes)
            assertEquals(0, starts)
            assertEquals(WorkStatus.Scheduled, process.work.status("upload").peek())

            // Partial satisfaction (still missing batteryNotLow) -> still does not run.
            fake.setConstraints(network = Network.Unmetered, charging = true, batteryNotLow = false)
            assertEquals(0, starts)

            // Satisfy all constraints -> starts immediately!
            fake.setConstraints(batteryNotLow = true)
            assertEquals(1, starts)
            assertEquals(WorkStatus.Running, process.work.status("upload").peek())

            // Drop charging mid-run -> cancels coroutine (like onStopJob) and returns to Scheduled.
            fake.setConstraints(charging = false)
            assertEquals(1, cancellations)
            assertEquals(WorkStatus.Scheduled, process.work.status("upload").peek())

            // Restore charging -> re-runs and finishes!
            gate = CompletableDeferred<WorkResult>()
            fake.setConstraints(charging = true)
            assertEquals(2, starts)
            assertEquals(WorkStatus.Running, process.work.status("upload").peek())

            gate.complete(WorkResult.Success)
            flush()
            assertEquals(WorkStatus.Idle, process.work.status("upload").peek())
        }
    }

    @Test
    fun fakeWorkReplaceSemanticsPreventsStillFinishingOldRunFromOverwritingNewStatus() {
        TestProcessHost().use { process ->
            val fake = assertIs<FakeWork>(process.work)
            val oldFinishGate = CompletableDeferred<Unit>()
            val newPayloads = ArrayList<String>()

            process.work.register("sync") { payload ->
                if (payload == "v1") {
                    withContext(NonCancellable) {
                        oldFinishGate.await()
                    }
                    WorkResult.Success
                } else {
                    newPayloads += payload
                    WorkResult.Success
                }
            }

            process.work.enqueue(Work(name = "sync", handler = "sync", payload = "v1"))
            val id1 = fake.jobIdFor("sync")
            fake.advanceBy(Duration.ZERO)
            assertEquals(WorkStatus.Running, process.work.status("sync").peek())

            // Replace while v1 is still finishing in a NonCancellable block.
            process.work.enqueue(
                Work(
                    name = "sync",
                    handler = "sync",
                    payload = "v2",
                    schedule = WorkSchedule.Once(delay = 5.minutes),
                )
            )
            // Same name reuses the persisted job ID.
            assertEquals(id1, fake.jobIdFor("sync"))
            assertEquals(WorkStatus.Scheduled, process.work.status("sync").peek())

            // Let v1 finish and return Success -> generation guard must NOT overwrite v2's
            // Scheduled status.
            oldFinishGate.complete(Unit)
            flush()
            assertEquals(WorkStatus.Scheduled, process.work.status("sync").peek())
            assertTrue(newPayloads.isEmpty())

            // Advance 5 minutes -> v2 runs and finishes.
            fake.advanceBy(5.minutes)
            assertEquals(listOf("v2"), newPayloads)
            assertEquals(WorkStatus.Idle, process.work.status("sync").peek())
        }
    }

    @Test
    fun fakeWorkStopRunningReschedulesWithBackoffAndSharedClockStepsChainedSchedules() {
        TestProcessHost().use { process ->
            val fake = assertIs<FakeWork>(process.work)
            val t0 = fake.clock.nowMillis
            val runTimes = ArrayList<Long>()
            var cancelled = false
            var firstRun = true
            val gate = CompletableDeferred<WorkResult>()

            process.work.register("stoppable") {
                runTimes += fake.clock.nowMillis - t0
                if (firstRun) {
                    firstRun = false
                    try {
                        gate.await()
                    } catch (ce: CancellationException) {
                        cancelled = true
                        throw ce
                    }
                } else {
                    WorkResult.Success
                }
            }

            process.work.enqueue(Work(name = "job-s", handler = "stoppable"))
            fake.advanceBy(Duration.ZERO)
            assertEquals(WorkStatus.Running, process.work.status("job-s").peek())

            assertTrue(fake.stopRunning("job-s"))
            flush()
            assertTrue(cancelled)
            assertEquals(WorkStatus.Scheduled, process.work.status("job-s").peek())
            assertFalse(fake.stopRunning("job-s"))

            // Not due yet at +29s; re-runs at +30s and finishes.
            fake.advanceBy(29.seconds)
            assertEquals(1, runTimes.size)
            fake.advanceBy(1.seconds)
            assertEquals(listOf(0L, 30.seconds.inWholeMilliseconds), runTimes)
            assertEquals(WorkStatus.Idle, process.work.status("job-s").peek())

            // Shared TestSystemClock: an alarm scheduled at +2m enqueues delayed work (+5m -> +7m).
            val chainLog = ArrayList<String>()
            val chainStart = fake.clock.nowMillis
            process.work.register("from-alarm") { payload ->
                chainLog += "work:$payload@${fake.clock.nowMillis - chainStart}"
                WorkResult.Success
            }
            process.systemClock.scheduleAfter(2.minutes) {
                chainLog += "alarm@${fake.clock.nowMillis - chainStart}"
                process.work.enqueue(
                    Work(
                        name = "chained",
                        handler = "from-alarm",
                        payload = "ok",
                        schedule = WorkSchedule.Once(delay = 5.minutes),
                    )
                )
            }
            fake.advanceBy(10.minutes)
            assertEquals(
                listOf(
                    "alarm@${2.minutes.inWholeMilliseconds}",
                    "work:ok@${7.minutes.inWholeMilliseconds}",
                ),
                chainLog,
            )
        }
    }

    @Test
    fun fakeWorkCancelDebugChecksOrphansProcessRestartAndForceStop() {
        val warnings = ArrayList<String>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, msg, _ ->
            if (level == "W") warnings += msg
        }
        try {
            TestProcessHost(isDebug = true).use { process ->
                val fake = assertIs<FakeWork>(process.work)

                // Debug build fails fast on unregistered handler at enqueue call site.
                assertFailsWith<IllegalStateException> {
                    process.work.enqueue(Work(name = "typo", handler = "missing"))
                }

                // Release build allows enqueueing even if handler isn't registered yet.
                process.setDebug(false)
                process.work.enqueue(Work(name = "orphan-job", handler = "old-v1"))
                assertEquals(WorkStatus.Scheduled, process.work.status("orphan-job").peek())

                // When orphaned job fires: logs warning, cancels job, drops run, status -> Idle.
                fake.advanceBy(Duration.ZERO)
                assertEquals(WorkStatus.Idle, process.work.status("orphan-job").peek())
                assertTrue(fake.pendingWork.isEmpty())
                assertEquals(1, warnings.size)
                assertTrue("old-v1" in warnings.single(), warnings.single())

                // Cancel a running job.
                process.setDebug(true)
                var cancelled = false
                val runGate = CompletableDeferred<WorkResult>()
                process.work.register("sync") {
                    try {
                        runGate.await()
                    } catch (ce: CancellationException) {
                        cancelled = true
                        throw ce
                    }
                }
                process.work.enqueue(Work(name = "sync", handler = "sync"))
                fake.advanceBy(Duration.ZERO)
                assertEquals(WorkStatus.Running, process.work.status("sync").peek())
                process.work.cancel("sync")
                flush()
                assertTrue(cancelled)
                assertEquals(WorkStatus.Idle, process.work.status("sync").peek())
                assertTrue(fake.pendingWork.isEmpty())

                // Simulate cold process restart: running job reverts to Scheduled, persisted
                // delayed job survives!
                val restartGate = CompletableDeferred<WorkResult>()
                process.work.register("in-flight") { restartGate.await() }
                process.work.register("later") { WorkResult.Success }

                process.work.enqueue(Work(name = "in-flight", handler = "in-flight"))
                process.work.enqueue(
                    Work(
                        name = "later",
                        handler = "later",
                        schedule = WorkSchedule.Once(delay = 10.minutes),
                    )
                )
                fake.advanceBy(Duration.ZERO)
                assertEquals(WorkStatus.Running, process.work.status("in-flight").peek())
                assertEquals(WorkStatus.Scheduled, process.work.status("later").peek())

                fake.simulateProcessRestart(forceStop = false)
                // Persisted jobs survive; in-flight reverted to Scheduled; handlers cleared.
                assertEquals(WorkStatus.Scheduled, process.work.status("in-flight").peek())
                assertEquals(WorkStatus.Scheduled, process.work.status("later").peek())
                assertEquals(2, fake.pendingWork.size)

                // Re-register only "later" and "in-flight" in the new process entry.
                val afterRestartRuns = ArrayList<String>()
                process.work.register("in-flight") {
                    afterRestartRuns += "in-flight"
                    WorkResult.Success
                }
                process.work.register("later") {
                    afterRestartRuns += "later"
                    WorkResult.Success
                }

                // At-least-once delivery re-runs in-flight immediately on advance, and later at
                // +10m.
                fake.advanceBy(10.minutes)
                assertEquals(listOf("in-flight", "later"), afterRestartRuns)
                assertEquals(WorkStatus.Idle, process.work.status("in-flight").peek())
                assertEquals(WorkStatus.Idle, process.work.status("later").peek())

                // Force-stop clears all persisted jobs and seeds statuses to Idle.
                process.work.enqueue(
                    Work(
                        name = "wiped",
                        handler = "later",
                        schedule = WorkSchedule.Once(delay = 5.minutes),
                    )
                )
                assertEquals(WorkStatus.Scheduled, process.work.status("wiped").peek())
                fake.simulateProcessRestart(forceStop = true)
                assertEquals(WorkStatus.Idle, process.work.status("wiped").peek())
                assertTrue(fake.pendingWork.isEmpty())
            }
        } finally {
            SystemLog.sink = prevSink
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun fakeWorkIsolatesHandlerExceptionsAndCleansUpSubscribersOnClose() {
        val errors = ArrayList<Throwable?>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, _, err ->
            if (level == "E") errors += err
        }
        try {
            val process = TestProcessHost()
            val fake = assertIs<FakeWork>(process.work)
            val statusSignal = process.work.status("boom")
            runWithOwner(process.owner) {
                effect({ statusSignal.value }) { _, _ -> }
            }
            flush()
            assertEquals(1, subscriberCount(statusSignal))

            var siblingRan = false
            process.work.register("boom") { throw IllegalStateException("handler-crash") }
            process.work.register("sibling") {
                siblingRan = true
                WorkResult.Success
            }

            process.work.enqueue(Work(name = "boom", handler = "boom"))
            process.work.enqueue(Work(name = "sibling", handler = "sibling"))
            fake.advanceBy(Duration.ZERO)

            assertEquals(WorkStatus.Idle, statusSignal.peek())
            assertTrue(siblingRan, "SupervisorJob must isolate handler crash from sibling jobs")
            assertEquals(1, errors.size)
            assertEquals("handler-crash", errors.single()?.message)

            process.close()
            assertEquals(0, subscriberCount(statusSignal))
        } finally {
            SystemLog.sink = prevSink
        }
    }
}
