package crow.agent

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * Append-only durable event recorded in an [AgentEventLog] (`RAVEN.md` §2).
 *
 * Every wake-up, message, model reply, tool call, approval pause/resume, tool result, and privacy
 * receipt is persisted as an immutable event so runs survive process kills and replay
 * deterministically with zero network calls.
 */
public sealed interface AgentEvent {
    /** Epoch timestamp in milliseconds when the event was created. */
    public val timestampMillis: Long

    /** User or external message absorbed from the inbox. */
    public data class UserMessage(
        val id: String,
        val text: String,
        val provenance: Provenance,
        override val timestampMillis: Long,
        /**
         * Optional normalized untrusted source label (for example `"notification:com.example"` or
         * `"raven:shopping"`) for provenance attribution (`RAVEN-R7.md` §4). Never holds message
         * contents or secrets.
         */
        val source: String? = null,
        /**
         * Sensitive tokens hidden by [SensitiveContentFilter] when this event was absorbed from an
         * untrusted external source (`RAVEN-R8.md` §2.1). Always empty for person-typed messages.
         */
        val hiddenItems: List<HiddenItem> = emptyList(),
        /**
         * Cross-raven relay hop count copied from an absorbed [InboxEvent.ExternalEvent]
         * (`RAVEN-R8.md` §7). `0` for direct user messages and non-raven external events.
         */
        val hopCount: Int = 0,
        /** Pictures that came with the message, copied from an [InboxEvent.ExternalEvent]. */
        val images: List<AgentImage> = emptyList(),
    ) : AgentEvent {
        init {
            require(hopCount >= 0) { "hopCount must be non-negative: $hopCount" }
        }
    }

    /** Completed assistant response from a model call. */
    public data class AssistantMessage(
        val runId: String,
        val text: String,
        val reasoning: String = "",
        val toolCalls: List<ModelToolCall> = emptyList(),
        override val timestampMillis: Long,
        /** The provider's reasoning blocks, echoed back on later turns ([ModelMessage.reasoningDetailsJson]). */
        val reasoningDetailsJson: String? = null,
        /**
         * `true` when the request this replies to was tainted, so the reply may carry outside text
         * forward in the model's own words (`RAVEN-R5C.md` §3.1).
         */
        val tainted: Boolean = false,
        /**
         * Up to [TaintSources.MAX_SOURCES] distinct taint source labels (oldest-first) that
         * tainted the request this reply answers, carried forward with assistant-reply percolation
         * (`RAVEN-R7.md` §4).
         */
        val taintSources: List<String> = emptyList(),
        /**
         * `true` when this "reply" is the person's tap on a card's `call_tool` button
         * ([InboxEvent.UiToolRequest]), recorded as a tool call so the model's history stays a valid
         * call-then-result pair and the call goes through the same approvals as the model's own.
         */
        val fromUi: Boolean = false,
    ) : AgentEvent

    /**
     * The person tapped a card button that runs a tool ([InboxEvent.UiToolRequest]), absorbed into
     * run [runId] and waiting for its turn. The runner places it as an [AssistantMessage] with
     * [AssistantMessage.fromUi] once no other call is open, so a tap that arrives while a call
     * waits for approval never splits that call from its result. [argumentsJson] has known secrets
     * redacted; [taintSources] are normalized.
     */
    public data class UiToolRequested(
        val runId: String,
        val id: String,
        val toolName: String,
        val argumentsJson: String,
        val tainted: Boolean,
        val taintSources: List<String>,
        override val timestampMillis: Long,
    ) : AgentEvent

    /** Recorded request to execute a specific tool call (written before execution starts). */
    public data class ToolCallRequested(
        val runId: String,
        val callId: String,
        val toolName: String,
        val argumentsJson: String,
        val tainted: Boolean,
        override val timestampMillis: Long,
        /** `true` for a card button's call ([InboxEvent.UiToolRequest]); see [AssistantMessage.fromUi]. */
        val fromUi: Boolean = false,
    ) : AgentEvent

    /**
     * Recorded immediately before a tool call begins executing, after any required approval has
     * resolved (`RAVEN-R6.md` §2).
     *
     * On resume, a started call without a matching [ToolResult] re-runs only when its
     * [ToolReplayPolicy] is [ToolReplayPolicy.AtLeastOnce]; [ToolReplayPolicy.AtMostOnce] tools
     * run [AgentTool.recoverAfterInterrupt] or record an interrupted error instead.
     */
    public data class ToolCallStarted(
        val runId: String,
        val callId: String,
        val toolName: String,
        override val timestampMillis: Long,
    ) : AgentEvent

