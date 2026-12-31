package crow.agent.android

import crow.agent.AgentEvent
import crow.agent.AgentImage
import crow.agent.AgentRunResult
import crow.agent.AgentRunStatus
import crow.agent.AgentRunner
import crow.agent.AgentScope
import crow.agent.AgentToolRegistry
import crow.agent.EmptySecretVault
import crow.agent.ModelErrorKind
import crow.agent.ModelProvider
import crow.agent.ModelStreamEvent
import crow.agent.PendingApproval
import crow.agent.PhonePoolState
import crow.agent.ScopeStore
import crow.agent.SecretVault
import crow.agent.TrustedText
import crow.system.ForegroundType
import crow.system.ThermalStatus
import java.time.ZoneId

/**
 * Configuration describing the single foreground-service notification maintained by [AgentHost]
 * while one or more agents are actively running (`RAVEN-R6.md` §3).
 *
 * When supplied to [AgentHost], the host starts one foreground task of [type] (default
 * [ForegroundType.SpecialUse]) with `stoppable = true` (wired to [AgentHost.stopAll]) as soon as
 * an eligible wake begins, updates its body text via [formatText] whenever the set of running
 * agents changes, stops it immediately as soon as no agent is running, and falls back to expedited
 * `Work` (`WorkSchedule.Once(expedited = true)`, `Constraints(network = Network.Connected)`)
 * whenever starting foreground work is ineligible (for example from `BOOT_COMPLETED`) or returns
 * [crow.system.ForegroundStart.NotAllowed].
 *
 * @property channelId Notification channel id (must be created via `process.notifications.channel`).
 * @property notificationId Stable notification id/tag for the foreground task (defaults to
 *   [channelId]).
 * @property title Notification title (for example `"Raven"`).
 * @property type Manifest-declared foreground service type (defaults to
 *   [ForegroundType.SpecialUse]).
 * @property formatText Formats the live notification body text for the non-empty list of active
 *   agent IDs. May be invoked on the caller thread of `enqueue`/`wake` or on the host's scope
 *   thread, so implementations should use lock-free/untracked reads (such as `Signal.peek()`).
 */
public data class AgentForegroundConfig(
    public val channelId: String,
    public val notificationId: String = channelId,
    public val title: String,
    public val type: ForegroundType = ForegroundType.SpecialUse,
    public val formatText: (runningAgentIds: List<String>) -> String,
)

/**
 * Runtime configuration produced by [AgentRuntimeFactory] for one agent wake-up (`RAVEN-R6.md`
 * §1).
 *
 * Constructed on the [AgentHost] scope thread right before a wake-up executes on the I/O
 * dispatcher so app-owned reactive settings (selected model, provider, tools, reasoning effort) can
 * be snapshotted safely without touching signals from background threads.
 *
 * @property model Provider model identifier (for example `"anthropic/claude-sonnet-4"`).
 * @property provider Cloud or fake [ModelProvider] answering model turns.
 * @property tools Registered schema-validated tools exposed to this agent.
 * @property systemPrompt Fallback static system prompt used when [systemPromptSource] is `null`.
 * @property systemPromptSource Optional dynamic prompt supplier read at the start of every run (for
 *   example `{ directory.prompt(agentId) }`).
 * @property vault Boundary-only secret vault scrubbed from logs and tool results.
 * @property scope Capability scope and taint-approval policy for this agent.
 * @property reasoningEffort Optional provider reasoning-effort setting.
 * @property maxTokens Optional per-turn output token budget.
 * @property maxTurnsPerRun Maximum model turns allowed in one wake-up run.
 * @property contextExchanges Maximum number of recent exchanges included in each model request.
 * @property contextChars Character cap on the recent-exchange context window.
 * @property maxResumes Maximum consecutive resumes of an interrupted [AgentRunStatus.Running] run
 *   before failing cleanly (`RAVEN-R6.md` §2).
 * @property scopeStore Optional live per-agent [ScopeStore] overriding [AgentHost]'s store for
 *   this wake-up (`RAVEN-R7.md` §2).
 * @property phonePool Optional live [PhonePoolState] provider overriding [AgentHost]'s provider
 *   for this wake-up (`RAVEN-R7.md` §2).
 * @property timeZone The person's time zone, usually `ZoneId::systemDefault`. When set, the model
 *   is told when each message was sent, so it knows the date and time; `null` tells it nothing.
 * @property readImage Reads a message's picture for the model, usually
 *   [crow.agent.readImage]; `null` when [model] takes only text.
 */
public data class AgentRuntimeConfig(
    public val model: String,
    public val provider: ModelProvider,
    public val tools: AgentToolRegistry = AgentToolRegistry(),
    public val systemPrompt: String = "",
    public val systemPromptSource: (() -> TrustedText)? = null,
    public val vault: SecretVault = EmptySecretVault,
    public val scope: AgentScope = AgentScope(),
    public val reasoningEffort: String? = null,
    public val maxTokens: Long? = null,
    public val maxTurnsPerRun: Int = 16,
    public val contextExchanges: Int = AgentRunner.DEFAULT_CONTEXT_EXCHANGES,
    public val contextChars: Int = AgentRunner.DEFAULT_CONTEXT_CHARS,
    public val maxResumes: Int = AgentRunner.DEFAULT_MAX_RESUMES,
    public val scopeStore: ScopeStore? = null,
    public val phonePool: (() -> PhonePoolState)? = null,
    public val timeZone: (() -> ZoneId)? = null,
    public val readImage: ((AgentImage) -> ByteArray?)? = null,
)

