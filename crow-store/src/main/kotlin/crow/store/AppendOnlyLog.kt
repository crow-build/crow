package crow.store

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32

/**
 * A single immutable record stored in an [AppendOnlyLog].
 *
 * Payloads are defensively copied on construction and on read so callers cannot mutate internal log
 * buffers. Equality compares [sequence], [timestampMillis], and payload contents.
 */
public class LogEntry(
    public val sequence: Long,
    public val timestampMillis: Long,
    payload: ByteArray,
) {
    init {
        require(sequence >= 1L) { "LogEntry sequence must be >= 1 (got $sequence)" }
    }

    private val bytes: ByteArray = payload.copyOf()

    /** Defensive copy of the raw entry payload bytes. */
    public val payload: ByteArray
        get() = bytes.copyOf()

    /** Payload length in bytes without allocating a copy. */
    public val payloadSize: Int
        get() = bytes.size

    internal fun rawBytesUnsafe(): ByteArray = bytes

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LogEntry) return false
        return sequence == other.sequence &&
            timestampMillis == other.timestampMillis &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = sequence.hashCode()
        result = 31 * result + timestampMillis.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }

    override fun toString(): String =
        "LogEntry(sequence=$sequence, timestampMillis=$timestampMillis, payloadSize=${bytes.size})"
}

/** A [LogEntry] whose UTF-8 payload has been decoded into [value] using a [StoreCodec]. */
public data class DecodedLogEntry<out T>(
    public val sequence: Long,
    public val timestampMillis: Long,
    public val value: T,
)

/**
 * Result of non-destructively verifying a [FileAppendOnlyLog] file via [FileAppendOnlyLog.verify].
 *
 * @property isValid `true` when the header and every byte through EOF form valid, intact frames.
 * @property validEntryCount Number of intact records decoded before EOF or the first corrupt byte.
 * @property validBytes Byte offset of the end of the last intact record (or header if empty).
 * @property totalBytes Total file size in bytes.
 * @property lastValidSequence Highest intact sequence number found (or `baseSequence` if empty).
 * @property errorMessage Description of the first corruption or truncation encountered, if any.
 */
public data class LogVerificationResult(
    public val isValid: Boolean,
    public val validEntryCount: Int,
    public val validBytes: Long,
    public val totalBytes: Long,
    public val lastValidSequence: Long,
    public val errorMessage: String? = null,
)

/**
 * Crash-safe, strictly ordered append-only log with monotonic 1-based sequence numbers.
 *
 * Designed for durable event logs, agent run journals, and inbox queues where every committed
 * entry must survive process kills and torn tail writes. All implementations are thread-safe.
 */
public interface AppendOnlyLog : AutoCloseable {
    /**
     * Appends a single [payload] durably and returns its newly assigned monotonic sequence number
     * (`>= 1`).
     */
    public fun append(
        payload: ByteArray,
        timestampMillis: Long = System.currentTimeMillis(),
    ): Long

    /**
     * Appends all [payloads] in order with consecutive sequence numbers and a single durability
     * sync, returning the assigned sequence numbers (empty list if [payloads] is empty).
     */
    public fun appendBatch(
        payloads: List<ByteArray>,
        timestampMillis: Long = System.currentTimeMillis(),
    ): List<Long>

    /**
     * Reads committed entries with `sequence > afterSeq` in strictly ascending sequence order,
     * returning at most [limit] entries. Pass `afterSeq = 0L` to read from the beginning.
     */
    public fun readFrom(afterSeq: Long = 0L, limit: Int = Int.MAX_VALUE): List<LogEntry>

    /** Returns the highest committed sequence number, or `0L` if no entry has ever been appended. */
    public fun lastSequence(): Long

    /**
     * Removes all entries with `sequence < minSequence` while preserving monotonic [lastSequence].
     *
     * Use this to compact history after checkpointing state through `minSequence - 1`.
     */
    public fun truncateBefore(minSequence: Long)

    /**
     * Atomically replaces the log's contents with [entries] and sets its high-water sequence to
     * [lastSequence] (used when restoring a log from a [StoreArchive]).
     *
     * [entries] must have strictly ascending sequences (`>= 1`), and when [entries] is non-empty,
     * [lastSequence] must equal `entries.last().sequence`.
     */
    public fun restore(
        entries: List<LogEntry>,
        lastSequence: Long = entries.lastOrNull()?.sequence ?: 0L,
    )