    /** Deferred approval request pausing a run until the person answers (`RAVEN.md` §2). */
    public data class ApprovalRequested(
        val approvalId: String,
        val runId: String,
        val callId: String,
        val toolName: String,
        val argumentsJson: String,
        val reason: String,
        val tainted: Boolean,
        override val timestampMillis: Long,
        /** Why the run paused (`RAVEN-R7.md` §§2, 4). */
        val kind: ApprovalKind = ApprovalKind.Action,
        /** Capabilities missing from the phone pool or currently set to [CapabilityGrantState.Ask]. */
        val missingCapabilities: Set<Capability> = emptySet(),
        /**
         * Up to [TaintSources.MAX_SOURCES] distinct untrusted source labels (oldest-first) explaining
         * what tainted the run before this call (`RAVEN-R7.md` §4). Empty when [tainted] is `false`
         * or when replaying legacy logs written before source attribution.
         */
        val taintSources: List<String> = emptyList(),
        /** Why this call always asks (`RAVEN-R7.md` §5), or `null`. */
        val alwaysAskCategory: AlwaysAskCategory? = null,
        /** `true` when only a biometric or screen-lock proof may approve it (`RAVEN-R7.md` §5). */
        val requiresBiometrics: Boolean = false,
    ) : AgentEvent

    /** Person's approval or denial absorbed from the inbox. */
    public data class ApprovalResolved(
        val approvalId: String,
        val callId: String,
        val approved: Boolean,
        val note: String? = null,
        override val timestampMillis: Long,
    ) : AgentEvent

    /**
     * Capability grant recorded when an approval authorizes [capability] with [duration]
     * (`RAVEN-R7.md` §2).
     *
     * [GrantDuration.ForThisTask] entries are scoped to [runId] so they survive crash and resume,
     * and expire automatically when the run finishes, stops, or fails.
     */
    public data class CapabilityGranted(
        val runId: String,
        val capability: Capability,
        val duration: GrantDuration,
        override val timestampMillis: Long,
    ) : AgentEvent

    /** Result of executing a tool call (or validation/denial error returned to the model). */
    public data class ToolResult(
        val runId: String,
        val callId: String,
        val toolName: String,
        val output: String,
        val isError: Boolean,
        val provenance: Provenance,
        override val timestampMillis: Long,
        /**
         * Optional normalized untrusted source label (for example `"file:memory/clip.md"` or
         * `"web:example.com"`) for provenance attribution (`RAVEN-R7.md` §4).
         */
        val source: String? = null,
        /**
         * Sensitive tokens hidden by [SensitiveContentFilter] from an untrusted tool result
         * (`RAVEN-R8.md` §2.1).
         */
        val hiddenItems: List<HiddenItem> = emptyList(),
    ) : AgentEvent

    /** Privacy receipt recording exact redacted outbound model request data. */
    public data class PrivacyReceiptRecorded(
        val receipt: PrivacyReceipt,
        override val timestampMillis: Long,
    ) : AgentEvent

    /** Marks the start of a wake-up run. */
    public data class RunStarted(
        val runId: String,
        val inboxSeqs: List<Long>,
        override val timestampMillis: Long,
    ) : AgentEvent

    /**
     * Recorded before resuming an interrupted [AgentRunStatus.Running] run after a crash or process
     * kill (`RAVEN-R6.md` §2). [attempt] is 1-based within [runId].
     */
    public data class RunResumed(
        val runId: String,
        val attempt: Int,
        override val timestampMillis: Long,
    ) : AgentEvent

    /** Marks a run cleanly paused while awaiting [approvalId]. */
    public data class RunPaused(
        val runId: String,
        val approvalId: String,
        override val timestampMillis: Long,
    ) : AgentEvent

    /** Marks a run completed cleanly with [finalText]. */
    public data class RunFinished(
        val runId: String,
        val finalText: String,
        override val timestampMillis: Long,
    ) : AgentEvent

    /**
     * Marks a run stopped by the person ([AgentRunner.stop]): it ends here and never resumes.
     * [partialText] is what the model had streamed of its reply when it was stopped.
     */
    public data class RunStopped(
        val runId: String,
        val partialText: String,
        override val timestampMillis: Long,
        /** `true` when [partialText] came from a tainted request ([AssistantMessage.tainted]). */
        val tainted: Boolean = false,
        /**
         * Up to [TaintSources.MAX_SOURCES] distinct taint source labels (oldest-first) that
         * tainted the stopped request when [tainted] is `true` (`RAVEN-R7.md` §4).
         */
        val taintSources: List<String> = emptyList(),
    ) : AgentEvent

