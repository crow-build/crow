package crow.query

import crow.signals.Disposable
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.OptimisticSignal
import crow.signals.Owner
import crow.signals.externalSignal
import crow.signals.optimistic
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * What a query loads, and how ([QueryPolicy]). [load] gets the entry's current data so an infinite
 * query can refetch as many pages as it shows.
 */
internal abstract class QueryDef<K, T>(val policy: QueryPolicy) {
    abstract suspend fun load(key: K, current: T?, hasCurrent: Boolean): T
}

/**
 * What an entry shows: its data, or the error of a load that never produced data. Compared with
 * `==`.
 */
internal data class Snapshot(val hasData: Boolean, val data: Any?, val error: Throwable?) {
    companion object {
        val Empty = Snapshot(hasData = false, data = null, error = null)
    }
}

/**
 * One cached (query, key): its data in external signals (the outside world, never staged by an
 * action, never held by a transition), the fetch in flight, and who observes it.
 *
 * **Epochs.** Every invalidation, write and optimistic mutation bumps [epoch]. A fetch remembers
 * the epoch it started in and its result is applied only if the epoch is unchanged, so a response
 * that left the server before a mutation can never overwrite the mutation's result.
 */
internal class Entry<K, T>(
    private val client: QueryClient,
    val query: QueryDef<K, T>,
    val key: K,
) {
    val data = externalSignal(Snapshot.Empty, lane = Lane.Immediate)

    /** [data] with optimistic overlays from running actions: what observers show. */
    val view: OptimisticSignal<Snapshot> = optimistic(data)

    val fetching = externalSignal(false, lane = Lane.Immediate)
    val extending = externalSignal(false, lane = Lane.Immediate)
    val refreshError = externalSignal<Throwable?>(null, Equality.Referential, Lane.Immediate)

    var lastUsed = 0L
    private var epoch = 0L
    private var updatedAt = 0L
    private var invalidated = false
    private var discarded = false

    private var job: Job? = null
    private var jobEpoch = -1L

    /**
     * The fetch in flight was asked for explicitly (prefetch, awaited invalidation): finish it even
     * if nobody observes.
     */
    private var pinned = false

    /** A page appended by an infinite query ([extend]). */
    private var extendJob: Job? = null

    private val observers = ArrayList<Owner>()
    private var waiters: ArrayList<Waiter>? = null
    private var gcTask: Disposable? = null

    private class Waiter(val epoch: Long, val done: CompletableDeferred<Unit>)

    val isEvictable: Boolean
        get() = observers.isEmpty() && waiters.isNullOrEmpty()

    val isStale: Boolean
        get() {
            if (!data.peek().hasData || invalidated) return true
            val stale = query.policy.staleTime
            if (stale == Duration.INFINITE) return false
            return client.clock.nowMillis() - updatedAt >= stale.inWholeMilliseconds
        }

    @Suppress("UNCHECKED_CAST") // Snapshot.data holds this entry's T whenever hasData is true.
    fun currentData(): T? = data.peek().let { if (it.hasData) it.data as T else null }

    // --- Observers ---------------------------------------------------------------------------

    fun observe(owner: Owner) {
        observers += owner
        gcTask?.dispose()
        gcTask = null
        if (isStale) fetch()
    }

    fun unobserve(owner: Owner) {
        observers.remove(owner)
        if (observers.isNotEmpty()) return
        scheduleGc()
        // A first load nobody waits for any more is cancelled; a revalidation of data we keep
        // finishes, since the cache will likely be shown again (back navigation). Checked on the
        // next graph turn: content remounted in the same flush (a boundary retrying) keeps its
        // load.
        if (!data.peek().hasData && job != null)
            client.scope.launch {
                if (
                    observers.isEmpty() &&
                        !data.peek().hasData &&
                        !pinned &&
                        waiters.isNullOrEmpty()
                )
                    cancelFetch()
            }
    }

    /**
     * An operation that doesn't observe (prefetch, set, invalidate) touched this entry: let it
     * expire if nobody comes.
     */
    private fun expireIfUnobserved() {
        if (observers.isEmpty() && gcTask == null) scheduleGc()
    }

    private fun scheduleGc() {
        val gc = query.policy.gcTime
        if (gc == Duration.INFINITE || discarded) return
        gcTask?.dispose()
        gcTask =
            client.clock.schedule(gc.inWholeMilliseconds) {
                gcTask = null
                if (isEvictable) client.remove(this) else if (observers.isEmpty()) scheduleGc()
            }
    }

    fun revalidateIfShown() {
        if (isStale && observers.any { it.isActive && !it.isDisposed }) fetch()
    }

    // --- Fetching ----------------------------------------------------------------------------

    /** Starts a fetch for the current epoch, or joins the one in flight (deduplication). */
    fun fetch(pin: Boolean = false) {
        if (discarded) return
        if (pin) pinned = true
        if (job != null && jobEpoch == epoch) return
        job?.cancel() // from an older epoch: its result would be discarded anyway
        val myEpoch = epoch
        val start = data.peek()
        jobEpoch = myEpoch
        fetching.value = true
        var self: Job? = null
        self =
            client.scope.launch {
                try {
                    var attempt = 0
                    while (true) {
                        val outcome = loadCatching {
                            query.load(key, start.typedData(), start.hasData)
                        }
                        if (epoch != myEpoch || discarded)
                            return@launch // superseded: never overwrite newer truth
                        val error = outcome.exceptionOrNull()
                        if (error == null) {
                            succeed(outcome.getOrThrow(), myEpoch)
                            return@launch
                        }
                        if (attempt >= query.policy.retries) {
                            fail(error, myEpoch)
                            return@launch
                        }
                        attempt++
                        client.clock.sleep(query.policy.retryDelay(attempt))
                    }
                } finally {
                    if (job === self) finishedFetch()
                }
            }
        job = self
    }

    private fun finishedFetch() {
        job = null
        pinned = false
        fetching.value = false
    }

    private fun cancelFetch() {
        val running = job ?: return
        finishedFetch() // before cancel: a job cancelled before it started never reaches its
                        // finally
        running.cancel()
    }

    private fun succeed(value: T, fetchEpoch: Long) {
        updatedAt = client.clock.nowMillis()
        invalidated = false
        refreshError.value = null
        data.value = Snapshot(hasData = true, data = value, error = null)
        completeWaiters(fetchEpoch, null)
    }

    private fun fail(error: Throwable, fetchEpoch: Long) {
        // Data already shown stays shown; only a load with nothing to show surfaces its error.
        if (data.peek().hasData) refreshError.value = error
        else data.value = Snapshot(hasData = false, data = null, error = error)
        completeWaiters(fetchEpoch, error)
    }

    // --- Operations from the query descriptor --------------------------------------------------

    /**
     * Marks the data stale and, if anyone shows it, refetches; the result completes when fresh data
     * lands.
     */
    fun invalidate(): Deferred<Unit> {
        bumpEpoch()
        invalidated = true
        if (observers.isEmpty() && waiters.isNullOrEmpty()) {
            expireIfUnobserved()
            return CompletableDeferred(Unit)
        }
        // Observed, or someone awaits fresh data (a prefetch whose fetch this just superseded):
        // refetch, or that promise is never kept.
        val done = await(epoch)
        fetch(pin = true)
        return done
    }

    /** Loads now unless the data is fresh; the result completes when it is. */
    fun prefetch(): Deferred<Unit> {
        expireIfUnobserved()
        if (!isStale) return CompletableDeferred(Unit)
        val done = await(epoch)
        fetch(pin = true)
        return done
    }

    fun set(value: T) {
        bumpEpoch()
        cancelFetch()
        succeed(value, epoch)
        expireIfUnobserved()
    }

    /**
     * Overlays `transform(data)` for the running action; the next fetch replaces it with server
     * truth.
     */
    fun optimistic(transform: (T) -> T) {
        val shown = view.peek()
        if (!shown.hasData) return
        @Suppress("UNCHECKED_CAST") // hasData: data is T.
        val next = transform(shown.data as T)
        view.set(Snapshot(hasData = true, data = next, error = null)) // throws outside an action
        bumpEpoch() // a response already on its way predates the mutation
        invalidated = true
        if (job != null) {
            cancelFetch()
            if (!waiters.isNullOrEmpty())
                fetch(pin = true) // someone awaits fresh data: keep that promise
        }
    }

    /**
     * Appends to the data (an infinite query's next page) unless a fetch or another append is in
     * flight. Applied only if no invalidation or write happened meanwhile.
     */
    fun extend(step: suspend (current: T) -> T): Boolean {
        if (discarded || job != null || extendJob != null) return false
        val start = data.peek()
        if (!start.hasData) return false
        @Suppress("UNCHECKED_CAST") // hasData: data is T.
        val current = start.data as T
        val myEpoch = epoch
        extending.value = true
        var self: Job? = null
        self =
            client.scope.launch {
                try {
                    var attempt = 0
                    while (true) {
                        val outcome = loadCatching { step(current) }
                        if (epoch != myEpoch || discarded) return@launch
                        val error = outcome.exceptionOrNull()
                        if (error == null) {
                            refreshError.value = null
                            data.value =
                                Snapshot(hasData = true, data = outcome.getOrThrow(), error = null)
                            return@launch
                        }
                        if (attempt >= query.policy.retries) {
                            refreshError.value = error
                            return@launch
                        }
                        attempt++
                        client.clock.sleep(query.policy.retryDelay(attempt))
                    }
                } finally {
                    if (extendJob === self) {
                        extendJob = null
                        extending.value = false
                    }
                }
            }
        extendJob = self
        return true
    }

    /** Forgets the data and, since someone observes it, loads again ([QueryClient.clear]). */
    fun reset() {
        bumpEpoch()
        cancelFetch()
        updatedAt = 0
        invalidated = false
        refreshError.value = null
        data.value = Snapshot.Empty
        fetch()
    }

    /** Removed from the client: stop everything. */
    fun discard() {
        discarded = true
        bumpEpoch()
        cancelFetch()
        gcTask?.dispose()
        gcTask = null
        val pending = waiters
        waiters = null
        pending?.forEach {
            it.done.cancel(CancellationException("The query entry was removed from its client"))
        }
    }

    private fun bumpEpoch() {
        epoch++
        extendJob?.let {
            extendJob = null
            extending.value = false
            it.cancel()
        }
    }

    private fun await(forEpoch: Long): Deferred<Unit> {
        val done = CompletableDeferred<Unit>()
        (waiters ?: ArrayList<Waiter>().also { waiters = it }) += Waiter(forEpoch, done)
        return done
    }

    private fun completeWaiters(fetchEpoch: Long, error: Throwable?) {
        val list = waiters ?: return
        val ready = list.filter { it.epoch <= fetchEpoch }
        if (ready.isEmpty()) return
        list.removeAll(ready)
        if (list.isEmpty()) waiters = null
        for (w in ready) if (error == null) w.done.complete(Unit)
        else w.done.completeExceptionally(error)
        if (observers.isEmpty()) expireIfUnobserved()
    }

    @Suppress("UNCHECKED_CAST") // hasData: data is T; otherwise null.
    private fun Snapshot.typedData(): T? = if (hasData) data as T else null
}

/** Runs a load, turning its failure (but not cancellation) into a result. */
private suspend inline fun <T> loadCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        Result.failure(t)
    }

/** Waits on the client's clock, so retries are deterministic in tests. */
internal suspend fun QueryClock.sleep(duration: Duration) {
    suspendCancellableCoroutine { cont ->
        val task = schedule(duration.inWholeMilliseconds) { cont.resume(Unit) }
        cont.invokeOnCancellation { task.dispose() }
    }
}
