package crow.system

import android.content.pm.ServiceInfo
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Read
import crow.ui.node.androidContext
import kotlinx.coroutines.CancellationException

/**
 * Supported Android foreground-service types in `crow-system` (`SYSTEM.md` §4).
 *
 * Each type your app uses must be declared in `crow.jsonc` under `android.system.foreground.types`
 * (with `specialUseReason` whenever [SpecialUse] is listed) so `CrowSystemManifestContributor`
 * emits `CrowForegroundService`, its `android:foregroundServiceType`, and the matching
 * `FOREGROUND_SERVICE_*` permissions. Starting an undeclared type throws [IllegalStateException]
 * immediately at the call site.
 */
public enum class ForegroundType(
    internal val manifestName: String,
    internal val androidServiceTypeBit: Int,
) {
    /**
     * Long-running data transfer or synchronization (`dataSync`,
     * `FOREGROUND_SERVICE_TYPE_DATA_SYNC`).
     *
     * Capped at 6 hours per 24-hour window on Android 15+ (API 35+); when the quota is reached,
     * Android invokes `Service.onTimeout`, transitioning running `DataSync` tasks to
     * [ForegroundState.TimedOut].
     */
    DataSync(
        manifestName = "dataSync",
        androidServiceTypeBit = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    ),

    /**
     * App-specific foreground work that does not fit another platform type (`specialUse`,
     * `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`).
     *
     * Requires a non-blank `specialUseReason` in `crow.jsonc` for Google Play review.
     */
    SpecialUse(
        manifestName = "specialUse",
        androidServiceTypeBit = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
    ),

    /**
     * Media transcoding, export, or processing (`mediaProcessing`,
     * `FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING`, API 35+).
     *
     * Capped at 6 hours per 24-hour window on Android 15+; when reached, Android invokes
     * `Service.onTimeout` and transitions matching tasks to [ForegroundState.TimedOut].
     */
    MediaProcessing(
        manifestName = "mediaProcessing",
        androidServiceTypeBit = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
    ),
}

/**
 * Lifecycle state of a running or completed foreground task, observed via [ForegroundHandle.result]
 * (`SYSTEM.md` §4).
 */
public enum class ForegroundState {
    /** The foreground task is currently running. */
    Running,

    /** The task block finished without cancellation or platform timeout. */
    Done,

    /**
     * The task was cancelled cleanly via [ForegroundHandle.cancel], the notification's `Stop`
     * action (`stoppable = true`), cancellation of a [Foreground.run] caller, or process owner
     * disposal.
     */
    Cancelled,

    /**
     * Android invoked `Service.onTimeout` (for example, `dataSync` or `mediaProcessing` reaching
     * its Android 15+ daily quota), cancelling the task and stopping `CrowForegroundService`
     * immediately.
     */
    TimedOut,
}

/**
 * Terminal outcome returned by the suspending [Foreground.run] helper (`SYSTEM.md` §4).
 *
 * Unlike throwing an exception for background-start limits, [NotAllowed] is returned as a normal
 * value so callers can fall back to background work (`ProcessHost.work.enqueue`).
 */
public enum class ForegroundResult {
    /** The foreground task ran to completion. */
    Done,

    /** The task was cancelled cleanly (via `Stop` action or external cancellation). */
    Cancelled,

    /** Android timed out the foreground service type and stopped the task. */
    TimedOut,

    /** Android (or alarm foreground eligibility) refused to start the foreground service. */
    NotAllowed,
}

/**
 * Immediate result of [Foreground.start] (`SYSTEM.md` §4).
 *
 * Starting a foreground service from the background without an OS exemption is a normal condition
 * on Android 12+ and returns [NotAllowed] rather than throwing.
 */
public sealed interface ForegroundStart {
    /**
     * The foreground service start was accepted synchronously and the task is now running.
     *
     * @property handle Reactive handle for observing [ForegroundHandle.result] or cancelling the
     *   task.
     */
    public data class Started(public val handle: ForegroundHandle) : ForegroundStart

    /**
     * Starting the foreground service was refused by Android background-start restrictions or by
     * ineligible alarm context (`AlarmScope.canStartForeground == false`).
     *
     * Callers should fall back to deferred background work (for example,
     * `process.work.enqueue(Work(..., schedule = WorkSchedule.Once(expedited = true)))`).
     */
    public data object NotAllowed : ForegroundStart
}

