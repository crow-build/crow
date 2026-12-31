package crow.raven.safety

import android.graphics.drawable.Drawable
import android.os.Build
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.SwitchRow
import crow.lens.listGroup
import crow.raven.chrome.GroupedListPage
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.currentCoroutineScope
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.ChevronRight
import crow.symbols.rounded.Info
import crow.symbols.rounded.Notifications
import crow.system.SpecialAccess
import crow.system.permissions
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Icon
import crow.ui.Image
import crow.ui.Modifier
import crow.ui.Role
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Symbol
import crow.ui.Text
import crow.ui.background
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Restricted-settings guidance shown on Android 13+ (`RAVEN-R8.md` §9.3). */
internal const val RESTRICTED_SETTINGS_HINT: String =
    "Open App info, tap ⋮ and choose Allow restricted settings."

/**
 * Settings, Permissions and safety, **Notification access** (`RAVEN-R8.md` §§3.2–3.3, §9.3): turns
 * on Android's own access, clears what was kept, and picks the apps ravens may read from. Android 13
 * and later ([apiLevel]) may hold the first of those back, so until it is on the page says how to
 * get past that.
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
                // Those already on come first. Only when the page opens: a row mustn't jump away from
                // the finger that just switched it.
                val on = access.allowedPackages.peek()
                apps.value =
                    filterAndSortNotificationApps(raw, access::isHardExcluded)
                        .sortedByDescending { it.packageName in on }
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
            0 -> "None kept"
            1 -> "1 kept"
            else -> "$retainedCount kept"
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

    fun allow(app: NotificationAppInfo, allowed: Boolean) {
        allowFeedback.value = null
        writeScope.launch {
            // A failed write (disk full) leaves the switch on its stored value; it must not crash
            // the process scope.
            try {
                access.setAllowed(app.packageName, allowed)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                if (mounted.peek()) {
                    allowFeedback.value = "Couldn't save the change for ${app.label}."
                }
            }
        }
    }

    GroupedListPage(title = "Notification access", onBack = onBack) {
        item(key = "access") {
            AccessGroup(
                granted = listenerGranted,
                mayBeRestricted = apiLevel >= 33,
                onOpenSettings = { permissions?.openSettings(SpecialAccess.NotificationListener) },
                onOpenAppInfo = { permissions?.openAppSettings() },
            )
        }
        item(key = "recent") {
            ListGroup(
                header = "Recent notifications",
                footer =
                    "Kept on this phone for up to 24 hours, never backed up. Turning an app off " +
                        "removes its notifications right away.",
            ) {
                ListRow(
                    title = retainedLabel,
                    subtitle = clearFeedback.value,
                    trailing = {
                        Button(
                            onClick = ::clearRecent,
                            variant = ButtonVariant.Outline,
                            size = ButtonSize.Sm,
                            enabled = retainedCount > 0 && !clearing.value,
                            modifier = Modifier.contentDescription("Clear recent notifications"),
                        ) {
                            Text("Clear")
                        }
                    },
                    divider = false,
                )
            }
        }
        val found = apps.value
        val failure = allowFeedback.value
        if (failure != null) item(key = "failure") { Notice(failure, error = true) }
        when {
            !loaded.value -> item(key = "loading") { Notice("Looking for your apps…") }
            found.isEmpty() -> item(key = "none") { Notice("No apps found.") }
            else ->
                listGroup(
                    found,
                    key = { it.packageName },
                    header = "Apps ravens can read",
                    footer = "Android itself, your lock screen and this app are never listed.",
                ) { app ->
                    SwitchRow(
                        title = app.label,
                        checked = app.packageName in access.allowedPackages.value,
                        onCheckedChange = { allow(app, it) },
                        leading = { AppIcon(app.packageName, access) },
                    )
                }
        }
    }
}

@Ui
private fun AccessGroup(
    granted: Boolean,
    @Once mayBeRestricted: Boolean,
    @Once onOpenSettings: () -> Unit,
    @Once onOpenAppInfo: () -> Unit,
) {
    ListGroup(
        footer = "This alone shares nothing: ravens only see the apps you turn on below."
    ) {
        ListRow(
            title = "Android's permission",
            onClick = onOpenSettings,
            modifier =
                Modifier.semantics {
                    role = Role.Button
                    contentDescription = "Notification access settings"
                    stateDescription { if (granted) "On, opens Settings" else "Off, opens Settings" }
                },
            leading = { RowIcon(Symbols.Rounded.Notifications) },
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (granted) "On" else "Off", style = Lens.typography.body)
                    Icon(
                        Symbols.Rounded.ChevronRight,
                        size = 22.dp,
                        tint = Lens.colors.tertiaryLabel,
                        contentDescription = null,
                    )
                }
            },
            divider = mayBeRestricted,
        )
        if (mayBeRestricted && !granted) {
            ListRow(
                title = "Android won't let you?",
                subtitle = RESTRICTED_SETTINGS_HINT,
                onClick = onOpenAppInfo,
                leading = { RowIcon(Symbols.Rounded.Info) },
                modifier = Modifier.contentDescription("Open Raven's App info. $RESTRICTED_SETTINGS_HINT"),
                divider = false,
            )
        }
    }
}

@Ui
private fun RowIcon(@Once symbol: Symbol) {
    Icon(symbol, size = 22.dp, tint = Lens.colors.mutedForeground, contentDescription = null)
}

/** An app's launcher icon, with a plain tile while it loads and when it has none. */
@Ui
private fun AppIcon(@Once packageName: String, @Once access: NotificationAccessStore) {
    val icon = signal<Drawable?>(null)
    currentCoroutineScope().launch { icon.value = access.loadIcon(packageName) }
    Box(
        Modifier.size(30.dp)
            .background(
                if (icon.value == null) Lens.colors.secondaryFill else 0,
                RoundedCornerShape(LensRadius.xs),
            )
    ) {
        Image(icon.value, contentDescription = null, modifier = Modifier.fillMaxSize())
    }
}

@Ui
private fun Notice(text: String, @Once error: Boolean = false) {
    Text(
        text = text,
        style = Lens.typography.subheadline,
        color = if (error) Lens.colors.destructive else Lens.colors.mutedForeground,
        modifier = Modifier.padding(horizontal = 32.dp, vertical = 12.dp),
    )
}
