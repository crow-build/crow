package crow.agent

import crow.signals.Read
import crow.signals.externalSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Lifecycle state of an [AgentRunner] or replayed run. */
public enum class AgentRunStatus {
    /** No active run and no unresolved approval. */
    Idle,

    /** Actively executing a wake-up run. */
    Running,

    /** Paused cleanly awaiting a person's [InboxEvent.ApprovalDecision] (`RAVEN.md` §2). */
    WaitingForApproval,

    /** Most recent run finished cleanly. */
    Completed,

    /** Most recent run terminated with an unrecoverable error. */
    Failed,
}

/** Pending deferred approval paused mid-tool-call (`RAVEN.md` §2). */
public data class PendingApproval(
    /** Unique identifier echoed back in [InboxEvent.ApprovalDecision.approvalId]. */
    val approvalId: String,
    /** Run that requested approval. */
    val runId: String,
    /** Tool call awaiting approval. */
    val callId: String,
    /** Tool name awaiting approval. */
    val toolName: String,
    /** Redacted JSON arguments of the tool call. */
    val argumentsJson: String,
    /** Human-readable reason shown in the approval card. */
    val reason: String,
    /** `true` if the run observed [Provenance.Untrusted] data before this call. */
    val tainted: Boolean,
)

/** Outcome of one [AgentRunner.runPending] wake-up. */
public data class AgentRunResult(
    /** Identifier of the run executed or resumed (empty if nothing was pending). */
    val runId: String,
    /** Resulting durable status. */
    val status: AgentRunStatus,
    /** Final assistant text if [status] is [AgentRunStatus.Completed]. */
    val finalText: String? = null,
    /** Active approval request if [status] is [AgentRunStatus.WaitingForApproval]. */
    val pendingApproval: PendingApproval? = null,
    /** Error message if [status] is [AgentRunStatus.Failed]. */
    val error: String? = null,
    /** Privacy receipts recorded during this wake-up. */
    val receipts: List<PrivacyReceipt> = emptyList(),
    /** Number of model turns executed during this wake-up. */
    val turnsExecuted: Int = 0,
)

/**
 * Deterministic state reconstructed purely from an [AgentEventLog] with zero network calls and zero
 * tool re-execution (`RAVEN.md` §2).
 */
public data class AgentReplayState(
    /** Ordered conversation messages ready to feed to a [ModelProvider]. */
    val messages: List<ModelMessage>,
    /** Active run identifier if a run is in-flight or paused, else `null`. */
    val activeRunId: String?,
    /** Derived lifecycle status at the end of the log. */
    val status: AgentRunStatus,
    /** `true` if any untrusted user, external, or tool event has tainted this timeline. */
    val tainted: Boolean,
    /** Currently unresolved deferred approval, or `null`. */
    val pendingApproval: PendingApproval?,
    /** Tool calls requested in the active run whose [AgentEvent.ToolResult] has not yet landed. */
    val pendingToolCalls: List<AgentEvent.ToolCallRequested>,
    /** Map of `callId -> approved` for resolved approvals. */
    val resolvedApprovals: Map<String, AgentEvent.ApprovalResolved>,
    /** Every [PrivacyReceipt] recorded in the log in chronological order. */
    val receipts: List<PrivacyReceipt>,
    /** Most recent completed assistant reply text, or `null`. */
    val lastFinalText: String?,
    /** Most recent run failure message, or `null`. */
    val lastError: String?,
    /** Set of already-absorbed message/note IDs for idempotent inbox deduplication. */
    val absorbedEventIds: Set<String>,
    /** Set of already-completed tool call IDs so resumed runs never execute a tool twice. */
    val completedToolCallIds: Set<String>,
    /** Number of runs started so far (used to derive deterministic run IDs). */
    val runCount: Int,
)

/**
 * Deterministic event-log replayer (`RAVEN.md` §2).
 *
 * Reconstructs the exact conversation messages, taint flag, pending approvals, pending tool calls,
 * and privacy receipts from an [AgentEventLog] without performing any I/O or tool execution.
 */