/**
 * Control and observation handle for an active or completed foreground task started via
 * [Foreground.start] (`SYSTEM.md` §4).
 */
public interface ForegroundHandle {
    /**
     * Reactive task state, starting at [ForegroundState.Running] and transitioning once to
     * [ForegroundState.Done], [ForegroundState.Cancelled], or [ForegroundState.TimedOut].
     */
    public val result: Read<ForegroundState>

    /**
     * Requests clean cancellation of the running task, transitioning [result] to
     * [ForegroundState.Cancelled]. Idempotent no-op if the task has already finished.
     */
    public fun cancel()
}

/**
 * Scope passed to a foreground task block so it can update its live notification text and progress
 * (`SYSTEM.md` §4).
 */
public interface ForegroundScope {
    /**
     * Updates the running task's notification [text] and/or determinate [progress] in place with
     * `onlyAlertOnce = true` so updates never buzz or alert repeatedly.
     *
     * When [progress] is supplied on a notification already using [NotificationStyle.Progress], its
     * existing `max` is preserved and `indeterminate` is cleared; otherwise a
     * `NotificationStyle.Progress(current = progress, max = 100)` bar is applied. Calls after the
     * task has already ended are ignored.
     *
     * @param text Replacement body text, or `null` to leave the current text unchanged.
     * @param progress Non-negative progress value, or `null` to leave progress unchanged.
     * @throws IllegalArgumentException if [progress] is negative.
     */
    public fun update(
        text: String? = null,
        progress: Int? = null,
    )
}

/**
 * Process-scoped foreground work controller (`SYSTEM.md` §4), accessed via
 * [ProcessHost.foreground].
 *
 * Hosts every concurrent foreground task on one [CrowForegroundService] using the reserved
 * notification id `1` (no tag) for the primary task and standard tag + id `0` notifications for
 * secondary tasks, automatically promoting the next task and recomputing active foreground-service
 * types when the primary task ends.
 *
 * **Foreground-start windows:** Android 12+ refuses most starts from the background. Allowed start
 * windows include the app being in the foreground, a notification-action tap
 * (`Notifications.onAction`), and a live exact alarm firing (`AlarmScope.canStartForeground ==
 * true`). An inexact alarm or missed alarm replayed after boot/update returns
 * [ForegroundStart.NotAllowed] without attempting `startForegroundService`.
 *
 * **Stopping & process kill:** Passing `stoppable = true` attaches a `Stop` action to the
 * notification that cancels the block cleanly with [ForegroundState.Cancelled]. By contrast,
 * tapping Android 13+'s system **Active Apps → Stop** button kills the entire Linux process
 * immediately — nothing runs after that, including `finally` blocks or cleanup handlers. On Android
 * 14+, swiping the notification away dismisses the shade entry while the task keeps running.
 *
 * **Notifications disabled:** Foreground work does not gate on `Notifications.enabled` or
 * `POST_NOTIFICATIONS`; Android runs the foreground service even when notifications are denied (the
 * notification simply isn't displayed).
 */
public interface Foreground {
    /**
     * Starts a foreground task of [type] synchronously and returns immediately with
     * [ForegroundStart.Started] or [ForegroundStart.NotAllowed].
     *
     * Calls `Context.startForegroundService` synchronously inside the caller's exemption window
     * (essential for notification-action taps and exact-alarm handlers, which share a 9-second
     * receiver budget and must not block).
     *
     * **Threading:** [block] starts on `Dispatchers.Crow` inside the process's supervised scope so
     * it may write signals directly. Move blocking disk, network, or heavy CPU work to
     * `Dispatchers.IO` or `Dispatchers.Default` so the UI thread stays responsive and cancellation
     * or `onTimeout` can stop the block promptly.
     *
     * **Stopping:** When [stoppable] is `true`, a `Stop` notification action is added that cancels
     * [block] cleanly with [ForegroundState.Cancelled]. Note that Android 13+'s system Active Apps
     * "Stop" button kills the whole process immediately; no cleanup runs after that.
     *
     * @param type Foreground service type; must be declared on [CrowForegroundService] via
     *   `android.system.foreground.types` in `crow.jsonc`.
     * @param notification Initial notification describing the task.
     * @param stoppable When `true`, attaches a `Stop` action button that cancels the task cleanly.
     * @param block Suspending work executed while the foreground service is active.
     * @throws IllegalStateException if [CrowForegroundService] or [type] is not declared in the
     *   installed app manifest.
     */
    public fun start(
        type: ForegroundType,
        notification: Notification,
        stoppable: Boolean = false,
        block: suspend (ForegroundScope) -> Unit,
    ): ForegroundStart

