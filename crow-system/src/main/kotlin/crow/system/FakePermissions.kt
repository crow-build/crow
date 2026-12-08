package crow.system

import crow.runtime.PermissionStatus
import crow.runtime.ProcessHost
import crow.runtime.onPermissionResult
import crow.runtime.reportPermissionResult
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.Signal
import crow.signals.externalSignal
import crow.signals.runWithOwner

/**
 * Deterministic test double for [Permissions] (`SYSTEM.md` "Testing").
 *
 * Automatically installed by [ProcessHost.permissions] on any non-Android [ProcessHost] (such as
 * `TestProcessHost`), and also constructible standalone (`FakePermissions()`) or pre-installed via
 * `TestProcessHost.put(PermissionsProcessKey, FakePermissions(process))`.
 *
 * Defaults:
 * - Runtime permissions default to [PermissionStatus.Denied].
 * - [SpecialAccess.Notifications] and [SpecialAccess.ExactAlarms] default to `true` (and share the
 *   same underlying process signal sources as `FakeNotifications` and `FakeAlarms` when bound to a
 *   [ProcessHost]).
 * - [SpecialAccess.IgnoreBatteryOptimizations] and [SpecialAccess.NotificationListener] default to
 *   `false` ([SpecialAccess.NotificationListener] shares the same underlying process signal source
 *   as [FakeNotificationListener] when bound to a [ProcessHost]).
 * - [canOpenSettings] defaults to `true`; [openSettings] also returns `false` while the bound
 *   [ProcessHost.isForeground] is `false`, matching Android background-launch restrictions.
 *
 * @param process Optional [ProcessHost] to bind to for [ProcessHost.onPermissionResult],
 *   [ProcessHost.isForeground], and shared notification/exact-alarm signals.
 */