    /**
     * The person started fresh ([AgentRunner.startFresh]): no model request reaches back past this
     * point, so what came before (and its taint) is out of the model's sight. The log keeps it.
     */
    public data class ContextCleared(override val timestampMillis: Long) : AgentEvent

    /** Marks a run failed with [message]; [kind] says why when the model call failed. */
    public data class RunFailed(
        val runId: String,
        val message: String,
        override val timestampMillis: Long,
        val kind: ModelErrorKind? = null,
    ) : AgentEvent

    /** System or timer note appended to the conversation timeline. */
    public data class SystemNote(
        val id: String,
        val text: String,
        val provenance: Provenance = Provenance.Trusted,
        override val timestampMillis: Long,
        /**
         * Optional normalized untrusted source label (for example `"timer:Stretch"`) for
         * provenance attribution (`RAVEN-R7.md` §4).
         */
        val source: String? = null,
        /**
         * Sensitive tokens hidden by [SensitiveContentFilter] from a tainted timer payload
         * (`RAVEN-R8.md` §2.1).
         */
        val hiddenItems: List<HiddenItem> = emptyList(),
    ) : AgentEvent
}

/** One persisted [AgentEvent] tagged with its monotonically increasing sequence number [seq]. */
public data class AgentEventEntry(
    val seq: Long,
    val event: AgentEvent,
)

/** Durable append-only log storing an agent's complete history (`RAVEN.md` §2). */
public interface AgentEventLog : Closeable {
    /** Appends [event] durably and returns its monotonically increasing sequence number (1-based). */
    public fun append(event: AgentEvent): Long

    /** Returns every entry with `seq > afterSeq` in sequence order. */
    public fun readFrom(afterSeq: Long = 0L): List<AgentEventEntry>

    /** Returns the highest appended sequence number, or `0L` if the log is empty. */
    public fun lastSeq(): Long

    override fun close() {}
}

/** Pure in-memory [AgentEventLog] for fast JVM tests. */
public class InMemoryAgentEventLog : AgentEventLog {
    private val lock = Any()
    private val entries = ArrayList<AgentEventEntry>()
    private var nextSeq = 1L

    override fun append(event: AgentEvent): Long =
        synchronized(lock) {
            val seq = nextSeq++
            entries += AgentEventEntry(seq, event)
            seq
        }

    override fun readFrom(afterSeq: Long): List<AgentEventEntry> =
        synchronized(lock) {
            if (afterSeq <= 0L) entries.toList() else entries.filter { it.seq > afterSeq }
        }

    override fun lastSeq(): Long = synchronized(lock) { nextSeq - 1L }
}

/**
 * Crash-safe CRC32-framed binary WAL [AgentEventLog] stored in a single file (`RAVEN.md` §2).
 *
 * Frame layout (big-endian):
 * - Header (file start, 8 bytes): magic `"CALG"` (4 bytes) + format version `1` (4 bytes).
 * - Each record: `seq: Long (8)` + `payloadLength: Int (4)` + `crc32: Int (4)` + `payload: ByteArray`.
 *
 * On open, any partial or CRC-mismatched trailing record left by a mid-write crash or power loss is
 * cleanly truncated while preserving every previously committed record.
 */
