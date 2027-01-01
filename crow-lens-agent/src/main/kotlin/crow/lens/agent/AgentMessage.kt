package crow.lens.agent

import crow.agent.ui.MessageBase
import crow.agent.ui.MessageRole
import crow.agent.ui.MessageStatus
import crow.lens.Lens
import crow.lens.LensRadius
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.style.Interaction
import crow.style.Style
import crow.style.style
import crow.symbols.Symbols
import crow.symbols.rounded.Check
import crow.symbols.rounded.ContentCopy
import crow.symbols.rounded.Edit
import crow.symbols.rounded.Refresh
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.Row
import crow.ui.Symbol
import crow.ui.UiThread
import crow.ui.background
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.layoutDirection
import crow.ui.minimumTouchTarget
import crow.ui.offset
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size

private const val COPY_FEEDBACK_MS = 2_000L
private val UserBubbleShape = ContinuousCornerShape(LensRadius.md)
private val SystemNoteShape = ContinuousCornerShape(LensRadius.sm)
private const val USER_BUBBLE_MAX_WIDTH_FRACTION = 0.85f

private val GhostActionButtonStyle: Style = style {
    shape(CircleShape)
    contentColor { Lens.colors.mutedForeground }
    pressed { background { Lens.colors.tertiaryFill } }
    disabled { alpha(0.38f) }
}

/**
 * Lens-styled conversation message built on core's [MessageBase] (`CHAT-V1.md` §3).
 *
 * - **[MessageRole.User]:** right-aligned muted Zinc bubble capped at 85% of the available width.
 *   When [showUserActionsOnTap] is `true` and at least one action is visible ([onCopy] with
 *   [showCopy], [onEdit], or [actions]), tapping the bubble reveals or hides the action row
 *   underneath and exposes TalkBack expanded/collapse state. When no actions are available, the
 *   bubble is non-clickable.
 * - **[MessageRole.Assistant]:** full-width, no bubble and no avatar. Renders [traces] above
 *   [content], optional [statusSlot], and a ghost action footer ([onCopy] with 2 s check
 *   confirmation, [onRetry], and optional extra [actions]) whenever [showFooter] is `true` and at
 *   least one footer action is visible.
 * - **[MessageRole.System]:** centered subtle muted note.
 *
 * @param role Speaker role (`@Once`).
 * @param status Live [MessageStatus] passed to [MessageBase] and [statusSlot].
 * @param modifier Outer layout modifier (`@Once`).
 * @param showFooter Live flag controlling visibility of the assistant footer row (defaults to
 *   `true`).
 * @param showCopy Live flag controlling visibility of [CopyActionButton] when [onCopy] is set.
 * @param showRetry Live flag controlling visibility of [RetryActionButton] when [onRetry] is set.
 * @param showUserActionsOnTap When `true`, tapping a user bubble toggles its action row; when
 *   `false`, user actions remain visible (`@Once`).
 * @param canRetry Live enablement flag for [onRetry].
 * @param onCopy Optional copy handler; renders [CopyActionButton] when provided (`@Once`).
 * @param onRetry Optional retry handler for assistant turns; renders [RetryActionButton] when
 *   provided (`@Once`).
 * @param onEdit Optional edit handler for user turns; renders [EditActionButton] when provided
 *   (`@Once`).
 * @param traces Optional slot rendered above assistant [content] for [ReasoningBlock],
 *   [ToolCallRow], [TraceRow], or [TaskCard] items (`@Once`).
 * @param attachments Optional slot rendered above a user turn's bubble, outside it, for the
 *   pictures or files sent with the message (`@Once`).
 * @param showUserBubble Live flag for a user turn's bubble: `false` leaves only [attachments], for
 *   a picture sent without a word.
 * @param statusSlot Optional status/timestamp slot rendered below [content] (`@Once`).
 * @param actions Optional additional actions placed in the message footer (`@Once`).
 * @param content Main message body (plain [crow.ui.Text], media, or R4 streaming markdown).
 */
