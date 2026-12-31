package crow.agent.android

import crow.agent.AgentClock
import crow.agent.AgentEvent
import crow.agent.AgentRunStatus
import crow.agent.AgentTimer
import crow.agent.FireTimerOutcome
import crow.agent.InboxEvent
import crow.agent.SystemAgentClock
import crow.agent.TimerBudget
import crow.agent.TimerSchedule
import crow.agent.TimerStatus
import crow.agent.TimerStore
import crow.agent.TimerStoreChange
import crow.runtime.ProcessHost
import crow.signals.Disposable
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.Signal
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.runWithOwner
import crow.system.Alarm
import crow.system.Constraints
import crow.system.Network
import crow.system.ThermalStatus
import crow.system.Work
import crow.system.WorkResult
import crow.system.WorkSchedule
import crow.system.WorkStatus
import crow.system.alarms
import crow.system.power
import crow.system.work
import java.time.Instant
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process-scoped Android scheduler bridging [TimerStore] (`AgentHome/timers.json`), `crow-system`
 * `Alarms` / `Work`, and [AgentHost] (`RAVEN-R6.md` §§3–4).
 *
 * Scheduling rules:
 * - **One-shot timers ([TimerSchedule.OneShot]):** scheduled via `ProcessHost.alarms`. When fired
 *   as a live exact alarm (`AlarmScope.canStartForeground == true`), the due handler hops to [io],
 *   updates [store], and wakes [host] with `canStartForeground = true`. When fired as an inexact
 *   fallback or a missed alarm after reboot (`canStartForeground == false`), it hands off to an
 *   expedited `Work` job (`Constraints(network = Network.Connected)`).
 * - **Flexible recurring timers ([TimerSchedule.Recurring], `exact = false`):** scheduled via
 *   `Work(WorkSchedule.Periodic)` with `Constraints(network = Network.Connected, batteryNotLow =
 *   true)`.
 * - **Wall-clock recurring timers ([TimerSchedule.Recurring], `exact = true`):** scheduled as
 *   chained one-shot `Alarms` whose due handler advances `nextAtMillis` strictly past `now` and
 *   re-arms the next alarm **before** waking [host], preventing catch-up storms after downtime.
 *
 * Thermal, budget, provenance, and auto-pause guarantees:
 * - At [ThermalStatus.Severe], due timers defer for 15 minutes via `Work(Once(delay = 15.minutes))`
 *   without spending wake budget until they actually fire. At [ThermalStatus.Critical] and above,
 *   due timers wait until the device cools (or hand off to the 15-minute `Severe` deferral if
 *   cooling to `Severe`).
 * - Every due firing calls [TimerStore.recordFire] on [io] to enforce `"timer:$timerId:$dueAt"`
 *   deduplication and the rolling 24-wake / 24h budget, then enqueues [InboxEvent.TimerFired] with
 *   the timer's stored [AgentTimer.provenance] and wakes [host] as a non-interactive background
 *   run (`interactive = false`).
 * - Subscribes to [AgentHost.onRunEvent] to track which timer(s) triggered each run: a
 *   [AgentRunStatus.Completed] run resets `consecutiveFailures` to `0`, while
 *   [AgentRunStatus.Failed] increments it and auto-pauses the timer (cancelling its OS alarm/work)
 *   after 3 consecutive failures.
 *
 * Construct once at `@CrowApplication` process start (so alarm and work handlers are registered
 * before OS deliveries run), and call [rearmAll] alongside [AgentHost.recoverOpenRuns] to
 * reconcile `timers.json` after process restart, reboot, or force-stop.
 */
