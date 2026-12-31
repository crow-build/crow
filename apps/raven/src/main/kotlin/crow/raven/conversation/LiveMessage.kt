package crow.raven.conversation

import crow.agent.AlwaysAskCategory
import crow.agent.ApprovalKind
import crow.agent.Capability
import crow.agent.GrantDuration
import crow.raven.data.ChatErrorKind
import crow.raven.data.ChatMessage
import crow.raven.data.MediaItem
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.data.ReplyStep
import crow.signals.Signal
import crow.signals.signal

/**
 * One message of the open conversation, one signal per field: streaming deltas change only [text]
 * or [thinking], so other messages and the list structure never update while tokens arrive.
 */
public class LiveMessage(
    public val id: String,
    public val conversationId: String,
    public val role: MessageRole,
    public val createdAtMs: Long,
    initialText: String = "",
    initialThinking: String = "",
    initialStatus: MessageStatus = MessageStatus.Complete,
    initialErrorMessage: String? = null,
    initialErrorKind: ChatErrorKind? = null,
    initialImagePrompt: String? = null,
    initialSteps: List<ReplyStep> = emptyList(),
    initialRunId: String? = null,
    initialResuming: Boolean = false,
    initialFreshAfter: Boolean = false,
    initialTimerLabel: String? = null,
    initialSenderLabel: String? = null,
    initialTainted: Boolean = false,
    initialTaintSources: List<String> = emptyList(),
    /** Pictures the person sent with this message ([ChatMessage.photos]). */
    public val photos: List<String> = emptyList(),
) {
    public val text: Signal<String> = signal(initialText)
    public val thinking: Signal<String> = signal(initialThinking)
    /** Measured thinking duration in whole seconds once answering starts, or `null` if unmeasured. */
    public val thinkingDurationSeconds: Signal<Int?> = signal(null)
    public val status: Signal<MessageStatus> = signal(initialStatus)
    public val errorMessage: Signal<String?> = signal(initialErrorMessage)
    public val errorKind: Signal<ChatErrorKind?> = signal(initialErrorKind)

    /** When the model answered with an image (its `generate_image` tool): the prompt it wrote. */
    public val imagePrompt: Signal<String?> = signal(initialImagePrompt)

    /** The image, once made. */
    public val image: Signal<MediaItem?> = signal(null)

    /**
     * While an image waits in fal's queue: its place (0 = next), or `null` once it's generating.
     */
    public val imageQueuePosition: Signal<Int?> = signal(null)

    /** What the raven did while replying ([ReplyStep]). */
    public val steps: Signal<List<ReplyStep>> = signal(initialSteps)

    /** Durable agent run identifier linking this bubble to its `crow-agent` run, if any. */
    public val runId: Signal<String?> = signal(initialRunId)
    /** The person started fresh right after this message ([ChatMessage.freshAfter]). */
    public val freshAfter: Signal<Boolean> = signal(initialFreshAfter)

    /** Label of the timer that woke this reply, or `null` for normal replies (`RAVEN-R6.md` §4). */
    public val timerLabel: Signal<String?> = signal(initialTimerLabel)

    /** Display name of the raven that woke this reply, or `null` for normal replies (`RAVEN-R8.md` §7). */
    public val senderLabel: Signal<String?> = signal(initialSenderLabel)

    /** The reply was written after reading outside content ([ChatMessage.tainted]). */
    public val tainted: Signal<Boolean> = signal(initialTainted)

    /** Where that content came from ([ChatMessage.taintSources]). */
    public val taintSources: Signal<List<String>> = signal(initialTaintSources)

    /**
     * `true` while a recovered run is resuming after a process kill before new stream deltas arrive
     * (`RAVEN-R6.md` §2).
     */
    public val resuming: Signal<Boolean> = signal(initialResuming)

    /**
     * The approval this reply waits for, or `null`. Rehydrated from `events.wal` on restart when a
     * run paused for approval.
     */
    public val approval: Signal<ReplyApproval?> = signal(null)

    /** Marks this reply failed with [kind] and a [message] the user can act on. */
    internal fun fail(
        kind: ChatErrorKind,
        message: String,
        status: MessageStatus = MessageStatus.Error,
    ) {
        this.status.value = status
        errorKind.value = kind
        errorMessage.value = message
    }

    public fun toSnapshot(): ChatMessage =
        ChatMessage(
            id = id,
            conversationId = conversationId,
            role = role,
            text = text.peek(),
            thinking = thinking.peek(),
            status = status.peek(),
            errorMessage = errorMessage.peek(),
            errorKind = errorKind.peek(),
            createdAtMs = createdAtMs,
            imagePrompt = imagePrompt.peek(),
            steps = steps.peek(),
            runId = runId.peek(),
            freshAfter = freshAfter.peek(),
            timerLabel = timerLabel.peek(),
            senderLabel = senderLabel.peek(),
            tainted = tainted.peek(),
            taintSources = taintSources.peek(),
            photos = photos,
        )

    public companion object {
        public fun fromSnapshot(msg: ChatMessage): LiveMessage =
            LiveMessage(
                id = msg.id,
                conversationId = msg.conversationId,
                role = msg.role,
                createdAtMs = msg.createdAtMs,
                initialText = msg.text,
                initialThinking = msg.thinking,
                initialStatus = msg.status,
                initialErrorMessage = msg.errorMessage,
                initialErrorKind = msg.errorKind,
                initialImagePrompt = msg.imagePrompt,
                initialSteps = msg.steps,
                initialRunId = msg.runId,
                initialFreshAfter = msg.freshAfter,
                initialTimerLabel = msg.timerLabel,
                initialSenderLabel = msg.senderLabel,
                initialTainted = msg.tainted,
                initialTaintSources = msg.taintSources,
                photos = msg.photos,
            )
    }
}

/**
 * A raven asking before it acts: [title] says what ("Save memory/tea.md?"), [summary] shows it (the
 * text it would save), [reason] says why it asks and how to stop it asking, [untrusted] marks a
 * request made after reading something from outside, [canStartFresh] whether starting fresh would
 * stop it asking (it read outside text in this conversation, not in its files), [kind] classifies
 * why the run paused (`RAVEN-R7.md` §2), [grantDurations] lists the duration choices offered
 * (non-empty only for a clean [ApprovalKind.ScopeGrant]), [alwaysAskCategory] names why an
 * always-ask action paused, [requiresBiometrics] marks approvals that only biometrics or the screen
 * lock can confirm (`RAVEN-R7.md` §5), [confirming] is `true` while the system prompt is open, and
 * [feedback] carries any error or unavailable message from the last confirmation attempt.
 */
public data class ReplyApproval(
    public val title: String,
    public val summary: String,
    public val reason: String,
    public val untrusted: Boolean,
    public val canStartFresh: Boolean = false,
    public val kind: ApprovalKind = ApprovalKind.Action,
    public val grantDurations: List<GrantDuration> = emptyList(),
    public val alwaysAskCategory: AlwaysAskCategory? = null,
    public val requiresBiometrics: Boolean = false,
    public val confirming: Boolean = false,
    public val feedback: String? = null,
    public val missingCapabilities: Set<Capability> = emptySet(),
)