@Ui
public fun AgentMessage(
    @Once role: MessageRole,
    status: MessageStatus = MessageStatus.Sent,
    @Once modifier: Modifier = Modifier,
    showFooter: Boolean = true,
    showCopy: Boolean = true,
    showRetry: Boolean = true,
    @Once showUserActionsOnTap: Boolean = true,
    canRetry: Boolean = true,
    @Once onCopy: (() -> Unit)? = null,
    @Once onRetry: (() -> Unit)? = null,
    @Once onEdit: (() -> Unit)? = null,
    @Once traces: (@Ui () -> Unit)? = null,
    @Once statusSlot: (@Ui (status: MessageStatus) -> Unit)? = null,
    @Once actions: (@Ui () -> Unit)? = null,
    @Once attachments: (@Ui () -> Unit)? = null,
    showUserBubble: Boolean = true,
    content: @Ui () -> Unit,
) {
    when (role) {
        MessageRole.User -> {
            val hasUserActions = onCopy != null || onEdit != null || actions != null
            val hasVisibleUserActions by {
                onEdit != null || (onCopy != null && showCopy) || actions != null
            }
            val actionsVisible = signal(!showUserActionsOnTap)
            MessageBase(
                role = MessageRole.User,
                status = status,
                modifier = modifier.padding(bottom = 12.dp),
                spacing = 4.dp,
                header =
                    if (attachments != null) {
                        {
                            Box(
                                modifier = Modifier.fillMaxWidth(USER_BUBBLE_MAX_WIDTH_FRACTION),
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                attachments()
                            }
                        }
                    } else {
                        null
                    },
                statusSlot = statusSlot,
                actions =
                    if (hasUserActions) {
                        {
                            if (actionsVisible.value && hasVisibleUserActions) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (onEdit != null) {
                                        EditActionButton(onClick = onEdit)
                                    }
                                    if (onCopy != null && showCopy) {
                                        CopyActionButton(onCopy = onCopy)
                                    }
                                    if (actions != null) {
                                        actions()
                                    }
                                }
                            }
                        }
                    } else {
                        null
                    },
            ) {
                if (showUserBubble) {
                    Box(
                        modifier = Modifier.fillMaxWidth(USER_BUBBLE_MAX_WIDTH_FRACTION),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        if (showUserActionsOnTap && hasVisibleUserActions) {
                            Box(
                                modifier =
                                    Modifier.background(
                                            Lens.colors.secondaryBackground,
                                            UserBubbleShape,
                                        )
                                        .clickable { actionsVisible.value = !actionsVisible.peek() }
                                        .semantics {
                                            expanded { actionsVisible.value }
                                            expand(
                                                label = "Show message actions",
                                                available = { !actionsVisible.value },
                                            ) {
                                                actionsVisible.value = true
                                                true
                                            }
                                            collapse(
                                                label = "Hide message actions",
                                                available = { actionsVisible.value },
                                            ) {
                                                actionsVisible.value = false
                                                true
                                            }
                                        }
                                        .padding(horizontal = 14.dp, vertical = 10.dp)
                            ) {
                                content()
                            }
                        } else {
                            Box(
                                modifier =
                                    Modifier.background(
                                            Lens.colors.secondaryBackground,
                                            UserBubbleShape,
                                        )
                                        .padding(horizontal = 14.dp, vertical = 10.dp)
                            ) {
                                content()
                            }
                        }
                    }
                }
            }
        }
        MessageRole.Assistant -> {
            val hasFooterActions = onCopy != null || onRetry != null || actions != null
            val hasVisibleFooterActions by {
                (onCopy != null && showCopy) || (onRetry != null && showRetry) || actions != null
            }
            MessageBase(
                role = MessageRole.Assistant,
                status = status,
                modifier = modifier.padding(bottom = 16.dp),
                spacing = 6.dp,
                header =
                    if (traces != null) {
                        {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                traces()
                            }
                        }
                    } else {
                        null
                    },
                statusSlot = statusSlot,
                actions =
                    if (hasFooterActions) {
                        {
                            if (showFooter && hasVisibleFooterActions) {
                                Row(
                                    modifier = flushIconsWithText(),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (onCopy != null && showCopy) {
                                        CopyActionButton(onCopy = onCopy)
                                    }
                                    if (onRetry != null && showRetry) {
                                        RetryActionButton(enabled = canRetry, onClick = onRetry)
                                    }
                                    if (actions != null) {
                                        actions()
                                    }
                                }
                            }
                        }
                    } else {
                        null
                    },
                content = content,
            )
        }
        MessageRole.System -> {
            MessageBase(
                role = MessageRole.System,
                status = status,
                modifier = modifier.padding(vertical = 8.dp),
                spacing = 4.dp,
                horizontalAlignment = Alignment.CenterHorizontally,
                statusSlot = statusSlot,
                actions = actions,
            ) {
                Box(
                    modifier =
                        Modifier.background(Lens.colors.tertiaryFill, SystemNoteShape)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    content()
                }
            }
        }
    }
}

