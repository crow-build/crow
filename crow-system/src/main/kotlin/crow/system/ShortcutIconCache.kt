package crow.system

import android.graphics.drawable.Icon
import java.io.File
import java.security.MessageDigest

/**
 * Value-based cache key for rasterized shortcut [Icon] instances (`SHORTCUTS.md` §2.3).
 *
 * Raw `AdaptiveImage` byte arrays are hashed with SHA-256 so the LRU cache never pins large source
 * buffers in memory after downsampling, and `AdaptiveFile` keys include file size and modification
 * time so updated on-disk avatars invalidate automatically.
 */
internal sealed interface ShortcutIconCacheKey {
    data class Monogram(
        val label: String,
        val backgroundColor: Int,
        val textColor: Int,
        val sizePx: Int,
    ) : ShortcutIconCacheKey

    /** Holds the symbol itself: `VectorSymbol` compares by identity, like `crow-symbols` constants. */
    data class Symbol(val icon: ShortcutIcon.Symbol, val sizePx: Int) : ShortcutIconCacheKey

    data class AdaptiveImageHash(
        val sha256: ByteArray,
        val byteLength: Int,
        val sizePx: Int,
    ) : ShortcutIconCacheKey {
        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is AdaptiveImageHash &&
                    byteLength == other.byteLength &&
                    sizePx == other.sizePx &&
                    sha256.contentEquals(other.sha256))

        override fun hashCode(): Int {
            var h = sha256.contentHashCode()
            h = 31 * h + byteLength
            h = 31 * h + sizePx
            return h
        }
    }

    data class AdaptiveFileStamp(
        val path: String,
        val fileLength: Long,
        val lastModified: Long,
        val sizePx: Int,
    ) : ShortcutIconCacheKey

    companion object {
        /**
         * Derives a cache key for [icon] at [sizePx], or `null` for [ShortcutIcon.Resource] (which
         * requires no bitmap rasterization). Must be called off the UI thread for image/file icons.
         */
        fun from(icon: ShortcutIcon, sizePx: Int): ShortcutIconCacheKey? =
            when (icon) {
                is ShortcutIcon.Resource -> null
                is ShortcutIcon.Symbol -> Symbol(icon, sizePx)
                is ShortcutIcon.Monogram ->
                    Monogram(
                        label = AndroidShortcuts.formatMonogramText(icon.text),
                        backgroundColor = icon.backgroundColor,
                        textColor = icon.textColor,
                        sizePx = sizePx,
                    )
                is ShortcutIcon.AdaptiveImage ->
                    AdaptiveImageHash(
                        sha256 = sha256(icon.bytes),
                        byteLength = icon.bytes.size,
                        sizePx = sizePx,
                    )
                is ShortcutIcon.AdaptiveFile -> {
                    val file = File(icon.path)
                    val exists = file.isFile
                    AdaptiveFileStamp(
                        path = icon.path,
                        fileLength = if (exists) file.length() else -1L,
                        lastModified = if (exists) file.lastModified() else -1L,
                        sizePx = sizePx,
                    )
                }
            }

        private fun sha256(bytes: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}

/**
 * Thread-safe bounded access-order LRU cache of rasterized adaptive shortcut [Icon]s.
 *
 * Bitmaps owned by cached [Icon]s are intentionally never manually recycled because `ShortcutInfo`
 * instances may still parcel them over Binder IPC and Android API 26+ reclaims native bitmap memory
 * automatically once unreferenced.
 */
internal class ShortcutIconCache(internal val maxEntries: Int) {
    init {
        require(maxEntries >= 0) { "ShortcutIconCache maxEntries must be non-negative: $maxEntries" }
    }

    private val lock = Any()
    private val map =
        object : LinkedHashMap<ShortcutIconCacheKey, Icon>(maxEntries + 1, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<ShortcutIconCacheKey, Icon>?
            ): Boolean = size > maxEntries
        }
    private var hits: Long = 0L
    private var misses: Long = 0L

    internal val size: Int
        get() = synchronized(lock) { map.size }

    internal val hitCount: Long
        get() = synchronized(lock) { hits }

    internal val missCount: Long
        get() = synchronized(lock) { misses }

    internal fun get(key: ShortcutIconCacheKey): Icon? =
        synchronized(lock) {
            val existing = map[key]
            if (existing != null) hits++
            existing
        }

    /**
     * Returns the cached [Icon] for [key], or runs [create] outside the lock on a miss and caches
     * non-null results when [maxEntries] > 0.
     */
    internal fun getOrPut(key: ShortcutIconCacheKey, create: () -> Icon?): Icon? {
        synchronized(lock) {
            map[key]?.let { existing ->
                hits++
                return existing
            }
            misses++
        }
        val created = create() ?: return null
        if (maxEntries == 0) return created
        synchronized(lock) {
            val raced = map[key]
            if (raced != null) return raced
            map[key] = created
            return created
        }
    }

    /** Evicts least-recently-used entries until at most [maxRemaining] entries remain. */
    internal fun trimTo(maxRemaining: Int) {
        val target = maxRemaining.coerceAtLeast(0)
        synchronized(lock) {
            if (target == 0) {
                map.clear()
                return
            }
            val iter = map.entries.iterator()
            while (map.size > target && iter.hasNext()) {
                val _ = iter.next()
                iter.remove()
            }
        }
    }

    /** Clears all cached entries. */
    internal fun clear() {
        synchronized(lock) { map.clear() }
    }
}
