package crow.signals

import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable

/** A multi-producer queue of tasks for the graph thread (safe to add to from any thread). */
internal class TaskQueue {
    private val queue = ConcurrentLinkedQueue<Runnable>()

    fun add(task: Runnable) {
        queue.add(task)
    }

    fun poll(): Runnable? = queue.poll()

    fun isEmpty(): Boolean = queue.isEmpty()
}

/**
 * Runs coroutines on the reactive graph's thread, as part of [flush] (RFC §5.5 `Dispatchers.Crow`).
 *
 * A dispatched continuation is queued and the [Reactivity.scheduler] is asked for a flush; the
 * flush runs queued continuations first, so whatever a resumed coroutine writes is applied, and
 * reacted to, in the same flush. This is the dispatcher of resources and actions. On Android the
 * scheduler flushes on the main looper; plain JVM code and tests call [flush].
 *
 * Dispatching is thread-safe: a coroutine that finished `withContext(Dispatchers.IO) { }` comes
 * back to the graph thread through here.
 */
internal object GraphDispatcher : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        // An action's coroutine resumes inside its transaction.
        val tx = context[ActionElement]?.tx
        Runtime.tasks.add(if (tx == null) block else Runnable { inAction(tx) { block.run() } })
        // Not Runtime.requestFlush(): this may be called off the graph thread.
        Runtime.scheduler.requestFlush()
    }

    override fun toString(): String = "Dispatchers.Crow"
}

/**
 * Runs coroutines on the reactive graph's thread as part of [flush] (RFC §5.5).
 *
 * A dispatched continuation is queued and [Reactivity.scheduler] is asked for a flush; [flush]
 * drains queued continuations first so whatever a resumed coroutine writes is applied and reacted
 * to in the same flush. This is the dispatcher used by [resource] and [action]. On Android the host
 * scheduler flushes on the main looper; plain JVM code and tests drive execution with [flush].
 *
 * **Threading:** Dispatching to `Dispatchers.Crow` is thread-safe, so a coroutine returning from
 * `withContext(Dispatchers.IO) { }` safely resumes on the graph thread (and, for an [action], with
 * its transaction restored).
 */
@Suppress("UnusedReceiverParameter")
public val Dispatchers.Crow: CoroutineDispatcher
    get() = GraphDispatcher
