package crow.query

import crow.signals.flush
import crow.signals.root
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** Convenience helper keeping existing millisecond-based query tests concise. */
internal fun TestQueryClock.advance(millis: Long) {
    advanceBy(millis.milliseconds)
}

/** A backend whose requests the test answers one by one, in any order. */
internal class FakeApi {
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
        flush()
    }

    fun fail(index: Int, message: String = "boom") {
        calls[index].reply.completeExceptionally(IllegalStateException(message))
        flush()
    }
}

/** Runs [block] in a fresh root, with a fresh client on a fake clock provided to it. */
internal fun queryTest(maxEntries: Int = 256, block: QueryEnv.() -> Unit) {
    val clock = TestQueryClock()
    val client = QueryClient(maxEntries, clock)
    root { dispose ->
        try {
            LocalQueryClient(client) { QueryEnv(client, clock, FakeApi()).block() }
        } finally {
            dispose()
            client.close()
            flush()
        }
    }
}

internal class QueryEnv(val client: QueryClient, val clock: TestQueryClock, val api: FakeApi)
