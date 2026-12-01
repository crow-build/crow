package crow.system

import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Read
import crow.ui.node.androidContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Network connectivity requirement for a [Work] request.
 *
 * Maps directly to Android's `JobInfo.NETWORK_TYPE_*` constants.
 */
public enum class Network {
    /** No network connectivity is required. */
    None,

    /** Any working network connection is required (Wi-Fi, cellular, Ethernet, etc.). */
    Connected,

    /** An unmetered network connection (typically Wi-Fi) is required. */
    Unmetered,
}

/**
 * Execution constraints that must be met before Android runs a scheduled [Work] job.
 *
 * Note that Android forbids combining [charging] or [batteryNotLow] with an expedited
 * [WorkSchedule.Once] job (`expedited = true`); [Work] enforces this at the call site.
 *
 * @property network Network connectivity requirement (defaults to [Network.None]).
 * @property charging Whether the device must be plugged in and charging (defaults to `false`).
 * @property batteryNotLow Whether the device battery must not be in a low state (defaults to
 *   `false`).
 */
public data class Constraints(
    public val network: Network = Network.None,
    public val charging: Boolean = false,
    public val batteryNotLow: Boolean = false,
)

/**
 * Scheduling policy for background [Work].
 *
 * [Once] and [Periodic] are separate types because Android's `JobInfo` rejects periodic jobs with a
 * start delay (`setMinimumLatency`) or a custom backoff policy (`setBackoffCriteria`).
 */
public sealed interface WorkSchedule {
    /**
     * Runs once after an optional [delay].
     *
     * Set [expedited] to `true` for urgent background work on API 31+ (for example, as a fallback
     * when foreground work is not allowed from the background). On API 26–30, [expedited] runs as a
     * regular immediate job. Expedited jobs cannot declare a non-zero [delay] or `charging` /
     * `batteryNotLow` constraints.
     *
     * @property delay Minimum delay before the job becomes eligible to run (must not be negative).
     * @property expedited Requests an expedited `JobScheduler` job on API 31+.
     * @throws IllegalArgumentException if [delay] is negative, or if [expedited] is `true` with a
     *   non-zero [delay].
     */
    public data class Once(
        public val delay: Duration = Duration.ZERO,
        public val expedited: Boolean = false,
    ) : WorkSchedule {
        init {
            require(!delay.isNegative()) {
                "WorkSchedule.Once delay must not be negative: $delay"
            }
            require(!(expedited && delay > Duration.ZERO)) {
                "An expedited WorkSchedule.Once job cannot have a delay ($delay)"
            }
        }
    }

    /**
     * Runs repeatedly with interval [every].
     *
     * Android `JobScheduler` enforces a minimum periodic interval of 15 minutes
     * ([MIN_PERIODIC_INTERVAL]); shorter intervals fail immediately at the call site.
     *
     * @property every Repetition interval, at least [MIN_PERIODIC_INTERVAL] (15 minutes).
     * @throws IllegalArgumentException if [every] is shorter than [MIN_PERIODIC_INTERVAL].
     */
    public data class Periodic(public val every: Duration) : WorkSchedule {
        init {
            require(every >= MIN_PERIODIC_INTERVAL) {
                "WorkSchedule.Periodic interval must be at least $MIN_PERIODIC_INTERVAL (was $every)"
            }
        }
    }

    public companion object {
        /** Minimum interval allowed by Android `JobScheduler` for periodic jobs (15 minutes). */
        public val MIN_PERIODIC_INTERVAL: Duration = 15.minutes
    }
}

/** Outcome returned by a background work handler registered via [WorkScheduler.register]. */
public enum class WorkResult {
    /**
     * The run finished cleanly. A [WorkSchedule.Once] job transitions to [WorkStatus.Idle]; a
     * [WorkSchedule.Periodic] job returns to [WorkStatus.Scheduled] for its next interval.
     */
    Success,

    /**
     * The run could not finish and should be retried later.
     *
     * On [WorkSchedule.Once] jobs, `JobScheduler` backs off exponentially starting from 30 seconds.
     * On [WorkSchedule.Periodic] jobs, `JobScheduler` reschedules using its default periodic
     * backoff via `jobFinished(params, wantsReschedule = true)`.
     */
    Retry,
}

/** Reactive lifecycle state of a named background job exposed by [WorkScheduler.status]. */
public enum class WorkStatus {
    /** No job with this name is currently scheduled or running. */
    Idle,

    /** A job with this name is queued in the scheduler awaiting its schedule or constraints. */
    Scheduled,

    /** A job with this name is currently executing its registered handler. */
    Running,
}

