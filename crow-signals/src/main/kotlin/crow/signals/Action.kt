package crow.signals

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.jvm.JvmField
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout

/**
 * A transactional mutation (RFC §5.9): a suspend block whose writes commit together.
 *
 * Inside a run, writes to signals are staged: the run reads its own writes, nobody else sees them
 * until the run completes, and then they all apply at once (one flush, one consistent frame). If
 * the run fails or is cancelled, they are discarded. Optimistic overlays ([optimistic]) show
 * immediately everywhere and are removed when the run ends, in the same batch as its writes, so a
 * successful run never flickers back to the old value.
 *
 * ```
 * val rename = action { (todo, text): Pair<Todo, String> ->
 *     titles.set(todo.id to text)           // optimistic: on screen now
 *     api.rename(todo.id, text)
 *     list.reload(); list.await()            // the authoritative data now has it
 * }
 * Button(onClick = { rename(todo to "New") })
 * ```
 */
public interface Action<in A, out R> {
    /**
     * Starts a run with [arg]. Runs synchronously until its first suspension, so optimistic writes
     * show in this frame.
     */
    public operator fun invoke(arg: A): Deferred<R>

    /** True while any run is in flight. Tracked. */
    public val isPending: Boolean

    /** The error of the last run that failed (cleared when a run succeeds). Tracked. */
    public val error: Throwable?
}

/** The scope of an action run. */
public interface ActionScope : CoroutineScope

/**
 * Creates an [Action] owned by the current [Owner] (RFC §5.9).
 *
 * Must be called on the graph thread inside an active owner (throws [NoOwnerException] otherwise);
 * disposing that owner cancels all in-flight runs. Inside a run, [Context.current] resolves from
 * the owner that created the action, even across suspension points.
 */
public fun <A, R> action(block: suspend ActionScope.(A) -> R): Action<A, R> {
    val owner =
        Runtime.owner
            ?: throw NoOwnerException(
                "action() needs an owner; create it inside root { } or a component"
            )
    return ActionNode(owner, block)
}

/**
 * An optimistic overlay over a backing [Read] source (created with [optimistic], RFC §5.9).
 *
 * Calling [set] inside an [action] shows the overlaid value immediately everywhere (even while a
 * transition is held). When the action commits or fails, the overlay is removed in the same batch
 * as its staged writes so the underlying source shows through without flickering. Outside actions,
 * and inside [until]'s authoritative view, reads pass directly through to the underlying source.
 */
public interface OptimisticSignal<T> : Read<T> {
    /**
     * Overlays [value] for the currently running action. Must be called on the graph thread inside
     * an [action]; throws [IllegalStateException] outside an action.
     */
    public fun set(value: T)
}

/** Creates an [OptimisticSignal] overlaying [source] (RFC §5.9). */
public fun <T> optimistic(source: Read<T>): OptimisticSignal<T> = OptimisticNode(source)

/**
 * Suspends until [predicate] returns a non-null value in the *authoritative view*: real data only,
 * ignoring optimistic overlays and the running action's own staged writes, so an action's own
 * optimistic write can never acknowledge itself (RFC §5.9).
 *
 * Typically called inside an [action] to wait for a live source (a socket, database, or query
 * refresh) to confirm a mutation. If [timeout] is non-null, throws
 * `kotlinx.coroutines.TimeoutCancellationException` if [predicate] does not match in time.
 *
 * @param timeout Optional maximum wait duration.
 * @param predicate Tracked predicate evaluated in the authoritative view.
 */
public suspend fun <T : Any> until(timeout: Duration? = null, predicate: () -> T?): T {
    val now = withoutAction { inView(View.Authoritative) { untrack(predicate) } }
    if (now != null) return now
    val result = CompletableDeferred<T>()
    val dispose = withoutAction {
        detachedRoot { dispose ->
            renderEffect({ inView(View.Authoritative) { predicate() } }) { value, _ ->
                if (value != null) result.complete(value)
            }
            dispose
        }
    }
    try {
        return if (timeout != null) withTimeout(timeout) { result.await() } else result.await()
    } finally {
        dispose()
    }
}

// --- Implementation -----------------------------------------------------------------------------

/**
 * The transaction of one action run: staged writes and the overlays it set. [owner] is the owner
 * that created the action: context reads inside the run resolve from it ([Context.current]).
 */
internal class ActionTx(@JvmField val owner: Owner? = null) {
    @JvmField val staged = LinkedHashMap<StagedSignal, Any?>()
    @JvmField val overlays = ArrayList<OptimisticNode<*>>()

    /** Staged writes of compiled local state: (graph, bit, value) triples, last write wins. */
    @JvmField val stagedLocals = ArrayList<Any?>()

    fun stageLocal(graph: LocalGraph, bit: Int, value: Any?) {
        for (i in 0 until stagedLocals.size step 3) {
            if (stagedLocals[i] === graph && stagedLocals[i + 1] == bit) {
                stagedLocals[i + 2] = value
                return
            }
        }
        stagedLocals.add(graph)
        stagedLocals.add(bit)
        stagedLocals.add(value)
    }

