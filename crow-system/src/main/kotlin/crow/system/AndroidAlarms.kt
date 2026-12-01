package crow.system

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import crow.runtime.ProcessHost
import crow.signals.Read
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.ui.node.crowProcessHost
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Reason for reconciling the persisted alarm table with [AlarmManager]. */
internal enum class ReconcileReason {
    ProcessStart,
    Boot,
    PackageReplaced,
}

/**
 * Internal descriptor of an alarm delivery claimed synchronously inside
 * [CrowAlarmReceiver.onReceive] before launching the handler coroutine.
 */
internal data class ClaimedAlarmDelivery(
    val name: String,
    val handler: String,
    val payload: String,
    val canStartForeground: Boolean,
)

/**
 * Internal seam over [AlarmManager] for deterministic unit testing of `SecurityException` fallbacks
 * and exact/inexact scheduling without mocking frameworks.
 */
internal interface AlarmScheduler {
    fun canScheduleExactAlarms(): Boolean

    fun setExactAndAllowWhileIdle(type: Int, triggerAtMillis: Long, operation: PendingIntent)

    fun setAndAllowWhileIdle(type: Int, triggerAtMillis: Long, operation: PendingIntent)

    fun cancel(operation: PendingIntent)
}

internal class PlatformAlarmScheduler(private val alarmManager: AlarmManager) : AlarmScheduler {
    override fun canScheduleExactAlarms(): Boolean = alarmManager.canScheduleExactAlarms()

    override fun setExactAndAllowWhileIdle(
        type: Int,
        triggerAtMillis: Long,
        operation: PendingIntent,
    ) {
        alarmManager.setExactAndAllowWhileIdle(type, triggerAtMillis, operation)
    }

    override fun setAndAllowWhileIdle(type: Int, triggerAtMillis: Long, operation: PendingIntent) {
        alarmManager.setAndAllowWhileIdle(type, triggerAtMillis, operation)
    }

    override fun cancel(operation: PendingIntent) {
        alarmManager.cancel(operation)
    }
}

/**
 * Android implementation of [Alarms] backed by [AlarmManager], [CrowAlarmReceiver], and a
 * crash-safe persisted alarm table in `noBackupFilesDir` (`SYSTEM.md` §3).
 */
