package crow.query

import crow.signals.Equality
import crow.signals.Lane
import crow.signals.NoOwnerException
import crow.signals.Owner
import crow.signals.Resource
import crow.signals.currentOwner
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.resource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation

/**
 * Declares a query (RFC §15): what to load for a key, and how fresh it must be. A query is a
 * stateless, typed descriptor, declared once at the top level; the cached data lives in the
 * [QueryClient] provided by [LocalQueryClient].
 *
 * ```
 * val PokemonDetails = query(QueryPolicy(staleTime = Duration.INFINITE)) { name: String -> api.info(name) }
 *
 * @Ui fun Details(@Once name: String) {
 *     val info = PokemonDetails(name)          // a Resource: Loading, Errored and the router work with it
 *     Text("HP ${info().hp}")                   // only this text updates when fresh data lands
 * }
 * ```
 *
 * Compared with TanStack Query: keys are typed (a wrong key is a compile error, not a cache miss),
 * reads are fine-grained (no `select`, nothing re-renders), and mutations are actions:
 * ```
 * val rename = action { (name, nick): Pair<String, String> ->
 *     PokemonDetails.optimistic(name) { it.copy(nickname = nick) }   // on screen now, reverted if this fails
 *     api.rename(name, nick)
 *     PokemonDetails.invalidate(name).await()                      // the overlay stays until server truth lands
 * }
 * ```
 *
 * @param K Cache key type; must implement value `equals`/`hashCode`.
 * @param T Loaded data type.
 * @param policy Freshness, garbage-collection, and retry policy shared by all keys of this query.
 * @param fetch Suspending loader executed on the client's coroutine scope when data is missing or
 *   revalidated.
 */
public fun <K, T> query(
    policy: QueryPolicy = QueryPolicy(),
    fetch: suspend (key: K) -> T,
): Query<K, T> = Query(SimpleQuery(policy, fetch))

/**
 * A stateless, typed query descriptor (created with [query], RFC §15).
 *
 * Invoking it creates an observer tied to the current [crow.signals.Owner] (throwing
 * [crow.signals.NoOwnerException] outside an owner); the other methods act on the cache and take
 * their client from [LocalQueryClient] by default (pass `client` explicitly where no owner context
 * is active, such as inside a click handler or background coroutine). All methods must be called on
 * the graph thread.
 */
public class Query<K, T> internal constructor(internal val def: QueryDef<K, T>) {

    /**
     * Observes the entry for [key] as a [QueryResource]: a first load waits under the nearest
     * `Loading` boundary, an error reaches the nearest `Errored` boundary, and data already cached
     * shows at once (revalidated in the background if stale, without holding a transition). Must be
     * called on the graph thread inside an active owner; the observation ends when that owner is
     * disposed.
     */
    public operator fun invoke(key: K): QueryResource<T> =
        QueryObserver(currentQueryClient(), def) { key }

    /**
     * Like `invoke(key)`, for a key that changes over time: [key] is tracked. Switching to a key
     * with cached data shows it immediately; switching to a key with nothing cached holds the
     * previous data in the committed view (a transition, like any [Resource]) until the new data
     * lands. Must be called on the graph thread inside an active owner.
     */
    public operator fun invoke(key: () -> K): QueryResource<T> =
        QueryObserver(currentQueryClient(), def, key)

    /**
     * Marks the data for [key] stale. If an observer shows it (or another caller awaits it), it is
     * refetched in the background while the old data stays on screen; the returned [Deferred]
     * completes when fresh data lands (so an `action { }` awaiting it keeps its optimistic overlay
     * until server truth arrives). If nobody observes or awaits it, the next observer will load it
     * and the returned [Deferred] is already completed. Call on the graph thread.
     */
    public fun invalidate(key: K, client: QueryClient = currentQueryClient()): Deferred<Unit> =
        client.existing(def, key)?.invalidate() ?: CompletableDeferred(Unit)

    /**
     * Invalidates every cached key of this query. Completes when all active refetches have landed.
     * Call on the graph thread.
     */
    public fun invalidateAll(client: QueryClient = currentQueryClient()): Deferred<Unit> =
        invalidateWhere(client) { true }

    /**
     * Invalidates cached keys matching [predicate]. Completes when all active refetches have
     * landed. Call on the graph thread.
     */
    public fun invalidateWhere(
        client: QueryClient = currentQueryClient(),
        predicate: (K) -> Boolean,
    ): Deferred<Unit> {
        val done = client.entriesOf(def).filter { predicate(it.key) }.map { it.invalidate() }
        return client.scope.async { for (d in done) d.await() }
    }

    /**
     * Loads [key] now unless it is already cached and fresh, for a screen that is about to show it
     * (call before navigating so the destination renders without a spinner). Completes when fresh
     * data has landed. Call on the graph thread.
     */
    public fun prefetch(key: K, client: QueryClient = currentQueryClient()): Deferred<Unit> =
        client.entry(def, key).prefetch()

