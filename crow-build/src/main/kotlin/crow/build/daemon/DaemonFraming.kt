package crow.build.daemon

import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel

/**
 * Single 9-byte big-endian envelope frame multiplexed over the unified `crow-daemon` v1 transport
 * (`BUILD.md`):
 * ```text
 * [u32be payloadLen][u8 channelKind][u32be streamId][payloadBytes]
 * ```
 */
public data class DaemonFrame(
    public val channelKind: Int,
    public val streamId: Int,
    public val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is DaemonFrame &&
            channelKind == other.channelKind &&
            streamId == other.streamId &&
            payload.contentEquals(other.payload)

    override fun hashCode(): Int {
        var h = channelKind
        h = 31 * h + streamId
        h = 31 * h + payload.contentHashCode()
        return h
    }
}

/**
 * Wire framing codec for `crow-daemon` v1 (`ch=0 HELLO`, `ch=1 RPC`, `ch=3 LSP`, `ch=4 MCP`;
 * channel `2` is retired from `DS-34` and never reused on protocol v1).
 */
public object DaemonFraming {
    public const val PROTOCOL_VERSION: Int = 1
    public const val HEADER_BYTES: Int = 9
    public const val MAX_PAYLOAD_BYTES: Int = 64 * 1024 * 1024

    public const val CHANNEL_HELLO: Int = 0
    public const val CHANNEL_RPC: Int = 1
    // Channel 2 (formerly CHANNEL_LIVE_BINARY) was removed in DS-34 and stays retired on v1.
    /** Raw UTF-8 LSP JSON-RPC 2.0 session channel (`DS-35`). */
    public const val CHANNEL_LSP: Int = 3
    /** Raw UTF-8 MCP JSON-RPC 2.0 session channel (`DS-35`). */
    public const val CHANNEL_MCP: Int = 4

    /** Stream ID carrying a complete UTF-8 JSON-RPC message on [CHANNEL_LSP] or [CHANNEL_MCP]. */
    public const val STREAM_SESSION_DATA: Int = 0
    /** Stream ID carrying a 4-byte big-endian exit code when a protocol session ends cleanly. */
    public const val STREAM_SESSION_EXIT: Int = 1
    /**
     * Stream ID sent by `crow-daemon` to attached LSP/MCP proxies before an idle shutdown so they
     * park instead of reconnecting immediately (`AGENTIC-CLOUD.md §5.4`).
     */
    public const val STREAM_SESSION_IDLE: Int = 2

    /** Encodes a clean protocol-session exit payload: `[u32be exitCode]`. */
    public fun encodeSessionExitPayload(exitCode: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(exitCode).array()

    /** Decodes a protocol-session exit payload into `exitCode`. */
    public fun decodeSessionExitPayload(payload: ByteArray): Int {
        require(payload.size >= 4) { "Truncated session-exit payload (${payload.size} B)" }
        return ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).int
    }

    /** Encodes a `HELLO` client payload: `[u32be protocolVersion][utf8 token]`. */
    public fun encodeHelloPayload(
        token: String,
        protocolVersion: Int = PROTOCOL_VERSION,
    ): ByteArray {
        val tokBytes = token.encodeToByteArray()
        val buf = ByteBuffer.allocate(4 + tokBytes.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(protocolVersion)
        buf.put(tokBytes)
        return buf.array()
    }

    /** Decodes a `HELLO` client payload into `(protocolVersion, token)`. */
    public fun decodeHelloPayload(payload: ByteArray): Pair<Int, String> {
        require(payload.size >= 4) { "Truncated HELLO payload (${payload.size} B)" }
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val ver = buf.int
        val tok =
            if (payload.size > 4) payload.copyOfRange(4, payload.size).decodeToString() else ""
        return ver to tok
    }

    /** Encodes a `HELLO_OK` server payload: `[u32be protocolVersion]`. */
    public fun encodeHelloOkPayload(protocolVersion: Int = PROTOCOL_VERSION): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(protocolVersion).array()

    /** Decodes a `HELLO_OK` server payload into `protocolVersion`. */
    public fun decodeHelloOkPayload(payload: ByteArray): Int {
        require(payload.size >= 4) { "Truncated HELLO_OK payload (${payload.size} B)" }
        return ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).int
    }

    /** Writes [frame] using the 9-byte big-endian envelope onto [channel]. */
    public fun writeFrame(channel: WritableByteChannel, frame: DaemonFrame) {
        val payload = frame.payload
        require(payload.size <= MAX_PAYLOAD_BYTES) {
            "Daemon frame payload exceeds 64 MiB limit (${payload.size} B)"
        }
        val header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        header.putInt(payload.size)
        header.put((frame.channelKind and 0xFF).toByte())
        header.putInt(frame.streamId)
        header.flip()
        writeFully(channel, header)
        if (payload.isNotEmpty()) {
            writeFully(channel, ByteBuffer.wrap(payload))
        }
    }

    /**
     * Reads one framed [DaemonFrame] from [channel], returning `null` on clean EOF before the
     * header starts, or throwing [EOFException] / [IllegalArgumentException] on truncated/invalid
     * data.
     */
    public fun readFrame(channel: ReadableByteChannel): DaemonFrame? =
        readFrame(channel, MAX_PAYLOAD_BYTES)

    /**
     * Reads one framed [DaemonFrame] enforcing a tighter [maxPayloadBytes] cap before allocation.
     */
    internal fun readFrame(channel: ReadableByteChannel, maxPayloadBytes: Int): DaemonFrame? {
        val limit = maxPayloadBytes.coerceIn(0, MAX_PAYLOAD_BYTES)
        val header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        while (header.position() == 0) {
            val n = channel.read(header)
            if (n < 0) return null
            if (n == 0) Thread.yield()
        }
        while (header.hasRemaining()) {
            val n = channel.read(header)
            if (n < 0) throw EOFException("Unexpected EOF inside daemon frame header")
            if (n == 0) Thread.yield()
        }
        header.flip()
        val payloadLen = header.int
        val channelKind = header.get().toInt() and 0xFF
        val streamId = header.int
        if (payloadLen < 0 || payloadLen > limit) {
            throw IllegalArgumentException(
                "Invalid daemon frame payloadLen=$payloadLen (max=$limit)"
            )
        }
        val payload = ByteArray(payloadLen)
        if (payloadLen > 0) {
            val body = ByteBuffer.wrap(payload)
            while (body.hasRemaining()) {
                val n = channel.read(body)
                if (n < 0)
                    throw EOFException(
                        "Unexpected EOF reading daemon frame payload ($payloadLen B)"
                    )
                if (n == 0) Thread.yield()
            }
        }
        return DaemonFrame(channelKind = channelKind, streamId = streamId, payload = payload)
    }

    private fun writeFully(channel: WritableByteChannel, buf: ByteBuffer) {
        while (buf.hasRemaining()) {
            if (channel.write(buf) == 0) Thread.yield()
        }
    }
}
