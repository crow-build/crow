package crow.system

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.PowerManager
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = CrowApplication::class)
class PowerAndExitAndroidTest {

    @Test
    fun androidPowerReadsInitialStateAndTracksAllSevenThermalLevels() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setCurrentThermalStatus(PowerManager.THERMAL_STATUS_LIGHT)
        shadowOf(pm).setIsPowerSaveMode(true)
        // Plugged in with a full battery: still "charging" (plugged in), not "not charging".
        app.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_USB)
                .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_FULL)
        )

        val power = app.processHost.power
        assertFalse(power is FakePower)
        assertSame(power, app.processHost.power)
        assertEquals(ThermalStatus.Light, power.thermalStatus.peek())
        assertTrue(power.isPowerSaveMode.peek())
        assertTrue(power.isCharging.peek())

        val seen = ArrayList<ThermalStatus>()
        runWithOwner(app.processHost.owner) {
            effect({ power.thermalStatus.value }) { v, _ -> seen += v }
        }
        flush()

        val levels =
            listOf(
                PowerManager.THERMAL_STATUS_NONE to ThermalStatus.None,
                PowerManager.THERMAL_STATUS_LIGHT to ThermalStatus.Light,
                PowerManager.THERMAL_STATUS_MODERATE to ThermalStatus.Moderate,
                PowerManager.THERMAL_STATUS_SEVERE to ThermalStatus.Severe,
                PowerManager.THERMAL_STATUS_CRITICAL to ThermalStatus.Critical,
                PowerManager.THERMAL_STATUS_EMERGENCY to ThermalStatus.Emergency,
                PowerManager.THERMAL_STATUS_SHUTDOWN to ThermalStatus.Shutdown,
            )
        for ((raw, expected) in levels) {
            shadowOf(pm).setCurrentThermalStatus(raw)
            shadowOf(app.mainLooper).idle()
            assertEquals(expected, power.thermalStatus.peek(), "raw thermal status $raw")
        }
        assertEquals(
            listOf(
                ThermalStatus.Light,
                ThermalStatus.None,
                ThermalStatus.Light,
                ThermalStatus.Moderate,
                ThermalStatus.Severe,
                ThermalStatus.Critical,
                ThermalStatus.Emergency,
                ThermalStatus.Shutdown,
            ),
            seen,
        )
    }

    @Test
    fun androidPowerTracksPowerSaveAndChargingBroadcasts() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setIsPowerSaveMode(false)
        app.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_PLUGGED, 0)
        )

        val power = app.processHost.power
        assertFalse(power.isPowerSaveMode.peek())
        assertFalse(power.isCharging.peek())

        val saveLog = ArrayList<Boolean>()
        val chargingLog = ArrayList<Boolean>()
        runWithOwner(app.processHost.owner) {
            effect({ power.isPowerSaveMode.value }) { v, _ -> saveLog += v }
            effect({ power.isCharging.value }) { v, _ -> chargingLog += v }
        }
        flush()

        shadowOf(pm).setIsPowerSaveMode(true)
        app.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        shadowOf(app.mainLooper).idle()
        assertTrue(power.isPowerSaveMode.peek())

        app.sendBroadcast(Intent(Intent.ACTION_POWER_CONNECTED))
        shadowOf(app.mainLooper).idle()
        assertTrue(power.isCharging.peek())

        app.sendBroadcast(Intent(Intent.ACTION_POWER_DISCONNECTED))
        shadowOf(app.mainLooper).idle()
        assertFalse(power.isCharging.peek())

        assertEquals(listOf(false, true), saveLog)
        assertEquals(listOf(false, true, false), chargingLog)
    }

    @Test
    @Config(sdk = [28], application = CrowApplication::class)
    fun androidPowerReportsThermalNoneOnApi28WhileStillTrackingPowerSaveAndCharging() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val power = app.processHost.power

        assertEquals(ThermalStatus.None, power.thermalStatus.peek())

        shadowOf(pm).setIsPowerSaveMode(true)
        app.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        shadowOf(app.mainLooper).idle()
        assertTrue(power.isPowerSaveMode.peek())

        app.sendBroadcast(Intent(Intent.ACTION_POWER_CONNECTED))
        shadowOf(app.mainLooper).idle()
        assertTrue(power.isCharging.peek())
    }

    @OptIn(SignalInspection::class)
    @Test
    fun androidPowerUnregistersReceiversAndListenersOnOwnerDispose() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val power = app.processHost.power

        runWithOwner(app.processHost.owner) {
            effect({ power.thermalStatus.value }) { _, _ -> }
            effect({ power.isPowerSaveMode.value }) { _, _ -> }
            effect({ power.isCharging.value }) { _, _ -> }
        }
        flush()
        assertTrue(subscriberCount(power.thermalStatus) > 0)

        app.processHost.owner.dispose()
        assertEquals(0, subscriberCount(power.thermalStatus))
        assertEquals(0, subscriberCount(power.isPowerSaveMode))
        assertEquals(0, subscriberCount(power.isCharging))
        assertTrue(shadowOf(pm).thermalStatusListeners.isEmpty())

        // Further platform broadcasts or thermal changes after disposal must not update signals.
        shadowOf(pm).setCurrentThermalStatus(PowerManager.THERMAL_STATUS_CRITICAL)
        app.sendBroadcast(Intent(Intent.ACTION_POWER_CONNECTED))
        shadowOf(app.mainLooper).idle()
        assertEquals(ThermalStatus.None, power.thermalStatus.peek())
        assertFalse(power.isCharging.peek())
    }

    private fun exitInfo(
        packageName: String,
        reason: Int,
        timestampMillis: Long,
        description: String?,
    ): ApplicationExitInfo =
        ReflectionHelpers.callConstructor(ApplicationExitInfo::class.java).apply {
            ReflectionHelpers.callInstanceMethod<Unit>(
                this,
                "setProcessName",
                ReflectionHelpers.ClassParameter.from(String::class.java, packageName),
            )
            ReflectionHelpers.callInstanceMethod<Unit>(
                this,
                "setReason",
                ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, reason),
            )
            ReflectionHelpers.callInstanceMethod<Unit>(
                this,
                "setTimestamp",
                ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, timestampMillis),
            )
            ReflectionHelpers.callInstanceMethod<Unit>(
                this,
                "setDescription",
                ReflectionHelpers.ClassParameter.from(String::class.java, description),
            )
        }

    @Test
    fun androidLastExitReadsOncePerProcessStartAndCachesTheResult() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am)
            .addApplicationExitInfo(
                exitInfo(
                    packageName = app.packageName,
                    reason = ApplicationExitInfo.REASON_USER_REQUESTED,
                    timestampMillis = 1_700_000_000_000L,
                    description = "force-stop",
                )
            )

        val first = assertNotNull(app.processHost.lastExit)
        assertEquals(ProcessExitReason.UserRequested, first.reason)
        assertEquals(1_700_000_000_000L, first.timestampMillis)
        assertEquals("force-stop", first.description)

        // Adding another historical exit info later must not change the cached startup snapshot.
        shadowOf(am)
            .addApplicationExitInfo(
                exitInfo(
                    packageName = app.packageName,
                    reason = ApplicationExitInfo.REASON_CRASH,
                    timestampMillis = 1_700_000_999_000L,
                    description = "later",
                )
            )
        assertEquals(first, app.processHost.lastExit)
    }

    @Test
    fun androidLastExitMapsAllExitReasonsAndReturnsNullWhenEmpty() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        assertNull(app.processHost.lastExit)

        val cases =
            listOf(
                ApplicationExitInfo.REASON_USER_REQUESTED to ProcessExitReason.UserRequested,
                ApplicationExitInfo.REASON_LOW_MEMORY to ProcessExitReason.LowMemory,
                ApplicationExitInfo.REASON_CRASH to ProcessExitReason.Crash,
                ApplicationExitInfo.REASON_CRASH_NATIVE to ProcessExitReason.NativeCrash,
                ApplicationExitInfo.REASON_ANR to ProcessExitReason.Anr,
                ApplicationExitInfo.REASON_SIGNALED to ProcessExitReason.Signaled,
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to
                    ProcessExitReason.ExcessiveResource,
                ApplicationExitInfo.REASON_EXIT_SELF to ProcessExitReason.ExitSelf,
                ApplicationExitInfo.REASON_OTHER to ProcessExitReason.Other,
                ApplicationExitInfo.REASON_UNKNOWN to ProcessExitReason.Other,
                ApplicationExitInfo.REASON_PERMISSION_CHANGE to ProcessExitReason.Other,
            )
        for ((platformReason, expected) in cases) {
            assertEquals(
                expected,
                AndroidProcessExitSource.mapExitReason(platformReason),
                "platformReason=$platformReason",
            )
        }
    }

    @Test
    @Config(sdk = [29], application = CrowApplication::class)
    fun androidLastExitReturnsNullOnApi29() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        assertNull(app.processHost.lastExit)
    }
}
