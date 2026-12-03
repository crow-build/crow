package crow.query.external

import crow.query.LocalQueryClient
import crow.query.QueryClient
import crow.query.QueryPolicy
import crow.query.TestQueryClock
import crow.query.query
import crow.signals.flush
import crow.signals.loadingBoundary
import crow.signals.renderEffect
import crow.signals.root
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred

/** Public-surface tests for [TestQueryClock] from an external package. */
class TestQueryClockTest {
    @Test
    fun timersFireInTimestampThenFifoOrderAndSupportCancellation() {
        val clock = TestQueryClock(initialTimeMillis = 1_000L)
        assertEquals(1_000L, clock.nowMillis())
        assertEquals(0, clock.pendingCount)

        val log = mutableListOf<String>()
        clock.schedule(500L) { log += "a@${clock.nowMillis()}" }
        val cancelled = clock.schedule(250L) { log += "cancelled" }
        clock.schedule(500L) { log += "b@${clock.nowMillis()}" }
        clock.schedule(100L) { log += "first@${clock.nowMillis()}" }
        assertEquals(4, clock.pendingCount)

        cancelled.dispose()
        assertEquals(3, clock.pendingCount)

        clock.advanceBy(100.milliseconds)
        assertEquals(listOf("first@1100"), log)
        assertEquals(2, clock.pendingCount)

        clock.advanceTo(1_500L)
        assertEquals(listOf("first@1100", "a@1500", "b@1500"), log)
        assertEquals(0, clock.pendingCount)
        assertEquals(1_500L, clock.nowMillis())
    }

    @Test
    fun rejectsNegativeAdvanceAndBackwardsTarget() {
        val clock = TestQueryClock(initialTimeMillis = 500L)
        assertFailsWith<IllegalArgumentException> { clock.advanceBy((-1).milliseconds) }
        assertFailsWith<IllegalArgumentException> { clock.advanceTo(499L) }
    }

    @Test
    fun drivesQueryClientStaleGcAndRetryTiming() {
        val clock = TestQueryClock()
        val client = QueryClient(clock = clock)
        var attempts = 0
        val pending = ArrayList<CompletableDeferred<String>>()

        val user =
            query(
                QueryPolicy(
                    staleTime = 2.minutes,
                    gcTime = 5.minutes,
                    retries = 1,
                    retryDelay = { 10.seconds },
                )
            ) { _: String ->
                attempts++
                val d = CompletableDeferred<String>()
                pending += d
                d.await()
            }

        try {
            val frames = ArrayList<String>()
            val disposeFirst = root { dispose ->
                LocalQueryClient(client) {
                    val res = user("42")
                    loadingBoundary {
                        renderEffect({ res.value }) { v, _ -> frames += v }
                    }
                }
                dispose
            }
            flush()
            assertEquals(1, attempts)

            // First attempt fails -> retry scheduled for +10s.
            pending.removeAt(0).completeExceptionally(IllegalStateException("transient"))
            flush()
            assertEquals(1, attempts)
            assertEquals(1, clock.pendingCount)

            clock.advanceBy(9.seconds)
            assertEquals(1, attempts)

            clock.advanceBy(1.seconds)
            assertEquals(2, attempts)

            pending.removeAt(0).complete("Ada")
            flush()
            assertEquals(listOf("Ada"), frames)
            assertEquals(1, client.size)

            // Unmount observer -> GC scheduled for +5m.
            disposeFirst()
            flush()

            // Re-observe within staleTime (1m < 2m): serves cache without refetching.
            clock.advanceBy(1.minutes)
            val disposeSecond = root { dispose ->
                LocalQueryClient(client) {
                    val res = user("42")
                    loadingBoundary {
                        renderEffect({ res.value }) { v, _ -> frames += v }
                    }
                }
                dispose
            }
            flush()
            assertEquals(2, attempts)
            assertEquals(listOf("Ada", "Ada"), frames)
            disposeSecond()
            flush()

            // Advance past staleTime (2m) while still inside gcTime (5m), then past gcTime.
            clock.advanceBy(4.minutes)
            assertEquals(1, client.size)

            clock.advanceBy(1.minutes)
            assertEquals(0, client.size)
        } finally {
            client.close()
            flush()
        }
    }
}
