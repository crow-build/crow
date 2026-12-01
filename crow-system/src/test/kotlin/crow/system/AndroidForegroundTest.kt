package crow.system

import android.Manifest
import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification as AndroidNotification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import crow.signals.flush
import crow.ui.node.CrowApplication
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBroadcastPendingResult
import org.robolectric.shadows.ShadowLooper
import org.robolectric.util.ReflectionHelpers

public class TestForegroundCrowApplication : CrowApplication()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestForegroundCrowApplication::class)
class AndroidForegroundTest {

    @AfterTest
    fun tearDown() {
        CrowForegroundService.startForegroundObserver = null
        SystemLog.sink = null
    }

    private fun app(): TestForegroundCrowApplication =
        RuntimeEnvironment.getApplication() as TestForegroundCrowApplication

    private fun notificationManager(): NotificationManager =
        app().getSystemService(NotificationManager::class.java)

    private fun registerCrowForegroundService(foregroundServiceType: Int) {
        val application = app()
        val info =
            ServiceInfo().apply {
                packageName = application.packageName
                name = CrowForegroundService::class.java.name
                exported = false
            }
        ReflectionHelpers.setField(info, "mForegroundServiceType", foregroundServiceType)
        shadowOf(application.packageManager).addOrUpdateService(info)
    }

    private fun foregroundServiceBehaviorOf(notification: AndroidNotification): Int =
        ReflectionHelpers.getField(notification, "mFgsDeferBehavior")

    private fun drainMain(waitMs: Long = 50L) {
        ShadowLooper.idleMainLooper(waitMs, TimeUnit.MILLISECONDS)
        flush()
        shadowOf(Looper.getMainLooper()).idle()
        flush()
    }

    private fun sampleNotification(
        id: String = "job:sync",
        title: String = "Syncing messages",
        text: String = "Starting...",
        style: NotificationStyle = NotificationStyle.Progress(current = 0, max = 100),
    ): Notification =
        Notification(
            id = id,
            channel = "work",
            title = title,
            text = text,
            style = style,
        )

    private fun createPendingResult(): BroadcastReceiver.PendingResult =
        ReflectionHelpers.callStaticMethod(
            ShadowBroadcastPendingResult::class.java,
            "create",
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ReflectionHelpers.ClassParameter.from(String::class.java, null),
            ReflectionHelpers.ClassParameter.from(Bundle::class.java, null),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
        )

    private fun dispatchNotificationAction(context: Context, intent: Intent) {
        val pending = createPendingResult()
        val receiver = CrowNotificationReceiver()
        ReflectionHelpers.setField(receiver, "mPendingResult", pending)
        receiver.onReceive(context, intent)
        drainMain()
    }

