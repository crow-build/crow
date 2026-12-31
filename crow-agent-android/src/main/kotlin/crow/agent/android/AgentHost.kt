package crow.agent.android

import crow.agent.AgentClock
import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentEventEntry
import crow.agent.AgentReplay
import crow.agent.AgentReplayState
import crow.agent.AgentRunResult
import crow.agent.AgentRunStatus
import crow.agent.AgentRunner
import crow.agent.ApprovalProofVerifier
import crow.agent.FileAgentEventLog
import crow.agent.InboxEntry
import crow.agent.InboxEvent
import crow.agent.ModelStreamEvent
import crow.agent.PendingApproval
import crow.agent.PhonePoolState
import crow.agent.PrivacyReceipt
import crow.agent.RavenRelayOutcome
import crow.agent.ScopeStore
import crow.agent.SensitiveFilterMode
import crow.agent.SystemAgentClock
import crow.agent.VaultStore
import crow.runtime.ProcessHost
import crow.signals.Disposable
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.Signal
import crow.signals.currentOwner
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.runWithOwner
import crow.system.Constraints
import crow.system.ForegroundHandle
import crow.system.ForegroundScope
import crow.system.ForegroundStart
import crow.system.ForegroundState
import crow.system.Network
import crow.system.Notification
import crow.system.ProcessExit
import crow.system.ProcessExitReason
import crow.system.ThermalStatus
import crow.system.Work
import crow.system.WorkResult
import crow.system.WorkSchedule
import crow.system.WorkStatus
import crow.system.foreground
import crow.system.lastExit
import crow.system.power
import crow.system.work
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reusable process-scoped runtime host for always-on Crow agents on Android (`RAVEN-R6.md` §§1–3).
 *
 * `AgentHost` owns:
 * - **Per-agent durable queues:** One lazy `FileAgentEventLog` + `FileAgentInbox` slot per
 *   `agentId`, preserving `RAVEN-R5C.md` §7's exact serial queue design (`tail: Job?`,
 *   `CoroutineStart.ATOMIC` turns, `@Volatile closed`, zero caller-thread disk I/O on [stop], and
 *   drain-then-close ordering on [forget]). Different agents execute concurrently on [io].
 * - **Crash & force-stop recovery ([recoverOpenRuns]):** Scans durable logs off the main thread,
 *   keeping [AgentRunStatus.WaitingForApproval] paused, stopping open runs after a recent
 *   [ProcessExitReason.UserRequested] force-stop (or [WorkStatus.Idle] on API 26–29), and resuming
 *   runs interrupted by crashes, signals, low-memory kills, reboots, or power loss (honoring
 *   [AgentRunner]'s resume-loop cap).
 * - **Recovery watchdog (`raven:recover`):** Keeps a 30-second network-constrained `Work` job
 *   scheduled while any agent is actively [AgentRunStatus.Running] and cancels it as soon as all
 *   agents become idle.
 * - **Thermal gating (`ProcessHost.power`):** Defers non-interactive wakes for 15 minutes via
 *   `Work` at [ThermalStatus.Severe]; at [ThermalStatus.Critical] and above, background wakes that
 *   haven't started wait until the device cools down (a run already under way finishes, so a pause
 *   never reads as a crash on resume). Interactive user wakes always run.
 * - **Reactive observation:** Exposes per-agent [observe] signals and an ordered [onRunEvent]
 *   callback stream updated exclusively on [scope]'s thread.
 *
 * App-specific adapters subscribe to [onRunEvent] before calling [recoverOpenRuns] so resumed runs
 * never miss events. Call [close] when tearing down the host to dispose thermal observers and drain
 * open WAL/inbox handles cleanly.
 *
 * @param process Host [ProcessHost] providing `power`, `lastExit`, `work`, and lifecycle owner.
 * @param directory Durable [AgentDirectory] locating every agent's home folder.
 * @param factory App-supplied [AgentRuntimeFactory] producing provider/tools/prompt per wake-up.
 * @param scope Process-lifetime [CoroutineScope] (typically `Dispatchers.Crow`) where signals,
 *   [onRunEvent] listeners, and [factory] run.
 * @param io Background [CoroutineContext] (default [Dispatchers.IO]) where all WAL/inbox disk I/O,
 *   model calls, and tool executions run.
 * @param clock Deterministic [AgentClock] used for durable event timestamps.
 * @param foreground Optional [AgentForegroundConfig] enabling automatic single-task foreground
 *   service management (`RAVEN-R6.md` §3) with expedited `Work` fallback on
 *   [ForegroundStart.NotAllowed]. When `null`, the host does not start a foreground service.
 * @param scopeStore Optional live per-agent [ScopeStore] wired into every [AgentRunner] and
 *   cleaned up automatically when [forget] deletes an agent (`RAVEN-R7.md` §§1–2).
 * @param phonePool Optional live [PhonePoolState] provider wired into every [AgentRunner]
 *   (`RAVEN-R7.md` §2).
 * @param approvalProofs Optional [ApprovalProofVerifier] (usually a [BiometricApprovalGate]) wired
 *   into every [AgentRunner]; without one, biometric-required calls can only be denied
 *   (`RAVEN-R7.md` §5).
 * @param vaultStore Optional [VaultStore] whose per-item agent grants are automatically revoked
 *   when [forget] deletes an agent (`RAVEN-R7.md` §§1, 6).
 * @param sensitiveFilterMode Live [SensitiveFilterMode] supplier wired into every [AgentRunner]
 *   (`RAVEN-R8.md` §2.1). Must be safe to invoke from [io]; defaults to
 *   [SensitiveFilterMode.ExternalOnly].
 */
