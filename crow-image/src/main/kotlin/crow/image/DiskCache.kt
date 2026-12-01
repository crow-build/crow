package crow.image

import java.security.MessageDigest

/**
 * Persistent byte-budgeted disk cache for encoded images and HTTP cache metadata (IMAGE-V2.md
 * §3.3).
 *
 * Implementations must be thread-safe: [openSnapshot], [openEditor], [remove], and [clear] are
 * invoked concurrently from background worker threads.
 */
public interface DiskCache : AutoCloseable {
    /** Maximum disk budget in bytes before least-recently-used entries are evicted. */
    public val maxSize: Long

    /** Current approximate disk usage in bytes across all committed entries. */
    public val size: Long

    /** Opens a read-only [Snapshot] for [key], or returns `null` if absent. */
    public fun openSnapshot(key: String): Snapshot?

    /** Opens a transactional [Editor] for writing or updating [key], or `null` if unavailable. */
    public fun openEditor(key: String): Editor?

    /** Removes the entry for [key] (both data and metadata). Returns `true` if an entry existed. */
    public fun remove(key: String): Boolean

    /** Removes all committed entries from the cache. */
    public fun clear()

    override fun close() {}

    /** Read-only view of a committed disk cache entry (encoded image data + optional metadata). */
    public interface Snapshot : AutoCloseable {
        /** Filesystem path of the committed encoded image payload. */
        public val dataPath: String

        /** Filesystem path of the optional committed metadata payload. */
        public val metadataPath: String

        /** Reads the committed encoded image bytes. */
        public fun readData(): ByteArray

        /** Reads the committed metadata bytes, or `null` if no metadata was stored. */
        public fun readMetadata(): ByteArray?

        /** Closes this snapshot and opens an [Editor] for the same cache key. */
        public fun closeAndOpenEditor(): Editor?

        override fun close() {}
    }

    /**
     * Atomic write transaction for a single cache key.
     *
     * Changes are buffered until [commit] or [commitAndOpenSnapshot] is called; calling [abort]
     * discards any staged data without disturbing an existing committed entry.
     */
    public interface Editor {
        /** Target filesystem path of the encoded image payload once committed. */
        public val dataPath: String

        /** Target filesystem path of the metadata payload once committed. */
        public val metadataPath: String

        /** Stages encoded image [bytes] to be atomically committed on [commit]. */
        public fun writeData(bytes: ByteArray)

        /** Stages optional metadata [bytes] (for example HTTP cache headers) to be committed. */
        public fun writeMetadata(bytes: ByteArray)

        /**
         * Atomically commits staged writes to disk and enforces [maxSize]. Returns `true` on
         * success.
         */
        public fun commit(): Boolean

        /**
         * Atomically commits staged writes and immediately returns a [Snapshot], or `null` on
         * failure.
         */
        public fun commitAndOpenSnapshot(): Snapshot?

        /** Aborts this edit transaction and discards staged writes. */
        public fun abort()
    }
}

/**
 * Crash-safe, pure-JVM LRU [DiskCache] backed by files inside [directory] (IMAGE-V2.md §3.3).
 *
 * - Keys are hashed with SHA-256 into deterministic 64-character lowercase hex filenames
 *   (`<hash>.d` for data, `<hash>.m` for metadata).
 * - Every write goes through an atomic temp-file + flush/fsync + rename (`FileChannel.force(true)`
 *     + `Files.move(..., ATOMIC_MOVE)`), so a process crash or cancelled download never leaves a
 *       truncated image on disk.
 * - LRU ordering is persisted in an atomic `index.v1` file inside [directory] so eviction order
 *   survives process restarts. Leftover `*.tmp` files from interrupted writes are swept on startup.
 *
 * @param directory Absolute or relative path to the cache directory (created lazily if absent).
 * @param maxSize Maximum total byte budget across committed data and metadata files.
 */