/**
 * Moves a reply's action row toward the reading start by the empty part of its first button, so the
 * icon, not its press surface, lines up with the text above.
 */
@Ui
private fun flushIconsWithText(): Modifier {
    val inset = (ACTION_BUTTON_DP - ACTION_ICON_DP) / 2f * displayDensity()
    val direction = layoutDirection()
    return Modifier.offset {
        Offset(if (direction.value == LayoutDirection.Rtl) inset else -inset, 0f)
    }
}

private const val ACTION_BUTTON_DP = 32f
private const val ACTION_ICON_DP = 18f

/**
 * Compact 32 dp ghost icon button with a 48 dp minimum touch target and TalkBack accessibility
 * label (`CHAT-V1.md` §3).
 *
 * Built directly on core's [ButtonBase] using Lens's restrained ghost press surface (which supplies
 * `Lens.colors.mutedForeground` via [crow.ui.LocalContentColor]).
 */
@Ui
public fun AgentActionButton(
    symbol: Symbol,
    label: String,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
) {
    ButtonBase(
        onClick = onClick,
        modifier =
            modifier.size(ACTION_BUTTON_DP.dp).minimumTouchTarget().contentDescription(label),
        style = GhostActionButtonStyle,
        enabled = enabled,
        interaction = interaction,
    ) {
        Icon(
            symbol = symbol,
            size = ACTION_ICON_DP.dp,
            contentDescription = null,
        )
    }
}

/**
 * Ghost copy icon button that invokes [onCopy] and transitions to a checkmark (`"Copied"`) for 2
 * seconds (`CHAT-V1.md` §3). Any pending reset timer is cancelled cleanly on unmount.
 */
@Ui
public fun CopyActionButton(
    @Once onCopy: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val copied = signal(false)
    var cancelReset: (() -> Unit)? = null
    onCleanup {
        cancelReset?.invoke()
        cancelReset = null
    }
    val symbol by { if (copied.value) Symbols.Rounded.Check else Symbols.Rounded.ContentCopy }
    val label by { if (copied.value) "Copied" else "Copy" }
    AgentActionButton(
        symbol = symbol,
        label = label,
        onClick = {
            onCopy()
            copied.value = true
            cancelReset?.invoke()
            cancelReset = UiThread.postDelayed(COPY_FEEDBACK_MS) { copied.value = false }
        },
        modifier = modifier,
        enabled = enabled,
    )
}

/** Ghost retry icon button for assistant message footers (`CHAT-V1.md` §3). */
@Ui
public fun RetryActionButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    AgentActionButton(
        symbol = Symbols.Rounded.Refresh,
        label = "Retry",
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
    )
}

/** Ghost edit icon button for user message actions (`CHAT-V1.md` §3). */
@Ui
public fun EditActionButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    AgentActionButton(
        symbol = Symbols.Rounded.Edit,
        label = "Edit",
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
    )
}
