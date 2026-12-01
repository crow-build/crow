package crow.signals

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** A fake backend whose requests the test answers one by one, in any order. */
private class Server {
    class Call(val key: Any?, val reply: CompletableDeferred<String>) {
        var cancelled = false
    }

    val calls = ArrayList<Call>()

    /** Calls still waiting for an answer whose caller is still interested. */
    val open: List<Call>
        get() = calls.filter { it.reply.isActive && !it.cancelled }

    suspend fun get(key: Any?): String {
        val call = Call(key, CompletableDeferred())
        calls += call
        try {
            return call.reply.await()
        } catch (e: CancellationException) {
            call.cancelled = true
            throw e
        }
    }

    fun answer(index: Int, value: String = "v(${calls[index].key})") {
        calls[index].reply.complete(value)
    }
}

class ResourceTest {

    @Test
    fun firstLoadWaitsUnderItsBoundaryThenShows() = reactiveTest {
        val server = Server()
        val log = ArrayList<String>()
        lateinit var boundary: LoadingBoundary
        root {
            val user = resource { server.get("ada") }
            loadingBoundary { b ->
                boundary = b
                renderEffect({ user.value }) { v, _ -> log += v }
            }
        }
        flush()
        assertTrue(boundary.isLoading.value)
        assertEquals(1, server.calls.size)
        server.answer(0)
        flush()
        assertEquals(listOf("v(ada)"), log)
        assertTrue(boundary.isRevealed)
    }

    @Test
    fun newInputsKeepTheOldValueWhilePendingAndCancelTheSupersededRun() = reactiveTest {
        val server = Server()
        val id = signal(1)
        val log = ArrayList<String>()
        lateinit var user: Resource<String>
        root {
            user = resource { server.get(id.value) }
            renderEffect({ user.value }) { v, _ -> log += v }
            renderEffect({ user.isPending }) { v, _ -> if (v) log += "spinner" }
        }
        server.answer(0)
        flush()
        id.value = 2
        flush()
        id.value = 3
        flush()
        assertEquals(listOf("spinner", "v(1)", "spinner"), log) // first load, then the new inputs
        assertTrue(server.calls[1].cancelled, "the run for 2 was cancelled")
        assertEquals(listOf(3), server.open.map { it.key })
        server.answer(2)
        flush()
        assertEquals(listOf("spinner", "v(1)", "spinner", "v(3)"), log)
    }

    @Test
    fun aLateAnswerFromASupersededRunIsIgnored() = reactiveTest {
        // Solid 2.0 pitfall: A -> B -> A before the first A lands.
        val server = Server()
        val key = signal("A")
        lateinit var r: Resource<String>
        root { r = resource { server.get(key.value) } }
        key.value = "B"
        flush()
        key.value = "A"
        flush()
        assertEquals(listOf("A", "B", "A"), server.calls.map { it.key })
        server.answer(
            0,
            "stale A",
        ) // the first run was cancelled; completing its reply changes nothing
        server.answer(1, "stale B")
        flush()
        assertTrue(r.isPending)
        server.answer(2, "fresh A")
        flush()
        assertEquals("fresh A", r.value)
        assertFalse(r.isPending)
    }

    @Test
    fun aSupersededRunThatSwallowsCancellationCannotLand() = reactiveTest {
        val server = Server()
        val key = signal("A")
        val shown = ArrayList<String>()
        root {
            val r =
                resource(loadingValue = "loading") {
                    val k = key.value
                    try {
                        server.get(k)
                    } catch (e: CancellationException) {
                        "swallowed $k"
                    } // bad user code
                }
            renderEffect({ r.value }) { v, _ -> shown += v }
        }
        key.value = "B"
        flush() // cancels A's run, which returns "swallowed A" instead of dying
        server.answer(1)
        flush()
        assertEquals(listOf("loading", "v(B)"), shown)
    }