    /**
     * Returns the currently cached data for [key], or `null` if uncached. Untracked and never
     * starts a load. Call on the graph thread.
     */
    public fun peek(key: K, client: QueryClient = currentQueryClient()): T? =
        client.existing(def, key)?.currentData()

    /**
     * Replaces the cached data for [key] directly (for example from a mutation's server response).
     * Applies immediately—even inside an `action { }`—and supersedes any fetch already in flight by
     * advancing the entry's epoch. Call on the graph thread.
     */
    public fun set(key: K, value: T, client: QueryClient = currentQueryClient()) {
        client.entry(def, key).set(value)
    }

    /**
     * Inside an `action { }`: overlays `transform(data)` for [key] everywhere at once, and removes
     * the overlay atomically when the action ends (avoiding flicker on success and reverting on
     * failure). Any fetch already in flight is cancelled because it predates the mutation.
     *
     * Does nothing if [key] has no cached data yet; otherwise throws [IllegalStateException] if
     * called outside an action. Call on the graph thread.
     */
    public fun optimistic(key: K, client: QueryClient = currentQueryClient(), transform: (T) -> T) {
        client.existing(def, key)?.optimistic(transform)
    }
}

/** Observes a query with no key: `Feed()` for `val Feed = query { _: Unit -> api.feed() }`. */
public operator fun <T> Query<Unit, T>.invoke(): QueryResource<T> = invoke(Unit)

/**
 * A query's data as a [Resource], plus the state of background work the resource itself doesn't
 * show: [isPending] is only true while new data is *held* (a first load or a switch to an uncached
 * key), so a spinner reading [isFetching] can also show silent revalidation.
 */
public interface QueryResource<out T> : Resource<T> {
    /**
     * True while any fetch for the current key runs, including background revalidation. Tracked.
     */
    public val isFetching: Boolean

    /**
     * The error of the last background revalidation that failed while data was shown (the data
     * stays). Tracked.
     */
    public val refreshError: Throwable?
}

private class SimpleQuery<K, T>(policy: QueryPolicy, private val fetch: suspend (K) -> T) :
    QueryDef<K, T>(policy) {
    override suspend fun load(key: K, current: T?, hasCurrent: Boolean): T = fetch(key)
}

/**
 * One owner observing one query: a resource projecting the current key's entry. The projection
 * answers synchronously whenever the entry has data, so cached data and background revalidation
 * never hold a transition; it suspends only while nothing has loaded, which is what makes a first
 * load wait under `Loading` and a switch to an uncached key hold the previous data.
 */
internal class QueryObserver<K, T>(
    private val client: QueryClient,
    private val def: QueryDef<K, T>,
    keyOf: () -> K,
) : QueryResource<T> {
    private val owner: Owner =
        currentOwner()
            ?: throw NoOwnerException(
                "A query is observed by an owner: read it inside a component or root { }"
            )
    private var entry: Entry<K, T>? = null

    /** The entry currently observed, for the extra state ([isFetching]) that follows the key. */
    private val shown = externalSignal<Entry<K, T>?>(null, Equality.Referential, Lane.Immediate)

    private val node: Resource<T>

    init {
        onCleanup {
            entry?.unobserve(owner)
            entry = null
        }
        // When the owning scope resumes (returning from background or revealing a covered screen),
        // revalidate stale data in the background if the query's policy permits it.
        if (def.policy.revalidateOnForeground) {
            renderEffect({ owner.active.value }) { active, prev ->
                if (active && prev == false) entry?.revalidateIfShown()
            }
        }
        node = resource {
            val e = client.entry(def, keyOf())
            switchTo(e)
            val snapshot = e.view.value
            val error = snapshot.error
            @Suppress("UNCHECKED_CAST") // hasData: the entry's data is T.
            when {
                snapshot.hasData -> snapshot.data as T
                // A failed load being retried (this observer's arrival starts the retry): wait for
                // it rather than show the old error. Tracked, so the retry ending restarts the run.
                error != null -> if (e.fetching.value) awaitCancellation() else throw error
                else -> awaitCancellation() // the entry's data landing restarts this run
            }
        }
    }

    private fun switchTo(next: Entry<K, T>) {
        if (entry === next) return
        entry?.unobserve(owner)
        entry = next
        shown.value = next
        next.observe(owner)
    }

    internal val shownEntry: Entry<K, T>?
        get() = shown.value

    internal val currentEntry: Entry<K, T>?
        get() = entry

    override val value: T
        get() = node.value

    override fun peek(): T = node.peek()

    override val isPending: Boolean
        get() = node.isPending

    override val error: Throwable?
        get() = node.error

    /**
     * Refetches the current key now, even if fresh; the data on screen stays until the new data
     * lands.
     */
    override fun reload() {
        entry?.invalidate()
    }

    override suspend fun await(): T = node.await()

    override val isFetching: Boolean
        get() = shown.value?.fetching?.value ?: false

    override val refreshError: Throwable?
        get() = shown.value?.refreshError?.value
}
