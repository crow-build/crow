package crow.system

import crow.runtime.ProcessHost
import crow.signals.Disposable
import crow.signals.Read
import crow.signals.Signal
import crow.signals.externalSignal
import crow.signals.flush
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Deterministic in-memory [WorkScheduler] test double (`SYSTEM.md` "Testing").
 *
 * Installed automatically on non-Android [ProcessHost] instances (such as `TestProcessHost`) when
 * [ProcessHost.work] is read. Shares the host's [TestSystemClock] (`clock`) with other
 * `crow-system` fakes so cross-capability chains (for example, an alarm handler that enqueues
 * delayed work) advance together in exact chronological order.
 *
 * Simulated device constraints default to all-satisfied ([Network.Unmetered], `charging = true`,
 * `batteryNotLow = true`) so tests that do not focus on constraints can simply call [advanceBy].
 * Call [setConstraints] to withhold or restore constraints, [stopRunning] to simulate an OS
 * `onStopJob` interruption, and [simulateProcessRestart] to test cold process death (keeping
 * persisted jobs) or `am force-stop` (dropping all persisted jobs).
 *
 * @param process Host process whose `systemScope`, `isDebug`, and shared [TestSystemClock] drive
 *   job execution.
 * @param clock Shared fake clock (defaults to [process]'s shared `TestSystemClock`).
 */
public class FakeWork(
    private val process: ProcessHost,
    public val clock: TestSystemClock = process.systemClock,
) : WorkScheduler, AutoCloseable {

    private class PendingJob(
        val work: Work,
        val jobId: Int,
        val generation: Long,
        var nextDueMillis: Long,
        var retryAttempt: Int = 0,
        var running: Boolean = false,
        var timer: Disposable? = null,
    )

    private class ActiveRun(
        val job: PendingJob,
        val generation: Long,
        val processEpoch: Long,
        var coroutine: Job? = null,
        @Volatile var stopped: Boolean = false,
    )

    private val lock = Any()
    private var handlers = HandlerRegistry<String, WorkResult>("work")
    private var nextId: Int = WorkIdStore.BASE_JOB_ID
    private var nextGeneration: Long = 1L
    private var processEpoch: Long = 0L

    private val persistedIds = LinkedHashMap<String, Int>()
    private val currentGenerations = HashMap<String, Long>()
    private val pendingJobs = LinkedHashMap<String, PendingJob>()
    private val activeRuns = HashMap<String, ActiveRun>()
    private val statuses = HashMap<String, Signal<WorkStatus>>()

    private var currentNetwork: Network = Network.Unmetered
    private var currentCharging: Boolean = true
    private var currentBatteryNotLow: Boolean = true

    /** Snapshot of all currently pending or running [Work] requests. */
    public val pendingWork: List<Work>
        get() = synchronized(lock) { pendingJobs.values.map { it.work } }

    /**
     * Returns the persisted integer job ID assigned to [name] (starting at `0x4352_0000`), or
     * `null` if [name] has never been enqueued.
     */
    public fun jobIdFor(name: String): Int? = synchronized(lock) { persistedIds[name] }

    override fun register(name: String, handler: suspend (String) -> WorkResult) {
        val reg = synchronized(lock) { handlers }
        reg.register(name, handler)
    }

    override fun enqueue(work: Work) {
        val reg = synchronized(lock) { handlers }
        reg.checkRegisteredInDebug(process, work.handler, "work.enqueue")

        val now = clock.nowMillis
        val dueMillis =
            when (val schedule = work.schedule) {
                is WorkSchedule.Once -> now + schedule.delay.inWholeMilliseconds
                is WorkSchedule.Periodic -> now + schedule.every.inWholeMilliseconds
            }

        val previousCoroutine: Job?
        val previousTimer: Disposable?
        val entry: PendingJob
        synchronized(lock) {
            val jobId = persistedIds.getOrPut(work.name) { nextId++ }
            val generation = nextGeneration++
            currentGenerations[work.name] = generation

            val prevJob = pendingJobs.remove(work.name)
            previousTimer = prevJob?.timer
            prevJob?.timer = null

            val prevRun = activeRuns.remove(work.name)
            prevRun?.stopped = true
            previousCoroutine = prevRun?.coroutine

            entry =
                PendingJob(
                    work = work,
                    jobId = jobId,
                    generation = generation,
                    nextDueMillis = dueMillis,
                )
            pendingJobs[work.name] = entry
        }

        previousTimer?.dispose()
        previousCoroutine?.cancel()

        scheduleTimerFor(entry)
        updateStatus(work.name, WorkStatus.Scheduled)
    }

    override fun cancel(name: String) {
        require(name.isNotBlank()) { "Work name must not be blank" }
        val timerToDispose: Disposable?
        val coroutineToCancel: Job?
        synchronized(lock) {
            currentGenerations[name] = nextGeneration++
            val prevJob = pendingJobs.remove(name)
            timerToDispose = prevJob?.timer
            prevJob?.timer = null

            val prevRun = activeRuns.remove(name)
            prevRun?.stopped = true
            coroutineToCancel = prevRun?.coroutine
        }
        timerToDispose?.dispose()
        coroutineToCancel?.cancel()
        updateStatus(name, WorkStatus.Idle)
    }

    override fun status(name: String): Read<WorkStatus> {
        require(name.isNotBlank()) { "Work name must not be blank" }
        return statusSignal(name)
    }

    /**
     * Advances the shared [clock] by [duration] and flushes `Dispatchers.Crow` so due jobs (and any
     * retries or periodic runs falling inside [duration]) execute in chronological order.
     */
    public fun advanceBy(duration: Duration) {
        clock.advanceBy(duration)
        flush()
    }

    /**
     * Updates the simulated device constraints.
     *
     * - Any currently `Running` job whose constraints are no longer met is stopped like Android's
     *   `CrowJobService.onStopJob`: its coroutine is cancelled and its status returns to
     *   [WorkStatus.Scheduled] until constraints are satisfied again.
     * - Any already-due `Scheduled` job whose constraints are now satisfied starts immediately.
     */
    public fun setConstraints(
        network: Network = currentNetwork,
        charging: Boolean = currentCharging,
        batteryNotLow: Boolean = currentBatteryNotLow,
    ) {
        val toStop = ArrayList<ActiveRun>()
        val dueToStart = ArrayList<PendingJob>()
        val now = clock.nowMillis

        synchronized(lock) {
            currentNetwork = network
            currentCharging = charging
            currentBatteryNotLow = batteryNotLow

            val runSnapshot = activeRuns.values.toList()
            for (run in runSnapshot) {
                if (!constraintsSatisfiedLocked(run.job.work.constraints)) {
                    run.stopped = true
                    activeRuns.remove(run.job.work.name)
                    run.job.running = false
                    run.job.nextDueMillis = now
                    toStop += run
                }
            }

            for (job in pendingJobs.values) {
                if (
                    !job.running &&
                        job.nextDueMillis <= now &&
                        constraintsSatisfiedLocked(job.work.constraints)
                ) {
                    dueToStart += job
                }
            }
        }

        for (run in toStop) {
            run.coroutine?.cancel()
            updateStatusIfCurrent(run.job.work.name, run.generation, WorkStatus.Scheduled)
        }
        for (job in dueToStart) {
            tryStartJob(job)
        }
        if (toStop.isNotEmpty() || dueToStart.isNotEmpty()) {
            flush()
        }
    }

    /**
     * Simulates Android calling `CrowJobService.onStopJob` on a currently running job named [name]
     * (for example, due to quota or timeout). Cancels its coroutine, resets its status to
     * [WorkStatus.Scheduled], and reschedules it with backoff.
     *
     * @return `true` if a running job named [name] was stopped, `false` otherwise.
     */
    public fun stopRunning(name: String): Boolean {
        require(name.isNotBlank()) { "Work name must not be blank" }
        val run: ActiveRun
        val nextDue: Long
        synchronized(lock) {
            run = activeRuns.remove(name) ?: return false
            run.stopped = true
            run.job.running = false
            val backoff = retryBackoffFor(run.job)
            run.job.retryAttempt++
            nextDue = clock.nowMillis + backoff.inWholeMilliseconds
            run.job.nextDueMillis = nextDue
        }
        run.coroutine?.cancel()
        scheduleTimerFor(run.job)
        updateStatusIfCurrent(name, run.generation, WorkStatus.Scheduled)
        return true
    }

    /**
     * Simulates an OS process death and cold restart (`SYSTEM.md` "Testing").
     *
     * - Cancels all in-flight coroutines without allowing them to overwrite the restarted statuses.
     * - Clears registered handlers so the test re-registers them just like
     *   `CrowApplication.onCreate`.
     * - When [forceStop] is `false` (default), keeps all persisted jobs — including any job that
     *   was `Running` when the process died, resetting it to [WorkStatus.Scheduled] for
     *   at-least-once re-delivery.
     * - When [forceStop] is `true`, clears all persisted jobs just like Android's `am force-stop`,
     *   seeding every status back to [WorkStatus.Idle].
     */
    public fun simulateProcessRestart(forceStop: Boolean = false) {
        val timersToDispose = ArrayList<Disposable>()
        val coroutinesToCancel = ArrayList<Job>()
        val jobsToReschedule = ArrayList<PendingJob>()
        val statusReseed = ArrayList<Pair<Signal<WorkStatus>, WorkStatus>>()

        synchronized(lock) {
            processEpoch++
            handlers = HandlerRegistry("work")

            for (run in activeRuns.values) {
                run.stopped = true
                run.coroutine?.let { coroutinesToCancel += it }
            }
            activeRuns.clear()

            if (forceStop) {
                for (job in pendingJobs.values) {
                    job.timer?.let { timersToDispose += it }
                    job.timer = null
                }
                pendingJobs.clear()
            } else {
                val now = clock.nowMillis
                for (job in pendingJobs.values) {
                    if (job.running) {
                        job.running = false
                        job.nextDueMillis = now
                        job.timer?.let { timersToDispose += it }
                        job.timer = null
                        jobsToReschedule += job
                    }
                }
            }

            for ((name, sig) in statuses) {
                val target =
                    if (pendingJobs.containsKey(name)) WorkStatus.Scheduled else WorkStatus.Idle
                statusReseed += sig to target
            }
        }

        for (timer in timersToDispose) timer.dispose()
        for (coroutine in coroutinesToCancel) coroutine.cancel()
        for (job in jobsToReschedule) scheduleTimerFor(job)
        for ((sig, target) in statusReseed) {
            sig.value = target
        }
        flush()
    }

    override fun close() {
        val timers = ArrayList<Disposable>()
        val coroutines = ArrayList<Job>()
        synchronized(lock) {
            processEpoch++
            for (job in pendingJobs.values) {
                job.timer?.let { timers += it }
                job.timer = null
            }
            for (run in activeRuns.values) {
                run.stopped = true
                run.coroutine?.let { coroutines += it }
            }
            activeRuns.clear()
        }
        for (t in timers) t.dispose()
        for (c in coroutines) c.cancel()
    }

    private fun scheduleTimerFor(entry: PendingJob) {
        val disposable =
            clock.scheduleAt(entry.nextDueMillis) {
                tryStartJob(entry)
            }
        val oldTimer: Disposable?
        val stillPending: Boolean
        synchronized(lock) {
            stillPending = pendingJobs[entry.work.name] === entry
            oldTimer = entry.timer
            entry.timer = if (stillPending) disposable else null
        }
        oldTimer?.dispose()
        if (!stillPending) {
            disposable.dispose()
        }
    }

    private fun tryStartJob(entry: PendingJob) {
        val reg: HandlerRegistry<String, WorkResult>
        val epoch: Long
        var orphanTimer: Disposable? = null
        var isOrphan = false
        var run: ActiveRun? = null

        synchronized(lock) {
            if (pendingJobs[entry.work.name] !== entry) return
            if (currentGenerations[entry.work.name] != entry.generation) return
            if (entry.running) return
            if (entry.nextDueMillis > clock.nowMillis) return
            if (!constraintsSatisfiedLocked(entry.work.constraints)) return

            reg = handlers
            epoch = processEpoch

            // Handle orphans synchronously: log, cancel the job, drop the run.
            if (!reg.isRegistered(entry.work.handler)) {
                pendingJobs.remove(entry.work.name)
                orphanTimer = entry.timer
                entry.timer = null
                isOrphan = true
            } else {
                entry.running = true
                val active =
                    ActiveRun(job = entry, generation = entry.generation, processEpoch = epoch)
                activeRuns[entry.work.name] = active
                run = active
            }
        }

        if (isOrphan) {
            orphanTimer?.dispose()
            SystemLog.warn(
                TAG,
                "Orphaned work handler '${entry.work.handler}' for job '${entry.work.name}' " +
                    "(jobId=${entry.jobId}): no handler registered; cancelling job.",
            )
            updateStatusIfCurrent(entry.work.name, entry.generation, WorkStatus.Idle)
            return
        }

        val activeRun = run ?: return
        updateStatusIfCurrent(entry.work.name, entry.generation, WorkStatus.Running)

        val coroutine =
            process.systemScope.launch {
                try {
                    when (val result = reg.deliver(entry.work.handler, entry.work.payload)) {
                        is DeliveryResult.Orphaned -> completeOrphaned(activeRun)
                        is DeliveryResult.Delivered ->
                            when (result.value) {
                                WorkResult.Success -> completeSuccess(activeRun)
                                WorkResult.Retry -> completeRetry(activeRun)
                            }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    SystemLog.error(
                        TAG,
                        "Work handler '${entry.work.handler}' for job '${entry.work.name}' threw an unhandled exception",
                        t,
                    )
                    completeSuccess(activeRun)
                } finally {
                    synchronized(lock) {
                        if (activeRuns[entry.work.name] === activeRun) {
                            activeRuns.remove(entry.work.name)
                        }
                    }
                }
            }

        synchronized(lock) {
            activeRun.coroutine = coroutine
            if (activeRun.stopped || processEpoch != epoch) {
                coroutine.cancel()
            }
        }
        flush()
    }

    private fun completeOrphaned(run: ActiveRun) {
        val entry = run.job
        val timerToDispose: Disposable?
        val applied: Boolean
        synchronized(lock) {
            if (!isRunCurrentLocked(run)) return
            entry.running = false
            pendingJobs.remove(entry.work.name)
            timerToDispose = entry.timer
            entry.timer = null
            applied = true
        }
        timerToDispose?.dispose()
        if (applied) {
            updateStatusIfCurrent(entry.work.name, run.generation, WorkStatus.Idle)
        }
    }

    private fun completeSuccess(run: ActiveRun) {
        val entry = run.job
        val reschedulePeriodic: Boolean
        val nextStatus: WorkStatus
        val timerToDispose: Disposable?
        synchronized(lock) {
            if (!isRunCurrentLocked(run)) return
            entry.running = false
            entry.retryAttempt = 0
            when (val schedule = entry.work.schedule) {
                is WorkSchedule.Once -> {
                    pendingJobs.remove(entry.work.name)
                    timerToDispose = entry.timer
                    entry.timer = null
                    reschedulePeriodic = false
                    nextStatus = WorkStatus.Idle
                }
                is WorkSchedule.Periodic -> {
                    entry.nextDueMillis = clock.nowMillis + schedule.every.inWholeMilliseconds
                    timerToDispose = null
                    reschedulePeriodic = true
                    nextStatus = WorkStatus.Scheduled
                }
            }
        }
        timerToDispose?.dispose()
        if (reschedulePeriodic) {
            scheduleTimerFor(entry)
        }
        updateStatusIfCurrent(entry.work.name, run.generation, nextStatus)
    }

    private fun completeRetry(run: ActiveRun) {
        val entry = run.job
        synchronized(lock) {
            if (!isRunCurrentLocked(run)) return
            entry.running = false
            val backoff = retryBackoffFor(entry)
            entry.retryAttempt++
            entry.nextDueMillis = clock.nowMillis + backoff.inWholeMilliseconds
        }
        scheduleTimerFor(entry)
        updateStatusIfCurrent(entry.work.name, run.generation, WorkStatus.Scheduled)
    }

    private fun isRunCurrentLocked(run: ActiveRun): Boolean =
        !run.stopped &&
            processEpoch == run.processEpoch &&
            currentGenerations[run.job.work.name] == run.generation &&
            pendingJobs[run.job.work.name] === run.job

    private fun retryBackoffFor(entry: PendingJob): Duration {
        val shift = entry.retryAttempt.coerceAtMost(10)
        val raw = INITIAL_BACKOFF * (1 shl shift)
        return if (raw > MAX_BACKOFF) MAX_BACKOFF else raw
    }

    private fun constraintsSatisfiedLocked(constraints: Constraints): Boolean {
        val networkOk =
            when (constraints.network) {
                Network.None -> true
                Network.Connected ->
                    currentNetwork == Network.Connected || currentNetwork == Network.Unmetered
                Network.Unmetered -> currentNetwork == Network.Unmetered
            }
        if (!networkOk) return false
        if (constraints.charging && !currentCharging) return false
        if (constraints.batteryNotLow && !currentBatteryNotLow) return false
        return true
    }

    private fun statusSignal(name: String): Signal<WorkStatus> =
        synchronized(lock) {
            statuses.getOrPut(name) {
                val initial =
                    when {
                        activeRuns.containsKey(name) -> WorkStatus.Running
                        pendingJobs.containsKey(name) -> WorkStatus.Scheduled
                        else -> WorkStatus.Idle
                    }
                externalSignal(initial)
            }
        }

    private fun updateStatus(name: String, status: WorkStatus) {
        val sig = statusSignal(name)
        sig.value = status
        flush()
    }

    private fun updateStatusIfCurrent(name: String, generation: Long, status: WorkStatus) {
        val sig =
            synchronized(lock) {
                if (currentGenerations[name] != generation) return
                statuses.getOrPut(name) { externalSignal(status) }
            }
        if (synchronized(lock) { currentGenerations[name] != generation }) return
        sig.value = status
        flush()
    }

    private companion object {
        const val TAG = "CrowSystem"
        val INITIAL_BACKOFF: Duration = 30.seconds
        val MAX_BACKOFF: Duration = 5.hours
    }
}