/**
 * Description of a named background job to schedule via [WorkScheduler.enqueue].
 *
 * Enqueueing a [Work] with the same [name] as an existing job replaces it. [payload] is limited to
 * 8 KB (8,192 bytes) of UTF-8 and checked immediately on construction.
 *
 * @property name Unique job name within the app (must not be blank). Re-enqueueing replaces the
 *   existing job of the same name.
 * @property handler Name of the handler registered via [WorkScheduler.register] at process start
 *   (must not be blank).
 * @property payload Optional string payload passed to the handler (at most 8,192 UTF-8 bytes).
 * @property schedule When and how often the job runs (defaults to immediate [WorkSchedule.Once]).
 * @property constraints Execution constraints required before the job runs.
 * @throws IllegalArgumentException if [name] or [handler] is blank, if [payload] exceeds 8 KB of
 *   UTF-8, or if an expedited job specifies `charging` or `batteryNotLow` constraints.
 */
public data class Work(
    public val name: String,
    public val handler: String,
    public val payload: String = "",
    public val schedule: WorkSchedule = WorkSchedule.Once(),
    public val constraints: Constraints = Constraints(),
) {
    init {
        require(name.isNotBlank()) { "Work name must not be blank" }
        require(handler.isNotBlank()) { "Work handler must not be blank" }
        checkPayloadSize(payload, label = "Work payload")
        if (schedule is WorkSchedule.Once && schedule.expedited) {
            require(!constraints.charging && !constraints.batteryNotLow) {
                "An expedited Work job cannot require charging or batteryNotLow constraints"
            }
        }
    }
}

/**
 * Process-scoped background work scheduler backed by Android's `JobScheduler` (`SYSTEM.md` §2).
 *
 * Reach this capability through [ProcessHost.work]. On a `CrowApplication`-backed Android process
 * it schedules persisted `JobInfo` jobs handled by [CrowJobService]; on a non-Android [ProcessHost]
 * (such as `TestProcessHost`) it automatically uses [FakeWork].
 */
public interface WorkScheduler {
    /**
     * Registers a named background work [handler] at process start (inside `@CrowApplication` or
     * your `@CrowApp(process = ...)` entry) so cold process wake-ups can deliver persisted jobs.
     *
     * **Idempotency (at-least-once delivery):** Android guarantees at-least-once delivery for
     * scheduled jobs; a job may execute again after a crash, process kill, or `onStopJob`
     * interruption mid-run. Handlers must therefore be idempotent.
     *
     * **Threading:** Handlers start on `Dispatchers.Crow` (the reactive graph / UI thread), so they
     * may read and write signals directly. Move any disk, network, or heavy CPU work to
     * `Dispatchers.IO` or `Dispatchers.Default` (via `withContext`) so you do not drop frames or
     * block cancellation when Android stops a job.
     *
     * @param name Unique handler name (must not be blank). Registering the same name twice throws
     *   [IllegalArgumentException].
     * @param handler Suspending callback receiving [Work.payload] and returning [WorkResult].
     * @throws IllegalArgumentException if [name] is blank or already registered.
     */
    public fun register(name: String, handler: suspend (String) -> WorkResult)

    /**
     * Schedules [work] for background execution, replacing any existing pending or running job with
     * the same [Work.name].
     *
     * **System limits and timing:** Android caps an app at roughly 100 scheduled jobs (and 500
     * alarms). App standby buckets, Doze mode, and system quotas can delay non-expedited jobs by
     * hours; exact execution time is always the OS's call. Use [WorkSchedule.Once] with `expedited
     * = true` on API 31+ for urgent background work.
     *
     * In debug builds (`ProcessHost.isDebug`), throws [IllegalStateException] if [Work.handler] has
     * not been registered with [register].
     *
     * @throws IllegalStateException in debug builds when [Work.handler] is not registered.
     */
    public fun enqueue(work: Work)

    /**
     * Cancels any pending or running job with the given [name] and sets its [status] to
     * [WorkStatus.Idle]. No-op if no job with [name] is active.
     *
     * @throws IllegalArgumentException if [name] is blank.
     */
    public fun cancel(name: String)

    /**
     * Returns a reactive [Read] signal reporting the current [WorkStatus] of the job named [name].
     *
     * On Android, statuses are seeded from `JobScheduler.getPendingJob` on every process start so
     * they stay accurate across reboots, process kills, and `am force-stop` (which clears all
     * scheduled jobs).
     *
     * @throws IllegalArgumentException if [name] is blank.
     */
    public fun status(name: String): Read<WorkStatus>
}

/**
 * [ProcessKey] attaching the single [WorkScheduler] capability per [ProcessHost].
 *
 * Tests using `TestProcessHost` receive a [FakeWork] automatically on first read of
 * [ProcessHost.work], or may pre-install a custom instance via `process.put(WorkProcessKey,
 * fakeWork)`.
 */
public val WorkProcessKey: ProcessKey<WorkScheduler> = ProcessKey("crow.system.work")

/**
 * Process-scoped background [WorkScheduler] attached lazily via [WorkProcessKey].
 *
 * Uses Android `JobScheduler` on a `CrowApplication`-hosted process and falls back automatically to
 * [FakeWork] on non-Android hosts such as `TestProcessHost`.
 */
public val ProcessHost.work: WorkScheduler
    get() =
        getOrPut(WorkProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) AndroidWorkScheduler(this, ctx) else FakeWork(this)
        }