    @Test
    fun libraryManifestDoesNotDeclareCrowForegroundServiceAndUndeclaredTypeThrowsAtOnce() {
        val application = app()
        val pm = application.packageManager

        // CrowForegroundService must NEVER be in crow-system's own library manifest (added only by
        // contributor).
        assertFailsWith<PackageManager.NameNotFoundException> {
            pm.getServiceInfo(
                android.content.ComponentName(application, CrowForegroundService::class.java),
                PackageManager.ComponentInfoFlags.of(0L),
            )
        }

        // Starting when CrowForegroundService is missing throws IllegalStateException at once.
        assertFailsWith<IllegalStateException> {
            application.processHost.foreground.start(
                type = ForegroundType.DataSync,
                notification = sampleNotification(),
            ) {}
        }

        // Register only dataSync: DataSync succeeds while SpecialUse and MediaProcessing throw at
        // once.
        registerCrowForegroundService(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        assertFailsWith<IllegalStateException> {
            application.processHost.foreground.start(
                type = ForegroundType.SpecialUse,
                notification = sampleNotification(),
            ) {}
        }
        assertFailsWith<IllegalStateException> {
            application.processHost.foreground.start(
                type = ForegroundType.MediaProcessing,
                notification = sampleNotification(),
            ) {}
        }
    }

    @Test
    fun startCallsStartForegroundServiceSynchronouslyMapsExceptionsToNotAllowedAndHonoursAlarmEligibility() =
        runBlocking {
            val application = app()
            registerCrowForegroundService(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )

            var startCalls = 0
            var exceptionToThrow: Throwable? = null
            val customForeground =
                AndroidForeground(
                    process = application.processHost,
                    context = application,
                    serviceStarter =
                        ForegroundServiceStarter { _, _ ->
                            startCalls++
                            exceptionToThrow?.let { throw it }
                        },
                )

            // 1. ForegroundServiceStartNotAllowedException (API 31+) maps to NotAllowed without
            // throwing.
            exceptionToThrow = ForegroundServiceStartNotAllowedException("bg start blocked")
            val fgsNotAllowed =
                customForeground.start(
                    type = ForegroundType.DataSync,
                    notification = sampleNotification(id = "job:fgs-denied"),
                ) {}
            assertEquals(ForegroundStart.NotAllowed, fgsNotAllowed)
            assertEquals(1, startCalls)

            // 2. Plain IllegalStateException from background-start limits also maps to NotAllowed.
            exceptionToThrow =
                IllegalStateException("Not allowed to start service: app is in background")
            val iseNotAllowed =
                customForeground.run(
                    type = ForegroundType.DataSync,
                    notification = sampleNotification(id = "job:ise-denied"),
                ) {}
            assertEquals(ForegroundResult.NotAllowed, iseNotAllowed)
            assertEquals(2, startCalls)

            // 3. AlarmForegroundEligibility == false returns NotAllowed WITHOUT calling
            // startForegroundService!
            exceptionToThrow = null
            val inexactResult =
                withContext(AlarmForegroundEligibility.element(canStartForeground = false)) {
                    customForeground.start(
                        type = ForegroundType.DataSync,
                        notification = sampleNotification(id = "job:inexact-alarm"),
                    ) {}
                }
            assertEquals(ForegroundStart.NotAllowed, inexactResult)
            assertEquals(
                2,
                startCalls,
                "Ineligible alarm must return NotAllowed without trying startForegroundService",
            )

            // 4. AlarmForegroundEligibility == true calls startForegroundService synchronously and
            // starts.
            val exactResult =
                withContext(AlarmForegroundEligibility.element(canStartForeground = true)) {
                    customForeground.start(
                        type = ForegroundType.DataSync,
                        notification = sampleNotification(id = "job:exact-alarm"),
                    ) {
                        awaitCancellation()
                    }
                }
            val started = assertIs<ForegroundStart.Started>(exactResult)
            assertEquals(3, startCalls)
            started.handle.cancel()
            drainMain()
        }

    @Test
    fun earlyCancelledAndEarlyCompletedTaskStillCallsStartForegroundAndReturnsStartNotSticky() {
        val application = app()
        registerCrowForegroundService(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val fg = assertIs<AndroidForeground>(application.processHost.foreground)

        val observed = ArrayList<Triple<Int, AndroidNotification, Int?>>()
        CrowForegroundService.startForegroundObserver = { id, notif, mask ->
            observed += Triple(id, notif, mask)
        }

        // Start a task and cancel it synchronously BEFORE onStartCommand runs.
        val started =
            assertIs<ForegroundStart.Started>(
                fg.start(
                    type = ForegroundType.DataSync,
                    notification = sampleNotification(id = "job:early-cancel", text = "Early"),
                ) {
                    awaitCancellation()
                }
            )
        val startIntent = shadowOf(application).nextStartedService
        assertNotNull(startIntent, "start() must synchronously call startForegroundService()")
        assertEquals(CrowForegroundService::class.java.name, startIntent.component?.className)

        started.handle.cancel()
        assertEquals(ForegroundState.Cancelled, started.handle.result.value)

        // Now Android delivers onStartCommand after the task already ended.
        val controller =
            Robolectric.buildService(CrowForegroundService::class.java, startIntent).create()
        val service = controller.get()
        val stickyMode = service.onStartCommand(startIntent, 0, /* startId= */ 7)

        assertEquals(android.app.Service.START_NOT_STICKY, stickyMode)
        assertEquals(
            1,
            observed.size,
            "onStartCommand must still call startForeground even if task already ended",
        )
        assertEquals(CrowForegroundService.FOREGROUND_NOTIFICATION_ID, observed.single().first)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, observed.single().third)
        assertEquals(
            AndroidNotification.FOREGROUND_SERVICE_IMMEDIATE,
            foregroundServiceBehaviorOf(observed.single().second),
            "Foreground notification must use FOREGROUND_SERVICE_IMMEDIATE on API 31+",
        )
        assertTrue(
            shadowOf(service).isForegroundStopped,
            "Service must detach foreground after empty start",
        )
        assertTrue(
            shadowOf(service).isStoppedBySelf,
            "Service must call stopSelf(startId) after empty start",
        )
    }

    @Test
    fun multiTaskPromotionRecomputesTypeSetUpdatesProgressAndStopsWhenLastEnds() {
        val application = app()
        registerCrowForegroundService(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        val fg = assertIs<AndroidForeground>(application.processHost.foreground)
        val nm = shadowOf(notificationManager())

        val observed = ArrayList<Triple<Int, AndroidNotification, Int?>>()
        CrowForegroundService.startForegroundObserver = { id, notif, mask ->
            observed += Triple(id, notif, mask)
        }

        val gate1 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()

        // Task 1 (primary, DataSync)
        val start1 =
            assertIs<ForegroundStart.Started>(
                fg.start(
                    type = ForegroundType.DataSync,
                    notification =
                        sampleNotification(id = "job:1", title = "Task One", text = "Step 0"),
                ) { task ->
                    task.update(text = "Step 50", progress = 50)
                    gate1.await()
                }
            )
        val intent1 = assertNotNull(shadowOf(application).nextStartedService)
        val service =
            Robolectric.buildService(CrowForegroundService::class.java, intent1).create().get()
        assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(intent1, 0, 1))
        drainMain()

        // Reserved id 1 with no tag, FOREGROUND_SERVICE_IMMEDIATE, and progress updated.
        assertEquals(1, observed.size)
        assertEquals(1, observed[0].first)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, observed[0].third)
        assertEquals(
            AndroidNotification.FOREGROUND_SERVICE_IMMEDIATE,
            foregroundServiceBehaviorOf(observed[0].second),
        )
        assertNull(
            nm.getNotification("job:1", 0),
            "Primary task must not post a duplicate tag+0 notification",
        )
        val primaryLive =
            assertNotNull(
                nm.getNotification(null, 1),
                "Primary task updates live on reserved id 1 with no tag",
            )
        assertEquals("Step 50", primaryLive.extras.getCharSequence(AndroidNotification.EXTRA_TEXT))
        assertEquals(50, primaryLive.extras.getInt(AndroidNotification.EXTRA_PROGRESS))
        assertTrue((primaryLive.flags and AndroidNotification.FLAG_ONLY_ALERT_ONCE) != 0)

        // Task 2 (secondary, SpecialUse) joins while Task 1 is running.
        val start2 =
            assertIs<ForegroundStart.Started>(
                fg.start(
                    type = ForegroundType.SpecialUse,
                    notification =
                        sampleNotification(id = "job:2", title = "Task Two", text = "Secondary 0"),
                ) { task ->
                    task.update(text = "Secondary 40", progress = 40)
                    gate2.await()
                }
            )
        val intent2 = assertNotNull(shadowOf(application).nextStartedService)
        assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(intent2, 0, 2))
        drainMain()

