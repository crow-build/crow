package crow.agent

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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

    /** Most recent run was stopped by the person ([AgentRunner.stop]). */
    Stopped,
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
    /** Why the run paused (`RAVEN-R7.md` §§2, 4). */
    val kind: ApprovalKind = ApprovalKind.Action,
    /** Capabilities missing from the phone pool or currently set to [CapabilityGrantState.Ask]. */
    val missingCapabilities: Set<Capability> = emptySet(),
    /**
     * Up to [TaintSources.MAX_SOURCES] distinct untrusted source labels (oldest-first) explaining
     * what tainted the run before this call (`RAVEN-R7.md` §4). Empty when [tainted] is `false` or
     * when replaying legacy logs written before source attribution.
     */
    val taintSources: List<String> = emptyList(),
    /** Why this call always asks (`RAVEN-R7.md` §5), or `null`. */
    val alwaysAskCategory: AlwaysAskCategory? = null,
    /**
     * `true` when only the person's biometrics or screen lock may approve this call: the decision
     * must come with a proof [ApprovalProofVerifier] accepts, and only Once (`RAVEN-R7.md` §5).
     */
    val requiresBiometrics: Boolean = false,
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
    /** Why the run failed, when the model call failed ([ModelProviderException.kind]). */
    val errorKind: ModelErrorKind? = null,
    /** How long the provider asked to wait before a retry, when it said. */
    val retryAfterSeconds: Long? = null,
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
    /**
     * `true` if anything since the last [AgentEvent.ContextCleared] came from outside (`RAVEN-R5C.md`
     * §3.1). A model request is tainted by its window only, a subset of this.
     */
    val tainted: Boolean,
    /** Currently unresolved deferred approval, or `null`. */
    val pendingApproval: PendingApproval?,
    /** Tool calls requested in the active run whose [AgentEvent.ToolResult] has not yet landed. */
    val pendingToolCalls: List<AgentEvent.ToolCallRequested>,
    /** Map of turn-scoped call key (`"<turnSeq>:<callId>"`) to resolved approval. */
    val resolvedApprovals: Map<String, AgentEvent.ApprovalResolved>,
    /** Every [PrivacyReceipt] recorded in the log in chronological order. */
    val receipts: List<PrivacyReceipt>,
    /** Most recent completed assistant reply text, or `null`. */
    val lastFinalText: String?,
    /** Most recent run failure message, or `null`. */
    val lastError: String?,
    /** Set of already-absorbed message/note IDs for idempotent inbox deduplication. */
    val absorbedEventIds: Set<String>,
    /** Set of already-completed turn-scoped tool call keys (`"<turnSeq>:<callId>"`). */
    val completedToolCallIds: Set<String>,
    /** Number of runs started so far (used to derive deterministic run IDs). */
    val runCount: Int,
    /** Sequence number of the latest [AgentEvent.AssistantMessage] turn, or `0L` if none. */
    val currentTurnSeq: Long = 0L,
    /** Why the most recent run failed ([AgentEvent.RunFailed.kind]), or `null`. */
    val lastErrorKind: ModelErrorKind? = null,
    /** Per message in [messages]: `true` when it came from outside or from a tainted request. */
    val messageTainted: List<Boolean> = List(messages.size) { false },
    /** Index in [messages] of the first message after the last [AgentEvent.ContextCleared]. */
    val contextStart: Int = 0,
    /** Set of turn-scoped tool call keys (`"<turnSeq>:<callId>"`) that started executing. */
    val startedToolCallIds: Set<String> = emptySet(),
    /** Number of [AgentEvent.RunResumed] attempts recorded for the currently active run. */
    val resumeAttempts: Int = 0,
    /** Capabilities granted with [GrantDuration.ForThisTask] for the currently active run. */
    val taskGrantedCapabilities: Set<Capability> = emptySet(),
    /**
     * Per message in [messages]: normalized taint source labels carried by that message (oldest-first,
     * capped at [TaintSources.MAX_SOURCES]). Empty for trusted messages or unattributed legacy
     * messages. Aligned 1-to-1 with [messages] (`RAVEN-R7.md` §4).
     */
    val messageTaintSources: List<List<String>> = List(messages.size) { emptyList() },
    /**
     * Per message in [messages]: sensitive-item redaction counts recorded when that message or
     * tool result was absorbed (`RAVEN-R8.md` §2.1). Aligned 1-to-1 with [messages].
     */
    val messageHiddenItems: List<List<HiddenItem>> = List(messages.size) { emptyList() },
    /**
     * Map of turn-scoped call key (`"<turnSeq>:<callId>"`) to a resolved
     * [ApprovalKind.PhonePoolMissing] decision. Kept separate from [resolvedApprovals] so
     * clearing the OS phone-pool gate never satisfies later scope, taint, or always-ask gates.
     */
    val resolvedPhonePoolApprovals: Map<String, AgentEvent.ApprovalResolved> = emptyMap(),
    /** Set of approval IDs already resolved in this log (for idempotent inbox deduplication). */
    val resolvedApprovalIds: Set<String> = emptySet(),
    /**
     * Maximum cross-raven relay hop count absorbed by the currently active run (`RAVEN-R8.md` §7).
     * Reset to `0` whenever a run starts, finishes, stops, or fails.
     */
    val activeRunHopCount: Int = 0,
    /**
     * Per-tool count of non-error [AgentEvent.ToolResult] completions recorded in the currently
     * active run, keyed by tool name. Reset whenever a run starts, finishes, stops, or fails.
     */
    val activeRunToolSuccessCounts: Map<String, Int> = emptyMap(),
    /**
     * Card taps absorbed into the active run ([AgentEvent.UiToolRequested]) and not yet placed as
     * a tool call, oldest first. Dropped when the run ends.
     */
    val queuedUiToolRequests: List<AgentEvent.UiToolRequested> = emptyList(),
    /**
     * Per message in [messages]: the pictures that came with it, not read yet (replaying a log
     * reads no other file). Aligned 1-to-1 with [messages].
     */
    val messageImages: List<List<AgentImage>> = List(messages.size) { emptyList() },
) {
    /** Returns the turn-scoped key identifying [callId] within [currentTurnSeq]. */
    public fun turnCallKey(callId: String): String = "$currentTurnSeq:$callId"
}

/**
 * Deterministic event-log replayer (`RAVEN.md` §2).
 *
 * Reconstructs the exact conversation messages, taint flag, pending approvals, pending tool calls,
 * and privacy receipts from an [AgentEventLog] without performing any I/O or tool execution.
 */
public object AgentReplay {
    /** The result a tool call gets when the person stopped the run before it ran. */
    public const val STOPPED_TOOL_RESULT: String = "Not run: the person stopped this run."

    /** The result a tool call gets when its run failed before the call ran. */
    public const val FAILED_TOOL_RESULT: String = "Not run: this run failed first."

    /**
     * The latest [exchanges] of [messages] that fit in [maxChars] (`RAVEN-R5C.md` §2). An exchange
     * starts at an incoming message (the person's, a timer's or an outside event's, all
     * [ModelRole.User]; back-to-back ones count as one) and runs to the next one. Cutting only there
     * never separates a tool call from its result, since replay never places an incoming message
     * between them, and the window always starts with an incoming message. The latest exchange is
     * always kept whole, even past [maxChars]: the model must see what it's answering.
     */
    public fun window(
        messages: List<ModelMessage>,
        exchanges: Int,
        maxChars: Int = Int.MAX_VALUE,
    ): List<ModelMessage> = messages.subList(windowStart(messages, exchanges, maxChars), messages.size)

    /**
     * Where [window] starts in [messages], never before [from] (the last
     * [AgentEvent.ContextCleared]).
     */
    internal fun windowStart(
        messages: List<ModelMessage>,
        exchanges: Int,
        maxChars: Int = Int.MAX_VALUE,
        from: Int = 0,
    ): Int {
        require(exchanges > 0) { "A window needs at least one exchange" }
        var seen = 0
        var chars = 0L
        var start = messages.size
        for (i in messages.size - 1 downTo from) {
            chars += messages[i].size()
            val startsExchange =
                messages[i].role == ModelRole.User && (i == from || messages[i - 1].role != ModelRole.User)
            if (!startsExchange) continue
            if (seen > 0 && chars > maxChars) break
            start = i
            if (++seen == exchanges) break
        }
        // Before the first incoming message (a log that starts mid-run) there's no cut point.
        return if (seen == 0) from else start
    }

    private fun ModelMessage.size(): Long =
        content.length.toLong() + toolCalls.sumOf { it.argumentsJson.length.toLong() + it.name.length }

    /** Replays every event in [log] into an [AgentReplayState]. */
    public fun replay(log: AgentEventLog): AgentReplayState = replay(log.readFrom(0L))

