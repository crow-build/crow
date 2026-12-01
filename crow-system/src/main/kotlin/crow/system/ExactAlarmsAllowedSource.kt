package crow.system

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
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
 * [ProcessKey] attaching the single shared [ExactAlarmsAllowedSource] per [ProcessHost].
 *
 * Shared by `ProcessHost.permissions.special(SpecialAccess.ExactAlarms)` (S6) and
 * `ProcessHost.alarms.exactAllowed` (S4) so both expose the exact same [Read] signal instance and
 * never drift (`SYSTEM.md` §5).
 */
internal val ExactAlarmsAllowedSourceKey: ProcessKey<ExactAlarmsAllowedSource> =
    ProcessKey("crow.system.exactAlarmsAllowed")

/**
 * Shared process-scoped reactive source for whether the app can schedule exact alarms
 * (`AlarmManager.canScheduleExactAlarms()` on API 31+, always `true` below API 31, controllable in
 * fakes).
 *
 * On Android API 31+:
 * - Initialized from `AlarmManager.canScheduleExactAlarms()`.
 * - Refreshes whenever [ProcessHost.isForeground] returns to `true` (user returned from Settings).
 * - Refreshes on `AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` broadcasts.
 *
 * On Android below API 31, exact alarms require no special access so [allowed] is always `true`. On
 * non-Android hosts (`context == null`, such as `TestProcessHost`), defaults to `true` and is
 * updated directly via [set] by `FakePermissions` and `FakeAlarms`.
 */
internal class ExactAlarmsAllowedSource(
    process: ProcessHost,
    private val context: Context?,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : AutoCloseable {
    @Volatile private var closed: Boolean = process.owner.isDisposed

    private val allowedSignal =
        externalSignal(
            initial = if (context != null) queryAndroidAllowed(context, sdkInt) else true,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    private var stateReceiver: BroadcastReceiver? = null

    /** Reactive signal for whether exact alarms are currently allowed. */
    internal val allowed: Read<Boolean>
        get() = allowedSignal

    init {
        val ctx = context
        if (ctx != null && sdkInt >= 31 && !closed) {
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
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (closed) return
                        if (
                            intent?.action ==
                                AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
                        ) {
                            refresh(flushAfter = true)
                        }
                    }
                }
            val filter =
                IntentFilter(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)
            runCatching {
                if (sdkInt >= 33) {
                    ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    ctx.registerReceiver(receiver, filter)
                }
                stateReceiver = receiver
            }
                .onFailure { err ->
                    SystemLog.warn(TAG, "Failed to register exact-alarm state receiver", err)
                }
        }
    }

    /**
     * Re-queries Android's `AlarmManager.canScheduleExactAlarms()` on API 31+ (always `true` below
     * API 31) and updates [allowed]. No-ops on non-Android hosts or after [close].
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

    /** Directly sets [allowed] (used by `FakePermissions` and `FakeAlarms` in tests). */
    internal fun set(allowed: Boolean) {
        if (closed) return
        allowedSignal.value = allowed
    }

    override fun close() {
        closed = true
        val receiver = stateReceiver
        stateReceiver = null
        val ctx = context
        if (receiver != null && ctx != null) {
            runCatching { ctx.unregisterReceiver(receiver) }
        }
    }

    internal companion object {
        private const val TAG = "CrowSystemPermissions"

        internal fun queryAndroidAllowed(
            context: Context,
            sdkInt: Int = Build.VERSION.SDK_INT,
        ): Boolean {
            if (sdkInt < 31) return true
            return runCatching {
                    context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms()
                        ?: false
                }
                .getOrDefault(false)
        }
    }
}

/**
 * Returns the shared [ExactAlarmsAllowedSource] for this [ProcessHost], creating it lazily via
 * [ExactAlarmsAllowedSourceKey].
 */
internal val ProcessHost.exactAlarmsAllowedSource: ExactAlarmsAllowedSource
    get() =
        getOrPut(ExactAlarmsAllowedSourceKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            ExactAlarmsAllowedSource(this, ctx)
        }