public class FileAgentEventLog(
    /** Backing WAL file (created automatically with parent directories if missing). */
    public val file: File,
    private val fsync: Boolean = true,
) : AgentEventLog {
    private val lock = Any()
    private var raf: RandomAccessFile
    private var cachedLastSeq: Long = 0L
    private var closed: Boolean = false

    init {
        file.parentFile?.mkdirs()
        raf = RandomAccessFile(file, "rw")
        recoverOrInitLocked()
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
            // Torn initial header: reset cleanly.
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
                throw IllegalStateException("Corrupt agent log header in ${file.name}")
            }
        }
        val version = buf.getInt()
        if (version != FORMAT_VERSION) {
            throw IllegalStateException("Unsupported agent log version $version in ${file.name}")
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
            if (computeCrc32(seq, payload) != expectedCrc) break
            lastSeq = seq
            validOffset += RECORD_HEADER_SIZE + payloadLen
        }

        if (validOffset < len) {
            // Truncate torn tail left by a process kill / crash.
            raf.setLength(validOffset)
            if (fsync) raf.channel.force(true)
        }
        raf.seek(validOffset)
        cachedLastSeq = lastSeq
    }

    override fun append(event: AgentEvent): Long =
        synchronized(lock) {
            check(!closed) { "FileAgentEventLog is closed" }
            val seq = cachedLastSeq + 1L
            val payload = AgentJsonCodec.encodeEvent(event).toByteArray(Charsets.UTF_8)
            require(payload.size <= MAX_RECORD_BYTES) {
                "AgentEvent payload exceeds max record size (${payload.size} > $MAX_RECORD_BYTES)"
            }
            val crc = computeCrc32(seq, payload)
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

    override fun readFrom(afterSeq: Long): List<AgentEventEntry> =
        synchronized(lock) {
            check(!closed) { "FileAgentEventLog is closed" }
            val out = ArrayList<AgentEventEntry>()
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
                if (computeCrc32(seq, payload) != expectedCrc) break
                if (seq > afterSeq) {
                    val event = AgentJsonCodec.decodeEvent(payload.toString(Charsets.UTF_8))
                    out += AgentEventEntry(seq, event)
                }
                offset += RECORD_HEADER_SIZE + payloadLen
            }
            out
        }

    override fun lastSeq(): Long = synchronized(lock) { cachedLastSeq }

    override fun close() {
        synchronized(lock) {
            if (!closed) {
                closed = true
                raf.close()
            }
        }
    }

    internal companion object {
        private val MAGIC = byteArrayOf('C'.code.toByte(), 'A'.code.toByte(), 'L'.code.toByte(), 'G'.code.toByte())
        private const val FORMAT_VERSION = 1
        private const val HEADER_SIZE = 8
        private const val RECORD_HEADER_SIZE = 16
        private const val MAX_RECORD_BYTES = 16 * 1024 * 1024

        fun computeCrc32(seq: Long, payload: ByteArray): Int {
            val crc = CRC32()
            val seqBytes = ByteBuffer.allocate(8).putLong(seq).array()
            crc.update(seqBytes)
            crc.update(payload)
            return crc.value.toInt()
        }
    }
}

/** Reflection-free JSON codec for [AgentEvent] and [InboxEvent] built on `crow-schema`'s [JsonParser]. */
internal object AgentJsonCodec {
    fun obj(vararg pairs: Pair<String, JsonValue>): JsonValue.Obj =
        JsonValue.Obj(linkedMapOf(*pairs))

    fun str(v: String): JsonValue.Str = JsonValue.Str(v)

    fun strOrNull(v: String?): JsonValue = if (v == null) JsonValue.Null else JsonValue.Str(v)

    fun num(v: Long): JsonValue.Number = JsonValue.Number(v.toString())

    fun bool(v: Boolean): JsonValue.Bool = JsonValue.Bool(v)

    fun arr(items: List<JsonValue>): JsonValue.Arr = JsonValue.Arr(items)

    fun encodeToolCall(tc: ModelToolCall): JsonValue.Obj =
        obj("id" to str(tc.id), "name" to str(tc.name), "argumentsJson" to str(tc.argumentsJson))

    fun decodeToolCall(o: JsonValue.Obj): ModelToolCall =
        ModelToolCall(
            id = o.reqString("id"),
            name = o.reqString("name"),
            argumentsJson = o.reqString("argumentsJson"),
        )

    fun encodeHiddenItems(items: List<HiddenItem>): JsonValue.Arr =
        arr(items.map { obj("kind" to str(it.kind.name), "count" to num(it.count.toLong())) })

    fun decodeHiddenItems(o: JsonValue.Obj, key: String = "hiddenItems"): List<HiddenItem> =
        o.optArray(key)
            .orEmpty()
            .mapNotNull { elem ->
                val itemObj = elem as? JsonValue.Obj ?: return@mapNotNull null
                val kindName = itemObj.optString("kind") ?: return@mapNotNull null
                val kind = HiddenItemKind.entries.firstOrNull { it.name == kindName } ?: return@mapNotNull null
                val count = itemObj.optLong("count")?.toInt() ?: return@mapNotNull null
                if (count > 0) HiddenItem(kind, count) else null
            }

    fun encodeImages(images: List<AgentImage>): JsonValue.Arr =
        arr(images.map { obj("path" to str(it.path), "type" to str(it.mimeType)) })

