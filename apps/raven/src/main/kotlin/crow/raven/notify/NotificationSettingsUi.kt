package crow.raven.notify

import android.os.Build
import crow.agent.NotificationLevel
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.RadioGroup
import crow.lens.RadioItem
import crow.lens.SegmentedControl
import crow.lens.Switch
import crow.raven.data.ChatSettings
import crow.raven.data.RavenNotificationOverride
import crow.raven.data.formatMinuteOfDay
import crow.raven.data.normalizeMinuteOfDay
import crow.raven.data.validQuietHours
import crow.runtime.AppHost
import crow.runtime.LocalAppHost
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.PermissionStatus
import crow.runtime.ProcessHost
import crow.runtime.Ui
import crow.signals.Signal
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.ChevronRight
import crow.symbols.rounded.KeyboardArrowDown
import crow.symbols.rounded.Remove
import crow.system.SpecialAccess
import crow.system.permissions
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.background
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.weight

/** Step size in minutes for quiet-hours start and end time buttons. */
private const val QUIET_HOURS_STEP_MINUTES = 30

/**
 * Requests Android 13+'s `POST_NOTIFICATIONS` runtime permission when notifications are still
 * askable and the caller is in a foreground Activity ([appHost] != null).
 *
 * When [firstRunOnly] is `true`, prompts at most once per install (persisted in
 * [ChatSettings.notificationPermissionPrompted]) so ravens ask on their first foreground run
 * without nagging on every subsequent message.
 */
internal fun requestNotificationPermissionIfNeeded(
    appHost: AppHost?,
    process: ProcessHost?,
    settings: ChatSettings,
    firstRunOnly: Boolean = false,
) {
    if (Build.VERSION.SDK_INT < 33) return
    if (appHost == null || process == null) return
    if (firstRunOnly && settings.notificationPermissionPrompted.peek()) return
    val runtimeStatus = process.permissions.status(RavenNotifications.POST_NOTIFICATIONS_PERMISSION).peek()
    if (
        runtimeStatus == PermissionStatus.Granted ||
            appHost.checkPermission(RavenNotifications.POST_NOTIFICATIONS_PERMISSION) ==
                PermissionStatus.Granted
    ) {
        return
    }
    if (runtimeStatus == PermissionStatus.PermanentlyDenied) return
    settings.notificationPermissionPrompted.value = true
    appHost.requestPermission(RavenNotifications.POST_NOTIFICATIONS_PERMISSION) {}
}

/** Human-readable label for [NotificationLevel]. */
internal fun NotificationLevel.label(): String =
    when (this) {
        NotificationLevel.Muted -> "Muted"
        NotificationLevel.Quiet -> "Quiet"
        NotificationLevel.Balanced -> "Balanced"
        NotificationLevel.Chatty -> "Chatty"
    }

/** Concise description of [NotificationLevel]'s 24-hour proactive alert cap. */
internal fun NotificationLevel.summary(): String =
    when (this) {
        NotificationLevel.Muted -> "0 proactive alerts / day · messages wait in the app"
        NotificationLevel.Quiet -> "Up to 2 proactive alerts / day"
        NotificationLevel.Balanced -> "Up to 6 proactive alerts / day"
        NotificationLevel.Chatty -> "Up to 20 proactive alerts / day"
    }

/**
 * App-wide Notifications section inside `SettingsScreen` (`RAVEN-R6.md` §5):
 * - Permission status banner when notifications are denied or blocked, with a direct Allow /
 *   Open settings button.
 * - Default per-raven proactive level (`Muted` / `Quiet` / `Balanced` / `Chatty` → `0/2/6/20` a
 *   day).
 * - Optional quiet hours (off by default) with start and end time steppers.
 */
