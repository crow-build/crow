package crow.system

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import crow.runtime.PermissionStatus
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.runtime.onPermissionResult
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.Signal
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.runWithOwner
import crow.ui.node.androidContext
import java.lang.ref.WeakReference

/**
 * Closed set of Android special-access settings observed and opened through
 * [ProcessHost.permissions] (`SYSTEM.md` §5).
 */
public enum class SpecialAccess {
    /**
     * App-level notification delivery (`NotificationManager.areNotificationsEnabled()`).
     *
     * Backed by the same reactive signal as `ProcessHost.notifications.enabled` so notification and
     * permission readers never drift. [Permissions.openSettings] opens
     * `Settings.ACTION_APP_NOTIFICATION_SETTINGS` for this app.
     */
    Notifications,

    /**
     * Exact alarm scheduling (`AlarmManager.canScheduleExactAlarms()` on API 31+, always `true`
     * below API 31).
     *
     * Backed by the same reactive signal as `ProcessHost.alarms.exactAllowed` so alarm and
     * permission readers never drift. [Permissions.openSettings] opens
     * `Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM` scoped to this app's package on API 31+, and
     * returns `false` below API 31.
     */
    ExactAlarms,

    /**
     * Battery-optimization exemption (`PowerManager.isIgnoringBatteryOptimizations`).
     *
     * [Permissions.openSettings] opens the Play-safe
     * `Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` list rather than the restricted direct
     * `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` dialog.
     */
    IgnoreBatteryOptimizations,

    /**
     * Notification listener access (`NotificationManager.isNotificationListenerAccessGranted` on
     * API 27+, `Settings.Secure` `"enabled_notification_listeners"` on API 26).
     *
     * Backed by the same reactive signal as [ProcessHost.notificationListener]'s
     * [NotificationListener.connected] so listener and permission readers never drift. Requires
     * opting into `android.system.notificationListener: true` in `crow.jsonc`.
     * [Permissions.openSettings] opens `Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS`.
     */
    NotificationListener,

    /**
     * Digital assistant role (`RoleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)` on API 29+,
     * `Settings.Secure` `"assistant"` / `"voice_interaction_service"` component match on API
     * 26–28).
     *
     * Backed by the same reactive signal as [ProcessHost.assistant]'s
     * [Assistant.isDefaultAssistant] so assistant and permission readers never drift. Requires
     * opting into `android.system.assistant: true` in `crow.jsonc`. [Permissions.openSettings]
     * opens `Settings.ACTION_VOICE_INPUT_SETTINGS` (falling back to
     * `Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS` if absent).
     */
    AssistantRole,
}

/**
 * Process-scoped reactive reader for runtime permission grants and [SpecialAccess] settings
 * (`SYSTEM.md` §5).
 *
 * Accessible from any process code (repositories, background workers, notification handlers, or
 * screens via `LocalProcessHost.current`) without holding an `Activity` or `AppHost`. Runtime
 * permission *requests* still require a screen (`AppHost.requestPermission` /
 * `rememberPermissionState`), because Android displays the system dialog over an `Activity`.
 */
public interface Permissions {
    /**
     * Returns a reactive [Read] of the current [PermissionStatus] for the Android runtime
     * [permission] identifier (for example, `"android.permission.CAMERA"`).
     *
     * Updates immediately when any `AppHost` in this process finishes a permission dialog (via
     * [ProcessHost.onPermissionResult]), and refreshes automatically whenever the process returns
     * to the foreground after a user changes grants in system Settings.
     *
     * [PermissionStatus.PermanentlyDenied] is remembered process-wide once reported by a prompt
     * result, and cleared automatically if the user later grants the permission in Settings.
     * Android does not expose whether a permission is permanently denied before asking, so a denied
     * permission reports [PermissionStatus.Denied] until a prompt reports
     * [PermissionStatus.PermanentlyDenied].
     *
     * @throws IllegalArgumentException if [permission] is blank.
     */
    public fun status(permission: String): Read<PermissionStatus>

