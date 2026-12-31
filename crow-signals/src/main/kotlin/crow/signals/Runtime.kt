package crow.signals

import kotlin.jvm.JvmField

/**
 * Decides when pending reactions run. A write calls [requestFlush] once per batch; the scheduler
 * must eventually call [flush] on the graph's thread.
 *
 * The Android host installs a scheduler that flushes on an asynchronous main-looper message and at
 * the start of every Choreographer frame (RFC §5.5). Plain JVM code and tests use [Manual] and call
 * [flush] explicitly.
 */
public fun interface Scheduler {
    /** Called once per dirty batch to schedule a future [flush] on the graph thread. */
    public fun requestFlush()

    /** Built-in scheduler implementations. */
    public companion object {
        /** Never flushes on its own; callers invoke [flush] explicitly (tests and plain JVM). */
        public val Manual: Scheduler = Scheduler {}
    }
}

/**
 * Global configuration of the reactive runtime.
 *
 * The runtime is confined to one thread (the UI graph lives on the main thread). Off-thread writes
 * and background graphs (RFC §5.11) come with the platform layer; until then, use the graph from a
 * single thread.
 */
public object Reactivity {
    /** How pending reactions get scheduled. */
    public var scheduler: Scheduler
        get() = Runtime.scheduler
        set(value) {
            Runtime.scheduler = value
        }

    /** Maximum re-run rounds in one [flush] before [FlushCascadeException] is thrown. */
    public var maxFlushIterations: Int
        get() = Runtime.maxFlushIterations
        set(value) {
            require(value > 0) { "maxFlushIterations must be positive" }
            Runtime.maxFlushIterations = value
        }

    /** True while [flush] is running. */
    public val isFlushing: Boolean
        get() = Runtime.flushing
}

internal object Runtime {
    /** The computation currently tracking reads, or null when reads are untracked. */
    @JvmField var observer: Computation? = null

    /** The owner that new nodes and cleanups attach to. */
    @JvmField var owner: Owner? = null

    /** Bumped on every signal change; lets unsubscribed derived values skip revalidation. */
    @JvmField var globalVersion: Int = 0

    @JvmField var nextId: Long = 0
    @JvmField var flushing: Boolean = false

    /** Render effects making their first run right now (nested): what mounts UI. */
    @JvmField var mounting: Int = 0

    /** The value whose read threw the last NotReady (see takeNotReadySource). */
    @JvmField var notReadySource: Read<*>? = null
    @JvmField var flushRequested: Boolean = false
    @JvmField var scheduler: Scheduler = Scheduler.Manual
    @JvmField var maxFlushIterations: Int = 100

    @JvmField val localGraphQueue: ArrayList<LocalGraph> = ArrayList()
    @JvmField var renderQueue: ArrayList<ReactionNode> = ArrayList()
    @JvmField var effectQueue: ArrayList<ReactionNode> = ArrayList()
    // flush is non-reentrant. Drain one queue while new writes accumulate in its spare.
    @JvmField var spareReactions: ArrayList<ReactionNode> = ArrayList()
    @JvmField val settledQueue: ArrayList<SettledEntry> = ArrayList()
    @JvmField val revealQueue: ArrayList<LoadingBoundary> = ArrayList()

    /** The held transition, if any (RFC §5.4). */
    @JvmField var transition: Transition? = null

    /**
     * Immediate-lane external signal backing [isTransitionPending] so UI can observe held
     * transitions reactively.
     */
    @JvmField
    val transitionPending: SignalNode<Boolean> =
        SignalNode(
            initial = false,
            equality = Equality.Structural,
            ownedWrite = true,
            immediate = true,
            external = true,
        )

    /**
     * The action whose coroutine is running on the graph thread, if any (its writes are staged).
     */
    @JvmField var currentAction: ActionTx? = null

    /**
     * Signals written by the running input handler (they read back as written in [handlerView]).
     */
    @JvmField var handlerWrites: HashSet<Any>? = null

    /** The view reads are made in. */
    @JvmField var view: View = View.Latest

    /** Nodes changed since the last flush ended, with their old values (parallel lists). */
    @JvmField val batchNodes: ArrayList<Any> = ArrayList()
    @JvmField val batchOld: ArrayList<Any?> = ArrayList()

    /**
     * Coroutine continuations dispatched to the graph thread ([GraphDispatcher]); any thread may
     * add.
     */
    @JvmField val tasks: TaskQueue = TaskQueue()

    /** Resources whose inputs changed: restarted at the start of the next flush round. */
    @JvmField val resourceQueue: ArrayList<ResourceNode<*, *>> = ArrayList()
    @JvmField val pendingErrors: ArrayList<Throwable> = ArrayList()

    fun requestFlush() {
        if (flushing || flushRequested) return
        flushRequested = true
        scheduler.requestFlush()
    }
}

internal class SettledEntry(val owner: Owner?, val block: () -> Unit)

/**
 * Runs every pending reaction now: render effects first, then the track halves of all queued
 * effects, then their bodies. Repeats while reactions cause further writes, then runs [onSettled]
 * callbacks.
 *
 * Calling [flush] while a flush is running is a no-op: the running flush picks up the new work.
 * While a [renderEffect] makes its first run, which is how UI is mounted, a flush is requested
 * instead of run: other effects would see, and change, what is still half built.
 * Errors from reactions that no [catchErrors] boundary handles are rethrown when the flush ends.
 */
