package crow.raven.safety

import android.os.Build
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.Switch
import crow.raven.chrome.GlassActionPill
import crow.raven.chrome.StatusBarGlass
import crow.runtime.For
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.currentCoroutineScope
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.ArrowBack
import crow.symbols.rounded.ChevronRight
import crow.system.SpecialAccess
import crow.system.permissions
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Role
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.align
import crow.ui.background
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.semantics
import crow.ui.statusBarsPadding
import crow.ui.verticalScroll
import crow.ui.weight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Restricted-settings guidance shown on Android 13+ (`RAVEN-R8.md` §9.3). */
internal const val RESTRICTED_SETTINGS_HINT: String =
    "If Android says this setting is restricted, open Raven's App info, ⋮ menu, Allow restricted settings."

/**
 * Settings → Safety → **Notification access** screen (`RAVEN-R8.md` §§3.2–3.3, §9.3):
 * - Status row reflecting Android's live `SpecialAccess.NotificationListener` grant and opening
 *   Android's Notification access page.
 * - On Android 13+ ([apiLevel] ≥ 33), a concise restricted-settings hint with a direct `"Open App info"`
 *   action (`Permissions.openAppSettings()`).
 * - Recent notification retention count (`NotificationAccessStore.recentCount`) and `"Clear recent notifications"`.
 * - Alphabetical per-app allow-list (default empty; hard-excluded packages never listed) backed by
 *   `AndroidNotificationStore.setAllowed`.
 */
