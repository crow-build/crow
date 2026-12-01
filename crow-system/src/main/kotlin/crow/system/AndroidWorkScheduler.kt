package crow.system

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import crow.runtime.ProcessHost
import crow.signals.Read
import crow.signals.Signal
import crow.signals.externalSignal
import crow.signals.flush
import crow.ui.node.crowProcessHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Android `JobService` entry point for `crow-system` background work (`SYSTEM.md` §2).
 *
 * Declared in `crow-system`'s library manifest as `exported="false"` and guarded by
 * `android.permission.BIND_JOB_SERVICE`. Apps do not subclass or interact with this service
 * directly; schedule and handle background jobs through [ProcessHost.work].
 *
 * Requires a [crow.ui.node.CrowApplication] so process-start handler registration has already run
 * before [onStartJob] delivers a cold-start job. If invoked without a `CrowApplication` host, logs
 * a clear error, cancels the job, and returns `false`.
 */
public class CrowJobService : JobService() {

    /** Internal test hook invoked instead of `JobService.jobFinished` when set in unit tests. */
    internal var jobFinishedHook: ((JobParameters, Boolean) -> Unit)? = null

    internal fun finishJob(params: JobParameters, wantsReschedule: Boolean) {
        val hook = jobFinishedHook
        if (hook != null) {
            hook(params, wantsReschedule)
        } else {
            jobFinished(params, wantsReschedule)
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        val process = crowProcessHost
        if (process == null) {
            SystemLog.error(
                TAG,
                "CrowJobService started without a CrowApplication ProcessHost; cancelling job ${params.jobId}. " +
                    "Configure @CrowApplication or @CrowApp(process = ...) so background work handlers are registered.",
            )
            getSystemService(JobScheduler::class.java)?.cancel(params.jobId)
            return false
        }
        val scheduler = process.work as? AndroidWorkScheduler
        if (scheduler == null) {
            SystemLog.error(
                TAG,
                "CrowJobService expected AndroidWorkScheduler on ProcessHost but found ${process.work::class.java.name}; " +
                    "dropping job ${params.jobId}.",
            )
            return false
        }
        return scheduler.onStartJob(this, params)
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val process = crowProcessHost ?: return false
        val scheduler = process.work as? AndroidWorkScheduler ?: return false
        return scheduler.onStopJob(params)
    }

    internal companion object {
        internal const val TAG = "CrowSystem"
    }
}

/**
 * Android `JobScheduler`-backed [WorkScheduler] implementation.
 *
 * - Maps each unique job name to a persisted integer job ID (`>= 0x4352_0000`) and monotonic
 *   generation counter in [WorkIdStore].
 * - Seeds status signals from [JobScheduler.getPendingJob] on every process start so statuses are
 *   accurate after process death, reboot, and `am force-stop`.
 * - Launches handlers in [ProcessHost.systemScope] (on `Dispatchers.Crow`, supervised).
 * - Guards all status mutations and reschedule decisions by each run's generation number so a
 *   replaced run that is still finishing can never overwrite the replacement's status.
 */
internal class AndroidWorkScheduler
internal constructor(
    private val process: ProcessHost,
    private val context: Context,
    private val jobScheduler: JobScheduler =
        requireNotNull(context.getSystemService(JobScheduler::class.java)) {
            "Android JobScheduler system service is unavailable"
        },
    internal val idStore: WorkIdStore = WorkIdStore(context),
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : WorkScheduler {

    private data class RunKey(
        val jobId: Int,
        val generation: Long,
    )

    private class ActiveRun(
        val name: String,
        val jobId: Int,
        val generation: Long,
        val isPeriodic: Boolean,
        val params: JobParameters,
        val service: CrowJobService,
        var coroutine: Job? = null,
        @Volatile var stoppedBySystem: Boolean = false,
    ) {
        val key: RunKey
            get() = RunKey(jobId, generation)
    }

    private val lock = Any()
    private val handlers = HandlerRegistry<String, WorkResult>("work")
    private val statuses = HashMap<String, Signal<WorkStatus>>()
    private val activeRuns = HashMap<RunKey, ActiveRun>()
    private val activeRunsByName = HashMap<String, ActiveRun>()

    init {
        seedStatusesFromJobScheduler()
    }

    override fun register(name: String, handler: suspend (String) -> WorkResult) {
        handlers.register(name, handler)
    }

    override fun enqueue(work: Work) {
        handlers.checkRegisteredInDebug(process, work.handler, "work.enqueue")
        val entry = idStore.allocateOrAdvance(work.name)
        val jobInfo =
            buildJobInfo(
                context = context,
                jobId = entry.jobId,
                work = work,
                generation = entry.generation,
                sdkInt = sdkInt,
            )
        val scheduled = jobScheduler.schedule(jobInfo) == JobScheduler.RESULT_SUCCESS
        if (!scheduled) {
            SystemLog.error(
                TAG,
                "JobScheduler.schedule failed for work '${work.name}' (jobId=${entry.jobId}).",
            )
            val fallback =
                if (jobScheduler.getPendingJob(entry.jobId) != null) {
                    WorkStatus.Scheduled
                } else {
                    WorkStatus.Idle
                }
            updateStatus(work.name, fallback)
            return
        }
        updateStatus(work.name, WorkStatus.Scheduled)
    }

    override fun cancel(name: String) {
        require(name.isNotBlank()) { "Work name must not be blank" }
        val entry = idStore.advanceGenerationIfPresent(name)
        val activeToCancel =
            synchronized(lock) {
                activeRunsByName.remove(name)?.also { run ->
                    activeRuns.remove(run.key)
                }
            }
        activeToCancel?.coroutine?.cancel()
        if (entry != null) {
            jobScheduler.cancel(entry.jobId)
        }
        updateStatus(name, WorkStatus.Idle)
    }

    override fun status(name: String): Read<WorkStatus> {
        require(name.isNotBlank()) { "Work name must not be blank" }
        return statusSignal(name)
    }

    internal fun onStartJob(service: CrowJobService, params: JobParameters): Boolean {
        val extras = params.extras
        val name = extras.getString(EXTRA_NAME)
        val handlerName = extras.getString(EXTRA_HANDLER)
        val payload = extras.getString(EXTRA_PAYLOAD) ?: ""
        val generation = extras.getLong(EXTRA_GENERATION, -1L)
        val isPeriodic = extras.getBoolean(EXTRA_PERIODIC, false)

        if (name.isNullOrBlank() || handlerName.isNullOrBlank() || generation < 1L) {
            SystemLog.warn(
                TAG,
                "Dropping CrowJobService job ${params.jobId} with missing metadata.",
            )
            jobScheduler.cancel(params.jobId)
            return false
        }

        // Recover mapping if work-ids.bin was cleared while JobScheduler kept the job.
        if (idStore.get(name) == null) {
            idStore.recoverFromPending(name, params.jobId, generation)
        }

        // Drop stale runs whose generation was already superseded by replace() or cancel().
        if (!idStore.isCurrentGeneration(name, generation)) {
            return false
        }

        // Handle orphans synchronously: log, cancel the job, clear status, drop the run.
        if (!handlers.isRegistered(handlerName)) {
            SystemLog.warn(
                TAG,
                "Orphaned work handler '$handlerName' for job '$name' (jobId=${params.jobId}): " +
                    "no handler registered; cancelling job.",
            )
            jobScheduler.cancel(params.jobId)
            updateStatusIfCurrent(name, generation, WorkStatus.Idle)
            return false
        }

        val run =
            ActiveRun(
                name = name,
                jobId = params.jobId,
                generation = generation,
                isPeriodic = isPeriodic,
                params = params,
                service = service,
            )

        synchronized(lock) {
            if (!idStore.isCurrentGeneration(name, generation)) {
                return false
            }
            activeRuns[run.key] = run
            activeRunsByName[name] = run
        }
        updateStatusIfCurrent(name, generation, WorkStatus.Running)

        val coroutine =
            process.systemScope.launch {
                var wantsReschedule = false
                try {
                    when (val result = handlers.deliver(handlerName, payload)) {
                        is DeliveryResult.Orphaned -> {
                            if (idStore.isCurrentGeneration(name, generation)) {
                                jobScheduler.cancel(params.jobId)
                                updateStatusIfCurrent(name, generation, WorkStatus.Idle)
                            }
                            wantsReschedule = false
                        }
                        is DeliveryResult.Delivered -> {
                            when (result.value) {
                                WorkResult.Success -> {
                                    val nextStatus =
                                        if (isPeriodic) WorkStatus.Scheduled else WorkStatus.Idle
                                    updateStatusIfCurrent(name, generation, nextStatus)
                                    wantsReschedule = false
                                }
                                WorkResult.Retry -> {
                                    updateStatusIfCurrent(name, generation, WorkStatus.Scheduled)
                                    wantsReschedule = true
                                }
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    SystemLog.error(
                        TAG,
                        "Work handler '$handlerName' for job '$name' threw an unhandled exception",
                        t,
                    )
                    val nextStatus = if (isPeriodic) WorkStatus.Scheduled else WorkStatus.Idle
                    updateStatusIfCurrent(name, generation, nextStatus)
                    wantsReschedule = false
                } finally {
                    val shouldNotifyJobFinished =
                        synchronized(lock) {
                            if (activeRuns[run.key] === run) {
                                activeRuns.remove(run.key)
                            }
                            if (activeRunsByName[name] === run) {
                                activeRunsByName.remove(name)
                            }
                            !run.stoppedBySystem && idStore.isCurrentGeneration(name, generation)
                        }
                    if (shouldNotifyJobFinished) {
                        runCatching { service.finishJob(params, wantsReschedule) }
                    }
                }
            }

        synchronized(lock) {
            run.coroutine = coroutine
            if (run.stoppedBySystem) {
                coroutine.cancel()
            }
        }
        return true
    }

    internal fun onStopJob(params: JobParameters): Boolean {
        val generation = params.extras.getLong(EXTRA_GENERATION, -1L)
        val key = RunKey(params.jobId, generation)
        val run =
            synchronized(lock) {
                val found = activeRuns.remove(key) ?: return false
                found.stoppedBySystem = true
                if (activeRunsByName[found.name] === found) {
                    activeRunsByName.remove(found.name)
                }
                found
            }

        run.coroutine?.cancel()

        // Only reschedule and set status back to Scheduled if this run is still the current
        // generation (not superseded by cancel() or a replacement enqueue()).
        val stillCurrent = idStore.isCurrentGeneration(run.name, run.generation)
        if (stillCurrent) {
            updateStatusIfCurrent(run.name, run.generation, WorkStatus.Scheduled)
            return true
        }
        return false
    }

    /**
     * Seeds status signals from [JobScheduler.getPendingJob] on process startup so statuses reflect
     * reality after reboots, process death, and `am force-stop` (which clears all jobs).
     */
    private fun seedStatusesFromJobScheduler() {
        val persisted = idStore.snapshot()
        for ((name, entry) in persisted) {
            val pending = jobScheduler.getPendingJob(entry.jobId)
            val initial = if (pending != null) WorkStatus.Scheduled else WorkStatus.Idle
            synchronized(lock) {
                statuses[name] = externalSignal(initial)
            }
        }

        // Also scan allPendingJobs in case work-ids.bin was cleared while persisted jobs survived.
        val serviceClass = CrowJobService::class.java.name
        val allPending = runCatching { jobScheduler.allPendingJobs }.getOrElse { emptyList() }
        for (jobInfo in allPending) {
            if (jobInfo.service.className != serviceClass) continue
            val name = jobInfo.extras.getString(EXTRA_NAME) ?: continue
            val generation = jobInfo.extras.getLong(EXTRA_GENERATION, 1L).coerceAtLeast(1L)
            if (name !in persisted) {
                idStore.recoverFromPending(name, jobInfo.id, generation)
                synchronized(lock) {
                    statuses[name] = externalSignal(WorkStatus.Scheduled)
                }
            }
        }
    }

    private fun statusSignal(name: String): Signal<WorkStatus> =
        synchronized(lock) {
            statuses.getOrPut(name) {
                val entry = idStore.get(name)
                val initial =
                    if (entry != null && jobScheduler.getPendingJob(entry.jobId) != null) {
                        WorkStatus.Scheduled
                    } else {
                        WorkStatus.Idle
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
                if (!idStore.isCurrentGeneration(name, generation)) return
                statuses.getOrPut(name) { externalSignal(status) }
            }
        // Re-check right before writing so a concurrent enqueue/cancel cannot be clobbered.
        if (!idStore.isCurrentGeneration(name, generation)) return
        sig.value = status
        flush()
    }

    internal companion object {
        internal const val TAG = "CrowSystem"
        internal const val EXTRA_NAME = "crow.work.name"
        internal const val EXTRA_HANDLER = "crow.work.handler"
        internal const val EXTRA_PAYLOAD = "crow.work.payload"
        internal const val EXTRA_GENERATION = "crow.work.generation"
        internal const val EXTRA_PERIODIC = "crow.work.periodic"
        internal const val INITIAL_BACKOFF_MILLIS: Long = 30_000L

        internal fun buildJobInfo(
            context: Context,
            jobId: Int,
            work: Work,
            generation: Long,
            sdkInt: Int = Build.VERSION.SDK_INT,
        ): JobInfo {
            val extras =
                PersistableBundle().apply {
                    putString(EXTRA_NAME, work.name)
                    putString(EXTRA_HANDLER, work.handler)
                    putString(EXTRA_PAYLOAD, work.payload)
                    putLong(EXTRA_GENERATION, generation)
                    putBoolean(EXTRA_PERIODIC, work.schedule is WorkSchedule.Periodic)
                }

            val builder =
                JobInfo.Builder(jobId, ComponentName(context, CrowJobService::class.java))
                    .setExtras(extras)
                    .setPersisted(true)
                    .setRequiredNetworkType(
                        when (work.constraints.network) {
                            Network.None -> JobInfo.NETWORK_TYPE_NONE
                            Network.Connected -> JobInfo.NETWORK_TYPE_ANY
                            Network.Unmetered -> JobInfo.NETWORK_TYPE_UNMETERED
                        }
                    )
                    .setRequiresCharging(work.constraints.charging)
                    .setRequiresBatteryNotLow(work.constraints.batteryNotLow)

            when (val schedule = work.schedule) {
                is WorkSchedule.Once -> {
                    builder.setBackoffCriteria(
                        INITIAL_BACKOFF_MILLIS,
                        JobInfo.BACKOFF_POLICY_EXPONENTIAL,
                    )
                    val delayMillis = schedule.delay.inWholeMilliseconds
                    if (delayMillis > 0L) {
                        builder.setMinimumLatency(delayMillis)
                    }
                    if (schedule.expedited && sdkInt >= Build.VERSION_CODES.S) {
                        builder.setExpedited(true)
                    }
                }
                is WorkSchedule.Periodic -> {
                    // JobInfo rejects a start delay on a periodic job. Its retries use
                    // JobScheduler's
                    // default backoff, which is already 30 s exponential.
                    builder.setPeriodic(schedule.every.inWholeMilliseconds)
                }
            }

            return builder.build()
        }
    }
}
