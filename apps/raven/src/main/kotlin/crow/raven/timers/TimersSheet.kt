package crow.raven.timers

import crow.agent.AgentTimer
import crow.agent.TimerStatus
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Empty
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.Sheet
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.untrack
import crow.symbols.Symbols
import crow.symbols.rounded.Close
import crow.symbols.rounded.Schedule
import crow.system.SpecialAccess
import crow.system.alarms
import crow.system.permissions
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SheetState
import crow.ui.Text
import crow.ui.background
import crow.ui.border
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.weight
import java.time.ZoneId

/**
 * Bottom sheet listing a raven's upcoming and paused timers (`RAVEN-R6.md` §4): label, next time
 * in the person's local time zone, repeat interval, exact vs. flexible mode, auto-paused failure
 * state, and a one-tap Cancel action per timer, plus an empty state when none are scheduled.
 */
@Ui
internal fun TimersSheet(
    ravenName: String,
    @Once timers: Read<List<AgentTimer>>,
    @Once state: SheetState,
    @Once onCancel: (timerId: String) -> Unit,
    @Once onDismiss: () -> Unit,
    @Once zone: () -> ZoneId = { ZoneId.systemDefault() },
    @Once clock: () -> Long = System::currentTimeMillis,
) {
    Sheet(state = state, onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 6.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Timers",
                        style = Lens.typography.title3,
                        color = Lens.colors.foreground,
                    )
                    Text(
                        text =
                            if (timers.value.isEmpty()) ravenName
                            else "$ravenName · ${TimerFormatting.countSummary(timers.value)}",
                        style = Lens.typography.footnote,
                        color = Lens.colors.mutedForeground,
                    )
                }
                // Icon-only button: circle (shape rule).
                Button(
                    onClick = onDismiss,
                    variant = ButtonVariant.Ghost,
                    size = ButtonSize.IconSm,
                    modifier = Modifier.contentDescription("Close"),
                ) {
                    Icon(symbol = Symbols.Rounded.Close, size = 18.dp, contentDescription = null)
                }
            }

            Box(Modifier.fillMaxWidth().height(0.5f.dp).background(Lens.colors.separator))

            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (timers.value.isEmpty()) {
                    Box(
                        Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Empty(
                            icon = Symbols.Rounded.Schedule,
                            title = "No upcoming timers",
                            description =
                                "Ask $ravenName to remind you or check in on a schedule, and timers will show up here.",
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        items(timers.value, key = { it.id }) { timer ->
                            TimerRowCard(
                                timer = timer,
                                nowMillis = clock(),
                                zone = zone(),
                                onCancel = { onCancel(timer.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Ui
private fun TimerRowCard(
    timer: AgentTimer,
    nowMillis: Long,
    @Once zone: ZoneId,
    @Once onCancel: () -> Unit,
) {
    val shape = RoundedCornerShape(LensRadius.lg)
    Box(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .background(Lens.colors.card, shape)
                .border(1.dp, Lens.colors.border, shape)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = timer.label,
                        style = Lens.typography.headline,
                        color = Lens.colors.foreground,
                    )
                    if (timer.status == TimerStatus.Paused) {
                        Badge(text = "Paused", variant = BadgeVariant.Destructive)
                    }
                }
                if (timer.status == TimerStatus.Active) {
                    Text(
                        text = "Next: ${TimerFormatting.formatNextTime(timer.schedule.nextAtMillis, nowMillis, zone)}",
                        style = Lens.typography.subheadline,
                        color = Lens.colors.foreground,
                    )
                }
                Text(
                    text = TimerFormatting.formatDetailsLine(timer),
                    style = Lens.typography.footnote,
                    color = Lens.colors.mutedForeground,
                )
                val pauseNotice by { TimerFormatting.formatPauseNotice(timer) }
                if (pauseNotice != null) {
                    Text(
                        text = pauseNotice.orEmpty(),
                        style = Lens.typography.footnote,
                        color = Lens.colors.destructive,
                    )
                }
            }
            // Text button: rounded corners via ButtonSize.Sm, never pill/semicircle ends.
            Button(
                onClick = onCancel,
                variant = ButtonVariant.Outline,
                size = ButtonSize.Sm,
                modifier = Modifier.contentDescription("Cancel ${untrack { timer.label }}"),
            ) {
                Text("Cancel")
            }
        }
    }
}

/**
 * Settings row shown only when the OS requires user permission for exact alarms (`RAVEN-R6.md` §4).
 * Tapping opens the system Exact Alarms setting (`SpecialAccess.ExactAlarms`).
 */
@Ui
internal fun ExactAlarmsSettingsGroup() {
    val process = LocalProcessHost.current ?: return
    if (!process.alarms.exactAllowed.value) {
        ListGroup(
            header = "TIMERS",
            footer = "Allow exact alarms so wall-clock timers fire on time instead of waiting for the system.",
        ) {
            ListRow(
                title = "Exact alarms",
                subtitle = "Exact timers fall back to inexact without it",
                divider = false,
                onClick = { process.permissions.openSettings(SpecialAccess.ExactAlarms) },
            )
        }
    }
}
