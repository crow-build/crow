package crow.system

import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.signal
import crow.ui.test.TestProcessHost
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class FakeAlarmsTest {

    @Test
    fun nonAndroidProcessHostInstallsFakeAlarmsOnSharedClockAndFiresExactAlarmOnce() {
        TestProcessHost().use { host ->
            val alarms = host.alarms
            val fake = assertIs<FakeAlarms>(alarms)
            assertSame(alarms, host.alarms)
            assertTrue(alarms.exactAllowed.peek())

            val received = ArrayList<Triple<String, Boolean, Boolean?>>()
            val reactiveCounter = signal(0)
            alarms.register("raven-timer") { payload ->
                // Handlers start on Dispatchers.Crow and may write signals directly.
                reactiveCounter.value = reactiveCounter.peek() + 1
                received +=
                    Triple(payload, canStartForeground, AlarmForegroundEligibility.current())
            }

            val startMillis = host.systemClock.nowMillis
            alarms.set(
                Alarm(
                    name = "timer:42",
                    handler = "raven-timer",
                    payload = "42",
                    at = Instant.ofEpochMilli(startMillis + 5.minutes.inWholeMilliseconds),
                )
            )
            assertEquals(1, fake.pending.size)
            assertTrue(fake.pending.single().exact)
            assertFalse(fake.pending.single().missed)

            // Advancing short of trigger time does not fire.
            fake.advanceBy(4.minutes)
            assertTrue(received.isEmpty())
            assertEquals(1, fake.pending.size)

            // Reaching trigger time fires once with canStartForeground == true and S5 thread
            // context.
            fake.advanceBy(1.minutes)
            assertEquals(listOf(Triple<String, Boolean, Boolean?>("42", true, true)), received)
            assertEquals(1, reactiveCounter.peek())
            assertTrue(fake.pending.isEmpty())
            assertNull(
                AlarmForegroundEligibility.current(),
                "Thread context must clear after handler finishes",
            )

            // Advancing further never fires the same alarm again (at-most-once).
            fake.advanceBy(30.minutes)
            assertEquals(1, received.size)
        }
    }

    @Test
    fun alarmValidationEnforcesNonBlankNamesAnd8KbUtf8PayloadCeiling() {
        val now = Instant.ofEpochMilli(TestSystemClock.DEFAULT_INITIAL_TIME_MILLIS)
        assertFailsWith<IllegalArgumentException> { Alarm(name = "  ", handler = "h", at = now) }
        assertFailsWith<IllegalArgumentException> { Alarm(name = "a", handler = "", at = now) }

        val maxUtf8 = "中".repeat(2730) + "ab" // 8192 bytes UTF-8
        assertEquals(MAX_PAYLOAD_BYTES, maxUtf8.encodeToByteArray().size)
        Alarm(name = "ok", handler = "h", payload = maxUtf8, at = now)

        assertFailsWith<IllegalArgumentException> {
            Alarm(name = "too-big", handler = "h", payload = maxUtf8 + "c", at = now)
        }
    }

    @Test
    fun duplicateRegistrationThrowsAndDebugBuildChecksHandlerAtSetCallSite() {
        TestProcessHost(isDebug = true).use { host ->
            val alarms = host.alarms
            alarms.register("h") { _ -> }
            assertFailsWith<IllegalArgumentException> {
                alarms.register("h") { _ -> }
            }

            val at = Instant.ofEpochMilli(host.systemClock.nowMillis + 60_000L)
            val err =
                assertFailsWith<IllegalStateException> {
                    alarms.set(Alarm(name = "a1", handler = "typo", payload = "", at = at))
                }
            assertTrue("typo" in err.message.orEmpty() && "alarms.set" in err.message.orEmpty())

            // In release builds, set() does not throw for an unregistered handler; delivery drops
            // it as orphan.
            host.setDebug(false)
            alarms.set(Alarm(name = "a1", handler = "typo", payload = "", at = at))
            val warnings = ArrayList<String>()
            val prevSink = SystemLog.sink
            SystemLog.sink = { level, _, msg, _ -> if (level == "W") warnings += msg }
            try {
                (alarms as FakeAlarms).advanceBy(2.minutes)
                assertTrue(alarms.pending.isEmpty())
                assertEquals(1, warnings.size)
                assertTrue("typo" in warnings.single())
            } finally {
                SystemLog.sink = prevSink
            }
        }
    }

    @Test
    fun replaceAndCancelSemanticsPreventStaleDeliveries() {
        TestProcessHost().use { host ->
            val fake = host.alarms as FakeAlarms
            val fired = ArrayList<String>()
            fake.register("h") { payload -> fired += payload }

            val base = host.systemClock.nowMillis
            fake.set(
                Alarm(
                    name = "job",
                    handler = "h",
                    payload = "v1",
                    at = Instant.ofEpochMilli(base + 60_000L),
                )
            )
            // Replace with later time & payload v2.
            fake.set(
                Alarm(
                    name = "job",
                    handler = "h",
                    payload = "v2",
                    at = Instant.ofEpochMilli(base + 180_000L),
                )
            )
            assertEquals(1, fake.pending.size)
            assertEquals("v2", fake.pending.single().alarm.payload)

            fake.advanceBy(2.minutes)
            assertTrue(fired.isEmpty(), "Replaced v1 alarm must not fire at old time")

            fake.advanceBy(2.minutes)
            assertEquals(listOf("v2"), fired)

            // Cancel removes pending alarm before it fires.
            fake.set(
                Alarm(
                    name = "cancel-me",
                    handler = "h",
                    payload = "nope",
                    at = Instant.ofEpochMilli(host.systemClock.nowMillis + 60_000L),
                )
            )
            fake.cancel("cancel-me")
            assertTrue(fake.pending.isEmpty())
            fake.advanceBy(5.minutes)
            assertEquals(listOf("v2"), fired)

            assertFailsWith<IllegalArgumentException> { fake.cancel("  ") }
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun setExactAllowedReactsDowngradesAndUpgradesPendingAlarms() {
        TestProcessHost().use { host ->
            val fake = host.alarms as FakeAlarms
            val seenAllowed = ArrayList<Boolean>()
            runWithOwner(host.owner) {
                effect({ fake.exactAllowed.value }) { allowed, _ -> seenAllowed += allowed }
            }
            flush()
            assertEquals(listOf(true), seenAllowed)

            val deliveries = ArrayList<Pair<String, Boolean>>()
            fake.register("h") { payload -> deliveries += payload to canStartForeground }

            val base = host.systemClock.nowMillis
            fake.set(
                Alarm(
                    "a1",
                    "h",
                    "first",
                    Instant.ofEpochMilli(base + 5.minutes.inWholeMilliseconds),
                )
            )
            fake.set(
                Alarm(
                    "a2",
                    "h",
                    "second",
                    Instant.ofEpochMilli(base + 10.minutes.inWholeMilliseconds),
                )
            )
            assertTrue(fake.pending.all { it.exact })

            // Revoke exact alarms -> reactive signal updates and pending alarms downgrade to
            // inexact.
            fake.setExactAllowed(false)
            assertEquals(listOf(true, false), seenAllowed)
            assertTrue(fake.pending.all { !it.exact })

            // Setting a new alarm while disallowed succeeds without throwing (downgraded to
            // inexact).
            fake.set(
                Alarm(
                    "a3",
                    "h",
                    "third",
                    Instant.ofEpochMilli(base + 15.minutes.inWholeMilliseconds),
                )
            )
            assertFalse(fake.pending.first { it.alarm.name == "a3" }.exact)

            // Fire a1 while disallowed -> canStartForeground == false.
            fake.advanceBy(5.minutes)
            assertEquals(listOf("first" to false), deliveries)

            // Grant exact alarms -> remaining pending alarms upgrade back to exact.
            fake.setExactAllowed(true)
            assertEquals(listOf(true, false, true), seenAllowed)
            assertEquals(2, fake.pending.size)
            assertTrue(fake.pending.all { it.exact })

            // Fire a2 and a3 -> canStartForeground == true.
            fake.advanceBy(15.minutes)
            assertEquals(
                listOf("first" to false, "second" to true, "third" to true),
                deliveries,
            )
        }
    }

    @Test
    fun rebootKeepsTableRearmsFutureAndSpreadsMissedAlarmsWithoutForegroundEligibility() {
        val host1 = TestProcessHost()
        val fake1 = host1.alarms as FakeAlarms
        fake1.register("timer") { _ -> }

        val base = host1.systemClock.nowMillis
        fake1.set(
            Alarm(
                "missed-1",
                "timer",
                "m1",
                Instant.ofEpochMilli(base + 2.minutes.inWholeMilliseconds),
            )
        )
        fake1.set(
            Alarm(
                "missed-2",
                "timer",
                "m2",
                Instant.ofEpochMilli(base + 4.minutes.inWholeMilliseconds),
            )
        )
        fake1.set(
            Alarm(
                "future-1",
                "timer",
                "f1",
                Instant.ofEpochMilli(base + 20.minutes.inWholeMilliseconds),
            )
        )

        // Device reboots and stays off for 10 minutes: alarms do NOT fire during downtime.
        val host2 = TestProcessHost()
        val fired = ArrayList<Triple<String, Boolean, Long>>()
        val fake2 =
            fake1.reboot(host2, elapsed = 10.minutes) { alarms ->
                alarms.register("timer") { payload ->
                    fired += Triple(payload, canStartForeground, host2.systemClock.nowMillis)
                }
            }
        host1.close()

        try {
            assertSame(fake2, host2.alarms)
            assertTrue(
                fired.isEmpty(),
                "No alarms should fire during reboot downtime or inline in boot",
            )
            assertEquals(3, fake2.pending.size)

            val byName = fake2.pending.associateBy { it.alarm.name }
            assertTrue(byName.getValue("missed-1").missed)
            assertFalse(byName.getValue("missed-1").exact)
            assertTrue(byName.getValue("missed-2").missed)
            assertFalse(byName.getValue("missed-2").exact)
            assertFalse(byName.getValue("future-1").missed)
            assertTrue(byName.getValue("future-1").exact)

            // Even toggling exactAllowed(true) must NOT upgrade already-missed alarms to exact.
            fake2.setExactAllowed(false)
            fake2.setExactAllowed(true)
            assertFalse(fake2.pending.first { it.alarm.name == "missed-1" }.exact)
            assertTrue(fake2.pending.first { it.alarm.name == "future-1" }.exact)

            // Missed alarms are spread out (not crammed into the same tick):
            // after 2 seconds only missed-1 has fired; missed-2 is still queued.
            fake2.advanceBy(2.seconds)
            assertEquals(1, fired.size)
            assertEquals("m1", fired[0].first)
            assertFalse(
                fired[0].second,
                "Missed alarm at boot must have canStartForeground == false",
            )

            // After another 10 seconds, missed-2 fires, still with canStartForeground == false.
            fake2.advanceBy(10.seconds)
            assertEquals(2, fired.size)
            assertEquals("m2", fired[1].first)
            assertFalse(
                fired[1].second,
                "Second missed alarm at boot must have canStartForeground == false",
            )
            assertTrue(
                fired[1].third - fired[0].third >=
                    FakeAlarms.MISSED_SPREAD_INTERVAL.inWholeMilliseconds,
                "Missed alarms must be spread out by at least ${FakeAlarms.MISSED_SPREAD_INTERVAL}",
            )

            // Future alarm fires at its scheduled time with canStartForeground == true.
            fake2.advanceBy(15.minutes)
            assertEquals(3, fired.size)
            assertEquals("f1", fired[2].first)
            assertTrue(
                fired[2].second,
                "Re-armed future exact alarm must have canStartForeground == true",
            )
            assertTrue(fake2.pending.isEmpty())
        } finally {
            host2.close()
        }
    }

    @Test
    fun processRestartAfterExactRevokeDowngradesTableAndDropsOrphansGracefully() {
        val host1 = TestProcessHost()
        val fake1 = host1.alarms as FakeAlarms
        fake1.register("kept") { _ -> }
        fake1.register("removed-in-v2") { _ -> }

        val base = host1.systemClock.nowMillis
        fake1.set(
            Alarm(
                "a-kept",
                "kept",
                "ok",
                Instant.ofEpochMilli(base + 5.minutes.inWholeMilliseconds),
            )
        )
        fake1.set(
            Alarm(
                "a-orphan",
                "removed-in-v2",
                "old",
                Instant.ofEpochMilli(base + 6.minutes.inWholeMilliseconds),
            )
        )

        val warnings = ArrayList<String>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, msg, _ -> if (level == "W") warnings += msg }
        val host2 = TestProcessHost()
        try {
            val delivered = ArrayList<Pair<String, Boolean>>()
            // Simulate Android killing the process on revoke (exactAllowed = false) and app
            // updating without "removed-in-v2".
            val fake2 =
                fake1.restart(host2, exactAllowed = false) { alarms ->
                    alarms.register("kept") { payload ->
                        delivered += payload to canStartForeground
                    }
                }
            host1.close()

            assertFalse(fake2.exactAllowed.peek())
            assertTrue(fake2.pending.all { !it.exact })

            fake2.advanceBy(10.minutes)
            assertEquals(listOf("ok" to false), delivered)
            assertTrue(fake2.pending.isEmpty())
            assertEquals(1, warnings.size)
            assertTrue("removed-in-v2" in warnings.single())
        } finally {
            SystemLog.sink = prevSink
            host2.close()
        }
    }

    @Test
    fun chainedAlarmSchedulesFollowUpOnSharedTestSystemClock() {
        TestProcessHost().use { host ->
            val fake = host.alarms as FakeAlarms
            val timeline = ArrayList<String>()

            fake.register("step") { payload ->
                val elapsedSec =
                    (host.systemClock.nowMillis - TestSystemClock.DEFAULT_INITIAL_TIME_MILLIS) /
                        1000L
                timeline += "$payload@${elapsedSec}s"
                if (payload == "first") {
                    host.systemClock.scheduleAfter(3.minutes) {
                        val workSec =
                            (host.systemClock.nowMillis -
                                TestSystemClock.DEFAULT_INITIAL_TIME_MILLIS) / 1000L
                        timeline += "work@${workSec}s"
                    }
                }
            }

            fake.set(
                Alarm(
                    name = "chain",
                    handler = "step",
                    payload = "first",
                    at =
                        Instant.ofEpochMilli(
                            host.systemClock.nowMillis + 2.minutes.inWholeMilliseconds
                        ),
                )
            )

            fake.advanceBy(10.minutes)
            assertEquals(listOf("first@120s", "work@300s"), timeline)
        }
    }

    @Test
    fun foregroundEligibilityThreadContextPropagatesAcrossDispatchers() {
        TestProcessHost().use { host ->
            val fake = host.alarms as FakeAlarms
            var seenOnIo: Boolean? = null
            var seenAfterResume: Boolean? = null

            fake.register("io-check") { _ ->
                withContext(Dispatchers.Default) {
                    seenOnIo = AlarmForegroundEligibility.current()
                }
                seenAfterResume = AlarmForegroundEligibility.current()
            }

            fake.set(
                Alarm(
                    "a",
                    "io-check",
                    "",
                    Instant.ofEpochMilli(host.systemClock.nowMillis + 1_000L),
                )
            )
            fake.advanceBy(2.seconds)
            // Wait briefly for Dispatchers.Default hop to complete and resume on Dispatchers.Crow.
            val deadline = System.currentTimeMillis() + 2_000L
            while (seenAfterResume == null && System.currentTimeMillis() < deadline) {
                flush()
                Thread.sleep(5)
            }
            assertEquals(true, seenOnIo)
            assertEquals(true, seenAfterResume)
            assertNull(AlarmForegroundEligibility.current())
        }
    }
}