    /** Replays an ordered list of [entries] into an [AgentReplayState]. */
    public fun replay(entries: List<AgentEventEntry>): AgentReplayState {
        val messages = ArrayList<ModelMessage>()
        val messageTainted = ArrayList<Boolean>()
        val messageTaintSources = ArrayList<List<String>>()
        val messageHiddenItems = ArrayList<List<HiddenItem>>()
        val messageImages = ArrayList<List<AgentImage>>()
        val deferredUserMessages = ArrayList<DeferredReplayMessage>()
        val receipts = ArrayList<PrivacyReceipt>()
        val absorbedIds = LinkedHashSet<String>()
        val requestedCalls = LinkedHashMap<String, AgentEvent.ToolCallRequested>()
        val startedCallKeys = LinkedHashSet<String>()
        val completedCallKeys = LinkedHashSet<String>()
        val pendingApprovals = LinkedHashMap<String, PendingApproval>()
        val approvalTurnSeq = LinkedHashMap<String, Long>()
        val approvalKindById = LinkedHashMap<String, ApprovalKind>()
        val resolvedByCallKey = LinkedHashMap<String, AgentEvent.ApprovalResolved>()
        val resolvedPhonePoolByCallKey = LinkedHashMap<String, AgentEvent.ApprovalResolved>()
        val resolvedApprovalIds = LinkedHashSet<String>()
        val taskGrantedCapabilities = LinkedHashSet<Capability>()
        val activeRunToolSuccessCounts = LinkedHashMap<String, Int>()
        val queuedUiTaps = LinkedHashMap<String, AgentEvent.UiToolRequested>()

        var activeRunId: String? = null
        var currentTurnSeq = 0L
        var status = AgentRunStatus.Idle
        var contextStart = 0
        var lastFinalText: String? = null
        var lastError: String? = null
        var lastErrorKind: ModelErrorKind? = null
        var runCount = 0
        var resumeAttempts = 0
        var activeRunHopCount = 0

        fun add(
            message: ModelMessage,
            tainted: Boolean,
            sources: List<String> = emptyList(),
            hiddenItems: List<HiddenItem> = emptyList(),
            images: List<AgentImage> = emptyList(),
        ) {
            messages += message
            messageTainted += tainted
            messageTaintSources +=
                if (tainted) TaintSources.collect(sources).ifEmpty { listOf(TaintSources.UNLABELED) }
                else emptyList()
            messageHiddenItems += hiddenItems
            messageImages += listOf(images)
        }

        fun flushDeferredIfReady() {
            if (requestedCalls.isEmpty() && deferredUserMessages.isNotEmpty()) {
                for (deferred in deferredUserMessages) {
                    add(
                        deferred.message,
                        deferred.tainted,
                        deferred.sources,
                        deferred.hiddenItems,
                        deferred.images,
                    )
                }
                deferredUserMessages.clear()
            }
        }

        // A run that ends with tool calls still open (stopped or failed) answers each one, so the
        // history stays valid for providers (every call answered) and the model knows they never
        // ran; their approvals are dropped.
        fun answerCutOffCalls(result: String) {
            for (call in requestedCalls.values) {
                completedCallKeys += "$currentTurnSeq:${call.callId}"
                add(
                    ModelMessage(
                        role = ModelRole.Tool,
                        content = result,
                        toolCallId = call.callId,
                        toolName = call.toolName,
                    ),
                    tainted = false, // our own words
                )
            }
            requestedCalls.clear()
            pendingApprovals.clear()
            flushDeferredIfReady()
        }

        for (entry in entries) {
            when (val e = entry.event) {
                is AgentEvent.RunStarted -> {
                    activeRunId = e.runId
                    status = AgentRunStatus.Running
                    runCount++
                    resumeAttempts = 0
                    taskGrantedCapabilities.clear()
                    activeRunHopCount = 0
                    activeRunToolSuccessCounts.clear()
                }
                is AgentEvent.RunResumed -> {
                    if (e.runId == activeRunId) {
                        resumeAttempts++
                    }
                }
                is AgentEvent.UserMessage -> {
                    absorbedIds += e.id
                    if (activeRunId != null && e.hopCount > activeRunHopCount) {
                        activeRunHopCount = e.hopCount
                    }
                    val msg =
                        ModelMessage(
                            role = ModelRole.User,
                            content = e.text,
                            sentAtMillis = e.timestampMillis,
                        )
                    val tainted = e.provenance == Provenance.Untrusted
                    val sources = if (tainted && e.source != null) listOf(e.source) else emptyList()
                    // Never interleave a user message between an Assistant(toolCalls) turn and its
                    // pending Tool results; buffer it until the turn's tool calls finish.
                    if (requestedCalls.isNotEmpty()) {
                        deferredUserMessages +=
                            DeferredReplayMessage(msg, tainted, sources, e.hiddenItems, e.images)
                    } else {
                        add(msg, tainted, sources, e.hiddenItems, e.images)
                    }
                }
                is AgentEvent.SystemNote -> {
                    absorbedIds += e.id
                    val msg =
                        ModelMessage(
                            role = ModelRole.User,
                            content = e.text,
                            sentAtMillis = e.timestampMillis,
                        )
                    val tainted = e.provenance == Provenance.Untrusted
                    val sources = if (tainted && e.source != null) listOf(e.source) else emptyList()
                    if (requestedCalls.isNotEmpty()) {
                        deferredUserMessages += DeferredReplayMessage(msg, tainted, sources, e.hiddenItems)
                    } else {
                        add(msg, tainted, sources, e.hiddenItems)
                    }
                }
                is AgentEvent.UiToolRequested -> {
                    absorbedIds += e.id
                    queuedUiTaps[AgentRunner.uiCallId(e.id)] = e
                }
                is AgentEvent.AssistantMessage -> {
                    flushDeferredIfReady()
                    if (e.fromUi) for (tc in e.toolCalls) queuedUiTaps.remove(tc.id)
                    currentTurnSeq = entry.seq
                    add(
                        ModelMessage(
                            role = ModelRole.Assistant,
                            content = e.text,
                            toolCalls = e.toolCalls,
                            reasoningDetailsJson = e.reasoningDetailsJson,
                        ),
                        e.tainted,
                        e.taintSources,
                    )
                    // Ensure tool calls declared on AssistantMessage are tracked even if a crash
                    // occurred before individual ToolCallRequested events were appended.
                    for (tc in e.toolCalls) {
                        val key = "$currentTurnSeq:${tc.id}"
                        if (key !in completedCallKeys && key !in requestedCalls) {
                            requestedCalls[key] =
                                AgentEvent.ToolCallRequested(
                                    runId = e.runId,
                                    callId = tc.id,
                                    toolName = tc.name,
                                    argumentsJson = tc.argumentsJson,
                                    // Its request's taint, not the log's.
                                    tainted = e.tainted,
                                    timestampMillis = e.timestampMillis,
                                    fromUi = e.fromUi,
                                )
                        }
                    }
                }
                is AgentEvent.ToolCallRequested -> {
                    val key = "$currentTurnSeq:${e.callId}"
                    if (key !in completedCallKeys) {
                        requestedCalls[key] = e
                    }
                }
                is AgentEvent.ToolCallStarted -> {
                    startedCallKeys += "$currentTurnSeq:${e.callId}"
                }
                is AgentEvent.ApprovalRequested -> {
                    approvalTurnSeq[e.approvalId] = currentTurnSeq
                    approvalKindById[e.approvalId] = e.kind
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
                                kind = e.kind,
                                missingCapabilities = e.missingCapabilities,
                                taintSources = e.taintSources,
                                alwaysAskCategory = e.alwaysAskCategory,
                                requiresBiometrics = e.requiresBiometrics,
                            )
                    }
                }
                is AgentEvent.ApprovalResolved -> {
                    resolvedApprovalIds += e.approvalId
                    pendingApprovals.remove(e.approvalId)
                    val turnSeq = approvalTurnSeq[e.approvalId] ?: currentTurnSeq
                    val callKey = "$turnSeq:${e.callId}"
                    if (approvalKindById[e.approvalId] == ApprovalKind.PhonePoolMissing) {
                        resolvedPhonePoolByCallKey[callKey] = e
                        if (!e.approved) {
                            // Denying the phone-pool prompt denies the tool call itself.
                            resolvedByCallKey[callKey] = e
                        }
                    } else {
                        resolvedByCallKey[callKey] = e
                    }
                    // Once the decision is recorded, the paused run is live again; if the process
                    // dies before the tool runs, replay must see Running rather than a headless pause.
                    if (activeRunId != null && status == AgentRunStatus.WaitingForApproval && pendingApprovals.isEmpty()) {
                        status = AgentRunStatus.Running
                    }
                }
                is AgentEvent.CapabilityGranted -> {
                    if (e.duration == GrantDuration.ForThisTask && e.runId == activeRunId) {
                        taskGrantedCapabilities += e.capability
                    }
                }
                is AgentEvent.ToolResult -> {
                    val key = "$currentTurnSeq:${e.callId}"
                    completedCallKeys += key
                    requestedCalls.remove(key)
                    if (activeRunId != null && e.runId == activeRunId && !e.isError) {
                        activeRunToolSuccessCounts[e.toolName] =
                            (activeRunToolSuccessCounts[e.toolName] ?: 0) + 1
                    }
                    val tainted = e.provenance == Provenance.Untrusted
                    val sources = if (tainted && e.source != null) listOf(e.source) else emptyList()
                    add(
                        ModelMessage(
                            role = ModelRole.Tool,
                            content = e.output,
                            toolCallId = e.callId,
                            toolName = e.toolName,
                        ),
                        tainted,
                        sources,
                        e.hiddenItems,
                    )
                    flushDeferredIfReady()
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
                    resumeAttempts = 0
                    taskGrantedCapabilities.clear()
                    activeRunHopCount = 0
                    activeRunToolSuccessCounts.clear()
                    requestedCalls.clear()
                    pendingApprovals.clear()
                    queuedUiTaps.clear()
                    flushDeferredIfReady()
                }
                is AgentEvent.RunStopped -> {
                    activeRunId = null
                    status = AgentRunStatus.Stopped
                    resumeAttempts = 0
                    taskGrantedCapabilities.clear()
                    activeRunHopCount = 0
                    activeRunToolSuccessCounts.clear()
                    answerCutOffCalls(STOPPED_TOOL_RESULT)
                    queuedUiTaps.clear()
                    if (e.partialText.isNotBlank()) {
                        add(
                            ModelMessage(role = ModelRole.Assistant, content = e.partialText),
                            e.tainted,
                            e.taintSources,
                        )
                    }
                }
                is AgentEvent.RunFailed -> {
                    activeRunId = null
                    status = AgentRunStatus.Failed
                    lastError = e.message
                    lastErrorKind = e.kind
                    resumeAttempts = 0
                    taskGrantedCapabilities.clear()
                    activeRunHopCount = 0
                    activeRunToolSuccessCounts.clear()
                    // A dead run's unfinished calls never run, and later runs never resurrect them.
                    answerCutOffCalls(FAILED_TOOL_RESULT)
                    queuedUiTaps.clear()
                }
                is AgentEvent.ContextCleared -> {
                    flushDeferredIfReady()
                    contextStart = messages.size
                }
            }
        }
        flushDeferredIfReady()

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
            tainted = messageTainted.subList(contextStart, messageTainted.size).any { it },
            pendingApproval = currentPendingApproval,
            pendingToolCalls = requestedCalls.values.toList(),
            resolvedApprovals = resolvedByCallKey,
            receipts = receipts,
            lastFinalText = lastFinalText,
            lastError = lastError,
            lastErrorKind = lastErrorKind,
            absorbedEventIds = absorbedIds,
            completedToolCallIds = completedCallKeys,
            runCount = runCount,
            currentTurnSeq = currentTurnSeq,
            messageTainted = messageTainted,
            contextStart = contextStart,
            startedToolCallIds = startedCallKeys,
            resumeAttempts = resumeAttempts,
            taskGrantedCapabilities = taskGrantedCapabilities,
            messageTaintSources = messageTaintSources,
            messageHiddenItems = messageHiddenItems,
            messageImages = messageImages,
            resolvedPhonePoolApprovals = resolvedPhonePoolByCallKey,
            resolvedApprovalIds = resolvedApprovalIds,
            activeRunHopCount = activeRunHopCount,
            activeRunToolSuccessCounts = activeRunToolSuccessCounts.toMap(),
            queuedUiToolRequests = queuedUiTaps.values.toList(),
        )
    }

    private class DeferredReplayMessage(
        val message: ModelMessage,
        val tainted: Boolean,
        val sources: List<String>,
        val hiddenItems: List<HiddenItem>,
        val images: List<AgentImage> = emptyList(),
    )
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
    /** Optional reply budget passed to [ModelRequest.maxTokens]. */
    private val maxTokens: Long? = null,
    /** Maximum model turns per wake-up run to bound runaway loops. */
    private val maxTurnsPerRun: Int = 16,
    /**
     * When set, read at the start of every run instead of [systemPrompt], so edits to the agent's
     * files and new memories reach the next run ([AgentDirectory.prompt]). Its provenance counts
     * toward each request's taint: a prompt quoting unreviewed files taints every request.
     */
    private val systemPromptSource: (() -> TrustedText)? = null,
    /**
     * How many of the latest exchanges each model request carries ([AgentReplay.window]): the log
     * keeps everything, the model sees the recent conversation, and memory carries the rest.
     */
    private val contextExchanges: Int = DEFAULT_CONTEXT_EXCHANGES,
    /**
     * A size cap on the same window, in characters of message text and tool arguments: older
     * exchanges drop first, the latest is always kept ([AgentReplay.window]).
     */
    private val contextChars: Int = DEFAULT_CONTEXT_CHARS,
    /**
     * Maximum number of times an interrupted [AgentRunStatus.Running] run may be resumed before
     * failing cleanly (`RAVEN-R6.md` §2). Waking from [AgentRunStatus.WaitingForApproval] does not
     * count toward this cap.
     */
    private val maxResumes: Int = DEFAULT_MAX_RESUMES,
    /**
     * Optional live per-agent [ScopeStore] queried before every model turn and every tool call so
     * capability grants and revocations take effect immediately, even mid-run (`RAVEN-R7.md` §2).
     */
    private val scopeStore: ScopeStore? = null,
    /**
     * Optional live [PhonePoolState] provider queried before every tool call (`RAVEN-R7.md` §2).
     * When `null`, phone-pool checks are skipped.
     */
    private val phonePool: (() -> PhonePoolState)? = null,
    /**
     * Consumes the in-memory proof that the person passed the biometric or screen-lock prompt for a
     * [PendingApproval.requiresBiometrics] approval (`RAVEN-R7.md` §5). When `null`, such calls can
     * only be denied.
     */
    private val approvalProofs: ApprovalProofVerifier? = null,
    /**
     * Controls whether [SensitiveContentFilter] redacts sensitive tokens from untrusted external
     * inbox events, tainted timer payloads, and untrusted tool outputs (`RAVEN-R8.md` §2.1).
     * Defaults to [SensitiveFilterMode.ExternalOnly]; text typed directly by the person is never
     * filtered.
     */
    private val sensitiveFilterMode: () -> SensitiveFilterMode = { SensitiveFilterMode.ExternalOnly },
    /**
     * The person's time zone. When set, every user message and event the model sees starts with the
     * moment it was sent ([MessageTime.stamp]) and the system prompt says so: without it a model has
     * no idea what day it is, so "tomorrow at 9" or "last week" is a guess. The time goes on the
     * messages and not in the system prompt because a prompt that changes every minute can never be
     * reused from a provider's cache, while a sent message's time stays as it is.
     */
    private val timeZone: (() -> ZoneId)? = null,
    /**
     * Reads a message's picture for the model, usually [AgentHome.readImage]; it returns `null` for
     * one that's gone. Leave it `null` for a model that takes only text: the message then says a
     * picture was there, where sending it would fail every request of the conversation.
     */
    private val readImage: ((AgentImage) -> ByteArray?)? = null,
) {
    init {
        require(contextExchanges > 0) { "contextExchanges must be at least 1" }
        require(contextChars > 0) { "contextChars must be at least 1" }
        require(maxResumes >= 0) { "maxResumes must be non-negative" }
    }

    private val runMutex = Mutex()
    /** Guards [activeJob] and [stopRequested] together, so a Stop is never lost between them. */
    private val stopGate = Any()
    @Volatile private var activeJob: Job? = null
    @Volatile private var stopRequested = false
    /** What the model has streamed of the reply in progress, kept for [stop]. */
    private val streamed = StringBuilder()
    /** Whether the request [streamed] answers was tainted. */
    @Volatile private var streamingTainted = false
    /** Taint source labels for the request [streamed] answers, carried into [AgentEvent.RunStopped]. */
    @Volatile private var streamingTaintSources: List<String> = emptyList()
    private val messageCounter = AtomicLong(0L)
    @Volatile private var currentStatus = AgentReplay.replay(eventLog).status

    /**
     * Where the run stands as runs start, pause, complete, or fail; safe to read from any thread. Not
     * a signal: a runner does file I/O and belongs off the UI thread, where a signal can't be
     * written. Show a run's progress from what [runPending] streams and returns.
     */
    public val status: AgentRunStatus
        get() = currentStatus

    /** Enqueues a user message into [inbox] and returns its inbox sequence number. */
    public fun sendUserMessage(
        text: String,
        id: String = "msg_${clock.nowMillis()}_${messageCounter.incrementAndGet()}",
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
        grantDuration: GrantDuration = GrantDuration.Once,
    ): Long =
        inbox.enqueue(
            InboxEvent.ApprovalDecision(
                approvalId = approvalId,
                approved = approved,
                note = note,
                createdAtMillis = clock.nowMillis(),
                grantDuration = grantDuration,
            )
        )

    /**
     * Stops the run in progress for good (the person's Stop), unlike a cancelled or killed process,
     * which resumes on the next wake-up. A running [runPending] is cancelled and the log gets
     * [AgentEvent.RunStopped] with what had streamed; a run paused for approval ends the same way.
     * Messages that arrive later start a new run. Does nothing when no run is open.
     */
    public fun stop() {
        synchronized(stopGate) {
            stopRequested = true
            val job = activeJob
            if (job != null) {
                job.cancel(STOPPED)
                return
            }
        }
        // No wake-up running: end a run paused for approval, if there is one. If a wake-up holds
        // the lock but hasn't started, it sees the request when it does; if one is finishing, the
        // request stays for the next wake-up, which ends the run if it's still open.
        if (!runMutex.tryLock()) return
        try {
            recordStop("")
        } finally {
            synchronized(stopGate) { stopRequested = false }
            runMutex.unlock()
        }
    }

    /**
     * Asks for [stop] without touching the log, so any thread may call it while another works the
     * log: a wake-up in progress is cancelled and records the Stop, with what had streamed, on its
     * own thread. With none running, the request waits for the next wake-up on this runner, which
     * ends the run if one is open; a run paused for approval needs [stop], from the log's thread.
     */
    public fun requestStop() {
        synchronized(stopGate) {
            stopRequested = true
            activeJob?.cancel(STOPPED)
        }
    }

    /**
     * Starts fresh (`RAVEN-R5C.md` §3.2): stops any run in progress or paused, then marks the log so
     * no model request reaches back past this point. What came before, and its taint, is out of the
     * model's sight; the log, and what the person sees, keep it. What should last belongs in memory.
     */
    public suspend fun startFresh() {
        stop()
        runMutex.withLock {
            // A wake-up that began after the Stop above could have opened a run again (a race guard
            // no test hits deterministically; it does nothing when no run is open).
            recordStop("")
            eventLog.append(AgentEvent.ContextCleared(clock.nowMillis()))
        }
    }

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
            try {
                val runOpen = AgentReplay.replay(eventLog).activeRunId != null
                var completedResult: AgentRunResult? = null
                // A Stop cancels this scope, never the caller's coroutine.
                val result =
                    try {
                        coroutineScope {
                            synchronized(stopGate) {
                                activeJob = coroutineContext[Job]
                                // A Stop that came while this call waited for the lock applies to the run
                                // it would resume. With none open, it came after the last run ended.
                                if (stopRequested) {
                                    if (runOpen) coroutineContext.cancel(STOPPED) else stopRequested = false
                                }
                            }
                            // Stopped or cancelled before it began: the run takes nothing from the inbox.
                            ensureActive()
                            runLocked(onStream).also {
                                if (it.status == AgentRunStatus.Completed) completedResult = it
                            }
                        }
                    } catch (ce: CancellationException) {
                        val done = completedResult
                        if (done != null && stopRequested) {
                            // Stop arrived after the final answer was already logged and finished.
                            synchronized(stopGate) {
                                activeJob = null
                                stopRequested = false
                            }
                            currentCoroutineContext().ensureActive()
                            done
                        } else {
                            throw ce
                        }
                    }
                // A Stop that landed after the scope ended still ends a run left paused. It's read
                // and cleared with the job under the gate: a later Stop finds no job and the lock
                // held, so it stays requested for the next wake-up, which applies it to a run still
                // open. (A race window no test can hit deterministically.)
                val lateStop =
                    synchronized(stopGate) {
                        activeJob = null
                        stopRequested.also { stopRequested = false }
                    }
                if (lateStop && result.status == AgentRunStatus.WaitingForApproval) recordStop("")
                else result
            } catch (ce: CancellationException) {
                // The process going away: leave the run to resume.
                if (!stopRequested) throw ce
                val partial = synchronized(streamed) { streamed.toString() }
                val stopped = withContext(NonCancellable) { recordStop(partial) }
                synchronized(stopGate) {
                    activeJob = null
                    stopRequested = false
                }
                // When the caller was cancelled too, it still is.
                currentCoroutineContext().ensureActive()
                stopped
            } finally {
                synchronized(stopGate) { activeJob = null }
                synchronized(streamed) { streamed.clear() }
                streamingTainted = false
                streamingTaintSources = emptyList()
            }
        }

    /** Ends the open run, if any, for good with [partialText] (redacted), under [runMutex]. */
    private fun recordStop(partialText: String): AgentRunResult {
        val runId = AgentReplay.replay(eventLog).activeRunId
        if (runId != null) {
            val safePartial = VaultPlaceholders.redactSecrets(partialText, vault.knownSecretValues())
            val stoppedTainted = safePartial.isNotEmpty() && streamingTainted
            val stoppedSources = if (stoppedTainted) streamingTaintSources else emptyList()
            eventLog.append(
                AgentEvent.RunStopped(
                    runId = runId,
                    partialText = safePartial,
                    timestampMillis = clock.nowMillis(),
                    tainted = stoppedTainted,
                    taintSources = stoppedSources,
                )
            )
        }
        val status = AgentReplay.replay(eventLog).status
        currentStatus = status
        return AgentRunResult(runId = runId.orEmpty(), status = status)
    }

    private suspend fun runLocked(onStream: ((ModelStreamEvent) -> Unit)?): AgentRunResult {
            var state = AgentReplay.replay(eventLog)
            val pendingInbox = inbox.pending()

            // Nothing in inbox AND no crashed in-flight run to resume.
            if (pendingInbox.isEmpty() && state.status != AgentRunStatus.Running) {
                currentStatus = state.status
                return AgentRunResult(
                    runId = state.activeRunId.orEmpty(),
                    status = state.status,
                    finalText = state.lastFinalText,
                    pendingApproval = state.pendingApproval,
                    error = state.lastError,
                    errorKind = state.lastErrorKind,
                )
            }

            // Approval decisions alone never start a run: with no run open (it was stopped or
            // failed), they answer nothing.
            if (
                state.activeRunId == null &&
                    pendingInbox.all { it.event is InboxEvent.ApprovalDecision }
            ) {
                inbox.acknowledgeUpTo(pendingInbox.last().seq)
                currentStatus = state.status
                return AgentRunResult(
                    runId = "",
                    status = state.status,
                    finalText = state.lastFinalText,
                    error = state.lastError,
                    errorKind = state.lastErrorKind,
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
                    currentStatus = AgentRunStatus.WaitingForApproval
                    return AgentRunResult(
                        runId = awaiting?.runId.orEmpty(),
                        status = AgentRunStatus.WaitingForApproval,
                        pendingApproval = awaiting,
                    )
                }
            }

            // Resume-loop cap for interrupted Running runs (waking from WaitingForApproval does
            // not count). Checked before touching the inbox or calling any provider/tool so a
            // deterministic crash cannot loop forever or swallow newly queued inbox messages.
            if (state.status == AgentRunStatus.Running) {
                val activeId = checkNotNull(state.activeRunId)
                if (state.resumeAttempts >= maxResumes) {
                    val errorMessage = resumeCapError(maxResumes)
                    eventLog.append(
                        AgentEvent.RunFailed(
                            runId = activeId,
                            message = errorMessage,
                            timestampMillis = clock.nowMillis(),
                        )
                    )
                    currentStatus = AgentRunStatus.Failed
                    return AgentRunResult(
                        runId = activeId,
                        status = AgentRunStatus.Failed,
                        error = errorMessage,
                    )
                }
            }

            val resumingInterruptedRun = state.status == AgentRunStatus.Running
            val wakingFromApproval = state.status == AgentRunStatus.WaitingForApproval
            val runId = state.activeRunId ?: "run_${state.runCount + 1}"
            val isNewRun = state.activeRunId == null
            val runReceipts = ArrayList<PrivacyReceipt>()
            var turnsExecuted = 0

            currentStatus = AgentRunStatus.Running
            val streamTo: (ModelStreamEvent) -> Unit = { event ->
                // What arrives after a Stop isn't what the person saw stop.
                if (event is ModelStreamEvent.TextDelta && !stopRequested) synchronized(streamed) { streamed.append(event.text) }
                onStream?.invoke(event)
            }
            try {
                if (resumingInterruptedRun) {
                    eventLog.append(
                        AgentEvent.RunResumed(
                            runId = runId,
                            attempt = state.resumeAttempts + 1,
                            timestampMillis = clock.nowMillis(),
                        )
                    )
                    state = AgentReplay.replay(eventLog)
                }
                val runSystemPrompt = systemPromptSource?.invoke() ?: TrustedText(systemPrompt)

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
                    if (
                        absorbInboxEntries(
                            runId = runId,
                            entries = pendingInbox,
                            state = state,
                            matchApprovals = wakingFromApproval,
                            includeExternalEvents = true,
                        ) || isNewRun
                    ) {
                        state = AgentReplay.replay(eventLog)
                    }
                }

                // 2. Main durable turn + tool loop.
                while (true) {
                    // 2a. Execute any pending tool calls recorded in the log before calling the model.
                    if (state.pendingToolCalls.isNotEmpty()) {
                        currentCoroutineContext().ensureActive()
                        val pauseResult = processPendingToolCalls(runId, state, runReceipts, turnsExecuted)
                        if (pauseResult != null) {
                            currentStatus = pauseResult.status
                            return pauseResult
                        }
                        state = AgentReplay.replay(eventLog)
                        continue
                    }

                    // 2b. Safe point (no pending tool calls): absorb mid-run steering messages and
                    //     timers before deciding whether the run has finished (RAVEN-R6.md §2).
                    //     Never drain after a Stop: post-stop messages wait for the next run.
                    val midRunInbox = inbox.pending()
                    if (currentCoroutineContext().isActive && midRunInbox.isNotEmpty()) {
                        if (
                            absorbInboxEntries(
                                runId = runId,
                                entries = midRunInbox,
                                state = state,
                                matchApprovals = false,
                                includeExternalEvents = false,
                            )
                        ) {
                            state = AgentReplay.replay(eventLog)
                        }
                    }

                    // 2b'. With no call open, place the oldest queued card tap as a tool call, recorded
                    //      as the model's are, so 2a settles it through the same approval ladder
                    //      (RAVEN-R10.md, founder answer 2) and the model then sees its result.
                    //      Never after a Stop: the run ends and drops what's queued.
                    val tap = state.queuedUiToolRequests.firstOrNull()
                    if (tap != null && currentCoroutineContext().isActive) {
                        placeUiToolCall(tap)
                        state = AgentReplay.replay(eventLog)
                        continue
                    }

                    // 2c. Once the last message is a terminal assistant reply and the safe-point
                    //     drain appended nothing, finish Completed without a cancellation check:
                    //     the answer is already logged and shown, so a late Stop must not turn it
                    //     into RunStopped.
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
                        currentStatus = AgentRunStatus.Completed
                        return AgentRunResult(
                            runId = runId,
                            status = AgentRunStatus.Completed,
                            finalText = lastMsg.content,
                            receipts = runReceipts,
                            turnsExecuted = turnsExecuted,
                        )
                    }

                    currentCoroutineContext().ensureActive()

                    if (turnsExecuted >= maxTurnsPerRun) {
                        val msg = "Run exceeded max turns ($maxTurnsPerRun)"
                        eventLog.append(AgentEvent.RunFailed(runId, msg, clock.nowMillis()))
                        currentStatus = AgentRunStatus.Failed
                        return AgentRunResult(
                            runId = runId,
                            status = AgentRunStatus.Failed,
                            error = msg,
                            receipts = runReceipts,
                            turnsExecuted = turnsExecuted,
                        )
                    }

                    // 2d. Build redacted ModelRequest + PrivacyReceipt and call provider.
                    val secretValues = vault.knownSecretValues()
                    val zone = timeZone?.invoke()
                    val safeSystemPrompt =
                        VaultPlaceholders.redactSecrets(runSystemPrompt.text, secretValues).let {
                            if (zone == null) it else "$it\n\n${MessageTime.PROMPT}".trimStart()
                        }
                    val windowStart =
                        AgentReplay.windowStart(state.messages, contextExchanges, contextChars, state.contextStart)
                    // Tainted when anything the model will see came from outside (RAVEN-R5C.md §3.1).
                    val requestTainted =
                        runSystemPrompt.untrusted ||
                            state.messageTainted.subList(windowStart, state.messageTainted.size).any { it }
                    val requestTaintSources =
                        if (requestTainted) {
                            val rawSources = ArrayList<String>()
                            if (runSystemPrompt.untrusted) {
                                rawSources += runSystemPrompt.taintSources.ifEmpty { listOf(TaintSources.UNLABELED) }
                            }
                            for (i in windowStart until state.messageTaintSources.size) {
                                if (state.messageTainted[i]) {
                                    rawSources += state.messageTaintSources[i]
                                }
                            }
                            TaintSources.collect(rawSources, secretValues = secretValues)
                        } else {
                            emptyList()
                        }
                    val modelMessages = buildList {
                        if (safeSystemPrompt.isNotBlank()) {
                            add(ModelMessage(role = ModelRole.System, content = safeSystemPrompt))
                        }
                        val recent =
                            AgentImages.attach(
                                messages = state.messages.subList(windowStart, state.messages.size),
                                images = state.messageImages.subList(windowStart, state.messages.size),
                                read = readImage,
                            )
                        for (recentMessage in recent) {
                            val message = scrubModelMessage(recentMessage, secretValues)
                            add(if (zone == null) message else MessageTime.stamped(message, zone))
                        }
                    }
                    val request =
                        ModelRequest(
                            model = model,
                            messages = modelMessages,
                            tools = tools.definitions(scope, scopeStore, agentId),
                            reasoningEffort = reasoningEffort,
                            maxTokens = maxTokens,
                        )
                    val wirePayload = provider.formatWirePayload(request)
                    val turnIndex = state.receipts.count { it.runId == runId && it.turnIndex > 0 } + 1
                    val requestHiddenItems =
                        SensitiveContentFilter.mergeHiddenItems(
                            state.messageHiddenItems
                                .subList(windowStart, state.messageHiddenItems.size)
                                .flatten()
                        )
                    val receipt =
                        PrivacyReceipt(
                            runId = runId,
                            provider = provider.providerId,
                            model = model,
                            destination = provider.endpoint,
                            requestPayloadRedacted = AgentImages.withoutBytes(wirePayload, modelMessages),
                            substitutedSecrets = emptyList(),
                            timestampMillis = clock.nowMillis(),
                            turnIndex = turnIndex,
                            payloadBytes = wirePayload.toByteArray(Charsets.UTF_8).size,
                            hiddenItems = requestHiddenItems,
                        )
                    eventLog.append(AgentEvent.PrivacyReceiptRecorded(receipt, receipt.timestampMillis))
                    runReceipts += receipt

                    synchronized(streamed) { streamed.clear() }
                    streamingTainted = requestTainted
                    streamingTaintSources = requestTaintSources
                    val response = provider.complete(request, streamTo)
                    // A reply that comes back after a Stop (a provider that noticed it late) is not
                    // logged: the person never saw it. The Stop keeps what had streamed.
                    currentCoroutineContext().ensureActive()
                    // Logged below as the assistant message: no longer partial.
                    synchronized(streamed) { streamed.clear() }
                    streamingTainted = false
                    streamingTaintSources = emptyList()
                    turnsExecuted++

                    val safeText =
                        VaultPlaceholders.redactSecrets(response.text, vault.knownSecretValues())
                    val safeReasoning =
                        VaultPlaceholders.redactSecrets(response.reasoning, vault.knownSecretValues())
                    // Signed or encrypted blocks can't be redacted: if one holds a secret, drop them
                    // all (the model loses its thread of reasoning, never the secret).
                    val safeDetails =
                        response.reasoningDetailsJson?.takeIf {
                            VaultPlaceholders.redactSecrets(it, vault.knownSecretValues()) == it
                        }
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
                            reasoningDetailsJson = safeDetails,
                            tainted = requestTainted,
                            taintSources = requestTaintSources,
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
                                tainted = requestTainted,
                                timestampMillis = clock.nowMillis(),
                            )
                        )
                    }

                    state = AgentReplay.replay(eventLog)
                }
                @Suppress("UNREACHABLE_CODE")
                error("Unreachable")
            } catch (ce: CancellationException) {
                // A Stop is recorded by runPending; anything else leaves the log for exact resume.
                if (!stopRequested) currentStatus = AgentReplay.replay(eventLog).status
                throw ce
            } catch (e: Exception) {
                // A provider may report a cancel (a Stop, or the process going away) as an I/O
                // failure; it is still a cancel, recorded as one by runPending.
                if (!currentCoroutineContext().isActive) {
                    if (!stopRequested) currentStatus = AgentReplay.replay(eventLog).status
                    currentCoroutineContext().ensureActive()
                }
                val safeErr =
                    VaultPlaceholders.redactSecrets(
                        e.message ?: e::class.simpleName ?: "Agent run failed",
                        vault.knownSecretValues(),
                    )
                val failure = e as? ModelProviderException
                eventLog.append(AgentEvent.RunFailed(runId, safeErr, clock.nowMillis(), failure?.kind))
                currentStatus = AgentRunStatus.Failed
                return AgentRunResult(
                    runId = runId,
                    status = AgentRunStatus.Failed,
                    error = safeErr,
                    receipts = runReceipts,
                    turnsExecuted = turnsExecuted,
                    errorKind = failure?.kind,
                    retryAfterSeconds = failure?.retryAfterSeconds,
                )
            }
    }

    public companion object {
        private val STOPPED = CancellationException("Stopped by the person")

        /** The call id a card tap ([InboxEvent.UiToolRequest] [id]) gets in the model's history. */
        internal fun uiCallId(id: String): String = "ui_$id"

        private fun resumeCapError(maxResumes: Int): String =
            "This run was interrupted $maxResumes times in a row and was stopped."

        /** About twenty back-and-forths with their tool calls ([AgentRunner] `contextExchanges`). */
        public const val DEFAULT_CONTEXT_EXCHANGES: Int = 40

        /** About 50k tokens of English: room for the system prompt and a reply in most models. */
        public const val DEFAULT_CONTEXT_CHARS: Int = 200_000

        /** Default cap on resumes of an interrupted run ([AgentRunner] `maxResumes`, `RAVEN-R6.md` §2). */
        public const val DEFAULT_MAX_RESUMES: Int = 3

        private fun interruptedToolOutput(toolName: String): String =
            "Interrupted: '$toolName' started before the process stopped, so it may or may not " +
                "have happened. Inspect the current state (for example, read the file) before retrying."

        /**
         * Scrubs active [secretValues] from every outbound message field before building
         * [ModelRequest] so both the wire payload and its [PrivacyReceipt] reflect newly-added
         * secrets identically (`RAVEN-R7.md` §7).
         */
        private fun scrubModelMessage(
            message: ModelMessage,
            secretValues: Collection<String>,
        ): ModelMessage {
            if (secretValues.isEmpty()) return message
            val safeContent = VaultPlaceholders.redactSecrets(message.content, secretValues)
            val safeToolCalls =
                if (message.toolCalls.isEmpty()) {
                    message.toolCalls
                } else {
                    message.toolCalls.map { tc ->
                        val safeArgs = VaultPlaceholders.redactSecrets(tc.argumentsJson, secretValues)
                        if (safeArgs == tc.argumentsJson) tc else tc.copy(argumentsJson = safeArgs)
                    }
                }
            // Signed or encrypted reasoning blocks cannot be partially redacted: drop if tainted.
            val safeDetails =
                message.reasoningDetailsJson?.takeIf {
                    VaultPlaceholders.redactSecrets(it, secretValues) == it
                }
            return if (
                safeContent == message.content &&
                    safeToolCalls == message.toolCalls &&
                    safeDetails == message.reasoningDetailsJson
            ) {
                message
            } else {
                message.copy(
                    content = safeContent,
                    toolCalls = safeToolCalls,
                    reasoningDetailsJson = safeDetails,
                )
            }
        }
    }

    /**
     * Absorbs [entries] into [eventLog] (deduplicated against [state], secrets redacted) and
     * acknowledges the inbox cursor only after durable appends succeed. Returns `true` if any
     * event was appended to [eventLog].
     *
     * When [includeExternalEvents] is `false` (mid-run drain), stops before the first
     * [InboxEvent.ExternalEvent] so it is never acknowledged without being absorbed.
     */
    private fun absorbInboxEntries(
        runId: String,
        entries: List<InboxEntry>,
        state: AgentReplayState,
        matchApprovals: Boolean,
        includeExternalEvents: Boolean,
    ): Boolean {
        val activeApprovalsById =
            if (matchApprovals) {
                buildMap<String, PendingApproval> {
                    state.pendingApproval?.let { put(it.approvalId, it) }
                }
            } else {
                emptyMap()
            }
        val seenIds = state.absorbedEventIds.toMutableSet()
        val seenResolvedApprovalIds = state.resolvedApprovalIds.toMutableSet()
        val secretValues = vault.knownSecretValues()
        var lastAckSeq = 0L
        var appendedAny = false
        for (entry in entries) {
            when (val ev = entry.event) {
                is InboxEvent.UserMessage -> {
                    if (seenIds.add(ev.id)) {
                        val safeText = VaultPlaceholders.redactSecrets(ev.text, secretValues)
                        eventLog.append(
                            AgentEvent.UserMessage(
                                id = ev.id,
                                text = safeText,
                                provenance = ev.provenance,
                                timestampMillis = ev.createdAtMillis,
                            )
                        )
                        appendedAny = true
                    }
                    lastAckSeq = entry.seq
                }
                is InboxEvent.ExternalEvent -> {
                    if (!includeExternalEvents) break
                    if (seenIds.add(ev.id)) {
                        val filterResult =
                            if (ev.provenance == Provenance.Untrusted) {
                                SensitiveContentFilter.filter(
                                    text = ev.text,
                                    source = ev.source,
                                    mode = sensitiveFilterMode(),
                                )
                            } else {
                                SensitiveFilterResult(text = ev.text)
                            }
                        // Capture-boundary counts (ev.hiddenItems) plus anything caught here.
                        val mergedHidden =
                            SensitiveContentFilter.mergeHiddenItems(ev.hiddenItems + filterResult.hiddenItems)
                        val safeText =
                            VaultPlaceholders.redactSecrets(
                                "[${ev.source}] ${filterResult.text}",
                                secretValues,
                            )
                        val source =
                            if (ev.provenance == Provenance.Untrusted) {
                                TaintSources.normalize(ev.source, secretValues)
                            } else {
                                null
                            }
                        eventLog.append(
                            AgentEvent.UserMessage(
                                id = ev.id,
                                text = safeText,
                                provenance = ev.provenance,
                                timestampMillis = ev.createdAtMillis,
                                source = source,
                                hiddenItems = mergedHidden,
                                hopCount = ev.hopCount,
                                images = ev.images,
                            )
                        )
                        appendedAny = true
                    }
                    lastAckSeq = entry.seq
                }
                is InboxEvent.TimerFired -> {
                    val noteId = "timer:${ev.timerId}:${ev.createdAtMillis}"
                    if (seenIds.add(noteId)) {
                        val source =
                            if (ev.provenance == Provenance.Untrusted) {
                                TaintSources.timer(ev.label, secretValues)
                            } else {
                                null
                            }
                        val mode = sensitiveFilterMode()
                        val labelFilter =
                            if (ev.provenance == Provenance.Untrusted) {
                                SensitiveContentFilter.filter(
                                    text = ev.label,
                                    source = source,
                                    mode = mode,
                                )
                            } else {
                                SensitiveFilterResult(text = ev.label)
                            }
                        val payloadFilter =
                            if (ev.provenance == Provenance.Untrusted && !ev.payload.isNullOrBlank()) {
                                SensitiveContentFilter.filter(
                                    text = ev.payload,
                                    source = source,
                                    mode = mode,
                                )
                            } else {
                                SensitiveFilterResult(text = ev.payload.orEmpty())
                            }
                        val rawBody =
                            if (ev.payload.isNullOrBlank()) "[Timer: ${labelFilter.text}]"
                            else "[Timer: ${labelFilter.text}] ${payloadFilter.text}"
                        val safeBody = VaultPlaceholders.redactSecrets(rawBody, secretValues)
                        val hiddenItems =
                            SensitiveContentFilter.mergeHiddenItems(
                                labelFilter.hiddenItems + payloadFilter.hiddenItems
                            )
                        eventLog.append(
                            AgentEvent.SystemNote(
                                id = noteId,
                                text = safeBody,
                                provenance = ev.provenance,
                                timestampMillis = ev.createdAtMillis,
                                source = source,
                                hiddenItems = hiddenItems,
                            )
                        )
                        appendedAny = true
                    }
                    lastAckSeq = entry.seq
                }
                is InboxEvent.UiToolRequest -> {
                    if (seenIds.add(ev.id)) {
                        // Queued, not placed: the runner turns it into a tool call once no other
                        // call is open (placeUiToolCall), so the history stays call-then-result.
                        val sources =
                            if (ev.uiTainted) {
                                TaintSources.collect(ev.taintSources, secretValues = secretValues)
                                    .ifEmpty { listOf(TaintSources.GENUI_CARD) }
                            } else {
                                emptyList()
                            }
                        eventLog.append(
                            AgentEvent.UiToolRequested(
                                runId = runId,
                                id = ev.id,
                                toolName = ev.toolName,
                                argumentsJson = VaultPlaceholders.redactSecrets(ev.argumentsJson, secretValues),
                                tainted = ev.uiTainted,
                                taintSources = sources,
                                timestampMillis = ev.createdAtMillis,
                            )
                        )
                        appendedAny = true
                    }
                    lastAckSeq = entry.seq
                }
                is InboxEvent.ApprovalDecision -> {
                    val target = activeApprovalsById[ev.approvalId]
                    if (target != null && seenResolvedApprovalIds.add(ev.approvalId)) {
                        val tool = tools.find(target.toolName)
                        val isAlwaysAsk =
                            target.kind == ApprovalKind.AlwaysAsk ||
                                target.alwaysAskCategory != null ||
                                target.requiresBiometrics ||
                                tool == null ||
                                tool.requiresApproval ||
                                tool.name in scope.alwaysAskTools
                        val escalationForbidden = target.tainted || isAlwaysAsk
                        if (
                            ev.approved &&
                                ev.grantDuration == GrantDuration.Once &&
                                target.kind != ApprovalKind.PhonePoolMissing &&
                                target.requiresBiometrics &&
                                approvalProofs?.consumeBiometricProof(
                                    agentId,
                                    target.approvalId,
                                    ApprovalProofVerifier.argumentsSha256(target.argumentsJson),
                                ) != true
                        ) {
                            // No proof the person confirmed it here (forged, replayed, or written by
                            // a process that died after the prompt): leave the approval open, so the
                            // call pauses again for a fresh confirmation (RAVEN-R7.md §5).
                            seenResolvedApprovalIds.remove(ev.approvalId)
                        } else if (ev.approved && ev.grantDuration != GrantDuration.Once && escalationForbidden) {
                            // Harness-level refusal: a tainted run or an always-ask tool only ever
                            // gets Once or Deny; ForThisTask and Always are refused without
                            // touching ScopeStore or recording CapabilityGranted (RAVEN-R7.md §2).
                            eventLog.append(
                                AgentEvent.ApprovalResolved(
                                    approvalId = ev.approvalId,
                                    callId = target.callId,
                                    approved = false,
                                    note =
                                        "Grant duration '${ev.grantDuration.name}' is not allowed for tainted or always-ask actions",
                                    timestampMillis = ev.createdAtMillis,
                                )
                            )
                            appendedAny = true
                        } else {
                            // A PhonePoolMissing approval is about OS device permissions, never
                            // per-raven scopes: it never writes ScopeStore or records
                            // CapabilityGranted.
                            if (
                                ev.approved &&
                                    ev.grantDuration != GrantDuration.Once &&
                                    target.kind != ApprovalKind.PhonePoolMissing
                            ) {
                                val store = scopeStore
                                // Persist grants before ApprovalResolved so a crash before inbox
                                // ack never drops a ForThisTask/Always grant while marking the
                                // approval resolved. Never overwrite a capability revoked to Denied.
                                val grantable =
                                    target.missingCapabilities.filter { cap ->
                                        store == null ||
                                            store.grantState(agentId, cap) == CapabilityGrantState.Ask
                                    }
                                for (cap in grantable) {
                                    if (ev.grantDuration == GrantDuration.Always && store != null) {
                                        store.setGrantState(agentId, cap, CapabilityGrantState.Allowed)
                                    }
                                    eventLog.append(
                                        AgentEvent.CapabilityGranted(
                                            runId = target.runId,
                                            capability = cap,
                                            duration = ev.grantDuration,
                                            timestampMillis = ev.createdAtMillis,
                                        )
                                    )
                                }
                            }
                            val safeNote =
                                ev.note?.let { VaultPlaceholders.redactSecrets(it, secretValues) }
                            eventLog.append(
                                AgentEvent.ApprovalResolved(
                                    approvalId = ev.approvalId,
                                    callId = target.callId,
                                    approved = ev.approved,
                                    note = safeNote,
                                    timestampMillis = ev.createdAtMillis,
                                )
                            )
                            appendedAny = true
                        }
                    }
                    lastAckSeq = entry.seq
                }
            }
        }
        // Acknowledge inbox ONLY after every absorbed event was durably appended to eventLog.
        if (lastAckSeq > 0L) {
            inbox.acknowledgeUpTo(lastAckSeq)
        }
        return appendedAny
    }

    private fun placeUiToolCall(tap: AgentEvent.UiToolRequested) {
        val call = ModelToolCall(id = uiCallId(tap.id), name = tap.toolName, argumentsJson = tap.argumentsJson)
        val now = clock.nowMillis()
        eventLog.append(
            AgentEvent.AssistantMessage(
                runId = tap.runId,
                text = "",
                toolCalls = listOf(call),
                tainted = tap.tainted,
                taintSources = tap.taintSources,
                timestampMillis = now,
                fromUi = true,
            )
        )
        eventLog.append(
            AgentEvent.ToolCallRequested(
                runId = tap.runId,
                callId = call.id,
                toolName = call.name,
                argumentsJson = call.argumentsJson,
                tainted = tap.tainted,
                timestampMillis = now,
                fromUi = true,
            )
        )
    }

    private suspend fun processPendingToolCalls(
        runId: String,
        state: AgentReplayState,
        runReceipts: MutableList<PrivacyReceipt>,
        turnsExecuted: Int,
    ): AgentRunResult? {
        // Each call carries its request's taint; an untrusted result taints the calls after it,
        // including results recorded before a pause or a crash (the turn's results since its
        // assistant message).
        // Calls run in order, so every result recorded for this turn came before the open calls.
        val turnStart = state.messages.indexOfLast { it.role == ModelRole.Assistant }
        val turnTaintSources =
            if (turnStart >= 0) state.messageTaintSources[turnStart] else emptyList()
        var runTainted = false
        val runTaintSources = ArrayList<String>()
        for (i in turnStart + 1 until state.messages.size) {
            if (state.messages[i].role == ModelRole.Tool && state.messageTainted[i]) {
                runTainted = true
                runTaintSources += state.messageTaintSources[i]
            }
        }
        val secretValues = vault.knownSecretValues()
        val toolSuccessCounts = state.activeRunToolSuccessCounts.toMutableMap()
        for (call in state.pendingToolCalls) {
            currentCoroutineContext().ensureActive()
            val callKey = state.turnCallKey(call.callId)
            if (callKey in state.completedToolCallIds) continue

            val resolution = state.resolvedApprovals[callKey]
            // A recorded denial always counts: a denied call is never run, even if the tool is no
            // longer registered after a crash/restart or policy changed.
            if (resolution != null && !resolution.approved) {
                val safeNote =
                    resolution.note
                        ?.takeIf { it.isNotBlank() }
                        ?.let { ": ${VaultPlaceholders.redactSecrets(it, secretValues)}" }
                        .orEmpty()
                eventLog.append(
                    AgentEvent.ToolResult(
                        runId = runId,
                        callId = call.callId,
                        toolName = call.toolName,
                        output = "The person denied approval for '${call.toolName}'$safeNote.",
                        isError = true,
                        provenance = Provenance.Trusted,
                        timestampMillis = clock.nowMillis(),
                    )
                )
                continue
            }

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

            val callCaps = resolveCallCapabilities(tool, call.argumentsJson)
            val safety = resolveCallSafety(tool, call.argumentsJson)
            val liveScopeStore = scopeStore

            // Precedence 1 (RAVEN-R7.md §4): Capability Denied — immediate trusted error; never
            // asks, never executes, and overrides any in-run ForThisTask grant or prior approval.
            if (liveScopeStore != null && callCaps.isNotEmpty()) {
                val denied =
                    callCaps.filter {
                        liveScopeStore.grantState(agentId, it) == CapabilityGrantState.Denied
                    }
                if (denied.isNotEmpty()) {
                    val msg =
                        if (denied.size == 1) {
                            "Capability '${denied.first().name}' is disabled for this raven."
                        } else {
                            "Capabilities ${denied.joinToString(", ") { "'${it.name}'" }} are disabled for this raven."
                        }
                    eventLog.append(
                        AgentEvent.ToolResult(
                            runId = runId,
                            callId = call.callId,
                            toolName = tool.name,
                            output = msg,
                            isError = true,
                            provenance = Provenance.Trusted,
                            timestampMillis = clock.nowMillis(),
                        )
                    )
                    continue
                }
            }

            // Precedence 2 (RAVEN-R7.md §§4, 6): VaultConsumerMode.Forbidden — refuse any
            // {{vault:...}} placeholder immediately with a trusted error before approval or
            // execution (checking both raw JSON and decoded JSON strings against Unicode escapes).
            if (
                tool.vaultConsumer == VaultConsumerMode.Forbidden &&
                    containsVaultPlaceholder(call.argumentsJson)
            ) {
                eventLog.append(
                    AgentEvent.ToolResult(
                        runId = runId,
                        callId = call.callId,
                        toolName = tool.name,
                        output = "Tool '${tool.name}' cannot use vault items.",
                        isError = true,
                        provenance = Provenance.Trusted,
                        timestampMillis = clock.nowMillis(),
                    )
                )
                continue
            }

            val taintedNow = runTainted || call.tainted
            val taintSourcesNow =
                if (taintedNow) {
                    val combined = ArrayList<String>()
                    if (call.tainted) combined += turnTaintSources
                    combined += runTaintSources
                    TaintSources.collect(combined, secretValues = secretValues)
                } else {
                    emptyList()
                }
            val askCaps =
                if (liveScopeStore != null && callCaps.isNotEmpty()) {
                    callCaps.filterTo(LinkedHashSet()) { cap ->
                        liveScopeStore.grantState(agentId, cap) == CapabilityGrantState.Ask &&
                            cap !in state.taskGrantedCapabilities
                    }
                } else {
                    emptySet()
                }

            // Precedence 3: Missing from Phone Pool.
            val poolResolution = state.resolvedPhonePoolApprovals[callKey]
            val livePool = phonePool?.invoke()
            val missingFromPool =
                if (livePool != null && callCaps.isNotEmpty()) {
                    callCaps.filterTo(LinkedHashSet()) { it !in livePool.granted }
                } else {
                    emptySet()
                }
            if (missingFromPool.isNotEmpty()) {
                if (poolResolution == null) {
                    return pauseForApproval(
                        runId = runId,
                        state = state,
                        tool = tool,
                        call = call,
                        taintedNow = taintedNow,
                        taintSources = taintSourcesNow,
                        kind = ApprovalKind.PhonePoolMissing,
                        missingCapabilities = missingFromPool,
                        safety = safety,
                        runReceipts = runReceipts,
                        turnsExecuted = turnsExecuted,
                    )
                }
                val missingNames = missingFromPool.joinToString(", ") { "'${it.name}'" }
                eventLog.append(
                    AgentEvent.ToolResult(
                        runId = runId,
                        callId = call.callId,
                        toolName = tool.name,
                        output =
                            if (missingFromPool.size == 1) {
                                "Capability $missingNames is not granted on this device."
                            } else {
                                "Capabilities $missingNames are not granted on this device."
                            },
                        isError = true,
                        provenance = Provenance.Trusted,
                        timestampMillis = clock.nowMillis(),
                    )
                )
                continue
            }

            // Precedence 4: Always-ask tool (Once only).
            val isAlwaysAsk =
                tool.requiresApproval ||
                    tool.name in scope.alwaysAskTools ||
                    safety.alwaysAskCategory != null ||
                    safety.requiresBiometrics
            if (isAlwaysAsk) {
                if (resolution == null) {
                    return pauseForApproval(
                        runId = runId,
                        state = state,
                        tool = tool,
                        call = call,
                        taintedNow = taintedNow,
                        taintSources = taintSourcesNow,
                        kind = ApprovalKind.AlwaysAsk,
                        missingCapabilities = askCaps,
                        safety = safety,
                        runReceipts = runReceipts,
                        turnsExecuted = turnsExecuted,
                    )
                }
            } else if (
                (scope.requireApprovalWhenTainted && taintedNow && tool.risk != ToolRisk.ReadOnly) ||
                    (call.fromUi && call.tainted)
            ) {
                // Precedence 5: Tainted SideEffect/Destructive always pauses (Once only), overriding
                // both GrantDuration.Always and GrantDuration.ForThisTask. A button on a card built
                // from outside content always asks, even for a ReadOnly tool (RAVEN-R10.md, founder
                // answer 2): its label was written by whoever wrote that content.
                if (resolution == null) {
                    return pauseForApproval(
                        runId = runId,
                        state = state,
                        tool = tool,
                        call = call,
                        taintedNow = true,
                        taintSources = taintSourcesNow,
                        kind = ApprovalKind.Action,
                        missingCapabilities = askCaps,
                        safety = safety,
                        runReceipts = runReceipts,
                        turnsExecuted = turnsExecuted,
                    )
                }
            } else if (askCaps.isNotEmpty()) {
                // Precedence 6: Capability is Ask (not Allowed and not granted ForThisTask).
                // Clean runs offer Once / ForThisTask / Always; tainted ReadOnly runs also pause
                // here with tainted = true so ForThisTask and Always remain refused by the harness.
                if (resolution == null) {
                    return pauseForApproval(
                        runId = runId,
                        state = state,
                        tool = tool,
                        call = call,
                        taintedNow = taintedNow,
                        taintSources = taintSourcesNow,
                        kind = ApprovalKind.ScopeGrant,
                        missingCapabilities = askCaps,
                        safety = safety,
                        runReceipts = runReceipts,
                        turnsExecuted = turnsExecuted,
                    )
                }
            }
            // Precedence 7: Clean Allowed (or approved Once / ForThisTask) — execute.

            val ctx =
                ToolCallContext(
                    runId = runId,
                    callId = call.callId,
                    tainted = taintedNow,
                    vault = vault,
                    clock = clock,
                    idempotencyKey = "$runId:${state.currentTurnSeq}:${call.callId}",
                    hopCount = state.activeRunHopCount,
                    priorSuccessfulCallsInRun = toolSuccessCounts[tool.name] ?: 0,
                )
            val result =
                runOrRecoverCall(
                    runId = runId,
                    tool = tool,
                    call = call,
                    alreadyStarted = callKey in state.startedToolCallIds,
                    context = ctx,
                )
            if (!result.isError) {
                toolSuccessCounts[tool.name] = (toolSuccessCounts[tool.name] ?: 0) + 1
            }
            val safeSource =
                if (result.provenance == Provenance.Untrusted) {
                    TaintSources.normalize(result.source, secretValues)
                } else {
                    null
                }
            if (result.provenance == Provenance.Untrusted) {
                runTainted = true
                runTaintSources += safeSource ?: TaintSources.UNLABELED
            }
            eventLog.append(
                AgentEvent.ToolResult(
                    runId = runId,
                    callId = call.callId,
                    toolName = tool.name,
                    output = result.output,
                    isError = result.isError,
                    provenance = result.provenance,
                    timestampMillis = clock.nowMillis(),
                    source = safeSource,
                    hiddenItems = result.hiddenItems,
                )
            )
        }
        return null
    }

    private fun <A> resolveCallCapabilities(
        tool: AgentTool<A>,
        argumentsJson: String,
    ): Set<Capability> =
        when (val parsed = tools.parseArguments(tool, argumentsJson)) {
            is ParseResult.Success -> tool.callCapabilities(parsed.value)
            is ParseResult.Failure -> tool.requiredCapabilities
        }

    private fun <A> resolveCallSafety(tool: AgentTool<A>, argumentsJson: String): ToolCallSafety =
        when (val parsed = tools.parseArguments(tool, argumentsJson)) {
            is ParseResult.Success -> tool.callSafety(parsed.value)
            is ParseResult.Failure ->
                ToolCallSafety(
                    alwaysAskCategory = tool.alwaysAskCategory,
                    requiresBiometrics = tool.requiresBiometrics,
                )
        }

    private fun pauseForApproval(
        runId: String,
        state: AgentReplayState,
        tool: AgentTool<*>,
        call: AgentEvent.ToolCallRequested,
        taintedNow: Boolean,
        taintSources: List<String>,
        kind: ApprovalKind,
        missingCapabilities: Set<Capability>,
        safety: ToolCallSafety,
        runReceipts: List<PrivacyReceipt>,
        turnsExecuted: Int,
    ): AgentRunResult {
        val approvalId =
            if (kind == ApprovalKind.PhonePoolMissing) {
                "apr_${runId}_t${state.currentTurnSeq}_${call.callId}_pool"
            } else {
                "apr_${runId}_t${state.currentTurnSeq}_${call.callId}"
            }
        val effectiveSources = if (taintedNow) taintSources else emptyList()
        val capsLabel = missingCapabilities.joinToString(", ") { it.name }
        val reason =
            when (kind) {
                ApprovalKind.PhonePoolMissing ->
                    buildString {
                        append("Grant device permission for $capsLabel to run '${tool.name}'")
                        if (taintedNow) append(" (triggered after reading untrusted external content)")
                    }
                ApprovalKind.ScopeGrant ->
                    tool.approvalReason
                        ?: buildString {
                            append("Allow '${tool.name}' (requires $capsLabel)")
                            if (taintedNow) append(" (triggered after reading untrusted external content)")
                        }
                ApprovalKind.AlwaysAsk,
                ApprovalKind.Action ->
                    tool.approvalReason
                        ?: buildString {
                            append("Allow tool '${tool.name}'")
                            if (taintedNow) append(" (triggered after reading untrusted external content)")
                        }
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
                kind = kind,
                missingCapabilities = missingCapabilities,
                taintSources = effectiveSources,
                alwaysAskCategory = safety.alwaysAskCategory,
                requiresBiometrics = safety.requiresBiometrics,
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
                kind = kind,
                missingCapabilities = missingCapabilities,
                taintSources = effectiveSources,
                alwaysAskCategory = safety.alwaysAskCategory,
                requiresBiometrics = safety.requiresBiometrics,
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

    private fun containsVaultPlaceholder(argumentsJson: String): Boolean {
        if (VaultPlaceholders.findPlaceholders(argumentsJson).isNotEmpty()) return true
        val parsed = (JsonParser.parse(argumentsJson) as? ParseResult.Success)?.value ?: return false
        return jsonContainsVaultPlaceholder(parsed)
    }

    private fun jsonContainsVaultPlaceholder(value: JsonValue): Boolean =
        when (value) {
            is JsonValue.Str -> VaultPlaceholders.findPlaceholders(value.value).isNotEmpty()
            is JsonValue.Arr -> value.elements.any { jsonContainsVaultPlaceholder(it) }
            is JsonValue.Obj ->
                value.fields.entries.any { (k, v) ->
                    VaultPlaceholders.findPlaceholders(k).isNotEmpty() ||
                        jsonContainsVaultPlaceholder(v)
                }
            else -> false
        }

    private suspend fun <A> runOrRecoverCall(
        runId: String,
        tool: AgentTool<A>,
        call: AgentEvent.ToolCallRequested,
        alreadyStarted: Boolean,
        context: ToolCallContext,
    ): ToolExecutionResult {
        val parsed =
            when (val res = tools.parseArguments(tool, call.argumentsJson)) {
                is ParseResult.Failure -> return tools.invalidArgumentsResult(tool.name, res)
                is ParseResult.Success -> res.value
            }

        val filterMode = sensitiveFilterMode()
        if (alreadyStarted && tool.replayPolicy == ToolReplayPolicy.AtMostOnce) {
            return tools.recoverParsed(tool, parsed, context, filterMode)
                ?: ToolExecutionResult(
                    output = interruptedToolOutput(tool.name),
                    isError = true,
                    provenance = Provenance.Trusted,
                )
        }

        eventLog.append(
            AgentEvent.ToolCallStarted(
                runId = runId,
                callId = call.callId,
                toolName = tool.name,
                timestampMillis = clock.nowMillis(),
            )
        )
        return tools.executeParsed(tool, parsed, context, filterMode)
    }
}
