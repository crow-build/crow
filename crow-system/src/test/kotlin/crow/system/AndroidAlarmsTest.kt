package crow.system

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import crow.runtime.ProcessHost
import crow.signals.flush
import crow.ui.node.CrowApplication
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowBroadcastPendingResult

/** Custom [CrowApplication] used by [AndroidAlarmsTest] so [Context.crowProcessHost] resolves. */
public class TestAlarmsCrowApplication : CrowApplication()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestAlarmsCrowApplication::class)
class AndroidAlarmsTest {

    @AfterTest
    fun tearDown() {
        CrowAlarmReceiver.receiverBudgetMs = CrowAlarmReceiver.DEFAULT_RECEIVER_BUDGET_MS
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    private fun app(): TestAlarmsCrowApplication =
        RuntimeEnvironment.getApplication() as TestAlarmsCrowApplication

    private fun freshStore(name: String): AlarmTableStore =
        AlarmTableStore(File(File(app().noBackupFilesDir, "crow-system-test-$name"), "alarms.bin"))
            .also {
                it.file.delete()
            }

    private fun drainMain() {
        flush()
        shadowOf(Looper.getMainLooper()).idle()
        flush()
    }

    private fun ShadowAlarmManager.ScheduledAlarm.isExactAlarm(): Boolean = windowLengthMs == 0L

    @Suppress(
        "DEPRECATION"
    ) // Robolectric ScheduledAlarm.operation has no non-deprecated accessor on this version.
    private fun ShadowAlarmManager.ScheduledAlarm.savedIntent(): Intent =
        shadowOf(operation).savedIntent

    private fun createPendingResult(): BroadcastReceiver.PendingResult {
        val factory =
            ShadowBroadcastPendingResult::class
                .java
                .getDeclaredMethod(
                    "create",
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    Bundle::class.java,
                    Boolean::class.javaPrimitiveType,
                )
        factory.isAccessible = true
        return factory.invoke(null, 0, null, null, false) as BroadcastReceiver.PendingResult
    }

    private fun dispatchReceiver(
        context: Context,
        intent: Intent,
    ): Pair<CrowAlarmReceiver, ShadowBroadcastPendingResult> {
        val receiver = CrowAlarmReceiver()
        val pendingResult = createPendingResult()
        val setter =
            BroadcastReceiver::class
                .java
                .getMethod(
                    "setPendingResult",
                    BroadcastReceiver.PendingResult::class.java,
                )
        setter.invoke(receiver, pendingResult)
        receiver.onReceive(context, intent)
        return receiver to Shadow.extract<ShadowBroadcastPendingResult>(pendingResult)
    }

    private fun createAndroidAlarms(
        process: ProcessHost = app().processHost,
        alarmScheduler: AlarmScheduler =
            PlatformAlarmScheduler(app().getSystemService(Context.ALARM_SERVICE) as AlarmManager),
        store: AlarmTableStore = freshStore("default-${System.nanoTime()}"),
        clockMillis: () -> Long = { 1_767_225_600_000L },
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): AndroidAlarms =
        AndroidAlarms(
            process = process,
            context = app(),
            alarmScheduler = alarmScheduler,
            tableStore = store,
            clockMillis = clockMillis,
            sdkInt = sdkInt,
        )

    @Test
    fun libraryManifestDeclaresCrowAlarmReceiverNotExportedNoDirectBootWithBootPermissionAndIntentFilters() {
        val context = app()
        val pm = context.packageManager
        val pkgInfo =
            pm.getPackageInfo(
                context.packageName,
                PackageManager.GET_PERMISSIONS or PackageManager.GET_RECEIVERS,
            )
        assertTrue(
            pkgInfo.requestedPermissions
                .orEmpty()
                .contains(Manifest.permission.RECEIVE_BOOT_COMPLETED),
            "crow-system manifest must declare RECEIVE_BOOT_COMPLETED",
        )

        val receiverComponent = ComponentName(context, CrowAlarmReceiver::class.java)
        val receiverInfo = pm.getReceiverInfo(receiverComponent, 0)
        assertFalse(receiverInfo.exported, "CrowAlarmReceiver must have android:exported=\"false\"")
        assertFalse(
            receiverInfo.directBootAware,
            "CrowAlarmReceiver must have android:directBootAware=\"false\"",
        )

        val expectedActions =
            listOf(
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
            )
        for (action in expectedActions) {
            val matches =
                pm.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
            assertTrue(
                matches.any { it.activityInfo.name == CrowAlarmReceiver::class.java.name },
                "CrowAlarmReceiver must declare intent-filter for $action",
            )
        }
    }

    @Test
    fun alarmTableStorePersistsAtomicallyInNoBackupFilesDirAndRecoversFromCorruption() {
        val defaultFile = AlarmTableStore.defaultAlarmsFile(app())
        assertTrue(
            defaultFile.absolutePath.startsWith(app().noBackupFilesDir.absolutePath),
            "Alarm table must live inside context.noBackupFilesDir: $defaultFile",
        )

        val store = freshStore("roundtrip")
        assertTrue(store.load().entries.isEmpty())
        assertEquals(1L, store.load().nextGeneration)

        val entry =
            PersistedAlarm(
                name = "timer:42",
                handler = "raven-timer",
                payload = "hello-🚀",
                atMillis = 1_767_226_000_000L,
                generation = 7L,
                exact = true,
                missed = false,
                scheduledTriggerAtMillis = 1_767_226_000_000L,
            )
        store.save(AlarmTableSnapshot(nextGeneration = 8L, entries = mapOf(entry.name to entry)))
        val loaded = store.load()
        assertEquals(8L, loaded.nextGeneration)
        assertEquals(entry, loaded.entries["timer:42"])

        // Corrupt bytes -> warns and recovers cleanly to empty table without crashing.
        val warnings = ArrayList<String>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, msg, _ -> if (level == "W") warnings += msg }
        try {
            store.file.writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03))
            val recovered = store.load()
            assertTrue(recovered.entries.isEmpty())
            assertEquals(1L, recovered.nextGeneration)
            assertEquals(1, warnings.size)
        } finally {
            SystemLog.sink = prevSink
        }
    }

    @Test
    fun setUsesExactWhenAllowedWithExplicitIntentUniqueUriAndImmutableFlagAndDowngradesWhenDenied() {
        val alarmManager = app().getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAm = shadowOf(alarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val store = freshStore("exact-and-denied")
        val now = 1_767_225_600_000L
        val alarms =
            createAndroidAlarms(
                store = store,
                clockMillis = { now },
            )
        alarms.register("raven-timer") { _ -> }

        val targetMillis = now + 120_000L
        alarms.set(
            Alarm(
                name = "timer:42",
                handler = "raven-timer",
                payload = "42",
                at = Instant.ofEpochMilli(targetMillis),
            )
        )

        assertTrue(alarms.exactAllowed.peek())
        val scheduled = shadowAm.scheduledAlarms
        assertEquals(1, scheduled.size)
        val alarm = scheduled.single()
        assertEquals(AlarmManager.RTC_WAKEUP, alarm.getType())
        assertEquals(targetMillis, alarm.triggerAtMs)
        assertTrue(alarm.isAllowWhileIdle)
        assertTrue(
            alarm.isExactAlarm(),
            "Expected setExactAndAllowWhileIdle (window == 0) when exactAllowed == true",
        )

        @Suppress("DEPRECATION") val shadowPi = shadowOf(alarm.operation)
        assertTrue(shadowPi.isImmutable, "PendingIntent must carry FLAG_IMMUTABLE")
        val intent = shadowPi.savedIntent
        assertEquals(ComponentName(app(), CrowAlarmReceiver::class.java), intent.component)
        assertEquals(AndroidAlarms.ACTION_ALARM_FIRE, intent.action)
        assertEquals("crow-alarm://timer%3A42", intent.dataString)
        assertEquals("timer:42", intent.getStringExtra(AndroidAlarms.EXTRA_ALARM_NAME))
        assertEquals("raven-timer", intent.getStringExtra(AndroidAlarms.EXTRA_HANDLER))
        assertEquals("42", intent.getStringExtra(AndroidAlarms.EXTRA_PAYLOAD))
        assertTrue(intent.getBooleanExtra(AndroidAlarms.EXTRA_EXACT, false))
        assertFalse(intent.getBooleanExtra(AndroidAlarms.EXTRA_MISSED, true))

        // Distinct names produce distinct data URIs and coexist in AlarmManager.
        alarms.set(
            Alarm(
                name = "timer:99",
                handler = "raven-timer",
                payload = "99",
                at = Instant.ofEpochMilli(targetMillis + 60_000L),
            )
        )
        assertEquals(2, shadowAm.scheduledAlarms.size)
        assertEquals(
            "crow-alarm://timer%3A99",
            shadowAm.scheduledAlarms[1].savedIntent().dataString,
        )

        // Cancel removes from both AlarmManager and persisted table.
        alarms.cancel("timer:99")
        assertEquals(1, shadowAm.scheduledAlarms.size)
        assertNull(store.load().entries["timer:99"])

        // When exact alarms are denied, set() uses setAndAllowWhileIdle and never throws.
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        alarms.set(
            Alarm(
                name = "inexact:1",
                handler = "raven-timer",
                payload = "p",
                at = Instant.ofEpochMilli(targetMillis + 30_000L),
            )
        )
        assertFalse(alarms.exactAllowed.peek())
        val inexactAlarm =
            shadowAm.scheduledAlarms.first {
                it.savedIntent().getStringExtra(AndroidAlarms.EXTRA_ALARM_NAME) == "inexact:1"
            }
        assertTrue(inexactAlarm.isAllowWhileIdle)
        assertFalse(
            inexactAlarm.isExactAlarm(),
            "Expected setAndAllowWhileIdle when exactAllowed == false",
        )
        assertFalse(inexactAlarm.savedIntent().getBooleanExtra(AndroidAlarms.EXTRA_EXACT, true))
        assertFalse(store.load().entries.getValue("inexact:1").exact)

        alarms.close()
    }

    @Test
    fun securityExceptionDuringSetExactFallsBackToInexactWithoutThrowing() {
        val realAm = app().getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAm = shadowOf(realAm)
        val platformScheduler = PlatformAlarmScheduler(realAm)
        var exactAttempts = 0
        var allowed = true
        val racingScheduler =
            object : AlarmScheduler by platformScheduler {
                override fun canScheduleExactAlarms(): Boolean = allowed

                override fun setExactAndAllowWhileIdle(
                    type: Int,
                    triggerAtMillis: Long,
                    operation: PendingIntent,
                ) {
                    exactAttempts++
                    allowed = false
                    throw SecurityException("SCHEDULE_EXACT_ALARM was just revoked")
                }
            }

        val store = freshStore("sec-ex-fallback")
        val now = 1_767_225_600_000L
        val warnings = ArrayList<String>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, msg, _ -> if (level == "W") warnings += msg }
        try {
            val alarms =
                createAndroidAlarms(
                    alarmScheduler = racingScheduler,
                    store = store,
                    clockMillis = { now },
                )
            alarms.register("h") { _ -> }

            alarms.set(
                Alarm(
                    name = "race",
                    handler = "h",
                    payload = "ok",
                    at = Instant.ofEpochMilli(now + 60_000L),
                )
            )
            assertFalse(
                alarms.exactAllowed.peek(),
                "exactAllowed signal must flip to false immediately on SecurityException",
            )
            drainMain()

            assertEquals(1, exactAttempts, "Should attempt setExactAndAllowWhileIdle first")
            val scheduled = shadowAm.scheduledAlarms.single()
            assertFalse(
                scheduled.isExactAlarm(),
                "SecurityException must fall back to setAndAllowWhileIdle",
            )
            assertTrue(scheduled.isAllowWhileIdle)
            assertFalse(scheduled.savedIntent().getBooleanExtra(AndroidAlarms.EXTRA_EXACT, true))
            assertFalse(
                alarms.exactAllowed.peek(),
                "exactAllowed signal should stay false after SecurityException",
            )
            assertFalse(store.load().entries.getValue("race").exact)
            assertTrue(warnings.any { "SecurityException" in it })
            alarms.close()
        } finally {
            SystemLog.sink = prevSink
        }
    }

    @Test
    fun belowApi31ExactIsAlwaysAllowed() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val alarms =
            createAndroidAlarms(
                store = freshStore("api30"),
                sdkInt = Build.VERSION_CODES.R, // API 30 < 31
            )
        assertTrue(alarms.exactAllowed.peek(), "Exact alarms must always be allowed below API 31")
        alarms.close()
    }

    @Test
    fun startupReconcileDowngradesAfterRevokeAndPermissionGrantBroadcastUpgradesToExact() {
        val alarmManager = app().getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAm = shadowOf(alarmManager)
        val store = freshStore("revoke-and-grant")
        val now = 1_767_225_600_000L

        val futureAt = now + 600_000L
        store.save(
            AlarmTableSnapshot(
                nextGeneration = 2L,
                entries =
                    mapOf(
                        "a1" to
                            PersistedAlarm(
                                name = "a1",
                                handler = "h",
                                payload = "p1",
                                atMillis = futureAt,
                                generation = 1L,
                                exact = true,
                                missed = false,
                                scheduledTriggerAtMillis = futureAt,
                            )
                    ),
            )
        )

        // Process starts after user revoked exact alarms (AlarmManager was wiped by OS).
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val alarms =
            createAndroidAlarms(
                store = store,
                clockMillis = { now },
            )
        alarms.register("h") { _ -> }
        drainMain() // Runs startup reconcile!

        assertFalse(alarms.exactAllowed.peek())
        assertEquals(1, shadowAm.scheduledAlarms.size)
        assertFalse(
            shadowAm.scheduledAlarms.single().isExactAlarm(),
            "Startup reconcile must downgrade pending alarms to inexact",
        )
        assertFalse(store.load().entries.getValue("a1").exact)

        // Now user grants SCHEDULE_EXACT_ALARM -> permission state changed broadcast upgrades to
        // exact!
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        alarms.refreshExactPermissionState()
        drainMain()

        assertTrue(alarms.exactAllowed.peek())
        assertEquals(1, shadowAm.scheduledAlarms.size)
        assertTrue(
            shadowAm.scheduledAlarms.single().isExactAlarm(),
            "Grant broadcast must upgrade pending alarm to exact",
        )
        assertTrue(
            shadowAm.scheduledAlarms
                .single()
                .savedIntent()
                .getBooleanExtra(AndroidAlarms.EXTRA_EXACT, false)
        )
        assertTrue(store.load().entries.getValue("a1").exact)

        alarms.close()
    }

    @Test
    fun bootAndPackageReplacedReconcileRearmFutureAndSpreadMissedAlarmsAsInexact() {
        val alarmManager = app().getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAm = shadowOf(alarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val store = freshStore("boot-reconcile")
        val now = 1_767_226_000_000L

        store.save(
            AlarmTableSnapshot(
                nextGeneration = 4L,
                entries =
                    mapOf(
                        "missed-late" to
                            PersistedAlarm(
                                "missed-late",
                                "h",
                                "ml",
                                now - 10_000L,
                                1L,
                                exact = true,
                                missed = false,
                                scheduledTriggerAtMillis = now - 10_000L,
                            ),
                        "missed-early" to
                            PersistedAlarm(
                                "missed-early",
                                "h",
                                "me",
                                now - 60_000L,
                                2L,
                                exact = true,
                                missed = false,
                                scheduledTriggerAtMillis = now - 60_000L,
                            ),
                        "future" to
                            PersistedAlarm(
                                "future",
                                "h",
                                "f",
                                now + 300_000L,
                                3L,
                                exact = true,
                                missed = false,
                                scheduledTriggerAtMillis = now + 300_000L,
                            ),
                    ),
            )
        )

        val alarms =
            createAndroidAlarms(
                store = store,
                clockMillis = { now },
            )
        alarms.markStartupReconcileSuperseded()
        alarms.register("h") { _ -> }

        alarms.reconcile(ReconcileReason.Boot)
        drainMain()

        assertEquals(3, shadowAm.scheduledAlarms.size)
        val byName =
            shadowAm.scheduledAlarms.associateBy {
                it.savedIntent().getStringExtra(AndroidAlarms.EXTRA_ALARM_NAME)!!
            }

        // Future alarm is re-armed as exact at its original trigger time.
        val futureAlarm = byName.getValue("future")
        assertEquals(now + 300_000L, futureAlarm.triggerAtMs)
        assertTrue(futureAlarm.isExactAlarm())
        assertTrue(futureAlarm.savedIntent().getBooleanExtra(AndroidAlarms.EXTRA_EXACT, false))
        assertFalse(futureAlarm.savedIntent().getBooleanExtra(AndroidAlarms.EXTRA_MISSED, true))

        // Missed alarms are ordered chronologically, spread out, inexact, and marked missed
        // (canStartForeground = false).
        val earlyMissed = byName.getValue("missed-early")
        val lateMissed = byName.getValue("missed-late")
        assertFalse(earlyMissed.isExactAlarm(), "Missed alarm at boot must NOT be exact")
        assertFalse(lateMissed.isExactAlarm(), "Missed alarm at boot must NOT be exact")
        assertTrue(earlyMissed.savedIntent().getBooleanExtra(AndroidAlarms.EXTRA_MISSED, false))
        assertTrue(lateMissed.savedIntent().getBooleanExtra(AndroidAlarms.EXTRA_MISSED, false))
        assertEquals(now + AndroidAlarms.MISSED_INITIAL_DELAY_MS, earlyMissed.triggerAtMs)
        assertEquals(
            now + AndroidAlarms.MISSED_INITIAL_DELAY_MS + AndroidAlarms.MISSED_SPREAD_INTERVAL_MS,
            lateMissed.triggerAtMs,
        )

        // Delivering the missed alarm invokes handler with canStartForeground == false and removes
        // it from table (at-most-once).
        val alarms2 =
            createAndroidAlarms(
                store = store,
                clockMillis = { now + 2_000L },
            )
        alarms2.markStartupReconcileSuperseded()
        alarms2.register("h") { _ -> }

        val earlyIntent = earlyMissed.savedIntent()
        val claimed = alarms2.claimAlarmForDelivery(earlyIntent)
        assertNotNull(claimed)
        assertFalse(claimed.canStartForeground)
        assertNull(alarms2.claimAlarmForDelivery(earlyIntent))

        // MY_PACKAGE_REPLACED re-arms remaining alarms after OS wipes AlarmManager.
        shadowAm.scheduledAlarms.clear()
        alarms2.reconcile(ReconcileReason.PackageReplaced)
        assertEquals(
            2,
            shadowAm.scheduledAlarms.size,
            "Remaining missed-late and future alarms should be re-armed on MY_PACKAGE_REPLACED",
        )

        alarms.close()
        alarms2.close()
    }

    @Test
    fun crowAlarmReceiverDeliversViaGoAsyncFinishesInFinallyAndEnforcesTimeoutBudget() {
        val context = app()
        val process = context.processHost
        val alarms = assertIs<AndroidAlarms>(process.alarms)
        val shadowAm = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val delivered = ArrayList<Pair<String, Boolean>>()
        alarms.register("fast") { payload ->
            delivered += payload to canStartForeground
        }
        alarms.register("boom") { _ ->
            throw IllegalStateException("handler-crash")
        }
        val slowStarted = CompletableDeferred<Unit>()
        var slowFinishedNormally = false
        alarms.register("slow") { _ ->
            slowStarted.complete(Unit)
            delay(5_000L)
            slowFinishedNormally = true
        }
        drainMain()

        val now = System.currentTimeMillis()
        alarms.set(Alarm("fast-1", "fast", "hello", Instant.ofEpochMilli(now + 60_000L)))
        val fastIntent =
            shadowAm.scheduledAlarms
                .first {
                    it.savedIntent().getStringExtra(AndroidAlarms.EXTRA_ALARM_NAME) == "fast-1"
                }
                .savedIntent()

        // 1. Normal exact alarm delivery: goAsync finishes and handler sees canStartForeground ==
        // true.
        val (receiver1, pending1) = dispatchReceiver(context, fastIntent)
        assertTrue(shadowOf(receiver1).wentAsync(), "CrowAlarmReceiver must call goAsync()")
        drainMain()
        assertEquals(listOf("hello" to true), delivered)
        assertTrue(pending1.future.isDone, "PendingResult.finish() must be called after delivery")

        // 2. Failing handler: logged, isolated, and PendingResult.finish() STILL runs in finally.
        alarms.set(Alarm("boom-1", "boom", "x", Instant.ofEpochMilli(now + 60_000L)))
        val boomIntent =
            shadowAm.scheduledAlarms
                .first {
                    it.savedIntent().getStringExtra(AndroidAlarms.EXTRA_ALARM_NAME) == "boom-1"
                }
                .savedIntent()
        val errors = ArrayList<String>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, msg, _ -> if (level == "E") errors += msg }
        try {
            val (receiver2, pending2) = dispatchReceiver(context, boomIntent)
            assertTrue(shadowOf(receiver2).wentAsync())
            drainMain()
            assertTrue(
                pending2.future.isDone,
                "PendingResult.finish() must run even when handler throws",
            )
            assertEquals(1, errors.size)
        } finally {
            SystemLog.sink = prevSink
        }

        // 3. Receiver timeout budget: handler exceeding budget is cancelled and
        // PendingResult.finish() runs.
        CrowAlarmReceiver.receiverBudgetMs = 50L
        alarms.set(Alarm("slow-1", "slow", "z", Instant.ofEpochMilli(now + 60_000L)))
        val slowIntent =
            shadowAm.scheduledAlarms
                .first {
                    it.savedIntent().getStringExtra(AndroidAlarms.EXTRA_ALARM_NAME) == "slow-1"
                }
                .savedIntent()
        val warnings = ArrayList<String>()
        SystemLog.sink = { level, _, msg, _ -> if (level == "W") warnings += msg }
        try {
            val (receiver3, pending3) = dispatchReceiver(context, slowIntent)
            assertTrue(shadowOf(receiver3).wentAsync())
            val deadline = System.currentTimeMillis() + 2_000L
            while (!pending3.future.isDone && System.currentTimeMillis() < deadline) {
                drainMain()
                Thread.sleep(10)
            }
            assertTrue(slowStarted.isCompleted)
            assertFalse(
                slowFinishedNormally,
                "Slow handler must be cancelled by receiver timeout budget",
            )
            assertTrue(pending3.future.isDone, "PendingResult.finish() must run on timeout")
            assertTrue(warnings.any { "timed out" in it })
        } finally {
            SystemLog.sink = prevSink
        }

        // 4. Broadcasts for BOOT_COMPLETED and ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        // run via goAsync.
        val (receiver4, pending4) =
            dispatchReceiver(
                context,
                Intent(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED),
            )
        assertTrue(shadowOf(receiver4).wentAsync())
        drainMain()
        assertTrue(pending4.future.isDone)

        val (receiver5, pending5) = dispatchReceiver(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(shadowOf(receiver5).wentAsync())
        drainMain()
        assertTrue(pending5.future.isDone)
    }

    @Test
    fun crowAlarmReceiverLogsClearErrorWithoutCrashingWhenApplicationIsNotCrowApplication() {
        val nonCrowContext =
            object : ContextWrapper(app().baseContext) {
                override fun getApplicationContext(): Context = this
            }
        val errors = ArrayList<String>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, msg, _ -> if (level == "E") errors += msg }
        try {
            val receiver = CrowAlarmReceiver()
            receiver.onReceive(nonCrowContext, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertEquals(1, errors.size)
            assertTrue("CrowApplication" in errors.single(), errors.single())
        } finally {
            SystemLog.sink = prevSink
        }
    }

    @Test
    fun orphanAlarmOnDeliveryLogsCancelsPendingIntentAndDropsWithoutCrashing() {
        val context = app()
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAm = shadowOf(alarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val store = freshStore("orphan")
        val now = 1_767_225_600_000L

        store.save(
            AlarmTableSnapshot(
                nextGeneration = 2L,
                entries =
                    mapOf(
                        "stale" to
                            PersistedAlarm(
                                "stale",
                                "deleted-handler",
                                "old",
                                now + 60_000L,
                                1L,
                                exact = true,
                                missed = false,
                                scheduledTriggerAtMillis = now + 60_000L,
                            )
                    ),
            )
        )

        val alarms =
            createAndroidAlarms(
                store = store,
                clockMillis = { now },
            )
        drainMain() // Arms the persisted alarm in AlarmManager.
        assertEquals(1, shadowAm.scheduledAlarms.size)
        val orphanIntent = shadowAm.scheduledAlarms.single().savedIntent()

        val warnings = ArrayList<String>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, msg, _ -> if (level == "W") warnings += msg }
        try {
            val claimed = alarms.claimAlarmForDelivery(orphanIntent)
            assertNotNull(claimed)
            kotlinx.coroutines.runBlocking {
                alarms.deliverClaimed(claimed)
            }
            assertTrue(
                store.load().entries.isEmpty(),
                "Orphan alarm must be dropped from persisted table",
            )
            assertTrue(
                shadowAm.scheduledAlarms.isEmpty(),
                "Orphan alarm PendingIntent must be cancelled",
            )
            assertEquals(1, warnings.size)
            assertTrue("deleted-handler" in warnings.single())
        } finally {
            SystemLog.sink = prevSink
            alarms.close()
        }
    }

    @Test
    fun staleGenerationBroadcastFromReplacedAlarmIsIgnoredAndLeavesNewAlarmIntact() {
        val context = app()
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAm = shadowOf(alarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val store = freshStore("stale-gen")
        val now = 1_767_225_600_000L

        val alarms =
            createAndroidAlarms(
                store = store,
                clockMillis = { now },
            )
        val fired = AtomicInteger(0)
        alarms.register("h") { _ -> fired.incrementAndGet() }

        alarms.set(Alarm("dup", "h", "v1", Instant.ofEpochMilli(now + 60_000L)))
        val v1Intent = Intent(shadowAm.scheduledAlarms.single().savedIntent())

        alarms.set(Alarm("dup", "h", "v2", Instant.ofEpochMilli(now + 120_000L)))
        val v2Intent = Intent(shadowAm.scheduledAlarms.single().savedIntent())

        // Delivering stale v1 must be dropped AND leave v2 in the persisted table!
        assertNull(alarms.claimAlarmForDelivery(v1Intent))
        assertEquals("v2", store.load().entries["dup"]?.payload)

        // Delivering v2 succeeds once.
        val claimedV2 = alarms.claimAlarmForDelivery(v2Intent)
        assertNotNull(claimedV2)
        assertEquals("v2", claimedV2.payload)
        assertTrue(store.load().entries.isEmpty())

        alarms.close()
    }

    /**
     * The grace window must not lose an alarm that really was dropped: if no delivery arrives
     * within the window, the delayed recheck catches it up as a missed alarm.
     */
    @Test
    fun recentlyDueAlarmWithNoDeliveryIsCaughtUpAfterTheGraceWindow() {
        val alarmManager = app().getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAm = shadowOf(alarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val store = freshStore("grace-recheck")
        val triggerAt = 1_767_226_000_000L
        var now = triggerAt + 800L
        store.save(
            AlarmTableSnapshot(
                nextGeneration = 2L,
                entries =
                    mapOf(
                        "lost" to
                            PersistedAlarm(
                                name = "lost",
                                handler = "h",
                                payload = "",
                                atMillis = triggerAt,
                                generation = 1L,
                                exact = true,
                                missed = false,
                                scheduledTriggerAtMillis = triggerAt,
                            )
                    ),
            )
        )
        val alarms = createAndroidAlarms(store = store, clockMillis = { now })
        alarms.register("h") { _ -> }
        drainMain()
        assertTrue(shadowAm.scheduledAlarms.isEmpty(), "still inside the grace window")

        // No delivery arrives; the window passes.
        now += AndroidAlarms.IN_FLIGHT_ALARM_GRACE_MS + 1_000L
        shadowOf(Looper.getMainLooper())
            .idleFor(java.time.Duration.ofMillis(AndroidAlarms.IN_FLIGHT_ALARM_GRACE_MS))
        flush()

        val entry = store.load().entries.getValue("lost")
        assertTrue(entry.missed, "an alarm that never arrived is caught up as missed")
        assertFalse(entry.exact)
        assertTrue(shadowAm.scheduledAlarms.isNotEmpty(), "and re-armed to fire once")
        alarms.close()
    }

    @Test
    fun coldStartReconcileDoesNotDowngradeInFlightExactAlarmBeforeReceiverRuns() {
        val alarmManager = app().getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAm = shadowOf(alarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val store = freshStore("cold-start-inflight")

        // Alarm was scheduled for triggerAt; cold process wakes up 800ms later to deliver it.
        val triggerAt = 1_767_226_000_000L
        var now = triggerAt + 800L
        store.save(
            AlarmTableSnapshot(
                nextGeneration = 2L,
                entries =
                    mapOf(
                        "cold-wake" to
                            PersistedAlarm(
                                name = "cold-wake",
                                handler = "h",
                                payload = "wake",
                                atMillis = triggerAt,
                                generation = 1L,
                                exact = true,
                                missed = false,
                                scheduledTriggerAtMillis = triggerAt,
                            )
                    ),
            )
        )

        val alarms =
            createAndroidAlarms(
                store = store,
                clockMillis = { now },
            )
        alarms.register("h") { _ -> }
        // Startup reconcile runs BEFORE CrowAlarmReceiver.onReceive arrives!
        drainMain()

        // Must NOT have been rewritten as missed/inexact while within the in-flight grace window.
        assertTrue(
            shadowAm.scheduledAlarms.isEmpty(),
            "In-flight alarm must not be re-armed as missed yet",
        )
        val entryAfterReconcile = store.load().entries.getValue("cold-wake")
        assertTrue(entryAfterReconcile.exact)
        assertFalse(entryAfterReconcile.missed)

        // Now CrowAlarmReceiver delivers the live exact alarm intent -> canStartForeground MUST be
        // true!
        val fireIntent =
            Intent(app(), CrowAlarmReceiver::class.java).apply {
                action = AndroidAlarms.ACTION_ALARM_FIRE
                data = AndroidAlarms.alarmUri("cold-wake")
                putExtra(AndroidAlarms.EXTRA_ALARM_NAME, "cold-wake")
                putExtra(AndroidAlarms.EXTRA_HANDLER, "h")
                putExtra(AndroidAlarms.EXTRA_PAYLOAD, "wake")
                putExtra(AndroidAlarms.EXTRA_GENERATION, 1L)
                putExtra(AndroidAlarms.EXTRA_EXACT, true)
                putExtra(AndroidAlarms.EXTRA_MISSED, false)
            }
        val claimed = alarms.claimAlarmForDelivery(fireIntent)
        assertNotNull(claimed)
        assertTrue(
            claimed.canStartForeground,
            "Live exact alarm waking a cold process must preserve canStartForeground == true",
        )
        assertTrue(store.load().entries.isEmpty())

        alarms.close()
    }
}
