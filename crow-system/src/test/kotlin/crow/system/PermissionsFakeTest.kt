package crow.system

import crow.runtime.PermissionStatus
import crow.runtime.TestProcessHost
import crow.runtime.onPermissionResult
import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.subscriberCount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PermissionsFakeTest {

    /**
     * `notifications.enabled` / `SpecialAccess.Notifications` and `alarms.exactAllowed` /
     * `SpecialAccess.ExactAlarms` are one signal each (SYSTEM.md §5), so they can never disagree.
     */
    @Test
    fun notificationAndExactAlarmStateIsOneSignalAcrossCapabilities() {
        TestProcessHost().use { process ->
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
            assertSame(
                process.assistant.isDefaultAssistant,
                process.permissions.special(SpecialAccess.AssistantRole),
            )

            assertIs<FakeNotifications>(process.notifications).setEnabled(false)
            assertFalse(process.permissions.special(SpecialAccess.Notifications).peek())
            assertIs<FakeAlarms>(process.alarms).setExactAllowed(false)
            assertFalse(process.permissions.special(SpecialAccess.ExactAlarms).peek())
            assertIs<FakeNotificationListener>(process.notificationListener).setConnected(true)
            assertTrue(process.permissions.special(SpecialAccess.NotificationListener).peek())
            assertIs<FakeAssistant>(process.assistant).setDefaultAssistant(true)
            assertTrue(process.permissions.special(SpecialAccess.AssistantRole).peek())
        }
    }

    @Test
    fun specialAccessEnumIsClosedWithExactFiveEntries() {
        assertEquals(
            listOf(
                SpecialAccess.Notifications,
                SpecialAccess.ExactAlarms,
                SpecialAccess.IgnoreBatteryOptimizations,
                SpecialAccess.NotificationListener,
                SpecialAccess.AssistantRole,
            ),
            SpecialAccess.entries,
        )
    }

    @Test
    fun nonAndroidProcessHostAutoInstallsFakePermissionsAndAllowsPreInstallOverride() {
        TestProcessHost().use { process ->
            val perms = process.permissions
            assertIs<FakePermissions>(perms)
            assertSame(perms, process.permissions)
            assertSame(perms, process.get(PermissionsProcessKey))
        }

        TestProcessHost().use { process ->
            val custom =
                FakePermissions(process).apply {
                    setStatus("android.permission.CAMERA", PermissionStatus.Granted)
                }
            process.put(PermissionsProcessKey, custom)
            assertSame(custom, process.permissions)
            assertEquals(
                PermissionStatus.Granted,
                process.permissions.status("android.permission.CAMERA").peek(),
            )
        }
    }

    @Test
    fun statusRejectsBlankCachesSignalAndUpdatesThroughPermissionResultHook() {
        TestProcessHost().use { process ->
            val fake = assertIs<FakePermissions>(process.permissions)

            assertFailsWith<IllegalArgumentException> { fake.status("") }
            assertFailsWith<IllegalArgumentException> { fake.status("   ") }
            assertFailsWith<IllegalArgumentException> {
                fake.setStatus(" ", PermissionStatus.Granted)
            }
            assertFailsWith<IllegalArgumentException> {
                fake.deliverPermissionResult(" ", PermissionStatus.Granted)
            }

            val camera = process.permissions.status("android.permission.CAMERA")
            assertSame(camera, process.permissions.status("android.permission.CAMERA"))
            assertEquals(PermissionStatus.Denied, camera.peek())

            val observed = ArrayList<PermissionStatus>()
            val hookPayloads = ArrayList<Map<String, PermissionStatus>>()
            runWithOwner(process.owner) {
                effect({ camera.value }) { status, _ -> observed += status }
                process.onPermissionResult { hookPayloads += it }
            }
            flush()
            assertEquals(listOf(PermissionStatus.Denied), observed)

            // setStatus updates the signal directly without firing the prompt hook.
            fake.setStatus("android.permission.CAMERA", PermissionStatus.Granted)
            flush()
            assertEquals(listOf(PermissionStatus.Denied, PermissionStatus.Granted), observed)
            assertTrue(hookPayloads.isEmpty())

            // deliverPermissionResult routes through ProcessHost.reportPermissionResult.
            fake.deliverPermissionResult(
                "android.permission.CAMERA",
                PermissionStatus.PermanentlyDenied,
            )
            flush()
            assertEquals(
                listOf(
                    PermissionStatus.Denied,
                    PermissionStatus.Granted,
                    PermissionStatus.PermanentlyDenied,
                ),
                observed,
            )
            assertEquals(
                listOf(mapOf("android.permission.CAMERA" to PermissionStatus.PermanentlyDenied)),
                hookPayloads,
            )

            // Delivering a result for a permission before status() is called remembers it
            // process-wide.
            fake.deliverPermissionResult(
                "android.permission.RECORD_AUDIO",
                PermissionStatus.PermanentlyDenied,
            )
            assertEquals(
                PermissionStatus.PermanentlyDenied,
                process.permissions.status("android.permission.RECORD_AUDIO").peek(),
            )
        }
    }

    @Test
    fun specialAccessSharesSignalsWithNotificationAndExactAlarmSourcesAndFlipsReactively() {
        TestProcessHost().use { process ->
            val fake = assertIs<FakePermissions>(process.permissions)

            val notif = process.permissions.special(SpecialAccess.Notifications)
            val exact = process.permissions.special(SpecialAccess.ExactAlarms)
            val battery = process.permissions.special(SpecialAccess.IgnoreBatteryOptimizations)
            val listener = process.permissions.special(SpecialAccess.NotificationListener)

            // Same signal instances as the shared internal sources S2, S4, and R8b1 delegate to.
            assertSame(process.notificationsAllowedSource.allowed, notif)
            assertSame(process.exactAlarmsAllowedSource.allowed, exact)
            assertSame(process.notificationListenerAllowedSource.allowed, listener)

            assertTrue(notif.peek())
            assertTrue(exact.peek())
            assertFalse(battery.peek())
            assertFalse(listener.peek())

            val notifLog = ArrayList<Boolean>()
            val exactLog = ArrayList<Boolean>()
            val batteryLog = ArrayList<Boolean>()
            val listenerLog = ArrayList<Boolean>()
            runWithOwner(process.owner) {
                effect({ notif.value }) { v, _ -> notifLog += v }
                effect({ exact.value }) { v, _ -> exactLog += v }
                effect({ battery.value }) { v, _ -> batteryLog += v }
                effect({ listener.value }) { v, _ -> listenerLog += v }
            }
            flush()

            // Flip via FakePermissions.
            fake.setSpecialAccess(SpecialAccess.Notifications, false)
            fake.setSpecialAccess(SpecialAccess.ExactAlarms, false)
            fake.setSpecialAccess(SpecialAccess.IgnoreBatteryOptimizations, true)
            fake.setSpecialAccess(SpecialAccess.NotificationListener, true)
            flush()
            assertEquals(listOf(true, false), notifLog)
            assertEquals(listOf(true, false), exactLog)
            assertEquals(listOf(false, true), batteryLog)
            assertEquals(listOf(false, true), listenerLog)

            // Flip via the shared internal sources (how FakeNotifications / FakeAlarms /
            // FakeNotificationListener update them).
            process.notificationsAllowedSource.set(true)
            process.exactAlarmsAllowedSource.set(true)
            process.notificationListenerAllowedSource.set(false)
            flush()
            assertEquals(listOf(true, false, true), notifLog)
            assertEquals(listOf(true, false, true), exactLog)
            assertEquals(listOf(false, true, false), listenerLog)
        }
    }

    @Test
    fun fakeOpenSettingsRecordsScreensRespectsForegroundAndCanBeBlocked() {
        TestProcessHost(initialForeground = true).use { process ->
            val fake = assertIs<FakePermissions>(process.permissions)
            assertTrue(fake.openedSettings.isEmpty())
            assertNull(fake.lastOpenedSettings)

            assertTrue(process.permissions.openSettings(SpecialAccess.Notifications))
            assertTrue(process.permissions.openSettings(SpecialAccess.ExactAlarms))
            assertTrue(process.permissions.openSettings(SpecialAccess.IgnoreBatteryOptimizations))
            assertEquals(
                listOf(
                    SpecialAccess.Notifications,
                    SpecialAccess.ExactAlarms,
                    SpecialAccess.IgnoreBatteryOptimizations,
                ),
                fake.openedSettings,
            )
            assertEquals(SpecialAccess.IgnoreBatteryOptimizations, fake.lastOpenedSettings)

            // Background process cannot open settings.
            process.setForeground(false)
            assertFalse(process.permissions.openSettings(SpecialAccess.Notifications))
            assertEquals(3, fake.openedSettings.size)

            // Explicitly blocked in foreground returns false without recording.
            process.setForeground(true)
            fake.canOpenSettings = false
            assertFalse(process.permissions.openSettings(SpecialAccess.ExactAlarms))
            assertEquals(3, fake.openedSettings.size)

            fake.clearOpenedSettings()
            assertTrue(fake.openedSettings.isEmpty())
            assertNull(fake.lastOpenedSettings)
            assertEquals(0, fake.appSettingsOpenCount)
        }
    }

    @Test
    fun fakeOpenAppSettingsCountsLaunchesRespectsForegroundAndCanBeBlocked() {
        TestProcessHost(initialForeground = true).use { process ->
            val fake = assertIs<FakePermissions>(process.permissions)
            assertEquals(0, fake.appSettingsOpenCount)

            assertTrue(process.permissions.openAppSettings())
            assertTrue(process.permissions.openAppSettings())
            assertEquals(2, fake.appSettingsOpenCount)

            process.setForeground(false)
            assertFalse(process.permissions.openAppSettings())
            assertEquals(2, fake.appSettingsOpenCount)

            process.setForeground(true)
            fake.canOpenSettings = false
            assertFalse(process.permissions.openAppSettings())
            assertEquals(2, fake.appSettingsOpenCount)

            fake.clearOpenedSettings()
            assertEquals(0, fake.appSettingsOpenCount)
        }
    }

    @Test
    fun standaloneFakePermissionsWorksWithoutProcessHost() {
        val fake = FakePermissions()
        assertEquals(PermissionStatus.Denied, fake.status("android.permission.CAMERA").peek())
        fake.deliverPermissionResult("android.permission.CAMERA", PermissionStatus.Granted)
        assertEquals(PermissionStatus.Granted, fake.status("android.permission.CAMERA").peek())

        assertTrue(fake.special(SpecialAccess.Notifications).peek())
        assertTrue(fake.special(SpecialAccess.ExactAlarms).peek())
        assertFalse(fake.special(SpecialAccess.IgnoreBatteryOptimizations).peek())

        fake.setSpecialAccess(SpecialAccess.Notifications, false)
        fake.setSpecialAccess(SpecialAccess.ExactAlarms, false)
        fake.setSpecialAccess(SpecialAccess.IgnoreBatteryOptimizations, true)
        assertFalse(fake.special(SpecialAccess.Notifications).peek())
        assertFalse(fake.special(SpecialAccess.ExactAlarms).peek())
        assertTrue(fake.special(SpecialAccess.IgnoreBatteryOptimizations).peek())

        assertTrue(fake.openSettings(SpecialAccess.IgnoreBatteryOptimizations))
        assertEquals(SpecialAccess.IgnoreBatteryOptimizations, fake.lastOpenedSettings)
        fake.close()
    }

    @OptIn(SignalInspection::class)
    @Test
    fun closingProcessHostLeavesZeroSubscribersOnPermissionSignals() {
        val process = TestProcessHost()
        val cam = process.permissions.status("android.permission.CAMERA")
        val notif = process.permissions.special(SpecialAccess.Notifications)
        val exact = process.permissions.special(SpecialAccess.ExactAlarms)
        val battery = process.permissions.special(SpecialAccess.IgnoreBatteryOptimizations)

        runWithOwner(process.owner) {
            effect({ cam.value }) { _, _ -> }
            effect({ notif.value }) { _, _ -> }
            effect({ exact.value }) { _, _ -> }
            effect({ battery.value }) { _, _ -> }
        }
        flush()
        assertEquals(1, subscriberCount(cam))
        assertEquals(1, subscriberCount(notif))
        assertEquals(1, subscriberCount(exact))
        assertEquals(1, subscriberCount(battery))

        process.close()
        assertEquals(0, subscriberCount(cam))
        assertEquals(0, subscriberCount(notif))
        assertEquals(0, subscriberCount(exact))
        assertEquals(0, subscriberCount(battery))
    }
}