public fun flush() {
    if (Runtime.flushing) return
    if (Runtime.mounting > 0) {
        Runtime.requestFlush()
        return
    }
    Runtime.flushing = true
    Runtime.flushRequested = false
    val flushMark = inspectFlushStart()
    var rounds = 0
    try {
        while (true) {
            Runtime.transition?.heldMemo?.clear()
            runTasks()
            if (Runtime.resourceQueue.isNotEmpty()) {
                val batch = ArrayList(Runtime.resourceQueue)
                Runtime.resourceQueue.clear()
                for (r in batch) {
                    r.flags = r.flags and QUEUED.inv()
                    r.bringUpToDate()
                }
            }
            val local = Runtime.localGraphQueue
            val render = Runtime.renderQueue
            val effects = Runtime.effectQueue
            if (local.isEmpty() && render.isEmpty() && effects.isEmpty()) {
                if (!Runtime.tasks.isEmpty() || Runtime.resourceQueue.isNotEmpty()) continue
                // Quiet: commit the transition if nothing in it is pending any more.
                if (commitIfSettled()) continue
                if (Runtime.revealQueue.isNotEmpty()) {
                    // Boundaries whose content became ready: reveal (activates it, queues deferred
                    // work).
                    val reveals = ArrayList(Runtime.revealQueue)
                    Runtime.revealQueue.clear()
                    for (boundary in reveals) boundary.reveal()
                    continue
                }
                if (Runtime.settledQueue.isEmpty()) break
                runSettled()
                continue
            }
            if (++rounds > Runtime.maxFlushIterations) {
                local.clear()
                render.clear()
                effects.clear()
                throw FlushCascadeException(
                    "Reactions kept re-triggering after ${Runtime.maxFlushIterations} rounds; " +
                        "an effect is probably writing a signal it (indirectly) depends on."
                )
            }
            if (local.isNotEmpty()) {
                val batch = ArrayList(local)
                local.clear()
                batch.sortBy { it.order }
                for (graph in batch) graph.runUpdate()
            }
            if (render.isNotEmpty()) {
                Runtime.renderQueue = Runtime.spareReactions
                Runtime.spareReactions = render
                orderReactions(render)
                for (i in render.indices) {
                    val e = render[i]
                    e.flags = e.flags and QUEUED.inv()
                    if (deferIfHeld(e)) continue
                    if (e.refreshTrack()) e.runBody()
                }
                render.clear()
            }
            if (effects.isNotEmpty()) {
                Runtime.effectQueue = Runtime.spareReactions
                Runtime.spareReactions = effects
                orderReactions(effects)
                for (i in effects.indices) {
                    val e = effects[i]
                    e.flags = e.flags and QUEUED.inv()
                    if (deferIfHeld(e)) continue
                    if (e.refreshTrack()) e.bodyPending = true
                }
                for (i in effects.indices) {
                    val e = effects[i]
                    if (!e.bodyPending) continue
                    // Inside an inactive owner the body waits; it runs (with the latest value) on
                    // activation.
                    if (e.flags and INACTIVE != 0) e.defer(e) else e.runBody()
                }
                effects.clear()
            }
        }
    } finally {
        Runtime.spareReactions.clear()
        Runtime.flushing = false
        endBatch()
        inspectFlushEnd(flushMark, rounds)
    }
    rethrowPendingErrors()
}

/**
 * Runs [block], then [flush]es, so reactions to writes made in [block] are applied before
 * returning.
 */
public inline fun <T> flush(block: () -> T): T {
    val result = block()
    flush()
    return result
}

/**
 * While a transition is held, a stale reaction that depends on held sources waits for the commit.
 */
private fun deferIfHeld(e: ReactionNode): Boolean {
    val t = Runtime.transition ?: return false
    if (e.flags and STALE == 0 || !isHeld(e)) return false
    t.deferred.add(e)
    return true
}

// A single signal usually notifies subscribers in creation order.
private fun orderReactions(batch: ArrayList<ReactionNode>) {
    for (i in 1 until batch.size) {
        if (batch[i - 1].id > batch[i].id) {
            batch.sortBy { it.id }
            return
        }
    }
}

/**
 * Runs the coroutine continuations queued for the graph thread (those queued meanwhile wait for the
 * next round).
 */
private fun runTasks() {
    var budget = 10_000
    while (budget-- > 0) {
        val task = Runtime.tasks.poll() ?: return
        val prevObserver = Runtime.observer
        val prevOwner = Runtime.owner
        Runtime.observer = null
        Runtime.owner = null
        try {
            task.run()
        } finally {
            Runtime.observer = prevObserver
            Runtime.owner = prevOwner
        }
    }
}

private fun runSettled() {
    val batch = ArrayList(Runtime.settledQueue)
    Runtime.settledQueue.clear()
    for (entry in batch) {
        val owner = entry.owner
        if (owner != null && owner.isDisposed) continue
        if (owner != null && !owner.isActive) {
            owner.defer(entry)
            continue
        }
        val prevObserver = Runtime.observer
        val prevOwner = Runtime.owner
        Runtime.observer = null
        Runtime.owner = owner
        try {
            entry.block()
        } catch (t: Throwable) {
            handleError(owner, t)
        } finally {
            Runtime.observer = prevObserver
            Runtime.owner = prevOwner
        }
    }
}

private fun rethrowPendingErrors() {
    val errors = Runtime.pendingErrors
    if (errors.isEmpty()) return
    val first = errors[0]
    for (i in 1 until errors.size) first.addSuppressed(errors[i])
    errors.clear()
    throw first
}

/** Routes [error] to the nearest [catchErrors] handler above [start], or rethrows it. */
internal fun handleError(start: Owner?, error: Throwable) {
    var owner = start
    while (owner != null) {
        val handler = owner.errorHandler
        if (handler != null) {
            try {
                handler(error)
            } catch (t: Throwable) {
                handleError(owner.parent, t)
            }
            return
        }
        owner = owner.parent
    }
    if (Runtime.flushing) Runtime.pendingErrors.add(error) else throw error
}
