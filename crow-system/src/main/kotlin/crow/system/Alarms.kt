package crow.system

import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Read
import crow.ui.node.androidContext
import java.time.Instant
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asContextElement

/**
 * Descriptor for a scheduled alarm passed to [Alarms.set] (`SYSTEM.md` §3).
 *
 * Each alarm is uniquely identified by [name]: setting an alarm with an existing [name] replaces
 * the previously scheduled alarm and cancels any stale in-flight delivery. Payloads are limited to
 * 8 KB of UTF-8 (`IllegalArgumentException` at construction time).
 *
 * @param name Stable unique alarm identifier used for replacement, cancellation, and the
 *   `PendingIntent` data URI (`crow-alarm://<name>`). Must not be blank.
 * @param handler Name of a handler registered via [Alarms.register] at process start. Must not be
 *   blank.
 * @param payload Arbitrary UTF-8 string passed to the handler (at most 8,192 bytes of UTF-8).
 * @param at Wall-clock instant at which the alarm should fire.
 */
public data class Alarm(
    public val name: String,
    public val handler: String,
    public val payload: String = "",
    public val at: Instant,
) {
    init {
        require(name.isNotBlank()) { "Alarm name must not be blank" }
        require(handler.isNotBlank()) { "Alarm handler name must not be blank" }
        checkPayloadSize(payload, label = "alarm payload")
    }
}

/**
 * Execution context passed as receiver to handlers registered via [Alarms.register] (`SYSTEM.md`
 * §3).
 *
 * Handlers can inspect [canStartForeground] before attempting to promote work to a foreground
 * service: Android grants a foreground-service start exemption only when a live **exact** alarm
 * fires. Inexact alarms and missed alarms replayed after `BOOT_COMPLETED`, package update, or
 * process-start reconciliation cannot start foreground work (Android 15+ forbids starting most
 * foreground-service types from `BOOT_COMPLETED`); such handlers should fall back to background
 * work (`work.enqueue(Once(expedited = true))`).
 *
 * @property canStartForeground `true` only when this invocation was triggered by a live exact alarm
 *   firing directly from `AlarmManager`; `false` for inexact alarms and missed alarms replayed
 *   during reconciliation.
 */
public class AlarmScope internal constructor(public val canStartForeground: Boolean) {
    override fun equals(other: Any?): Boolean =
        other is AlarmScope && canStartForeground == other.canStartForeground

    override fun hashCode(): Int = canStartForeground.hashCode()

    override fun toString(): String = "AlarmScope(canStartForeground=$canStartForeground)"
}

/**
 * Process-scoped alarm scheduling capability (`SYSTEM.md` §3).
 *
 * Obtain via [ProcessHost.alarms]. Register named handlers once at process start (inside your
 * `@CrowApplication` or process entry) before scheduling alarms, because Android can kill the
 * process and recreate it later to deliver an alarm.
 *
 * Alarms are backed by `AlarmManager` and a persisted table in `noBackupFilesDir`, reconciled on
 * process start, `BOOT_COMPLETED`, and `MY_PACKAGE_REPLACED`. Direct boot is intentionally out of
 * scope (`directBootAware="false"`): after a reboot, alarms resume at the first user unlock.
 * Android caps an app at roughly 500 simultaneously scheduled alarms.
 */
public interface Alarms {
    /**
     * Reactive `true` when the app is currently allowed to schedule exact alarms
     * (`AlarmManager.canScheduleExactAlarms()` on API 31+, always `true` below API 31).
     *
     * Refreshes on `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` (sent on grant) and when
     * the app returns to the foreground.
     */
    public val exactAllowed: Read<Boolean>

    /**
     * Registers a named suspending alarm [handler] under [name].
     *
     * **Threading:** [handler] starts on `Dispatchers.Crow` (the reactive graph / UI thread) so it
     * may write signals directly. Move any disk, network, or heavy CPU work to `Dispatchers.IO` or
     * `Dispatchers.Default` to avoid dropping frames — blocking calls also cannot be interrupted by
     * the 9-second receiver timeout budget.
     *
     * **Lifetime & guarantees:** Call once at process start (inside `@CrowApplication` / process
     * entry). Registering the same [name] twice throws [IllegalArgumentException]. Each alarm fires
     * at most once per [set] within a 9-second receiver budget; longer work should hand off to
     * foreground work (only when [AlarmScope.canStartForeground] is `true`) or background work.
     */
    public fun register(name: String, handler: suspend AlarmScope.(payload: String) -> Unit)

    /**
     * Schedules or replaces the alarm identified by [Alarm.name].
     *
     * Uses `setExactAndAllowWhileIdle` when [exactAllowed] is `true` (falling back to
     * `setAndAllowWhileIdle` if `AlarmManager` throws [SecurityException] due to a just-revoked
     * grant), otherwise uses `setAndAllowWhileIdle` (which Doze can delay by roughly 9 minutes).
     * Setting an alarm never fails for lack of exact-alarm permission.
     *
     * In debug builds, throws [IllegalStateException] if [Alarm.handler] has not been registered
     * via [register] so typos fail at the call site. Android caps an app at roughly 500 alarms.
     */
    public fun set(alarm: Alarm)

    /**
     * Cancels the alarm identified by [name], removing it from both `AlarmManager` and the
     * persisted alarm table. No-op if no alarm with [name] is scheduled.
     *
     * @throws IllegalArgumentException if [name] is blank.
     */
    public fun cancel(name: String)
}

/**
 * [ProcessKey] attaching the [Alarms] capability to a [ProcessHost].
 *
 * Tests can install a pre-configured [FakeAlarms] under this key before production code reads
 * [ProcessHost.alarms].
 */
public val AlarmsProcessKey: ProcessKey<Alarms> = ProcessKey("crow.system.alarms")

/**
 * Process-scoped [Alarms] capability (`SYSTEM.md` §3).
 *
 * On an Android `CrowApplication`-backed [ProcessHost], this uses `AlarmManager`,
 * [CrowAlarmReceiver], and a persisted table in `noBackupFilesDir`. On a non-Android [ProcessHost]
 * (such as `TestProcessHost`), it automatically installs a [FakeAlarms] driven by the host's shared
 * [TestSystemClock].
 */
public val ProcessHost.alarms: Alarms
    get() =
        getOrPut(AlarmsProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) AndroidAlarms(this, ctx) else FakeAlarms(this)
        }

/**
 * Internal bridge allowing S5 (`crow-system` foreground work) to check synchronously inside
 * `process.foreground.start(...)` whether the active coroutine is running inside an alarm delivery
 * and whether that delivery is eligible to start foreground work.
 *
 * Returns `true` inside a live exact alarm delivery, `false` inside an inexact or missed/reconciled
 * alarm delivery, and `null` outside any alarm handler. Backed by [ThreadLocal.asContextElement] so
 * it follows suspending alarm handlers across dispatchers and clears automatically on completion.
 */
internal object AlarmForegroundEligibility {
    private val currentEligibility = ThreadLocal<Boolean?>()

    internal fun current(): Boolean? = currentEligibility.get()

    internal fun element(canStartForeground: Boolean): ThreadContextElement<Boolean?> =
        currentEligibility.asContextElement(value = canStartForeground)
}