public class AndroidTimerScheduler(
    private val process: ProcessHost,
    private val store: TimerStore,
    private val host: AgentHost,
    private val scope: CoroutineScope,
    private val io: CoroutineContext = Dispatchers.IO,
    private val clock: AgentClock = SystemAgentClock,
) : AutoCloseable {

    private data class TimerKey(val agentId: String, val timerId: String)

    private data class PendingThermalTimer(
        val agentId: String,
        val timerId: String,
        val dueAtMillis: Long?,
    )

    private val stateLock: Any = Any()
    private val agentTimerSignals = HashMap<String, Signal<List<AgentTimer>>>()
    private val allTimersSignal: Signal<List<AgentTimer>> =
        externalSignal(
            initial = emptyList(),
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    /** Timer IDs currently known per agent (for cleanup); touched only on [scope]'s thread. */
    private val knownTimersByAgent = HashMap<String, MutableSet<String>>()

    /** Due timers held while thermal status is [ThermalStatus.Critical]+; guarded by [stateLock]. */
    private val pausedForThermal = LinkedHashMap<TimerKey, PendingThermalTimer>()

    /** Current active runId per agent; touched only on [scope]'s thread. */
    private val currentRunByAgent = HashMap<String, String>()

    /** Timers absorbed into each `(agentId, runId)` for auto-pause tracking; [scope]'s thread. */
    private val runTimers = HashMap<Pair<String, String>, MutableSet<String>>()

    @Volatile private var closed: Boolean = false

    private val commands = Channel<SchedulerCommand>(Channel.UNLIMITED)

    private val dispatcherJob: Job =
        scope.launch {
            for (cmd in commands) {
                applyCommand(cmd)
            }
        }

    private val storeUnsub: () -> Unit =
        store.addListener { change ->
            if (!closed) {
                commands.trySend(SchedulerCommand.StoreChanged(change))
            }
        }

    private val hostUnsub: () -> Unit =
        host.onRunEvent { agentId, event ->
            if (!closed) {
                onHostEvent(agentId, event)
            }
        }

    private val thermalDisposable: Disposable? =
        if (!process.owner.isDisposed) {
            runWithOwner(process.owner) {
                effect({ process.power.thermalStatus.value }) { status, prev ->
                    if (prev != null && status != prev) {
                        commands.trySend(SchedulerCommand.ThermalChanged(status))
                    }
                }
            }
        } else {
            null
        }

    init {
        process.alarms.register(ALARM_HANDLER) { payload ->
            handleAlarmFired(payload, canStartForeground)
        }
        process.work.register(PERIODIC_WORK_HANDLER) { payload ->
            handlePeriodicWorkFired(payload)
        }
        process.work.register(FIRE_WORK_HANDLER) { payload ->
            handleFireWork(payload)
        }
        process.work.register(DEFER_WORK_HANDLER) { payload ->
            handleDeferredWork(payload)
        }
    }

    /**
     * Reactive list of timers (active and paused) for [agentId], updated on [scope]'s thread
     * without UI-thread disk I/O.
     */
    public fun observeTimers(agentId: String): Read<List<AgentTimer>> {
        val (sig, created) =
            synchronized(stateLock) {
                val existing = agentTimerSignals[agentId]
                if (existing != null) {
                    existing to false
                } else {
                    val fresh =
                        externalSignal<List<AgentTimer>>(
                            initial = emptyList(),
                            equality = Equality.Structural,
                            lane = Lane.Immediate,
                        )
                    agentTimerSignals[agentId] = fresh
                    fresh to true
                }
            }
        if (created && !closed) {
            refreshAgentSignalAsync(agentId)
        }
        return sig
    }

    /**
     * Reactive list of all timers across every agent, updated on [scope]'s thread without
     * UI-thread disk I/O.
     */
    public fun observeAllTimers(): Read<List<AgentTimer>> = allTimersSignal

    /**
     * Reads `timers.json` across all agents off the main thread ([io]) and reconciles OS `Alarms`
     * and `Work` jobs (`RAVEN-R6.md` §4).
     *
     * Call at process start (and after reboot or force-stop recovery) so every active timer in
     * `timers.json` is armed, overdue timers fire once through expedited `Work` without a catch-up
     * storm, and paused timers have no leftover OS alarms or jobs.
     */
    public fun rearmAll() {
        if (closed) return
        scope.launch(io) {
            if (closed) return@launch
            val snapshot =
                try {
                    store.listAll()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    return@launch
                }
            commands.trySend(SchedulerCommand.RearmSnapshot(snapshot))
        }
    }

    /**
     * Cancels [timerId] for [agentId] off the caller thread ([io]), removing it from [store] and
     * cancelling any scheduled OS alarm, periodic job, expedited handoff, or thermal deferral.
     */
    public fun cancel(agentId: String, timerId: String) {
        if (closed) return
        scope.launch(io) {
            if (closed) return@launch
            store.cancel(agentId, timerId)
            commands.trySend(SchedulerCommand.CancelOs(agentId, timerId))
        }
    }

    /**
     * Starts a timer that paused itself again ([TimerStore.resume]) off the caller thread ([io]) and
     * schedules it with the OS. Returns it, or `null` when there is no such timer.
     *
     * @throws crow.agent.ToolArgumentException when there's no room for another active timer.
     */
    public suspend fun resume(agentId: String, timerId: String): AgentTimer? {
        if (closed) return null
        // The store tells this scheduler, which arms it.
        return withContext(io) { store.resume(agentId, timerId, clock.nowMillis()) }
    }

    /**
     * Cancels every timer for [agentId] off the caller thread ([io]) and removes all of its OS
     * alarms and work jobs. Call when deleting an agent (`RAVEN-R6.md` §1).
     */
    public fun cancelAll(agentId: String) {
        if (closed) return
        scope.launch(io) {
            if (closed) return@launch
            val removed = store.cancelAll(agentId)
            commands.trySend(SchedulerCommand.ClearAgentOs(agentId, removed))
        }
    }

    /**
     * Unsubscribes from [store], [host], and thermal observers and stops processing scheduler
     * commands. Idempotent.
     */
    override fun close() {
        if (closed) return
        closed = true
        storeUnsub()
        hostUnsub()
        thermalDisposable?.dispose()
        synchronized(stateLock) { pausedForThermal.clear() }
        commands.close()
        dispatcherJob.cancel()
    }

    // --- crow-system alarm & work handlers (started on Dispatchers.Crow) -------------------------

    private suspend fun handleAlarmFired(payload: String, canStartForeground: Boolean) {
        if (closed) return
        val parsed = decodePayload(payload) ?: return
        if (!canStartForeground) {
            // Inexact fallback or missed alarm after reboot: hand off to expedited Work
            // (RAVEN-R6.md §4; Android forbids FGS start without live exact alarm exemption).
            process.work.enqueue(
                Work(
                    name = fireWorkName(parsed.agentId, parsed.timerId),
                    handler = FIRE_WORK_HANDLER,
                    payload = payload,
                    schedule = WorkSchedule.Once(expedited = true),
                    constraints = Constraints(network = Network.Connected),
                )
            )
            return
        }
        deliverDueTimer(
            agentId = parsed.agentId,
            timerId = parsed.timerId,
            dueAtMillis = parsed.dueAtMillis,
            canStartForeground = true,
        )
    }

    private suspend fun handleFireWork(payload: String): WorkResult {
        if (closed) return WorkResult.Success
        val parsed = decodePayload(payload) ?: return WorkResult.Success
        deliverDueTimer(
            agentId = parsed.agentId,
            timerId = parsed.timerId,
            dueAtMillis = parsed.dueAtMillis,
            canStartForeground = false,
        )
        return WorkResult.Success
    }

    private suspend fun handlePeriodicWorkFired(payload: String): WorkResult {
        if (closed) return WorkResult.Success
        val parsed = decodePayload(payload) ?: return WorkResult.Success
        deliverDueTimer(
            agentId = parsed.agentId,
            timerId = parsed.timerId,
            dueAtMillis = null,
            canStartForeground = false,
        )
        return WorkResult.Success
    }

    private suspend fun handleDeferredWork(payload: String): WorkResult {
        if (closed) return WorkResult.Success
        val parsed = decodePayload(payload) ?: return WorkResult.Success
        val thermal = process.power.thermalStatus.peek()
        return when {
            thermal == ThermalStatus.Severe -> WorkResult.Retry
            thermal.isCriticalOrHigher() -> {
                holdForCriticalThermal(parsed.agentId, parsed.timerId, parsed.dueAtMillis)
                WorkResult.Success
            }
            else -> {
                deliverDueTimer(
                    agentId = parsed.agentId,
                    timerId = parsed.timerId,
                    dueAtMillis = parsed.dueAtMillis,
                    canStartForeground = false,
                )
                WorkResult.Success
            }
        }
    }

    private suspend fun deliverDueTimer(
        agentId: String,
        timerId: String,
        dueAtMillis: Long?,
        canStartForeground: Boolean,
    ) {
        if (closed) return

        // 1. Thermal policy check before spending budget or waking AgentHost (RAVEN-R6.md §3).
        val thermal = process.power.thermalStatus.peek()
        when {
            thermal == ThermalStatus.Severe -> {
                scheduleThermalDeferWork(agentId, timerId, dueAtMillis)
                return
            }
            thermal.isCriticalOrHigher() -> {
                holdForCriticalThermal(agentId, timerId, dueAtMillis)
                return
            }
        }

        // 2. Hop to IO to check store/dedup/budget and update timers.json atomically.
        val outcome =
            withContext(io) {
                if (closed) {
                    FireTimerOutcome.DuplicateOrInactive
                } else {
                    store.recordFire(
                        agentId = agentId,
                        timerId = timerId,
                        dueAtMillis = dueAtMillis,
                        nowMillis = clock.nowMillis(),
                    )
                }
            }

        if (closed) return

        // 3. Back on scope thread: re-arm chained exact alarm BEFORE waking AgentHost, update
        //    reactive snapshots, and enqueue InboxEvent.TimerFired (non-interactive).
        when (outcome) {
            is FireTimerOutcome.DuplicateOrInactive -> Unit
            is FireTimerOutcome.BudgetExhausted -> {
                val next = outcome.rescheduled
                val schedule = outcome.timer.schedule
                if (next != null && next.schedule is TimerSchedule.Recurring && next.exact) {
                    armAlarm(next)
                } else if (schedule is TimerSchedule.OneShot) {
                    // Its alarm is spent and it stays in the store: try again once the oldest wake
                    // leaves the 24-hour window, or it would wait for the next process start.
                    retryOneShotLater(agentId, timerId, schedule.atMillis, outcome.retryAfterMillis)
                }
                refreshSignalsAsync(agentId)
            }
            is FireTimerOutcome.Fired -> {
                val next = outcome.rescheduled
                if (next != null && next.schedule is TimerSchedule.Recurring && next.exact) {
                    armAlarm(next)
                }
                refreshSignalsAsync(agentId)
                try {
                    host.enqueue(
                        agentId = agentId,
                        event =
                            InboxEvent.TimerFired(
                                timerId = outcome.timer.id,
                                label = outcome.timer.label,
                                payload = outcome.timer.prompt,
                                createdAtMillis = outcome.dueAtMillis,
                                provenance = outcome.timer.provenance,
                            ),
                        wake = true,
                        canStartForeground = canStartForeground,
                        interactive = false,
                    )
                } catch (_: IllegalStateException) {
                    // AgentHost or this agent's slot is closing (e.g. deleted via forget()).
                }
            }
        }
    }

    // --- auto-pause tracking via AgentHost.onRunEvent (on scope thread) --------------------------

    private fun onHostEvent(agentId: String, event: AgentHostEvent) {
        when (event) {
            is AgentHostEvent.RunStarted -> {
                currentRunByAgent[agentId] = event.runId
            }
            is AgentHostEvent.Logged -> {
                val note = event.event as? AgentEvent.SystemNote ?: return
                val timerId = TimerBudget.parseTimerIdFromDedupKey(note.id) ?: return
                val runId = currentRunByAgent[agentId] ?: return
                runTimers.getOrPut(agentId to runId) { LinkedHashSet() } += timerId
            }
            is AgentHostEvent.RunSettled -> {
                val runId = event.result.runId
                val key = agentId to runId
                when (event.result.status) {
                    AgentRunStatus.Completed -> {
                        val timers = runTimers.remove(key) ?: return
                        recordOutcomesAsync(agentId, timers.toList(), succeeded = true)
                    }
                    AgentRunStatus.Failed -> {
                        val timers = runTimers.remove(key) ?: return
                        recordOutcomesAsync(agentId, timers.toList(), succeeded = false)
                    }
                    AgentRunStatus.Stopped -> {
                        runTimers.remove(key)
                    }
                    AgentRunStatus.WaitingForApproval -> {
                        // Keep attribution until the paused run settles as Completed or Failed.
                    }
                    else -> Unit
                }
            }
            else -> Unit
        }
    }

    private fun recordOutcomesAsync(agentId: String, timerIds: List<String>, succeeded: Boolean) {
        if (closed || timerIds.isEmpty()) return
        scope.launch(io) {
            if (closed) return@launch
            for (timerId in timerIds) {
                store.recordRunOutcome(agentId, timerId, succeeded = succeeded)
            }
            refreshSignalsFromIo(agentId)
        }
    }

    // --- scope-thread command processing & OS arm/cancel -----------------------------------------

    private fun applyCommand(cmd: SchedulerCommand) {
        if (closed) return
        when (cmd) {
            is SchedulerCommand.StoreChanged -> handleStoreChange(cmd.change)
            is SchedulerCommand.RearmSnapshot -> handleRearmSnapshot(cmd.allTimers)
            is SchedulerCommand.CancelOs -> cancelOsForTimer(cmd.agentId, cmd.timerId)
            is SchedulerCommand.ClearAgentOs -> clearOsForAgent(cmd.agentId, cmd.timerIds)
            is SchedulerCommand.ThermalChanged -> handleThermalChanged(cmd.status)
            is SchedulerCommand.PublishSignals -> publishSignals(cmd.agentId, cmd.agentTimers, cmd.allTimers)
        }
    }

    private fun handleStoreChange(change: TimerStoreChange) {
        when (change) {
            is TimerStoreChange.Upserted -> {
                val timer = change.timer
                knownTimersByAgent.getOrPut(timer.agentId) { LinkedHashSet() } += timer.id
                if (timer.status == TimerStatus.Active) {
                    scheduleTimer(timer, replacePeriodic = true)
                } else {
                    cancelOsForTimer(timer.agentId, timer.id)
                }
                refreshSignalsAsync(timer.agentId)
            }
            is TimerStoreChange.Removed -> {
                knownTimersByAgent[change.agentId]?.remove(change.timerId)
                cancelOsForTimer(change.agentId, change.timerId)
                refreshSignalsAsync(change.agentId)
            }
            is TimerStoreChange.ClearedAgent -> {
                clearOsForAgent(change.agentId, change.timerIds)
                refreshSignalsAsync(change.agentId)
            }
        }
    }

    private fun handleRearmSnapshot(allTimers: List<AgentTimer>) {
        val now = clock.nowMillis()
        allTimersSignal.value = allTimers
        val grouped = allTimers.groupBy { it.agentId }
        val knownAgents = synchronized(stateLock) { agentTimerSignals.keys.toList() }
        for (agentId in knownAgents) {
            val sig = synchronized(stateLock) { agentTimerSignals[agentId] }
            sig?.value = grouped[agentId].orEmpty()
        }
        for ((agentId, timers) in grouped) {
            val sig = synchronized(stateLock) { agentTimerSignals[agentId] }
            sig?.value = timers
        }

        for (timer in allTimers) {
            knownTimersByAgent.getOrPut(timer.agentId) { LinkedHashSet() } += timer.id
            if (timer.status != TimerStatus.Active) {
                cancelOsForTimer(timer.agentId, timer.id)
                continue
            }
            when (val sched = timer.schedule) {
                is TimerSchedule.OneShot -> {
                    process.work.cancel(workName(timer.agentId, timer.id))
                    if (sched.atMillis <= now) {
                        // Missed while stopped/off: cancel stale OS alarm and hand off to expedited Work.
                        process.alarms.cancel(alarmName(timer.agentId, timer.id))
                        enqueueExpeditedMissed(timer.agentId, timer.id, sched.atMillis)
                    } else {
                        armAlarm(timer)
                    }
                }
                is TimerSchedule.Recurring -> {
                    if (timer.exact) {
                        process.work.cancel(workName(timer.agentId, timer.id))
                        if (sched.nextAtMillis <= now) {
                            process.alarms.cancel(alarmName(timer.agentId, timer.id))
                            enqueueExpeditedMissed(timer.agentId, timer.id, sched.nextAtMillis)
                        } else {
                            armAlarm(timer)
                        }
                    } else {
                        process.alarms.cancel(alarmName(timer.agentId, timer.id))
                        // Only enqueue periodic Work if Idle so normal restarts don't reset its timer.
                        if (process.work.status(workName(timer.agentId, timer.id)).peek() == WorkStatus.Idle) {
                            enqueuePeriodicWork(timer)
                        }
                    }
                }
            }
        }
    }

    private fun handleThermalChanged(status: ThermalStatus) {
        when {
            status == ThermalStatus.Severe -> {
                val held = drainPausedForThermal()
                for (item in held) {
                    scheduleThermalDeferWork(item.agentId, item.timerId, item.dueAtMillis)
                }
            }
            status < ThermalStatus.Severe -> {
                val held = drainPausedForThermal()
                for (item in held) {
                    scope.launch {
                        deliverDueTimer(
                            agentId = item.agentId,
                            timerId = item.timerId,
                            dueAtMillis = item.dueAtMillis,
                            canStartForeground = false,
                        )
                    }
                }
            }
            else -> Unit
        }
    }

    private fun scheduleTimer(timer: AgentTimer, replacePeriodic: Boolean) {
        when (timer.schedule) {
            is TimerSchedule.OneShot -> {
                process.work.cancel(workName(timer.agentId, timer.id))
                armAlarm(timer)
            }
            is TimerSchedule.Recurring -> {
                if (timer.exact) {
                    process.work.cancel(workName(timer.agentId, timer.id))
                    armAlarm(timer)
                } else {
                    process.alarms.cancel(alarmName(timer.agentId, timer.id))
                    if (
                        replacePeriodic ||
                            process.work.status(workName(timer.agentId, timer.id)).peek() == WorkStatus.Idle
                    ) {
                        enqueuePeriodicWork(timer)
                    }
                }
            }
        }
    }

    private fun armAlarm(timer: AgentTimer) {
        val dueAt = timer.schedule.nextAtMillis
        process.alarms.set(
            Alarm(
                name = alarmName(timer.agentId, timer.id),
                handler = ALARM_HANDLER,
                payload = encodePayload(timer.agentId, timer.id, dueAt),
                at = Instant.ofEpochMilli(dueAt),
            )
        )
    }

    private fun enqueuePeriodicWork(timer: AgentTimer) {
        val recurring = timer.schedule as? TimerSchedule.Recurring ?: return
        process.work.enqueue(
            Work(
                name = workName(timer.agentId, timer.id),
                handler = PERIODIC_WORK_HANDLER,
                payload = encodePayload(timer.agentId, timer.id, null),
                schedule = WorkSchedule.Periodic(every = recurring.everyMinutes.minutes),
                constraints = Constraints(network = Network.Connected, batteryNotLow = true),
            )
        )
    }

    private fun enqueueExpeditedMissed(agentId: String, timerId: String, dueAtMillis: Long) {
        process.work.enqueue(
            Work(
                name = fireWorkName(agentId, timerId),
                handler = FIRE_WORK_HANDLER,
                payload = encodePayload(agentId, timerId, dueAtMillis),
                schedule = WorkSchedule.Once(expedited = true),
                constraints = Constraints(network = Network.Connected),
            )
        )
    }

    private fun retryOneShotLater(agentId: String, timerId: String, dueAtMillis: Long, afterMillis: Long) {
        process.work.enqueue(
            Work(
                name = fireWorkName(agentId, timerId),
                handler = FIRE_WORK_HANDLER,
                payload = encodePayload(agentId, timerId, dueAtMillis),
                schedule = WorkSchedule.Once(delay = afterMillis.milliseconds),
                constraints = Constraints(network = Network.Connected),
            )
        )
    }

    private fun scheduleThermalDeferWork(agentId: String, timerId: String, dueAtMillis: Long?) {
        process.work.enqueue(
            Work(
                name = deferWorkName(agentId, timerId),
                handler = DEFER_WORK_HANDLER,
                payload = encodePayload(agentId, timerId, dueAtMillis),
                schedule = WorkSchedule.Once(delay = THERMAL_DEFER_DELAY),
                constraints = Constraints(network = Network.Connected),
            )
        )
    }

    private fun holdForCriticalThermal(agentId: String, timerId: String, dueAtMillis: Long?) {
        synchronized(stateLock) {
            pausedForThermal[TimerKey(agentId, timerId)] =
                PendingThermalTimer(agentId, timerId, dueAtMillis)
        }
    }

    private fun drainPausedForThermal(): List<PendingThermalTimer> =
        synchronized(stateLock) {
            pausedForThermal.values.toList().also { pausedForThermal.clear() }
        }

    private fun cancelOsForTimer(agentId: String, timerId: String) {
        synchronized(stateLock) { pausedForThermal.remove(TimerKey(agentId, timerId)) }
        process.alarms.cancel(alarmName(agentId, timerId))
        process.work.cancel(workName(agentId, timerId))
        process.work.cancel(fireWorkName(agentId, timerId))
        process.work.cancel(deferWorkName(agentId, timerId))
    }

    private fun clearOsForAgent(agentId: String, removedIds: List<String>) {
        val ids = LinkedHashSet<String>(removedIds)
        knownTimersByAgent.remove(agentId)?.let { ids += it }
        synchronized(stateLock) {
            val iter = pausedForThermal.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key.agentId == agentId) {
                    ids += entry.key.timerId
                    iter.remove()
                }
            }
        }
        for (timerId in ids) {
            cancelOsForTimer(agentId, timerId)
        }
    }

    private fun refreshAgentSignalAsync(agentId: String) {
        scope.launch(io) {
            if (closed) return@launch
            refreshSignalsFromIo(agentId)
        }
    }

    private fun refreshSignalsAsync(agentId: String) {
        if (closed) return
        scope.launch(io) {
            if (closed) return@launch
            refreshSignalsFromIo(agentId)
        }
    }

    private fun refreshSignalsFromIo(agentId: String) {
        val agentTimers = store.list(agentId)
        val allTimers = store.listAll()
        commands.trySend(SchedulerCommand.PublishSignals(agentId, agentTimers, allTimers))
    }

    private fun publishSignals(
        agentId: String,
        agentTimers: List<AgentTimer>,
        allTimers: List<AgentTimer>,
    ) {
        allTimersSignal.value = allTimers
        val sig = synchronized(stateLock) { agentTimerSignals[agentId] }
        sig?.value = agentTimers
    }

    private sealed interface SchedulerCommand {
        class StoreChanged(val change: TimerStoreChange) : SchedulerCommand

        class RearmSnapshot(val allTimers: List<AgentTimer>) : SchedulerCommand

        class CancelOs(val agentId: String, val timerId: String) : SchedulerCommand

        class ClearAgentOs(val agentId: String, val timerIds: List<String>) : SchedulerCommand

        class ThermalChanged(val status: ThermalStatus) : SchedulerCommand

        class PublishSignals(
            val agentId: String,
            val agentTimers: List<AgentTimer>,
            val allTimers: List<AgentTimer>,
        ) : SchedulerCommand
    }

    public companion object {
        /** Registered `Alarms` handler name for one-shot and exact recurring timers. */
        public const val ALARM_HANDLER: String = "raven.timer.alarm"

        /** Registered `WorkScheduler` handler name for flexible recurring timers. */
        public const val PERIODIC_WORK_HANDLER: String = "raven.timer.periodic"

        /** Registered `WorkScheduler` handler name for expedited inexact/missed alarm handoffs. */
        public const val FIRE_WORK_HANDLER: String = "raven.timer.fire"

        /** Registered `WorkScheduler` handler name for [ThermalStatus.Severe]-deferred timers. */
        public const val DEFER_WORK_HANDLER: String = "raven.timer.defer"

        /** Delay before a [ThermalStatus.Severe]-deferred timer retries (`RAVEN-R6.md` §3). */
        public val THERMAL_DEFER_DELAY: Duration = 15.minutes

        /** Deterministic `Alarms` entry name for [agentId]'s [timerId]. */
        public fun alarmName(agentId: String, timerId: String): String =
            "raven:timer:$agentId:$timerId"

        /** Deterministic periodic `Work` job name for [agentId]'s [timerId]. */
        public fun workName(agentId: String, timerId: String): String =
            "raven:timer:$agentId:$timerId"

        /** Deterministic expedited handoff `Work` job name for [agentId]'s [timerId]. */
        public fun fireWorkName(agentId: String, timerId: String): String =
            "raven:timer:fire:$agentId:$timerId"

        /** Deterministic thermal-deferral `Work` job name for [agentId]'s [timerId]. */
        public fun deferWorkName(agentId: String, timerId: String): String =
            "raven:timer:defer:$agentId:$timerId"

        private data class DecodedPayload(
            val agentId: String,
            val timerId: String,
            val dueAtMillis: Long?,
        )

        private fun encodePayload(agentId: String, timerId: String, dueAtMillis: Long?): String =
            if (dueAtMillis != null) "$agentId\t$timerId\t$dueAtMillis" else "$agentId\t$timerId"

        private fun decodePayload(payload: String): DecodedPayload? {
            val parts = payload.split('\t')
            if (parts.size != 2 && parts.size != 3) return null
            val agentId = parts[0]
            val timerId = parts[1]
            if (agentId.isBlank() || timerId.isBlank()) return null
            val dueAt =
                if (parts.size == 3) {
                    parts[2].toLongOrNull() ?: return null
                } else {
                    null
                }
            return DecodedPayload(agentId = agentId, timerId = timerId, dueAtMillis = dueAt)
        }

        private fun ThermalStatus.isCriticalOrHigher(): Boolean =
            this == ThermalStatus.Critical ||
                this == ThermalStatus.Emergency ||
                this == ThermalStatus.Shutdown
    }
}