    /** The pictures in [o]; an entry this version can't read is skipped, not the whole message. */
    fun decodeImages(o: JsonValue.Obj): List<AgentImage> =
        o.optArray("images").orEmpty().mapNotNull { elem ->
            val image = elem as? JsonValue.Obj ?: return@mapNotNull null
            val path = image.optString("path")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val type = image.optString("type")?.takeIf { it.startsWith("image/") } ?: return@mapNotNull null
            AgentImage(path, type)
        }

    fun encodeReceipt(r: PrivacyReceipt): JsonValue.Obj =
        obj(
            "runId" to str(r.runId),
            "provider" to str(r.provider),
            "model" to str(r.model),
            "destination" to str(r.destination),
            "requestPayloadRedacted" to str(r.requestPayloadRedacted),
            "substitutedSecrets" to arr(r.substitutedSecrets.map(::str)),
            "timestampMillis" to num(r.timestampMillis),
            "turnIndex" to num(r.turnIndex.toLong()),
            "payloadBytes" to num(r.payloadBytes.toLong()),
            "hiddenItems" to encodeHiddenItems(r.hiddenItems),
        )

    fun decodeReceipt(o: JsonValue.Obj): PrivacyReceipt {
        val payload = o.reqString("requestPayloadRedacted")
        return PrivacyReceipt(
            runId = o.reqString("runId"),
            provider = o.reqString("provider"),
            model = o.reqString("model"),
            destination = o.reqString("destination"),
            requestPayloadRedacted = payload,
            substitutedSecrets =
                o.reqArray("substitutedSecrets").map { elem ->
                    (elem as? JsonValue.Str)?.value
                        ?: throw IllegalStateException("Expected string in substitutedSecrets")
                },
            timestampMillis = o.reqLong("timestampMillis"),
            turnIndex = o.optLong("turnIndex")?.toInt() ?: 0,
            payloadBytes =
                o.optLong("payloadBytes")?.toInt() ?: payload.toByteArray(Charsets.UTF_8).size,
            hiddenItems = decodeHiddenItems(o),
        )
    }

