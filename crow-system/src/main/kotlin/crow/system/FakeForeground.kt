package crow.system

import crow.runtime.ProcessHost
import crow.signals.Lane
import crow.signals.Read
import crow.signals.Signal
import crow.signals.externalSignal
import crow.signals.flush
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Deterministic in-memory test double for [Foreground] (`SYSTEM.md` "Testing"), attached
 * automatically by [ProcessHost.foreground] on non-Android [ProcessHost]s such as
 * `TestProcessHost`.
 *
 * Shares the host's [TestSystemClock] (`clock`), respects [AlarmForegroundEligibility] from
 * `FakeAlarms`, runs even when `FakeNotifications.enabled` is `false`, and lets tests:
 * - toggle start allowance ([setStartAllowed]) to test [ForegroundStart.NotAllowed] fallbacks;
 * - configure declared types ([setDeclaredTypes]) to test undeclared-type errors;
 * - simulate user `Stop` taps ([stopByUser]) and platform `onTimeout` ([timeOut], [timeOutAll]);
 * - inspect active tasks, primary promotion, and live notification text and progress updates
 *   ([activeTasks], [primaryNotification], [notificationFor], [lastNotificationFor]).
 *
 * @param process The non-Android [ProcessHost] owning this fake.
 * @param initialStartAllowed Initial foreground-start allowance (defaults to `true`).
 * @param declaredTypes Foreground types treated as declared in the manifest (defaults to all
 *   [ForegroundType] entries).
 */