@Ui
internal fun NotificationSettingsSection(@Once settings: ChatSettings) {
    val process = LocalProcessHost.current
    val appHost = LocalAppHost.current
    val notificationsAllowed = process?.permissions?.special(SpecialAccess.Notifications)
    val runtimeStatus =
        process?.permissions?.status(RavenNotifications.POST_NOTIFICATIONS_PERMISSION)

    ListGroup(
        header = "NOTIFICATIONS",
        footer =
            "Direct replies alert right away. Proactive alerts respect each raven's daily limit, Do Not Disturb, and quiet hours.",
    ) {
        Column(Modifier.fillMaxWidth()) {
            val allowed by { notificationsAllowed?.value ?: true }
            val permStatus by { runtimeStatus?.value ?: PermissionStatus.Denied }
            val denied by {
                !allowed || (Build.VERSION.SDK_INT >= 33 && permStatus != PermissionStatus.Granted)
            }
            if (denied) {
                NotificationDeniedRow(
                    canRequestRuntime =
                        Build.VERSION.SDK_INT >= 33 &&
                            appHost != null &&
                            permStatus != PermissionStatus.PermanentlyDenied &&
                            (permStatus != PermissionStatus.Granted || allowed),
                    onAllow = {
                        settings.notificationPermissionPrompted.value = true
                        appHost?.requestPermission(RavenNotifications.POST_NOTIFICATIONS_PERMISSION) {}
                    },
                    onOpenSettings = {
                        process?.permissions?.openSettings(SpecialAccess.Notifications)
                    },
                )
                SectionHairline()
            }

            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Default level per raven", style = Lens.typography.body)
                    Text(
                        settings.notificationLevel.value.summary(),
                        style = Lens.typography.subheadline,
                        color = Lens.colors.mutedForeground,
                    )
                }
                SegmentedControl(
                    items = NotificationLevel.entries.map { it.label() },
                    selected =
                        NotificationLevel.entries
                            .indexOf(settings.notificationLevel.value)
                            .coerceAtLeast(0),
                    onSelect = { idx ->
                        val picked = NotificationLevel.entries.getOrNull(idx) ?: return@SegmentedControl
                        val previous = settings.notificationLevel.peek()
                        settings.notificationLevel.value = picked
                        if (picked != NotificationLevel.Muted && previous == NotificationLevel.Muted) {
                            requestNotificationPermissionIfNeeded(appHost, process, settings)
                        } else if (
                            picked != NotificationLevel.Muted &&
                                notificationsAllowed?.peek() == false
                        ) {
                            requestNotificationPermissionIfNeeded(appHost, process, settings)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            SectionHairline()

            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Quiet hours", style = Lens.typography.body)
                    Text(
                        if (settings.quietHoursEnabled.value) {
                            "${formatMinuteOfDay(settings.quietHoursStartMinute.value)} – ${formatMinuteOfDay(settings.quietHoursEndMinute.value)}"
                        } else {
                            "Off · Android Do Not Disturb still applies"
                        },
                        style = Lens.typography.subheadline,
                        color = Lens.colors.mutedForeground,
                    )
                }
                Switch(
                    modifier = Modifier.contentDescription("Quiet hours"),
                    checked = settings.quietHoursEnabled.value,
                    onCheckedChange = { enabled -> settings.quietHoursEnabled.value = enabled },
                )
            }

            if (settings.quietHoursEnabled.value) {
                SectionHairline()
                QuietTimeRow(
                    label = "Quiet hours start",
                    minute = settings.quietHoursStartMinute.value,
                    onStep = { delta ->
                        val next =
                            stepMinuteAvoiding(
                                current = settings.quietHoursStartMinute.peek(),
                                delta = delta,
                                avoid = settings.quietHoursEndMinute.peek(),
                            )
                        settings.quietHoursStartMinute.value = next
                    },
                )
                SectionHairline()
                QuietTimeRow(
                    label = "Quiet hours end",
                    minute = settings.quietHoursEndMinute.value,
                    onStep = { delta ->
                        val next =
                            stepMinuteAvoiding(
                                current = settings.quietHoursEndMinute.peek(),
                                delta = delta,
                                avoid = settings.quietHoursStartMinute.peek(),
                            )
                        settings.quietHoursEndMinute.value = next
                    },
                )
            }
        }
    }
}

