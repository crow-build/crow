package crow.system

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.runtime.onPermissionResult
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.runWithOwner
import crow.ui.node.androidContext

/**
 * [ProcessKey] attaching the single shared [NotificationsAllowedSource] per [ProcessHost].
 *
 * Shared by `ProcessHost.permissions.special(SpecialAccess.Notifications)` (S6) and
 * `ProcessHost.notifications.enabled` (S2) so both expose the exact same [Read] signal instance and
 * never drift (`SYSTEM.md` §5).
 */
internal val NotificationsAllowedSourceKey: ProcessKey<NotificationsAllowedSource> =
    ProcessKey("crow.system.notificationsAllowed")

/**
 * Shared process-scoped reactive source for whether the app is allowed to post notifications
 * (`NotificationManager.areNotificationsEnabled()` on Android, controllable in fakes).
 *
 * On Android:
 * - Initialized from `NotificationManager.areNotificationsEnabled()`.
 * - Refreshes whenever [ProcessHost.isForeground] returns to `true` (user changed the app-level
 *   switch in Settings).
 * - Refreshes immediately when `android.permission.POST_NOTIFICATIONS` arrives via
 *   [ProcessHost.onPermissionResult] (Android 13+ runtime prompt closes without stopping the
 *   Activity).
 * - Refreshes on `NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED` broadcasts on API 28+.
 *
 * On non-Android hosts (`context == null`, such as `TestProcessHost`), defaults to `true` and is
 * updated directly via [set] by `FakePermissions` and `FakeNotifications`.
 */
internal class NotificationsAllowedSource(
    process: ProcessHost,
    private val context: Context?,
    sdkInt: Int = Build.VERSION.SDK_INT,
) : AutoCloseable {
    @Volatile private var closed: Boolean = process.owner.isDisposed

    private val allowedSignal =
        externalSignal(
            initial = if (context != null) queryAndroidAllowed(context) else true,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    private var permissionUnsub: (() -> Unit)? = null
    private var blockStateReceiver: BroadcastReceiver? = null

    /** Reactive signal for whether app-level notifications are currently enabled. */
    internal val allowed: Read<Boolean>
        get() = allowedSignal

    init {
        val ctx = context
        if (ctx != null && !closed) {
            var lastForeground = process.isForeground.peek()
            runWithOwner(process.owner) {
                effect({ process.isForeground.value }) { fg, _ ->
                    val wasForeground = lastForeground
                    lastForeground = fg
                    if (fg && !wasForeground) {
                        refresh()
                    }
                }
                permissionUnsub = process.onPermissionResult { results ->
                    if (!closed && POST_NOTIFICATIONS_PERMISSION in results) {
                        refresh()
                    }
                }
            }
            if (sdkInt >= 28) {
                val receiver =
                    object : BroadcastReceiver() {
                        override fun onReceive(context: Context?, intent: Intent?) {
                            if (closed) return
                            if (
                                intent?.action == NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED
                            ) {
                                refresh(flushAfter = true)
                            }
                        }
                    }
                val filter = IntentFilter(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                runCatching {
                    if (sdkInt >= 33) {
                        ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                    } else {
                        @Suppress("UnspecifiedRegisterReceiverFlag")
                        ctx.registerReceiver(receiver, filter)
                    }
                    blockStateReceiver = receiver
                }
                    .onFailure { err ->
                        SystemLog.warn(
                            TAG,
                            "Failed to register notification block-state receiver",
                            err,
                        )
                    }
            }
        }
    }

    /**
     * Re-queries Android's `NotificationManager.areNotificationsEnabled()` and updates [allowed].
     * No-ops on non-Android hosts or after [close].
     */
    internal fun refresh(flushAfter: Boolean = false): Boolean {
        val ctx = context ?: return allowedSignal.peek()
        if (closed) return allowedSignal.peek()
        val next = queryAndroidAllowed(ctx)
        if (allowedSignal.peek() != next) {
            allowedSignal.value = next
            if (flushAfter) flush()
        }
        return next
    }

    /** Directly sets [allowed] (used by `FakePermissions` and `FakeNotifications` in tests). */
    internal fun set(enabled: Boolean) {
        if (closed) return
        allowedSignal.value = enabled
    }

    override fun close() {
        closed = true
        permissionUnsub?.invoke()
        permissionUnsub = null
        val receiver = blockStateReceiver
        blockStateReceiver = null
        val ctx = context
        if (receiver != null && ctx != null) {
            runCatching { ctx.unregisterReceiver(receiver) }
        }
    }

    internal companion object {
        private const val TAG = "CrowSystemPermissions"
        internal const val POST_NOTIFICATIONS_PERMISSION = "android.permission.POST_NOTIFICATIONS"

        /**
         * Notifications are allowed when, on API 33+, `POST_NOTIFICATIONS` is granted, and the
         * app-level switch is on. One definition for `notifications.enabled` and
         * `SpecialAccess.Notifications`.
         */
        internal fun queryAndroidAllowed(context: Context): Boolean = runCatching {
            if (
                Build.VERSION.SDK_INT >= 33 &&
                    context.checkSelfPermission(POST_NOTIFICATIONS_PERMISSION) !=
                        PackageManager.PERMISSION_GRANTED
            ) {
                return@runCatching false
            }
            context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled()
                ?: false
        }
            .getOrDefault(false)
    }
}

/**
 * Returns the shared [NotificationsAllowedSource] for this [ProcessHost], creating it lazily via
 * [NotificationsAllowedSourceKey].
 */
internal val ProcessHost.notificationsAllowedSource: NotificationsAllowedSource
    get() =
        getOrPut(NotificationsAllowedSourceKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            NotificationsAllowedSource(this, ctx)
        }
