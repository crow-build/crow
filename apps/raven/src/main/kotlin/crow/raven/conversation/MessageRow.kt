package crow.raven.conversation

import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensRadius
import crow.raven.data.ChatErrorKind
import crow.raven.data.MediaItem
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Check
import crow.symbols.rounded.ContentCopy
import crow.symbols.rounded.Error
import crow.symbols.rounded.Refresh
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Symbol
import crow.ui.Text
import crow.ui.UiThread
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.size

@Ui
internal fun MessageRow(
    @Once message: LiveMessage,
    isStreaming: Boolean,
    /** Only the last reply can be retried, and not while one streams (RAVEN.md R1: one log). */
    canRetry: Boolean,
    @Once onRetry: () -> Unit,
    @Once onCopy: () -> Unit,
    @Once onOpenSettings: () -> Unit,
    @Once onOpenImage: (MediaItem) -> Unit,
) {
    if (message.role == MessageRole.User) {
        // Tapping the bubble shows its actions; tapping again hides them.
        val showActions = signal(false)
        val bubbleShape = RoundedCornerShape(18.dp)
        Column(
            Modifier.fillMaxWidth().padding(start = 48.dp, bottom = 12.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                Modifier.background(Lens.colors.secondaryBackground, bubbleShape)
                    .clickable { showActions.value = !showActions.peek() }
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text(
                    text = message.text.value,
                    style = Lens.typography.body,
                    color = Lens.colors.foreground,
                )
            }
            if (showActions.value) {
                CopyAction(onCopy = onCopy)
            }
        }
    } else {
        Column(
            Modifier.fillMaxWidth().padding(end = 20.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Adaptive thinking progress / summary line (slice B replaces it with a trace row).
            // Once
            // the model has chosen to draw, the image row says what's happening instead.
            val thinkingLive by {
                message.status.value == MessageStatus.Streaming &&
                    message.text.value.isEmpty() &&
                    message.imagePrompt.value == null
            }
            if (message.thinking.value.isNotEmpty() || thinkingLive) {
                val thinkingShape = RoundedCornerShape(LensRadius.md)
                Column(
                    Modifier.fillMaxWidth()
                        .background(Lens.colors.secondaryBackground, thinkingShape)
                        .border(1.dp, Lens.colors.border, thinkingShape)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text =
                            if (thinkingLive) {
                                "Thinking…"
                            } else {
                                "Thinking summary"
                            },
                        style = Lens.typography.caption1.copy(fontWeight = FontWeight.SemiBold),
                        color = Lens.colors.mutedForeground,
                    )
                    if (message.thinking.value.isNotEmpty()) {
                        Text(
                            text = message.thinking.value,
                            style = Lens.typography.footnote,
                            color = Lens.colors.mutedForeground,
                        )
                    }
                }
            }

            // Streaming assistant text: binds directly to message.text.value so every token delta
            // updates ONLY this TextNode with zero sibling updates.
            if (message.text.value.isNotEmpty()) {
                Text(
                    text = message.text.value,
                    style = Lens.typography.body,
                    color = Lens.colors.foreground,
                )
            }

            // The model answered with its image tool: the image (or its progress) follows the text.
            if (message.imagePrompt.value != null) ImageReply(message, onOpenImage)

            if (message.status.value == MessageStatus.Stopped) {
                Text(
                    text = "Stopped",
                    style = Lens.typography.caption1,
                    color = Lens.colors.mutedForeground,
                )
            }

            if (
                message.status.value == MessageStatus.Refused ||
                    message.status.value == MessageStatus.Error
            ) {
                InlineMessageNotice(
                    isRefusal = message.status.value == MessageStatus.Refused,
                    message = message.errorMessage.value ?: "Request could not be completed.",
                    showSettingsAction =
                        message.errorKind.value == ChatErrorKind.Auth ||
                            message.errorKind.value == ChatErrorKind.MissingKey,
                    showRetry = canRetry,
                    onRetry = onRetry,
                    onOpenSettings = onOpenSettings,
                )
            }

            // Once the reply is done: copy, and retry when it didn't complete (the conversation is
            // one
            // log, so a complete reply is never regenerated; RAVEN.md R1).
            if (message.status.value != MessageStatus.Streaming) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (message.text.value.isNotEmpty()) CopyAction(onCopy = onCopy)
                    if (canRetry && message.status.value != MessageStatus.Complete) {
                        ActionIcon(
                            Symbols.Rounded.Refresh,
                            "Retry",
                            enabled = !isStreaming,
                            onClick = onRetry,
                        )
                    }
                }
            }
        }
    }
}

/** Copy, which turns into a check for two seconds. */
@Ui
private fun CopyAction(@Once onCopy: () -> Unit) {
    val copied = signal(false)
    var cancelReset: (() -> Unit)? = null
    onCleanup { cancelReset?.invoke() }
    ActionIcon(
        symbol = if (copied.value) Symbols.Rounded.Check else Symbols.Rounded.ContentCopy,
        label = if (copied.value) "Copied" else "Copy",
        enabled = true,
        onClick = {
            onCopy()
            copied.value = true
            cancelReset?.invoke()
            cancelReset = UiThread.postDelayed(COPIED_MS) { copied.value = false }
        },
    )
}

/**
 * A message action: Lens's small ghost icon button with a muted 20 dp glyph (48 dp touch target).
 */
@Ui
private fun ActionIcon(
    symbol: Symbol,
    label: String,
    enabled: Boolean,
    @Once onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = Modifier.contentDescription(label),
        variant = ButtonVariant.Ghost,
        size = ButtonSize.IconSm,
        enabled = enabled,
    ) {
        Icon(
            symbol = symbol,
            size = 20.dp,
            tint = Lens.colors.mutedForeground,
            contentDescription = null,
        )
    }
}

private const val COPIED_MS = 2_000L

@Ui
private fun InlineMessageNotice(
    isRefusal: Boolean,
    message: String,
    showSettingsAction: Boolean,
    showRetry: Boolean,
    @Once onRetry: () -> Unit,
    @Once onOpenSettings: () -> Unit,
) {
    val shape = RoundedCornerShape(LensRadius.md)
    Column(
        Modifier.fillMaxWidth()
            .background(Lens.colors.secondaryBackground, shape)
            .border(1.dp, if (isRefusal) Lens.colors.orange else Lens.colors.destructive, shape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                symbol = Symbols.Rounded.Error,
                size = 18.dp,
                tint = if (isRefusal) Lens.colors.orange else Lens.colors.destructive,
                contentDescription = null,
            )
            Text(
                text = if (isRefusal) "Response declined" else "Could not complete reply",
                style = Lens.typography.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = Lens.colors.foreground,
            )
        }
        Text(
            text = message,
            style = Lens.typography.footnote,
            color = Lens.colors.mutedForeground,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (showRetry) {
                Button(
                    onClick = onRetry,
                    variant = ButtonVariant.Secondary,
                    size = ButtonSize.Sm,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Symbols.Rounded.Refresh, size = 14.dp, contentDescription = null)
                        Text("Retry")
                    }
                }
            }
            if (showSettingsAction) {
                Button(
                    onClick = onOpenSettings,
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Sm,
                ) {
                    Text("Settings")
                }
            }
        }
    }
}
