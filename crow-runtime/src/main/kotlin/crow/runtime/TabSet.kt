package crow.runtime

import crow.signals.Equality
import crow.signals.Owner
import crow.signals.Signal
import crow.signals.currentOwner
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.untrack

/**
 * One dynamic workspace item inside a [TabSet] (Decompose `ChildItems` synthesis,
 * NAVIGATION-MOTION.md §6.4).
 *
 * @param K Stable unique key identifying the tab/document (e.g. file path, document ID, URL).
 * @param R Route or document descriptor rendered inside the tab.
 * @param id Monotonic identifier used to isolate saved state across close/reopen cycles.
 */
public class TabEntry<K : Any, R : Any>
internal constructor(
    public val key: K,
    public val route: R,
    public val id: Long,
) {
    override fun toString(): String = "TabEntry($id, key=$key, route=$route)"
}

private var nextAnonymousTabSet = 1

/**
 * Reactive state holder for dynamic, user-opened tabs or documents (multi-document tabs, tool
 * panes; NAVIGATION-MOTION.md §6.4).
 *
 * Each open tab keeps its own mounted `Owner`, `StateHolder`s, and saved-state key prefix. Up to
 * [maxAlive] most-recently-used tabs stay mounted dormant in memory for instant switching; older
 * inactive tabs are evicted cleanly and remounted with their saved state when re-activated.
 * Reordering tabs via [move] never remounts any tab's `Owner`.
 *
 * @param K Unique tab key type.
 * @param R Route/content type rendered per tab.
 * @param initial Initial list of `(key, route)` pairs.
 * @param activeKey Initial active tab key (defaults to the first initial entry if present).
 * @param maxAlive Maximum number of tabs kept mounted simultaneously (active tab + LRU dormant
 *   tabs).
 */