public class FakeForeground(
    private val process: ProcessHost,
    initialStartAllowed: Boolean = true,
    declaredTypes: Set<ForegroundType> = ForegroundType.entries.toSet(),
) : Foreground, AutoCloseable {

    /**
     * Snapshot of a currently active foreground task in [FakeForeground].
     *
     * @property id [Notification.id] of the running task.
     * @property type [ForegroundType] the task was started with.
     * @property notification Current [Notification], including any [ForegroundScope.update] edits.
     * @property stoppable Whether the task was started with `stoppable = true`.
     * @property startedAtMillis Timestamp from [TestSystemClock.nowMillis] when the task started.
     * @property isPrimary `true` if this task currently owns the reserved foreground-service
     *   notification slot (id `1`).
     */
    public data class ActiveTask(
        public val id: String,
        public val type: ForegroundType,
        public val notification: Notification,
        public val stoppable: Boolean,
        public val startedAtMillis: Long,
        public val isPrimary: Boolean,
    )

    private inner class FakeTask(
        val taskId: Long,
        val type: ForegroundType,
        initialNotification: Notification,
        val stoppable: Boolean,
        val startedAtMillis: Long,
    ) : InternalForegroundHandle {
        val stateSignal: Signal<ForegroundState> =
            externalSignal(ForegroundState.Running, lane = Lane.Immediate)
        val completion = CompletableDeferred<ForegroundState>()
        var currentNotification: Notification = initialNotification
        var job: Job? = null
        var finalized: Boolean = false

        override val result: Read<ForegroundState>
            get() = stateSignal

        override fun cancel() {
            cancelTask(this, ForegroundState.Cancelled)
        }

        override suspend fun awaitCompletion(): ForegroundState = completion.await()
    }

    private val lock = Any()
    private val nextTaskId = AtomicLong(1L)
    private val tasks = LinkedHashMap<Long, FakeTask>()
    private val lastNotifications = LinkedHashMap<String, Notification>()
    private var startAllowed: Boolean = initialStartAllowed
    private var allowedTypes: Set<ForegroundType> = declaredTypes.toSet()
    private var closed: Boolean = false

    /** Shared [TestSystemClock] attached to this [ProcessHost]. */
    public val clock: TestSystemClock = process.systemClock

    /** Snapshot of currently running foreground tasks in start order (first is primary). */
    public val activeTasks: List<ActiveTask>
        get() =
            synchronized(lock) {
                tasks.values.mapIndexed { idx, task ->
                    ActiveTask(
                        id = task.currentNotification.id,
                        type = task.type,
                        notification = task.currentNotification,
                        stoppable = task.stoppable,
                        startedAtMillis = task.startedAtMillis,
                        isPrimary = idx == 0,
                    )
                }
            }

    /** Current notification owned by the primary foreground task, or `null` when idle. */
    public val primaryNotification: Notification?
        get() = synchronized(lock) { tasks.values.firstOrNull()?.currentNotification }

    /**
     * Current notification for the active foreground task with [Notification.id] == [id], or `null`
     * if no active task has that id.
     */
    public fun notificationFor(id: String): Notification? =
        synchronized(lock) {
            tasks.values.firstOrNull { it.currentNotification.id == id }?.currentNotification
        }

    /**
     * Last notification seen for [id] (including its latest [ForegroundScope.update] text and
     * progress), even after the task has finished, or `null` if [id] has never started.
     */
    public fun lastNotificationFor(id: String): Notification? =
        synchronized(lock) {
            lastNotifications[id]
        }

    /**
     * Controls whether subsequent [start] / [run] calls are allowed or return
     * [ForegroundStart.NotAllowed] / [ForegroundResult.NotAllowed].
     */
    public fun setStartAllowed(allowed: Boolean) {
        synchronized(lock) {
            startAllowed = allowed
        }
    }

    /**
     * Sets which [ForegroundType]s are treated as declared in the app manifest. Calling [start]
     * with a type outside [types] throws [IllegalStateException] immediately.
     */
    public fun setDeclaredTypes(types: Set<ForegroundType>) {
        synchronized(lock) {
            allowedTypes = types.toSet()
        }
    }

    /**
     * Simulates the user tapping the `Stop` notification action on the active task with [id].
     *
     * Cancels the task cleanly with [ForegroundState.Cancelled] and returns `true`, or returns
     * `false` if no active task with [id] is running.
     *
     * @throws IllegalStateException if the active task was started with `stoppable = false`.
     */
    public fun stopByUser(id: String): Boolean {
        val task =
            synchronized(lock) {
                val found =
                    tasks.values.firstOrNull { it.currentNotification.id == id } ?: return false
                check(found.stoppable) {
                    "Foreground task '$id' was not started with stoppable = true and has no Stop action"
                }
                found
            }
        cancelTask(task, ForegroundState.Cancelled)
        return true
    }

    /**
     * Simulates Android timing out the active task with [id], transitioning its state to
     * [ForegroundState.TimedOut] and cancelling its coroutine. Returns `true` if a matching active
     * task was timed out, `false` otherwise.
     */
    public fun timeOut(id: String): Boolean {
        val task =
            synchronized(lock) {
                tasks.values.firstOrNull { it.currentNotification.id == id } ?: return false
            }
        cancelTask(task, ForegroundState.TimedOut)
        return true
    }

    /**
     * Simulates Android 15+ `Service.onTimeout(startId, fgsType)` for [type], cancelling every
     * active task of [type] with [ForegroundState.TimedOut] and returning the number cancelled.
     */
    public fun timeOut(type: ForegroundType): Int {
        val matching =
            synchronized(lock) {
                tasks.values.filter { it.type == type }
            }
        for (task in matching) {
            cancelTask(task, ForegroundState.TimedOut)
        }
        return matching.size
    }

    /**
     * Simulates Android 14 `Service.onTimeout(startId)`, cancelling every active task with
     * [ForegroundState.TimedOut] and returning the number cancelled.
     */
    public fun timeOutAll(): Int {
        val all = synchronized(lock) { tasks.values.toList() }
        for (task in all) {
            cancelTask(task, ForegroundState.TimedOut)
        }
        return all.size
    }

    override fun start(
        type: ForegroundType,
        notification: Notification,
        stoppable: Boolean,
        block: suspend (ForegroundScope) -> Unit,
    ): ForegroundStart {
        synchronized(lock) {
            check(type in allowedTypes) {
                "ForegroundType.${type.name} ('${type.manifestName}') is not declared on " +
                    "CrowForegroundService (declared=$allowedTypes)."
            }
        }

        if (AlarmForegroundEligibility.current() == false) {
            return ForegroundStart.NotAllowed
        }

        val task =
            synchronized(lock) {
                if (closed || !startAllowed) return ForegroundStart.NotAllowed
                val taskId = nextTaskId.getAndIncrement()
                FakeTask(
                        taskId = taskId,
                        type = type,
                        initialNotification = notification,
                        stoppable = stoppable,
                        startedAtMillis = clock.nowMillis,
                    )
                    .also {
                        tasks[taskId] = it
                        lastNotifications[notification.id] = notification
                    }
            }

        val scope =
            object : ForegroundScope {
                override fun update(text: String?, progress: Int?) {
                    if (text == null && progress == null) return
                    synchronized(lock) {
                        if (task.finalized || tasks[task.taskId] !== task) return
                        val updated =
                            applyForegroundUpdate(task.currentNotification, text, progress)
                        task.currentNotification = updated
                        lastNotifications[updated.id] = updated
                    }
                }
            }

        val job =
            process.systemScope.launch {
                try {
                    block(scope)
                    finalizeTask(task, ForegroundState.Done)
                } catch (ce: CancellationException) {
                    finalizeTask(task, ForegroundState.Cancelled)
                    throw ce
                } catch (t: Throwable) {
                    SystemLog.error(
                        TAG,
                        "Foreground task '${notification.id}' ($type) failed with an uncaught exception.",
                        t,
                    )
                    finalizeTask(task, ForegroundState.Done)
                }
            }
        synchronized(lock) {
            task.job = job
            if (task.finalized) {
                job.cancel()
            }
        }
        job.invokeOnCompletion {
            finalizeTask(task, ForegroundState.Cancelled)
        }

        return ForegroundStart.Started(task)
    }

    override suspend fun run(
        type: ForegroundType,
        notification: Notification,
        stoppable: Boolean,
        block: suspend (ForegroundScope) -> Unit,
    ): ForegroundResult = runForegroundTask(type, notification, stoppable, block)

    override fun close() {
        val active =
            synchronized(lock) {
                if (closed) return
                closed = true
                tasks.values.toList().also { tasks.clear() }
            }
        for (task in active) {
            if (!task.finalized) {
                task.finalized = true
                task.stateSignal.value = ForegroundState.Cancelled
                task.completion.complete(ForegroundState.Cancelled)
                task.job?.cancel()
            }
        }
        flush()
    }

    private fun cancelTask(task: FakeTask, terminalState: ForegroundState) {
        val jobToCancel = synchronized(lock) { task.job }
        finalizeTask(task, terminalState)
        jobToCancel?.cancel()
    }

    private fun finalizeTask(task: FakeTask, terminalState: ForegroundState) {
        synchronized(lock) {
            if (task.finalized) return
            task.finalized = true
            tasks.remove(task.taskId)
        }
        task.stateSignal.value = terminalState
        task.completion.complete(terminalState)
        flush()
    }

    private companion object {
        const val TAG: String = "CrowSystem"
    }
}
