package crow.agent.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.style.Interaction
import crow.style.Style
import crow.style.contentColor
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.LiveRegion
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.Unspecified
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.semantics

/**
 * Participant role of a message in an agent conversation.
 *
 * Used by [MessageBase] and design-system layers to align bubbles, omit avatars on assistant
 * turns, and announce speaker roles to assistive technologies.
 */
public enum class MessageRole {
    /** Message authored by the person. */
    User,

    /** Reply authored by the AI assistant or agent. */
    Assistant,

    /** System, timer, or harness status note in the conversation timeline. */
    System,
}

/** Spoken TalkBack label identifying the speaker [MessageRole]. */
public fun MessageRole.defaultAccessibilityLabel(): String =
    when (this) {
        MessageRole.User -> "User message"
        MessageRole.Assistant -> "Assistant message"
        MessageRole.System -> "System message"
    }

/**
 * Delivery and execution lifecycle of a message (`RAVEN.md` §6).
 *
 * Reflects the durable inbox/run model: outgoing messages work offline ([Sent]), wait when the
 * network is unavailable ([WaitingForNetwork]), show when the model has actually read them
 * ([Seen]), indicate active generation ([Working]), or report terminal interruption ([Failed],
 * [Stopped]).
 */
public enum class MessageStatus {
    /** Optimistically queued before local persistence completes. */
    Sending,

    /** Persisted in the agent's local inbox (single check `✓`, works offline). */
    Sent,

    /** Persisted locally and waiting for connectivity (`🕓`). */
    WaitingForNetwork,

    /** Absorbed into the model's context window (double check `✓✓`). */
    Seen,

    /** Model or agent run is actively producing this reply (`…`). */
    Working,

    /** Delivery or generation failed; recovery actions (such as retry) may be offered. */
    Failed,

    /** Generation was interrupted by the user or an unexpected process kill. */
    Stopped,
}

/**
 * Default spoken label describing [this] status for TalkBack and semantic queries.
 *
 * When [detail] is non-blank, appends it after a colon (for example `"Working: Generating image"`).
 */
public fun MessageStatus.defaultAccessibilityLabel(detail: String? = null): String {
    val base =
        when (this) {
            MessageStatus.Sending -> "Sending"
            MessageStatus.Sent -> "Sent"
            MessageStatus.WaitingForNetwork -> "Waiting for network"
            MessageStatus.Seen -> "Seen"
            MessageStatus.Working -> "Working"
            MessageStatus.Failed -> "Failed"
            MessageStatus.Stopped -> "Stopped"
        }
    return if (!detail.isNullOrBlank()) "$base: $detail" else base
}

/**
 * Unstyled message delivery/execution status indicator (`RAVEN.md` §6).
 *
 * Exposes live TalkBack semantics (`stateDescription`, polite [LiveRegion] updates, and a custom
 * `"Retry"` action whenever [status] is [MessageStatus.Failed] and [onRetry] is provided) while
 * delegating visual presentation (checkmarks, clock, spinner, error glyph, inline retry button) to
 * [content].
 *
 * @param status Live [MessageStatus] of the message.
 * @param modifier Outer layout modifier (`@Once`).
 * @param detail Optional live status detail (for example `"Generating image"` while [MessageStatus.Working]).
 * @param onRetry Optional retry callback advertised as a TalkBack action when [status] is [MessageStatus.Failed] (`@Once`).
 * @param content Unstyled or design-system visual slot receiving the live [status] and [detail].
 */
@Ui
public fun MessageStatusBadgeBase(
    status: MessageStatus,
    @Once modifier: Modifier = Modifier,
    detail: String? = null,
    @Once onRetry: (() -> Unit)? = null,
    content: @Ui (status: MessageStatus, detail: String?) -> Unit,
) {
    val semanticsModifier =
        Modifier.semantics(mergeDescendants = false) {
            liveRegion = LiveRegion.Polite
            stateDescription { status.defaultAccessibilityLabel(detail) }
            if (onRetry != null) {
                action("Retry", available = { status == MessageStatus.Failed }) {
                    onRetry()
                    true
                }
            }
        }
    Box(modifier.then(semanticsModifier)) { content(status, detail) }
}

/**
 * Unstyled message container for user, assistant, and system turns (modeled after shadcn AI
 * Elements `Message`).
 *
 * Provides role-based horizontal alignment ([Alignment.End] for [MessageRole.User],
 * [Alignment.Start] for [MessageRole.Assistant] and [MessageRole.System]), live [status]
 * accessibility metadata, and clean slots for [header] (e.g. trace rows above assistant content),
 * main [content], [statusSlot] (timestamp / delivery badge), and [actions] (copy, retry, edit).
 *
 * Interactive children inside [header], [content], [statusSlot], and [actions] keep their own
 * focusable accessibility nodes rather than being merged into a single container node.
 *
 * @param role Speaker role of this message (`@Once`).
 * @param status Live [MessageStatus] of this message.
 * @param modifier Outer container modifier (`@Once`).
 * @param style Optional [Style] applied to the outer container (`@Once`).
 * @param interaction Interaction state shared with [style] (`@Once`).
 * @param spacing Vertical spacing between populated slots (`@Once`).
 * @param horizontalAlignment Horizontal alignment for child slots (`@Once`); defaults to
 *   [Alignment.End] for [MessageRole.User] and [Alignment.Start] otherwise.
 * @param header Optional slot rendered above [content] (for example assistant trace rows; `@Once`).
 * @param statusSlot Optional slot rendered below [content] for timestamps or [MessageStatusBadgeBase] (`@Once`).
 * @param actions Optional action bar slot rendered at the bottom of the message (`@Once`).
 * @param content Main message body (text, streaming markdown, media, or error notices).
 */
@Ui
public fun MessageBase(
    @Once role: MessageRole,
    status: MessageStatus = MessageStatus.Sent,
    @Once modifier: Modifier = Modifier,
    @Once style: Style = Style.None,
    @Once interaction: Interaction = Interaction(),
    @Once spacing: Dp = 4.dp,
    @Once horizontalAlignment: Alignment.Horizontal =
        if (role == MessageRole.User) Alignment.End else Alignment.Start,
    @Once header: (@Ui () -> Unit)? = null,
    @Once statusSlot: (@Ui (status: MessageStatus) -> Unit)? = null,
    @Once actions: (@Ui () -> Unit)? = null,
    content: @Ui () -> Unit,
) {
    val styleContentColor = style.contentColor(interaction)
    val parentContentColor = LocalContentColor.current
    val contentColor =
        if (parentContentColor == null) {
            styleContentColor
        } else {
            derived {
                val c = styleContentColor.value
                if (c != Unspecified) c else parentContentColor.value
            }
        }

    LocalContentColor(contentColor) {
        Column(
            modifier =
                modifier
                    .fillMaxWidth()
                    .style(style, interaction)
                    .semantics {
                        contentDescription = role.defaultAccessibilityLabel()
                        stateDescription {
                            when (status) {
                                MessageStatus.Working,
                                MessageStatus.WaitingForNetwork,
                                MessageStatus.Failed,
                                MessageStatus.Stopped -> status.defaultAccessibilityLabel()
                                else -> null
                            }
                        }
                    },
            horizontalAlignment = horizontalAlignment,
            verticalArrangement = Arrangement.spacedBy(spacing),
        ) {
            if (header != null) {
                header()
            }
            content()
            if (statusSlot != null) {
                statusSlot(status)
            }
            if (actions != null) {
                actions()
            }
        }
    }
}
