package crow.query

import crow.signals.Action
import crow.signals.action
import crow.signals.catchErrors
import crow.signals.flush
import crow.signals.loadingBoundary
import crow.signals.renderEffect
import crow.signals.root
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred

/**
 * Random interleavings of observers mounting and leaving, background revalidation, mutations
 * (optimistic, written, invalidated), late responses, failures, memory trims and time passing.
 *
 * The server holds a version per key; a response carries the version at the moment the request was
 * *made*. Invariants:
 * - what a screen shows (outside an optimistic overlay) never goes back to an older version: a
 *   response that left before a mutation never overwrites it;
 * - once the server answers everything and time passes, every shown key shows the server's latest
 *   version.
 */
class QueryFuzzTest {

    private class Server {
        val version = HashMap<String, Int>()
        val pending = ArrayList<Triple<String, Int, CompletableDeferred<Int>>>()

        suspend fun get(key: String): Int {
            val reply = CompletableDeferred<Int>()
            pending += Triple(key, version[key] ?: 0, reply)
            return reply.await()
        }
    }

    @Test
    fun randomInterleavingsNeverShowOlderDataAndConvergeToTheServer() {
        repeat(SEEDS) { seed -> runSeed(seed) }
    }

    private fun runSeed(seed: Int) =
        queryTest(maxEntries = 3) {
            val random = Random(seed)
            val server = Server()
            val q =
                query(
                    QueryPolicy(
                        staleTime = kotlin.time.Duration.parse("1s"),
                        retries = 1,
                        retryDelay = { kotlin.time.Duration.parse("100ms") },
                    )
                ) { key: String ->
                    server.get(key)
                }
            val keys = listOf("a", "b", "c", "d")

            class Screen(val key: String, val dispose: () -> Unit, val shown: ArrayList<Int>)
            val screens = ArrayList<Screen>()
            val actionReleases = ArrayList<CompletableDeferred<Unit>>()
            val mutate: Action<String, Unit> = action { key ->
                q.optimistic(key) { -1 } // overlays show -1: excluded from the monotonic check
                val release = CompletableDeferred<Unit>()
                actionReleases += release
                release.await()
                server.version[key] = (server.version[key] ?: 0) + 1 // the server applies it now
                q.invalidate(key).await()
            }

            fun check(step: Int) {
                for (s in screens) {
                    val real = s.shown.filter { it >= 0 }
                    assertTrue(
                        real.zipWithNext().all { (a, b) -> a <= b },
                        "seed $seed step $step: ${s.key} went back: ${s.shown}",
                    )
                }
            }

            for (step in 0 until 60) {
                when (random.nextInt(9)) {
                    0,
                    1 -> {
                        val key = keys.random(random)
                        val shown = ArrayList<Int>()
                        val dispose = root { d ->
                            val r = q(key)
                            catchErrors({}) {
                                loadingBoundary { renderEffect({ r.value }) { v, _ -> shown += v } }
                            }
                            d
                        }
                        screens += Screen(key, dispose, shown)
                    }
                    2 ->
                        if (screens.isNotEmpty())
                            screens.removeAt(random.nextInt(screens.size)).dispose()
                    3 ->
                        server.pending
                            .filter { it.third.isActive }
                            .randomOrNull(random)
                            ?.let { (_, v, reply) -> reply.complete(v) }
                    4 ->
                        server.pending
                            .filter { it.third.isActive }
                            .randomOrNull(random)
                            ?.third
                            ?.completeExceptionally(IllegalStateException("x"))
                    5 -> mutate(keys.random(random))
                    6 -> actionReleases.filter { it.isActive }.randomOrNull(random)?.complete(Unit)
                    7 -> clock.advance(random.nextLong(50, 1500))
                    8 ->
                        when (random.nextInt(3)) {
                            0 -> client.onForeground()
                            1 -> client.trim()
                            else -> {
                                val key = keys.random(random)
                                val next = (server.version[key] ?: 0) + 1
                                server.version[key] = next
                                q.set(key, next) // a mutation reply carrying the new state
                            }
                        }
                }
                flush()
                check(step)
            }

            // Quiesce: release actions, answer everything (repeatedly: answers trigger refetches),
            // let time pass.
            for (round in 0 until 20) {
                actionReleases.filter { it.isActive }.forEach { it.complete(Unit) }
                flush()
                server.pending
                    .filter { it.third.isActive }
                    .forEach { (_, v, reply) -> reply.complete(v) }
                flush()
                clock.advance(2_000)
                client.onForeground()
                flush()
            }
            check(-1)
            for (s in screens) {
                val latest = server.version[s.key] ?: 0
                assertEquals(
                    latest,
                    s.shown.lastOrNull(),
                    "seed $seed: ${s.key} shows ${s.shown}, server has $latest",
                )
            }
            screens.forEach { it.dispose() }
        }

    private companion object {
        const val SEEDS = 500
    }
}