    fun stagedLocal(graph: LocalGraph, bit: Int): Any? {
        for (i in 0 until stagedLocals.size step 3) {
            if (stagedLocals[i] === graph && stagedLocals[i + 1] == bit) return stagedLocals[i + 2]
        }
        return NoStagedValue
    }

    val hasStagedWrites: Boolean
        get() = staged.isNotEmpty() || stagedLocals.isNotEmpty()

    fun stagedValue(node: StagedSignal): Any? =
        if (staged.containsKey(node)) staged[node] else NoValue

    /**
     * Applies the staged writes and removes the overlays, together (the caller is outside the
     * transaction).
     */
    fun commit() {
        // Snapshot (key, value) pairs before clearing so writes iterate safely after
        // staged.clear().
        val writes = ArrayList<Pair<StagedSignal, Any?>>(staged.size)
        for ((k, v) in staged) writes.add(k to v)
        staged.clear()
        val locals = ArrayList(stagedLocals)
        stagedLocals.clear()
        for ((node, value) in writes) node.writeCommitted(value)
        for (i in 0 until locals.size step 3) (locals[i] as LocalGraph).write(
            locals[i + 1] as Int,
            locals[i + 2],
        )
        revert()
    }

    /** Discards staged writes and removes overlays. */
    fun revert() {
        staged.clear()
        stagedLocals.clear()
        val list = ArrayList(overlays)
        overlays.clear()
        for (overlay in list) overlay.remove(this)
    }
}

/**
 * Carries the running action's transaction in the coroutine context; [GraphDispatcher] installs it.
 */
internal class ActionElement(@JvmField val tx: ActionTx) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActionElement>
}

/** Runs [block] with [tx] as the current action. */
internal inline fun <T> inAction(tx: ActionTx?, block: () -> T): T {
    val prev = Runtime.currentAction
    Runtime.currentAction = tx
    try {
        return block()
    } finally {
        Runtime.currentAction = prev
    }
}

internal inline fun <T> withoutAction(block: () -> T): T = inAction(null, block)

private class ActionNode<A, R>(
    private val owner: Owner,
    private val block: suspend ActionScope.(A) -> R,
) : Action<A, R> {
    private val running = SignalNode(0, Equality.Structural, ownedWrite = true, immediate = true)
    private val lastError =
        SignalNode<Throwable?>(null, Equality.Referential, ownedWrite = true, immediate = true)
    private val jobs = LinkedHashSet<Job>()

    init {
        runWithOwner(owner) { onCleanup { for (job in jobs.toList()) job.cancel() } }
    }

    override val isPending: Boolean
        get() = running.value > 0

    override val error: Throwable?
        get() = lastError.value

    override fun invoke(arg: A): Deferred<R> {
        if (owner.isDisposed) throw IllegalStateException("This action's owner is disposed")
        val tx = ActionTx(owner)
        val job = Job()
        val scope =
            object : ActionScope {
                override val coroutineContext: CoroutineContext =
                    GraphDispatcher + job + ActionElement(tx)
            }
        withoutAction { running.update { it + 1 } }
        jobs += job
        val deferred =
            inAction(tx) {
                scope.async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        val result = block(scope, arg)
                        withoutAction {
                            tx.commit()
                            lastError.set(null)
                        }
                        result
                    } catch (t: Throwable) {
                        withoutAction {
                            tx.revert()
                            if (t !is kotlinx.coroutines.CancellationException) lastError.set(t)
                        }
                        throw t
                    } finally {
                        withoutAction { running.update { it - 1 } }
                        jobs -= job
                    }
                }
            }
        return deferred
    }
}

internal class OptimisticNode<T>(private val source: Read<T>) : Source, OptimisticSignal<T> {
    override var subsHead: Link? = null
    override var subsTail: Link? = null
    override var version: Int = 0
        private set

    /** (transaction, value), most recent last. */
    private var overlays: ArrayList<Pair<ActionTx, Any?>>? = null

    @Suppress("UNCHECKED_CAST")
    override val value: T
        get() {
            trackRead(this)
            val top = overlays?.lastOrNull()
            return if (top == null || Runtime.view === View.Authoritative) source.value
            else top.second as T
        }

    @Suppress("UNCHECKED_CAST")
    override fun peek(): T {
        val top = overlays?.lastOrNull()
        return if (top == null || Runtime.view === View.Authoritative) source.peek()
        else top.second as T
    }

    override fun set(value: T) {
        val tx =
            Runtime.currentAction
                ?: throw IllegalStateException("Optimistic writes belong inside an action { }")
        val list = overlays ?: ArrayList<Pair<ActionTx, Any?>>(1).also { overlays = it }
        list.removeAll { it.first === tx }
        list.add(tx to value)
        if (this !in tx.overlays) tx.overlays.add(this)
        changed()
    }

    fun remove(tx: ActionTx) {
        val list = overlays ?: return
        if (list.removeAll { it.first === tx }) {
            if (list.isEmpty()) overlays = null
            changed()
        }
    }

    private fun changed() {
        version++
        Runtime.globalVersion++
        notifySubscribers(this)
        Runtime.requestFlush()
    }

    override fun bringUpToDate() {}

    override fun onFirstSubscriber() {}

    override fun onLastSubscriberRemoved() {}
}