public class FileDiskCache(
    public val directory: String,
    override val maxSize: Long,
) : DiskCache {
    init {
        require(maxSize >= 0L) { "FileDiskCache maxSize must be non-negative, got $maxSize" }
    }

    private val lock = PlatformLock()
    private val indexPath: String = platformPathJoin(directory, INDEX_FILE)

    // Insertion-ordered map maintained in LRU order (oldest first, most recently used last).
    private val entries = LinkedHashMap<String, Entry>()
    private var totalBytes: Long = 0L
    private var initialized: Boolean = false
    private var closed: Boolean = false

    // The index only records LRU order (startup rediscovers files it doesn't list), so it is saved
    // every INDEX_SAVE_EVERY changes and on close/clear, not on every hit: a hit must not rewrite
    // and fsync the whole index under the lock.
    private var unsavedIndexChanges: Int = 0

    private data class Entry(
        val hash: String,
        var dataBytes: Long,
        var metaBytes: Long,
    ) {
        val total: Long
            get() = dataBytes + metaBytes
    }

    override val size: Long
        get() = lock.withLock {
            ensureInitializedLocked()
            totalBytes
        }

    override fun openSnapshot(key: String): DiskCache.Snapshot? = lock.withLock {
        if (closed) return@withLock null
        ensureInitializedLocked()
        val hash = sha256Hex(key)
        val entry = entries.remove(hash) ?: return@withLock null
        val dPath = dataFilePath(hash)
        if (!platformFileExists(dPath)) {
            totalBytes = (totalBytes - entry.total).coerceAtLeast(0L)
            indexChangedLocked()
            return@withLock null
        }
        // Touch entry to move it to the MRU tail.
        entries[hash] = entry
        indexChangedLocked()
        FileSnapshot(key = key, dataPath = dPath, metadataPath = metaFilePath(hash))
    }

    override fun openEditor(key: String): DiskCache.Editor? = lock.withLock {
        if (closed) return@withLock null
        ensureInitializedLocked()
        val hash = sha256Hex(key)
        FileEditor(
            key = key,
            hash = hash,
            dataPath = dataFilePath(hash),
            metadataPath = metaFilePath(hash),
        )
    }

    override fun remove(key: String): Boolean = lock.withLock {
        ensureInitializedLocked()
        val hash = sha256Hex(key)
        val removed = entries.remove(hash)
        val dDeleted = platformDeleteFile(dataFilePath(hash))
        val mDeleted = platformDeleteFile(metaFilePath(hash))
        if (removed != null) {
            totalBytes = (totalBytes - removed.total).coerceAtLeast(0L)
            indexChangedLocked()
            true
        } else {
            dDeleted || mDeleted
        }
    }

    override fun clear(): Unit = lock.withLock {
        ensureInitializedLocked()
        for (hash in entries.keys.toList()) {
            platformDeleteFile(dataFilePath(hash))
            platformDeleteFile(metaFilePath(hash))
        }
        entries.clear()
        totalBytes = 0L
        // Also sweep any stray files in the cache directory.
        for (name in platformListFiles(directory)) {
            if (name.endsWith(DATA_EXT) || name.endsWith(META_EXT) || name.endsWith(TMP_EXT)) {
                platformDeleteFile(platformPathJoin(directory, name))
            }
        }
        persistIndexLocked()
    }

    override fun close(): Unit = lock.withLock {
        if (closed) return@withLock
        if (initialized && unsavedIndexChanges > 0) persistIndexLocked()
        closed = true
    }

    private fun dataFilePath(hash: String): String = platformPathJoin(directory, "$hash$DATA_EXT")

    private fun metaFilePath(hash: String): String = platformPathJoin(directory, "$hash$META_EXT")

    private fun ensureInitializedLocked() {
        if (initialized) return
        initialized = true
        entries.clear()
        totalBytes = 0L
        val existingFiles = platformListFiles(directory)
        if (existingFiles.isEmpty()) return

        // 1. Sweep orphaned temp files left behind by interrupted writes.
        val diskDataHashes = LinkedHashSet<String>()
        for (name in existingFiles) {
            when {
                name.endsWith(TMP_EXT) -> platformDeleteFile(platformPathJoin(directory, name))
                name.endsWith(DATA_EXT) -> diskDataHashes.add(name.removeSuffix(DATA_EXT))
            }
        }

        // 2. Restore persisted LRU order from index.v1 for entries still on disk.
        val rawIndex = platformReadFile(indexPath)?.decodeToString()
        if (rawIndex != null && rawIndex.startsWith(INDEX_HEADER)) {
            val lines = rawIndex.split('\n')
            for (i in 1 until lines.size) {
                val hash = lines[i].trim()
                if (hash.isEmpty() || hash !in diskDataHashes || hash in entries) continue
                addDiscoveredEntryLocked(hash)
                diskDataHashes.remove(hash)
            }
        }

        // 3. Pick up any valid data files not yet listed in index.v1 (sorted deterministically).
        for (hash in diskDataHashes.sorted()) {
            addDiscoveredEntryLocked(hash)
        }

        // 4. Delete orphaned metadata files whose data file is missing.
        for (name in existingFiles) {
            if (name.endsWith(META_EXT)) {
                val hash = name.removeSuffix(META_EXT)
                if (hash !in entries) {
                    platformDeleteFile(platformPathJoin(directory, name))
                }
            }
        }

        trimToSizeLocked()
        persistIndexLocked()
    }

    private fun addDiscoveredEntryLocked(hash: String) {
        val dSize = platformFileSize(dataFilePath(hash))
        if (dSize < 0L) return
        val mPath = metaFilePath(hash)
        val mSize = if (platformFileExists(mPath)) platformFileSize(mPath).coerceAtLeast(0L) else 0L
        val entry = Entry(hash, dSize, mSize)
        entries[hash] = entry
        totalBytes += entry.total
    }

    private fun commitLocked(hash: String, dataBytes: ByteArray?, metaBytes: ByteArray?): Boolean {
        if (closed) return false
        ensureInitializedLocked()
        if (!platformEnsureDir(directory)) return false

        val dPath = dataFilePath(hash)
        val mPath = metaFilePath(hash)

        // Write metadata first (if provided), then data atomically.
        if (metaBytes != null) {
            if (!platformWriteFileAtomic(mPath, metaBytes)) return false
        }
        if (dataBytes != null) {
            if (!platformWriteFileAtomic(dPath, dataBytes)) return false
        } else if (!platformFileExists(dPath)) {
            // Cannot commit metadata-only update for a non-existent data entry.
            return false
        }

        val finalDataSize = dataBytes?.size?.toLong() ?: platformFileSize(dPath).coerceAtLeast(0L)
        val finalMetaSize =
            metaBytes?.size?.toLong()
                ?: if (platformFileExists(mPath)) platformFileSize(mPath).coerceAtLeast(0L) else 0L

        val old = entries.remove(hash)
        if (old != null) {
            totalBytes = (totalBytes - old.total).coerceAtLeast(0L)
        }

        val newEntry = Entry(hash, finalDataSize, finalMetaSize)
        if (newEntry.total > maxSize) {
            // Single entry exceeds the entire disk budget: delete it rather than wiping the whole
            // cache.
            platformDeleteFile(dPath)
            platformDeleteFile(mPath)
            if (old != null) indexChangedLocked()
            return false
        }

        entries[hash] = newEntry
        totalBytes += newEntry.total
        trimToSizeLocked()
        indexChangedLocked()
        return true
    }

    private fun trimToSizeLocked() {
        val iter = entries.entries.iterator()
        while (totalBytes > maxSize && iter.hasNext()) {
            val (hash, entry) = iter.next()
            iter.remove()
            totalBytes = (totalBytes - entry.total).coerceAtLeast(0L)
            platformDeleteFile(dataFilePath(hash))
            platformDeleteFile(metaFilePath(hash))
        }
    }

    private fun indexChangedLocked() {
        if (++unsavedIndexChanges >= INDEX_SAVE_EVERY) persistIndexLocked()
    }

    private fun persistIndexLocked() {
        unsavedIndexChanges = 0
        if (!platformEnsureDir(directory)) return
        val content = buildString {
            append(INDEX_HEADER)
            for (hash in entries.keys) {
                append(hash)
                append('\n')
            }
        }
        platformWriteFileAtomic(indexPath, content.encodeToByteArray())
    }

    private inner class FileSnapshot(
        private val key: String,
        override val dataPath: String,
        override val metadataPath: String,
    ) : DiskCache.Snapshot {
        override fun readData(): ByteArray =
            platformReadFile(dataPath)
                ?: throw IllegalStateException("DiskCache entry missing at '$dataPath'")

        override fun readMetadata(): ByteArray? = platformReadFile(metadataPath)

        override fun closeAndOpenEditor(): DiskCache.Editor? {
            close()
            return openEditor(key)
        }
    }

    private inner class FileEditor(
        private val key: String,
        private val hash: String,
        override val dataPath: String,
        override val metadataPath: String,
    ) : DiskCache.Editor {
        private var stagedData: ByteArray? = null
        private var stagedMeta: ByteArray? = null
        private var finished: Boolean = false

        override fun writeData(bytes: ByteArray) {
            check(!finished) { "Editor already committed or aborted" }
            stagedData = bytes
        }

        override fun writeMetadata(bytes: ByteArray) {
            check(!finished) { "Editor already committed or aborted" }
            stagedMeta = bytes
        }

        override fun commit(): Boolean {
            if (finished) return false
            finished = true
            val d = stagedData
            val m = stagedMeta
            stagedData = null
            stagedMeta = null
            return lock.withLock { commitLocked(hash, d, m) }
        }

        override fun commitAndOpenSnapshot(): DiskCache.Snapshot? {
            if (!commit()) return null
            return openSnapshot(key)
        }

        override fun abort() {
            finished = true
            stagedData = null
            stagedMeta = null
        }
    }

    private companion object {
        const val INDEX_FILE = "index.v1"
        const val INDEX_HEADER = "crow-image-cache/v1\n"
        const val DATA_EXT = ".d"
        const val META_EXT = ".m"
        const val TMP_EXT = ".tmp"
        const val INDEX_SAVE_EVERY = 32
    }
}

/**
 * Lowercase hex SHA-256 of [input] (UTF-8): the cache's file names, stable across runs and devices.
 */
internal fun sha256Hex(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.encodeToByteArray())
    val out = CharArray(digest.size * 2)
    for (i in digest.indices) {
        val b = digest[i].toInt() and 0xFF
        out[i * 2] = HEX_CHARS[b ushr 4]
        out[i * 2 + 1] = HEX_CHARS[b and 0xF]
    }
    return out.concatToString()
}

private val HEX_CHARS = "0123456789abcdef".toCharArray()