        // Service type set is now DataSync | SpecialUse; Task 2 lives on (tag="job:2", id=0).
        assertEquals(2, observed.size)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            observed[1].third,
        )
        val secondaryLive =
            assertNotNull(nm.getNotification("job:2", 0), "Secondary task must post on tag + id 0")
        assertEquals(
            "Secondary 40",
            secondaryLive.extras.getCharSequence(AndroidNotification.EXTRA_TEXT),
        )

        // Task 1 finishes -> Task 2 is promoted to id 1, its tag+0 notification is cancelled, and
        // the foreground service type set shrinks to SpecialUse only!
        gate1.complete(Unit)
        drainMain()
        assertEquals(ForegroundState.Done, start1.handle.result.value)
        assertEquals(ForegroundState.Running, start2.handle.result.value)
        assertNull(
            nm.getNotification("job:2", 0),
            "Promoted task's old secondary notification must be cancelled",
        )
        assertEquals(3, observed.size)
        assertEquals(1, observed[2].first)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            observed[2].third,
            "Type set must be recomputed to SpecialUse after DataSync task ended",
        )
        assertEquals(
            "Task Two",
            observed[2].second.extras.getCharSequence(AndroidNotification.EXTRA_TITLE),
        )
        assertEquals(
            "Secondary 40",
            observed[2].second.extras.getCharSequence(AndroidNotification.EXTRA_TEXT),
        )
        assertFalse(
            shadowOf(service).isStoppedBySelf,
            "Service must stay running while Task 2 is active",
        )

        // Task 2 finishes -> service stops!
        gate2.complete(Unit)
        drainMain()
        assertEquals(ForegroundState.Done, start2.handle.result.value)
        assertTrue(shadowOf(service).isForegroundStopped)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun stoppableActionRoutesThroughS2NotificationPlumbingAndCancelsCleanly() {
        val application = app()
        registerCrowForegroundService(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val fg = assertIs<AndroidForeground>(application.processHost.foreground)

        val observed = ArrayList<Triple<Int, AndroidNotification, Int?>>()
        CrowForegroundService.startForegroundObserver = { id, notif, mask ->
            observed += Triple(id, notif, mask)
        }

        val started =
            assertIs<ForegroundStart.Started>(
                fg.start(
                    type = ForegroundType.DataSync,
                    notification = sampleNotification(id = "job:stop-me", text = "Working"),
                    stoppable = true,
                ) {
                    awaitCancellation()
                }
            )
        val startIntent = assertNotNull(shadowOf(application).nextStartedService)
        val service =
            Robolectric.buildService(CrowForegroundService::class.java, startIntent).create().get()
        service.onStartCommand(startIntent, 0, 1)
        drainMain()

        val notif = observed.single().second
        val stopAction =
            assertNotNull(
                notif.actions?.firstOrNull { it.title == "Stop" },
                "stoppable = true must attach a Stop action",
            )
        val shadowPi = shadowOf(stopAction.actionIntent)
        assertTrue(shadowPi.isImmutable, "Stop action PendingIntent must be FLAG_IMMUTABLE")
        val actionIntent = shadowPi.savedIntent
        assertEquals(CrowNotificationReceiver::class.java.name, actionIntent.component?.className)
        assertNotNull(actionIntent.data, "Stop action intent must have a unique data URI")

        // Tap Stop -> routed through CrowNotificationReceiver -> cancels task cleanly with
        // Cancelled!
        dispatchNotificationAction(application, actionIntent)

        assertEquals(ForegroundState.Cancelled, started.handle.result.value)
        assertTrue(shadowOf(service).isForegroundStopped)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun foregroundWorkRunsEvenWhenNotificationsAreDisabled() {
        val application = app()
        registerCrowForegroundService(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notificationManager()).setNotificationsEnabled(false)

        assertFalse(application.processHost.notifications.enabled.value)

        val gate = CompletableDeferred<Unit>()
        var ran = false
        val started =
            assertIs<ForegroundStart.Started>(
                application.processHost.foreground.start(
                    type = ForegroundType.DataSync,
                    notification = sampleNotification(id = "job:notif-off"),
                ) {
                    ran = true
                    gate.complete(Unit)
                }
            )
        val startIntent = assertNotNull(shadowOf(application).nextStartedService)
        val service =
            Robolectric.buildService(CrowForegroundService::class.java, startIntent).create().get()
        service.onStartCommand(startIntent, 0, 1)
        drainMain()

        assertTrue(ran, "Foreground task must run even when POST_NOTIFICATIONS is denied")
        assertEquals(ForegroundState.Done, started.handle.result.value)
    }

    @Test
    @Config(sdk = [34])
    fun onTimeoutApi34CancelsAllTasksWithTimedOutAndStopsServiceAtOnce() {
        val application = app()
        registerCrowForegroundService(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        val fg = assertIs<AndroidForeground>(application.processHost.foreground)

        val s1 =
            assertIs<ForegroundStart.Started>(
                fg.start(
                    type = ForegroundType.DataSync,
                    notification = sampleNotification(id = "job:t34-1"),
                ) {
                    awaitCancellation()
                }
            )
        val intent1 = assertNotNull(shadowOf(application).nextStartedService)
        val service =
            Robolectric.buildService(CrowForegroundService::class.java, intent1).create().get()
        service.onStartCommand(intent1, 0, 1)

        val s2 =
            assertIs<ForegroundStart.Started>(
                fg.start(
                    type = ForegroundType.SpecialUse,
                    notification = sampleNotification(id = "job:t34-2"),
                ) {
                    awaitCancellation()
                }
            )
        val intent2 = assertNotNull(shadowOf(application).nextStartedService)
        service.onStartCommand(intent2, 0, 2)
        drainMain()

        service.onTimeout(/* startId= */ 2)
        drainMain()

        assertEquals(ForegroundState.TimedOut, s1.handle.result.value)
        assertEquals(ForegroundState.TimedOut, s2.handle.result.value)
        assertTrue(shadowOf(service).isForegroundStopped)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    @Config(sdk = [35])
    fun onTimeoutApi35CancelsOnlyMatchingTypeWithTimedOutAndStopsServiceAtOnce() {
        val application = app()
        registerCrowForegroundService(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        )
        val fg = assertIs<AndroidForeground>(application.processHost.foreground)

        val syncStart =
            assertIs<ForegroundStart.Started>(
                fg.start(
                    type = ForegroundType.DataSync,
                    notification = sampleNotification(id = "job:t35-sync"),
                ) {
                    awaitCancellation()
                }
            )
        val intent1 = assertNotNull(shadowOf(application).nextStartedService)
        val service =
            Robolectric.buildService(CrowForegroundService::class.java, intent1).create().get()
        service.onStartCommand(intent1, 0, 1)

        val specialStart =
            assertIs<ForegroundStart.Started>(
                fg.start(
                    type = ForegroundType.SpecialUse,
                    notification = sampleNotification(id = "job:t35-special"),
                ) {
                    awaitCancellation()
                }
            )
        val intent2 = assertNotNull(shadowOf(application).nextStartedService)
        service.onStartCommand(intent2, 0, 2)
        drainMain()

        // API 35 two-argument onTimeout for dataSync only.
        service.onTimeout(
            /* startId = */ 2,
            /* fgsType = */ ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        drainMain()

        assertEquals(ForegroundState.TimedOut, syncStart.handle.result.value)
        // The other type didn't time out, but the service it shared had to stop, so it can't
        // keep running as foreground work: Cancelled, not TimedOut and not a stale Running.
        assertEquals(ForegroundState.Cancelled, specialStart.handle.result.value)
        assertTrue(shadowOf(service).isForegroundStopped)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun runCancellingCallerCancelsTaskAndServiceWithoutCrowApplicationLogsErrorAndStops() {
        val application = app()
        registerCrowForegroundService(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        // Verify cancelling caller of run() cancels task on AndroidForeground too.
        var entered = false
        var taskCancelled = false
        var callerCancelled = false
        val caller =
            application.processHost.systemScope.launch {
                try {
                    application.processHost.foreground.run(
                        type = ForegroundType.DataSync,
                        notification = sampleNotification(id = "job:android-run-cancel"),
                    ) {
                        entered = true
                        try {
                            awaitCancellation()
                        } finally {
                            taskCancelled = true
                        }
                    }
                } catch (ce: CancellationException) {
                    callerCancelled = true
                    throw ce
                }
            }
        drainMain()
        assertTrue(entered)
        val startIntent = assertNotNull(shadowOf(application).nextStartedService)
        val service =
            Robolectric.buildService(CrowForegroundService::class.java, startIntent).create().get()
        service.onStartCommand(startIntent, 0, 1)
        drainMain()

        caller.cancel()
        drainMain()
        assertTrue(callerCancelled)
        assertTrue(taskCancelled)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    /** Without a CrowApplication there is no process entry: log a clear error and stop. */
    @Test
    @Config(application = Application::class)
    fun serviceWithoutCrowApplicationLogsAClearErrorAndStops() {
        val logs = ArrayList<String>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, msg, _ -> logs += "$level:$msg" }
        try {
            val service = Robolectric.buildService(CrowForegroundService::class.java).create().get()
            assertEquals(
                android.app.Service.START_NOT_STICKY,
                service.onStartCommand(Intent(), 0, 99),
            )
            assertTrue(logs.any { it.startsWith("E:") && "CrowApplication" in it })
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            SystemLog.sink = prevSink
        }
    }
}
