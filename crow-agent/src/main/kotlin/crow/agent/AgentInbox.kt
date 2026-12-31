package crow.agent

import crow.agent.AgentJsonCodec.arr
import crow.agent.AgentJsonCodec.bool
import crow.agent.AgentJsonCodec.num
import crow.agent.AgentJsonCodec.obj
import crow.agent.AgentJsonCodec.optLong
import crow.agent.AgentJsonCodec.optString
import crow.agent.AgentJsonCodec.optStringList
import crow.agent.AgentJsonCodec.parseObject
import crow.agent.AgentJsonCodec.reqBool
import crow.agent.AgentJsonCodec.reqLong
import crow.agent.AgentJsonCodec.reqString
import crow.agent.AgentJsonCodec.str
import crow.agent.AgentJsonCodec.strOrNull
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Durable event delivered into an agent's [AgentInbox] (`RAVEN.md` §2).
 *
 * Multiple events that arrive together while an agent is asleep are drained and processed in one
 * wake-up run.
 */
public sealed interface InboxEvent {
    /** Epoch timestamp in milliseconds when the event was created. */
    public val createdAtMillis: Long

    /** Message sent by a person (or another trusted/untrusted sender). */
    public data class UserMessage(
        val id: String,
        val text: String,
        val provenance: Provenance = Provenance.Trusted,
        override val createdAtMillis: Long,
    ) : InboxEvent

    /** Person's decision resuming a paused [AgentEvent.ApprovalRequested]. */
    public data class ApprovalDecision(
        val approvalId: String,
        val approved: Boolean,
        val note: String? = null,
        override val createdAtMillis: Long,
        /**
         * Duration requested when [approved] is `true` (`RAVEN-R7.md` §2). Ignored on denial and
         * refused by [AgentRunner] when [GrantDuration.ForThisTask] or [GrantDuration.Always] is
         * supplied for a tainted run or an always-ask tool.
         */
        val grantDuration: GrantDuration = GrantDuration.Once,
    ) : InboxEvent

    /**
     * Scheduled timer or follow-up reminder firing.
     *
     * Defaults to [Provenance.Trusted]; a timer created while tainted carries [Provenance.Untrusted]
     * so it cannot launder untrusted instructions into a clean future run (`RAVEN-R6.md` §4).
     */
    public data class TimerFired(
        val timerId: String,
        val label: String,
        val payload: String? = null,
        override val createdAtMillis: Long,
        val provenance: Provenance = Provenance.Trusted,
    ) : InboxEvent

    /** External event (notification, screen snapshot, webhook, other raven message), untrusted by default. */
    public data class ExternalEvent(
        val id: String,
        val source: String,
        val text: String,
        val provenance: Provenance = Provenance.Untrusted,
        override val createdAtMillis: Long,
        /**
         * Counts of sensitive tokens already redacted at the capture boundary (for example
         * `AndroidAssistantRelay` or [InterAgentTools]) before this event entered the inbox
         * (`RAVEN-R8.md` §§2.1, 4.3, 7). Merged with any additional matches caught during
         * [AgentRunner] ingestion so [PrivacyReceipt.hiddenItems] stays accurate even when [text]
         * is pre-filtered.
         */
        val hiddenItems: List<HiddenItem> = emptyList(),
        /**
         * Cross-raven relay hop count (`RAVEN-R8.md` §7). `0` for non-raven external events;
         * incremented by 1 on each `send_to_raven` hop so relay chains stop at
         * [InterAgentTools.MAX_HOPS].
         */
        val hopCount: Int = 0,
        /**
         * Pictures the model should see with [text], already in the agent's workspace. They come in
         * only this way, as outside content: a picture can hold written instructions as easily as a
         * web page can, whoever attached it.
         */
        val images: List<AgentImage> = emptyList(),
    ) : InboxEvent {
        init {
            require(hopCount >= 0) { "hopCount must be non-negative: $hopCount" }
        }
    }

    /**
     * The person tapped a card button that runs the app's tool [toolName] with [argumentsJson]
     * (`RAVEN-R10.md`, R10d). The runner records it as a tool call and runs it through the same
     * approvals as a call the model made, then the model takes a turn that sees the result. A
     * card built from outside content ([uiTainted]) always asks first, `Once` only, naming
     * [taintSources]. A vault placeholder in the arguments is refused like any other (every tool is
     * [VaultConsumerMode.Forbidden]); a future mode that lets a tool take vault items must still
     * refuse a card's call, since nothing on a card shows which secret a button would spend.
     */
    public data class UiToolRequest(
        val id: String,
        val toolName: String,
        val argumentsJson: String,
        val uiTainted: Boolean,
        val taintSources: List<String> = emptyList(),
        override val createdAtMillis: Long,
    ) : InboxEvent
}

