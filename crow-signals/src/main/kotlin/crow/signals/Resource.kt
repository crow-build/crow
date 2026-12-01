package crow.signals

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * A value loaded asynchronously (RFC §5.8). Reading [Read.value] gives the last loaded value; while
 * nothing has loaded yet, the read is *not ready* ([NotReady]): the reading binding or effect waits
 * under its [LoadingBoundary] (or returns the `loadingValue`, if one was given).
 *
 * When an input changes, the resource starts a new run and keeps showing its previous value in the
 * committed view, with [isPending] `true`, until the new one lands. A superseded run is cancelled
 * and its result discarded. Errors are thrown to readers of [Read.value] (reaching [catchErrors] /
 * `Errored` boundaries).
 *
 * **Threading:** All properties and [reload] are confined to the graph thread; [await] suspends
 * until the current run settles on [kotlinx.coroutines.Dispatchers.Crow].
 */
public interface Resource<out T> : Read<T> {
    /**
     * `true` while a run for newer inputs (or a [reload]) is in flight. Tracked on the immediate
     * lane so spinners reading only [isPending] are never held by a transition.
     */
    public val isPending: Boolean

    /**
     * The error of the last finished run, or `null` if it succeeded or has not finished. Tracked.
     */
    public val error: Throwable?

    /**
     * Starts a fresh load with the current inputs even if they have not changed. The previous value
     * remains visible in the committed view until the reload settles. Call on the graph thread.
     */
    public fun reload()

    /**
     * Suspends until the value for the current inputs has loaded, then returns it (or throws its
     * error).
     */
    public suspend fun await(): T
}

/**
 * The scope of a resource run: a [CoroutineScope] cancelled when the run is superseded or its owner
 * is disposed.
 */
public interface ResourceScope : CoroutineScope

/**
 * Creates a [Resource] computed by [compute], owned by the current [Owner] (RFC §5.8).
 *
 * Reactive reads in [compute] **before its first suspension point** are tracked: when any of them
 * changes, the resource cancels the previous run and starts a new one. Reads after a suspension are
 * not tracked (use the keyed [resource] overload to be explicit).
 *
 * Runs start synchronously until their first suspension and resume on
 * [kotlinx.coroutines.Dispatchers.Crow]; switch dispatchers with `withContext(Dispatchers.IO)` for
 * blocking work. If [compute] completes without suspending (for example a cache hit), the resource
 * settles synchronously without a pending flash or transition hold.
 *
 * Must be called on the graph thread inside an active owner (throws [NoOwnerException] otherwise).
 *
 * @param loadingValue Optional provisional value returned instead of throwing [NotReady] while the
 *   first load is in flight. Note that `null` means "no provisional value" (throws [NotReady]).
 * @param compute Suspending computation tracked until its first suspension.
 */
public fun <T> resource(
    loadingValue: T? = null,
    compute: suspend ResourceScope.() -> T,
): Resource<T> {
    val owner =
        Runtime.owner
            ?: throw NoOwnerException(
                "resource() needs an owner; create it inside root { } or a component"
            )
    val node =
        ResourceNode<Unit, T>(owner, key = null, fetch = { compute() }, loadingValue = loadingValue)
    node.start()
    return node
}

/**
 * Creates a keyed [Resource] that loads `fetch(key())`, owned by the current [Owner] (RFC §5.8).
 *
 * [key] is tracked; a new run starts only when its result changes by structural equality (`==`).
 * [fetch] is untracked, starts synchronously until its first suspension, and resumes on
 * [kotlinx.coroutines.Dispatchers.Crow]. Must be called on the graph thread inside an active owner
 * (throws [NoOwnerException] otherwise).
 *
 * @param key Tracked key selector; structural changes trigger a new [fetch] run.
 * @param loadingValue Optional provisional value returned instead of throwing [NotReady] while the
 *   first load is in flight.
 * @param fetch Suspending loader receiving the evaluated key.
 */
public fun <K, T> resource(
    key: () -> K,
    loadingValue: T? = null,
    fetch: suspend ResourceScope.(key: K) -> T,
): Resource<T> {
    val owner =
        Runtime.owner
            ?: throw NoOwnerException(
                "resource() needs an owner; create it inside root { } or a component"
            )
    val node = ResourceNode(owner, key, fetch, loadingValue)
    node.start()
    return node
}