@OptIn(DelicateCoroutinesApi::class)
public class AgentHost(
    private val process: ProcessHost,
    private val directory: AgentDirectory,
    private val factory: AgentRuntimeFactory,
    private val scope: CoroutineScope,
    private val io: CoroutineContext = Dispatchers.IO,
    private val clock: AgentClock = SystemAgentClock,
    private val foreground: AgentForegroundConfig? = null,
    private val scopeStore: ScopeStore? = null,
    private val phonePool: (() -> PhonePoolState)? = null,
    private val approvalProofs: ApprovalProofVerifier? = null,
    private val vaultStore: VaultStore? = null,
    private val sensitiveFilterMode: () -> SensitiveFilterMode = { SensitiveFilterMode.ExternalOnly },
) : AutoCloseable {

    private class ForegroundSession(
        val release: CompletableDeferred<Unit>,
    ) {
        @Volatile var handle: ForegroundHandle? = null
        @Volatile var scope: ForegroundScope? = null
        @Volatile var stateDisposable: Disposable? = null
        @Volatile var stoppedByHost: Boolean = false
    }

    private sealed interface WakeExecutionMode {
        class RunNow(val wakeToken: Long?) : WakeExecutionMode

        data object FallbackExpedited : WakeExecutionMode
    }

    private val stateLock: Any = Any()
    private val slots = HashMap<String, AgentSlot>()
    private val liveSignals = HashMap<String, Signal<AgentLiveState?>>()
    private val turnBoundaries = HashMap<String, Boolean>()
    private val listeners = ArrayList<(String, AgentHostEvent) -> Unit>()

    /** Agents currently executing an active run; guarded by [stateLock]. */
    private val runningAgents = LinkedHashSet<String>()

    /**
     * In-flight wake tokens that started or joined a foreground session and have not yet reached
     * `RunStarted` or exited; guarded by [stateLock].
     */
    private val pendingForegroundWakes = LinkedHashMap<Long, String>()

    /**
     * Agents deferred to expedited `Work` because foreground service start was ineligible or
     * [ForegroundStart.NotAllowed]; maps `agentId` to `interactive`. Guarded by [stateLock].
     */
    private val waitingForExpedited = LinkedHashMap<String, Boolean>()

    /** Active foreground task hosting all currently running agents, if any; guarded by [stateLock]. */
    private var foregroundSession: ForegroundSession? = null

    private val nextWakeToken = AtomicLong(1L)

    /** Agents whose background runs are paused at [ThermalStatus.Critical]+; guarded by [stateLock]. */
    private val pausedForThermal = LinkedHashSet<String>()

    /** Agents whose open background run was interrupted by [ThermalStatus.Critical]+; guarded by [stateLock]. */
    private val thermalPausedOpenRuns = LinkedHashSet<String>()

    @Volatile private var closed: Boolean = false
    private var recoverWorkScheduled: Boolean = false

    /** Test hook invoked on `io` immediately after each event in a batch is written to `inbox.wal`. */
    @Volatile internal var onInboxWriteForTest: ((agentId: String, event: InboxEvent) -> Unit)? = null

    /** Dispatcher component of [scope] used to invoke [factory] on [scope]'s thread. */
    private val scopeDispatcher: CoroutineContext =
        scope.coroutineContext[ContinuationInterceptor] ?: EmptyCoroutineContext

    private val updates = Channel<HostUpdate>(Channel.UNLIMITED)

    private val dispatcherJob: Job =
        scope.launch {
            for (update in updates) {
                applyUpdate(update)
            }
        }

    private val thermalDisposable: Disposable? =
        if (!process.owner.isDisposed) {
            runWithOwner(process.owner) {
                effect({ process.power.thermalStatus.value }) { status, prev ->
                    // Handled on scope's thread, like every other update: listeners, Work and
                    // recover-work bookkeeping are single-threaded there.
                    if (prev != null && status != prev) {
                        updates.trySend(HostUpdate.Thermal(status))
                    }
                }
            }
        } else {
            null
        }

    private val foregroundDisposable: Disposable? =
        if (foreground != null && !process.owner.isDisposed) {
            runWithOwner(process.owner) {
                effect({ process.isForeground.value }) { isFg, prev ->
                    if (prev != null && isFg != prev) {
                        updates.trySend(HostUpdate.AppForegroundChanged(isFg))
                    }
                }
            }
        } else {
            null
        }

    init {
        process.work.register(RECOVER_WORK_HANDLER) { handleRecoverWork() }
        process.work.register(WAKE_WORK_HANDLER) { agentId -> handleDeferredWakeWork(agentId) }
        process.work.register(EXPEDITED_WORK_HANDLER) { agentId -> handleExpeditedWork(agentId) }
    }

    /**
     * Returns a reactive [Read] signal exposing the live or most recently settled [AgentLiveState]
     * for [agentId], or `null` before any run or recovery state has been observed.
     */
    public fun observe(agentId: String): Read<AgentLiveState?> = liveSignal(agentId)

    /**
     * Subscribes [listener] to ordered [AgentHostEvent]s for all agents, invoked on [scope]'s
     * thread.
     *
     * If called inside an active Crow `Owner`, automatically unsubscribes on owner cleanup.
     * Returns an idempotent unsubscribe handle.
     */
    public fun onRunEvent(listener: (agentId: String, event: AgentHostEvent) -> Unit): () -> Unit {
        synchronized(stateLock) { listeners += listener }
        val remove: () -> Unit = { synchronized(stateLock) { listeners.remove(listener) } }
        if (currentOwner() != null) onCleanup(remove)
        return remove
    }

    /**
     * Durably enqueues [event] into [agentId]'s inbox on [io] (zero caller-thread disk I/O) and,
     * when [wake] is `true`, schedules a wake-up run.
     *
     * By default, [InboxEvent.UserMessage] and [InboxEvent.ApprovalDecision] are treated as
     * [interactive] (`true`) and bypass thermal background throttling, while [InboxEvent.TimerFired]
     * and [InboxEvent.ExternalEvent] are non-interactive (`false`) and obey [ProcessHost.power]
     * thermal gating (`RAVEN-R6.md` §3).
     *
     * @param agentId Target agent identifier.
     * @param event Durable [InboxEvent] to append to the agent's inbox.
     * @param wake Whether to wake the agent after persisting [event].
     * @param canStartForeground Whether the caller holds an OS foreground-service start exemption
     *   (such as an active UI, notification action, or live exact alarm). When `false` and the
     *   process is in the background, foreground-service start is skipped and the host falls back
     *   to expedited `Work` (`RAVEN-R6.md` §3).
     * @param interactive Whether this wake is user-initiated and therefore exempt from thermal
     *   background deferral/pausing.
     * @throws IllegalStateException if this host is closed or [agentId]'s slot is currently closing
     *   via [forget].
     */
    public fun enqueue(
        agentId: String,
        event: InboxEvent,
        wake: Boolean = true,
        canStartForeground: Boolean = false,
        interactive: Boolean = event.isInteractiveByDefault(),
    ) {
        enqueue(
            agentId = agentId,
            events = listOf(event),
            wake = wake,
            canStartForeground = canStartForeground,
            interactive = interactive,
        )
    }

    /**
     * Durably enqueues every event in [events] into [agentId]'s inbox in order inside a single
     * serialized inbox write on [io] (zero caller-thread disk I/O) and, when [wake] is `true`,
     * schedules one wake-up run after the entire batch is persisted (`RAVEN-R8.md` §4.3).
     *
     * Because all events in [events] are appended inside one inbox write job under one queue-lock
     * acquisition and synchronized against `inbox.pending()`, neither a concurrent [wake] nor an
     * active run's mid-run safe-point drain can observe a prefix of [events] and split paired
     * events (for example, an untrusted screen-context [InboxEvent.ExternalEvent] paired with the
     * person's [InboxEvent.UserMessage]). Place any [InboxEvent.ExternalEvent] before its paired
     * [InboxEvent.UserMessage] so mid-run draining holds both together for the next run.
     *
     * When [events] is empty, verifies that this host and [agentId]'s slot are open and returns
     * without writing to disk or scheduling a wake.
     *
     * @param agentId Target agent identifier.
     * @param events Ordered durable [InboxEvent]s to append atomically to the agent's inbox.
     * @param wake Whether to wake the agent once after persisting all of [events].
     * @param canStartForeground Whether the caller holds an OS foreground-service start exemption.
     * @param interactive Whether this wake is user-initiated (defaults to `true` when any event in
     *   [events] is interactive by default).
     * @throws IllegalStateException if this host is closed or [agentId]'s slot is currently closing
     *   via [forget].
     */
    public fun enqueue(
        agentId: String,
        events: List<InboxEvent>,
        wake: Boolean = true,
        canStartForeground: Boolean = false,
        interactive: Boolean = events.any { it.isInteractiveByDefault() },
    ) {
        val slot = requireOpenSlot(agentId)
        val batch = events.toList()
        if (batch.isEmpty()) return
        val inboxJob =
            slot.enqueueInbox { before ->
                scope.launch(NonCancellable + io, start = CoroutineStart.ATOMIC) {
                    before?.join()
                    if (slot.closed) return@launch
                    try {
                        val hook = onInboxWriteForTest
                        slot.inbox().enqueueAll(batch) { written ->
                            hook?.invoke(agentId, written)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        updates.trySend(HostUpdate.Error(agentId, e))
                    }
                }
            }
        if (wake) {
            wakeSlot(
                slot = slot,
                interactive = interactive,
                waitForInbox = inboxJob,
                canStartForeground = canStartForeground,
            )
        }
    }

    /**
     * Durably writes a cross-raven [InboxEvent.ExternalEvent] into [toAgentId]'s `inbox.wal` on
     * [io], waits until the WAL write completes, and schedules a non-interactive wake-up for
     * [toAgentId] (`RAVEN-R8.md` §7).
     *
     * Safe to invoke from inside another agent's tool execution on [io]: inbox writes never wait on
     * the recipient's active model turn, so mutual sends between two agents cannot deadlock.
     */
    public suspend fun deliverToAgent(
        toAgentId: String,
        event: InboxEvent.ExternalEvent,
    ): RavenRelayOutcome {
        if (closed) return RavenRelayOutcome.Unavailable
        if (!AgentDirectory.isValidId(toAgentId)) return RavenRelayOutcome.UnknownTarget
        val targetName =
            withContext(io) {
                val home = directory.home(toAgentId)
                if (!home.exists()) null else home.readProfile().identity.name
            } ?: return RavenRelayOutcome.UnknownTarget
        val slot = getOrCreateSlotIfOpen(toAgentId) ?: return RavenRelayOutcome.Unavailable
        val writeOutcome = CompletableDeferred<Boolean>()
        val inboxJob =
            try {
                slot.enqueueInbox { before ->
                    scope.launch(NonCancellable + io, start = CoroutineStart.ATOMIC) {
                        before?.join()
                        if (slot.closed) {
                            writeOutcome.complete(false)
                            return@launch
                        }
                        try {
                            val hook = onInboxWriteForTest
                            slot.inbox().enqueueAll(listOf(event)) { written ->
                                hook?.invoke(toAgentId, written)
                            }
                            writeOutcome.complete(true)
                        } catch (ce: CancellationException) {
                            writeOutcome.complete(false)
                            throw ce
                        } catch (e: Exception) {
                            updates.trySend(HostUpdate.Error(toAgentId, e))
                            writeOutcome.complete(false)
                        }
                    }
                }
            } catch (_: IllegalStateException) {
                return RavenRelayOutcome.Unavailable
            }
        val persisted = writeOutcome.await()
        if (!persisted) return RavenRelayOutcome.Unavailable
        val woken =
            withContext(scopeDispatcher) {
                if (closed || slot.closing || slot.closed) {
                    false
                } else {
                    try {
                        wakeSlot(
                            slot = slot,
                            interactive = false,
                            waitForInbox = inboxJob,
                            canStartForeground = process.isForeground.peek(),
                        )
                        true
                    } catch (_: IllegalStateException) {
                        false
                    }
                }
            }
        return if (woken) {
            RavenRelayOutcome.Delivered(targetName = targetName)
        } else {
            RavenRelayOutcome.Unavailable
        }
    }

    /**
     * Schedules a wake-up run for [agentId] on [io] to drain any pending inbox events or resume an
     * interrupted run.
     *
     * Non-interactive wakes (`interactive = false`, the default) obey thermal gating:
     * [ThermalStatus.Severe] defers the wake for 15 minutes via `Work`, and at
     * [ThermalStatus.Critical] and above it waits until cooler. Interactive wakes
     * (`interactive = true`) run regardless of thermal status.
     *
     * @param agentId Target agent identifier.
     * @param canStartForeground Whether the caller holds an OS foreground-service start exemption
     *   (such as an active UI, notification action, or live exact alarm). When `false` and the
     *   process is in the background, foreground-service start is skipped and the host falls back
     *   to expedited `Work` (`RAVEN-R6.md` §3).
     * @param interactive Whether this wake is user-initiated and exempt from thermal deferral.
     * @throws IllegalStateException if this host is closed or [agentId]'s slot is currently closing
     *   via [forget].
     */
    public fun wake(
        agentId: String,
        canStartForeground: Boolean = false,
        interactive: Boolean = false,
    ) {
        val slot = requireOpenSlot(agentId)
        val lastInbox = synchronized(slot.queueLock) { slot.inboxTail }
        wakeSlot(
            slot = slot,
            interactive = interactive,
            waitForInbox = lastInbox,
            canStartForeground = canStartForeground,
        )
    }

    /**
     * Stops any active or paused run for [agentId] without performing disk I/O on the caller thread
     * (`RAVEN-R5C.md` §7, `RAVEN-R6.md` §1).
     *
     * Signals `AgentRunner.requestStop()` and cancels queued/in-flight wake turns immediately, then
     * chains a non-cancellable maintenance turn on [io] to record [AgentEvent.RunStopped] if a run
     * (such as one paused for approval) is still open.
     */
    public fun stop(agentId: String) {
        if (closed) return
        clearThermalWait(agentId)
        clearExpeditedWait(agentId)
        val slot = getOrCreateSlotIfOpen(agentId) ?: return
        stopSlot(slot)
    }

    /** Stops every active or paused agent known to this host with zero caller-thread disk I/O. */
    public fun stopAll() {
        if (closed) return
        val activeSlots: List<AgentSlot>
        val expeditedToCancel: List<String>
        synchronized(stateLock) {
            pausedForThermal.clear()
            thermalPausedOpenRuns.clear()
            expeditedToCancel = waitingForExpedited.keys.toList()
            waitingForExpedited.clear()
            activeSlots = slots.values.filter { !it.closing && !it.closed }
        }
        for (agentId in expeditedToCancel) {
            updates.trySend(HostUpdate.CancelExpeditedWork(agentId))
        }
        for (slot in activeSlots) {
            updates.trySend(HostUpdate.CancelThermalDefer(slot.agentId))
            stopSlot(slot)
        }
    }

    /**
     * Stops any active or paused run for [agentId] and appends [AgentEvent.ContextCleared] on [io]
     * in strict queue order (`RAVEN-R5C.md` §3.2, `RAVEN-R6.md` §1).
     *
     * @throws IllegalStateException if this host is closed or [agentId]'s slot is currently closing
     *   via [forget].
     */
    public fun startFresh(agentId: String) {
        val slot = requireOpenSlot(agentId)
        clearThermalWait(agentId)
        cancelPendingRuns(slot, userStop = true)
        queueMaintenance(slot) {
            val rawLog = slot.events()
            val observed = ObservedAgentLog(rawLog) { updates.trySend(HostUpdate.Logged(agentId, it)) }
            val replay = AgentReplay.replay(rawLog)
            val activeRunId = replay.activeRunId
            if (activeRunId != null) {
                observed.append(
                    AgentEvent.RunStopped(
                        runId = activeRunId,
                        partialText = "",
                        timestampMillis = clock.nowMillis(),
                        tainted = false,
                    )
                )
                updates.trySend(
                    HostUpdate.RunSettled(
                        agentId = agentId,
                        result = AgentRunResult(runId = activeRunId, status = AgentRunStatus.Stopped),
                    )
                )
            }
            observed.append(AgentEvent.ContextCleared(clock.nowMillis()))
        }
    }

    /**
     * Stops any active run for [agentId], rejects further work on its slot, waits for all already
     * queued turns and inbox writes to drain on [io], closes `events.wal` and `inbox/`, revokes
     * [agentId]'s capability scopes in [scopeStore] and per-item vault grants in [vaultStore]
     * (when configured), and only then invokes [then] (`RAVEN-R5C.md` §7, `RAVEN-R6.md` §1,
     * `RAVEN-R7.md` §§1, 6).
     *
     * Safe to use immediately before deleting an agent's directory: even if [scope] is cancelled
     * while the slot drains, closing, scope/vault cleanup, and [then] still complete on [io], so a
     * future agent reusing the same slug never inherits prior scopes or vault access. If no slot
     * is open for [agentId], scope/vault cleanup and [then] still run on [io].
     *
     * This host and [vaultStore] may both be closed before that work finishes, in either order and
     * without waiting: the vault is kept open ([VaultStore.keepOpen]) until [then] returns.
     *
     * @throws IllegalStateException if [vaultStore] is already closed; nothing is stopped or deleted.
     */
    public fun forget(agentId: String, then: () -> Unit = {}) {
        // Taken on the caller's thread: by the time the work below runs, the vault may be closed.
        val vaultHold = vaultStore?.keepOpen()
        clearThermalWait(agentId)
        clearExpeditedWait(agentId)
        val slot = synchronized(stateLock) { slots[agentId] }
        if (slot == null) {
            updates.trySend(HostUpdate.ClearState(agentId))
            // Off the caller thread like the draining path below: `then` usually deletes a folder.
            scope.launch(NonCancellable + io) {
                vaultHold.use {
                    revokeGrants(agentId)
                    then()
                }
            }
            return
        }

        val closingJob: Job
        synchronized(slot.queueLock) {
            val existing = slot.closingJob
            if (existing != null) {
                closingJob = existing
            } else {
                slot.closing = true
                for (run in slot.pendingRuns) {
                    run.stoppedByUser = true
                    run.runner?.requestStop()
                    run.job.cancel()
                }
                val lastTail = slot.tail
                val lastInbox = slot.inboxTail
                val closeTurn =
                    scope.launch(NonCancellable + io, start = CoroutineStart.ATOMIC) {
                        lastTail?.join()
                        lastInbox?.join()
                        try {
                            slot.close()
                        } catch (_: Exception) {
                            // Best-effort close; directory deletion proceeds after handles drop.
                        }
                    }
                slot.tail = closeTurn
                slot.closingJob = closeTurn
                closingJob = closeTurn
            }
        }

        updates.trySend(HostUpdate.ClearState(agentId))

        // Runs on NonCancellable + io so scope cleanup and deletion complete even if the app scope
        // closes meanwhile.
        scope.launch(NonCancellable + io) {
            try {
                vaultHold.use {
                    closingJob.join()
                    revokeGrants(agentId)
                    then()
                }
            } finally {
                synchronized(stateLock) {
                    if (slots[agentId] === slot) {
                        slots.remove(agentId)
                    }
                }
            }
        }
    }

    private fun revokeGrants(agentId: String) {
        scopeStore?.deleteAgent(agentId)
        vaultStore?.revokeAgentEverywhere(agentId)
    }

    /**
     * Reads durable activity events (`ToolCallRequested`, `ApprovalRequested`, `ApprovalResolved`,
     * `ToolResult`, `CapabilityGranted`, and `PrivacyReceiptRecorded`) from [agentId]'s
     * `events.wal` — or merged across every agent in [directory] when [agentId] is `null` —
     * strictly on [io], sorted newest first and capped at [limit] (`RAVEN-R7.md` §3).
     *
     * Never creates empty WAL files for agents that have not logged any events.
     */
    public suspend fun readActivity(
        agentId: String? = null,
        limit: Int = DEFAULT_ACTIVITY_LIMIT,
    ): List<AgentActivityEntry> {
        require(limit >= 0) { "limit must be non-negative: $limit" }
        if (limit == 0) return emptyList()
        return withContext(io) {
            val targetIds =
                if (agentId != null) {
                    if (AgentDirectory.isValidId(agentId)) listOf(agentId) else emptyList()
                } else {
                    directory.list().map { it.id }
                }
            val collected = ArrayList<AgentActivityEntry>()
            for (id in targetIds) {
                currentCoroutineContext().ensureActive()
                val homeRoot = directory.home(id).root
                val walFile = File(homeRoot, "events.wal")
                if (!walFile.isFile) continue
                val entries =
                    if (closed) {
                        FileAgentEventLog(walFile, fsync = false).use { it.readFrom(0L) }
                    } else {
                        getOrCreateSlotIfOpen(id)?.readEventsIfPresent().orEmpty()
                    }
                for (entry in entries) {
                    if (isActivityEvent(entry.event)) {
                        collected += AgentActivityEntry(agentId = id, seq = entry.seq, event = entry.event)
                    }
                }
            }
            collected.sortWith(
                compareByDescending<AgentActivityEntry> { it.event.timestampMillis }
                    .thenByDescending { it.seq }
                    .thenBy { it.agentId }
            )
            if (collected.size > limit) collected.subList(0, limit).toList() else collected
        }
    }

    /**
     * Reads every durable [PrivacyReceipt] recorded for [runId] of [agentId] off the main thread
     * (`io`), in chronological order (`RAVEN-R7.md` §7).
     *
     * Returns an empty list if [agentId] is invalid, [runId] is blank, or no receipts exist yet.
     */
    public suspend fun readReceipts(
        agentId: String,
        runId: String,
    ): List<PrivacyReceipt> {
        if (!AgentDirectory.isValidId(agentId) || runId.isBlank()) return emptyList()
        return withContext(io) {
            val homeRoot = directory.home(agentId).root
            val walFile = File(homeRoot, "events.wal")
            if (!walFile.isFile) return@withContext emptyList()
            val entries =
                if (closed) {
                    FileAgentEventLog(walFile, fsync = false).use { it.readFrom(0L) }
                } else {
                    getOrCreateSlotIfOpen(agentId)?.readEventsIfPresent().orEmpty()
                }
            entries.mapNotNull { entry ->
                val ev = entry.event as? AgentEvent.PrivacyReceiptRecorded ?: return@mapNotNull null
                ev.receipt.takeIf { it.runId == runId && it.provider != "tool" }
            }
        }
    }

    /**
     * Persists an external-provider [PrivacyReceipt] (for example an image generation request sent
     * to fal.ai during an active tool call) into [agentId]'s `events.wal` on [io] (`RAVEN-R7.md`
     * §7). Safe to call from inside a running tool without deadlocking the agent's serial queue.
     */
    public suspend fun recordReceipt(agentId: String, receipt: PrivacyReceipt) {
        if (closed || !AgentDirectory.isValidId(agentId)) return
        val slot = getOrCreateSlotIfOpen(agentId) ?: return
        val event = AgentEvent.PrivacyReceiptRecorded(receipt, receipt.timestampMillis)
        val appended = withContext(io) { slot.appendEventIfOpen(event) }
        if (appended) {
            updates.trySend(HostUpdate.Logged(agentId, event))
        }
    }

    /**
     * Scans all agents in [directory] off the main thread (`io`) and reconciles any open runs left
     * behind by a prior process (`RAVEN-R6.md` §2):
     *
     * - [AgentRunStatus.WaitingForApproval] always stays paused and seeds [observe].
     * - On API 30+ (when [ProcessHost.lastExit] is non-null), [ProcessHost.lastExit] is treated as
     *   describing the previous process **only** when `lastExit.timestampMillis` is at or after the
     *   newest durable event timestamp in that agent's `events.wal`. A newer
     *   [ProcessExitReason.UserRequested] ends the open run with [AgentEvent.RunStopped]; an older
     *   stale record (such as an old force-stop followed by normal use and then a reboot/power loss)
     *   or any non-[ProcessExitReason.UserRequested] reason resumes the run.
     * - On API 26–29 (when [ProcessHost.lastExit] is `null`), checks
     *   `process.work.status("raven:recover")`: [WorkStatus.Idle] indicates a force-stop and ends
     *   the open run with [AgentEvent.RunStopped]; [WorkStatus.Scheduled] or [WorkStatus.Running]
     *   resumes it.
     */
    public fun recoverOpenRuns() {
        recoverOpenRunsInternal(fromWorkHandler = false)
    }

    private fun recoverOpenRunsInternal(fromWorkHandler: Boolean) {
        if (closed) return
        // Read before any resumed run reschedules raven:recover.
        val recoverWorkStatus = process.work.status(RECOVER_WORK_NAME).peek()
        scope.launch(io) {
            if (closed) return@launch
            // ActivityManager is a binder call on API 30+: off the caller thread.
            val exitAtRecovery = process.lastExit
            val profiles =
                try {
                    directory.list()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    return@launch
                }
            for (profile in profiles) {
                if (closed) return@launch
                recoverAgent(profile.id, exitAtRecovery, recoverWorkStatus, fromWorkHandler)
            }
        }
    }

    /**
     * Disposes thermal observers, stops accepting new work, cancels active run coroutines without
     * turning uninterrupted runs into [AgentEvent.RunStopped], and drains + closes every open
     * slot's `events.wal` and `inbox/` on [io].
     *
     * Any turn already stopped via [stop] still finishes writing [AgentEvent.RunStopped] before its
     * slot closes. Idempotent.
     */
    override fun close() {
        val slotsToClose: List<AgentSlot>
        val fgToStop: ForegroundSession?
        synchronized(stateLock) {
            if (closed) return
            closed = true
            pausedForThermal.clear()
            thermalPausedOpenRuns.clear()
            pendingForegroundWakes.clear()
            waitingForExpedited.clear()
            fgToStop = foregroundSession.also { foregroundSession = null }
            slotsToClose = slots.values.toList()
            slots.clear()
        }
        thermalDisposable?.dispose()
        foregroundDisposable?.dispose()
        if (fgToStop != null) {
            fgToStop.stoppedByHost = true
            fgToStop.stateDisposable?.dispose()
            fgToStop.stateDisposable = null
            fgToStop.release.complete(Unit)
            fgToStop.handle?.cancel()
        }
        for (slot in slotsToClose) {
            synchronized(slot.queueLock) {
                if (slot.closingJob != null) continue
                slot.closing = true
                for (run in slot.pendingRuns) {
                    // Do NOT call requestStop(): runs already stopped by stop() keep stoppedByUser
                    // and record RunStopped; uninterrupted runs stay resumable on disk.
                    run.job.cancel()
                }
                val lastTail = slot.tail
                val lastInbox = slot.inboxTail
                val closeTurn =
                    scope.launch(NonCancellable + io, start = CoroutineStart.ATOMIC) {
                        lastTail?.join()
                        lastInbox?.join()
                        try {
                            slot.close()
                        } catch (_: Exception) {
                            // Best-effort close on shutdown.
                        }
                    }
                slot.tail = closeTurn
                slot.closingJob = closeTurn
            }
        }
        updates.close()
        dispatcherJob.cancel()
    }

    // --- internal wake, queue & recovery plumbing -------------------------------------------------

    private fun wakeSlot(
        slot: AgentSlot,
        interactive: Boolean,
        waitForInbox: Job?,
        canStartForeground: Boolean = false,
        allowExpeditedFallback: Boolean = true,
    ): Job? {
        val agentId = slot.agentId
        if (!interactive) {
            val thermal = process.power.thermalStatus.peek()
            when {
                thermal == ThermalStatus.Severe -> {
                    updates.trySend(HostUpdate.DeferThermalSevere(agentId))
                    return null
                }
                thermal.isCriticalOrHigher() -> {
                    synchronized(stateLock) { pausedForThermal += agentId }
                    updates.trySend(HostUpdate.PausedThermalCritical(agentId))
                    return null
                }
            }
        } else {
            // An interactive request supersedes any prior thermal deferral/pause and promotes an
            // already-running background turn on this agent so Critical thermal won't pause it.
            clearThermalWait(agentId)
            synchronized(slot.queueLock) {
                for (run in slot.pendingRuns) {
                    run.interactive = true
                }
            }
        }

        val wakeToken: Long? =
            if (foreground != null && allowExpeditedFallback) {
                when (val mode = ensureForegroundForWake(agentId, canStartForeground)) {
                    is WakeExecutionMode.RunNow -> mode.wakeToken
                    WakeExecutionMode.FallbackExpedited -> {
                        synchronized(stateLock) {
                            waitingForExpedited[agentId] =
                                (waitingForExpedited[agentId] == true) || interactive
                        }
                        enqueueExpeditedWork(agentId)
                        return null
                    }
                }
            } else {
                null
            }

        synchronized(stateLock) { waitingForExpedited.remove(agentId) }

        return synchronized(slot.queueLock) {
            check(!closed && !slot.closing && !slot.closed) {
                "Agent slot '$agentId' is closed"
            }
            val before = slot.tail
            val activeRun = ActiveRun(interactive = interactive)
            // CoroutineStart.ATOMIC ensures a turn cancelled before `io` starts it still waits for
            // `before` inside NonCancellable, preserving strict per-agent queue ordering.
            val turnJob =
                scope.launch(io, start = CoroutineStart.ATOMIC) {
                    try {
                        withContext(NonCancellable) {
                            before?.join()
                            waitForInbox?.join()
                        }
                        ensureActive()
                        check(!slot.closed) { "Agent slot '$agentId' is closed" }
                        executeWakeTurn(slot, activeRun, wakeToken)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        updates.trySend(HostUpdate.Error(agentId, e))
                    } finally {
                        synchronized(slot.queueLock) { slot.pendingRuns.remove(activeRun) }
                        if (wakeToken != null) {
                            updates.trySend(HostUpdate.WakeTokenReleased(wakeToken))
                        }
                    }
                }
            activeRun.job = turnJob
            slot.pendingRuns += activeRun
            slot.tail = turnJob
            turnJob
        }
    }

    private suspend fun executeWakeTurn(slot: AgentSlot, activeRun: ActiveRun, wakeToken: Long?) {
        val agentId = slot.agentId
        val rawEvents = slot.events()
        val rawInbox = slot.inbox()
        val entries = rawEvents.readFrom(0L)
        val preState = AgentReplay.replay(entries)
        val pendingInbox = rawInbox.pending()

        // Nothing in inbox and no interrupted Running run to resume: silent no-op.
        if (pendingInbox.isEmpty() && preState.status != AgentRunStatus.Running) {
            return
        }

        // Stray approval decisions when no run is open: acknowledge quietly without opening a run.
        if (
            preState.activeRunId == null &&
                pendingInbox.all { it.event is InboxEvent.ApprovalDecision }
        ) {
            rawInbox.acknowledgeUpTo(pendingInbox.last().seq)
            return
        }

        // Paused for approval with no matching decision yet: stay cleanly paused without churning.
        if (
            preState.status == AgentRunStatus.WaitingForApproval &&
                !hasMatchingApproval(preState, pendingInbox)
        ) {
            return
        }

        // Snapshot app-supplied runtime config on scope's thread before entering the model loop.
        val config =
            withContext(scopeDispatcher) {
                if (closed || slot.closing) null else factory.create(agentId)
            } ?: return

        currentCoroutineContext().ensureActive()
        check(!slot.closed) { "Agent slot '$agentId' is closed" }

        val resumingInterrupted = preState.status == AgentRunStatus.Running
        val wakingFromApproval = preState.status == AgentRunStatus.WaitingForApproval
        val resumed = resumingInterrupted || wakingFromApproval
        val runId = preState.activeRunId ?: "run_${preState.runCount + 1}"

        var runStoppedLogged: String? = null
        var runFinishedLogged: AgentEvent.RunFinished? = null

        val observedEvents =
            ObservedAgentLog(rawEvents) { event ->
                when (event) {
                    is AgentEvent.RunStopped -> runStoppedLogged = event.runId
                    is AgentEvent.RunFinished -> runFinishedLogged = event
                    else -> Unit
                }
                updates.trySend(HostUpdate.Logged(agentId, event))
            }

        val runner =
            AgentRunner(
                agentId = agentId,
                model = config.model,
                systemPrompt = config.systemPrompt,
                provider = config.provider,
                tools = config.tools,
                eventLog = observedEvents,
                inbox = rawInbox,
                vault = config.vault,
                scope = config.scope,
                clock = clock,
                reasoningEffort = config.reasoningEffort,
                maxTokens = config.maxTokens,
                maxTurnsPerRun = config.maxTurnsPerRun,
                systemPromptSource = config.systemPromptSource,
                contextExchanges = config.contextExchanges,
                contextChars = config.contextChars,
                maxResumes = config.maxResumes,
                scopeStore = config.scopeStore ?: scopeStore,
                phonePool = config.phonePool ?: phonePool,
                approvalProofs = approvalProofs,
                sensitiveFilterMode = sensitiveFilterMode,
                timeZone = config.timeZone,
                readImage = config.readImage,
            )

        val stoppedBeforeStart =
            synchronized(slot.queueLock) {
                activeRun.runner = runner
                if (activeRun.stoppedByUser) {
                    runner.requestStop()
                    true
                } else {
                    false
                }
            }
        if (stoppedBeforeStart) return

        val initialText =
            if (resumed) extractActiveRunAssistantText(entries, runId) else ""
        val initialToolCalls =
            if (resumed) extractActiveRunToolCalls(entries, runId) else emptyList()
        updates.trySend(
            HostUpdate.RunStarted(
                agentId = agentId,
                runId = runId,
                resumed = resumed,
                resumingInterrupted = resumingInterrupted,
                initialText = initialText,
                initialToolCalls = initialToolCalls,
                wakeToken = wakeToken,
            )
        )

        var becameInactiveSent = false
        try {
            val result =
                runner.runPending { streamEvent ->
                    updates.trySend(HostUpdate.Stream(agentId, runId, streamEvent))
                }
            becameInactiveSent = true
            updates.trySend(HostUpdate.RunSettled(agentId, result))
        } catch (ce: CancellationException) {
            val finished = runFinishedLogged
            val stoppedId = runStoppedLogged
            becameInactiveSent = true
            when {
                finished != null ->
                    updates.trySend(
                        HostUpdate.RunSettled(
                            agentId = agentId,
                            result =
                                AgentRunResult(
                                    runId = finished.runId,
                                    status = AgentRunStatus.Completed,
                                    finalText = finished.finalText,
                                ),
                        )
                    )
                stoppedId != null ->
                    updates.trySend(
                        HostUpdate.RunSettled(
                            agentId = agentId,
                            result = AgentRunResult(runId = stoppedId, status = AgentRunStatus.Stopped),
                        )
                    )
                else -> updates.trySend(HostUpdate.RunInterrupted(agentId))
            }
            throw ce
        } finally {
            synchronized(slot.queueLock) { activeRun.runner = null }
            if (!becameInactiveSent) {
                updates.trySend(HostUpdate.RunInterrupted(agentId))
            }
        }
    }

    private fun stopSlot(slot: AgentSlot) {
        cancelPendingRuns(slot, userStop = true)
        val agentId = slot.agentId
        queueMaintenance(slot) {
            if (!slot.hasEventLogFile()) return@queueMaintenance
            val rawLog = slot.events()
            val activeRunId = AgentReplay.replay(rawLog).activeRunId ?: return@queueMaintenance
            val observed = ObservedAgentLog(rawLog) { updates.trySend(HostUpdate.Logged(agentId, it)) }
            observed.append(
                AgentEvent.RunStopped(
                    runId = activeRunId,
                    partialText = "",
                    timestampMillis = clock.nowMillis(),
                    tainted = false,
                )
            )
            updates.trySend(
                HostUpdate.RunSettled(
                    agentId = agentId,
                    result = AgentRunResult(runId = activeRunId, status = AgentRunStatus.Stopped),
                )
            )
        }
    }

    private fun cancelPendingRuns(slot: AgentSlot, userStop: Boolean) {
        synchronized(slot.queueLock) {
            for (run in slot.pendingRuns) {
                if (userStop) {
                    run.stoppedByUser = true
                    run.runner?.requestStop()
                }
                run.job.cancel()
            }
        }
    }

    /**
     * Queues a non-cancellable maintenance turn on [slot] (`io`), matching `RavenReplies.queue`:
     * runs strictly after everything queued before it and does nothing once the slot is closed.
     */
    private fun queueMaintenance(slot: AgentSlot, work: suspend () -> Unit): Job =
        slot.enqueueTurn { before ->
            scope.launch(NonCancellable + io, start = CoroutineStart.ATOMIC) {
                before?.join()
                if (slot.closed) return@launch
                try {
                    work()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    updates.trySend(HostUpdate.Error(slot.agentId, e))
                }
            }
        }

    private fun recoverAgent(
        agentId: String,
        exitAtRecovery: ProcessExit?,
        recoverWorkStatus: WorkStatus,
        fromWorkHandler: Boolean,
    ) {
        val slot = getOrCreateSlotIfOpen(agentId) ?: return
        slot.enqueueTurn { before ->
            scope.launch(io, start = CoroutineStart.ATOMIC) {
                withContext(NonCancellable) { before?.join() }
                if (closed || slot.closed) return@launch
                // If an explicit wake/enqueue is already active for this agent, let it handle the log.
                val alreadyActive = synchronized(slot.queueLock) { slot.pendingRuns.isNotEmpty() }
                if (alreadyActive) return@launch
                if (!slot.hasEventLogFile()) return@launch

                try {
                    val rawLog = slot.events()
                    val entries = rawLog.readFrom(0L)
                    val state = AgentReplay.replay(entries)
                    when (state.status) {
                        AgentRunStatus.WaitingForApproval -> {
                            // WaitingForApproval ALWAYS stays paused across restarts (RAVEN-R6.md §2).
                            updates.trySend(
                                HostUpdate.SeedState(
                                    agentId = agentId,
                                    state = liveStateFromReplay(agentId, entries, state),
                                )
                            )
                        }
                        AgentRunStatus.Running -> {
                            val activeRunId = state.activeRunId ?: return@launch
                            val lastEventTimeMillis =
                                entries.maxOfOrNull { it.event.timestampMillis } ?: Long.MIN_VALUE
                            if (shouldStopOnRecovery(exitAtRecovery, lastEventTimeMillis, recoverWorkStatus)) {
                                val observed =
                                    ObservedAgentLog(rawLog) {
                                        updates.trySend(HostUpdate.Logged(agentId, it))
                                    }
                                observed.append(
                                    AgentEvent.RunStopped(
                                        runId = activeRunId,
                                        partialText = "",
                                        timestampMillis = clock.nowMillis(),
                                        tainted = false,
                                    )
                                )
                                updates.trySend(
                                    HostUpdate.RunSettled(
                                        agentId = agentId,
                                        result =
                                            AgentRunResult(
                                                runId = activeRunId,
                                                status = AgentRunStatus.Stopped,
                                            ),
                                    )
                                )
                            } else {
                                updates.trySend(
                                    HostUpdate.RecoverWake(
                                        agentId = agentId,
                                        fromWorkHandler = fromWorkHandler,
                                    )
                                )
                            }
                        }
                        else -> Unit
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    updates.trySend(HostUpdate.Error(agentId, e))
                }
            }
        }
    }

    // --- thermal & Work handlers (on scope thread) ------------------------------------------------

    private fun onThermalStatusChanged(status: ThermalStatus) {
        if (closed) return
        when {
            status.isCriticalOrHigher() -> {
                val backgroundSlots =
                    synchronized(stateLock) { slots.values.filter { !it.closing && !it.closed } }
                for (slot in backgroundSlots) {
                    var pausedAny = false
                    synchronized(slot.queueLock) {
                        for (run in slot.pendingRuns) {
                            // Only a background turn whose runner hasn't started pauses. A started
                            // run finishes: cancelling it would resume as if it had crashed, spending
                            // the run's resume budget (maxResumes) on a pause.
                            if (!run.interactive && run.runner == null) {
                                run.job.cancel()
                                pausedAny = true
                            }
                        }
                    }
                    if (pausedAny) {
                        synchronized(stateLock) {
                            pausedForThermal += slot.agentId
                            thermalPausedOpenRuns += slot.agentId
                        }
                        emitEvent(slot.agentId, AgentHostEvent.WakeDeferred(AgentDeferReason.ThermalCritical))
                    }
                }
            }
            status == ThermalStatus.Severe -> {
                // Cooled from Critical to Severe: hand paused agents to the 15-minute Severe Work deferral.
                val toDefer =
                    synchronized(stateLock) {
                        pausedForThermal.toList().also { pausedForThermal.clear() }
                    }
                for (agentId in toDefer) {
                    scheduleThermalDeferWork(agentId)
                    emitEvent(agentId, AgentHostEvent.WakeDeferred(AgentDeferReason.ThermalSevere))
                }
            }
            else -> {
                // Cooled below Severe: resume any background agents paused at Critical+.
                val toResume =
                    synchronized(stateLock) {
                        pausedForThermal.toList().also {
                            pausedForThermal.clear()
                            thermalPausedOpenRuns.clear()
                        }
                    }
                for (agentId in toResume) {
                    val slot = getOrCreateSlotIfOpen(agentId) ?: continue
                    val lastInbox = synchronized(slot.queueLock) { slot.inboxTail }
                    wakeSlot(
                        slot = slot,
                        interactive = false,
                        waitForInbox = lastInbox,
                    )
                }
                syncRecoverWork()
            }
        }
    }

    private fun handleRecoverWork(): WorkResult {
        if (closed) return WorkResult.Success
        val thermal = process.power.thermalStatus.peek()
        if (thermal >= ThermalStatus.Severe) {
            return WorkResult.Retry
        }
        val anyActive =
            synchronized(stateLock) { runningAgents.isNotEmpty() || thermalPausedOpenRuns.isNotEmpty() }
        if (anyActive) {
            return WorkResult.Retry
        }
        recoverOpenRunsInternal(fromWorkHandler = true)
        return WorkResult.Success
    }

    private suspend fun handleDeferredWakeWork(agentId: String): WorkResult {
        if (closed || agentId.isBlank()) return WorkResult.Success
        val thermal = process.power.thermalStatus.peek()
        return when {
            thermal == ThermalStatus.Severe -> WorkResult.Retry
            thermal.isCriticalOrHigher() -> {
                synchronized(stateLock) { pausedForThermal += agentId }
                updates.trySend(HostUpdate.PausedThermalCritical(agentId))
                WorkResult.Success
            }
            else -> {
                val slot = getOrCreateSlotIfOpen(agentId) ?: return WorkResult.Success
                val lastInbox = synchronized(slot.queueLock) { slot.inboxTail }
                val job =
                    wakeSlot(
                        slot = slot,
                        interactive = false,
                        waitForInbox = lastInbox,
                        canStartForeground = false,
                        allowExpeditedFallback = false,
                    )
                job?.join()
                WorkResult.Success
            }
        }
    }

    private suspend fun handleExpeditedWork(agentId: String): WorkResult {
        if (closed || agentId.isBlank()) return WorkResult.Success
        val wasInteractive = synchronized(stateLock) { waitingForExpedited.remove(agentId) } ?: false
        if (!wasInteractive) {
            val thermal = process.power.thermalStatus.peek()
            when {
                thermal == ThermalStatus.Severe -> return WorkResult.Retry
                thermal.isCriticalOrHigher() -> {
                    synchronized(stateLock) { pausedForThermal += agentId }
                    updates.trySend(HostUpdate.PausedThermalCritical(agentId))
                    return WorkResult.Success
                }
            }
        }
        val slot = getOrCreateSlotIfOpen(agentId) ?: return WorkResult.Success
        val lastInbox = synchronized(slot.queueLock) { slot.inboxTail }
        val job =
            wakeSlot(
                slot = slot,
                interactive = wasInteractive,
                waitForInbox = lastInbox,
                canStartForeground = false,
                allowExpeditedFallback = false,
            )
        job?.join()
        return WorkResult.Success
    }

    private fun clearThermalWait(agentId: String) {
        synchronized(stateLock) {
            pausedForThermal.remove(agentId)
            thermalPausedOpenRuns.remove(agentId)
        }
        updates.trySend(HostUpdate.CancelThermalDefer(agentId))
    }

    private fun clearExpeditedWait(agentId: String) {
        val removed = synchronized(stateLock) { waitingForExpedited.remove(agentId) != null }
        if (removed) {
            updates.trySend(HostUpdate.CancelExpeditedWork(agentId))
        }
    }

    private fun enqueueExpeditedWork(agentId: String) {
        if (closed) return
        process.work.enqueue(
            Work(
                name = expeditedWorkName(agentId),
                handler = EXPEDITED_WORK_HANDLER,
                payload = agentId,
                schedule = WorkSchedule.Once(expedited = true),
                constraints = Constraints(network = Network.Connected),
            )
        )
    }

    private fun ensureForegroundForWake(
        agentId: String,
        canStartForeground: Boolean,
    ): WakeExecutionMode {
        val fgConfig = foreground ?: return WakeExecutionMode.RunNow(wakeToken = null)
        synchronized(stateLock) {
            if (closed) return WakeExecutionMode.RunNow(wakeToken = null)
            if (foregroundSession != null) {
                val token = nextWakeToken.getAndIncrement()
                pendingForegroundWakes[token] = agentId
                return WakeExecutionMode.RunNow(wakeToken = token)
            }
        }
        // Never attempt startForegroundService from background without an explicit OS exemption
        // (such as BOOT_COMPLETED or an inexact alarm).
        if (!canStartForeground && !process.isForeground.peek()) {
            return WakeExecutionMode.FallbackExpedited
        }
        val initialIds = synchronized(stateLock) { (runningAgents + agentId).toList() }
        val startedSession = startForegroundSession(fgConfig, initialIds) ?: return WakeExecutionMode.FallbackExpedited
        val token = nextWakeToken.getAndIncrement()
        val installed =
            synchronized(stateLock) {
                if (closed) {
                    false
                } else if (foregroundSession == null) {
                    foregroundSession = startedSession
                    pendingForegroundWakes[token] = agentId
                    true
                } else {
                    pendingForegroundWakes[token] = agentId
                    false
                }
            }
        if (!installed) {
            startedSession.stoppedByHost = true
            startedSession.stateDisposable?.dispose()
            startedSession.stateDisposable = null
            startedSession.release.complete(Unit)
            startedSession.handle?.cancel()
            if (closed) return WakeExecutionMode.RunNow(wakeToken = null)
        }
        return WakeExecutionMode.RunNow(wakeToken = token)
    }

    private fun startForegroundSession(
        fgConfig: AgentForegroundConfig,
        initialIds: List<String>,
    ): ForegroundSession? {
        val session = ForegroundSession(release = CompletableDeferred())
        val initialText = fgConfig.formatText(initialIds)
        val start =
            process.foreground.start(
                type = fgConfig.type,
                notification =
                    Notification(
                        id = fgConfig.notificationId,
                        channel = fgConfig.channelId,
                        title = fgConfig.title,
                        text = initialText,
                        onlyAlertOnce = true,
                    ),
                stoppable = true,
            ) { fgScope ->
                session.scope = fgScope
                val activeNow = synchronized(stateLock) { runningAgents.toList() }
                if (activeNow.isNotEmpty()) {
                    fgScope.update(text = fgConfig.formatText(activeNow))
                }
                try {
                    session.release.await()
                } catch (ce: CancellationException) {
                    if (
                        !session.stoppedByHost &&
                            session.handle?.result?.peek() != ForegroundState.TimedOut
                    ) {
                        stopAll()
                    }
                    throw ce
                } finally {
                    updates.trySend(HostUpdate.ForegroundEnded(session))
                }
            }
        val handle =
            when (start) {
                ForegroundStart.NotAllowed -> return null
                is ForegroundStart.Started -> start.handle
            }
        session.handle = handle
        if (!process.owner.isDisposed) {
            val disposable =
                runWithOwner(process.owner) {
                    effect({ handle.result.value }) { state, _ ->
                        if (state != ForegroundState.Running) {
                            session.stateDisposable?.dispose()
                            session.stateDisposable = null
                            if (state == ForegroundState.Cancelled && !session.stoppedByHost) {
                                stopAll()
                            }
                            updates.trySend(HostUpdate.ForegroundEnded(session))
                        }
                    }
                }
            session.stateDisposable = disposable
            if (handle.result.peek() != ForegroundState.Running) {
                disposable.dispose()
                session.stateDisposable = null
            }
        }
        return session
    }

    private fun stopForegroundSession(session: ForegroundSession) {
        synchronized(stateLock) {
            if (foregroundSession === session) {
                foregroundSession = null
            }
        }
        session.stoppedByHost = true
        session.stateDisposable?.dispose()
        session.stateDisposable = null
        session.release.complete(Unit)
    }

    private fun syncForeground() {
        val fgConfig = foreground ?: return
        if (closed) return
        val activeIds: List<String>
        val hasPending: Boolean
        val session: ForegroundSession?
        synchronized(stateLock) {
            activeIds = runningAgents.toList()
            hasPending = pendingForegroundWakes.isNotEmpty()
            session = foregroundSession
        }
        if (activeIds.isNotEmpty()) {
            if (session != null) {
                session.scope?.update(text = fgConfig.formatText(activeIds))
            } else if (process.isForeground.peek()) {
                val started = startForegroundSession(fgConfig, activeIds)
                if (started != null) {
                    synchronized(stateLock) {
                        if (!closed && foregroundSession == null) {
                            foregroundSession = started
                        } else {
                            started.stoppedByHost = true
                            started.stateDisposable?.dispose()
                            started.release.complete(Unit)
                            started.handle?.cancel()
                        }
                    }
                }
            }
        } else if (!hasPending && session != null) {
            stopForegroundSession(session)
        }
    }

    private fun onAppForegroundChanged(isForeground: Boolean) {
        if (closed || !isForeground) return
        // Promote any agents waiting for expedited Work (for example from cold-start recovery
        // before Activity.onStart) now that the app is in the foreground.
        val promoted =
            synchronized(stateLock) {
                waitingForExpedited.entries.map { it.key to it.value }.also {
                    waitingForExpedited.clear()
                }
            }
        for ((agentId, interactive) in promoted) {
            process.work.cancel(expeditedWorkName(agentId))
            val slot = getOrCreateSlotIfOpen(agentId) ?: continue
            val lastInbox = synchronized(slot.queueLock) { slot.inboxTail }
            wakeSlot(
                slot = slot,
                interactive = interactive,
                waitForInbox = lastInbox,
                canStartForeground = true,
            )
        }
        syncForeground()
    }

    private fun scheduleThermalDeferWork(agentId: String) {
        if (closed) return
        process.work.enqueue(
            Work(
                name = deferWorkName(agentId),
                handler = WAKE_WORK_HANDLER,
                payload = agentId,
                schedule = WorkSchedule.Once(delay = THERMAL_DEFER_DELAY),
                constraints = Constraints(network = Network.Connected),
            )
        )
    }

    private fun syncRecoverWork() {
        if (closed) return
        val shouldSchedule =
            synchronized(stateLock) { runningAgents.isNotEmpty() || thermalPausedOpenRuns.isNotEmpty() }
        if (shouldSchedule && !recoverWorkScheduled) {
            recoverWorkScheduled = true
            process.work.enqueue(
                Work(
                    name = RECOVER_WORK_NAME,
                    handler = RECOVER_WORK_HANDLER,
                    schedule = WorkSchedule.Once(delay = RECOVER_DELAY),
                    constraints = Constraints(network = Network.Connected),
                )
            )
        } else if (!shouldSchedule && recoverWorkScheduled) {
            recoverWorkScheduled = false
            process.work.cancel(RECOVER_WORK_NAME)
        }
    }

    // --- scope-thread state & event dispatch ------------------------------------------------------

    private fun applyUpdate(update: HostUpdate) {
        if (closed) return
        when (update) {
            is HostUpdate.RunStarted -> {
                synchronized(stateLock) {
                    runningAgents += update.agentId
                    thermalPausedOpenRuns.remove(update.agentId)
                    if (update.wakeToken != null) {
                        pendingForegroundWakes.remove(update.wakeToken)
                    }
                }
                turnBoundaries[update.agentId] = update.initialText.isNotEmpty()
                liveSignal(update.agentId).value =
                    AgentLiveState(
                        agentId = update.agentId,
                        status = AgentRunStatus.Running,
                        runId = update.runId,
                        streamingText = update.initialText,
                        toolCalls = update.initialToolCalls,
                        resuming = update.resumingInterrupted,
                    )
                syncRecoverWork()
                syncForeground()
                emitEvent(update.agentId, AgentHostEvent.RunStarted(update.runId, update.resumed))
            }
            is HostUpdate.Stream -> {
                applyStreamToLiveState(update.agentId, update.runId, update.event)
                emitEvent(update.agentId, AgentHostEvent.Stream(update.runId, update.event))
            }
            is HostUpdate.Logged -> {
                applyLoggedToLiveState(update.agentId, update.event)
                emitEvent(update.agentId, AgentHostEvent.Logged(update.event))
            }
            is HostUpdate.RunSettled -> {
                synchronized(stateLock) {
                    runningAgents.remove(update.agentId)
                    thermalPausedOpenRuns.remove(update.agentId)
                }
                applySettledToLiveState(update.agentId, update.result)
                syncRecoverWork()
                syncForeground()
                emitEvent(update.agentId, AgentHostEvent.RunSettled(update.result))
            }
            is HostUpdate.RunInterrupted -> {
                synchronized(stateLock) { runningAgents.remove(update.agentId) }
                syncRecoverWork()
                syncForeground()
            }
            is HostUpdate.SeedState -> {
                liveSignal(update.agentId).value = update.state
                val pending = update.state.pendingApproval
                if (update.state.status == AgentRunStatus.WaitingForApproval && pending != null) {
                    emitEvent(
                        update.agentId,
                        AgentHostEvent.RunSettled(
                            AgentRunResult(
                                runId = update.state.runId.orEmpty(),
                                status = AgentRunStatus.WaitingForApproval,
                                pendingApproval = pending,
                            )
                        ),
                    )
                }
            }
            is HostUpdate.ClearState -> {
                synchronized(stateLock) {
                    runningAgents.remove(update.agentId)
                    thermalPausedOpenRuns.remove(update.agentId)
                }
                turnBoundaries.remove(update.agentId)
                liveSignal(update.agentId).value = null
                syncRecoverWork()
                syncForeground()
            }
            is HostUpdate.RecoverWake -> {
                val slot = getOrCreateSlotIfOpen(update.agentId) ?: return
                val lastInbox = synchronized(slot.queueLock) { slot.inboxTail }
                wakeSlot(
                    slot = slot,
                    interactive = false,
                    waitForInbox = lastInbox,
                    canStartForeground = false,
                    allowExpeditedFallback = !update.fromWorkHandler,
                )
            }
            is HostUpdate.DeferThermalSevere -> {
                scheduleThermalDeferWork(update.agentId)
                emitEvent(update.agentId, AgentHostEvent.WakeDeferred(AgentDeferReason.ThermalSevere))
            }
            is HostUpdate.PausedThermalCritical -> {
                emitEvent(update.agentId, AgentHostEvent.WakeDeferred(AgentDeferReason.ThermalCritical))
            }
            is HostUpdate.Thermal -> onThermalStatusChanged(update.status)
            is HostUpdate.CancelThermalDefer -> {
                process.work.cancel(deferWorkName(update.agentId))
            }
            is HostUpdate.CancelExpeditedWork -> {
                process.work.cancel(expeditedWorkName(update.agentId))
            }
            is HostUpdate.WakeTokenReleased -> {
                synchronized(stateLock) { pendingForegroundWakes.remove(update.token) }
                syncForeground()
            }
            is HostUpdate.ForegroundEnded -> {
                val cleared =
                    synchronized(stateLock) {
                        if (foregroundSession === update.session) {
                            foregroundSession = null
                            true
                        } else {
                            false
                        }
                    }
                if (cleared) {
                    update.session.stateDisposable?.dispose()
                    update.session.stateDisposable = null
                }
            }
            is HostUpdate.AppForegroundChanged -> onAppForegroundChanged(update.isForeground)
            is HostUpdate.Error -> {
                synchronized(stateLock) { runningAgents.remove(update.agentId) }
                syncRecoverWork()
                syncForeground()
                emitEvent(update.agentId, AgentHostEvent.Error(update.error))
            }
        }
    }

    private fun applyStreamToLiveState(agentId: String, runId: String?, event: ModelStreamEvent) {
        val sig = liveSignal(agentId)
        val current =
            sig.peek()
                ?: AgentLiveState(agentId = agentId, status = AgentRunStatus.Running, runId = runId)
        when (event) {
            is ModelStreamEvent.ReasoningDelta -> {
                if (event.text.isNotEmpty()) {
                    sig.value =
                        current.copy(
                            streamingReasoning = current.streamingReasoning + event.text,
                            resuming = false,
                        )
                }
            }
            is ModelStreamEvent.TextDelta -> {
                if (event.text.isNotEmpty()) {
                    val newTurn = turnBoundaries[agentId] == true
                    val prefix =
                        if (newTurn && current.streamingText.isNotEmpty()) "\n\n" else ""
                    turnBoundaries[agentId] = false
                    sig.value =
                        current.copy(
                            streamingText = current.streamingText + prefix + event.text,
                            resuming = false,
                        )
                }
            }
            is ModelStreamEvent.Completed -> {
                turnBoundaries[agentId] = true
            }
        }
    }

    private fun applyLoggedToLiveState(agentId: String, event: AgentEvent) {
        val sig = liveSignal(agentId)
        val current = sig.peek() ?: return
        when (event) {
            is AgentEvent.ToolCallRequested -> {
                val updated =
                    current.toolCalls +
                        AgentToolCallState(
                            callId = event.callId,
                            toolName = event.toolName,
                            argumentsJson = event.argumentsJson,
                            status = AgentToolCallStatus.Running,
                        )
                sig.value = current.copy(toolCalls = updated)
            }
            is AgentEvent.ToolResult -> {
                val idx =
                    current.toolCalls.indexOfLast {
                        it.callId == event.callId && it.status == AgentToolCallStatus.Running
                    }
                if (idx >= 0) {
                    val nextStatus =
                        if (event.isError) AgentToolCallStatus.Failed else AgentToolCallStatus.Done
                    val updated =
                        current.toolCalls.toMutableList().also {
                            it[idx] = it[idx].copy(status = nextStatus)
                        }
                    sig.value = current.copy(toolCalls = updated)
                }
            }
            is AgentEvent.ApprovalRequested -> {
                sig.value =
                    current.copy(
                        pendingApproval =
                            PendingApproval(
                                approvalId = event.approvalId,
                                runId = event.runId,
                                callId = event.callId,
                                toolName = event.toolName,
                                argumentsJson = event.argumentsJson,
                                reason = event.reason,
                                tainted = event.tainted,
                                kind = event.kind,
                                missingCapabilities = event.missingCapabilities,
                                taintSources = event.taintSources,
                            )
                    )
            }
            is AgentEvent.ApprovalResolved -> {
                sig.value = current.copy(pendingApproval = null)
            }
            else -> Unit
        }
    }

    private fun applySettledToLiveState(agentId: String, result: AgentRunResult) {
        val sig = liveSignal(agentId)
        val current =
            sig.peek()
                ?: AgentLiveState(
                    agentId = agentId,
                    status = result.status,
                    runId = result.runId.ifEmpty { null },
                )
        val resolvedCalls =
            if (result.status == AgentRunStatus.Stopped || result.status == AgentRunStatus.Failed) {
                current.toolCalls.map { call ->
                    if (call.status == AgentToolCallStatus.Running) {
                        call.copy(status = AgentToolCallStatus.Failed)
                    } else {
                        call
                    }
                }
            } else {
                current.toolCalls
            }
        sig.value =
            when (result.status) {
                AgentRunStatus.Completed ->
                    current.copy(
                        status = AgentRunStatus.Completed,
                        runId = result.runId.ifEmpty { current.runId },
                        streamingText = current.streamingText.ifEmpty { result.finalText.orEmpty() },
                        toolCalls = resolvedCalls,
                        pendingApproval = null,
                        lastError = null,
                        lastErrorKind = null,
                        resuming = false,
                    )
                AgentRunStatus.WaitingForApproval ->
                    current.copy(
                        status = AgentRunStatus.WaitingForApproval,
                        runId = result.runId.ifEmpty { current.runId },
                        toolCalls = resolvedCalls,
                        pendingApproval = result.pendingApproval,
                        resuming = false,
                    )
                AgentRunStatus.Stopped ->
                    current.copy(
                        status = AgentRunStatus.Stopped,
                        runId = result.runId.ifEmpty { current.runId },
                        toolCalls = resolvedCalls,
                        pendingApproval = null,
                        resuming = false,
                    )
                AgentRunStatus.Failed ->
                    current.copy(
                        status = AgentRunStatus.Failed,
                        runId = result.runId.ifEmpty { current.runId },
                        toolCalls = resolvedCalls,
                        pendingApproval = null,
                        lastError = result.error,
                        lastErrorKind = result.errorKind,
                        resuming = false,
                    )
                else ->
                    current.copy(
                        status = result.status,
                        runId = result.runId.ifEmpty { current.runId },
                        resuming = false,
                    )
            }
    }

    private fun emitEvent(agentId: String, event: AgentHostEvent) {
        val snapshot = synchronized(stateLock) { listeners.toList() }
        for (listener in snapshot) {
            listener(agentId, event)
        }
    }

    private fun liveSignal(agentId: String): Signal<AgentLiveState?> =
        synchronized(stateLock) {
            liveSignals.getOrPut(agentId) {
                externalSignal(
                    initial = null,
                    equality = Equality.Structural,
                    lane = Lane.Immediate,
                )
            }
        }

    private fun requireOpenSlot(agentId: String): AgentSlot =
        synchronized(stateLock) {
            check(!closed) { "AgentHost is closed" }
            val existing = slots[agentId]
            if (existing != null) {
                check(!existing.closing && !existing.closed) {
                    "Agent slot '$agentId' is closed"
                }
                existing
            } else {
                AgentSlot(agentId = agentId, root = directory.home(agentId).root).also {
                    slots[agentId] = it
                }
            }
        }

    private fun getOrCreateSlotIfOpen(agentId: String): AgentSlot? =
        synchronized(stateLock) {
            if (closed) return null
            val existing = slots[agentId]
            if (existing != null) {
                if (existing.closing || existing.closed) null else existing
            } else {
                AgentSlot(agentId = agentId, root = directory.home(agentId).root).also {
                    slots[agentId] = it
                }
            }
        }

    private sealed interface HostUpdate {
        class RunStarted(
            val agentId: String,
            val runId: String,
            val resumed: Boolean,
            val resumingInterrupted: Boolean,
            val initialText: String,
            val initialToolCalls: List<AgentToolCallState>,
            val wakeToken: Long?,
        ) : HostUpdate

        class Stream(val agentId: String, val runId: String?, val event: ModelStreamEvent) :
            HostUpdate

        class Logged(val agentId: String, val event: AgentEvent) : HostUpdate

        class RunSettled(val agentId: String, val result: AgentRunResult) : HostUpdate

        class RunInterrupted(val agentId: String) : HostUpdate

        class SeedState(val agentId: String, val state: AgentLiveState) : HostUpdate

        class ClearState(val agentId: String) : HostUpdate

        class RecoverWake(val agentId: String, val fromWorkHandler: Boolean) : HostUpdate

        class DeferThermalSevere(val agentId: String) : HostUpdate

        class PausedThermalCritical(val agentId: String) : HostUpdate

        class CancelThermalDefer(val agentId: String) : HostUpdate

        class CancelExpeditedWork(val agentId: String) : HostUpdate

        class WakeTokenReleased(val token: Long) : HostUpdate

        class ForegroundEnded(val session: ForegroundSession) : HostUpdate

        class AppForegroundChanged(val isForeground: Boolean) : HostUpdate

        class Thermal(val status: ThermalStatus) : HostUpdate

        class Error(val agentId: String, val error: Throwable) : HostUpdate
    }

    public companion object {
        /** Name of the background recovery `Work` job kept scheduled while any agent is running. */
        public const val RECOVER_WORK_NAME: String = "raven:recover"

        /** Registered `WorkScheduler` handler name for [RECOVER_WORK_NAME]. */
        public const val RECOVER_WORK_HANDLER: String = "raven.recover"

        /** Registered `WorkScheduler` handler name for thermally deferred background wakes. */
        public const val WAKE_WORK_HANDLER: String = "raven.wake"

        /**
         * Registered `WorkScheduler` handler name for expedited background wakes used when
         * foreground-service promotion is ineligible or returns [ForegroundStart.NotAllowed]
         * (`RAVEN-R6.md` §3).
         */
        public const val EXPEDITED_WORK_HANDLER: String = "raven.expedited"

        /** Delay before [RECOVER_WORK_NAME] fires to recover an interrupted run (`RAVEN-R6.md` §3). */
        public val RECOVER_DELAY: Duration = 30.seconds

        /** Delay before a [ThermalStatus.Severe]-deferred background wake retries (`RAVEN-R6.md` §3). */
        public val THERMAL_DEFER_DELAY: Duration = 15.minutes

        /** Default maximum number of entries returned by [readActivity] (`RAVEN-R7.md` §3). */
        public const val DEFAULT_ACTIVITY_LIMIT: Int = 200

        private fun isActivityEvent(event: AgentEvent): Boolean =
            when (event) {
                is AgentEvent.ToolCallRequested,
                is AgentEvent.ApprovalRequested,
                is AgentEvent.ApprovalResolved,
                is AgentEvent.ToolResult,
                is AgentEvent.CapabilityGranted,
                is AgentEvent.PrivacyReceiptRecorded -> true
                else -> false
            }

        /** Returns the deterministic `Work` job name used for a thermally deferred wake of [agentId]. */
        public fun deferWorkName(agentId: String): String = "raven:defer:$agentId"

        /**
         * Returns the deterministic `Work` job name used for an expedited fallback wake of
         * [agentId] when foreground-service start is not allowed (`RAVEN-R6.md` §3).
         */
        public fun expeditedWorkName(agentId: String): String = "raven:expedited:$agentId"

        /**
         * Determines whether an open [AgentRunStatus.Running] run should end with
         * [AgentEvent.RunStopped] instead of resuming (`RAVEN-R6.md` §2):
         *
         * - When [lastExit] is present (API 30+), only trust it if [ProcessExit.timestampMillis] is
         *   at or after [lastEventTimeMillis] (the newest durable event timestamp in `events.wal`).
         *   Reboots and power losses leave no exit record, so an older stale `UserRequested` exit
         *   from days ago must NOT stop a newer run.
         * - When [lastExit] is `null` (API 26–29), force-stop clears all `JobScheduler` jobs
         *   ([WorkStatus.Idle]), whereas crashes, `kill -9`, and reboots keep [RECOVER_WORK_NAME]
         *   scheduled or running.
         */
        internal fun shouldStopOnRecovery(
            lastExit: ProcessExit?,
            lastEventTimeMillis: Long,
            recoverWorkStatus: WorkStatus,
        ): Boolean =
            if (lastExit != null) {
                lastExit.timestampMillis >= lastEventTimeMillis &&
                    lastExit.reason == ProcessExitReason.UserRequested
            } else {
                recoverWorkStatus == WorkStatus.Idle
            }

        private fun InboxEvent.isInteractiveByDefault(): Boolean =
            when (this) {
                is InboxEvent.UserMessage,
                is InboxEvent.ApprovalDecision,
                is InboxEvent.UiToolRequest -> true
                is InboxEvent.TimerFired,
                is InboxEvent.ExternalEvent -> false
            }

        private fun ThermalStatus.isCriticalOrHigher(): Boolean =
            this == ThermalStatus.Critical ||
                this == ThermalStatus.Emergency ||
                this == ThermalStatus.Shutdown

        private fun hasMatchingApproval(
            state: AgentReplayState,
            pendingInbox: List<InboxEntry>,
        ): Boolean {
            val awaiting = state.pendingApproval ?: return false
            return pendingInbox.any {
                (it.event as? InboxEvent.ApprovalDecision)?.approvalId == awaiting.approvalId
            }
        }

        private fun liveStateFromReplay(
            agentId: String,
            entries: List<AgentEventEntry>,
            state: AgentReplayState,
        ): AgentLiveState =
            AgentLiveState(
                agentId = agentId,
                status = state.status,
                runId = state.activeRunId,
                streamingText = extractActiveRunAssistantText(entries, state.activeRunId),
                toolCalls = extractActiveRunToolCalls(entries, state.activeRunId),
                pendingApproval = state.pendingApproval,
                lastError = state.lastError,
                lastErrorKind = state.lastErrorKind,
            )

        private fun extractActiveRunAssistantText(
            entries: List<AgentEventEntry>,
            runId: String?,
        ): String {
            if (runId == null) return ""
            val parts = ArrayList<String>()
            for (entry in entries) {
                val ev = entry.event
                if (ev is AgentEvent.AssistantMessage && ev.runId == runId && ev.text.isNotEmpty()) {
                    parts += ev.text
                }
            }
            return parts.joinToString("\n\n")
        }

        private fun extractActiveRunToolCalls(
            entries: List<AgentEventEntry>,
            runId: String?,
        ): List<AgentToolCallState> {
            if (runId == null) return emptyList()
            val out = ArrayList<AgentToolCallState>()
            for (entry in entries) {
                when (val ev = entry.event) {
                    is AgentEvent.ToolCallRequested ->
                        if (ev.runId == runId) {
                            out +=
                                AgentToolCallState(
                                    callId = ev.callId,
                                    toolName = ev.toolName,
                                    argumentsJson = ev.argumentsJson,
                                    status = AgentToolCallStatus.Running,
                                )
                        }
                    is AgentEvent.ToolResult ->
                        if (ev.runId == runId) {
                            val idx =
                                out.indexOfLast {
                                    it.callId == ev.callId &&
                                        it.status == AgentToolCallStatus.Running
                                }
                            if (idx >= 0) {
                                out[idx] =
                                    out[idx].copy(
                                        status =
                                            if (ev.isError) AgentToolCallStatus.Failed
                                            else AgentToolCallStatus.Done
                                    )
                            }
                        }
                    else -> Unit
                }
            }
            return out
        }
    }
}