    /**
     * Convenience wrapper that calls [start] and suspends until the foreground task finishes,
     * returning [ForegroundResult.Done], [ForegroundResult.Cancelled], [ForegroundResult.TimedOut],
     * or [ForegroundResult.NotAllowed].
     *
     * Cancelling the coroutine calling [run] cancels the foreground task cleanly with
     * [ForegroundState.Cancelled] and rethrows the caller's [CancellationException]. If the task is
     * cancelled externally (for example, via the `Stop` notification action) while the caller stays
     * active, [run] returns [ForegroundResult.Cancelled] normally.
     *
     * Prefer [start] inside short-lived broadcast receivers (notification actions, exact alarms) so
     * you do not exceed their 9-second budget.
     *
     * @throws IllegalStateException if [CrowForegroundService] or [type] is not declared in the
     *   installed app manifest.
     */
    public suspend fun run(
        type: ForegroundType,
        notification: Notification,
        stoppable: Boolean = false,
        block: suspend (ForegroundScope) -> Unit,
    ): ForegroundResult
}

/**
 * [ProcessKey] attaching the [Foreground] capability to a [ProcessHost].
 *
 * Tests using `TestProcessHost` can pre-install a configured [FakeForeground] under this key before
 * accessing [ProcessHost.foreground], or let [ProcessHost.foreground] attach one automatically on
 * the host's shared [TestSystemClock].
 */
public val ForegroundProcessKey: ProcessKey<Foreground> = ProcessKey("crow.system.foreground")

/**
 * Process-scoped [Foreground] work capability (`SYSTEM.md` §4).
 *
 * On an Android `CrowApplication`-backed [ProcessHost], this is backed by [CrowForegroundService]
 * and platform `NotificationManager`. On a non-Android [ProcessHost] (such as `TestProcessHost`),
 * it automatically attaches a [FakeForeground] sharing the host's [TestSystemClock].
 */
public val ProcessHost.foreground: Foreground
    get() =
        getOrPut(ForegroundProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) AndroidForeground(this, ctx) else FakeForeground(this)
        }

internal interface InternalForegroundHandle : ForegroundHandle {
    suspend fun awaitCompletion(): ForegroundState
}

internal suspend fun Foreground.runForegroundTask(
    type: ForegroundType,
    notification: Notification,
    stoppable: Boolean,
    block: suspend (ForegroundScope) -> Unit,
): ForegroundResult {
    val started = start(type, notification, stoppable, block)
    val handle =
        when (started) {
            ForegroundStart.NotAllowed -> return ForegroundResult.NotAllowed
            is ForegroundStart.Started -> started.handle
        }
    val terminal =
        try {
            when (handle) {
                is InternalForegroundHandle -> handle.awaitCompletion()
                else -> handle.result.peek()
            }
        } catch (ce: CancellationException) {
            handle.cancel()
            throw ce
        }
    return when (terminal) {
        ForegroundState.Done -> ForegroundResult.Done
        ForegroundState.Cancelled -> ForegroundResult.Cancelled
        ForegroundState.TimedOut -> ForegroundResult.TimedOut
        ForegroundState.Running -> ForegroundResult.Done
    }
}

internal fun applyForegroundUpdate(
    current: Notification,
    text: String?,
    progress: Int?,
): Notification {
    if (progress != null) {
        require(progress >= 0) { "Foreground progress must be non-negative: $progress" }
    }
    if (text == null && progress == null) return current
    val updatedStyle =
        if (progress != null) {
            when (val style = current.style) {
                is NotificationStyle.Progress ->
                    style.copy(current = progress, indeterminate = false)
                else ->
                    NotificationStyle.Progress(current = progress, max = 100, indeterminate = false)
            }
        } else {
            current.style
        }
    return current.copy(
        text = text ?: current.text,
        style = updatedStyle,
        onlyAlertOnce = true,
    )
}