public object AgentReplay {
    /** Replays every event in [log] into an [AgentReplayState]. */
    public fun replay(log: AgentEventLog): AgentReplayState = replay(log.readFrom(0L))

    /** Replays an ordered list of [entries] into an [AgentReplayState]. */
    public fun replay(entries: List<AgentEventEntry>): AgentReplayState {
        val messages = ArrayList<ModelMessage>()
        val receipts = ArrayList<PrivacyReceipt>()
        val absorbedIds = LinkedHashSet<String>()
        val requestedCalls = LinkedHashMap<String, AgentEvent.ToolCallRequested>()
        val completedCallIds = LinkedHashSet<String>()
        val pendingApprovals = LinkedHashMap<String, PendingApproval>()
        val resolvedByCallId = LinkedHashMap<String, AgentEvent.ApprovalResolved>()
        val resolvedApprovalIds = LinkedHashSet<String>()

        var activeRunId: String? = null
        var status = AgentRunStatus.Idle
        var tainted = false
        var lastFinalText: String? = null
        var lastError: String? = null
        var runCount = 0

        for (entry in entries) {
            when (val e = entry.event) {
                is AgentEvent.RunStarted -> {
                    activeRunId = e.runId
                    status = AgentRunStatus.Running
                    runCount++
                }
                is AgentEvent.UserMessage -> {
                    absorbedIds += e.id
                    if (e.provenance == Provenance.Untrusted) tainted = true
                    messages += ModelMessage(role = ModelRole.User, content = e.text)
                }
                is AgentEvent.SystemNote -> {
                    absorbedIds += e.id
                    if (e.provenance == Provenance.Untrusted) tainted = true
                    messages += ModelMessage(role = ModelRole.User, content = e.text)
                }
                is AgentEvent.AssistantMessage -> {
                    messages +=
                        ModelMessage(
                            role = ModelRole.Assistant,
                            content = e.text,
                            toolCalls = e.toolCalls,
                        )
                    // Ensure tool calls declared on AssistantMessage are tracked even if a crash
                    // occurred before individual ToolCallRequested events were appended.
                    for (tc in e.toolCalls) {
                        if (tc.id !in completedCallIds && tc.id !in requestedCalls) {
                            requestedCalls[tc.id] =
                                AgentEvent.ToolCallRequested(
                                    runId = e.runId,
                                    callId = tc.id,
                                    toolName = tc.name,
                                    argumentsJson = tc.argumentsJson,
                                    tainted = tainted,
                                    timestampMillis = e.timestampMillis,
                                )
                        }
                    }
                }
                is AgentEvent.ToolCallRequested -> {
                    if (e.callId !in completedCallIds) {
                        requestedCalls[e.callId] = e
                    }
                }
                is AgentEvent.ApprovalRequested -> {
                    if (e.approvalId !in resolvedApprovalIds) {
                        pendingApprovals[e.approvalId] =
                            PendingApproval(
                                approvalId = e.approvalId,
                                runId = e.runId,
                                callId = e.callId,
                                toolName = e.toolName,
                                argumentsJson = e.argumentsJson,
                                reason = e.reason,
                                tainted = e.tainted,
                            )
                    }
                }
                is AgentEvent.ApprovalResolved -> {
                    resolvedApprovalIds += e.approvalId
                    pendingApprovals.remove(e.approvalId)
                    resolvedByCallId[e.callId] = e
                }
                is AgentEvent.ToolResult -> {
                    completedCallIds += e.callId
                    requestedCalls.remove(e.callId)
                    if (e.provenance == Provenance.Untrusted) tainted = true
                    messages +=
                        ModelMessage(
                            role = ModelRole.Tool,
                            content = e.output,
                            toolCallId = e.callId,
                            toolName = e.toolName,
                        )
                }
                is AgentEvent.PrivacyReceiptRecorded -> {
                    receipts += e.receipt
                }
                is AgentEvent.RunPaused -> {
                    if (e.approvalId !in resolvedApprovalIds) {
                        status = AgentRunStatus.WaitingForApproval
                    }
                }
                is AgentEvent.RunFinished -> {
                    activeRunId = null
                    status = AgentRunStatus.Completed
                    lastFinalText = e.finalText
                }
                is AgentEvent.RunFailed -> {
                    activeRunId = null
                    status = AgentRunStatus.Failed
                    lastError = e.message
                }
            }
        }

        val currentPendingApproval = pendingApprovals.values.firstOrNull()
        val effectiveStatus =
            when {
                currentPendingApproval != null -> AgentRunStatus.WaitingForApproval
                else -> status
            }

        return AgentReplayState(
            messages = messages,
            activeRunId = activeRunId,
            status = effectiveStatus,
            tainted = tainted,
            pendingApproval = currentPendingApproval,
            pendingToolCalls = requestedCalls.values.toList(),
            resolvedApprovals = resolvedByCallId,
            receipts = receipts,
            lastFinalText = lastFinalText,
            lastError = lastError,
            absorbedEventIds = absorbedIds,
            completedToolCallIds = completedCallIds,
            runCount = runCount,
        )
    }
}