    /**
     * Returns a reactive [Read] of whether the given [SpecialAccess] is currently allowed for this
     * app.
     *
     * Refreshes automatically when the process returns to the foreground and on applicable platform
     * broadcasts (`ACTION_APP_BLOCK_STATE_CHANGED`,
     * `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`) or `POST_NOTIFICATIONS` prompt
     * results.
     */
    public fun special(access: SpecialAccess): Read<Boolean>

    /**
     * Opens the system Settings screen for [access]. Call from a foreground screen (for example, an
     * `onClick` handler).
     *
     * Returns `true` if the Settings screen was launched, or `false` if it could not be opened (no
     * foreground activity, background launch blocked, no handler for the intent, or
     * [SpecialAccess.ExactAlarms] on API < 31). Never throws.
     */
    public fun openSettings(access: SpecialAccess): Boolean

    /**
     * Opens this app's system App Info screen (`Settings.ACTION_APPLICATION_DETAILS_SETTINGS`),
     * where the person can grant permanently denied permissions or enable restricted settings
     * (`RAVEN-R8.md` §6.2). Call from a foreground screen (for example, an `onClick` handler).
     *
     * Returns `true` if the screen was launched, or `false` if it could not be opened (no
     * foreground activity, background launch blocked, or no handler for the intent). Never throws.
     */
    public fun openAppSettings(): Boolean
}

/**
 * [ProcessKey] attaching a single [Permissions] monitor per [ProcessHost].
 *
 * Tests using `TestProcessHost` can pre-install a configured [FakePermissions] under this key via
 * `TestProcessHost.put(PermissionsProcessKey, ...)` before production code reads
 * [ProcessHost.permissions].
 */
public val PermissionsProcessKey: ProcessKey<Permissions> = ProcessKey("crow.system.permissions")

/**
 * Process-scoped [Permissions] monitor attached lazily to this [ProcessHost] via
 * [PermissionsProcessKey] (`SYSTEM.md` §5).
 *
 * On an Android `CrowApplication`-backed [ProcessHost], reads live grants from Android's
 * `PackageManager`, `NotificationManager`, `AlarmManager`, and `PowerManager`, subscribes to
 * [ProcessHost.onPermissionResult], and refreshes on foreground return. On a non-Android
 * [ProcessHost] (such as `TestProcessHost`), automatically installs and returns a [FakePermissions]
 * bound to this host unless a test has already installed one under [PermissionsProcessKey].
 */
public val ProcessHost.permissions: Permissions
    get() =
        getOrPut(PermissionsProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) {
                AndroidPermissions(
                    process = this,
                    context = ctx,
                    notificationsSource = notificationsAllowedSource,
                    exactAlarmsSource = exactAlarmsAllowedSource,
                    notificationListenerSource = notificationListenerAllowedSource,
                    assistantSource = assistantAllowedSource,
                )
            } else {
                FakePermissions(this)
            }
        }

/**
 * Android implementation of [Permissions] backed by `Context.checkSelfPermission`,
 * [NotificationsAllowedSource], [ExactAlarmsAllowedSource], `PowerManager`,
 * [ProcessHost.onPermissionResult], and `Application.ActivityLifecycleCallbacks`.
 */
