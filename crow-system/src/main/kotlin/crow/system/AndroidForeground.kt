package crow.system

import android.app.Notification as AndroidNotification
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import crow.runtime.ProcessHost
import crow.signals.Lane
import crow.signals.Read
import crow.signals.Signal
import crow.signals.externalSignal
import crow.signals.flush
import crow.ui.node.crowProcessHost
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Internal seam around `Context.startForegroundService` so unit/Robolectric tests can
 * deterministically inject `ForegroundServiceStartNotAllowedException` or `IllegalStateException`.
 */
internal fun interface ForegroundServiceStarter {
    fun startForegroundService(context: Context, intent: Intent)
}

internal object PlatformForegroundServiceStarter : ForegroundServiceStarter {
    override fun startForegroundService(context: Context, intent: Intent) {
        context.startForegroundService(intent)
    }
}

/**
 * Manifest-declared non-exported [Service] hosting every concurrent foreground task started via
 * [ProcessHost.foreground] (`SYSTEM.md` §4).
 *
 * This service is **never** declared in `crow-system`'s library manifest; instead,
 * `CrowSystemManifestContributor` emits it (with `android:exported="false"`, the declared
 * `android:foregroundServiceType`, matching `FOREGROUND_SERVICE_*` permissions, and any
 * `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property) when the app configures `android.system.foreground`
 * in `crow.jsonc`.
 *
 * Public solely so Android can instantiate it from the generated manifest; apps do not start or
 * bind to this service directly. Always calls `startForeground` in [onStartCommand] (even when the
 * triggering task already finished) and returns [START_NOT_STICKY]. Both [onTimeout] overloads (API
 * 34 and API 35+) cancel matching tasks with [ForegroundState.TimedOut] and stop the service
 * immediately.
 */