/**
 * Durable, crash-resumable, replayable agent harness (`RAVEN.md` §§2, 5, 9, 10 R2).
 *
 * Key invariants:
 * - **Event-sourced durability:** Every absorbed inbox event, model reply, tool call, approval
 *   pause/resolution, tool result, and privacy receipt is appended to [eventLog] before continuing.
 * - **Exact resume after process kill:** Reconstructing a fresh [AgentRunner] over the same
 *   [eventLog] and [inbox] resumes mid-run without losing inbox messages, re-calling already
 *   recorded model turns, or re-executing already completed tool calls.
 * - **Deferred approvals:** When a tool requires approval (by [AgentTool.requiresApproval],
 *   [AgentScope.alwaysAskTools], or [Provenance.Untrusted] taint), the run appends
 *   [AgentEvent.ApprovalRequested] + [AgentEvent.RunPaused] and exits cleanly. A later
 *   [InboxEvent.ApprovalDecision] resumes the exact pending tool call.
 * - **Boundary-only vault substitution & privacy receipts:** Outbound model payloads are recorded
 *   redacted in [PrivacyReceipt]s; known secret values are scrubbed from all logs and tool results.
 */
public class AgentRunner(
    /** Stable identifier for this raven/agent. */
    public val agentId: String,
    /** Provider model identifier (for example `"anthropic/claude-sonnet-4"`). */
    public val model: String,
    /** System prompt prepended to every model turn. */
    public val systemPrompt: String,
    /** Cloud or fake [ModelProvider]. */
    private val provider: ModelProvider,
    /** Registered schema-validated tools. */
    public val tools: AgentToolRegistry = AgentToolRegistry(),
    /** Durable append-only event log. */
    public val eventLog: AgentEventLog,
    /** Durable inbox feeding wake-up runs. */
    public val inbox: AgentInbox,
    /** Boundary-only secret vault (never persisted into logs or archives). */
    private val vault: SecretVault = EmptySecretVault,
    /** Capability scope and taint-approval policy. */
    public val scope: AgentScope = AgentScope(),
    /** Deterministic clock. */
    private val clock: AgentClock = SystemAgentClock,
    /** Optional reasoning effort passed to [ModelRequest.reasoningEffort]. */
    private val reasoningEffort: String? = null,
    /** Maximum model turns per wake-up run to bound runaway loops. */
    private val maxTurnsPerRun: Int = 16,
) {
    private val runMutex = Mutex()
    private val statusSignal = externalSignal(AgentReplay.replay(eventLog).status)

    /** Live reactive [AgentRunStatus] updated as runs start, pause, complete, or fail. */
    public val status: Read<AgentRunStatus>
        get() = statusSignal

    /** Enqueues a user message into [inbox] and returns its inbox sequence number. */
    public fun sendUserMessage(
        text: String,
        id: String = "msg_${clock.nowMillis()}_${inbox.pending().size + 1}",
        provenance: Provenance = Provenance.Trusted,
    ): Long =
        inbox.enqueue(
            InboxEvent.UserMessage(
                id = id,
                text = text,
                provenance = provenance,
                createdAtMillis = clock.nowMillis(),
            )
        )

    /** Enqueues a person's approval decision into [inbox] to resume a paused run. */
    public fun submitApproval(
        approvalId: String,
        approved: Boolean,
        note: String? = null,
    ): Long =
        inbox.enqueue(
            InboxEvent.ApprovalDecision(
                approvalId = approvalId,
                approved = approved,
                note = note,
                createdAtMillis = clock.nowMillis(),
            )
        )

    /** Replays [eventLog] deterministically without performing any network or tool calls. */
    public fun replayState(): AgentReplayState = AgentReplay.replay(eventLog)

    /**
     * Drains pending [inbox] events and executes or resumes the active durable run until it either
     * completes, pauses for deferred approval, or fails.
     *
     * Safe to call immediately after a simulated or real process crash: any in-flight run recorded
     * in [eventLog] is resumed cleanly from its exact last durable event.
     */
    public suspend fun runPending(
        onStream: ((ModelStreamEvent) -> Unit)? = null,
    ): AgentRunResult =
        runMutex.withLock {
            var state = AgentReplay.replay(eventLog)
            val pendingInbox = inbox.pending()

            // Nothing in inbox AND no crashed in-flight run to resume.
            if (pendingInbox.isEmpty() && state.status != AgentRunStatus.Running) {
                statusSignal.value = state.status
                return@withLock AgentRunResult(
                    runId = state.activeRunId.orEmpty(),
                    status = state.status,
                    finalText = state.lastFinalText,
                    pendingApproval = state.pendingApproval,
                    error = state.lastError,
                )
            }

            // If paused for approval and the inbox has no matching approval decision yet, absorb
            // nothing blocking and remain cleanly paused unless a decision arrived.
            if (state.status == AgentRunStatus.WaitingForApproval) {
                val awaiting = state.pendingApproval
                val hasDecision =
                    awaiting != null &&
                        pendingInbox.any {
                            it.event is InboxEvent.ApprovalDecision &&
                                it.event.approvalId == awaiting.approvalId
                        }
                if (!hasDecision) {
                    statusSignal.value = AgentRunStatus.WaitingForApproval
                    return@withLock AgentRunResult(
                        runId = awaiting?.runId.orEmpty(),
                        status = AgentRunStatus.WaitingForApproval,
                        pendingApproval = awaiting,
                    )
                }
            }

            val runId = state.activeRunId ?: "run_${state.runCount + 1}"
            val isNewRun = state.activeRunId == null
            val runReceipts = ArrayList<PrivacyReceipt>()
            var turnsExecuted = 0

            statusSignal.value = AgentRunStatus.Running
            try {
                // 1. Absorb pending inbox entries into the durable log (idempotent by ID), then ack.
                if (pendingInbox.isNotEmpty()) {
                    if (isNewRun) {
                        eventLog.append(
                            AgentEvent.RunStarted(
                                runId = runId,
                                inboxSeqs = pendingInbox.map { it.seq },
                                timestampMillis = clock.nowMillis(),
                            )
                        )
                    }
                    val activeApprovalsById =
                        buildMap<String, PendingApproval> {
                            state.pendingApproval?.let { put(it.approvalId, it) }
                        }
                    for (entry in pendingInbox) {
                        when (val ev = entry.event) {
                            is InboxEvent.UserMessage -> {
                                if (ev.id !in state.absorbedEventIds) {
                                    val safeText =
                                        VaultPlaceholders.redactSecrets(
                                            ev.text,
                                            vault.knownSecretValues(),
                                        )
                                    eventLog.append(
                                        AgentEvent.UserMessage(
                                            id = ev.id,
                                            text = safeText,
                                            provenance = ev.provenance,
                                            timestampMillis = ev.createdAtMillis,
                                        )
                                    )
                                }
                            }
                            is InboxEvent.ExternalEvent -> {
                                if (ev.id !in state.absorbedEventIds) {
                                    val safeText =
                                        VaultPlaceholders.redactSecrets(
                                            "[${ev.source}] ${ev.text}",
                                            vault.knownSecretValues(),
                                        )
                                    eventLog.append(
                                        AgentEvent.UserMessage(
                                            id = ev.id,
                                            text = safeText,
                                            provenance = ev.provenance,
                                            timestampMillis = ev.createdAtMillis,
                                        )
                                    )
                                }
                            }
                            is InboxEvent.TimerFired -> {
                                val noteId = "timer:${ev.timerId}:${ev.createdAtMillis}"
                                if (noteId !in state.absorbedEventIds) {
                                    val body =
                                        if (ev.payload.isNullOrBlank()) "[Timer: ${ev.label}]"
                                        else "[Timer: ${ev.label}] ${ev.payload}"
                                    eventLog.append(
                                        AgentEvent.SystemNote(
                                            id = noteId,
                                            text = body,
                                            provenance = Provenance.Trusted,
                                            timestampMillis = ev.createdAtMillis,
                                        )
                                    )
                                }
                            }
                            is InboxEvent.ApprovalDecision -> {
                                val target = activeApprovalsById[ev.approvalId]
                                if (target != null && target.callId !in state.resolvedApprovals) {
                                    eventLog.append(
                                        AgentEvent.ApprovalResolved(
                                            approvalId = ev.approvalId,
                                            callId = target.callId,
                                            approved = ev.approved,
                                            note = ev.note,
                                            timestampMillis = ev.createdAtMillis,
                                        )
                                    )
                                }
                            }
                        }
                    }
                    // Acknowledge inbox ONLY after every event was durably appended to eventLog.
                    inbox.acknowledgeUpTo(pendingInbox.last().seq)
                    state = AgentReplay.replay(eventLog)
                }

                // 2. Main durable turn + tool loop.
                while (true) {
                    currentCoroutineContext().ensureActive()

                    // 2a. Execute any pending tool calls recorded in the log before calling the model.
                    if (state.pendingToolCalls.isNotEmpty()) {
                        val pauseResult = processPendingToolCalls(runId, state, runReceipts, turnsExecuted)
                        if (pauseResult != null) {
                            statusSignal.value = pauseResult.status
                            return@withLock pauseResult
                        }
                        state = AgentReplay.replay(eventLog)
                        continue
                    }

                    // 2b. Check if the last message is already a terminal assistant reply with no tool calls
                    //     (happens if a crash occurred right after AssistantMessage before RunFinished!).
                    val lastMsg = state.messages.lastOrNull()
                    if (
                        lastMsg != null &&
                            lastMsg.role == ModelRole.Assistant &&
                            lastMsg.toolCalls.isEmpty()
                    ) {
                        eventLog.append(
                            AgentEvent.RunFinished(
                                runId = runId,
                                finalText = lastMsg.content,
                                timestampMillis = clock.nowMillis(),
                            )
                        )
                        statusSignal.value = AgentRunStatus.Completed
                        return@withLock AgentRunResult(
                            runId = runId,
                            status = AgentRunStatus.Completed,
                            finalText = lastMsg.content,
                            receipts = runReceipts,
                            turnsExecuted = turnsExecuted,
                        )
                    }

                    if (turnsExecuted >= maxTurnsPerRun) {
                        val msg = "Run exceeded max turns ($maxTurnsPerRun)"
                        eventLog.append(AgentEvent.RunFailed(runId, msg, clock.nowMillis()))
                        statusSignal.value = AgentRunStatus.Failed
                        return@withLock AgentRunResult(
                            runId = runId,
                            status = AgentRunStatus.Failed,
                            error = msg,
                            receipts = runReceipts,
                            turnsExecuted = turnsExecuted,
                        )
                    }

                    // 2c. Build redacted ModelRequest + PrivacyReceipt and call provider.
                    val modelMessages = buildList {
                        if (systemPrompt.isNotBlank()) {
                            add(ModelMessage(role = ModelRole.System, content = systemPrompt))
                        }
                        addAll(state.messages)
                    }
                    val request =
                        ModelRequest(
                            model = model,
                            messages = modelMessages,
                            tools = tools.definitions(scope),
                            reasoningEffort = reasoningEffort,
                        )
                    val redactedPayload =
                        VaultPlaceholders.redactSecrets(
                            OpenRouterProvider.buildRequestJson(request, stream = true),
                            vault.knownSecretValues(),
                        )
                    val receipt =
                        PrivacyReceipt(
                            runId = runId,
                            provider = provider.providerId,
                            model = model,
                            destination = provider.endpoint,
                            requestPayloadRedacted = redactedPayload,
                            substitutedSecrets = emptyList(),
                            timestampMillis = clock.nowMillis(),
                        )
                    eventLog.append(AgentEvent.PrivacyReceiptRecorded(receipt, receipt.timestampMillis))
                    runReceipts += receipt

                    val response = provider.complete(request, onStream)
                    turnsExecuted++

                    val safeText =
                        VaultPlaceholders.redactSecrets(response.text, vault.knownSecretValues())
                    val safeReasoning =
                        VaultPlaceholders.redactSecrets(response.reasoning, vault.knownSecretValues())
                    val safeCalls =
                        response.toolCalls.map { tc ->
                            tc.copy(
                                argumentsJson =
                                    VaultPlaceholders.redactSecrets(
                                        tc.argumentsJson,
                                        vault.knownSecretValues(),
                                    )
                            )
                        }

                    eventLog.append(
                        AgentEvent.AssistantMessage(
                            runId = runId,
                            text = safeText,
                            reasoning = safeReasoning,
                            toolCalls = safeCalls,
                            timestampMillis = clock.nowMillis(),
                        )
                    )
                    for (tc in safeCalls) {
                        eventLog.append(
                            AgentEvent.ToolCallRequested(
                                runId = runId,
                                callId = tc.id,
                                toolName = tc.name,
                                argumentsJson = tc.argumentsJson,
                                tainted = state.tainted,
                                timestampMillis = clock.nowMillis(),
                            )
                        )
                    }

                    state = AgentReplay.replay(eventLog)
                    if (safeCalls.isEmpty()) {
                        eventLog.append(
                            AgentEvent.RunFinished(
                                runId = runId,
                                finalText = safeText,
                                timestampMillis = clock.nowMillis(),
                            )
                        )
                        statusSignal.value = AgentRunStatus.Completed
                        return@withLock AgentRunResult(
                            runId = runId,
                            status = AgentRunStatus.Completed,
                            finalText = safeText,
                            receipts = runReceipts,
                            turnsExecuted = turnsExecuted,
                        )
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                error("Unreachable")
            } catch (ce: CancellationException) {
                // Leave durable log clean for exact resume on next wake-up!
                statusSignal.value = AgentReplay.replay(eventLog).status
                throw ce
            } catch (e: Exception) {
                val safeErr =
                    VaultPlaceholders.redactSecrets(
                        e.message ?: e::class.simpleName ?: "Agent run failed",
                        vault.knownSecretValues(),
                    )
                eventLog.append(AgentEvent.RunFailed(runId, safeErr, clock.nowMillis()))
                statusSignal.value = AgentRunStatus.Failed
                return@withLock AgentRunResult(
                    runId = runId,
                    status = AgentRunStatus.Failed,
                    error = safeErr,
                    receipts = runReceipts,
                    turnsExecuted = turnsExecuted,
                )
            }
        }

    private suspend fun processPendingToolCalls(
        runId: String,
        state: AgentReplayState,
        runReceipts: MutableList<PrivacyReceipt>,
        turnsExecuted: Int,
    ): AgentRunResult? {
        for (call in state.pendingToolCalls) {
            currentCoroutineContext().ensureActive()
            if (call.callId in state.completedToolCallIds) continue

            val tool = tools.find(call.toolName)
            if (tool == null) {
                eventLog.append(
                    AgentEvent.ToolResult(
                        runId = runId,
                        callId = call.callId,
                        toolName = call.toolName,
                        output = "Unknown tool '${call.toolName}'. Choose a registered tool.",
                        isError = true,
                        provenance = Provenance.Trusted,
                        timestampMillis = clock.nowMillis(),
                    )
                )
                continue
            }

            if (!scope.isToolAllowed(tool.name)) {
                eventLog.append(
                    AgentEvent.ToolResult(
                        runId = runId,
                        callId = call.callId,
                        toolName = tool.name,
                        output = "Tool '${tool.name}' is outside this agent's permitted scope.",
                        isError = true,
                        provenance = Provenance.Trusted,
                        timestampMillis = clock.nowMillis(),
                    )
                )
                continue
            }

            val taintedNow = state.tainted || call.tainted
            val needsApproval =
                tool.requiresApproval ||
                    tool.name in scope.alwaysAskTools ||
                    (scope.requireApprovalWhenTainted && taintedNow && tool.risk != ToolRisk.ReadOnly)

            if (needsApproval) {
                val resolution = state.resolvedApprovals[call.callId]
                if (resolution == null) {
                    val approvalId = "apr_${call.callId}"
                    val reason =
                        tool.approvalReason
                            ?: buildString {
                                append("Allow tool '${tool.name}'")
                                if (taintedNow) append(" (triggered after reading untrusted external content)")
                            }
                    val pending =
                        PendingApproval(
                            approvalId = approvalId,
                            runId = runId,
                            callId = call.callId,
                            toolName = tool.name,
                            argumentsJson = call.argumentsJson,
                            reason = reason,
                            tainted = taintedNow,
                        )
                    eventLog.append(
                        AgentEvent.ApprovalRequested(
                            approvalId = approvalId,
                            runId = runId,
                            callId = call.callId,
                            toolName = tool.name,
                            argumentsJson = call.argumentsJson,
                            reason = reason,
                            tainted = taintedNow,
                            timestampMillis = clock.nowMillis(),
                        )
                    )
                    eventLog.append(
                        AgentEvent.RunPaused(
                            runId = runId,
                            approvalId = approvalId,
                            timestampMillis = clock.nowMillis(),
                        )
                    )
                    return AgentRunResult(
                        runId = runId,
                        status = AgentRunStatus.WaitingForApproval,
                        pendingApproval = pending,
                        receipts = runReceipts,
                        turnsExecuted = turnsExecuted,
                    )
                }
                if (!resolution.approved) {
                    val notePart = resolution.note?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                    eventLog.append(
                        AgentEvent.ToolResult(
                            runId = runId,
                            callId = call.callId,
                            toolName = tool.name,
                            output = "The person denied approval for '${tool.name}'$notePart.",
                            isError = true,
                            provenance = Provenance.Trusted,
                            timestampMillis = clock.nowMillis(),
                        )
                    )
                    continue
                }
            }

            // Record any vault placeholders referenced in tool arguments in a redacted receipt!
            val referencedSecrets = VaultPlaceholders.findPlaceholders(call.argumentsJson)
            if (referencedSecrets.isNotEmpty()) {
                val receipt =
                    PrivacyReceipt(
                        runId = runId,
                        provider = "tool",
                        model = model,
                        destination = "tool:${tool.name}",
                        requestPayloadRedacted = call.argumentsJson,
                        substitutedSecrets = referencedSecrets,
                        timestampMillis = clock.nowMillis(),
                    )
                eventLog.append(AgentEvent.PrivacyReceiptRecorded(receipt, receipt.timestampMillis))
                runReceipts += receipt
            }

            val ctx =
                ToolCallContext(
                    runId = runId,
                    callId = call.callId,
                    tainted = taintedNow,
                    vault = vault,
                    clock = clock,
                )
            val result = executeTyped(tool, call.argumentsJson, ctx)
            eventLog.append(
                AgentEvent.ToolResult(
                    runId = runId,
                    callId = call.callId,
                    toolName = tool.name,
                    output = result.output,
                    isError = result.isError,
                    provenance = result.provenance,
                    timestampMillis = clock.nowMillis(),
                )
            )
        }
        return null
    }

    private suspend fun <A> executeTyped(
        tool: AgentTool<A>,
        argumentsJson: String,
        context: ToolCallContext,
    ): ToolExecutionResult = tools.validateAndExecute(tool, argumentsJson, context)
}