internal class AndroidPermissions(
    private val process: ProcessHost,
    private val context: Context,
    private val notificationsSource: NotificationsAllowedSource,
    private val exactAlarmsSource: ExactAlarmsAllowedSource,
    private val notificationListenerSource: NotificationListenerAllowedSource,
    private val assistantSource: AssistantAllowedSource,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : Permissions, AutoCloseable {
    private val lock = Any()
    private val statusSignals = LinkedHashMap<String, Signal<PermissionStatus>>()
    private val permanentlyDenied = LinkedHashSet<String>()
    private val startedActivities = ArrayList<WeakReference<Activity>>()

    @Volatile private var closed: Boolean = process.owner.isDisposed

    private val batteryOptimizationsSignal =
        externalSignal(
            initial = queryIgnoringBatteryOptimizations(context),
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    private var permissionUnsub: (() -> Unit)? = null
    private var activityCallbacks: Application.ActivityLifecycleCallbacks? = null

    init {
        if (!closed) {
            var lastForeground = process.isForeground.peek()
            runWithOwner(process.owner) {
                effect({ process.isForeground.value }) { fg, _ ->
                    val wasForeground = lastForeground
                    lastForeground = fg
                    if (fg && !wasForeground) {
                        refreshAll()
                    }
                }
                permissionUnsub = process.onPermissionResult { results ->
                    applyPermissionResults(results)
                }
            }
            val app = context.applicationContext as? Application ?: context as? Application
            if (app != null) {
                val cb =
                    object : Application.ActivityLifecycleCallbacks {
                        override fun onActivityCreated(
                            activity: Activity,
                            savedInstanceState: Bundle?,
                        ) = Unit

                        override fun onActivityPaused(activity: Activity) = Unit

                        override fun onActivitySaveInstanceState(
                            activity: Activity,
                            outState: Bundle,
                        ) = Unit

                        override fun onActivityStarted(activity: Activity) {
                            recordActivity(activity)
                        }

                        override fun onActivityResumed(activity: Activity) {
                            recordActivity(activity)
                        }

                        override fun onActivityStopped(activity: Activity) {
                            removeActivity(activity)
                        }

                        override fun onActivityDestroyed(activity: Activity) {
                            removeActivity(activity)
                        }
                    }
                app.registerActivityLifecycleCallbacks(cb)
                activityCallbacks = cb
            }
        }
    }

    override fun status(permission: String): Read<PermissionStatus> {
        require(permission.isNotBlank()) { "Permission name must not be blank" }
        return synchronized(lock) {
            statusSignals.getOrPut(permission) {
                externalSignal(
                    initial = resolveInitialStatusLocked(permission),
                    equality = Equality.Structural,
                    lane = Lane.Immediate,
                )
            }
        }
    }

    override fun special(access: SpecialAccess): Read<Boolean> =
        when (access) {
            SpecialAccess.Notifications -> notificationsSource.allowed
            SpecialAccess.ExactAlarms -> exactAlarmsSource.allowed
            SpecialAccess.IgnoreBatteryOptimizations -> batteryOptimizationsSignal
            SpecialAccess.NotificationListener -> notificationListenerSource.allowed
            SpecialAccess.AssistantRole -> assistantSource.allowed
        }

    override fun openSettings(access: SpecialAccess): Boolean {
        if (closed) return false
        if (!process.isForeground.peek()) return false
        // No resolveActivity pre-check: on Android 11+ package visibility can hide the Settings
        // app from it even though the launch works. A missing screen throws and returns false.
        val intent = buildSettingsIntent(access, context.packageName, sdkInt) ?: return false
        if (launchSettingsIntent(intent, "settings for $access")) return true
        if (access == SpecialAccess.AssistantRole) {
            return launchSettingsIntent(
                Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                "default apps settings for $access",
            )
        }
        return false
    }

    override fun openAppSettings(): Boolean {
        if (closed) return false
        if (!process.isForeground.peek()) return false
        val intent =
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null),
            )
        return launchSettingsIntent(intent, "app settings")
    }

    private fun launchSettingsIntent(intent: Intent, description: String): Boolean {
        val activity = currentForegroundActivity()
        return try {
            if (activity != null) {
                activity.startActivity(intent)
            } else {
                // ProcessHost.isForeground is true, so an Activity is already started even if
                // ProcessHost.permissions was lazily created after its onStart/onResume ran.
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
            true
        } catch (err: Exception) {
            SystemLog.warn(TAG, "Failed to open $description", err)
            false
        }
    }

    internal fun applyPermissionResults(results: Map<String, PermissionStatus>) {
        if (closed || results.isEmpty()) return
        val updates = ArrayList<Pair<Signal<PermissionStatus>, PermissionStatus>>(results.size)
        synchronized(lock) {
            for ((perm, nextStatus) in results) {
                if (nextStatus == PermissionStatus.PermanentlyDenied) {
                    permanentlyDenied += perm
                } else {
                    permanentlyDenied -= perm
                }
                val signal = statusSignals[perm]
                if (signal != null) {
                    updates += signal to nextStatus
                }
            }
        }
        for ((signal, nextStatus) in updates) {
            if (signal.peek() != nextStatus) {
                signal.value = nextStatus
            }
        }
    }

    internal fun refreshAll() {
        if (closed) return
        val trackedEntries: List<Pair<String, Signal<PermissionStatus>>>
        val rememberedPerms: List<String>
        synchronized(lock) {
            trackedEntries = statusSignals.entries.map { it.key to it.value }
            rememberedPerms = permanentlyDenied.toList()
        }

        // Clear PermanentlyDenied memory for any permission granted in Settings even before its
        // signal has been observed.
        val grantedRemembered = ArrayList<String>()
        for (perm in rememberedPerms) {
            if (isPermissionGranted(context, perm)) {
                grantedRemembered += perm
            }
        }
        if (grantedRemembered.isNotEmpty()) {
            synchronized(lock) {
                permanentlyDenied.removeAll(grantedRemembered.toSet())
            }
        }

        for ((perm, signal) in trackedEntries) {
            val granted = isPermissionGranted(context, perm)
            val next =
                synchronized(lock) {
                    if (granted) {
                        permanentlyDenied -= perm
                        PermissionStatus.Granted
                    } else if (perm in permanentlyDenied) {
                        PermissionStatus.PermanentlyDenied
                    } else {
                        PermissionStatus.Denied
                    }
                }
            if (signal.peek() != next) {
                signal.value = next
            }
        }

        val batteryIgnoring = queryIgnoringBatteryOptimizations(context)
        if (batteryOptimizationsSignal.peek() != batteryIgnoring) {
            batteryOptimizationsSignal.value = batteryIgnoring
        }
    }

    private fun resolveInitialStatusLocked(permission: String): PermissionStatus {
        val granted = isPermissionGranted(context, permission)
        return if (granted) {
            permanentlyDenied -= permission
            PermissionStatus.Granted
        } else if (permission in permanentlyDenied) {
            PermissionStatus.PermanentlyDenied
        } else {
            PermissionStatus.Denied
        }
    }

    private fun recordActivity(activity: Activity) {
        synchronized(lock) {
            startedActivities.removeAll { ref ->
                val a = ref.get()
                a == null || a === activity
            }
            startedActivities += WeakReference(activity)
        }
    }

    private fun removeActivity(activity: Activity) {
        synchronized(lock) {
            startedActivities.removeAll { ref ->
                val a = ref.get()
                a == null || a === activity
            }
        }
    }

    private fun currentForegroundActivity(): Activity? =
        synchronized(lock) {
            var i = startedActivities.size - 1
            while (i >= 0) {
                val act = startedActivities[i].get()
                if (act == null || act.isFinishing || act.isDestroyed) {
                    startedActivities.removeAt(i)
                } else {
                    return@synchronized act
                }
                i--
            }
            null
        }

    override fun close() {
        closed = true
        permissionUnsub?.invoke()
        permissionUnsub = null
        val cb = activityCallbacks
        activityCallbacks = null
        if (cb != null) {
            val app = context.applicationContext as? Application ?: context as? Application
            app?.unregisterActivityLifecycleCallbacks(cb)
        }
        synchronized(lock) {
            startedActivities.clear()
        }
    }

    internal companion object {
        private const val TAG = "CrowSystemPermissions"

        internal fun isPermissionGranted(context: Context, permission: String): Boolean =
            runCatching {
                context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
            }
            .getOrDefault(false)

        internal fun queryIgnoringBatteryOptimizations(context: Context): Boolean = runCatching {
            context
                .getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        }
            .getOrDefault(false)

        internal fun buildSettingsIntent(
            access: SpecialAccess,
            packageName: String,
            sdkInt: Int = Build.VERSION.SDK_INT,
        ): Intent? =
            when (access) {
                SpecialAccess.Notifications ->
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    }
                SpecialAccess.ExactAlarms ->
                    if (sdkInt >= 31) {
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.fromParts("package", packageName, null),
                        )
                    } else {
                        null
                    }
                SpecialAccess.IgnoreBatteryOptimizations ->
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                SpecialAccess.NotificationListener ->
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                SpecialAccess.AssistantRole ->
                    Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
            }
    }
}
