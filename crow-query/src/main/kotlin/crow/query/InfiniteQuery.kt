package crow.query

import kotlinx.coroutines.Deferred

/**
 * Declares a paginated query (RFC §15): pages loaded one after another by cursor, exposed as one
 * growing list via [InfiniteResource].
 *
 * ```
 * val PokemonPages = infiniteQuery(
 *     initialCursor = { _: Unit -> 0 },
 *     nextCursor = { page, pages -> if (page.size < 20) null else pages.size },
 * ) { _, page -> api.page(page) }
 *
 * val pages = PokemonPages()
 * LazyColumn(pages().flatten()) { … if (nearTheEnd) pages.loadMore() }
 * ```
 *
 * Cursors are opaque (an offset, a page token, a timestamp): integer pages are just `C = Int`. When
 * the data is invalidated, the pages are refetched **in order**, each from the cursor the previous
 * one returned, for as many pages as were already shown, so items that moved between pages are
 * neither duplicated nor skipped.
 *
 * @param K Cache key type; must implement value `equals`/`hashCode`.
 * @param C Opaque cursor type passed to `fetch` for each page.
 * @param P Single-page payload type.
 * @param initialCursor Returns the cursor for the first page of a given key.
 * @param nextCursor Returns the cursor after `page` given all pages loaded so far, or `null` when
 *   no further pages exist.
 * @param policy Cache freshness, garbage-collection, and retry policy shared by all keys of this
 *   query.
 * @param fetch Suspending loader called for each `(key, cursor)` pair.
 */
public fun <K, C, P> infiniteQuery(
    initialCursor: (key: K) -> C,
    nextCursor: (page: P, pages: List<P>) -> C?,
    policy: QueryPolicy = QueryPolicy(),
    fetch: suspend (key: K, cursor: C) -> P,
): InfiniteQuery<K, C, P> = InfiniteQuery(PagedQuery(policy, initialCursor, nextCursor, fetch))

/**
 * A stateless, typed descriptor for a paginated query (created with [infiniteQuery], RFC §15).
 *
 * Calling [invoke] observes a key in the current [crow.signals.Owner] using [LocalQueryClient];
 * cache operations ([invalidate], [invalidateAll], [prefetch]) run on the graph thread and default
 * to [LocalQueryClient] (pass `client` explicitly where no owner is active, such as in a coroutine
 * or unowned callback).
 */
public class InfiniteQuery<K, C, P> internal constructor(private val def: PagedQuery<K, C, P>) {
    private val base = Query(def)

    /**
     * Observes the loaded pages for [key] as an [InfiniteResource] in the current owner. The first
     * page waits under the nearest `Loading` boundary; subsequent pages are appended via
     * [InfiniteResource.loadMore]. Must be called on the graph thread inside an active owner.
     */
    public operator fun invoke(key: K): InfiniteResource<P> =
        InfiniteObserver(QueryObserver(currentQueryClient(), def) { key }, def)

    /**
     * Marks [key] stale and, if observed (or awaited), refetches all currently loaded pages in
     * order (see [infiniteQuery]). Completes when the refetched pages have landed. Call on the
     * graph thread.
     */
    public fun invalidate(key: K, client: QueryClient = currentQueryClient()): Deferred<Unit> =
        base.invalidate(key, client)

    /**
     * Invalidates every cached key of this query. Completes when all active refetches have landed.
     * Call on the graph thread.
     */
    public fun invalidateAll(client: QueryClient = currentQueryClient()): Deferred<Unit> =
        base.invalidateAll(client)

    /**
     * Loads the first page for [key] now unless it is already cached and fresh. Completes when the
     * first page is fresh. Call on the graph thread.
     */
    public fun prefetch(key: K, client: QueryClient = currentQueryClient()): Deferred<Unit> =
        base.prefetch(key, client)
}

/** Observes a keyless paginated query: `Pages()` for `InfiniteQuery<Unit, C, P>`. */
public operator fun <C, P> InfiniteQuery<Unit, C, P>.invoke(): InfiniteResource<P> = invoke(Unit)

/**
 * The loaded pages of an [InfiniteQuery], in order, exposed as a [QueryResource].
 *
 * Note that appending a page via [loadMore] sets [isLoadingMore] rather than [isFetching] (which
 * tracks initial loads and full invalidation refetches). If [loadMore] exhausts retries, the
 * failure is surfaced through [refreshError] while existing pages remain visible.
 */
public interface InfiniteResource<P> : QueryResource<List<P>> {
    /** `true` while there is a next page to load. Tracked; `false` until the first page loads. */
    public val hasMore: Boolean

    /** `true` while a [loadMore] page append is in flight. Tracked. */
    public val isLoadingMore: Boolean

    /**
     * Starts loading the next page unless there is none, another [loadMore] is already running, or
     * a full refetch is in flight. Safe to call repeatedly as the user nears the end of a list.
     * Call on the graph thread. Returns `true` if a page load started.
     */
    public fun loadMore(): Boolean
}

/**
 * The pages and the cursors that loaded them. Compared with `==`, so an unchanged refetch notifies
 * nobody.
 */
internal data class Pages<C, P>(val pages: List<P>, val cursors: List<C>, val next: C?)

internal class PagedQuery<K, C, P>(
    policy: QueryPolicy,
    private val initialCursor: (K) -> C,
    private val nextCursor: (P, List<P>) -> C?,
    private val fetch: suspend (K, C) -> P,
) : QueryDef<K, Pages<C, P>>(policy) {

    /** Refetches as many pages as are shown (at least one), in order, re-deriving each cursor. */
    override suspend fun load(key: K, current: Pages<C, P>?, hasCurrent: Boolean): Pages<C, P> {
        val count = if (hasCurrent && current != null) current.pages.size.coerceAtLeast(1) else 1
        val pages = ArrayList<P>(count)
        val cursors = ArrayList<C>(count)
        var cursor: C = initialCursor(key)
        while (true) {
            val page = fetch(key, cursor)
            pages += page
            cursors += cursor
            val next = nextCursor(page, pages)
            if (next == null || pages.size >= count) return Pages(pages, cursors, next)
            cursor = next
        }
    }

    suspend fun loadNext(key: K, current: Pages<C, P>): Pages<C, P> {
        val cursor = current.next ?: return current
        val page = fetch(key, cursor)
        val pages = current.pages + page
        return Pages(pages, current.cursors + cursor, nextCursor(page, pages))
    }
}

private class InfiniteObserver<K, C, P>(
    private val observer: QueryObserver<K, Pages<C, P>>,
    private val def: PagedQuery<K, C, P>,
) : InfiniteResource<P> {
    override val value: List<P>
        get() = observer.value.pages

    override fun peek(): List<P> = observer.peek().pages

    override val isPending: Boolean
        get() = observer.isPending

    override val error: Throwable?
        get() = observer.error

    override fun reload() = observer.reload()

    override suspend fun await(): List<P> = observer.await().pages

    override val isFetching: Boolean
        get() = observer.isFetching

    override val refreshError: Throwable?
        get() = observer.refreshError

    override val hasMore: Boolean
        get() {
            val snapshot = observer.shownEntry?.view?.value ?: return false
            return snapshot.hasData && (snapshot.data as Pages<*, *>).next != null
        }

    override val isLoadingMore: Boolean
        get() = observer.shownEntry?.extending?.value ?: false

    override fun loadMore(): Boolean {
        val entry = observer.currentEntry ?: return false
        val current = entry.currentData() ?: return false
        if (current.next == null) return false
        val key = entry.key
        return entry.extend { pages -> def.loadNext(key, pages) }
    }
}
