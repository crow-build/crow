package crow.system

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Persisted `name → (jobId, generation)` mapping stored atomically in `context.noBackupFilesDir`.
 *
 * Job IDs start at [BASE_JOB_ID] (`0x4352_0000`) to stay clear of application or third-party job
 * IDs. Re-enqueueing the same job name reuses its stable integer job ID while advancing its
 * monotonic [WorkIdEntry.generation] so a superseded run that is still finishing can never
 * overwrite the replacement's status or ask `JobScheduler` to reschedule it.
 */
internal class WorkIdStore internal constructor(internal val file: File) {
    internal constructor(context: Context) : this(defaultWorkIdsFile(context))

    internal data class WorkIdEntry(
        val jobId: Int,
        val generation: Long,
    )

    private val lock = Any()
    private var loaded: Boolean = false
    private var nextId: Int = BASE_JOB_ID
    private var nextGeneration: Long = 1L
    private val entries = LinkedHashMap<String, WorkIdEntry>()

    /** Returns a snapshot of all persisted `name → (jobId, generation)` mappings. */
    internal fun snapshot(): Map<String, WorkIdEntry> =
        synchronized(lock) {
            ensureLoadedLocked()
            LinkedHashMap(entries)
        }

    /** Returns the persisted entry for [name], or `null` if [name] has never been assigned. */
    internal fun get(name: String): WorkIdEntry? =
        synchronized(lock) {
            ensureLoadedLocked()
            entries[name]
        }

    /**
     * Reuses the existing job ID for [name] (or allocates a new one from [nextId]) and advances its
     * monotonic generation number, persisting atomically to [file].
     */
    internal fun allocateOrAdvance(name: String): WorkIdEntry =
        synchronized(lock) {
            ensureLoadedLocked()
            val existing = entries[name]
            val jobId = existing?.jobId ?: nextId++
            val generation = nextGeneration++
            val updated = WorkIdEntry(jobId = jobId, generation = generation)
            entries[name] = updated
            persistLocked()
            updated
        }

    /**
     * Advances the generation number for [name] (for example, on `cancel`) so any in-flight run
     * carrying an earlier generation is immediately recognized as stale. Returns the existing
     * [WorkIdEntry] (with the previous `jobId` and new `generation`), or `null` if [name] is
     * unknown.
     */
    internal fun advanceGenerationIfPresent(name: String): WorkIdEntry? =
        synchronized(lock) {
            ensureLoadedLocked()
            val existing = entries[name] ?: return null
            val updated = existing.copy(generation = nextGeneration++)
            entries[name] = updated
            persistLocked()
            updated
        }

    /**
     * Records a job discovered in `JobScheduler.allPendingJobs` that was missing from disk (for
     * example, if the id file was cleared out-of-band) so [nextId] and [nextGeneration] stay ahead
     * of already-scheduled jobs.
     */
    internal fun recoverFromPending(name: String, jobId: Int, generation: Long) {
        synchronized(lock) {
            ensureLoadedLocked()
            val existing = entries[name]
            if (existing != null && existing.generation >= generation) return
            entries[name] = WorkIdEntry(jobId = jobId, generation = generation)
            if (jobId >= nextId) {
                nextId = jobId + 1
            }
            if (generation >= nextGeneration) {
                nextGeneration = generation + 1L
            }
            persistLocked()
        }
    }

    /** Returns `true` if [generation] matches the latest persisted generation for [name]. */
    internal fun isCurrentGeneration(name: String, generation: Long): Boolean =
        synchronized(lock) {
            ensureLoadedLocked()
            val existing = entries[name]
            existing != null && existing.generation == generation
        }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        val bytes =
            try {
                file.readBytes()
            } catch (e: IOException) {
                SystemLog.warn(TAG, "Failed to read work id store ${file.name}; starting fresh", e)
                return
            }
        val parsed = parse(bytes)
        if (parsed == null) {
            SystemLog.warn(TAG, "Corrupt work id store ${file.name}; resetting counter")
            persistIgnoringFailureLocked()
            return
        }
        nextId = parsed.nextId
        nextGeneration = parsed.nextGeneration
        entries.clear()
        entries.putAll(parsed.entries)
    }

    private fun persistLocked() {
        val bytes = encode(nextId, nextGeneration, entries)
        try {
            writeFileAtomically(file, bytes)
        } catch (e: IOException) {
            SystemLog.error(TAG, "Failed to persist work id store ${file.name}", e)
        }
    }

    private fun persistIgnoringFailureLocked() {
        runCatching { writeFileAtomically(file, encode(nextId, nextGeneration, entries)) }
    }

    private data class ParsedStore(
        val nextId: Int,
        val nextGeneration: Long,
        val entries: Map<String, WorkIdEntry>,
    )

    internal companion object {
        /** Starting integer job ID (`"CR\0\0"`), chosen to stay clear of other code's IDs. */
        internal const val BASE_JOB_ID: Int = 0x4352_0000
        internal const val MAGIC: Int = 0x4352574B // "CRWK"
        internal const val FORMAT_VERSION: Short = 1
        private const val MAX_ENTRIES: Int = 16_384
        private const val TAG = "CrowSystem"

        internal fun defaultWorkIdsFile(context: Context): File =
            File(File(context.noBackupFilesDir, "crow-system"), "work-ids.bin")

        internal fun encode(
            nextId: Int,
            nextGeneration: Long,
            entries: Map<String, WorkIdEntry>,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { d ->
                d.writeInt(MAGIC)
                d.writeShort(FORMAT_VERSION.toInt())
                d.writeInt(nextId)
                d.writeLong(nextGeneration)
                d.writeInt(entries.size)
                for ((name, entry) in entries) {
                    val nameBytes = name.encodeToByteArray()
                    d.writeInt(nameBytes.size)
                    d.write(nameBytes)
                    d.writeInt(entry.jobId)
                    d.writeLong(entry.generation)
                }
            }
            return out.toByteArray()
        }

        private fun parse(bytes: ByteArray): ParsedStore? {
            return try {
                val bais = ByteArrayInputStream(bytes)
                val d = DataInputStream(bais)
                if (d.readInt() != MAGIC) return null
                if (d.readShort() != FORMAT_VERSION) return null
                val nextId = d.readInt()
                if (nextId < BASE_JOB_ID) return null
                val nextGen = d.readLong()
                if (nextGen < 1L) return null
                val count = d.readInt()
                if (count < 0 || count > MAX_ENTRIES) return null
                val map = LinkedHashMap<String, WorkIdEntry>(count)
                repeat(count) {
                    val nameLen = d.readInt()
                    if (nameLen <= 0 || nameLen > bais.available()) return null
                    val nameBytes = ByteArray(nameLen)
                    d.readFully(nameBytes)
                    val name = nameBytes.decodeToString()
                    if (name.isBlank()) return null
                    val jobId = d.readInt()
                    val generation = d.readLong()
                    if (jobId < BASE_JOB_ID || generation < 1L) return null
                    map[name] = WorkIdEntry(jobId = jobId, generation = generation)
                }
                if (bais.available() != 0) return null
                ParsedStore(nextId = nextId, nextGeneration = nextGen, entries = map)
            } catch (_: EOFException) {
                null
            } catch (_: IOException) {
                null
            }
        }

        private fun writeFileAtomically(file: File, bytes: ByteArray) {
            val parent = file.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("Could not create crow-system directory: $parent")
            }
            val tmp = File(parent ?: File("."), "${file.name}.tmp")
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(bytes)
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
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
        }
    }
}