public class TabSet<K : Any, R : Any>(
    initial: List<Pair<K, R>> = emptyList(),
    activeKey: K? = initial.firstOrNull()?.first,
    public val maxAlive: Int = 8,
) {
    init {
        require(maxAlive >= 1) { "maxAlive must be >= 1, was $maxAlive" }
    }

    private var nextId = 1L
    private val initialEntries =
        LinkedHashMap<K, TabEntry<K, R>>(initial.size)
            .apply {
                for ((k, r) in initial) {
                    if (k !in this) this[k] = TabEntry(k, r, nextId++)
                }
            }
            .values
            .toList()

    private val listSignal = signal(initialEntries, Equality.Referential)
    private val activeKeySignal =
        signal<K?>(
            activeKey?.takeIf { k -> initialEntries.any { it.key == k } }
                ?: initialEntries.firstOrNull()?.key
        )

    internal var savedPrefix: String = "tabs#${nextAnonymousTabSet++}"
    internal var savedRegistry: SavedStateRegistry? = null

    /** Open tabs in display order. Tracked. */
    public val entries: List<TabEntry<K, R>>
        get() = listSignal.value

    /** Key of the currently active tab, or `null` when empty. Tracked. */
    public val activeKey: K?
        get() = activeKeySignal.value

    /** Currently active [TabEntry], or `null` when empty. Tracked. */
    public val activeEntry: TabEntry<K, R>?
        get() {
            val k = activeKeySignal.value ?: return null
            return listSignal.value.firstOrNull { it.key == k }
        }

    /**
     * Opens a tab for ([key], [route]) or returns the existing tab if [key] is already open. When
     * [activate] is `true`, makes [key] the active tab.
     */
    public fun open(key: K, route: R, activate: Boolean = true): TabEntry<K, R> {
        val current = listSignal.peek()
        val existing = current.firstOrNull { it.key == key }
        if (existing != null) {
            if (activate) activeKeySignal.value = key
            return existing
        }
        val entry = TabEntry(key, route, nextId++)
        listSignal.value = current + entry
        if (activate || activeKeySignal.peek() == null) activeKeySignal.value = key
        return entry
    }

    /** Activates the open tab with [key]. Returns `false` if no tab has [key]. */
    public fun activate(key: K): Boolean {
        if (listSignal.peek().none { it.key == key }) return false
        activeKeySignal.value = key
        return true
    }

    /**
     * Closes the tab with [key], dropping its unclaimed saved state. If [key] was active, activates
     * the nearest remaining tab (preferring the next tab, else previous, else `null`).
     */
    public fun close(key: K): Boolean {
        val current = listSignal.peek()
        val idx = current.indexOfFirst { it.key == key }
        if (idx < 0) return false
        val removed = current[idx]
        val next = current.toMutableList().apply { removeAt(idx) }
        listSignal.value = next
        savedRegistry?.dropUnclaimed(savedPrefixOf(removed) + "/")
        if (activeKeySignal.peek() == key) {
            activeKeySignal.value =
                when {
                    next.isEmpty() -> null
                    idx < next.size -> next[idx].key
                    else -> next.last().key
                }
        }
        return true
    }

    /** Reorders the tab at [fromIndex] to [toIndex] without remounting any mounted tab. */
    public fun move(fromIndex: Int, toIndex: Int) {
        val current = listSignal.peek()
        if (fromIndex !in current.indices || toIndex !in current.indices || fromIndex == toIndex)
            return
        val next = current.toMutableList()
        val moved = next.removeAt(fromIndex)
        next.add(toIndex, moved)
        listSignal.value = next
    }

    /**
     * Replaces the route of the tab with [key] (keeping its position; allocates a fresh entry id if
     * changed).
     */
    public fun update(key: K, route: R): Boolean {
        val current = listSignal.peek()
        val idx = current.indexOfFirst { it.key == key }
        if (idx < 0) return false
        val old = current[idx]
        if (old.route == route) return true
        val next = current.toMutableList()
        next[idx] = TabEntry(key, route, nextId++)
        listSignal.value = next
        savedRegistry?.dropUnclaimed(savedPrefixOf(old) + "/")
        return true
    }

    /** Closes every tab except [keepKey] (no-op if [keepKey] is not open). */
    public fun closeOthers(keepKey: K) {
        val current = listSignal.peek()
        val kept = current.firstOrNull { it.key == keepKey } ?: return
        for (entry in current) {
            if (entry.key != keepKey) savedRegistry?.dropUnclaimed(savedPrefixOf(entry) + "/")
        }
        listSignal.value = listOf(kept)
        activeKeySignal.value = keepKey
    }

    /** Closes all open tabs. */
    public fun closeAll() {
        val current = listSignal.peek()
        if (current.isEmpty()) return
        for (entry in current) savedRegistry?.dropUnclaimed(savedPrefixOf(entry) + "/")
        listSignal.value = emptyList()
        activeKeySignal.value = null
    }

    /** Scopes saved state of mounted tabs under [key] in [registry]. */
    public fun keepSavedValuesUnder(key: String, registry: SavedStateRegistry?) {
        savedPrefix = key
        savedRegistry = registry
    }

    internal fun savedPrefixOf(entry: TabEntry<*, *>): String = "$savedPrefix/tab:${entry.id}"

    /** Encodes open tabs, IDs, and active key for process-death restoration via [restoreState]. */
    public fun saveState(keySaver: Saver<K>, routeSaver: Saver<R>): Any {
        val current = listSignal.peek()
        val active = activeKeySignal.peek()
        return listOf(
            nextId,
            current.map { it.id },
            current.map { keySaver.save(it.key) },
            current.map { routeSaver.save(it.route) },
            active?.let { keySaver.save(it) },
        )
    }

    /**
     * Restores [saveState] output defensively: corrupt or duplicate tab entries are skipped and
     * reported to [onRestoreError] instead of crashing startup. Returns `true` if restored.
     */
    public fun restoreState(
        saved: Any?,
        keySaver: Saver<K>,
        routeSaver: Saver<R>,
        onRestoreError: ((Throwable) -> Unit)? = null,
    ): Boolean {
        val parts = saved as? List<*> ?: return false
        if (parts.size < 5) return false
        val savedNextId = (parts[0] as? Number)?.toLong() ?: return false
        val ids = parts[1] as? List<*> ?: return false
        val keys = parts[2] as? List<*> ?: return false
        val routes = parts[3] as? List<*> ?: return false
        if (ids.size != keys.size || ids.size != routes.size) return false

        val restored = ArrayList<TabEntry<K, R>>(ids.size)
        val seenIds = HashSet<Long>(ids.size)
        val seenKeys = HashSet<K>(ids.size)
        var maxId = 0L
        for (i in ids.indices) {
            val id = (ids[i] as? Number)?.toLong()
            if (id == null || id <= 0L || !seenIds.add(id)) {
                onRestoreError?.invoke(
                    IllegalArgumentException("Invalid or duplicate saved tab id at $i: ${ids[i]}")
                )
                continue
            }
            val key =
                try {
                    keySaver.restore(keys[i])
                } catch (t: Throwable) {
                    onRestoreError?.invoke(t)
                    continue
                }
            if (!seenKeys.add(key)) {
                onRestoreError?.invoke(
                    IllegalArgumentException("Duplicate saved tab key at $i: $key")
                )
                continue
            }
            val route =
                try {
                    routeSaver.restore(routes[i])
                } catch (t: Throwable) {
                    onRestoreError?.invoke(t)
                    continue
                }
            if (id > maxId) maxId = id
            restored += TabEntry(key, route, id)
        }
        val restoredActive =
            parts[4]
                ?.let { raw ->
                    try {
                        keySaver.restore(raw)
                    } catch (t: Throwable) {
                        onRestoreError?.invoke(t)
                        null
                    }
                }
                ?.takeIf { k -> restored.any { it.key == k } } ?: restored.firstOrNull()?.key

        nextId = maxOf(savedNextId, maxId + 1L)
        listSignal.value = restored
        activeKeySignal.value = restoredActive
        return true
    }
}

