package crow.system

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import crow.runtime.HostLifecycle
import crow.runtime.PermissionStatus
import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.subscriberCount
import crow.ui.node.CrowApplication
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = CrowApplication::class)
class PermissionsAndroidTest {

    @Test
    fun androidProcessHostAttachesSingleAndroidPermissionsSharingNotificationAndExactAlarmSources() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost

        val perms = process.permissions
        assertFalse(perms is FakePermissions)
        assertSame(perms, process.permissions)
        assertSame(perms, process.get(PermissionsProcessKey))
        assertSame(
            process.notificationsAllowedSource.allowed,
            perms.special(SpecialAccess.Notifications),
        )
        assertSame(
            process.exactAlarmsAllowedSource.allowed,
            perms.special(SpecialAccess.ExactAlarms),
        )
        assertSame(
            process.notificationListenerAllowedSource.allowed,
            perms.special(SpecialAccess.NotificationListener),
        )
        assertSame(
            process.assistantAllowedSource.allowed,
            perms.special(SpecialAccess.AssistantRole),
        )
    }

    @Test
    fun appHostPermissionResultUpdatesProcessStatusImmediatelyWithoutLifecycleChange() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        val activity = ctrl.get()
        try {
            val cameraStatus = process.permissions.status("android.permission.CAMERA")
            val audioStatus = process.permissions.status("android.permission.RECORD_AUDIO")
            assertEquals(PermissionStatus.Denied, cameraStatus.peek())
            assertEquals(PermissionStatus.Denied, audioStatus.peek())

            val cameraLog = ArrayList<PermissionStatus>()
            val audioLog = ArrayList<PermissionStatus>()
            val fgLog = ArrayList<Boolean>()
            runWithOwner(process.owner) {
                effect({ cameraStatus.value }) { s, _ -> cameraLog += s }
                effect({ audioStatus.value }) { s, _ -> audioLog += s }
                effect({ process.isForeground.value }) { fg, _ -> fgLog += fg }
            }
            flush()
            assertEquals(listOf(PermissionStatus.Denied), cameraLog)
            assertEquals(listOf(PermissionStatus.Denied), audioLog)
            assertEquals(listOf(true), fgLog)

            // Request through real CrowActivity/AndroidAppHost and deliver OS result without
            // pausing or stopping the Activity.
            var callbackMap: Map<String, PermissionStatus>? = null
            activity.appHost.requestPermissions(
                listOf("android.permission.CAMERA", "android.permission.RECORD_AUDIO")
            ) { map ->
                callbackMap = map
            }

            activity.onRequestPermissionsResult(
                0x4400,
                arrayOf("android.permission.CAMERA", "android.permission.RECORD_AUDIO"),
                intArrayOf(PackageManager.PERMISSION_GRANTED, PackageManager.PERMISSION_DENIED),
            )

            assertEquals(
                mapOf(
                    "android.permission.CAMERA" to PermissionStatus.Granted,
                    "android.permission.RECORD_AUDIO" to PermissionStatus.PermanentlyDenied,
                ),
                callbackMap,
            )
            assertEquals(PermissionStatus.Granted, cameraStatus.peek())
            assertEquals(PermissionStatus.PermanentlyDenied, audioStatus.peek())
            assertEquals(listOf(PermissionStatus.Denied, PermissionStatus.Granted), cameraLog)
            assertEquals(
                listOf(PermissionStatus.Denied, PermissionStatus.PermanentlyDenied),
                audioLog,
            )
            // No foreground/background transition occurred.
            assertEquals(listOf(true), fgLog)
            assertEquals(HostLifecycle.Active, activity.appHost.lifecycle.peek())
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun permanentlyDeniedIsRememberedProcessWidePreservedWhenStillDeniedAndClearedOnSettingsGrant() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        // Ensure AndroidPermissions is attached before the prompt so it remembers PermanentlyDenied
        // even for a permission whose status() has not been read yet.
        val perms = process.permissions

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        val activity = ctrl.get()
        try {
            activity.appHost.requestPermission("android.permission.ACCESS_FINE_LOCATION") {}
            activity.onRequestPermissionsResult(
                0x4400,
                arrayOf("android.permission.ACCESS_FINE_LOCATION"),
                intArrayOf(PackageManager.PERMISSION_DENIED),
            )

            // First read after the prompt already sees PermanentlyDenied.
            val loc = perms.status("android.permission.ACCESS_FINE_LOCATION")
            assertEquals(PermissionStatus.PermanentlyDenied, loc.peek())

            // Returning from Settings without granting preserves PermanentlyDenied.
            ctrl.pause().stop()
            assertFalse(process.isForeground.peek())
            ctrl.restart().resume()
            assertTrue(process.isForeground.peek())
            assertEquals(PermissionStatus.PermanentlyDenied, loc.peek())

            // Granting in Settings and returning to foreground transitions to Granted and clears
            // memory.
            ctrl.pause().stop()
            assertFalse(process.isForeground.peek())
            shadowOf(app).grantPermissions("android.permission.ACCESS_FINE_LOCATION")
            ctrl.restart().resume()
            assertTrue(process.isForeground.peek())
            assertEquals(PermissionStatus.Granted, loc.peek())

            // Later revoking in Settings transitions back to Denied (not PermanentlyDenied).
            ctrl.pause().stop()
            assertFalse(process.isForeground.peek())
            shadowOf(app).denyPermissions("android.permission.ACCESS_FINE_LOCATION")
            ctrl.restart().resume()
            assertTrue(process.isForeground.peek())
            assertEquals(PermissionStatus.Denied, loc.peek())
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun notificationsSpecialAccessRefreshesOnForegroundBlockStateBroadcastAndPostNotificationsResult() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(nm).setNotificationsEnabled(false)

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        val activity = ctrl.get()
        try {
            val notifAllowed = process.permissions.special(SpecialAccess.Notifications)
            assertFalse(notifAllowed.peek())

            val log = ArrayList<Boolean>()
            runWithOwner(process.owner) {
                effect({ notifAllowed.value }) { v, _ -> log += v }
            }
            flush()
            assertEquals(listOf(false), log)

            // 1. Grant via POST_NOTIFICATIONS runtime dialog without foreground transition.
            shadowOf(nm).setNotificationsEnabled(true)
            activity.appHost.requestPermission("android.permission.POST_NOTIFICATIONS") {}
            // The user grants it in the dialog, which also flips checkSelfPermission on a phone.
            shadowOf(app).grantPermissions("android.permission.POST_NOTIFICATIONS")
            activity.onRequestPermissionsResult(
                0x4400,
                arrayOf("android.permission.POST_NOTIFICATIONS"),
                intArrayOf(PackageManager.PERMISSION_GRANTED),
            )
            assertTrue(notifAllowed.peek())
            assertEquals(listOf(false, true), log)

            // 2. Toggle via ACTION_APP_BLOCK_STATE_CHANGED broadcast while staying in foreground.
            shadowOf(nm).setNotificationsEnabled(false)
            app.sendBroadcast(Intent(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED))
            shadowOf(app.mainLooper).idle()
            assertFalse(notifAllowed.peek())
            assertEquals(listOf(false, true, false), log)

            // 3. Re-enable in Settings and return to foreground.
            ctrl.pause().stop()
            shadowOf(nm).setNotificationsEnabled(true)
            ctrl.restart().resume()
            assertTrue(notifAllowed.peek())
            assertEquals(listOf(false, true, false, true), log)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun exactAlarmsSpecialAccessOnApi34RefreshesOnForegroundAndBroadcast() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        ShadowAlarmManager.setCanScheduleExactAlarms(false)

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            val exact = process.permissions.special(SpecialAccess.ExactAlarms)
            assertFalse(exact.peek())

            val log = ArrayList<Boolean>()
            runWithOwner(process.owner) {
                effect({ exact.value }) { v, _ -> log += v }
            }
            flush()
            assertEquals(listOf(false), log)

            // 1. Updates immediately on ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
            // broadcast.
            ShadowAlarmManager.setCanScheduleExactAlarms(true)
            app.sendBroadcast(
                Intent(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)
            )
            shadowOf(app.mainLooper).idle()
            assertTrue(exact.peek())
            assertEquals(listOf(false, true), log)

            // 2. Updates when returning to foreground after changing in Settings.
            ctrl.pause().stop()
            ShadowAlarmManager.setCanScheduleExactAlarms(false)
            ctrl.restart().resume()
            assertFalse(exact.peek())
            assertEquals(listOf(false, true, false), log)
        } finally {
            ShadowAlarmManager.setCanScheduleExactAlarms(false)
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [30], application = CrowApplication::class)
    fun exactAlarmsBelowApi31IsAlwaysTrueAndOpenSettingsReturnsFalse() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            val exact = process.permissions.special(SpecialAccess.ExactAlarms)
            assertTrue(exact.peek())

            registerSettingsHandler(
                app,
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                withPackageUri = true,
            )
            assertFalse(process.permissions.openSettings(SpecialAccess.ExactAlarms))
            assertNull(shadowOf(ctrl.get()).nextStartedActivity)
            assertNull(shadowOf(app).nextStartedActivity)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun ignoreBatteryOptimizationsRefreshesOnForegroundReturn() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setIgnoringBatteryOptimizations(app.packageName, false)

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            val ignoring = process.permissions.special(SpecialAccess.IgnoreBatteryOptimizations)
            assertFalse(ignoring.peek())

            val log = ArrayList<Boolean>()
            runWithOwner(process.owner) {
                effect({ ignoring.value }) { v, _ -> log += v }
            }
            flush()
            assertEquals(listOf(false), log)

            ctrl.pause().stop()
            shadowOf(pm).setIgnoringBatteryOptimizations(app.packageName, true)
            ctrl.restart().resume()
            assertTrue(ignoring.peek())
            assertEquals(listOf(false, true), log)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun openSettingsLaunchesExactPlaySafeIntentsAndHandlesMissingActivityHandlerAndErrors() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val perms = process.permissions

        // Register handlers for all three Settings screens.
        registerSettingsHandler(
            app,
            Settings.ACTION_APP_NOTIFICATION_SETTINGS,
            withPackageUri = false,
        )
        registerSettingsHandler(
            app,
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            withPackageUri = true,
        )
        registerSettingsHandler(
            app,
            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
            withPackageUri = false,
        )

        // 1. No foreground activity -> returns false and launches nothing.
        assertFalse(process.isForeground.peek())
        assertFalse(perms.openSettings(SpecialAccess.Notifications))
        assertFalse(perms.openSettings(SpecialAccess.ExactAlarms))
        assertFalse(perms.openSettings(SpecialAccess.IgnoreBatteryOptimizations))
        assertNull(shadowOf(app).nextStartedActivity)

        // 2. Foreground activity active -> launches the exact intent for each SpecialAccess.
        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        val activity = ctrl.get()
        try {
            assertTrue(perms.openSettings(SpecialAccess.Notifications))
            val notifIntent = shadowOf(activity).nextStartedActivity
            assertNotNull(notifIntent)
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, notifIntent.action)
            assertEquals(app.packageName, notifIntent.getStringExtra(Settings.EXTRA_APP_PACKAGE))

            assertTrue(perms.openSettings(SpecialAccess.ExactAlarms))
            val exactIntent = shadowOf(activity).nextStartedActivity
            assertNotNull(exactIntent)
            assertEquals(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, exactIntent.action)
            assertEquals(Uri.fromParts("package", app.packageName, null), exactIntent.data)

            assertTrue(perms.openSettings(SpecialAccess.IgnoreBatteryOptimizations))
            val batteryIntent = shadowOf(activity).nextStartedActivity
            assertNotNull(batteryIntent)
            assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, batteryIntent.action)
            assertNull(batteryIntent.data)

            assertTrue(perms.openSettings(SpecialAccess.NotificationListener))
            val listenerIntent = shadowOf(activity).nextStartedActivity
            assertNotNull(listenerIntent)
            assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, listenerIntent.action)
            assertNull(listenerIntent.data)

            // 3. startActivity throws ActivityNotFoundException / SecurityException -> returns
            // false, never throws.
            activity.throwOnStartActivity = ActivityNotFoundException("missing settings")
            assertFalse(perms.openSettings(SpecialAccess.Notifications))

            activity.throwOnStartActivity = SecurityException("background start blocked")
            assertFalse(perms.openSettings(SpecialAccess.ExactAlarms))
            activity.throwOnStartActivity = null
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    /**
     * On Android too, S2's, S4's and S6's views of the same state are one signal (SYSTEM.md §5).
     */
    @Test
    fun androidNotificationAndExactAlarmStateIsOneSignalAcrossCapabilities() {
        val process = (RuntimeEnvironment.getApplication() as CrowApplication).processHost
        assertSame(
            process.notifications.enabled,
            process.permissions.special(SpecialAccess.Notifications),
        )
        assertSame(
            process.alarms.exactAllowed,
            process.permissions.special(SpecialAccess.ExactAlarms),
        )
        assertSame(
            process.notificationListener.connected,
            process.permissions.special(SpecialAccess.NotificationListener),
        )
    }

    @Test
    fun openSettingsReturnsFalseWhenTheSettingsScreenCannotOpen() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val perms = process.permissions

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            // What a phone does when no Settings screen handles the intent.
            ctrl.get().throwOnStartActivity =
                android.content.ActivityNotFoundException("no settings screen")
            assertFalse(perms.openSettings(SpecialAccess.Notifications))
            assertFalse(perms.openSettings(SpecialAccess.ExactAlarms))
            assertFalse(perms.openSettings(SpecialAccess.IgnoreBatteryOptimizations))
            assertFalse(perms.openSettings(SpecialAccess.NotificationListener))
            assertNull(shadowOf(ctrl.get()).nextStartedActivity)
            assertNull(shadowOf(app).nextStartedActivity)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun openSettingsSucceedsWhenPermissionsAccessedLazilyAfterActivityAlreadyStarted() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        registerSettingsHandler(
            app,
            Settings.ACTION_APP_NOTIFICATION_SETTINGS,
            withPackageUri = false,
        )

        // Start Activity BEFORE touching process.permissions for the first time.
        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            assertTrue(process.isForeground.peek())
            assertTrue(process.permissions.openSettings(SpecialAccess.Notifications))
            val started = shadowOf(app).nextStartedActivity
            assertNotNull(started)
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, started.action)
            assertTrue((started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun openAppSettingsLaunchesAppInfoIntentInForegroundAndFailsSafelyOtherwise() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val perms = process.permissions
        registerSettingsHandler(
            app,
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            withPackageUri = true,
        )

        // 1. Backgrounded -> returns false and launches nothing.
        assertFalse(process.isForeground.peek())
        assertFalse(perms.openAppSettings())
        assertNull(shadowOf(app).nextStartedActivity)

        // 2. Foregrounded -> launches App Info for this app's package URI.
        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        val activity = ctrl.get()
        try {
            assertTrue(perms.openAppSettings())
            val intent = shadowOf(activity).nextStartedActivity
            assertNotNull(intent)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
            assertEquals(Uri.fromParts("package", app.packageName, null), intent.data)

            // 3. startActivity throws -> returns false without throwing.
            activity.throwOnStartActivity = ActivityNotFoundException("missing app info")
            assertFalse(perms.openAppSettings())
            activity.throwOnStartActivity = SecurityException("blocked")
            assertFalse(perms.openAppSettings())
            activity.throwOnStartActivity = null
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun openAppSettingsWorksWhenPermissionsAccessedLazilyAfterActivityStarted() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        registerSettingsHandler(
            app,
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            withPackageUri = true,
        )

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            assertTrue(process.isForeground.peek())
            assertTrue(process.permissions.openAppSettings())
            val started = shadowOf(app).nextStartedActivity
            assertNotNull(started)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, started.action)
            assertEquals(Uri.fromParts("package", app.packageName, null), started.data)
            assertTrue((started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun disposingProcessOwnerUnregistersObserversAndLeavesZeroSubscribers() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val cam = process.permissions.status("android.permission.CAMERA")
        val notif = process.permissions.special(SpecialAccess.Notifications)
        val exact = process.permissions.special(SpecialAccess.ExactAlarms)
        val battery = process.permissions.special(SpecialAccess.IgnoreBatteryOptimizations)
        val listener = process.permissions.special(SpecialAccess.NotificationListener)
        val assistant = process.permissions.special(SpecialAccess.AssistantRole)

        runWithOwner(process.owner) {
            effect({ cam.value }) { _, _ -> }
            effect({ notif.value }) { _, _ -> }
            effect({ exact.value }) { _, _ -> }
            effect({ battery.value }) { _, _ -> }
            effect({ listener.value }) { _, _ -> }
            effect({ assistant.value }) { _, _ -> }
        }
        flush()

        assertTrue(subscriberCount(cam) > 0)
        assertTrue(subscriberCount(notif) > 0)
        assertTrue(subscriberCount(exact) > 0)
        assertTrue(subscriberCount(battery) > 0)
        assertTrue(subscriberCount(listener) > 0)
        assertTrue(subscriberCount(assistant) > 0)

        process.owner.dispose()

        assertEquals(0, subscriberCount(cam))
        assertEquals(0, subscriberCount(notif))
        assertEquals(0, subscriberCount(exact))
        assertEquals(0, subscriberCount(battery))
        assertEquals(0, subscriberCount(listener))
        assertEquals(0, subscriberCount(assistant))
        assertEquals(0, subscriberCount(process.isForeground))
    }

    private fun registerSettingsHandler(
        app: CrowApplication,
        action: String,
        withPackageUri: Boolean,
    ) {
        val component =
            ComponentName("com.android.settings", "com.android.settings.SettingsActivity")
        val shadowPm = shadowOf(app.packageManager)
        shadowPm.addActivityIfNotPresent(component)
        val filter =
            IntentFilter(action).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                if (withPackageUri) {
                    addDataScheme("package")
                }
            }
        shadowPm.addIntentFilterForActivity(component, filter)
    }
}