/**
 * App-supplied factory that creates the [AgentRuntimeConfig] for an agent wake-up (`RAVEN-R6.md`
 * §1).
 *
 * Invoked on the [AgentHost] scope thread immediately before a wake-up runs on the I/O dispatcher
 * so implementations may safely read reactive app settings. Return `null` when the requested agent
 * cannot run right now (for example, it was deleted or has no configured API key); queued inbox
 * events remain durable on disk for a later wake-up.
 */
public fun interface AgentRuntimeFactory {
    /** Returns the runtime configuration for [agentId], or `null` to skip this wake-up. */
    public fun create(agentId: String): AgentRuntimeConfig?
}

/** Live execution state of one tool call inside [AgentLiveState.toolCalls]. */
public enum class AgentToolCallStatus {
    /** Tool call was requested by the model and has not produced a result yet. */
    Running,

    /** Tool call completed without error. */
    Done,

    /** Tool call failed, was denied, or was cut off when the run stopped or failed. */
    Failed,
}

/**
 * Snapshot of one tool call within the current or most recently settled run in [AgentLiveState].
 *
 * @property callId Model-assigned tool call identifier.
 * @property toolName Registered tool name requested by the model.
 * @property argumentsJson Redacted JSON arguments recorded in the durable log.
 * @property status Current execution status of this tool call.
 */
public data class AgentToolCallState(
    public val callId: String,
    public val toolName: String,
    public val argumentsJson: String,
    public val status: AgentToolCallStatus,
)

/**
 * Reactive snapshot of an agent's live or most recently settled run, exposed via
 * [AgentHost.observe] (`RAVEN-R6.md` §1).
 *
 * Updated exclusively on the host's scope thread as durable events and stream deltas arrive from
 * the I/O dispatcher.
 *
 * @property agentId Stable identifier of the agent.
 * @property status Current lifecycle status of the active or most recent run.
 * @property runId Identifier of the active or most recent run, or `null` if none has started.
 * @property streamingText Text deltas streamed so far for the current run (or final text on
 *   completion).
 * @property streamingReasoning Reasoning deltas streamed so far for the current run.
 * @property toolCalls Ordered tool calls observed during this run.
 * @property pendingApproval Pending deferred approval when [status] is
 *   [AgentRunStatus.WaitingForApproval], else `null`.
 * @property lastError Failure message when [status] is [AgentRunStatus.Failed], else `null`.
 * @property lastErrorKind Provider error kind when [status] is [AgentRunStatus.Failed], else
 *   `null`.
 * @property resuming `true` while a recovered run is resuming before new stream deltas arrive
 *   (`RAVEN-R6.md` §2).
 */
public data class AgentLiveState(
    public val agentId: String,
    public val status: AgentRunStatus,
    public val runId: String? = null,
    public val streamingText: String = "",
    public val streamingReasoning: String = "",
    public val toolCalls: List<AgentToolCallState> = emptyList(),
    public val pendingApproval: PendingApproval? = null,
    public val lastError: String? = null,
    public val lastErrorKind: ModelErrorKind? = null,
    public val resuming: Boolean = false,
)

/** Why a background (non-interactive) agent wake-up was deferred or paused (`RAVEN-R6.md` §3). */
public enum class AgentDeferReason {
    /** Device reached [ThermalStatus.Severe]; wake-up deferred via `Work` (15 minutes). */
    ThermalSevere,

    /**
     * Device reached [ThermalStatus.Critical], [ThermalStatus.Emergency], or
     * [ThermalStatus.Shutdown]; background loops are paused until thermal status cools down.
     */
    ThermalCritical,
}

/**
 * Ordered lifecycle and streaming event delivered to [AgentHost.onRunEvent] subscribers on the
 * host's scope thread (`RAVEN-R6.md` §1).
 */
public sealed interface AgentHostEvent {
    /**
     * Emitted when a wake-up opens a new run (`resumed = false`) or resumes an interrupted /
     * approval-paused run (`resumed = true`).
     */
    public data class RunStarted(
        public val runId: String,
        public val resumed: Boolean,
    ) : AgentHostEvent

    /** Live token, reasoning, or turn-completion event streamed from the [ModelProvider]. */
    public data class Stream(
        public val runId: String?,
        public val event: ModelStreamEvent,
    ) : AgentHostEvent

    /** Durable [AgentEvent] just appended to the agent's `events.wal`. */
    public data class Logged(
        public val event: AgentEvent,
    ) : AgentHostEvent

    /**
     * Emitted when a run reaches a terminal or paused state ([AgentRunStatus.Completed],
     * [AgentRunStatus.WaitingForApproval], [AgentRunStatus.Stopped], or [AgentRunStatus.Failed]).
     */
    public data class RunSettled(
        public val result: AgentRunResult,
    ) : AgentHostEvent

    /** Emitted when a non-interactive wake-up is deferred or paused by thermal policy. */
    public data class WakeDeferred(
        public val reason: AgentDeferReason,
    ) : AgentHostEvent

    /**
     * Emitted when an unexpected I/O or log-open failure occurs outside [AgentRunner] (for example,
     * a corrupt WAL or unreadable agent directory).
     */
    public data class Error(
        public val error: Throwable,
    ) : AgentHostEvent
}

/**
 * One durable activity record returned by [AgentHost.readActivity] (`RAVEN-R7.md` §3).
 *
 * Wraps an activity [AgentEvent] (`ToolCallRequested`, `ApprovalRequested`, `ApprovalResolved`,
 * `ToolResult`, `CapabilityGranted`, or `PrivacyReceiptRecorded`) from [agentId]'s `events.wal`
 * alongside its monotonic WAL [seq].
 */
public data class AgentActivityEntry(
    public val agentId: String,
    public val seq: Long,
    public val event: AgentEvent,
)
