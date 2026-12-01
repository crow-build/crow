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

/** Wire framing codec for `crow-daemon` v1 (`ch=0 HELLO`, `ch=1 RPC`, `ch=2 LIVE_BINARY`). */
public object DaemonFraming {
    public const val PROTOCOL_VERSION: Int = 1
    public const val HEADER_BYTES: Int = 9
    public const val MAX_PAYLOAD_BYTES: Int = 64 * 1024 * 1024

    public const val CHANNEL_HELLO: Int = 0
    public const val CHANNEL_RPC: Int = 1
    public const val CHANNEL_LIVE_BINARY: Int = 2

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