@Ui
internal fun NotificationAccessScreen(
    @Once access: NotificationAccessStore,
    @Once onBack: () -> Unit,
    @Once loadApps: (suspend () -> List<NotificationAppInfo>)? = null,
    @Once apiLevel: Int = Build.VERSION.SDK_INT,
) {
    val process = LocalProcessHost.current
    val permissions = process?.permissions
    val uiScope = currentCoroutineScope()
    // Persist allow-list and clear actions on the process scope when available so pressing Back
    // immediately after toggling never cancels an in-flight disk write.
    val writeScope = process?.owner?.coroutineScope ?: uiScope

    val apps = signal<List<NotificationAppInfo>>(emptyList())
    val loaded = signal(false)
    val clearing = signal(false)
    val clearFeedback = signal<String?>(null)
    val mounted = signal(true)
    val allowFeedback = signal<String?>(null)

    val loadJob =
        uiScope.launch {
            try {
                val raw = loadApps?.invoke() ?: access.loadEligibleApps()
                apps.value = filterAndSortNotificationApps(raw, access::isHardExcluded)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                apps.value = emptyList()
            } finally {
                loaded.value = true
            }
        }
    onCleanup {
        mounted.value = false
        loadJob.cancel()
    }

    val listenerGranted by {
        permissions?.special(SpecialAccess.NotificationListener)?.value == true
    }
    val retainedCount by { access.recentCount.value }
    val retainedLabel by {
        when (retainedCount) {
            0 -> "No recent notifications stored"
            1 -> "1 recent notification stored"
            else -> "$retainedCount recent notifications stored"
        }
    }

    fun clearRecent() {
        if (clearing.peek()) return
        clearing.value = true
        clearFeedback.value = null
        writeScope.launch {
            try {
                access.clearRecent()
                if (mounted.peek()) {
                    clearFeedback.value = "Cleared recent notifications."
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                if (mounted.peek()) {
                    clearFeedback.value = "Couldn't clear recent notifications."
                }
            } finally {
                if (mounted.peek()) {
                    clearing.value = false
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(ScrollState())
                .padding(top = 68.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. OS Notification access status row + Android 13+ restricted-settings hint
            ListGroup(
                header = "NOTIFICATION ACCESS",
                footer =
                    "Turning on Notification access alone shares nothing. Ravens only see apps you " +
                        "turn on below, and each raven still asks before reading.",
            ) {
                Row(
                    Modifier.fillMaxWidth()
                        .minimumTouchTarget()
                        .clickable {
                            permissions?.openSettings(SpecialAccess.NotificationListener)
                        }
                        .semantics {
                            role = Role.Button
                            contentDescription = "Notification access settings"
                            stateDescription {
                                if (listenerGranted) "On, opens Settings" else "Off, opens Settings"
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Notification access",
                            style = Lens.typography.body,
                            color = Lens.colors.foreground,
                        )
                        Text(
                            text =
                                if (listenerGranted) {
                                    "On · Tap to manage in Android Settings"
                                } else {
                                    "Off · Tap to turn on in Android Settings"
                                },
                            style = Lens.typography.subheadline,
                            color = Lens.colors.mutedForeground,
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (listenerGranted) {
                            Badge(text = "On", variant = BadgeVariant.Default)
                        } else {
                            Badge(text = "Off", variant = BadgeVariant.Secondary)
                        }
                        Icon(
                            symbol = Symbols.Rounded.ChevronRight,
                            size = 20.dp,
                            tint = Lens.colors.mutedForeground,
                            contentDescription = null,
                        )
                    }
                }

                if (apiLevel >= 33) {
                    Box(Modifier.fillMaxWidth().height(0.5f.dp).background(Lens.colors.separator))
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = RESTRICTED_SETTINGS_HINT,
                            style = Lens.typography.footnote,
                            color = Lens.colors.mutedForeground,
                        )
                        Button(
                            onClick = { permissions?.openAppSettings() },
                            variant = ButtonVariant.Outline,
                            size = ButtonSize.Sm,
                            modifier = Modifier.contentDescription("Open Raven's App info"),
                        ) {
                            Text("Open App info")
                        }
                    }
                }
            }

            // 2. Recent notifications retention count + Clear action
            ListGroup(
                header = "RECENT NOTIFICATIONS",
                footer =
                    "Kept on this phone only for up to 24 hours (max 100), never backed up. " +
                        "Turning off an app or revoking Notification access wipes its entries immediately.",
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = retainedLabel,
                        style = Lens.typography.subheadline,
                        color = Lens.colors.foreground,
                    )
                    Button(
                        onClick = ::clearRecent,
                        variant = ButtonVariant.Outline,
                        size = ButtonSize.Sm,
                        enabled = retainedCount > 0 && !clearing.value,
                        modifier =
                            Modifier.fillMaxWidth()
                                .contentDescription("Clear recent notifications"),
                    ) {
                        Text("Clear recent notifications")
                    }
                    if (clearFeedback.value != null) {
                        Text(
                            text = clearFeedback.value.orEmpty(),
                            style = Lens.typography.footnote,
                            color = Lens.colors.mutedForeground,
                        )
                    }
                }
            }

            // 3. Per-app allow-list (alphabetical, default empty, hard-excluded packages omitted)
            ListGroup(
                header = "ALLOWED APPS",
                footer =
                    "Only apps switched on here can be read or replied to. System, Settings, " +
                        "lock-screen, and Raven itself are never listed.",
            ) {
                if (!loaded.value) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
                        Text(
                            text = "Loading installed apps…",
                            style = Lens.typography.subheadline,
                            color = Lens.colors.mutedForeground,
                        )
                    }
                } else if (apps.value.isEmpty()) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
                        Text(
                            text = "No installed apps available.",
                            style = Lens.typography.subheadline,
                            color = Lens.colors.mutedForeground,
                        )
                    }
                } else {
                    For(apps.value, key = { it.packageName }) { app ->
                        val isAllowed by { app.packageName in access.allowedPackages.value }
                        val isFirst by { apps.value.firstOrNull()?.packageName == app.packageName }
                        Column(Modifier.fillMaxWidth()) {
                            if (!isFirst) {
                                Box(
                                    Modifier.fillMaxWidth()
                                        .padding(start = 16.dp)
                                        .height(0.5f.dp)
                                        .background(Lens.colors.separator)
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth()
                                    .minimumTouchTarget()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = app.label,
                                        style = Lens.typography.body,
                                        color = Lens.colors.foreground,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = app.packageName,
                                        style = Lens.typography.caption1,
                                        color = Lens.colors.mutedForeground,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Switch(
                                    checked = isAllowed,
                                    onCheckedChange = { checked ->
                                        writeScope.launch {
                                            // A failed write (disk full) leaves the switch on its
                                            // stored value; it must not crash the process scope.
                                            try {
                                                access.setAllowed(app.packageName, checked)
                                            } catch (ce: CancellationException) {
                                                throw ce
                                            } catch (_: Exception) {
                                                if (mounted.peek()) {
                                                    allowFeedback.value =
                                                        "Couldn't save the change for ${app.label}."
                                                }
                                            }
                                        }
                                    },
                                    modifier =
                                        Modifier.contentDescription("Allow notifications from ${app.label}"),
                                )
                            }
                        }
                    }
                }
                if (allowFeedback.value != null) {
                    Text(
                        text = allowFeedback.value.orEmpty(),
                        style = Lens.typography.footnote,
                        color = Lens.colors.destructive,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
        }

        StatusBarGlass(Modifier.align(Alignment.TopCenter))

        GlassActionPill(
            symbol = Symbols.Rounded.ArrowBack,
            contentDescription = "Back",
            title = "Notification access",
            onClick = onBack,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}