    fun encodeEvent(event: AgentEvent): String {
        val json =
            when (event) {
                is AgentEvent.UserMessage ->
                    obj(
                        *listOfNotNull(
                                "type" to str("user_message"),
                                "id" to str(event.id),
                                "text" to str(event.text),
                                "provenance" to str(event.provenance.name),
                                "source" to strOrNull(event.source),
                                "hiddenItems" to encodeHiddenItems(event.hiddenItems),
                                event.hopCount
                                    .takeIf { it > 0 }
                                    ?.let { "hopCount" to num(it.toLong()) },
                                event.images
                                    .takeIf { it.isNotEmpty() }
                                    ?.let { "images" to encodeImages(it) },
                                "ts" to num(event.timestampMillis),
                            )
                            .toTypedArray()
                    )
                is AgentEvent.AssistantMessage ->
                    obj(
                        "type" to str("assistant_message"),
                        "runId" to str(event.runId),
                        "text" to str(event.text),
                        "reasoning" to str(event.reasoning),
                        "toolCalls" to arr(event.toolCalls.map(::encodeToolCall)),
                        "reasoningDetails" to strOrNull(event.reasoningDetailsJson),
                        "tainted" to bool(event.tainted),
                        "taintSources" to arr(event.taintSources.map(::str)),
                        "ts" to num(event.timestampMillis),
                        // Omitted when false so logs without card taps stay byte-identical.
                        *listOfNotNull(event.fromUi.takeIf { it }?.let { "fromUi" to bool(true) }).toTypedArray(),
                    )
                is AgentEvent.UiToolRequested ->
                    obj(
                        "type" to str("ui_tool_requested"),
                        "runId" to str(event.runId),
                        "id" to str(event.id),
                        "toolName" to str(event.toolName),
                        "argumentsJson" to str(event.argumentsJson),
                        "tainted" to bool(event.tainted),
                        "taintSources" to arr(event.taintSources.map(::str)),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.ToolCallRequested ->
                    obj(
                        "type" to str("tool_call_requested"),
                        "runId" to str(event.runId),
                        "callId" to str(event.callId),
                        "toolName" to str(event.toolName),
                        "argumentsJson" to str(event.argumentsJson),
                        "tainted" to bool(event.tainted),
                        "ts" to num(event.timestampMillis),
                        *listOfNotNull(event.fromUi.takeIf { it }?.let { "fromUi" to bool(true) }).toTypedArray(),
                    )
                is AgentEvent.ToolCallStarted ->
                    obj(
                        "type" to str("tool_call_started"),
                        "runId" to str(event.runId),
                        "callId" to str(event.callId),
                        "toolName" to str(event.toolName),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.ApprovalRequested ->
                    obj(
                        "type" to str("approval_requested"),
                        "approvalId" to str(event.approvalId),
                        "runId" to str(event.runId),
                        "callId" to str(event.callId),
                        "toolName" to str(event.toolName),
                        "argumentsJson" to str(event.argumentsJson),
                        "reason" to str(event.reason),
                        "tainted" to bool(event.tainted),
                        "kind" to str(event.kind.name),
                        "missingCapabilities" to arr(event.missingCapabilities.map { str(it.name) }),
                        "taintSources" to arr(event.taintSources.map(::str)),
                        "alwaysAskCategory" to strOrNull(event.alwaysAskCategory?.name),
                        "requiresBiometrics" to bool(event.requiresBiometrics),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.ApprovalResolved ->
                    obj(
                        "type" to str("approval_resolved"),
                        "approvalId" to str(event.approvalId),
                        "callId" to str(event.callId),
                        "approved" to bool(event.approved),
                        "note" to strOrNull(event.note),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.CapabilityGranted ->
                    obj(
                        "type" to str("capability_granted"),
                        "runId" to str(event.runId),
                        "capability" to str(event.capability.name),
                        "duration" to str(event.duration.name),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.ToolResult ->
                    obj(
                        "type" to str("tool_result"),
                        "runId" to str(event.runId),
                        "callId" to str(event.callId),
                        "toolName" to str(event.toolName),
                        "output" to str(event.output),
                        "isError" to bool(event.isError),
                        "provenance" to str(event.provenance.name),
                        "source" to strOrNull(event.source),
                        "hiddenItems" to encodeHiddenItems(event.hiddenItems),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.PrivacyReceiptRecorded ->
                    obj(
                        "type" to str("privacy_receipt"),
                        "receipt" to encodeReceipt(event.receipt),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.RunStarted ->
                    obj(
                        "type" to str("run_started"),
                        "runId" to str(event.runId),
                        "inboxSeqs" to arr(event.inboxSeqs.map(::num)),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.RunResumed ->
                    obj(
                        "type" to str("run_resumed"),
                        "runId" to str(event.runId),
                        "attempt" to num(event.attempt.toLong()),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.RunPaused ->
                    obj(
                        "type" to str("run_paused"),
                        "runId" to str(event.runId),
                        "approvalId" to str(event.approvalId),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.RunFinished ->
                    obj(
                        "type" to str("run_finished"),
                        "runId" to str(event.runId),
                        "finalText" to str(event.finalText),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.RunStopped ->
                    obj(
                        "type" to str("run_stopped"),
                        "runId" to str(event.runId),
                        "partialText" to str(event.partialText),
                        "tainted" to bool(event.tainted),
                        "taintSources" to arr(event.taintSources.map(::str)),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.ContextCleared ->
                    obj("type" to str("context_cleared"), "ts" to num(event.timestampMillis))
                is AgentEvent.RunFailed ->
                    obj(
                        "type" to str("run_failed"),
                        "runId" to str(event.runId),
                        "message" to str(event.message),
                        "kind" to strOrNull(event.kind?.name),
                        "ts" to num(event.timestampMillis),
                    )
                is AgentEvent.SystemNote ->
                    obj(
                        "type" to str("system_note"),
                        "id" to str(event.id),
                        "text" to str(event.text),
                        "provenance" to str(event.provenance.name),
                        "source" to strOrNull(event.source),
                        "hiddenItems" to encodeHiddenItems(event.hiddenItems),
                        "ts" to num(event.timestampMillis),
                    )
            }
        return json.toJsonString()
    }

    fun decodeEvent(raw: String): AgentEvent {
        val o = parseObject(raw)
        val ts = o.reqLong("ts")
        return when (val type = o.reqString("type")) {
            "user_message" ->
                AgentEvent.UserMessage(
                    id = o.reqString("id"),
                    text = o.reqString("text"),
                    provenance = Provenance.valueOf(o.reqString("provenance")),
                    timestampMillis = ts,
                    source = o.optString("source"),
                    hiddenItems = decodeHiddenItems(o),
                    hopCount =
                        o.optLong("hopCount")?.toInt()?.also {
                            check(it >= 0) { "Negative hopCount: $it" }
                        } ?: 0,
                    images = decodeImages(o),
                )
            "assistant_message" ->
                AgentEvent.AssistantMessage(
                    runId = o.reqString("runId"),
                    text = o.reqString("text"),
                    reasoning = o.optString("reasoning") ?: "",
                    toolCalls =
                        o.reqArray("toolCalls").map { elem ->
                            val tcObj =
                                elem as? JsonValue.Obj
                                    ?: throw IllegalStateException("Expected object in toolCalls")
                            decodeToolCall(tcObj)
                        },
                    timestampMillis = ts,
                    reasoningDetailsJson = o.optString("reasoningDetails"),
                    // Written before taint was recorded per reply: assume the worst.
                    tainted = o.optBool("tainted") ?: true,
                    taintSources = o.optStringList("taintSources"),
                    fromUi = o.optBool("fromUi") ?: false,
                )
            "ui_tool_requested" ->
                AgentEvent.UiToolRequested(
                    runId = o.reqString("runId"),
                    id = o.reqString("id"),
                    toolName = o.reqString("toolName"),
                    argumentsJson = o.reqString("argumentsJson"),
                    tainted = o.reqBool("tainted"),
                    taintSources = o.optStringList("taintSources"),
                    timestampMillis = ts,
                )
            "tool_call_requested" ->
                AgentEvent.ToolCallRequested(
                    runId = o.reqString("runId"),
                    callId = o.reqString("callId"),
                    toolName = o.reqString("toolName"),
                    argumentsJson = o.reqString("argumentsJson"),
                    tainted = o.reqBool("tainted"),
                    timestampMillis = ts,
                    fromUi = o.optBool("fromUi") ?: false,
                )
            "tool_call_started" ->
                AgentEvent.ToolCallStarted(
                    runId = o.reqString("runId"),
                    callId = o.reqString("callId"),
                    toolName = o.reqString("toolName"),
                    timestampMillis = ts,
                )
            "approval_requested" ->
                AgentEvent.ApprovalRequested(
                    approvalId = o.reqString("approvalId"),
                    runId = o.reqString("runId"),
                    callId = o.reqString("callId"),
                    toolName = o.reqString("toolName"),
                    argumentsJson = o.reqString("argumentsJson"),
                    reason = o.reqString("reason"),
                    tainted = o.reqBool("tainted"),
                    timestampMillis = ts,
                    kind =
                        o.optString("kind")?.let { name ->
                            ApprovalKind.entries.firstOrNull { it.name == name }
                        } ?: ApprovalKind.Action,
                    missingCapabilities =
                        o.optArray("missingCapabilities")
                            .orEmpty()
                            .mapNotNull { elem ->
                                val name = (elem as? JsonValue.Str)?.value ?: return@mapNotNull null
                                Capability.entries.firstOrNull { it.name == name }
                            }
                            .toCollection(LinkedHashSet()),
                    taintSources = o.optStringList("taintSources"),
                    alwaysAskCategory =
                        o.optString("alwaysAskCategory")?.let { name ->
                            AlwaysAskCategory.entries.firstOrNull { it.name == name }
                        },
                    requiresBiometrics = o.optBool("requiresBiometrics") ?: false,
                )
            "approval_resolved" ->
                AgentEvent.ApprovalResolved(
                    approvalId = o.reqString("approvalId"),
                    callId = o.reqString("callId"),
                    approved = o.reqBool("approved"),
                    note = o.optString("note"),
                    timestampMillis = ts,
                )
            "capability_granted" ->
                AgentEvent.CapabilityGranted(
                    runId = o.reqString("runId"),
                    capability = Capability.valueOf(o.reqString("capability")),
                    duration = GrantDuration.valueOf(o.reqString("duration")),
                    timestampMillis = ts,
                )
            "tool_result" ->
                AgentEvent.ToolResult(
                    runId = o.reqString("runId"),
                    callId = o.reqString("callId"),
                    toolName = o.reqString("toolName"),
                    output = o.reqString("output"),
                    isError = o.reqBool("isError"),
                    provenance = Provenance.valueOf(o.reqString("provenance")),
                    timestampMillis = ts,
                    source = o.optString("source"),
                    hiddenItems = decodeHiddenItems(o),
                )
            "privacy_receipt" ->
                AgentEvent.PrivacyReceiptRecorded(
                    receipt = decodeReceipt(o.reqObject("receipt")),
                    timestampMillis = ts,
                )
            "run_started" ->
                AgentEvent.RunStarted(
                    runId = o.reqString("runId"),
                    inboxSeqs =
                        o.reqArray("inboxSeqs").map { elem ->
                            (elem as? JsonValue.Number)?.asLongOrNull()
                                ?: throw IllegalStateException("Expected long in inboxSeqs")
                        },
                    timestampMillis = ts,
                )
            "run_resumed" ->
                AgentEvent.RunResumed(
                    runId = o.reqString("runId"),
                    attempt = o.reqLong("attempt").toInt(),
                    timestampMillis = ts,
                )
            "run_paused" ->
                AgentEvent.RunPaused(
                    runId = o.reqString("runId"),
                    approvalId = o.reqString("approvalId"),
                    timestampMillis = ts,
                )
            "run_finished" ->
                AgentEvent.RunFinished(
                    runId = o.reqString("runId"),
                    finalText = o.reqString("finalText"),
                    timestampMillis = ts,
                )
            "run_stopped" ->
                AgentEvent.RunStopped(
                    runId = o.reqString("runId"),
                    partialText = o.reqString("partialText"),
                    timestampMillis = ts,
                    tainted = o.optBool("tainted") ?: true,
                    taintSources = o.optStringList("taintSources"),
                )
            "context_cleared" -> AgentEvent.ContextCleared(ts)
            "run_failed" ->
                AgentEvent.RunFailed(
                    runId = o.reqString("runId"),
                    message = o.reqString("message"),
                    timestampMillis = ts,
                    // A kind this version doesn't know reads as unknown, not as a corrupt log.
                    kind = o.optString("kind")?.let { name -> ModelErrorKind.entries.firstOrNull { it.name == name } },
                )
            "system_note" ->
                AgentEvent.SystemNote(
                    id = o.reqString("id"),
                    text = o.reqString("text"),
                    provenance = Provenance.valueOf(o.reqString("provenance")),
                    timestampMillis = ts,
                    source = o.optString("source"),
                    hiddenItems = decodeHiddenItems(o),
                )
            else -> throw IllegalStateException("Unknown AgentEvent type: '$type'")
        }
    }

    fun parseObject(raw: String): JsonValue.Obj {
        val parsed = JsonParser.parse(raw)
        if (parsed !is ParseResult.Success) {
            throw IllegalStateException("Corrupt JSON record: ${parsed.formatErrors()}")
        }
        return parsed.value as? JsonValue.Obj
            ?: throw IllegalStateException("Expected JSON object")
    }

    fun JsonValue.Obj.reqString(key: String): String =
        (fields[key] as? JsonValue.Str)?.value
            ?: throw IllegalStateException("Missing string field '$key'")

    fun JsonValue.Obj.optString(key: String): String? =
        when (val v = fields[key]) {
            null, JsonValue.Null -> null
            is JsonValue.Str -> v.value
            else -> throw IllegalStateException("Field '$key' is not string/null")
        }

    fun JsonValue.Obj.reqLong(key: String): Long =
        (fields[key] as? JsonValue.Number)?.asLongOrNull()
            ?: throw IllegalStateException("Missing long field '$key'")

    fun JsonValue.Obj.optLong(key: String): Long? =
        when (val v = fields[key]) {
            null, JsonValue.Null -> null
            is JsonValue.Number ->
                v.asLongOrNull() ?: throw IllegalStateException("Field '$key' is not an integer")
            else -> throw IllegalStateException("Field '$key' is not number/null")
        }

    fun JsonValue.Obj.optBool(key: String): Boolean? =
        when (val v = fields[key]) {
            null, JsonValue.Null -> null
            is JsonValue.Bool -> v.value
            else -> throw IllegalStateException("Field '$key' is not boolean/null")
        }

    fun JsonValue.Obj.reqBool(key: String): Boolean =
        (fields[key] as? JsonValue.Bool)?.value
            ?: throw IllegalStateException("Missing bool field '$key'")

    fun JsonValue.Obj.reqArray(key: String): List<JsonValue> =
        (fields[key] as? JsonValue.Arr)?.elements
            ?: throw IllegalStateException("Missing array field '$key'")

    fun JsonValue.Obj.optArray(key: String): List<JsonValue>? =
        when (val v = fields[key]) {
            null, JsonValue.Null -> null
            is JsonValue.Arr -> v.elements
            else -> throw IllegalStateException("Field '$key' is not array/null")
        }

    fun JsonValue.Obj.optStringList(key: String): List<String> =
        optArray(key)
            .orEmpty()
            .mapNotNull { elem -> (elem as? JsonValue.Str)?.value }

    fun JsonValue.Obj.reqObject(key: String): JsonValue.Obj =
        (fields[key] as? JsonValue.Obj)
            ?: throw IllegalStateException("Missing object field '$key'")
}