public class FakePermissions(private val process: ProcessHost? = null) :
    Permissions, AutoCloseable {

    private val notificationsSource: NotificationsAllowedSource? =
        process?.notificationsAllowedSource
    private val exactAlarmsSource: ExactAlarmsAllowedSource? = process?.exactAlarmsAllowedSource
    private val notificationListenerSource: NotificationListenerAllowedSource? =
        process?.notificationListenerAllowedSource
    private val assistantSource: AssistantAllowedSource? = process?.assistantAllowedSource

    private val lock = Any()
    private val statuses = LinkedHashMap<String, PermissionStatus>()
    private val statusSignals = LinkedHashMap<String, Signal<PermissionStatus>>()
    private val openedHistory = ArrayList<SpecialAccess>()
    private var appSettingsOpenedCount: Int = 0

    private val fallbackNotificationsSignal =
        externalSignal(
            initial = true,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )
    private val fallbackExactAlarmsSignal =
        externalSignal(
            initial = true,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )
    private val batteryOptimizationsSignal =
        externalSignal(
            initial = false,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )
    private val fallbackNotificationListenerSignal =
        externalSignal(
            initial = false,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )
    private val fallbackAssistantSignal =
        externalSignal(
            initial = false,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    private var permissionUnsub: (() -> Unit)? = null

    /**
     * Controls whether [openSettings] and [openAppSettings] succeed when the process is in the
     * foreground. Set to `false` to simulate missing Settings handlers or blocked launches.
     */
    public var canOpenSettings: Boolean = true

    /** Ordered snapshot of every [SpecialAccess] screen successfully opened via [openSettings]. */
    public val openedSettings: List<SpecialAccess>
        get() = synchronized(lock) { openedHistory.toList() }

    /** Most recent [SpecialAccess] screen opened via [openSettings], or `null` if none. */
    public val lastOpenedSettings: SpecialAccess?
        get() = synchronized(lock) { openedHistory.lastOrNull() }

    /** Number of times [openAppSettings] succeeded. */
    public val appSettingsOpenCount: Int
        get() = synchronized(lock) { appSettingsOpenedCount }

    init {
        if (process != null && !process.owner.isDisposed) {
            runWithOwner(process.owner) {
                permissionUnsub = process.onPermissionResult { results ->
                    applyResults(results)
                }
            }
        }
    }

    /**
     * Sets the current [PermissionStatus] for [permission], updating any active [status] signal
     * immediately.
     *
     * @throws IllegalArgumentException if [permission] is blank.
     */
    public fun setStatus(permission: String, status: PermissionStatus) {
        require(permission.isNotBlank()) { "Permission name must not be blank" }
        val signal =
            synchronized(lock) {
                statuses[permission] = status
                statusSignals[permission]
            }
        if (signal != null && signal.peek() != status) {
            signal.value = status
        }
    }

    /**
     * Delivers a single runtime permission prompt result for [permission].
     *
     * When bound to a [ProcessHost], dispatches through [ProcessHost.reportPermissionResult] so
     * every [ProcessHost.onPermissionResult] observer (including this fake) observes the exact same
     * hook path used by `AndroidAppHost` and `TestAppHost`.
     *
     * @throws IllegalArgumentException if [permission] is blank.
     */
    public fun deliverPermissionResult(permission: String, status: PermissionStatus) {
        require(permission.isNotBlank()) { "Permission name must not be blank" }
        deliverPermissionResult(mapOf(permission to status))
    }

    /**
     * Delivers a batch of runtime permission prompt [results].
     *
     * When bound to a [ProcessHost], dispatches through [ProcessHost.reportPermissionResult]; when
     * standalone, applies [results] directly.
     *
     * @throws IllegalArgumentException if any key in [results] is blank.
     */
    public fun deliverPermissionResult(results: Map<String, PermissionStatus>) {
        if (results.isEmpty()) return
        for (perm in results.keys) {
            require(perm.isNotBlank()) { "Permission name must not be blank" }
        }
        val host = process
        if (host != null) {
            host.reportPermissionResult(results)
        } else {
            applyResults(results)
        }
    }

    /**
     * Sets whether [access] is allowed, updating [special] reactively (and updating the shared
     * `notifications.enabled` / `alarms.exactAllowed` signals when bound to a [ProcessHost]).
     */
    public fun setSpecialAccess(access: SpecialAccess, allowed: Boolean) {
        when (access) {
            SpecialAccess.Notifications -> {
                val src = notificationsSource
                if (src != null) src.set(allowed) else fallbackNotificationsSignal.value = allowed
            }
            SpecialAccess.ExactAlarms -> {
                val src = exactAlarmsSource
                if (src != null) src.set(allowed) else fallbackExactAlarmsSignal.value = allowed
            }
            SpecialAccess.IgnoreBatteryOptimizations -> {
                batteryOptimizationsSignal.value = allowed
            }
            SpecialAccess.NotificationListener -> {
                val src = notificationListenerSource
                if (src != null) {
                    src.set(allowed)
                } else {
                    fallbackNotificationListenerSignal.value = allowed
                }
            }
            SpecialAccess.AssistantRole -> {
                val src = assistantSource
                if (src != null) {
                    src.set(allowed)
                } else {
                    fallbackAssistantSignal.value = allowed
                }
            }
        }
    }

    /** Clears [openedSettings], resets [lastOpenedSettings] to `null`, and zeroes [appSettingsOpenCount]. */
    public fun clearOpenedSettings() {
        synchronized(lock) {
            openedHistory.clear()
            appSettingsOpenedCount = 0
        }
    }

    override fun status(permission: String): Read<PermissionStatus> {
        require(permission.isNotBlank()) { "Permission name must not be blank" }
        return synchronized(lock) {
            statusSignals.getOrPut(permission) {
                val initial = statuses[permission] ?: PermissionStatus.Denied
                externalSignal(
                    initial = initial,
                    equality = Equality.Structural,
                    lane = Lane.Immediate,
                )
            }
        }
    }

    override fun special(access: SpecialAccess): Read<Boolean> =
        when (access) {
            SpecialAccess.Notifications ->
                notificationsSource?.allowed ?: fallbackNotificationsSignal
            SpecialAccess.ExactAlarms -> exactAlarmsSource?.allowed ?: fallbackExactAlarmsSignal
            SpecialAccess.IgnoreBatteryOptimizations -> batteryOptimizationsSignal
            SpecialAccess.NotificationListener ->
                notificationListenerSource?.allowed ?: fallbackNotificationListenerSignal
            SpecialAccess.AssistantRole ->
                assistantSource?.allowed ?: fallbackAssistantSignal
        }

    override fun openSettings(access: SpecialAccess): Boolean {
        if (!canOpenSettings) return false
        if (process != null && !process.isForeground.peek()) return false
        synchronized(lock) {
            openedHistory += access
        }
        return true
    }

    override fun openAppSettings(): Boolean {
        if (!canOpenSettings) return false
        if (process != null && !process.isForeground.peek()) return false
        synchronized(lock) {
            appSettingsOpenedCount++
        }
        return true
    }

    override fun close() {
        permissionUnsub?.invoke()
        permissionUnsub = null
    }

    private fun applyResults(results: Map<String, PermissionStatus>) {
        val updates = ArrayList<Pair<Signal<PermissionStatus>, PermissionStatus>>(results.size)
        synchronized(lock) {
            for ((perm, nextStatus) in results) {
                statuses[perm] = nextStatus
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
}
