package crow.query

import crow.signals.Disposable
import crow.signals.flush
import crow.signals.root
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** A clock the test advances by hand; timers run in due order. */
internal class FakeClock : QueryClock {
    var now = 0L
        private set

    private class Task(val at: Long, val seq: Long, val run: () -> Unit) {
        var cancelled = false
    }

    private val tasks = ArrayList<Task>()
    private var seq = 0L

    override fun nowMillis(): Long = now

    override fun schedule(delayMillis: Long, task: () -> Unit): Disposable {
        val t = Task(now + delayMillis, seq++, task)
        tasks += t
        return Disposable { t.cancelled = true }
    }

    /** Moves time forward, running every timer that comes due (and flushing after each). */
    fun advance(millis: Long) {
        val target = now + millis
        while (true) {
            val next =
                tasks
                    .filter { !it.cancelled && it.at <= target }
                    .minWithOrNull(compareBy<Task>({ it.at }, { it.seq })) ?: break
            tasks.remove(next)
            now = next.at
            next.run()
            flush()
        }
        now = target
        tasks.removeAll { it.cancelled }
    }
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
    val clock = FakeClock()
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

internal class QueryEnv(val client: QueryClient, val clock: FakeClock, val api: FakeApi)
