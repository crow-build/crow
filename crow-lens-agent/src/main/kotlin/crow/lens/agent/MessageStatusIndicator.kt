package crow.lens.agent

import crow.agent.ui.MessageStatus
import crow.agent.ui.MessageStatusBadgeBase
import crow.lens.ActivityIndicator
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.runtime.Once
import crow.runtime.Ui
import crow.symbols.Symbols
import crow.symbols.rounded.Check
import crow.symbols.rounded.DoneAll
import crow.symbols.rounded.Error
import crow.symbols.rounded.Refresh
import crow.symbols.rounded.Schedule
import crow.symbols.rounded.Stop
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.dp
import crow.ui.shimmer

/**
 * Lens-styled message delivery and execution status badge built on core's [MessageStatusBadgeBase]
 * (`RAVEN.md` §6):
 * - [MessageStatus.Sending]: clock icon + `"Sending"`
 * - [MessageStatus.Sent]: single check (`✓`, persisted in inbox, works offline)
 * - [MessageStatus.WaitingForNetwork]: amber clock + `"Waiting for network"`
 * - [MessageStatus.Seen]: accent double check (`✓✓`, read by the model)
 * - [MessageStatus.Working]: compact [ActivityIndicator] + shimmering status text
 * - [MessageStatus.Failed]: destructive error icon + `"Failed"` + optional inline `"Retry"` button
 * - [MessageStatus.Stopped]: stop glyph + `"Stopped"`
 *
 * @param status Live [MessageStatus].
 * @param modifier Outer layout modifier (`@Once`).
 * @param detail Optional live status detail (for example what the agent is currently working on).
 * @param showTextForDelivery When `true`, also displays `"Sent"` / `"Seen"` labels next to their
 *   checkmark glyphs; defaults to compact icon-only delivery marks (`@Once`).
 * @param onRetry Optional retry callback shown as an inline button when [status] is
 *   [MessageStatus.Failed] (`@Once`).
 */
@Ui
public fun MessageStatusIndicator(
    status: MessageStatus,
    @Once modifier: Modifier = Modifier,
    detail: String? = null,
    @Once showTextForDelivery: Boolean = false,
    @Once onRetry: (() -> Unit)? = null,
) {
    MessageStatusBadgeBase(
        status = status,
        modifier = modifier,
        detail = detail,
        onRetry = onRetry,
    ) { currentStatus, currentDetail ->
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (currentStatus) {
                MessageStatus.Sending -> {
                    Icon(
                        symbol = Symbols.Rounded.Schedule,
                        size = 14.dp,
                        tint = Lens.colors.mutedForeground,
                        contentDescription = null,
                    )
                    Text(
                        text = currentDetail ?: "Sending",
                        style = Lens.typography.caption1,
                        color = Lens.colors.mutedForeground,
                    )
                }
                MessageStatus.Sent -> {
                    Icon(
                        symbol = Symbols.Rounded.Check,
                        size = 14.dp,
                        tint = Lens.colors.mutedForeground,
                        contentDescription = null,
                    )
                    if (showTextForDelivery || !currentDetail.isNullOrEmpty()) {
                        Text(
                            text = currentDetail ?: "Sent",
                            style = Lens.typography.caption1,
                            color = Lens.colors.mutedForeground,
                        )
                    }
                }
                MessageStatus.WaitingForNetwork -> {
                    Icon(
                        symbol = Symbols.Rounded.Schedule,
                        size = 14.dp,
                        tint = Lens.colors.orange,
                        contentDescription = null,
                    )
                    Text(
                        text = currentDetail ?: "Waiting for network",
                        style = Lens.typography.caption1,
                        color = Lens.colors.orange,
                    )
                }
                MessageStatus.Seen -> {
                    Icon(
                        symbol = Symbols.Rounded.DoneAll,
                        size = 14.dp,
                        tint = Lens.colors.accent,
                        contentDescription = null,
                    )
                    if (showTextForDelivery || !currentDetail.isNullOrEmpty()) {
                        Text(
                            text = currentDetail ?: "Seen",
                            style = Lens.typography.caption1,
                            color = Lens.colors.accent,
                        )
                    }
                }
                MessageStatus.Working -> {
                    ActivityIndicator(size = 12.dp, color = Lens.colors.mutedForeground)
                    Text(
                        text = currentDetail ?: "Working",
                        style = Lens.typography.caption1.copy(fontWeight = FontWeight.Medium),
                        color = Lens.colors.mutedForeground,
                        modifier = Modifier.shimmer(enabled = true),
                    )
                }
                MessageStatus.Failed -> {
                    Icon(
                        symbol = Symbols.Rounded.Error,
                        size = 14.dp,
                        tint = Lens.colors.destructive,
                        contentDescription = null,
                    )
                    Text(
                        text = currentDetail ?: "Failed",
                        style = Lens.typography.caption1.copy(fontWeight = FontWeight.Medium),
                        color = Lens.colors.destructive,
                    )
                    if (onRetry != null) {
                        Button(
                            onClick = onRetry,
                            variant = ButtonVariant.Ghost,
                            size = ButtonSize.Sm,
                        ) {
                            Icon(
                                symbol = Symbols.Rounded.Refresh,
                                size = 14.dp,
                                contentDescription = null,
                            )
                            Text("Retry")
                        }
                    }
                }
                MessageStatus.Stopped -> {
                    Icon(
                        symbol = Symbols.Rounded.Stop,
                        size = 14.dp,
                        tint = Lens.colors.mutedForeground,
                        contentDescription = null,
                    )
                    Text(
                        text = currentDetail ?: "Stopped",
                        style = Lens.typography.caption1,
                        color = Lens.colors.mutedForeground,
                    )
                }
            }
        }
    }
}
