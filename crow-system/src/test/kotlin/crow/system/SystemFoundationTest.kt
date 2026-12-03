package crow.system

import crow.runtime.PermissionStatus
import crow.runtime.onPermissionResult
import crow.runtime.reportPermissionResult
import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.subscriberCount
import crow.runtime.TestProcessHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class SystemFoundationTest {

    @OptIn(SignalInspection::class)
    @Test
    fun processScopeUsesCrowDispatcherIsolatesFailuresAndCancelsCleanlyOnOwnerDispose() {
        val logged = ArrayList<Pair<String, Throwable?>>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, msg, err ->
            if (level == "E") logged += msg to err
        }
        try {
            val host = TestProcessHost()
            val scope = host.systemScope
            assertSame(
                scope,
                host.systemScope,
                "systemScope must return one cached scope per ProcessHost",
            )
            assertTrue(scope.isActive)

            // Coroutines launched in systemScope run on Dispatchers.Crow during flush() and can
            // write signals.
            val counter = signal(0)
            val seen = ArrayList<Int>()
            runWithOwner(host.owner) {
                effect({ counter.value }) { v, _ -> seen += v }
            }
            flush()
            assertEquals(listOf(0), seen)

            scope.launch {
                counter.value = 42
            }
            // Dispatched onto Dispatchers.Crow, so nothing ran until flush().
            assertEquals(0, counter.peek())
            flush()
            assertEquals(42, counter.peek())
            assertEquals(listOf(0, 42), seen)

            // Failure isolation: a failing child is logged and does NOT cancel siblings or the
            // scope.
            var siblingFinished = false
            val gate = CompletableDeferred<Unit>()
            val siblingJob = scope.launch {
                gate.await()
                siblingFinished = true
            }
            scope.launch {
                throw IllegalStateException("boom-child")
            }
            flush()

            assertTrue(
                scope.isActive,
                "SupervisorJob must keep process scope active after child failure",
            )
            assertTrue(
                siblingJob.isActive,
                "Sibling coroutine must survive another child's failure",
            )
            assertEquals(1, logged.size, "Child failure must be logged once")
            assertEquals("boom-child", logged.single().second?.message)

            gate.complete(Unit)
            flush()
            assertTrue(siblingFinished, "Sibling coroutine must run to completion")

            // Cancellation on owner disposal: in-flight children are cancelled cleanly with zero
            // leaks.
            var childCancelled = false
            val longLived = scope.launch {
                try {
                    CompletableDeferred<Unit>().await()
                } catch (e: CancellationException) {
                    childCancelled = true
                    throw e
                }
            }
            flush()
            assertTrue(longLived.isActive)

            host.close()
            flush()
            assertFalse(
                scope.isActive,
                "Process scope must be cancelled when ProcessHost.owner disposes",
            )
            assertTrue(longLived.isCancelled)
            assertTrue(
                childCancelled,
                "In-flight child must observe CancellationException on owner disposal",
            )
            assertEquals(
                0,
                subscriberCount(counter),
                "Owner disposal must leave zero signal subscribers",
            )
        } finally {
            SystemLog.sink = prevSink
        }
    }

    @Test
    fun processScopeOnAlreadyDisposedOwnerStartsCancelled() {
        val host = TestProcessHost()
        host.close()
        assertFalse(host.systemScope.isActive)
    }

    @Test
    fun handlerRegistryRegistersDeliversRejectsDuplicatesChecksDebugAndReportsOrphans() =
        runBlocking {
            val warnings = ArrayList<String>()
            val prevSink = SystemLog.sink
            SystemLog.sink = { level, _, msg, _ ->
                if (level == "W") warnings += msg
            }
            try {
                val registry = HandlerRegistry<String, String>("work")

                // Blank name rejected.
                assertFailsWith<IllegalArgumentException> {
                    registry.register("   ") { it }
                }

                // Register and deliver.
                registry.register("sync") { payload -> "ran:$payload" }
                assertTrue(registry.isRegistered("sync"))
                assertFalse(registry.isRegistered("missing"))

                val delivered = registry.deliver("sync", "inbox")
                assertEquals(DeliveryResult.Delivered("ran:inbox"), delivered)

                // Registering the same name twice throws and preserves the original handler.
                val dupEx =
                    assertFailsWith<IllegalArgumentException> {
                        registry.register("sync") { "second" }
                    }
                assertTrue("sync" in dupEx.message.orEmpty())
                assertEquals(
                    DeliveryResult.Delivered("ran:still-first"),
                    registry.deliver("sync", "still-first"),
                )

                // Debug-build check helper throws in debug builds for unknown names, passes for
                // known names,
                // and is a no-op in release builds.
                TestProcessHost(isDebug = true).use { debugHost ->
                    registry.checkRegisteredInDebug(debugHost, "sync", "work.enqueue")
                    val err =
                        assertFailsWith<IllegalStateException> {
                            registry.checkRegisteredInDebug(debugHost, "typo", "work.enqueue")
                        }
                    val msg = err.message.orEmpty()
                    assertTrue("typo" in msg && "work.enqueue" in msg, msg)

                    debugHost.setDebug(false)
                    registry.checkRegisteredInDebug(debugHost, "typo", "work.enqueue")
                }

                // Delivery to an unknown name logs a warning, returns Orphaned, and never throws.
                val orphan = registry.deliver("stale-from-v1", "payload")
                assertIs<DeliveryResult.Orphaned>(orphan)
                assertEquals(1, warnings.size)
                assertTrue("stale-from-v1" in warnings.single(), warnings.single())
            } finally {
                SystemLog.sink = prevSink
            }
        }

    @Test
    fun payloadSizeCheckEnforcesExact8KbUtf8ByteBoundary() {
        checkPayloadSize("")
        checkPayloadSize("a".repeat(MAX_PAYLOAD_BYTES))

        val tooBigAscii =
            assertFailsWith<IllegalArgumentException> {
                checkPayloadSize("a".repeat(MAX_PAYLOAD_BYTES + 1))
            }
        assertTrue("8193" in tooBigAscii.message.orEmpty(), tooBigAscii.message)

        // Multi-byte UTF-8: '中' is 3 bytes in UTF-8 (1 UTF-16 char).
        // 2730 * 3 = 8190 bytes + 2 ASCII bytes = 8192 bytes (exact limit).
        val exactMultiByte = "中".repeat(2730) + "ab"
        assertEquals(2732, exactMultiByte.length)
        assertEquals(MAX_PAYLOAD_BYTES, exactMultiByte.encodeToByteArray().size)
        checkPayloadSize(exactMultiByte)

        // Adding 1 byte crosses the 8 KB UTF-8 limit even though String.length is only 2733.
        val overMultiByte = exactMultiByte + "c"
        assertEquals(2733, overMultiByte.length)
        assertEquals(MAX_PAYLOAD_BYTES + 1, overMultiByte.encodeToByteArray().size)
        assertFailsWith<IllegalArgumentException> {
            checkPayloadSize(overMultiByte)
        }
    }

    @Test
    fun testSystemClockAdvancesChronologicallySupportsChainedSchedulingAndCancellation() {
        val clock = TestSystemClock(initialTimeMillis = 1_000_000L)
        assertEquals(1_000_000L, clock.nowMillis)

        val log = ArrayList<String>()

        // Schedule an alarm at +2m whose handler enqueues work delayed by +5m (due at +7m).
        clock.scheduleAfter(2.minutes) {
            log += "alarm@${clock.nowMillis - 1_000_000L}"
            clock.scheduleAfter(5.minutes) {
                log += "work@${clock.nowMillis - 1_000_000L}"
            }
        }
        // Schedule a cancelled task at +3m that must never run.
        val cancelled =
            clock.scheduleAfter(3.minutes) {
                log += "cancelled"
            }
        // Schedule a second task at +2m to verify FIFO tie-breaking by registration sequence.
        clock.scheduleAfter(2.minutes) {
            log += "alarm2@${clock.nowMillis - 1_000_000L}"
        }
        cancelled.dispose()

        clock.advanceBy(10.minutes)
        assertEquals(1_000_000L + 10.minutes.inWholeMilliseconds, clock.nowMillis)
        assertEquals(
            listOf(
                "alarm@${2.minutes.inWholeMilliseconds}",
                "alarm2@${2.minutes.inWholeMilliseconds}",
                "work@${7.minutes.inWholeMilliseconds}",
            ),
            log,
        )

        // Reject negative advanceBy, backwards advanceTo, and negative scheduleAfter.
        assertFailsWith<IllegalArgumentException> { clock.advanceBy((-1).seconds) }
        assertFailsWith<IllegalArgumentException> { clock.advanceTo(clock.nowMillis - 1L) }
        assertFailsWith<IllegalArgumentException> { clock.scheduleAfter((-1).seconds) {} }

        // Shared per ProcessHost via SystemClockProcessKey.
        TestProcessHost().use { host ->
            assertSame(host.systemClock, host.systemClock)
        }
    }

    @Test
    fun testProcessHostSupportsPermissionResultObservationAndClearsOnClose() {
        val observed = ArrayList<Map<String, PermissionStatus>>()
        val process = TestProcessHost()
        process.onPermissionResult { observed += it }

        val first = mapOf("android.permission.CAMERA" to PermissionStatus.Granted)
        val second =
            mapOf("android.permission.POST_NOTIFICATIONS" to PermissionStatus.PermanentlyDenied)
        process.reportPermissionResult(first)
        process.reportPermissionResult(second)
        assertEquals(listOf(first, second), observed)

        process.close()
        process.reportPermissionResult(
            mapOf("android.permission.CAMERA" to PermissionStatus.Denied)
        )
        assertEquals(listOf(first, second), observed)
    }
}