internal class AndroidAlarms
internal constructor(
    private val process: ProcessHost,
    private val context: Context,
    private val alarmScheduler: AlarmScheduler,
    private val tableStore: AlarmTableStore,
    private val clockMillis: () -> Long,
    private val sdkInt: Int,
) : Alarms, AutoCloseable {
    internal constructor(
        process: ProcessHost,
        context: Context,
    ) : this(
        process = process,
        context = context,
        alarmScheduler =
            PlatformAlarmScheduler(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager),
        tableStore = AlarmTableStore(context),
        clockMillis = System::currentTimeMillis,
        sdkInt = Build.VERSION.SDK_INT,
    )

    private val lock = Any()
    private val registry = HandlerRegistry<AlarmDeliveryInput, Unit>("alarm")
    private val mainLooper: Looper = Looper.getMainLooper()
    private val mainHandler: Handler = Handler(mainLooper)

    @Volatile private var closed: Boolean = false

    @Volatile private var startupReconcileSuperseded: Boolean = false

    private val entries = LinkedHashMap<String, PersistedAlarm>()
    private val armedInThisProcess = HashSet<String>()
    private var nextGeneration: Long = 1L

    /** Shared with `SpecialAccess.ExactAlarms` so the two can never drift (SYSTEM.md §5). */
    private val exactSource: ExactAlarmsAllowedSource =
        process.exactAlarmsAllowedSource.also {
            it.set(queryExactAllowed())
        }

    override val exactAllowed: Read<Boolean>
        get() = exactSource.allowed

    init {
        val loaded = tableStore.load()
        synchronized(lock) {
            nextGeneration = loaded.nextGeneration
            entries.putAll(loaded.entries)
        }
        // Observe foreground transitions so exactAllowed refreshes if the user toggled Settings
        // without the OS terminating the process (SYSTEM.md §3 & §5).
        runWithOwner(process.owner) {
            effect({ process.isForeground.value }) { fg, prev ->
                if (fg && prev == false) {
                    refreshExactPermissionState()
                }
            }
        }
        // Defer startup reconciliation to the next Dispatchers.Crow turn so
        // CrowApplication.onCreate
        // finishes registering all handlers synchronously before reconciliation runs.
        process.systemScope.launch {
            if (!closed && !startupReconcileSuperseded) {
                reconcile(ReconcileReason.ProcessStart)
            }
        }
    }

    override fun register(name: String, handler: suspend AlarmScope.(payload: String) -> Unit) {
        registry.register(name) { input ->
            val scope = AlarmScope(canStartForeground = input.canStartForeground)
            scope.handler(input.payload)
        }
    }

    override fun set(alarm: Alarm) {
        registry.checkRegisteredInDebug(process, alarm.handler, "alarms.set")
        val canExact = refreshExactSignalValue()
        synchronized(lock) {
            val generation = nextGeneration++
            val triggerMillis = alarm.at.toEpochMilli()
            val candidate =
                PersistedAlarm(
                    name = alarm.name,
                    handler = alarm.handler,
                    payload = alarm.payload,
                    atMillis = triggerMillis,
                    generation = generation,
                    exact = canExact,
                    missed = false,
                    scheduledTriggerAtMillis = triggerMillis,
                )
            val armedExact = armInAlarmManager(candidate, allowExact = canExact)
            val stored = candidate.copy(exact = armedExact)
            entries[alarm.name] = stored
            armedInThisProcess.add(alarm.name)
            persistLocked()
        }
    }

    override fun cancel(name: String) {
        require(name.isNotBlank()) { "Alarm name must not be blank" }
        synchronized(lock) {
            val removed = entries.remove(name)
            armedInThisProcess.remove(name)
            cancelPendingIntent(name)
            if (removed != null) {
                persistLocked()
            }
        }
    }

    /**
     * Marks that a boot or package-replace broadcast is explicitly handling reconciliation,
     * avoiding a redundant duplicate startup reconcile pass.
     */
    internal fun markStartupReconcileSuperseded() {
        startupReconcileSuperseded = true
    }

    /**
     * Reconciles the persisted alarm table with [AlarmManager]:
     * - Future alarms are re-armed using the current [exactAllowed] state (upgrading or downgrading
     *   as needed).
     * - Missed alarms (`atMillis <= now`, or already-missed entries whose staggered trigger has
     *   passed) are scheduled spread out (`MISSED_SPREAD_INTERVAL_MS` apart) as inexact alarms with
     *   `missed = true` so each gets its own receiver budget and `canStartForeground = false`.
     */
    internal fun reconcile(reason: ReconcileReason) {
        val now = clockMillis()
        val canExact = refreshExactSignalValue()
        var scheduleGraceRecheck = false
        synchronized(lock) {
            if (entries.isEmpty()) return

            val toProcess =
                entries.values.filter { entry ->
                    when (reason) {
                        ReconcileReason.ProcessStart -> !armedInThisProcess.contains(entry.name)
                        ReconcileReason.Boot,
                        ReconcileReason.PackageReplaced -> true
                    }
                }
            if (toProcess.isEmpty()) return

            val future = ArrayList<PersistedAlarm>()
            val missed = ArrayList<PersistedAlarm>()
            for (entry in toProcess) {
                val due = if (entry.missed) entry.scheduledTriggerAtMillis else entry.atMillis
                if (due <= now) {
                    // During ProcessStart, a recently-due alarm may be the exact broadcast that
                    // just cold-started this process (Application.onCreate runs before
                    // BroadcastReceiver.onReceive). Leave it untouched for a short grace window so
                    // its live delivery keeps exact/canStartForeground intact; recheck after grace.
                    if (
                        reason == ReconcileReason.ProcessStart &&
                            !entry.missed &&
                            now - due < IN_FLIGHT_ALARM_GRACE_MS
                    ) {
                        scheduleGraceRecheck = true
                    } else {
                        missed += entry
                    }
                } else {
                    future += entry
                }
            }

            // Re-arm future alarms (keeping missed alarms inexact if already marked missed).
            for (entry in future) {
                val allowExact = canExact && !entry.missed
                val armedExact = armInAlarmManager(entry, allowExact = allowExact)
                entries[entry.name] = entry.copy(exact = armedExact)
                armedInThisProcess.add(entry.name)
            }

            // Spread out missed alarms chronologically so they are never crammed into one receiver
            // call.
            missed.sortBy { it.atMillis }
            for ((index, entry) in missed.withIndex()) {
                val staggeredAt = now + MISSED_INITIAL_DELAY_MS + index * MISSED_SPREAD_INTERVAL_MS
                val updated =
                    entry.copy(
                        exact = false,
                        missed = true,
                        scheduledTriggerAtMillis = staggeredAt,
                    )
                armInAlarmManager(updated, allowExact = false)
                entries[entry.name] = updated
                armedInThisProcess.add(entry.name)
            }

            if (future.isNotEmpty() || missed.isNotEmpty()) {
                persistLocked()
            }
        }
        if (scheduleGraceRecheck && !closed) {
            mainHandler.postDelayed(
                {
                    if (!closed) {
                        reconcile(ReconcileReason.ProcessStart)
                    }
                },
                IN_FLIGHT_ALARM_GRACE_MS,
            )
        }
    }

    /**
     * Handles `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` and foreground permission
     * checks: refreshes [exactAllowed] and upgrades (on grant) or downgrades (on revoke) every
     * pending non-missed alarm in the persisted table.
     */
    internal fun refreshExactPermissionState() {
        val now = clockMillis()
        val canExact = refreshExactSignalValue()
        synchronized(lock) {
            if (entries.isEmpty()) return
            var changed = false
            for (entry in entries.values.toList()) {
                if (entry.missed || entry.atMillis <= now) continue
                if (entry.exact == canExact && armedInThisProcess.contains(entry.name)) continue
                val armedExact = armInAlarmManager(entry, allowExact = canExact)
                entries[entry.name] = entry.copy(exact = armedExact)
                armedInThisProcess.add(entry.name)
                changed = true
            }
            if (changed) {
                persistLocked()
            }
        }
    }

    /**
     * Synchronously claims an incoming [CrowAlarmReceiver] alarm broadcast before dispatching its
     * suspending handler coroutine.
     *
     * Atomically removes the alarm from the persisted table (enforcing at-most-once firing and
     * preventing a pending startup reconcile from re-arming it) and drops stale generations from
     * replaced or already-cancelled alarms.
     */
    internal fun claimAlarmForDelivery(intent: Intent): ClaimedAlarmDelivery? {
        val name = intent.getStringExtra(EXTRA_ALARM_NAME)
        if (name.isNullOrBlank()) {
            SystemLog.warn(TAG, "Ignoring CrowAlarmReceiver fire intent with missing alarm name.")
            return null
        }
        val intentHandler = intent.getStringExtra(EXTRA_HANDLER).orEmpty()
        val intentPayload = intent.getStringExtra(EXTRA_PAYLOAD).orEmpty()
        val intentGeneration = intent.getLongExtra(EXTRA_GENERATION, -1L)
        val intentExact = intent.getBooleanExtra(EXTRA_EXACT, false)
        val intentMissed = intent.getBooleanExtra(EXTRA_MISSED, false)

        return synchronized(lock) {
            val existing = entries[name]
            if (existing == null) {
                // Not in the persisted table: either already cancelled/fired, or a leftover
                // orphan alarm from an older build. If the handler is unknown, log & cancel its PI.
                cancelPendingIntent(name)
                if (intentHandler.isNotBlank() && !registry.isRegistered(intentHandler)) {
                    ClaimedAlarmDelivery(
                        name = name,
                        handler = intentHandler,
                        payload = intentPayload,
                        canStartForeground = false,
                    )
                } else {
                    null
                }
            } else if (intentGeneration > 0L && existing.generation != intentGeneration) {
                // Stale broadcast from a replaced alarm: leave the newer generation intact.
                null
            } else {
                entries.remove(name)
                armedInThisProcess.remove(name)
                persistLocked()
                val canStartFg = !existing.missed && !intentMissed && existing.exact && intentExact
                ClaimedAlarmDelivery(
                    name = name,
                    handler = existing.handler,
                    payload = existing.payload,
                    canStartForeground = canStartFg,
                )
            }
        }
    }

    /**
     * Executes a previously claimed alarm delivery on `Dispatchers.Crow` with
     * [AlarmForegroundEligibility] installed so both [AlarmScope.canStartForeground] and S5's
     * `foreground.start` observe the exact foreground eligibility.
     */
    internal suspend fun deliverClaimed(delivery: ClaimedAlarmDelivery) {
        val result =
            withContext(AlarmForegroundEligibility.element(delivery.canStartForeground)) {
                registry.deliver(
                    name = delivery.handler,
                    input =
                        AlarmDeliveryInput(
                            payload = delivery.payload,
                            canStartForeground = delivery.canStartForeground,
                        ),
                )
            }
        if (result is DeliveryResult.Orphaned) {
            // Ensure any stray PendingIntent is cancelled and the entry stays dropped.
            synchronized(lock) {
                entries.remove(delivery.name)
                armedInThisProcess.remove(delivery.name)
                cancelPendingIntent(delivery.name)
                persistLocked()
            }
        }
    }

    /** Internal test helper returning a snapshot of persisted pending alarms. */
    internal fun persistedSnapshot(): List<PersistedAlarm> =
        synchronized(lock) {
            entries.values.toList()
        }

    override fun close() {
        closed = true
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun queryExactAllowed(): Boolean {
        if (sdkInt < Build.VERSION_CODES.S) return true
        return runCatching { alarmScheduler.canScheduleExactAlarms() }.getOrDefault(false)
    }

    private fun refreshExactSignalValue(): Boolean {
        val allowed = queryExactAllowed()
        postExactAllowed(allowed)
        return allowed
    }

    private fun postExactAllowed(value: Boolean) {
        if (closed) return
        val apply = Runnable {
            if (closed) return@Runnable
            if (exactSource.allowed.peek() != value) {
                exactSource.set(value)
                flush()
            }
        }
        if (Looper.myLooper() === mainLooper) {
            apply.run()
        } else {
            mainHandler.post(apply)
        }
    }

    private fun armInAlarmManager(entry: PersistedAlarm, allowExact: Boolean): Boolean {
        val wantExact = allowExact && !entry.missed
        if (wantExact) {
            val pi =
                buildPendingIntent(
                    name = entry.name,
                    handler = entry.handler,
                    payload = entry.payload,
                    generation = entry.generation,
                    exact = true,
                    missed = false,
                )
            if (pi != null) {
                try {
                    alarmScheduler.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        entry.scheduledTriggerAtMillis,
                        pi,
                    )
                    return true
                } catch (se: SecurityException) {
                    SystemLog.warn(
                        TAG,
                        "Exact alarm '${entry.name}' denied with SecurityException; falling back to inexact.",
                        se,
                    )
                    postExactAllowed(false)
                }
            }
        }
        val inexactPi =
            buildPendingIntent(
                name = entry.name,
                handler = entry.handler,
                payload = entry.payload,
                generation = entry.generation,
                exact = false,
                missed = entry.missed,
            )
        if (inexactPi != null) {
            alarmScheduler.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                entry.scheduledTriggerAtMillis,
                inexactPi,
            )
        }
        return false
    }

    private fun buildPendingIntent(
        name: String,
        handler: String,
        payload: String,
        generation: Long,
        exact: Boolean,
        missed: Boolean,
        flags: Int = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    ): PendingIntent? {
        val intent =
            Intent(context, CrowAlarmReceiver::class.java).apply {
                action = ACTION_ALARM_FIRE
                data = alarmUri(name)
                putExtra(EXTRA_ALARM_NAME, name)
                putExtra(EXTRA_HANDLER, handler)
                putExtra(EXTRA_PAYLOAD, payload)
                putExtra(EXTRA_GENERATION, generation)
                putExtra(EXTRA_EXACT, exact)
                putExtra(EXTRA_MISSED, missed)
            }
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    private fun cancelPendingIntent(name: String) {
        val intent =
            Intent(context, CrowAlarmReceiver::class.java).apply {
                action = ACTION_ALARM_FIRE
                data = alarmUri(name)
            }
        val existing =
            PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )
        if (existing != null) {
            alarmScheduler.cancel(existing)
            existing.cancel()
        }
    }

    private fun persistLocked() {
        runCatching {
            tableStore.save(
                AlarmTableSnapshot(
                    nextGeneration = nextGeneration,
                    entries = LinkedHashMap(entries),
                )
            )
        }
            .onFailure { err ->
                SystemLog.error(TAG, "Failed to persist crow-system alarm table", err)
            }
    }

    internal companion object {
        private const val TAG = "CrowSystem"
        internal const val ACTION_ALARM_FIRE: String = "crow.system.action.ALARM_FIRE"
        internal const val EXTRA_ALARM_NAME: String = "crow.system.extra.ALARM_NAME"
        internal const val EXTRA_HANDLER: String = "crow.system.extra.ALARM_HANDLER"
        internal const val EXTRA_PAYLOAD: String = "crow.system.extra.ALARM_PAYLOAD"
        internal const val EXTRA_GENERATION: String = "crow.system.extra.ALARM_GENERATION"
        internal const val EXTRA_EXACT: String = "crow.system.extra.ALARM_EXACT"
        internal const val EXTRA_MISSED: String = "crow.system.extra.ALARM_MISSED"

        /**
         * Initial delay before firing the first missed alarm after boot / update / start
         * reconciliation so it runs in its own receiver call rather than inside `BOOT_COMPLETED`.
         */
        internal const val MISSED_INITIAL_DELAY_MS: Long = 1_000L

        /**
         * Spread spacing between consecutive missed alarms so each gets its own 9-second receiver
         * budget instead of cramming all missed alarms into one broadcast call.
         */
        internal const val MISSED_SPREAD_INTERVAL_MS: Long = 10_000L

        /**
         * Grace window during [ReconcileReason.ProcessStart] for an alarm whose trigger instant
         * just passed, so an in-flight exact alarm waking a cold process is not prematurely
         * downgraded to a missed alarm before [CrowAlarmReceiver.onReceive] runs.
         */
        internal const val IN_FLIGHT_ALARM_GRACE_MS: Long = 15_000L

        internal fun alarmUri(name: String): Uri = Uri.parse("crow-alarm://${Uri.encode(name)}")
    }
}