    /** Forces any buffered writes to durable storage. */
    public fun flush() {}

    /** Releases underlying resources. Calling mutating or read operations after [close] throws. */
    override fun close()
}

/** Encodes [value] with [codec] as UTF-8 and appends it to this [AppendOnlyLog]. */
public fun <T> AppendOnlyLog.append(
    value: T,
    codec: StoreCodec<T>,
    timestampMillis: Long = System.currentTimeMillis(),
): Long = append(codec.encode(value).toByteArray(StandardCharsets.UTF_8), timestampMillis)

/** Encodes [values] with [codec] as UTF-8 and appends them as one durable batch. */
public fun <T> AppendOnlyLog.appendBatch(
    values: List<T>,
    codec: StoreCodec<T>,
    timestampMillis: Long = System.currentTimeMillis(),
): List<Long> =
    appendBatch(
        values.map { codec.encode(it).toByteArray(StandardCharsets.UTF_8) },
        timestampMillis,
    )

/** Reads entries after [afterSeq] and decodes each UTF-8 payload with [codec]. */
public fun <T> AppendOnlyLog.readDecodedFrom(
    codec: StoreCodec<T>,
    afterSeq: Long = 0L,
    limit: Int = Int.MAX_VALUE,
): List<DecodedLogEntry<T>> =
    readFrom(afterSeq = afterSeq, limit = limit).map { entry ->
        DecodedLogEntry(
            sequence = entry.sequence,
            timestampMillis = entry.timestampMillis,
            value = codec.decode(String(entry.payload, StandardCharsets.UTF_8)),
        )
    }

/**
 * Thread-safe in-memory [AppendOnlyLog] for fast JVM unit tests, deterministic replays, and
 * ephemeral sessions.
 */
public class InMemoryAppendOnlyLog : AppendOnlyLog {
    private val lock = Any()
    private val entries = ArrayList<LogEntry>()
    private var lastSeq: Long = 0L
    private var closed: Boolean = false

    override fun append(payload: ByteArray, timestampMillis: Long): Long =
        synchronized(lock) {
            checkNotClosed()
            val seq = ++lastSeq
            entries.add(LogEntry(seq, timestampMillis, payload))
            seq
        }

    override fun appendBatch(payloads: List<ByteArray>, timestampMillis: Long): List<Long> =
        synchronized(lock) {
            checkNotClosed()
            if (payloads.isEmpty()) return emptyList()
            val seqs = ArrayList<Long>(payloads.size)
            for (payload in payloads) {
                val seq = ++lastSeq
                entries.add(LogEntry(seq, timestampMillis, payload))
                seqs.add(seq)
            }
            seqs
        }

    override fun readFrom(afterSeq: Long, limit: Int): List<LogEntry> {
        require(limit >= 0) { "limit must be >= 0 (got $limit)" }
        if (limit == 0) return emptyList()
        return synchronized(lock) {
            checkNotClosed()
            val startIdx = firstIndexAfter(afterSeq)
            if (startIdx >= entries.size) return emptyList()
            val endIdx = minOf(entries.size.toLong(), startIdx.toLong() + limit.toLong()).toInt()
            ArrayList(entries.subList(startIdx, endIdx))
        }
    }

    override fun lastSequence(): Long =
        synchronized(lock) {
            checkNotClosed()
            lastSeq
        }

    override fun truncateBefore(minSequence: Long) {
        synchronized(lock) {
            checkNotClosed()
            if (minSequence <= 1L || entries.isEmpty()) return
            val keepFrom = entries.indexOfFirst { it.sequence >= minSequence }
            if (keepFrom < 0) {
                entries.clear()
            } else if (keepFrom > 0) {
                entries.subList(0, keepFrom).clear()
            }
        }
    }

    override fun restore(entries: List<LogEntry>, lastSequence: Long) {
        validateRestoreEntries(entries, lastSequence)
        synchronized(lock) {
            checkNotClosed()
            this.entries.clear()
            this.entries.addAll(entries)
            this.lastSeq = lastSequence
        }
    }