/**
 * Per-raven `"NOTIFICATIONS"` row inside `RavenEditorScreen` (`RAVEN-R6.md` §5): displays the
 * effective level and quiet hours at a glance and expands inline to override Settings for this
 * raven.
 */
@Ui
internal fun RavenNotificationRow(
    @Once settings: ChatSettings,
    @Once override: Signal<RavenNotificationOverride>,
) {
    val expanded = signal(false)
    val process = LocalProcessHost.current
    val appHost = LocalAppHost.current

    ListGroup(header = "NOTIFICATIONS", footer = "Overrides Settings for this raven.") {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth()
                    .clickable { expanded.value = !expanded.peek() }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (override.value.isDefault) "Same as Settings" else "Custom",
                        style = Lens.typography.body,
                    )
                    Text(
                        ravenOverrideSummary(override.value, settings),
                        style = Lens.typography.subheadline,
                        color = Lens.colors.mutedForeground,
                    )
                }
                Icon(
                    symbol =
                        if (expanded.value) Symbols.Rounded.KeyboardArrowDown
                        else Symbols.Rounded.ChevronRight,
                    size = 20.dp,
                    tint = Lens.colors.mutedForeground,
                    contentDescription = null,
                )
            }

            if (expanded.value) {
                SectionHairline()
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "Proactive alerts",
                        style = Lens.typography.subheadline,
                        color = Lens.colors.mutedForeground,
                    )
                    RadioGroup(Modifier.fillMaxWidth()) {
                        RadioItem(
                            selected = override.value.level == null,
                            onClick = { override.value = override.peek().copy(level = null) },
                            label = "Same as Settings (${settings.notificationLevel.peek().label()})",
                        )
                        for (level in NotificationLevel.entries) {
                            RadioItem(
                                selected = override.value.level == level,
                                onClick = {
                                    val prevEffective =
                                        override.peek().level ?: settings.notificationLevel.peek()
                                    override.value = override.peek().copy(level = level)
                                    if (
                                        level != NotificationLevel.Muted &&
                                            (prevEffective == NotificationLevel.Muted ||
                                                process?.permissions?.special(SpecialAccess.Notifications)?.peek() == false)
                                    ) {
                                        requestNotificationPermissionIfNeeded(appHost, process, settings)
                                    }
                                },
                                label = "${level.label()} (${level.dailyAlerts}/day)",
                            )
                        }
                    }

                    Text(
                        "Quiet hours",
                        style = Lens.typography.subheadline,
                        color = Lens.colors.mutedForeground,
                    )
                    val quietSelection by {
                        when (override.value.quietHoursEnabled) {
                            null -> 0
                            false -> 1
                            true -> 2
                        }
                    }
                    SegmentedControl(
                        items = listOf("Default", "Off", "Custom"),
                        selected = quietSelection,
                        onSelect = { idx ->
                            val nextEnabled =
                                when (idx) {
                                    1 -> false
                                    2 -> true
                                    else -> null
                                }
                            override.value = override.peek().copy(quietHoursEnabled = nextEnabled)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (override.value.quietHoursEnabled == true) {
                    SectionHairline()
                    QuietTimeRow(
                        label = "Quiet hours start",
                        minute = override.value.quietHoursStartMinute,
                        onStep = { delta ->
                            val cur = override.peek()
                            val next =
                                stepMinuteAvoiding(
                                    current = cur.quietHoursStartMinute,
                                    delta = delta,
                                    avoid = cur.quietHoursEndMinute,
                                )
                            override.value = cur.copy(quietHoursStartMinute = next)
                        },
                    )
                    SectionHairline()
                    QuietTimeRow(
                        label = "Quiet hours end",
                        minute = override.value.quietHoursEndMinute,
                        onStep = { delta ->
                            val cur = override.peek()
                            val next =
                                stepMinuteAvoiding(
                                    current = cur.quietHoursEndMinute,
                                    delta = delta,
                                    avoid = cur.quietHoursStartMinute,
                                )
                            override.value = cur.copy(quietHoursEndMinute = next)
                        },
                    )
                }
            }
        }
    }
}