/** Internal input record delivered through [HandlerRegistry]. */
internal data class AlarmDeliveryInput(
    val payload: String,
    val canStartForeground: Boolean,
)

/**
 * Manifest-declared `BroadcastReceiver` for `crow-system` alarms (`SYSTEM.md` §3).
 *
 * Declared automatically in `crow-system`'s library manifest with `android:exported="false"` and
 * `android:directBootAware="false"`. Handles:
 * - Explicit alarm firings (`crow.system.action.ALARM_FIRE`, data URI `crow-alarm://<name>`).
 * - `ACTION_BOOT_COMPLETED` and `ACTION_MY_PACKAGE_REPLACED` to reconcile the persisted alarm table
 *   with `AlarmManager` and spread out any missed alarms.
 * - `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` to refresh [Alarms.exactAllowed] and
 *   upgrade pending alarms to exact on grant.
 *
 * Runs handlers via `goAsync()` with a 9-second timeout budget and always calls `finish()` in a
 * `finally` / completion guard. Not intended to be invoked directly by application code.
 */
public class CrowAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val processHost = context.crowProcessHost
        if (processHost == null) {
            SystemLog.error(
                TAG,
                "CrowAlarmReceiver received '$action' but application is not a CrowApplication; " +
                    "add @CrowApplication or @CrowApp(process = ...) so background wake-ups have a ProcessHost.",
            )
            return
        }
        val alarms = processHost.alarms as? AndroidAlarms
        if (alarms == null) {
            SystemLog.error(
                TAG,
                "CrowAlarmReceiver expected AndroidAlarms on ProcessHost for '$action'.",
            )
            return
        }

        when (action) {
            AndroidAlarms.ACTION_ALARM_FIRE -> {
                val claimed = alarms.claimAlarmForDelivery(intent) ?: return
                runAsyncWithBudget(
                    processHost = processHost,
                    description = "alarm '${claimed.name}'",
                ) {
                    alarms.deliverClaimed(claimed)
                }
            }

            Intent.ACTION_BOOT_COMPLETED -> {
                alarms.markStartupReconcileSuperseded()
                runAsyncWithBudget(
                    processHost = processHost,
                    description = "BOOT_COMPLETED alarm reconciliation",
                ) {
                    alarms.reconcile(ReconcileReason.Boot)
                }
            }

            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                alarms.markStartupReconcileSuperseded()
                runAsyncWithBudget(
                    processHost = processHost,
                    description = "MY_PACKAGE_REPLACED alarm reconciliation",
                ) {
                    alarms.reconcile(ReconcileReason.PackageReplaced)
                }
            }

            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                runAsyncWithBudget(
                    processHost = processHost,
                    description = "exact-alarm permission change reconciliation",
                ) {
                    alarms.refreshExactPermissionState()
                }
            }

            else -> {
                SystemLog.warn(TAG, "CrowAlarmReceiver ignored unexpected action '$action'.")
            }
        }
    }

    private fun runAsyncWithBudget(
        processHost: ProcessHost,
        description: String,
        block: suspend () -> Unit,
    ) {
        val pendingResult = goAsync()
        val finished = AtomicBoolean(false)
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) {
                pendingResult?.finish()
            }
        }
        val job =
            processHost.systemScope.launch {
                try {
                    val completed =
                        withTimeoutOrNull(receiverBudgetMs) {
                            block()
                            true
                        }
                    if (completed == null) {
                        SystemLog.warn(
                            TAG,
                            "CrowAlarmReceiver timed out after ${receiverBudgetMs}ms while running $description.",
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    SystemLog.error(TAG, "CrowAlarmReceiver failed while running $description", t)
                } finally {
                    finishOnce()
                }
            }
        job.invokeOnCompletion { finishOnce() }
    }

    internal companion object {
        private const val TAG = "CrowSystem"

        /** Default 9-second receiver budget (`SYSTEM.md` §3). */
        internal const val DEFAULT_RECEIVER_BUDGET_MS: Long = 9_000L

        /**
         * Test-overridable budget so unit tests can verify timeout cancellation deterministically.
         */
        @Volatile internal var receiverBudgetMs: Long = DEFAULT_RECEIVER_BUDGET_MS
    }
}
