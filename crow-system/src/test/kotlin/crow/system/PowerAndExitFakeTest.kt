package crow.system

import crow.runtime.TestProcessHost
import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.subscriberCount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PowerAndExitFakeTest {

    @Test
    fun processHostPowerInstallsFakePowerByDefaultWithSafeDefaults() {
        TestProcessHost().use { process ->
            val power = process.power
            assertIs<FakePower>(power)
            assertSame(power, process.power)
            assertSame(power, process.get(PowerProcessKey))
            assertEquals(ThermalStatus.None, power.thermalStatus.peek())
            assertFalse(power.isPowerSaveMode.peek())
            assertFalse(power.isCharging.peek())
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun fakePowerUpdatesAllThreeSignalsReactivelyAndCleansUpOnOwnerDispose() {
        TestProcessHost().use { process ->
            val fake = FakePower(
                initialThermalStatus = ThermalStatus.Light,
                initialPowerSaveMode = false,
                initialCharging = true,
            )
            process.put(PowerProcessKey, fake)
            assertSame(fake, process.power)

            val thermalLog = ArrayList<ThermalStatus>()
            val saveLog = ArrayList<Boolean>()
            val chargingLog = ArrayList<Boolean>()
            runWithOwner(process.owner) {
                effect({ process.power.thermalStatus.value }) { v, _ -> thermalLog += v }
                effect({ process.power.isPowerSaveMode.value }) { v, _ -> saveLog += v }
                effect({ process.power.isCharging.value }) { v, _ -> chargingLog += v }
            }
            flush()
            assertEquals(listOf(ThermalStatus.Light), thermalLog)
            assertEquals(listOf(false), saveLog)
            assertEquals(listOf(true), chargingLog)

            fake.setThermalStatus(ThermalStatus.Severe)
            flush()
            fake.setThermalStatus(ThermalStatus.Severe) // duplicate no-op
            flush()
            fake.setThermalStatus(ThermalStatus.Critical)
            fake.setPowerSaveMode(true)
            fake.setCharging(false)
            flush()

            assertEquals(
                listOf(ThermalStatus.Light, ThermalStatus.Severe, ThermalStatus.Critical),
                thermalLog,
            )
            assertEquals(listOf(false, true), saveLog)
            assertEquals(listOf(true, false), chargingLog)

            process.owner.dispose()
            assertEquals(0, subscriberCount(fake.thermalStatus))
            assertEquals(0, subscriberCount(fake.isPowerSaveMode))
            assertEquals(0, subscriberCount(fake.isCharging))
        }
    }

    @Test
    fun processHostLastExitDefaultsToNullAndIsControllableViaFakeProcessExit() {
        TestProcessHost().use { process ->
            assertNull(process.lastExit)
            val source = assertIs<FakeProcessExit>(process.get(LastExitProcessKey))
            val exit = ProcessExit(ProcessExitReason.Crash, timestampMillis = 1234L, description = "oom")
            source.set(exit)
            assertEquals(exit, process.lastExit)
        }

        TestProcessHost().use { process ->
            val forced = ProcessExit(ProcessExitReason.UserRequested, timestampMillis = 5678L)
            process.put(LastExitProcessKey, FakeProcessExit(forced))
            assertEquals(forced, process.lastExit)
        }
    }
}
