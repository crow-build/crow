package crow.store

import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.zip.CRC32

private const val SNAPSHOT_HEADER: String = "crow-store/v1\n"
private const val DEFAULT_COMPACTION_THRESHOLD: Int = 128

/**
 * High-performance, crash-safe file-backed [StoreBackend] for Android and JVM unit tests:
 *
 * - **O(1) incremental WAL writes:** every [writeBatch] appends only changed keys to `<file>.wal`
 *   with a CRC32 checksum, avoiding DataStore's O(N) full-file rewrite on every edit.
 * - **Zero UI-thread disk jank:** when [asyncWrites] is `true` (default), writes coalesce and flush
 *   off the UI thread on a single dedicated daemon writer thread while reactive signals update
 *   synchronously in memory.
 * - **Crash recovery & automatic compaction:** a torn tail record in `.wal` fails CRC32 and is
 *   cleanly discarded on startup without losing any prior committed batch. Once
 *   [compactionThreshold] WAL batches accumulate, the full snapshot is rewritten atomically (`tmp +
 *   fsync + atomic move`) and the WAL is truncated.
 */
public class FileStoreBackend(
    private val file: File,
    private val asyncWrites: Boolean = true,
    private val compactionThreshold: Int = DEFAULT_COMPACTION_THRESHOLD,
) : StoreBackend {
    private val walFile: File = File(file.parentFile ?: File("."), "${file.name}.wal")
    private val lock = Any()
    private val queueLock = Any()

    private var cache: LinkedHashMap<String, String>? = null
    private var walBatchCount: Int = 0
    private var closed: Boolean = false

    private val pendingPuts = LinkedHashMap<String, String>()
    private val pendingRemoves = LinkedHashSet<String>()
    private var drainScheduled: Boolean = false

    private val writer: ExecutorService? =
        if (asyncWrites) {
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "crow-store-${file.name}").apply { isDaemon = true }
            }
        } else {
            null
        }

    init {
        registerOpen(this)
    }

    override fun readAll(): Map<String, String> =
        synchronized(lock) {
            val loaded = loadSnapshotAndWal()
            cache = loaded
            LinkedHashMap(loaded)
        }

    override fun writeBatch(puts: Map<String, String>, removes: Set<String>) {
        if (puts.isEmpty() && removes.isEmpty()) return
        val exec = writer
        if (exec == null) {
            commitBatchSync(puts, removes)
            return
        }
        val shouldSchedule: Boolean
        synchronized(queueLock) {
            if (closed) {
                commitBatchSync(puts, removes)
                return
            }
            for (k in removes) {
                pendingPuts.remove(k)
                pendingRemoves.add(k)
            }
            for ((k, v) in puts) {
                pendingRemoves.remove(k)
                pendingPuts[k] = v
            }
            shouldSchedule = !drainScheduled
            if (shouldSchedule) drainScheduled = true
        }
        if (shouldSchedule) {
            exec.execute(::drainQueuedWrites)
        }
    }

    /** Blocks until all queued background writes are durably committed to disk. */
    override fun flush() {
        val exec = writer ?: return
        val latch = CountDownLatch(1)
        synchronized(queueLock) {
            if (closed) return
        }
        exec.execute {
            drainQueuedWrites()
            latch.countDown()
        }
        latch.await()
    }

    /** Immediately compacts the WAL into an atomic snapshot file and clears the WAL. */
    public fun compactNow() {
        flush()
        synchronized(lock) {
            val map = cache ?: loadSnapshotAndWal().also { cache = it }
            writeSnapshotAtomically(map)
            if (walFile.isFile) walFile.delete()
            walBatchCount = 0
        }
    }

    override fun close() {
        unregisterOpen(this)
        flush()
        synchronized(queueLock) {
            closed = true
        }
        writer?.shutdown()
    }

    private fun drainQueuedWrites() {
        while (true) {
            val puts: LinkedHashMap<String, String>
            val removes: LinkedHashSet<String>
            synchronized(queueLock) {
                if (pendingPuts.isEmpty() && pendingRemoves.isEmpty()) {
                    drainScheduled = false
                    return
                }
                puts = LinkedHashMap(pendingPuts)
                removes = LinkedHashSet(pendingRemoves)
                pendingPuts.clear()
                pendingRemoves.clear()
            }
            commitBatchSync(puts, removes)
        }
    }

    private fun commitBatchSync(puts: Map<String, String>, removes: Set<String>) {
        synchronized(lock) {
            val map = cache ?: loadSnapshotAndWal().also { cache = it }
            for (k in removes) map.remove(k)
            map.putAll(puts)
            if (!file.isFile || walBatchCount + 1 >= compactionThreshold) {
                writeSnapshotAtomically(map)
                if (walFile.isFile) walFile.delete()
                walBatchCount = 0
            } else {
                appendWalRecord(puts, removes)
                walBatchCount++
            }
        }
    }

    private fun loadSnapshotAndWal(): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (file.isFile) {
            val content = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull()
            if (content != null && content.startsWith(SNAPSHOT_HEADER)) {
                var pos = SNAPSHOT_HEADER.length
                while (pos < content.length) {
                    val kColon = content.indexOf(':', pos)
                    if (kColon <= pos) break
                    val kLen = content.substring(pos, kColon).toIntOrNull() ?: break
                    val kStart = kColon + 1
                    val kEnd = kStart + kLen
                    if (kEnd >= content.length) break
                    val key = content.substring(kStart, kEnd)

                    val vColon = content.indexOf(':', kEnd)
                    if (vColon <= kEnd) break
                    val vLen = content.substring(kEnd, vColon).toIntOrNull() ?: break
                    val vStart = vColon + 1
                    val vEnd = vStart + vLen
                    if (vEnd > content.length) break
                    val value = content.substring(vStart, vEnd)
                    out[key] = value
                    pos = vEnd
                    if (pos < content.length && content[pos] == '\n') pos++
                }
            }
        }
        walBatchCount = 0
        if (walFile.isFile) {
            val wal = runCatching { walFile.readText(StandardCharsets.UTF_8) }.getOrNull()
            if (wal != null) {
                replayWal(wal, out)
            }
        }
        return out
    }

    private fun replayWal(wal: String, target: MutableMap<String, String>) {
        var pos = 0
        while (pos < wal.length) {
            if (!wal.startsWith("R|", pos)) break
            val crcStart = pos + 2
            val crcEnd = wal.indexOf('|', crcStart)
            if (crcEnd <= crcStart) break
            val expectedCrc = wal.substring(crcStart, crcEnd).toLongOrNull(16) ?: break

            val lenStart = crcEnd + 1
            val colon = wal.indexOf(':', lenStart)
            if (colon <= lenStart) break
            val bodyLen = wal.substring(lenStart, colon).toIntOrNull() ?: break
            val bodyStart = colon + 1
            val bodyEnd = bodyStart + bodyLen
            if (bodyEnd > wal.length) break // Torn tail record: stop replay safely.
            val body = wal.substring(bodyStart, bodyEnd)
            if (crc32Of(body) != expectedCrc) break // Corrupted tail record: discard safely.

            val fields = runCatching { StoreCodecs.unpackFields(body) }.getOrNull() ?: break
            if (fields.size < 2) break
            val putCount = fields[0].toIntOrNull() ?: break
            val remCount = fields[1].toIntOrNull() ?: break
            if (fields.size != 2 + putCount * 2 + remCount) break
            var fIdx = 2
            repeat(putCount) {
                val k = fields[fIdx++]
                val v = fields[fIdx++]
                target[k] = v
            }
            repeat(remCount) {
                val k = fields[fIdx++]
                target.remove(k)
            }
            walBatchCount++
            pos = bodyEnd
            if (pos < wal.length && wal[pos] == '\n') pos++
        }
    }

    private fun appendWalRecord(puts: Map<String, String>, removes: Set<String>) {
        val parent = walFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val fields = ArrayList<String>(2 + puts.size * 2 + removes.size)
        fields += puts.size.toString()
        fields += removes.size.toString()
        for ((k, v) in puts) {
            fields += k
            fields += v
        }
        for (k in removes) fields += k
        val body = StoreCodecs.packFields(fields)
        val crcHex = crc32Of(body).toString(16)
        val record = "R|$crcHex|${body.length}:$body\n"
        FileOutputStream(walFile, true).use { fos ->
            fos.write(record.toByteArray(StandardCharsets.UTF_8))
            fos.flush()
            fos.channel.force(true)
        }
    }

    private fun writeSnapshotAtomically(map: Map<String, String>) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val payload = buildString {
            append(SNAPSHOT_HEADER)
            for ((k, v) in map) {
                append(k.length).append(':').append(k)
                append(v.length).append(':').append(v)
                append('\n')
            }
        }
        val tmp = File(file.parentFile ?: File("."), "${file.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(payload.toByteArray(StandardCharsets.UTF_8))
            fos.flush()
            fos.channel.force(true)
        }
        try {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: Exception) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun crc32Of(text: String): Long {
        val crc = CRC32()
        crc.update(text.toByteArray(StandardCharsets.UTF_8))
        return crc.value
    }

    public companion object {
        private val registryLock = Any()
        private val openBackends = ArrayList<WeakReference<FileStoreBackend>>()

        private fun registerOpen(backend: FileStoreBackend) {
            synchronized(registryLock) {
                openBackends.removeAll { it.get() == null }
                openBackends.add(WeakReference(backend))
            }
        }

        private fun unregisterOpen(backend: FileStoreBackend) {
            synchronized(registryLock) {
                openBackends.removeAll { ref ->
                    val target = ref.get()
                    target == null || target === backend
                }
            }
        }

        /**
         * Flushes every currently open [FileStoreBackend] synchronously so queued asynchronous
         * writes are durably committed to disk before process exit or a headless checkpoint.
         */
        public fun flushAll() {
            val snapshot =
                synchronized(registryLock) {
                    openBackends.removeAll { it.get() == null }
                    openBackends.mapNotNull { it.get() }
                }
            for (backend in snapshot) {
                backend.flush()
            }
        }
    }
}

/**
 * Opens a crash-safe, WAL + snapshot file-backed [ReactiveStore] at [file].
 *
 * Writes update signals synchronously on the caller thread and commit to disk asynchronously on a
 * single background writer by default ([asyncWrites] = `true`) so UI frames never stall on `fsync`.
 */
public fun openFileStore(
    file: File,
    schemaVersion: Int = 1,
    migrations: List<StoreMigration> = emptyList(),
    asyncWrites: Boolean = true,
): ReactiveStore =
    ReactiveStore(
        backend = FileStoreBackend(file, asyncWrites = asyncWrites),
        schemaVersion = schemaVersion,
        migrations = migrations,
    )