private object NoKey

internal class ResourceNode<K, T>(
    parent: Owner,
    /** Null for the compute form, where the run itself is tracked until it first suspends. */
    private val key: (() -> K)?,
    private val fetch: suspend ResourceScope.(K) -> T,
    private val loadingValue: T?,
) : Computation(parent), Source, Resource<T> {
    override var subsHead: Link? = null
    override var subsTail: Link? = null
    override var version: Int = 0
        private set

    private var settled: Any? = null
    private var failure: Throwable? = null
    private var pending = false
    private var runId = 0
    private var job: Job? = null
    private var currentKey: Any? = NoKey

    /**
     * A run that finished while still in its tracked (synchronous) part; applied right after it.
     */
    private var syncResult: Any? = NoKey
    private var syncError: Throwable? = null

    /** Completed (and cleared) whenever the resource settles; [await] waits on it. */
    private var settledSignal: CompletableDeferred<Unit>? = null

    override val subscribesToDeps: Boolean
        get() = true

    /** A dependency changed: restart in the next flush even if nobody reads this meanwhile. */
    override fun onStale() {
        if (flags and QUEUED != 0) return
        flags = flags or QUEUED
        Runtime.resourceQueue.add(this)
        Runtime.requestFlush()
    }

    override fun bringUpToDate() {
        if (flags and (STALE or DISPOSED) != STALE) return
        val changed = depsChanged()
        flags = flags and STALE.inv()
        if (changed) start()
    }

    // --- Reads -----------------------------------------------------------------------------

    override val value: T
        get() {
            bringUpToDate()
            trackRead(this)
            return viewValue()
        }

    override fun peek(): T {
        bringUpToDate()
        return viewValue()
    }

    @Suppress("UNCHECKED_CAST")
    private fun viewValue(): T {
        if (Runtime.view === View.Committed) {
            val c = committedValueOf(this)
            if (c !== NoValue) return c as T
        }
        return current()
    }

    @Suppress("UNCHECKED_CAST")
    private fun current(): T {
        failure?.let { throw it }
        if (flags and HAS_VALUE != 0) return settled as T
        if (loadingValue != null) return loadingValue
        notReady(this)
    }

    /**
     * Pending state is its own (immediate-lane) source, so a spinner that reads only [isPending] is
     * never held by the transition this resource is part of.
     */
    private var pendingSignal: SignalNode<Boolean>? = null

    override val isPending: Boolean
        get() {
            bringUpToDate()
            val s =
                pendingSignal
                    ?: SignalNode(pending, Equality.Structural, ownedWrite = true, immediate = true)
                        .also { pendingSignal = it }
            return s.value
        }

    override val error: Throwable?
        get() {
            bringUpToDate()
            trackRead(this)
            return failure
        }

    override fun reload() {
        if (flags and DISPOSED != 0) return
        start(force = true)
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun await(): T {
        while (true) {
            bringUpToDate()
            if (!pending) {
                failure?.let { throw it }
                return settled as T
            }
            val signal = settledSignal ?: CompletableDeferred<Unit>().also { settledSignal = it }
            signal.await()
        }
    }

    // --- Runs ------------------------------------------------------------------------------

    /**
     * Starts a run: evaluates the key (tracked), or, in the compute form, runs [fetch] tracked
     * until its first suspension. A run whose key is unchanged is skipped unless [force]d.
     */
    @Suppress("UNCHECKED_CAST")
    fun start(force: Boolean = false) {
        disposeChildrenAndCleanups()
        val prevObserver = Runtime.observer
        val prevOwner = Runtime.owner
        Runtime.observer = this
        Runtime.owner = this
        depsTail = null
        flags = (flags or RUNNING) and NOT_READY.inv()
        var keyError: Throwable? = null
        try {
            if (key != null) {
                val k =
                    try {
                        key()
                    } catch (t: Throwable) {
                        keyError = t
                        NoKey
                    }
                if (flags and NOT_READY != 0 || keyError === NotReady) {
                    keyError = NotReady
                } else if (keyError == null) {
                    if (!force && currentKey != NoKey && currentKey == k)
                        return // finally restores; no new run
                    currentKey = k
                    Runtime.observer = null // fetch is not tracked
                    launchRun(k as K)
                }
            } else {
                launchRun(Unit as K) // tracked until the run first suspends
            }
        } finally {
            Runtime.observer = prevObserver
            Runtime.owner = prevOwner
            flags = flags and (RUNNING or STALE).inv()
            removeDepsAfterCursor()
        }
        if (keyError != null) {
            // Not ready: wait for the key's dependency (tracked) to change. Error: show it.
            job?.cancel()
            job = null
            runId++
            if (keyError === NotReady) {
                setPending(true)
                holdIfShowingValue()
            } else {
                settle(null, keyError)
            }
            return
        }
        val result = syncResult
        if (result !== NoKey || syncError != null) {
            val error = syncError
            syncResult = NoKey
            syncError = null
            finish(result, error)
        }
    }

    private fun launchRun(k: K) {
        job?.cancel()
        val id = ++runId
        val runJob = Job()
        val scope =
            object : ResourceScope {
                override val coroutineContext = GraphDispatcher + runJob
            }
        // UNDISPATCHED: runs synchronously on this thread until the first suspension, with this
        // node as the observer, which is what tracks the compute form's reads.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val outcome: Any? =
                try {
                    fetch(scope, k)
                } catch (c: CancellationException) {
                    if (runJob.isCancelled) return@launch // superseded or disposed
                    c
                } catch (t: Throwable) {
                    t
                }
            complete(id, outcome)
        }
        job = runJob
        // A run that already has its answer (a cache hit, a value computed without suspending)
        // settles like a derived value: no pending flash, and no hold, so it never joins and waits
        // for an unrelated transition. Only a run that is really in flight is pending and holds.
        val answeredNow = syncResult !== NoKey && syncError !== NotReady && flags and NOT_READY == 0
        if (!answeredNow) {
            setPending(true)
            holdIfShowingValue()
        }
    }

    private fun complete(id: Int, outcome: Any?) {
        if (id != runId || flags and DISPOSED != 0) return // superseded
        val error = outcome as? Throwable
        if (flags and RUNNING != 0) {
            // Finished without suspending: apply once the tracked part is over.
            syncResult = if (error == null) outcome else null
            syncError = error
            return
        }
        finish(outcome, error)
    }

    private fun finish(value: Any?, error: Throwable?) {
        job = null
        if (error === NotReady || flags and NOT_READY != 0) {
            // It read a resource that isn't ready: stay pending; that dependency restarts this run.
            setPending(true)
            return
        }
        settle(value, error)
    }

    private fun settle(value: Any?, error: Throwable?) {
        setPending(false)
        // Like a derived value: a run that lands on an equal value notifies nobody (a refetch
        // returning unchanged data, server truth matching an optimistic overlay).
        val unchanged =
            error == null && failure == null && flags and HAS_VALUE != 0 && settled == value
        if (!unchanged) {
            if (flags and HAS_VALUE != 0 && failure == null) recordOld(this, settled)
            if (error != null) {
                failure = error
            } else {
                failure = null
                settled = value
                flags = flags or HAS_VALUE
            }
            changed()
        }
        endHold(this)
        settledSignal?.let {
            settledSignal = null
            it.complete(Unit)
        }
    }

    private fun setPending(value: Boolean) {
        if (pending == value) return
        pending = value
        pendingSignal?.writeCommitted(value) // runtime state: never staged by an action
    }

    /**
     * Loading again while showing a value: hold it, with the writes that caused this run, in a
     * transition. Called on every new run, not only when pending starts: a resource that is already
     * loading and restarts brings the new batch's writes into the hold too.
     */
    private fun holdIfShowingValue() {
        if (flags and HAS_VALUE != 0 && failure == null) beginHold(this)
    }

    private fun changed() {
        version++
        Runtime.globalVersion++
        notifySubscribers(this)
        Runtime.requestFlush()
    }

    override fun onFirstSubscriber() {}

    override fun onLastSubscriberRemoved() {}

    override fun onDispose() {
        endHold(this)
        job?.cancel()
        job = null
        runId++
        unlinkAllDeps()
        flags = flags or DISPOSED
        settledSignal?.cancel()
        settledSignal = null
    }

    override fun toString(): String =
        "Resource(${if (flags and HAS_VALUE != 0) settled else "<loading>"}${if (pending) ", pending" else ""})"
}
