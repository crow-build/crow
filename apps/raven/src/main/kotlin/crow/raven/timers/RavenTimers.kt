package crow.raven.timers

import crow.agent.AgentClock
import crow.agent.AgentTimer
import crow.agent.SystemAgentClock
import crow.agent.TimerStore
import crow.agent.android.AgentHost
import crow.agent.android.AndroidTimerScheduler
import crow.runtime.ProcessHost
import crow.signals.Read
import crow.system.SpecialAccess
import crow.system.alarms
import crow.system.permissions
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * Process-scoped timer coordinator for Raven (`RAVEN-R6.md` §4).
 *
 * Owns [AndroidTimerScheduler] over the shared [TimerStore] and [AgentHost], registers alarm and
 * work handlers at process start, and immediately calls [AndroidTimerScheduler.rearmAll] so
 * persisted timers are reconciled even on cold background starts.
 */
public class RavenTimers(
    private val process: ProcessHost,
    private val store: TimerStore,
    host: AgentHost,
    scope: CoroutineScope = process.owner.coroutineScope,
    io: CoroutineContext = Dispatchers.IO,
    clock: AgentClock = SystemAgentClock,
) : AutoCloseable {
    /** Underlying process-scoped Android timer scheduler. */
    public val scheduler: AndroidTimerScheduler =
        AndroidTimerScheduler(
            process = process,
            store = store,
            host = host,
            scope = scope,
            io = io,
            clock = clock,
        )

    init {
        scheduler.rearmAll()
    }

    /**
     * Reactive list of upcoming and paused timers for [ravenId], kept live from [store]'s change
     * listener without UI-thread disk I/O.
     */
    public fun timers(ravenId: String): Read<List<AgentTimer>> = scheduler.observeTimers(ravenId)

    /** Cancels [timerId] for [ravenId], removing it from [store] and cancelling its OS schedule. */
    public fun cancel(ravenId: String, timerId: String) {
        scheduler.cancel(ravenId, timerId)
    }

    /** Cancels every timer for [ravenId] off the caller thread. */
    public fun cancelAll(ravenId: String) {
        scheduler.cancelAll(ravenId)
    }

    /**
     * Synchronously cancels every timer for [ravenId] on the current I/O thread before the raven's
     * directory is deleted so `timers.json` is read and OS alarms/work are cancelled before the
     * files disappear (`RAVEN-R6.md` §§1, 4).
     */
    public fun cancelAllBeforeDelete(ravenId: String) {
        store.cancelAll(ravenId)
        scheduler.cancelAll(ravenId)
    }

    /** Reactive `true` when the OS currently allows scheduling exact alarms. */
    public val exactAlarmsAllowed: Read<Boolean>
        get() = process.alarms.exactAllowed

    /** Opens the system settings screen for exact-alarm access. */
    public fun openExactAlarmsSettings(): Boolean =
        process.permissions.openSettings(SpecialAccess.ExactAlarms)

    /** Releases scheduler listeners, thermal observers, and background dispatchers. */
    override fun close() {
        scheduler.close()
    }
}
