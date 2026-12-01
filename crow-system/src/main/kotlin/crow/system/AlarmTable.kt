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

/** One persisted pending alarm row in `noBackupFilesDir/crow-system/alarms.bin`. */
internal data class PersistedAlarm(
    val name: String,
    val handler: String,
    val payload: String,
    val atMillis: Long,
    val generation: Long,
    val exact: Boolean,
    val missed: Boolean,
    val scheduledTriggerAtMillis: Long,
)

/** Snapshot loaded from or written to [AlarmTableStore]. */
internal data class AlarmTableSnapshot(
    val nextGeneration: Long,
    val entries: Map<String, PersistedAlarm>,
)

/**
 * Crash-safe binary persistence for the pending alarm table in `context.noBackupFilesDir`
 * (`SYSTEM.md` §3).
 *
 * Wire format (big-endian):
 * - `magic`: 4 bytes (`"CRWA"`, `0x43525741`)
 * - `version`: 2 bytes (`Short`, currently `1`)
 * - `nextGeneration`: 8 bytes (`Long`)
 * - `count`: 4 bytes (`Int`, `0..MAX_ENTRIES`)
 * - Repeated `count` times:
 *     - `nameLen`: 4 bytes, `nameUtf8`
 *     - `handlerLen`: 4 bytes, `handlerUtf8`
 *     - `payloadLen`: 4 bytes, `payloadUtf8`
 *     - `atMillis`: 8 bytes (`Long`)
 *     - `generation`: 8 bytes (`Long`)
 *     - `flags`: 1 byte (bit 0 = `exact`, bit 1 = `missed`)
 *     - `scheduledTriggerAtMillis`: 8 bytes (`Long`)
 *
 * Writes go to a sibling `.tmp` file, `fsync` the channel, and atomically move into place so a
 * power loss or crash mid-write never leaves a half-written table. Corrupt or unknown-format files
 * are logged and recovered to an empty table rather than causing a crash loop.
 */
internal class AlarmTableStore internal constructor(internal val file: File) {
    internal constructor(context: Context) : this(defaultAlarmsFile(context))

    internal fun load(): AlarmTableSnapshot {
        if (!file.isFile) {
            return AlarmTableSnapshot(nextGeneration = 1L, entries = emptyMap())
        }
        val raw =
            try {
                file.readBytes()
            } catch (e: IOException) {
                SystemLog.warn(TAG, "Failed to read persisted alarm table; starting empty.", e)
                return AlarmTableSnapshot(nextGeneration = 1L, entries = emptyMap())
            }
        val parsed = decode(raw)
        if (parsed == null) {
            SystemLog.warn(
                TAG,
                "Persisted alarm table was corrupt or incompatible; resetting to empty.",
            )
            runCatching { save(AlarmTableSnapshot(nextGeneration = 1L, entries = emptyMap())) }
            return AlarmTableSnapshot(nextGeneration = 1L, entries = emptyMap())
        }
        return parsed
    }

    internal fun save(snapshot: AlarmTableSnapshot) {
        val bytes = encode(snapshot)
        writeFileAtomically(bytes)
    }

    private fun writeFileAtomically(bytes: ByteArray) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Could not create crow-system alarm table directory: $parent")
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

    internal companion object {
        private const val TAG = "CrowSystem"
        internal const val MAGIC: Int = 0x43525741 // "CRWA"
        internal const val FORMAT_VERSION: Short = 1
        private const val MAX_ENTRIES: Int = 4096
        private const val FLAG_EXACT: Int = 1 shl 0
        private const val FLAG_MISSED: Int = 1 shl 1

        internal fun defaultAlarmsFile(context: Context): File =
            File(File(context.noBackupFilesDir, "crow-system"), "alarms.bin")

        internal fun encode(snapshot: AlarmTableSnapshot): ByteArray {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { d ->
                d.writeInt(MAGIC)
                d.writeShort(FORMAT_VERSION.toInt())
                d.writeLong(snapshot.nextGeneration)
                d.writeInt(snapshot.entries.size)
                for (entry in snapshot.entries.values) {
                    writeString(d, entry.name)
                    writeString(d, entry.handler)
                    writeString(d, entry.payload)
                    d.writeLong(entry.atMillis)
                    d.writeLong(entry.generation)
                    var flags = 0
                    if (entry.exact) flags = flags or FLAG_EXACT
                    if (entry.missed) flags = flags or FLAG_MISSED
                    d.writeByte(flags)
                    d.writeLong(entry.scheduledTriggerAtMillis)
                }
            }
            return out.toByteArray()
        }

        internal fun decode(bytes: ByteArray): AlarmTableSnapshot? {
            return try {
                val bais = ByteArrayInputStream(bytes)
                val d = DataInputStream(bais)
                if (d.readInt() != MAGIC) return null
                if (d.readShort() != FORMAT_VERSION) return null
                val nextGeneration = d.readLong()
                if (nextGeneration < 1L) return null
                val count = d.readInt()
                if (count < 0 || count > MAX_ENTRIES) return null
                val entries = LinkedHashMap<String, PersistedAlarm>(count)
                var maxSeenGeneration = 0L
                repeat(count) {
                    val name = readString(d, bais, allowEmpty = false) ?: return null
                    if (name.isBlank()) return null
                    val handler = readString(d, bais, allowEmpty = false) ?: return null
                    if (handler.isBlank()) return null
                    val payload =
                        readString(d, bais, allowEmpty = true, maxBytes = MAX_PAYLOAD_BYTES)
                            ?: return null
                    val atMillis = d.readLong()
                    val generation = d.readLong()
                    if (generation < 1L) return null
                    val flags = d.readUnsignedByte()
                    val scheduledTriggerAtMillis = d.readLong()
                    if (generation > maxSeenGeneration) maxSeenGeneration = generation
                    entries[name] =
                        PersistedAlarm(
                            name = name,
                            handler = handler,
                            payload = payload,
                            atMillis = atMillis,
                            generation = generation,
                            exact = (flags and FLAG_EXACT) != 0,
                            missed = (flags and FLAG_MISSED) != 0,
                            scheduledTriggerAtMillis = scheduledTriggerAtMillis,
                        )
                }
                if (bais.available() != 0) return null
                val safeNextGen = maxOf(nextGeneration, maxSeenGeneration + 1L)
                AlarmTableSnapshot(nextGeneration = safeNextGen, entries = entries)
            } catch (_: EOFException) {
                null
            } catch (_: IOException) {
                null
            }
        }

        private fun writeString(d: DataOutputStream, value: String) {
            val bytes = value.encodeToByteArray()
            d.writeInt(bytes.size)
            d.write(bytes)
        }

        private fun readString(
            d: DataInputStream,
            bais: ByteArrayInputStream,
            allowEmpty: Boolean,
            maxBytes: Int = MAX_PAYLOAD_BYTES,
        ): String? {
            val len = d.readInt()
            if (len < 0 || (!allowEmpty && len == 0) || len > maxBytes || len > bais.available()) {
                return null
            }
            if (len == 0) return ""
            val buf = ByteArray(len)
            d.readFully(buf)
            return buf.decodeToString()
        }
    }
}
