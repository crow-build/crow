package crow.query

import crow.signals.Context
import crow.signals.ContextNotFoundException
import crow.signals.Crow
import crow.signals.contextOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * The cache behind every query: entries shared by key, deduplicated fetches, staleness, garbage
 * collection and memory bounds.
 *
 * Provide one per app (or per signed-in session) with [LocalQueryClient]. Queries themselves are
 * stateless descriptors, so signing out is `clear()`, and each test gets a fresh client: nothing
 * leaks between users or tests through a global cache.
 *
 * Feed it the host's lifecycle: [onForeground] when the app returns to the foreground,
 * [onReconnect] when the network comes back, [trim] on memory pressure. Everything runs on the
 * graph thread.
 *
 * @param maxEntries the most entries kept; beyond it, the least recently used entries nobody
 *   observes are dropped first. Observed entries are never dropped.
 * @param clock time for staleness, garbage collection and retries. Tests pass a [QueryClock] they
 *   advance by hand.
 */
public class QueryClient(
    public val maxEntries: Int = 256,
    internal val clock: QueryClock = QueryClock.Monotonic,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive, was $maxEntries" }
    }

    /**
     * Fetches run here: on the graph thread, independent of any screen (a fetch outlives the screen
     * that started it).
     */
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Crow)

    private val entries = HashMap<EntryKey, Entry<*, *>>()
    private var useCounter = 0L

    /**
     * The current number of cached entries (observed and unobserved). Untracked; call on the graph
     * thread.
     */
    public val size: Int
        get() = entries.size

    @Suppress("UNCHECKED_CAST") // An entry is stored under its own query, which fixes K and T.
    internal fun <K, T> entry(query: QueryDef<K, T>, key: K): Entry<K, T> {
        val id = EntryKey(query, key)
        val existing = entries[id] as Entry<K, T>?
        if (existing != null) {
            existing.lastUsed = ++useCounter
            return existing
        }
        val created = Entry(this, query, key)
        created.lastUsed = ++useCounter
        entries[id] = created
        if (entries.size > maxEntries) evictLeastRecentlyUsed(keep = created)
        return created
    }

    @Suppress("UNCHECKED_CAST") // As above.
    internal fun <K, T> existing(query: QueryDef<K, T>, key: K): Entry<K, T>? =
        entries[EntryKey(query, key)] as Entry<K, T>?

    @Suppress("UNCHECKED_CAST") // As above.
    internal fun <K, T> entriesOf(query: QueryDef<K, T>): List<Entry<K, T>> =
        entries.values.filter { it.query === query } as List<Entry<K, T>>

    internal fun remove(entry: Entry<*, *>) {
        if (entries[EntryKey(entry.query, entry.key)] === entry) {
            entries.remove(EntryKey(entry.query, entry.key))
            entry.discard()
        }
    }

    private fun evictLeastRecentlyUsed(keep: Entry<*, *>) {
        val candidates =
            entries.values.filter { it !== keep && it.isEvictable }.sortedBy { it.lastUsed }
        for (candidate in candidates) {
            if (entries.size <= maxEntries) return
            remove(candidate)
        }
    }

    /** The app is in the foreground again: revalidate stale data that an active screen shows. */
    public fun onForeground() {
        for (entry in entries.values.toList()) if (entry.query.policy.revalidateOnForeground)
            entry.revalidateIfShown()
    }

    /** The network is back: revalidate stale data that an active screen shows. */
    public fun onReconnect() {
        for (entry in entries.values.toList()) if (entry.query.policy.revalidateOnReconnect)
            entry.revalidateIfShown()
    }

    /**
     * Memory is short: drop every entry nobody observes. What's on screen stays; returning to a
     * dropped screen loads again.
     */
    public fun trim() {
        for (entry in entries.values.toList()) if (entry.isEvictable) remove(entry)
    }

    /**
     * Drops everything, for signing out: unobserved entries go, observed ones forget their data and
     * load again (so the next user never sees the previous user's data from this cache).
     */
    public fun clear() {
        for (entry in entries.values.toList()) {
            if (entry.isEvictable) remove(entry) else entry.reset()
        }
    }

    /** Cancels every fetch and drops every entry; the client can't be used afterwards. */
    public fun close() {
        for (entry in entries.values.toList()) remove(entry)
        scope.cancel()
    }
}

/** Identifies an entry: the query (by identity) and its key (by equality). */
internal data class EntryKey(val query: QueryDef<*, *>, val key: Any?)

/**
 * The [QueryClient] that queries in this subtree use. It has no default: an app provides one at its
 * root, `LocalQueryClient(QueryClient()) { App() }`, and tests provide their own.
 */
public val LocalQueryClient: Context<QueryClient> = contextOf()

/**
 * The client provided by [LocalQueryClient], with an error that says what to do when there is none.
 *
 * Works during mount and inside core owner-restoring handlers (such as `Modifier.clickable`,
 * `Modifier.drawBehind`, and `onBack`). For coroutines or unowned callbacks, read
 * `val client = LocalQueryClient.current` during mount and pass `client = client`.
 */
public fun currentQueryClient(): QueryClient =
    try {
        LocalQueryClient.current
    } catch (e: ContextNotFoundException) {
        throw ContextNotFoundException(
            "No QueryClient here. Provide one at the app root with LocalQueryClient(QueryClient()) { … }. " +
                "Code that runs without a UI owner (a coroutine or an unowned callback) has no context: read " +
                "`val client = LocalQueryClient.current` in the component and pass `client = client`."
        )
    }