public class CrowForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val processHost = applicationContext?.crowProcessHost ?: this.crowProcessHost
        if (processHost == null) {
            SystemLog.error(
                TAG,
                "CrowForegroundService started without a CrowApplication. Add @CrowApplication " +
                    "or @CrowApp(process = ...) so crow-system has a ProcessHost.",
            )
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val androidForeground = processHost.foreground as? AndroidForeground
        if (androidForeground == null) {
            SystemLog.error(
                TAG,
                "CrowForegroundService started while ProcessHost.foreground is not backed by AndroidForeground.",
            )
            stopSelf(startId)
            return START_NOT_STICKY
        }

        androidForeground.onServiceStartCommand(this, intent, startId)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        handleTimeout(startId = startId, fgsType = null)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleTimeout(startId = startId, fgsType = fgsType)
    }

    override fun onDestroy() {
        val processHost = applicationContext?.crowProcessHost ?: this.crowProcessHost
        val androidForeground = processHost?.get(ForegroundProcessKey) as? AndroidForeground
        androidForeground?.onServiceDestroyed(this)
        super.onDestroy()
    }

    internal fun promoteForeground(
        notification: AndroidNotification,
        typeMask: Int,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ) {
        val effectiveMask = effectiveForegroundTypeMask(typeMask, sdkInt)
        if (sdkInt >= Build.VERSION_CODES.Q && effectiveMask != 0) {
            startForegroundObserver?.invoke(FOREGROUND_NOTIFICATION_ID, notification, effectiveMask)
            startForeground(FOREGROUND_NOTIFICATION_ID, notification, effectiveMask)
        } else {
            startForegroundObserver?.invoke(FOREGROUND_NOTIFICATION_ID, notification, null)
            startForeground(FOREGROUND_NOTIFICATION_ID, notification)
        }
    }

    internal fun stopForegroundAndRemove() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun handleTimeout(startId: Int, fgsType: Int?) {
        val processHost = applicationContext?.crowProcessHost ?: this.crowProcessHost
        val androidForeground = processHost?.get(ForegroundProcessKey) as? AndroidForeground
        if (androidForeground != null) {
            androidForeground.onServiceTimeout(this, startId, fgsType)
        } else {
            runCatching { stopForegroundAndRemove() }
            stopSelf()
        }
    }

    internal companion object {
        internal const val TAG: String = "CrowSystem"

        /**
         * Reserved foreground notification id (`1`, with no tag) required because Android's
         * `Service.startForeground` rejects id `0`. Ordinary notifications use `(tag = id, id =
         * 0)`.
         */
        internal const val FOREGROUND_NOTIFICATION_ID: Int = 1

        internal const val ACTION_FOREGROUND_START: String = "crow.system.FOREGROUND_START"
        internal const val EXTRA_TASK_ID: String = "crow.system.extra.FOREGROUND_TASK_ID"

        /** Optional test observer recording every `(id, notification, effectiveTypeMask)` call. */
        @Volatile
        internal var startForegroundObserver:
            ((id: Int, notification: AndroidNotification, typeMask: Int?) -> Unit)? =
            null

        internal fun effectiveForegroundTypeMask(typeMask: Int, sdkInt: Int): Int =
            when {
                sdkInt >= 35 ->
                    typeMask and
                        (ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
                sdkInt == 34 ->
                    typeMask and
                        (ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                sdkInt >= Build.VERSION_CODES.Q ->
                    typeMask and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                else -> 0
            }
    }
}

/**
 * Android [Foreground] implementation backed by [CrowForegroundService] and platform
 * [NotificationManager] (`SYSTEM.md` §4).
 */
internal class AndroidForeground(
    private val process: ProcessHost,
    private val context: Context,
    private val serviceStarter: ForegroundServiceStarter = PlatformForegroundServiceStarter,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : Foreground, AutoCloseable {

    private val notificationManager: NotificationManager =
        checkNotNull(context.getSystemService(NotificationManager::class.java)) {
            "NotificationManager system service is unavailable"
        }

    private data class StartSnapshot(
        val taskId: Long,
        val type: ForegroundType,
        val notification: Notification,
        val stoppable: Boolean,
    )

    private inner class ManagedTask(
        val taskId: Long,
        val type: ForegroundType,
        initialNotification: Notification,
        val stoppable: Boolean,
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
    private val activeTasks = LinkedHashMap<Long, ManagedTask>()
    private val pendingStartSnapshots = HashMap<Long, StartSnapshot>()
    private var lastStartSnapshot: StartSnapshot? = null
    private var primaryTaskId: Long? = null
    private var activeService: CrowForegroundService? = null
    private var serviceInForeground: Boolean = false
    private var closed: Boolean = false

    override fun start(
        type: ForegroundType,
        notification: Notification,
        stoppable: Boolean,
        block: suspend (ForegroundScope) -> Unit,
    ): ForegroundStart {
        verifyTypeDeclared(type)
        if (notification.actions.isNotEmpty()) {
            (process.notifications as? AndroidNotifications)?.checkUserActionsRegisteredInDebug(
                notification,
                "foreground.start",
            )
        }

        if (AlarmForegroundEligibility.current() == false) {
            SystemLog.warn(
                TAG,
                "Foreground start for '${notification.id}' ($type) denied: alarm delivery is not " +
                    "eligible to start foreground work.",
            )
            return ForegroundStart.NotAllowed
        }

        val taskId = nextTaskId.getAndIncrement()
        val task =
            ManagedTask(
                taskId = taskId,
                type = type,
                initialNotification = notification,
                stoppable = stoppable,
            )
        val snapshot =
            StartSnapshot(
                taskId = taskId,
                type = type,
                notification = notification,
                stoppable = stoppable,
            )
        val becamePrimary: Boolean
        synchronized(lock) {
            if (closed) return ForegroundStart.NotAllowed
            activeTasks[taskId] = task
            pendingStartSnapshots[taskId] = snapshot
            lastStartSnapshot = snapshot
            if (primaryTaskId == null) {
                primaryTaskId = taskId
                becamePrimary = true
            } else {
                becamePrimary = false
            }
        }

        val intent =
            Intent(context, CrowForegroundService::class.java).apply {
                action = CrowForegroundService.ACTION_FOREGROUND_START
                putExtra(CrowForegroundService.EXTRA_TASK_ID, taskId)
            }

        try {
            serviceStarter.startForegroundService(context, intent)
        } catch (e: IllegalStateException) {
            // Maps ForegroundServiceStartNotAllowedException (API 31+, subclass of
            // IllegalStateException) and API 26-30 background-start IllegalStateException to
            // ForegroundStart.NotAllowed without throwing.
            abortFailedStart(taskId)
            SystemLog.warn(
                TAG,
                "Foreground service start for '${notification.id}' ($type) was not allowed by Android.",
                e,
            )
            return ForegroundStart.NotAllowed
        }

        if (!becamePrimary) {
            postSecondaryNotification(task, forceOnlyAlertOnce = false)
        }

        val scope =
            object : ForegroundScope {
                override fun update(text: String?, progress: Int?) {
                    updateTaskNotification(task, text, progress)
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

    internal fun cancelTaskById(taskId: Long?) {
        if (taskId == null) return
        val task = synchronized(lock) { activeTasks[taskId] } ?: return
        cancelTask(task, ForegroundState.Cancelled)
    }

    internal fun onServiceStartCommand(
        service: CrowForegroundService,
        intent: Intent?,
        startId: Int,
    ) {
        val intentTaskId =
            intent?.getLongExtra(CrowForegroundService.EXTRA_TASK_ID, -1L)?.takeIf { it > 0L }

        val snapshot: StartSnapshot?
        val primary: ManagedTask?
        val typeMask: Int
        val alreadyInForeground: Boolean

        synchronized(lock) {
            activeService = service
            alreadyInForeground = serviceInForeground
            snapshot =
                if (intentTaskId != null) {
                    pendingStartSnapshots.remove(intentTaskId)
                } else {
                    null
                } ?: lastStartSnapshot

            primary =
                primaryTaskId?.let { activeTasks[it] }
                    ?: activeTasks.values.firstOrNull()?.also {
                        primaryTaskId = it.taskId
                    }
            typeMask = computeActiveTypesMaskLocked()
        }

        if (primary != null) {
            val built =
                buildTaskAndroidNotification(
                    taskId = primary.taskId,
                    notification = primary.currentNotification,
                    stoppable = primary.stoppable,
                    isPrimary = true,
                    forceOnlyAlertOnce = alreadyInForeground,
                )
            service.promoteForeground(built, typeMask, sdkInt)
            synchronized(lock) {
                if (activeService === service) {
                    serviceInForeground = true
                }
            }
            return
        }

        // The task ended or was cancelled before onStartCommand executed. Android still requires
        // startForeground() to be called to satisfy startForegroundService(), then we stop cleanly.
        if (snapshot != null) {
            val fallbackNotification =
                buildTaskAndroidNotification(
                    taskId = snapshot.taskId,
                    notification = snapshot.notification,
                    stoppable = false,
                    isPrimary = true,
                    forceOnlyAlertOnce = true,
                )
            service.promoteForeground(
                fallbackNotification,
                snapshot.type.androidServiceTypeBit,
                sdkInt,
            )
            service.stopForegroundAndRemove()
        }
        synchronized(lock) {
            if (activeService === service) {
                serviceInForeground = false
                if (activeTasks.isEmpty()) {
                    activeService = null
                }
            }
        }
        service.stopSelf(startId)
    }

    internal fun onServiceTimeout(
        service: CrowForegroundService,
        startId: Int,
        fgsType: Int?,
    ) {
        val matchingTasks: List<ManagedTask>
        val secondaryIdsToCancel = ArrayList<String>()

        synchronized(lock) {
            matchingTasks =
                activeTasks.values.filter { task ->
                    fgsType == null || (task.type.androidServiceTypeBit and fgsType) != 0
                }
            for (task in matchingTasks) {
                activeTasks.remove(task.taskId)
                if (task.taskId != primaryTaskId) {
                    secondaryIdsToCancel += task.currentNotification.id
                }
                if (task.taskId == primaryTaskId) {
                    primaryTaskId = null
                }
                task.finalized = true
            }
            if (primaryTaskId == null) {
                primaryTaskId = activeTasks.values.firstOrNull()?.taskId
            }
            if (activeService === service) {
                activeService = null
                serviceInForeground = false
            }
        }

        SystemLog.warn(
            TAG,
            "CrowForegroundService timed out (startId=$startId, fgsType=$fgsType); " +
                "cancelling ${matchingTasks.size} matching task(s) with TimedOut and stopping service.",
        )

        for (tag in secondaryIdsToCancel) {
            runCatching {
                notificationManager.cancel(tag, AndroidNotifications.NOTIFICATION_INT_ID)
            }
        }

        for (task in matchingTasks) {
            task.stateSignal.value = ForegroundState.TimedOut
            task.completion.complete(ForegroundState.TimedOut)
            task.job?.cancel()
        }
        flush()

        // Android requires the foreground service to stop immediately inside onTimeout().
        runCatching { service.stopForegroundAndRemove() }
        service.stopSelf()

        // Tasks of other types shared this service; with it gone they are no longer foreground
        // work, so they end as Cancelled rather than staying Running with nothing behind them.
        val orphaned = synchronized(lock) { activeTasks.values.toList() }
        for (task in orphaned) {
            SystemLog.warn(
                TAG,
                "Foreground task '${task.currentNotification.id}' (${task.type}) cancelled: its service " +
                    "stopped when another type timed out.",
            )
            cancelTask(task, ForegroundState.Cancelled)
        }
    }

    internal fun onServiceDestroyed(service: CrowForegroundService) {
        synchronized(lock) {
            if (activeService === service) {
                activeService = null
                serviceInForeground = false
            }
        }
    }

    override fun close() {
        val tasksToCancel: List<ManagedTask>
        val serviceToStop: CrowForegroundService?
        synchronized(lock) {
            if (closed) return
            closed = true
            tasksToCancel = activeTasks.values.toList()
            activeTasks.clear()
            pendingStartSnapshots.clear()
            primaryTaskId = null
            serviceToStop = activeService
            activeService = null
            serviceInForeground = false
        }

        for (task in tasksToCancel) {
            if (!task.finalized) {
                task.finalized = true
                task.stateSignal.value = ForegroundState.Cancelled
                task.completion.complete(ForegroundState.Cancelled)
                task.job?.cancel()
            }
            runCatching {
                notificationManager.cancel(
                    task.currentNotification.id,
                    AndroidNotifications.NOTIFICATION_INT_ID,
                )
            }
        }
        flush()

        if (serviceToStop != null) {
            runCatching { serviceToStop.stopForegroundAndRemove() }
            runCatching { serviceToStop.stopSelf() }
        }
    }

    private fun verifyTypeDeclared(type: ForegroundType) {
        val component = ComponentName(context, CrowForegroundService::class.java)
        val serviceInfo =
            try {
                if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getServiceInfo(
                        component,
                        PackageManager.ComponentInfoFlags.of(0L),
                    )
                } else {
                    @Suppress("DEPRECATION") context.packageManager.getServiceInfo(component, 0)
                }
            } catch (e: PackageManager.NameNotFoundException) {
                throw IllegalStateException(
                    "CrowForegroundService is not declared in AndroidManifest.xml. " +
                        "Add android.system.foreground.types (including \"${type.manifestName}\") in crow.jsonc.",
                    e,
                )
            }

        if (sdkInt >= Build.VERSION_CODES.Q) {
            val declaredMask = serviceInfo.foregroundServiceType
            val requiredBit = type.androidServiceTypeBit
            if ((declaredMask and requiredBit) == 0) {
                throw IllegalStateException(
                    "ForegroundType.${type.name} ('${type.manifestName}') is not declared on " +
                        "CrowForegroundService (declared foregroundServiceType=0x${declaredMask.toString(16)}). " +
                        "Add \"${type.manifestName}\" to android.system.foreground.types in crow.jsonc."
                )
            }
        }
    }

    private fun abortFailedStart(taskId: Long) {
        synchronized(lock) {
            activeTasks.remove(taskId)
            pendingStartSnapshots.remove(taskId)
            if (primaryTaskId == taskId) {
                primaryTaskId = activeTasks.values.firstOrNull()?.taskId
            }
        }
    }

    private fun updateTaskNotification(task: ManagedTask, text: String?, progress: Int?) {
        if (text == null && progress == null) return
        val updated: Notification
        val isPrimary: Boolean
        val canPostPrimary: Boolean
        synchronized(lock) {
            if (task.finalized || activeTasks[task.taskId] !== task) return
            updated = applyForegroundUpdate(task.currentNotification, text, progress)
            task.currentNotification = updated
            isPrimary = (primaryTaskId == task.taskId)
            canPostPrimary = isPrimary && serviceInForeground
        }

        if (isPrimary) {
            if (canPostPrimary) {
                val built =
                    buildTaskAndroidNotification(
                        taskId = task.taskId,
                        notification = updated,
                        stoppable = task.stoppable,
                        isPrimary = true,
                        forceOnlyAlertOnce = true,
                    )
                runCatching {
                    notificationManager.notify(
                        CrowForegroundService.FOREGROUND_NOTIFICATION_ID,
                        built,
                    )
                }
            }
        } else {
            postSecondaryNotification(task, forceOnlyAlertOnce = true)
        }
    }

    private fun cancelTask(task: ManagedTask, terminalState: ForegroundState) {
        val jobToCancel = synchronized(lock) { task.job }
        finalizeTask(task, terminalState)
        jobToCancel?.cancel()
    }

    private fun finalizeTask(task: ManagedTask, terminalState: ForegroundState) {
        val wasPrimary: Boolean
        val newPrimary: ManagedTask?
        val currentPrimary: ManagedTask?
        val newTypeMask: Int
        val service: CrowForegroundService?
        val shouldStopService: Boolean
        val secondaryTagToCancel: String?
        val promotedOldSecondaryTag: String?

        synchronized(lock) {
            if (task.finalized) return
            task.finalized = true
            activeTasks.remove(task.taskId)

            wasPrimary = (primaryTaskId == task.taskId)
            secondaryTagToCancel = if (!wasPrimary) task.currentNotification.id else null

            if (wasPrimary) {
                val promoted = activeTasks.values.firstOrNull()
                primaryTaskId = promoted?.taskId
                newPrimary = promoted
                promotedOldSecondaryTag = promoted?.currentNotification?.id
                currentPrimary = promoted
            } else {
                newPrimary = null
                promotedOldSecondaryTag = null
                currentPrimary = primaryTaskId?.let { activeTasks[it] }
            }

            newTypeMask = computeActiveTypesMaskLocked()
            service = activeService
            shouldStopService = activeTasks.isEmpty() && service != null
            if (shouldStopService) {
                activeService = null
                serviceInForeground = false
            }
        }

        if (secondaryTagToCancel != null) {
            runCatching {
                notificationManager.cancel(
                    secondaryTagToCancel,
                    AndroidNotifications.NOTIFICATION_INT_ID,
                )
            }
        }

        if (promotedOldSecondaryTag != null) {
            runCatching {
                notificationManager.cancel(
                    promotedOldSecondaryTag,
                    AndroidNotifications.NOTIFICATION_INT_ID,
                )
            }
        }

        task.stateSignal.value = terminalState
        task.completion.complete(terminalState)
        flush()

        if (shouldStopService && service != null) {
            runCatching { service.stopForegroundAndRemove() }
            runCatching { service.stopSelf() }
        } else if (service != null && currentPrimary != null) {
            // Recompute foreground type set (and promote the new primary notification if primary
            // ended).
            val built =
                buildTaskAndroidNotification(
                    taskId = currentPrimary.taskId,
                    notification = currentPrimary.currentNotification,
                    stoppable = currentPrimary.stoppable,
                    isPrimary = true,
                    forceOnlyAlertOnce = true,
                )
            service.promoteForeground(built, newTypeMask, sdkInt)
        } else if (newPrimary != null) {
            // Service has not run onStartCommand yet; promotedOldSecondaryTag was already cancelled
            // above and onStartCommand will promote newPrimary as soon as it runs.
        }
    }

    private fun postSecondaryNotification(task: ManagedTask, forceOnlyAlertOnce: Boolean) {
        val built =
            buildTaskAndroidNotification(
                taskId = task.taskId,
                notification = task.currentNotification,
                stoppable = task.stoppable,
                isPrimary = false,
                forceOnlyAlertOnce = forceOnlyAlertOnce,
            )
        runCatching {
            notificationManager.notify(
                task.currentNotification.id,
                AndroidNotifications.NOTIFICATION_INT_ID,
                built,
            )
        }
    }

    private fun buildTaskAndroidNotification(
        taskId: Long,
        notification: Notification,
        stoppable: Boolean,
        isPrimary: Boolean,
        forceOnlyAlertOnce: Boolean,
    ): AndroidNotification {
        val actions =
            if (stoppable) {
                notification.actions +
                    NotificationAction(
                        label = STOP_ACTION_LABEL,
                        handler = AndroidNotifications.FOREGROUND_STOP_HANDLER,
                        payload = taskId.toString(),
                    )
            } else {
                notification.actions
            }
        val effective =
            notification.copy(
                onlyAlertOnce = forceOnlyAlertOnce || notification.onlyAlertOnce,
                actions = actions,
            )
        return AndroidNotifications.buildPlatformNotification(
            context = context,
            notification = effective,
            isForegroundService = isPrimary,
            actionUriId = "fg:$taskId:${notification.id}",
            sdkInt = sdkInt,
        )
    }

    private fun computeActiveTypesMaskLocked(): Int {
        var mask = 0
        for (task in activeTasks.values) {
            mask = mask or task.type.androidServiceTypeBit
        }
        return mask
    }

    private companion object {
        const val TAG: String = "CrowSystem"
        const val STOP_ACTION_LABEL: String = "Stop"
    }
}
