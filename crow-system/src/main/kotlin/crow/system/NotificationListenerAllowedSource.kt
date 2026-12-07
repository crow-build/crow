package crow.system

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.runWithOwner
import crow.ui.node.androidContext

/**
 * [ProcessKey] attaching the single shared [NotificationListenerAllowedSource] per [ProcessHost].
 *
 * Shared by `ProcessHost.permissions.special(SpecialAccess.NotificationListener)` and
 * `ProcessHost.notificationListener.connected` so both expose the exact same [Read] signal instance
 * and never drift (`RAVEN-R8.md` §3.1).
 */
internal val NotificationListenerAllowedSourceKey: ProcessKey<NotificationListenerAllowedSource> =
    ProcessKey("crow.system.notificationListenerAllowed")

/**
 * Shared process-scoped reactive source for whether this app's [CrowNotificationListenerService]
 * has Android Notification Access (`NotificationManager.isNotificationListenerAccessGranted` on API
 * 27+, `Settings.Secure` `"enabled_notification_listeners"` on API 26, and live service bind
 * callbacks; controllable in fakes).
 *
 * On Android:
 * - Initialized from the OS grant check for [CrowNotificationListenerService].
 * - Refreshes whenever [ProcessHost.isForeground] returns to `true` (user returned from Settings).
 * - Updates immediately when [CrowNotificationListenerService] connects or disconnects.
 *
 * On non-Android hosts (`context == null`, such as `TestProcessHost`), defaults to `false` and is
 * updated directly via [set] by [FakePermissions] and [FakeNotificationListener].
 */
internal class NotificationListenerAllowedSource(
    process: ProcessHost,
    private val context: Context?,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : AutoCloseable {
    @Volatile private var closed: Boolean = process.owner.isDisposed

    private val allowedSignal =
        externalSignal(
            initial = if (context != null) queryAndroidAllowed(context, sdkInt) else false,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    /** Reactive signal for whether notification listener access is currently active/granted. */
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
            }
        }
    }

    /**
     * Re-queries Android's notification listener grant state and updates [allowed]. No-ops on
     * non-Android hosts or after [close].
     */
    internal fun refresh(flushAfter: Boolean = false): Boolean {
        val ctx = context ?: return allowedSignal.peek()
        if (closed) return allowedSignal.peek()
        val next = queryAndroidAllowed(ctx, sdkInt)
        if (allowedSignal.peek() != next) {
            allowedSignal.value = next
            if (flushAfter) flush()
        }
        return next
    }

    /** Called by [AndroidNotificationListener] when [CrowNotificationListenerService] connects. */
    internal fun onServiceConnected(flushAfter: Boolean = true) {
        if (closed) return
        if (!allowedSignal.peek()) {
            allowedSignal.value = true
            if (flushAfter) flush()
        }
    }

    /**
     * Called by [AndroidNotificationListener] when [CrowNotificationListenerService] disconnects or
     * is destroyed; reconciles against the OS grant state.
     */
    internal fun onServiceDisconnected(flushAfter: Boolean = true) {
        if (closed) return
        val ctx = context
        val next = if (ctx != null) queryAndroidAllowed(ctx, sdkInt) else false
        if (allowedSignal.peek() != next) {
            allowedSignal.value = next
            if (flushAfter) flush()
        }
    }

    /** Directly sets [allowed] (used by [FakePermissions] and [FakeNotificationListener]). */
    internal fun set(allowed: Boolean) {
        if (closed) return
        if (allowedSignal.peek() != allowed) {
            allowedSignal.value = allowed
        }
    }

    override fun close() {
        closed = true
    }

    internal companion object {
        /** `Settings.Secure` key listing colon-separated enabled notification listener components. */
        internal const val ENABLED_NOTIFICATION_LISTENERS: String =
            "enabled_notification_listeners"

        internal fun listenerComponent(packageName: String): ComponentName =
            ComponentName(packageName, CrowNotificationListenerService::class.java.name)

        internal fun queryAndroidAllowed(
            context: Context,
            sdkInt: Int = Build.VERSION.SDK_INT,
        ): Boolean {
            val component = listenerComponent(context.packageName)
            if (sdkInt >= Build.VERSION_CODES.O_MR1) {
                val nm = context.getSystemService(NotificationManager::class.java)
                if (nm != null) {
                    val granted =
                        runCatching { nm.isNotificationListenerAccessGranted(component) }
                            .getOrNull()
                    if (granted != null) return granted
                }
            }
            return isEnabledInSecureSettings(context, component)
        }

        internal fun isEnabledInSecureSettings(
            context: Context,
            component: ComponentName,
        ): Boolean {
            val raw =
                runCatching {
                        Settings.Secure.getString(
                            context.contentResolver,
                            ENABLED_NOTIFICATION_LISTENERS,
                        )
                    }
                    .getOrNull()
            if (raw.isNullOrBlank()) return false
            return raw.split(':').any { token ->
                val trimmed = token.trim()
                if (trimmed.isEmpty()) return@any false
                ComponentName.unflattenFromString(trimmed) == component
            }
        }
    }
}

/**
 * Returns the shared [NotificationListenerAllowedSource] for this [ProcessHost], creating it lazily
 * via [NotificationListenerAllowedSourceKey].
 */
internal val ProcessHost.notificationListenerAllowedSource: NotificationListenerAllowedSource
    get() =
        getOrPut(NotificationListenerAllowedSourceKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            NotificationListenerAllowedSource(this, ctx)
        }