@Ui
private fun NotificationDeniedRow(
    canRequestRuntime: Boolean,
    @Once onAllow: () -> Unit,
    @Once onOpenSettings: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Notifications are off", style = Lens.typography.body)
        Text(
            "Turn on notifications so ravens can let you know when a reply finishes or needs approval in the background.",
            style = Lens.typography.subheadline,
            color = Lens.colors.mutedForeground,
        )
        // Shape rule: buttons with text use Lens ButtonSize.Sm (rounded corners, never pills).
        if (canRequestRuntime) {
            Button(
                onClick = onAllow,
                variant = ButtonVariant.Outline,
                size = ButtonSize.Sm,
            ) {
                Text("Allow notifications")
            }
        } else {
            Button(
                onClick = onOpenSettings,
                variant = ButtonVariant.Outline,
                size = ButtonSize.Sm,
            ) {
                Text("Open settings")
            }
        }
    }
}

@Ui
private fun QuietTimeRow(
    @Once label: String,
    minute: Int,
    @Once onStep: (deltaMinutes: Int) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = Lens.typography.body, modifier = Modifier.weight(1f))
        Text(
            formatMinuteOfDay(minute),
            style = Lens.typography.subheadline,
            color = Lens.colors.mutedForeground,
        )
        // Shape rule: icon-only buttons are circles (ButtonSize.IconSm -> CircleShape).
        Button(
            onClick = { onStep(-QUIET_HOURS_STEP_MINUTES) },
            variant = ButtonVariant.Secondary,
            size = ButtonSize.IconSm,
            modifier = Modifier.contentDescription("Earlier $label"),
        ) {
            Icon(symbol = Symbols.Rounded.Remove, size = 18.dp, contentDescription = null)
        }
        Button(
            onClick = { onStep(QUIET_HOURS_STEP_MINUTES) },
            variant = ButtonVariant.Secondary,
            size = ButtonSize.IconSm,
            modifier = Modifier.contentDescription("Later $label"),
        ) {
            Icon(symbol = Symbols.Rounded.Add, size = 18.dp, contentDescription = null)
        }
    }
}

@Ui
private fun SectionHairline() {
    Box(
        Modifier.fillMaxWidth()
            .padding(start = 16.dp)
            .height(0.5f.dp)
            .background(Lens.colors.separator)
    )
}

private fun stepMinuteAvoiding(current: Int, delta: Int, avoid: Int): Int {
    val candidate = normalizeMinuteOfDay(current + delta)
    return if (candidate == normalizeMinuteOfDay(avoid)) {
        normalizeMinuteOfDay(candidate + delta)
    } else {
        candidate
    }
}

private fun ravenOverrideSummary(
    override: RavenNotificationOverride,
    settings: ChatSettings,
): String {
    val level = override.level ?: settings.notificationLevel.value
    val quiet =
        when (override.quietHoursEnabled) {
            null ->
                if (settings.quietHoursEnabled.value) {
                    validQuietHours(
                        settings.quietHoursStartMinute.value,
                        settings.quietHoursEndMinute.value,
                    )
                } else {
                    null
                }
            false -> null
            true -> validQuietHours(override.quietHoursStartMinute, override.quietHoursEndMinute)
        }
    val quietLabel =
        if (quiet == null) "Quiet hours off"
        else "Quiet ${formatMinuteOfDay(quiet.startMinute)}–${formatMinuteOfDay(quiet.endMinute)}"
    return "${level.label()} · $quietLabel"
}