    override fun close() {
        synchronized(lock) { closed = true }
    }

    private fun firstIndexAfter(afterSeq: Long): Int {
        var lo = 0
        var hi = entries.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (entries[mid].sequence <= afterSeq) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun checkNotClosed() {
        check(!closed) { "AppendOnlyLog is closed" }
    }
}

/**
 * Crash-safe, binary-framed, CRC32-checksummed file-backed [AppendOnlyLog] for Android and JVM.
 *
 * File layout:
 * - **24-byte header**: magic `"CROWLOG1"`, format version (`1`), 64-bit `baseSequence`, and
 *   header CRC32.
 * - **Framed records**: frame magic `"CREC"`, 64-bit monotonic `sequence`, 64-bit
 *   `timestampMillis`, 32-bit `payloadLen`, raw `payload` bytes, and trailing CRC32 computed over
 *   the entire frame (magic + header + payload).
 *
 * Crash semantics:
 * - Every [append] and [appendBatch] writes full frames and calls `FileChannel.force(true)` when
 *   [syncOnWrite] is `true`.
 * - On open, any torn tail (truncated header/payload, trailing zero bytes, or bad trailing CRC32)
 *   is cleanly truncated so all prior committed entries remain intact and subsequent appends
 *   continue seamlessly. [recoveredTruncatedBytes] reports how many torn tail bytes were removed.
 * - [truncateBefore] and [restore] rewrite to a temporary sibling file, `fsync`, and atomically
 *   rename into place.
 */
public class FileAppendOnlyLog(
    private val file: File,
    private val syncOnWrite: Boolean = true,
    private val maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES,
) : AppendOnlyLog {
    private class RecordMeta(val sequence: Long, val offset: Long, val payloadLength: Int)

    private val lock = Any()
    private val index = ArrayList<RecordMeta>()
    private var baseSequence: Long = 0L
    private var lastSeq: Long = 0L
    private var writeOffset: Long = HEADER_SIZE.toLong()
    private var raf: RandomAccessFile
    private var channel: FileChannel
    private var closed: Boolean = false

    /**
     * Number of trailing torn or corrupted bytes truncated during open recovery (`0L` when the log
     * opened cleanly).
     */
    public val recoveredTruncatedBytes: Long

    init {
        require(maxPayloadBytes > 0) { "maxPayloadBytes must be > 0 (got $maxPayloadBytes)" }
        if (!file.exists() || file.length() == 0L) {
            writeFreshFileAtomically(file, baseSeq = 0L, records = emptyList())
            raf = RandomAccessFile(file, "rw")
            channel = raf.channel
            baseSequence = 0L
            lastSeq = 0L
            writeOffset = HEADER_SIZE.toLong()
            recoveredTruncatedBytes = 0L
        } else {
            raf = RandomAccessFile(file, "rw")
            channel = raf.channel
            try {
                val fileSize = channel.size()
                val headerBase = readAndValidateHeader(channel, fileSize, file.name)
                baseSequence = headerBase
                lastSeq = headerBase
                var offset = HEADER_SIZE.toLong()
                while (offset < fileSize) {
                    val parsed = tryReadFrameMeta(channel, offset, fileSize, lastSeq, maxPayloadBytes)
                        ?: break
                    index.add(parsed)
                    lastSeq = parsed.sequence
                    offset += FRAME_OVERHEAD.toLong() + parsed.payloadLength.toLong()
                }
                writeOffset = offset
                if (offset < fileSize) {
                    recoveredTruncatedBytes = fileSize - offset
                    channel.truncate(offset)
                    channel.force(true)
                } else {
                    recoveredTruncatedBytes = 0L
                }
            } catch (t: Throwable) {
                runCatching { channel.close() }
                runCatching { raf.close() }
                throw t
            }
        }
    }

    override fun append(payload: ByteArray, timestampMillis: Long): Long =
        appendBatch(listOf(payload), timestampMillis).single()

    override fun appendBatch(payloads: List<ByteArray>, timestampMillis: Long): List<Long> {
        if (payloads.isEmpty()) return emptyList()
        for (p in payloads) {
            require(p.size <= maxPayloadBytes) {
                "Log payload size ${p.size} exceeds maxPayloadBytes ($maxPayloadBytes)"
            }
        }
        return synchronized(lock) {
            checkNotClosed()
            var totalBytes = 0L
            for (p in payloads) totalBytes += FRAME_OVERHEAD.toLong() + p.size.toLong()
            require(totalBytes <= Int.MAX_VALUE) { "Batch byte size exceeds single write limit" }

            val buf = ByteBuffer.allocate(totalBytes.toInt())
            val newMetas = ArrayList<RecordMeta>(payloads.size)
            val seqs = ArrayList<Long>(payloads.size)
            var nextSeq = lastSeq
            var nextOffset = writeOffset
            for (payload in payloads) {
                nextSeq++
                encodeFrameInto(buf, nextSeq, timestampMillis, payload)
                newMetas.add(RecordMeta(nextSeq, nextOffset, payload.size))
                seqs.add(nextSeq)
                nextOffset += FRAME_OVERHEAD.toLong() + payload.size.toLong()
            }
            buf.flip()

            val prevOffset = writeOffset
            try {
                writeFullyAt(channel, prevOffset, buf)
                if (syncOnWrite) {
                    channel.force(true)
                }
            } catch (e: IOException) {
                // Best-effort rollback of any partial write before propagating failure.
                runCatching {
                    channel.truncate(prevOffset)
                    channel.force(true)
                }
                throw e
            }
            index.addAll(newMetas)
            lastSeq = nextSeq
            writeOffset = nextOffset
            seqs
        }
    }

    override fun readFrom(afterSeq: Long, limit: Int): List<LogEntry> {
        require(limit >= 0) { "limit must be >= 0 (got $limit)" }
        if (limit == 0) return emptyList()
        return synchronized(lock) {
            checkNotClosed()
            val startIdx = firstIndexAfter(afterSeq)
            if (startIdx >= index.size) return emptyList()
            val endIdx = minOf(index.size.toLong(), startIdx.toLong() + limit.toLong()).toInt()
            val out = ArrayList<LogEntry>(endIdx - startIdx)
            for (i in startIdx until endIdx) {
                out.add(readVerifiedEntryAt(channel, index[i]))
            }
            out
        }
    }

    override fun lastSequence(): Long =
        synchronized(lock) {
            checkNotClosed()
            lastSeq
        }

    override fun truncateBefore(minSequence: Long) {
        synchronized(lock) {
            checkNotClosed()
            if (minSequence <= 1L || index.isEmpty()) return
            val keepFrom = index.indexOfFirst { it.sequence >= minSequence }
            if (keepFrom == 0) return
            val keptEntries =
                if (keepFrom < 0) {
                    emptyList()
                } else {
                    ArrayList<LogEntry>(index.size - keepFrom).apply {
                        for (i in keepFrom until index.size) {
                            add(readVerifiedEntryAt(channel, index[i]))
                        }
                    }
                }
            val newBase =
                if (keptEntries.isEmpty()) lastSeq
                else maxOf(baseSequence, keptEntries.first().sequence - 1L)
            rewriteAndReopenLocked(newBase, keptEntries, newLastSeq = lastSeq)
        }
    }

    override fun restore(entries: List<LogEntry>, lastSequence: Long) {
        validateRestoreEntries(entries, lastSequence)
        for (entry in entries) {
            require(entry.payloadSize <= maxPayloadBytes) {
                "Log entry payload size ${entry.payloadSize} exceeds maxPayloadBytes ($maxPayloadBytes)"
            }
        }
        synchronized(lock) {
            checkNotClosed()
            val newBase = if (entries.isEmpty()) lastSequence else entries.first().sequence - 1L
            rewriteAndReopenLocked(newBase, entries, newLastSeq = lastSequence)
        }
    }

    override fun flush() {
        synchronized(lock) {
            checkNotClosed()
            channel.force(true)
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { channel.force(true) }
            runCatching { channel.close() }
            runCatching { raf.close() }
        }
    }

    private fun rewriteAndReopenLocked(
        newBase: Long,
        entries: List<LogEntry>,
        newLastSeq: Long,
    ) {
        channel.force(true)
        channel.close()
        raf.close()
        try {
            writeFreshFileAtomically(file, baseSeq = newBase, records = entries)
        } finally {
            // Reopen the backing file (whether the old file remained intact or the atomic swap
            // succeeded) so the log never stays closed with `closed == false`.
            raf = RandomAccessFile(file, "rw")
            channel = raf.channel
        }
        baseSequence = newBase
        lastSeq = newLastSeq
        index.clear()
        var offset = HEADER_SIZE.toLong()
        for (entry in entries) {
            index.add(RecordMeta(entry.sequence, offset, entry.payloadSize))
            offset += FRAME_OVERHEAD.toLong() + entry.payloadSize.toLong()
        }
        writeOffset = offset
    }

    private fun firstIndexAfter(afterSeq: Long): Int {
        var lo = 0
        var hi = index.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (index[mid].sequence <= afterSeq) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun checkNotClosed() {
        check(!closed) { "FileAppendOnlyLog '${file.name}' is closed" }
    }

    public companion object {
        /** Default maximum payload size per log entry (64 MiB). */
        public const val DEFAULT_MAX_PAYLOAD_BYTES: Int = 64 * 1024 * 1024

        private val FILE_MAGIC: ByteArray = "CROWLOG1".toByteArray(StandardCharsets.US_ASCII)
        private const val FORMAT_VERSION: Int = 1
        private const val HEADER_SIZE: Int = 24
        private const val FRAME_MAGIC: Int = 0x43524543 // "CREC"
        private const val FRAME_HEADER_SIZE: Int = 24 // magic(4) + seq(8) + ts(8) + len(4)
        private const val FRAME_TRAILER_SIZE: Int = 4 // crc32(4)
        private const val FRAME_OVERHEAD: Int = FRAME_HEADER_SIZE + FRAME_TRAILER_SIZE

        /**
         * Verifies the integrity of a log file without modifying or truncating it.
         *
         * Returns a [LogVerificationResult] reporting whether every byte through EOF is intact, or
         * describing the exact offset and cause of the first corruption or truncation.
         */
        public fun verify(
            file: File,
            maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES,
        ): LogVerificationResult {
            require(maxPayloadBytes > 0) { "maxPayloadBytes must be > 0 (got $maxPayloadBytes)" }
            if (!file.isFile) {
                return LogVerificationResult(
                    isValid = false,
                    validEntryCount = 0,
                    validBytes = 0L,
                    totalBytes = 0L,
                    lastValidSequence = 0L,
                    errorMessage = "Log file does not exist: ${file.name}",
                )
            }
            RandomAccessFile(file, "r").use { raf ->
                val ch = raf.channel
                val total = ch.size()
                val headerBase =
                    try {
                        readAndValidateHeader(ch, total, file.name)
                    } catch (e: IOException) {
                        return LogVerificationResult(
                            isValid = false,
                            validEntryCount = 0,
                            validBytes = 0L,
                            totalBytes = total,
                            lastValidSequence = 0L,
                            errorMessage = e.message ?: "Invalid log header",
                        )
                    }
                var offset = HEADER_SIZE.toLong()
                var count = 0
                var lastValidSeq = headerBase
                while (offset < total) {
                    val outcome = inspectFrameAt(ch, offset, total, lastValidSeq, maxPayloadBytes)
                    if (outcome.error != null) {
                        return LogVerificationResult(
                            isValid = false,
                            validEntryCount = count,
                            validBytes = offset,
                            totalBytes = total,
                            lastValidSequence = lastValidSeq,
                            errorMessage = outcome.error,
                        )
                    }
                    count++
                    lastValidSeq = outcome.sequence
                    offset += FRAME_OVERHEAD.toLong() + outcome.payloadLength.toLong()
                }
                return LogVerificationResult(
                    isValid = true,
                    validEntryCount = count,
                    validBytes = offset,
                    totalBytes = total,
                    lastValidSequence = lastValidSeq,
                )
            }
        }

        private class FrameInspection(
            val sequence: Long = 0L,
            val payloadLength: Int = 0,
            val error: String? = null,
        )

        private fun readAndValidateHeader(ch: FileChannel, fileSize: Long, name: String): Long {
            if (fileSize < HEADER_SIZE) {
                throw IOException(
                    "Corrupt append-only log header in '$name': file truncated ($fileSize < $HEADER_SIZE bytes)"
                )
            }
            val header = ByteBuffer.allocate(HEADER_SIZE)
            readFullyAt(ch, 0L, header)
            header.flip()
            val magic = ByteArray(8)
            header.get(magic)
            if (!magic.contentEquals(FILE_MAGIC)) {
                throw IOException("Unrecognized append-only log magic in '$name'")
            }
            val version = header.int
            if (version != FORMAT_VERSION) {
                throw IOException(
                    "Unsupported append-only log version $version in '$name' (expected $FORMAT_VERSION)"
                )
            }
            val baseSeq = header.long
            if (baseSeq < 0L) {
                throw IOException("Corrupt append-only log baseSequence ($baseSeq) in '$name'")
            }
            val storedCrc = header.int
            val crc = CRC32()
            crc.update(header.array(), 0, HEADER_SIZE - 4)
            if (crc.value.toInt() != storedCrc) {
                throw IOException("Corrupt append-only log header CRC32 in '$name'")
            }
            return baseSeq
        }

        private fun tryReadFrameMeta(
            ch: FileChannel,
            offset: Long,
            fileSize: Long,
            prevSeq: Long,
            maxPayloadBytes: Int,
        ): RecordMeta? {
            val res = inspectFrameAt(ch, offset, fileSize, prevSeq, maxPayloadBytes)
            return if (res.error == null) {
                RecordMeta(res.sequence, offset, res.payloadLength)
            } else {
                null
            }
        }

        private fun inspectFrameAt(
            ch: FileChannel,
            offset: Long,
            fileSize: Long,
            prevSeq: Long,
            maxPayloadBytes: Int,
        ): FrameInspection {
            if (fileSize - offset < FRAME_OVERHEAD) {
                return FrameInspection(
                    error = "Truncated frame header at offset $offset (${fileSize - offset} bytes remaining)"
                )
            }
            val hdr = ByteBuffer.allocate(FRAME_HEADER_SIZE)
            readFullyAt(ch, offset, hdr)
            hdr.flip()
            val magic = hdr.int
            if (magic != FRAME_MAGIC) {
                return FrameInspection(
                    error = "Invalid frame magic 0x${magic.toUInt().toString(16)} at offset $offset"
                )
            }
            val seq = hdr.long
            if (seq < 1L || seq <= prevSeq) {
                return FrameInspection(
                    error = "Non-monotonic sequence $seq (expected > $prevSeq) at offset $offset"
                )
            }
            hdr.long // timestampMillis (covered by CRC below)
            val payloadLen = hdr.int
            if (payloadLen < 0 || payloadLen > maxPayloadBytes) {
                return FrameInspection(
                    error = "Invalid payload length $payloadLen at offset $offset"
                )
            }
            val frameTotal = FRAME_OVERHEAD.toLong() + payloadLen.toLong()
            if (offset + frameTotal > fileSize) {
                return FrameInspection(
                    error =
                        "Truncated frame payload at offset $offset (need $frameTotal bytes, have ${fileSize - offset})"
                )
            }
            val bodyAndCrc = ByteBuffer.allocate(payloadLen + FRAME_TRAILER_SIZE)
            readFullyAt(ch, offset + FRAME_HEADER_SIZE, bodyAndCrc)
            val bodyArray = bodyAndCrc.array()
            val storedCrc =
                ByteBuffer.wrap(bodyArray, payloadLen, FRAME_TRAILER_SIZE).int
            val crc = CRC32()
            crc.update(hdr.array(), 0, FRAME_HEADER_SIZE)
            crc.update(bodyArray, 0, payloadLen)
            if (crc.value.toInt() != storedCrc) {
                return FrameInspection(
                    error = "CRC32 mismatch at sequence $seq (offset $offset)"
                )
            }
            return FrameInspection(sequence = seq, payloadLength = payloadLen)
        }

        private fun readVerifiedEntryAt(ch: FileChannel, meta: RecordMeta): LogEntry {
            val frameSize = FRAME_OVERHEAD + meta.payloadLength
            val buf = ByteBuffer.allocate(frameSize)
            readFullyAt(ch, meta.offset, buf)
            val arr = buf.array()
            buf.flip()
            val magic = buf.int
            val seq = buf.long
            val ts = buf.long
            val len = buf.int
            if (magic != FRAME_MAGIC || seq != meta.sequence || len != meta.payloadLength) {
                throw IOException(
                    "Corrupt log entry header at sequence ${meta.sequence} (offset ${meta.offset})"
                )
            }
            val payload = ByteArray(len)
            buf.get(payload)
            val storedCrc = buf.int
            val crc = CRC32()
            crc.update(arr, 0, FRAME_HEADER_SIZE + len)
            if (crc.value.toInt() != storedCrc) {
                throw IOException(
                    "Corrupt log entry CRC32 at sequence ${meta.sequence} (offset ${meta.offset})"
                )
            }
            return LogEntry(seq, ts, payload)
        }

        private fun encodeFrameInto(
            buf: ByteBuffer,
            sequence: Long,
            timestampMillis: Long,
            payload: ByteArray,
        ) {
            val startPos = buf.position()
            buf.putInt(FRAME_MAGIC)
            buf.putLong(sequence)
            buf.putLong(timestampMillis)
            buf.putInt(payload.size)
            buf.put(payload)
            val crc = CRC32()
            crc.update(buf.array(), buf.arrayOffset() + startPos, FRAME_HEADER_SIZE + payload.size)
            buf.putInt(crc.value.toInt())
        }

        private fun encodeHeader(baseSeq: Long): ByteBuffer {
            val buf = ByteBuffer.allocate(HEADER_SIZE)
            buf.put(FILE_MAGIC)
            buf.putInt(FORMAT_VERSION)
            buf.putLong(baseSeq)
            val crc = CRC32()
            crc.update(buf.array(), 0, HEADER_SIZE - 4)
            buf.putInt(crc.value.toInt())
            buf.flip()
            return buf
        }

        private fun writeFreshFileAtomically(
            target: File,
            baseSeq: Long,
            records: List<LogEntry>,
        ) {
            val parent = target.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File(parent ?: File("."), "${target.name}.tmp")
            RandomAccessFile(tmp, "rw").use { raf ->
                val ch = raf.channel
                ch.truncate(0L)
                var pos = 0L
                val header = encodeHeader(baseSeq)
                writeFullyAt(ch, pos, header)
                pos += HEADER_SIZE
                for (entry in records) {
                    val raw = entry.rawBytesUnsafe()
                    val frame = ByteBuffer.allocate(FRAME_OVERHEAD + raw.size)
                    encodeFrameInto(frame, entry.sequence, entry.timestampMillis, raw)
                    frame.flip()
                    writeFullyAt(ch, pos, frame)
                    pos += FRAME_OVERHEAD.toLong() + raw.size.toLong()
                }
                ch.force(true)
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }

        private fun readFullyAt(ch: FileChannel, offset: Long, dst: ByteBuffer) {
            var pos = offset
            while (dst.hasRemaining()) {
                val n = ch.read(dst, pos)
                if (n < 0) {
                    throw IOException("Unexpected EOF while reading append-only log at offset $pos")
                }
                pos += n
            }
        }

        private fun writeFullyAt(ch: FileChannel, offset: Long, src: ByteBuffer) {
            var pos = offset
            while (src.hasRemaining()) {
                val n = ch.write(src, pos)
                if (n <= 0) {
                    throw IOException("Failed to write bytes to append-only log at offset $pos")
                }
                pos += n
            }
        }
    }
}

private fun validateRestoreEntries(entries: List<LogEntry>, lastSequence: Long) {
    require(lastSequence >= 0L) { "lastSequence must be >= 0 (got $lastSequence)" }
    var prev = 0L
    for (entry in entries) {
        require(entry.sequence > prev) {
            "Restore entries must have strictly ascending sequences (got ${entry.sequence} after $prev)"
        }
        prev = entry.sequence
    }
    if (entries.isNotEmpty()) {
        require(lastSequence == prev) {
            "lastSequence ($lastSequence) must match the last entry's sequence ($prev)"
        }
    }
}
