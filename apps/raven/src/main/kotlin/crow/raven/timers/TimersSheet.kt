package crow.raven.timers

import crow.agent.AgentTimer
import crow.agent.TimerSchedule
import crow.agent.TimerStatus
import crow.agent.ToolArgumentException
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Empty
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.Sheet
import crow.lens.listGroup
import crow.raven.chrome.SheetHeader
import crow.raven.chrome.sheetListPadding
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.currentCoroutineScope
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Close
import crow.symbols.rounded.PauseCircle
import crow.symbols.rounded.Repeat
import crow.symbols.rounded.Schedule
import crow.system.SpecialAccess
import crow.system.alarms
import crow.system.permissions
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.SheetState
import crow.ui.Text
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.weight
import java.time.ZoneId
import kotlinx.coroutines.launch

/**
 * Bottom sheet listing a raven's upcoming and paused timers (`RAVEN-R6.md` §4): each one's name and
 * when it runs, with a button that cancels it. One that paused itself after failing says so, and
 * starts again on a tap.
 */
@Ui
internal fun TimersSheet(
    ravenName: String,
    @Once timers: Read<List<AgentTimer>>,
    @Once state: SheetState,
    @Once onCancel: (timerId: String) -> Unit,
    @Once onResume: suspend (timerId: String) -> Unit,
    @Once onDismiss: () -> Unit,
    @Once zone: () -> ZoneId = { ZoneId.systemDefault() },
    @Once clock: () -> Long = System::currentTimeMillis,
) {
    val scope = currentCoroutineScope()
    val problem = signal<String?>(null)

    fun resume(timer: AgentTimer) {
        problem.value = null
        scope.launch {
            try {
                onResume(timer.id)
            } catch (_: ToolArgumentException) {
                problem.value =
                    "Too many timers are running to start ${timer.label} again. Cancel one first."
            }
        }
    }

    Sheet(state = state, onDismissRequest = onDismiss, edgeToEdge = true) {
        Column(Modifier.fillMaxSize()) {
            SheetHeader(
                title = "Timers",
                subtitle =
                    if (timers.value.isEmpty()) ravenName
                    else "$ravenName · ${TimerFormatting.countSummary(timers.value)}",
                onClose = onDismiss,
            )
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = sheetListPadding(),
            ) {
                val failure = problem.value
                if (failure != null) {
                    item(key = "problem") {
                        Text(
                            failure,
                            style = Lens.typography.subheadline,
                            color = Lens.colors.destructive,
                            modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
                        )
                    }
                }
                if (timers.value.isEmpty()) {
                    item(key = "empty") {
                        Box(
                            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 40.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Empty(
                                icon = Symbols.Rounded.Schedule,
                                title = "No upcoming timers",
                                description =
                                    "Ask $ravenName to remind you of something, or to do it every day.",
                            )
                        }
                    }
                } else {
                    listGroup(timers.value, key = { it.id }) { timer ->
                        TimerRow(
                            timer = timer,
                            nowMillis = clock(),
                            zone = zone(),
                            onCancel = { onCancel(timer.id) },
                            onResume = { resume(timer) },
                        )
                    }
                }
            }
        }
    }
}

@Ui
private fun TimerRow(
    timer: AgentTimer,
    nowMillis: Long,
    @Once zone: ZoneId,
    @Once onCancel: () -> Unit,
    @Once onResume: () -> Unit,
) {
    val paused by { timer.status == TimerStatus.Paused }
    ListRow(
        title = timer.label,
        subtitle =
            TimerFormatting.formatPauseNotice(timer)
                ?: TimerFormatting.formatDetailsLine(timer, nowMillis, zone),
        leading = {
            Icon(
                when {
                    paused -> Symbols.Rounded.PauseCircle
                    timer.schedule is TimerSchedule.Recurring -> Symbols.Rounded.Repeat
                    else -> Symbols.Rounded.Schedule
                },
                size = 22.dp,
                tint = if (paused) Lens.colors.orange else Lens.colors.mutedForeground,
                contentDescription = null,
            )
        },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (paused) {
                    Button(
                        onClick = onResume,
                        variant = ButtonVariant.Ghost,
                        size = ButtonSize.Sm,
                        modifier = Modifier.contentDescription("Start ${timer.label} again"),
                    ) {
                        Text("Start again")
                    }
                }
                Button(
                    onClick = onCancel,
                    variant = ButtonVariant.Ghost,
                    size = ButtonSize.IconSm,
                    modifier = Modifier.contentDescription("Cancel ${timer.label}"),
                ) {
                    Icon(
                        Symbols.Rounded.Close,
                        size = 20.dp,
                        tint = Lens.colors.mutedForeground,
                        contentDescription = null,
                    )
                }
            }
        },
    )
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
            header = "Timers",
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