/** One queued [InboxEvent] paired with its monotonically increasing inbox sequence number [seq]. */
public data class InboxEntry(
    val seq: Long,
    val event: InboxEvent,
)

/** Durable queue of incoming events that wake an [AgentRunner] (`RAVEN.md` §2). */
public interface AgentInbox : Closeable {
    /** Persists [event] in the inbox and returns its 1-based sequence number. */
    public fun enqueue(event: InboxEvent): Long

    /** Returns all unacknowledged entries in FIFO sequence order. */
    public fun pending(): List<InboxEntry>

    /** Advances the durable acknowledgement cursor to at least [seq]. */
    public fun acknowledgeUpTo(seq: Long)

    /** Returns the highest acknowledged sequence number, or `0L` if none. */
    public fun lastAckedSeq(): Long

    override fun close() {}
}

/** Pure in-memory [AgentInbox] for fast JVM tests. */
public class InMemoryAgentInbox : AgentInbox {
    private val lock = Any()
    private val entries = ArrayList<InboxEntry>()
    private var nextSeq = 1L
    private var ackedSeq = 0L

    override fun enqueue(event: InboxEvent): Long =
        synchronized(lock) {
            val seq = nextSeq++
            entries += InboxEntry(seq, event)
            seq
        }

    override fun pending(): List<InboxEntry> =
        synchronized(lock) { entries.filter { it.seq > ackedSeq } }

    override fun acknowledgeUpTo(seq: Long) {
        synchronized(lock) {
            if (seq > ackedSeq) ackedSeq = seq
        }
    }

    override fun lastAckedSeq(): Long = synchronized(lock) { ackedSeq }
}

/**
 * Crash-safe file-backed [AgentInbox] stored inside [directory] (`inbox.wal` + atomic `inbox.ack`).
 *
 * Uses the same CRC32-framed WAL format and torn-tail truncation as [FileAgentEventLog], paired
 * with an atomic temp-file + rename acknowledgement cursor so crashes never lose or corrupt queued
 * inbox events.
 */