    @Test
    fun theKeyFormRunsOnlyWhenTheKeyChanges() = reactiveTest {
        val server = Server()
        val user = signal("ada" to 1)
        lateinit var r: Resource<String>
        root { r = resource(key = { user.value.first }) { name -> server.get(name) } }
        user.value = "ada" to 2 // same key
        flush()
        assertEquals(1, server.calls.size)
        user.value = "grace" to 2
        flush()
        assertEquals(listOf("ada", "grace"), server.calls.map { it.key })
        assertTrue(r.isPending)
    }

    @Test
    fun aRunThatDoesNotSuspendIsReadyAtOnce() = reactiveTest {
        // Solid 2.0 pitfall: a cached answer must not flash a pending state.
        val n = signal(1)
        val log = ArrayList<String>()
        lateinit var boundary: LoadingBoundary
        root {
            val r = resource { "cached ${n.value}" }
            loadingBoundary { b ->
                boundary = b
                renderEffect({ r.value to r.isPending }) { v, _ -> log += "$v" }
            }
        }
        assertTrue(boundary.isRevealed)
        n.value = 2
        flush()
        assertEquals(listOf("(cached 1, false)", "(cached 2, false)"), log)
    }

    @Test
    fun aResourceThatReadsALoadingResourceWaitsForIt() = reactiveTest {
        val server = Server()
        lateinit var profile: Resource<String>
        root {
            val user = resource { server.get("user") }
            profile = resource {
                val u = user.value
                server.get("profile of $u")
            }
        }
        flush()
        assertEquals(listOf("user"), server.calls.map { it.key })
        assertTrue(profile.isPending)
        server.answer(0, "ada")
        flush()
        assertEquals(listOf("user", "profile of ada"), server.calls.map { it.key })
        server.answer(1)
        flush()
        assertEquals("v(profile of ada)", profile.value)
    }

    @Test
    fun errorsReachReadersAndReloadRetries() = reactiveTest {
        var attempt = 0
        val gate = CompletableDeferred<Unit>()
        val errors = ArrayList<String>()
        val log = ArrayList<String>()
        lateinit var r: Resource<String>
        root {
            r = resource {
                gate.await()
                if (++attempt == 1) error("offline") else "ok"
            }
            catchErrors({ errors += it.message.orEmpty() }) {
                renderEffect({ r.value }) { v, _ -> log += v }
            }
        }
        gate.complete(Unit)
        flush()
        assertEquals(listOf("offline"), errors)
        assertEquals("offline", r.error?.message)
        r.reload()
        flush()
        assertEquals(listOf("ok"), log)
        assertEquals(null, r.error)
    }

    @Test
    fun awaitReturnsTheValueForTheCurrentInputs() = reactiveTest {
        val server = Server()
        val id = signal(1)
        lateinit var r: Resource<String>
        root { r = resource { server.get(id.value) } }
        var awaited: String? = null
        CoroutineScope(Dispatchers.Crow).launch(start = CoroutineStart.UNDISPATCHED) {
            awaited = r.await()
        }
        id.value = 2 // the value for 1 is no longer the answer
        flush()
        server.answer(0)
        flush()
        assertEquals(null, awaited)
        server.answer(1)
        flush()
        assertEquals("v(2)", awaited)
    }

    @Test
    fun disposingCancelsTheRun() = reactiveTest {
        val server = Server()
        val dispose = root { d ->
            resource { server.get("x") }
            d
        }
        assertEquals(1, server.open.size)
        dispose()
        flush()
        assertTrue(server.calls[0].cancelled)
    }

    @Test
    fun aLoadingValueIsShownInsteadOfWaiting() = reactiveTest {
        val server = Server()
        val log = ArrayList<String>()
        root {
            val r = resource(loadingValue = "…") { server.get("x") }
            loadingBoundary {
                renderEffect({ r.value }) { v, _ -> log += v }
            }
        }
        server.answer(0)
        flush()
        assertEquals(listOf("…", "v(x)"), log)
    }
}