private class MountedTab(
    val savedPrefix: String,
    val region: UiRegion,
    val owner: Owner,
    val dispose: () -> Unit,
    val visibilitySignal: Signal<RouteVisibility>,
    var lastUsedSeq: Long,
)

/**
 * Pure-JVM runtime engine for dynamic keyed tabs ([TabSet], NAVIGATION-MOTION.md §6.4).
 *
 * Mounts the active tab and keeps up to [TabSet.maxAlive] most-recently-used tabs mounted dormant
 * in memory (evicting the least-recently-used dormant tab when the cap is exceeded). Each mounted
 * tab runs under its own [Owner], [LocalSavedKeyPrefix], and [LocalRouteVisibility].
 */
public fun <K : Any, R : Any> tabSetHost(
    scope: UiScope,
    tabSet: TabSet<K, R>,
    mount: (entry: TabEntry<K, R>, scope: UiScope) -> Unit,
) {
    val parent: Owner? = currentOwner()
    val savedRegistry = LocalSavedState.current
    val container = scope.openRegion()
    val mounted = LinkedHashMap<Long, MountedTab>()
    // Evicted tabs (by id) whose saved values wait in savedRegistry, with their key prefix.
    val parked = HashMap<Long, String>()
    var useSeq = 0L

    fun mountTab(entry: TabEntry<K, R>): MountedTab {
        parked.remove(entry.id)
        val childRegion = container.openChild(before = null)
        val vis = signal(RouteVisibility.Hidden)
        lateinit var mt: MountedTab
        runWithOwner(parent) {
            root { dispose ->
                val owner = currentOwner()!!
                LocalSavedKeyPrefix(tabSet.savedPrefixOf(entry)) {
                    LocalRouteVisibility(vis) {
                        mt =
                            MountedTab(
                                tabSet.savedPrefixOf(entry),
                                childRegion,
                                owner,
                                dispose,
                                vis,
                                ++useSeq,
                            )
                        mount(entry, childRegion.scope)
                    }
                }
            }
        }
        return mt
    }

    renderEffect({ tabSet.entries to tabSet.activeKey }) { (entries, activeKey), _ ->
        untrack {
            val aliveIds = entries.mapTo(HashSet(entries.size)) { it.id }
            // A parked tab that was closed won't claim its values.
            parked.entries.removeAll { (id, prefix) ->
                val gone = id !in aliveIds
                if (gone) savedRegistry?.dropUnclaimed("$prefix/")
                gone
            }
            // Dispose closed or replaced tabs.
            val it = mounted.entries.iterator()
            while (it.hasNext()) {
                val (id, mt) = it.next()
                if (id !in aliveIds) {
                    it.remove()
                    mt.dispose()
                    container.removeChild(mt.region)
                }
            }

            // Ensure active tab is mounted and marked most-recently-used.
            val active = activeKey?.let { k -> entries.firstOrNull { it.key == k } }
            if (active != null) {
                val mt = mounted[active.id] ?: mountTab(active).also { mounted[active.id] = it }
                mt.lastUsedSeq = ++useSeq
            }

            // Enforce maxAlive via LRU eviction of inactive tabs.
            while (mounted.size > tabSet.maxAlive) {
                val victim =
                    mounted.entries
                        .filter { it.key != active?.id }
                        .minByOrNull { it.value.lastUsedSeq } ?: break
                mounted.remove(victim.key)
                // Still open: its saved values wait for it to be activated again.
                if (savedRegistry != null) {
                    savedRegistry.park(victim.value.savedPrefix + "/")
                    parked[victim.key] = victim.value.savedPrefix
                }
                victim.value.dispose()
                container.removeChild(victim.value.region)
            }

            // Update visibility, dormancy, and owner active states.
            for ((id, mt) in mounted) {
                val isActive = id == active?.id
                mt.region.setRevealed(true)
                mt.region.setDormant(!isActive)
                mt.region.setInert(false)
                mt.owner.setActive(isActive)
                mt.visibilitySignal.value =
                    if (isActive) RouteVisibility.Focused else RouteVisibility.Hidden
            }
        }
    }

    onCleanup {
        for (mt in mounted.values) mt.dispose()
        mounted.clear()
    }
}
