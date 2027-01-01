package crow.runtime

import crow.signals.onCleanup

/**
 * The saved values of one keyed container's items: what gives each row of a list its own
 * [savedState] and keeps it while the row is scrolled away.
 *
 * `For`, the lazy lists and grids, and the pagers use it. Use it in a container of your own that
 * mounts the same content once per key, or that unmounts items it will show again:
 * ```
 * val saved = savedItems()                       // once, where the container mounts
 * val owner = saved?.item(key) { mount(); currentOwner() }   // each item, under its own keys
 * saved?.keep(key)                               // before disposing an item that may come back
 * saved?.retain { it in keys }                   // when the data changes
 * ```
 *
 * Kept values are saved with the host's state like any other, so a row that was off screen when the
 * process died still finds them. They are dropped when the item leaves the data ([retain]) or the
 * container unmounts, unless the whole screen is being parked to come back later.
 */
public class SavedItems
internal constructor(private val registry: SavedStateRegistry, internal val prefix: String) {
    /** Values of items that aren't mounted, by full key: parked here or restored for this list. */
    internal val kept = HashMap<String, ByteArray>()
    private val keptItems = HashSet<Any?>()

    /**
     * Runs [block] with the saved values it creates scoped to the item [key]. Its context provider
     * is the current owner inside, so a container can hold on to that one owner to dispose the item.
     */
    public inline fun <R> item(key: Any?, block: () -> R): R =
        LocalSavedKeyPrefix(prefixOf(key), block)

    /** The key prefix of the item [key]: stable across processes when the key's text is. */
    @PublishedApi
    internal fun prefixOf(key: Any?): String {
        val text = key.toString()
        // "/" separates levels, so a key containing one can't pass for an item's nested value; the
        // first character keeps "1" and 1 apart.
        val safe =
            if ('/' in text || '%' in text) text.replace("%", "%25").replace("/", "%2F") else text
        return if (key is String) "$prefix/=$safe" else "$prefix/:$safe"
    }

    /**
     * Keeps the item's current values for its next mount. Call it before disposing the item's owner,
     * and only while the item is still part of the container's data.
     */
    public fun keep(key: Any?) {
        if (registry.copyTo(kept, prefixOf(key) + "/", except = this)) keptItems += key
    }

    /** Forgets the values kept for items [exists] is false for: they left the data. */
    public fun retain(exists: (key: Any?) -> Boolean) {
        if (keptItems.isEmpty()) return
        val iterator = keptItems.iterator()
        while (iterator.hasNext()) {
            val key = iterator.next()
            if (exists(key)) continue
            iterator.remove()
            val itemPrefix = prefixOf(key) + "/"
            kept.keys.removeAll { it.startsWith(itemPrefix) }
        }
    }
}

/**
 * The [SavedItems] of a keyed container mounting here, or null where no host saves state. It ends
 * with the calling owner.
 *
 * Containers under the same prefix are told apart by the order they mount in, so two lists on one
 * screen don't share values. Wrap a list in `savedKey(name)` when lists come and go independently
 * and their rows must survive process death.
 */
public fun savedItems(): SavedItems? {
    val registry = LocalSavedState.current ?: return null
    val items = registry.openItems(LocalSavedKeyPrefix.current)
    onCleanup { registry.closeItems(items) }
    return items
}