public class FileAgentInbox(
    /** Directory storing `inbox.wal` and `inbox.ack`. */
    public val directory: File,
    private val fsync: Boolean = true,
) : AgentInbox {
    private val lock = Any()
    private val walFile = File(directory, "inbox.wal")
    private val ackFile = File(directory, "inbox.ack")
    private var raf: RandomAccessFile
    private var cachedLastSeq: Long = 0L
    private var ackedSeq: Long = 0L
    private var closed: Boolean = false

    init {
        directory.mkdirs()
        raf = RandomAccessFile(walFile, "rw")
        recoverOrInitLocked()
        ackedSeq = readAckFileLocked()
    }

    private fun recoverOrInitLocked() {
        val len = raf.length()
        if (len == 0L) {
            val header = ByteBuffer.allocate(HEADER_SIZE)
            header.put(MAGIC)
            header.putInt(FORMAT_VERSION)
            raf.seek(0L)
            raf.write(header.array())
            if (fsync) raf.channel.force(true)
            cachedLastSeq = 0L
            return
        }
        if (len < HEADER_SIZE) {
            raf.setLength(0L)
            recoverOrInitLocked()
            return
        }
        raf.seek(0L)
        val header = ByteArray(HEADER_SIZE)
        raf.readFully(header)
        val buf = ByteBuffer.wrap(header)
        for (i in 0 until 4) {
            if (buf.get() != MAGIC[i]) {
                throw IllegalStateException("Corrupt inbox WAL header in ${walFile.name}")
            }
        }
        val version = buf.getInt()
        if (version != FORMAT_VERSION) {
            throw IllegalStateException("Unsupported inbox WAL version $version")
        }
        var validOffset = HEADER_SIZE.toLong()
        var lastSeq = 0L
        val recHeader = ByteArray(RECORD_HEADER_SIZE)
        while (validOffset < len) {
            if (len - validOffset < RECORD_HEADER_SIZE) break
            raf.seek(validOffset)
            raf.readFully(recHeader)
            val rb = ByteBuffer.wrap(recHeader)
            val seq = rb.getLong()
            val payloadLen = rb.getInt()
            val expectedCrc = rb.getInt()
            if (seq <= lastSeq || payloadLen < 0 || payloadLen > MAX_RECORD_BYTES) break
            if (len - validOffset - RECORD_HEADER_SIZE < payloadLen.toLong()) break
            val payload = ByteArray(payloadLen)
            raf.readFully(payload)
            if (FileAgentEventLog.computeCrc32(seq, payload) != expectedCrc) break
            lastSeq = seq
            validOffset += RECORD_HEADER_SIZE + payloadLen
        }
        if (validOffset < len) {
            raf.setLength(validOffset)
            if (fsync) raf.channel.force(true)
        }
        raf.seek(validOffset)
        cachedLastSeq = lastSeq
    }

    private fun readAckFileLocked(): Long {
        if (!ackFile.isFile) return 0L
        return ackFile.readText(Charsets.UTF_8).trim().toLongOrNull() ?: 0L
    }

    override fun enqueue(event: InboxEvent): Long =
        synchronized(lock) {
            check(!closed) { "FileAgentInbox is closed" }
            val seq = cachedLastSeq + 1L
            val payload = encodeInboxEvent(event).toByteArray(Charsets.UTF_8)
            require(payload.size <= MAX_RECORD_BYTES) {
                "InboxEvent payload exceeds max record size (${payload.size} > $MAX_RECORD_BYTES)"
            }
            val crc = FileAgentEventLog.computeCrc32(seq, payload)
            val frame = ByteBuffer.allocate(RECORD_HEADER_SIZE + payload.size)
            frame.putLong(seq)
            frame.putInt(payload.size)
            frame.putInt(crc)
            frame.put(payload)
            raf.seek(raf.length())
            raf.write(frame.array())
            if (fsync) raf.channel.force(true)
            cachedLastSeq = seq
            seq
        }

    override fun pending(): List<InboxEntry> =
        synchronized(lock) {
            check(!closed) { "FileAgentInbox is closed" }
            val out = ArrayList<InboxEntry>()
            val len = raf.length()
            var offset = HEADER_SIZE.toLong()
            val recHeader = ByteArray(RECORD_HEADER_SIZE)
            while (offset + RECORD_HEADER_SIZE <= len) {
                raf.seek(offset)
                raf.readFully(recHeader)
                val rb = ByteBuffer.wrap(recHeader)
                val seq = rb.getLong()
                val payloadLen = rb.getInt()
                val expectedCrc = rb.getInt()
                if (payloadLen < 0 || offset + RECORD_HEADER_SIZE + payloadLen > len) break
                val payload = ByteArray(payloadLen)
                raf.readFully(payload)
                if (FileAgentEventLog.computeCrc32(seq, payload) != expectedCrc) break
                if (seq > ackedSeq) {
                    out += InboxEntry(seq, decodeInboxEvent(payload.toString(Charsets.UTF_8)))
                }
                offset += RECORD_HEADER_SIZE + payloadLen
            }
            out
        }

    override fun acknowledgeUpTo(seq: Long) {
        synchronized(lock) {
            check(!closed) { "FileAgentInbox is closed" }
            if (seq <= ackedSeq) return
            val tmp = File(directory, "inbox.ack.tmp")
            RandomAccessFile(tmp, "rw").use { out ->
                out.setLength(0L)
                out.write(seq.toString().toByteArray(Charsets.UTF_8))
                if (fsync) out.channel.force(true)
            }
            if (!tmp.renameTo(ackFile)) {
                tmp.copyTo(ackFile, overwrite = true)
                tmp.delete()
            }
            ackedSeq = seq
        }
    }

    override fun lastAckedSeq(): Long = synchronized(lock) { ackedSeq }

    override fun close() {
        synchronized(lock) {
            if (!closed) {
                closed = true
                raf.close()
            }
        }
    }

    internal companion object {
        private val MAGIC = byteArrayOf('C'.code.toByte(), 'I'.code.toByte(), 'N'.code.toByte(), 'B'.code.toByte())
        private const val FORMAT_VERSION = 1
        private const val HEADER_SIZE = 8
        private const val RECORD_HEADER_SIZE = 16
        private const val MAX_RECORD_BYTES = 4 * 1024 * 1024

        fun encodeInboxEvent(event: InboxEvent): String =
            when (event) {
                is InboxEvent.UserMessage ->
                    obj(
                        "type" to str("user_message"),
                        "id" to str(event.id),
                        "text" to str(event.text),
                        "provenance" to str(event.provenance.name),
                        "ts" to num(event.createdAtMillis),
                    )
                is InboxEvent.ApprovalDecision ->
                    obj(
                        "type" to str("approval_decision"),
                        "approvalId" to str(event.approvalId),
                        "approved" to bool(event.approved),
                        "note" to strOrNull(event.note),
                        "grantDuration" to str(event.grantDuration.name),
                        "ts" to num(event.createdAtMillis),
                    )
                is InboxEvent.TimerFired ->
                    obj(
                        "type" to str("timer_fired"),
                        "timerId" to str(event.timerId),
                        "label" to str(event.label),
                        "payload" to strOrNull(event.payload),
                        "provenance" to str(event.provenance.name),
                        "ts" to num(event.createdAtMillis),
                    )
                is InboxEvent.ExternalEvent ->
                    obj(
                        *listOfNotNull(
                                "type" to str("external_event"),
                                "id" to str(event.id),
                                "source" to str(event.source),
                                "text" to str(event.text),
                                "provenance" to str(event.provenance.name),
                                "ts" to num(event.createdAtMillis),
                                // Omitted when empty so pre-R8c2 readers and WAL files stay identical.
                                event.hiddenItems
                                    .takeIf { it.isNotEmpty() }
                                    ?.let { "hiddenItems" to AgentJsonCodec.encodeHiddenItems(it) },
                                // Omitted when zero so pre-R8f readers and WAL files stay identical.
                                event.hopCount
                                    .takeIf { it > 0 }
                                    ?.let { "hopCount" to num(it.toLong()) },
                                // Omitted when empty, like the two above.
                                event.images
                                    .takeIf { it.isNotEmpty() }
                                    ?.let { "images" to AgentJsonCodec.encodeImages(it) },
                            )
                            .toTypedArray()
                    )
                is InboxEvent.UiToolRequest ->
                    obj(
                        "type" to str("ui_tool_request"),
                        "id" to str(event.id),
                        "toolName" to str(event.toolName),
                        "argumentsJson" to str(event.argumentsJson),
                        "uiTainted" to bool(event.uiTainted),
                        "taintSources" to arr(event.taintSources.map(::str)),
                        "ts" to num(event.createdAtMillis),
                    )
            }.toJsonString()

        fun decodeInboxEvent(raw: String): InboxEvent {
            val o = parseObject(raw)
            val ts = o.reqLong("ts")
            return when (val type = o.reqString("type")) {
                "user_message" ->
                    InboxEvent.UserMessage(
                        id = o.reqString("id"),
                        text = o.reqString("text"),
                        provenance = Provenance.valueOf(o.reqString("provenance")),
                        createdAtMillis = ts,
                    )
                "approval_decision" ->
                    InboxEvent.ApprovalDecision(
                        approvalId = o.reqString("approvalId"),
                        approved = o.reqBool("approved"),
                        note = o.optString("note"),
                        createdAtMillis = ts,
                        // Entries written before R7a1 omit grantDuration and were one-shot approvals.
                        grantDuration =
                            o.optString("grantDuration")?.let { name ->
                                GrantDuration.entries.firstOrNull { it.name == name }
                            } ?: GrantDuration.Once,
                    )
                "timer_fired" ->
                    InboxEvent.TimerFired(
                        timerId = o.reqString("timerId"),
                        label = o.reqString("label"),
                        payload = o.optString("payload"),
                        createdAtMillis = ts,
                        // Entries written before R6a omit provenance and were always trusted.
                        provenance = o.optString("provenance")?.let(Provenance::valueOf) ?: Provenance.Trusted,
                    )
                "external_event" ->
                    InboxEvent.ExternalEvent(
                        id = o.reqString("id"),
                        source = o.reqString("source"),
                        text = o.reqString("text"),
                        provenance = Provenance.valueOf(o.reqString("provenance")),
                        createdAtMillis = ts,
                        hiddenItems = AgentJsonCodec.decodeHiddenItems(o),
                        hopCount =
                            o.optLong("hopCount")?.toInt()?.also {
                                check(it >= 0) { "Negative hopCount: $it" }
                            } ?: 0,
                        images = AgentJsonCodec.decodeImages(o),
                    )
                "ui_tool_request" ->
                    InboxEvent.UiToolRequest(
                        id = o.reqString("id"),
                        toolName = o.reqString("toolName"),
                        argumentsJson = o.reqString("argumentsJson"),
                        uiTainted = o.reqBool("uiTainted"),
                        taintSources = o.optStringList("taintSources"),
                        createdAtMillis = ts,
                    )
                else -> throw IllegalStateException("Unknown InboxEvent type: '$type'")
            }
        }
    }
}
