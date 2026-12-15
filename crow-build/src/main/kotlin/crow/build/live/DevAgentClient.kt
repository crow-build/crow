package crow.build.live

import crow.build.android.AdbDirectSocket
import crow.live.LiveProtocol
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Shared internal client for speaking binary [LiveProtocol] v2 over loopback TCP to an Android
 * app's `CrowDevAgent`. Used by both `CrowDaemonServer` and `CrowMcpServer` so framing, bounds
 * checks, event opcode validation, and clean `CMD_QUIT` teardown stay in lockstep (`DS-37`).
 */
internal object DevAgentClient {
    internal const val CONNECT_TIMEOUT_MS: Int = 3_000
    internal const val READ_TIMEOUT_MS: Int = 15_000
    internal const val SEMANTIC_ACT_TIMEOUT_MS: Int = 5 * 60_000 + 10_000
    internal const val MAX_FRAME_BYTES: Int = 32 * 1024 * 1024

    fun inspectTree(host: String, port: Int, filter: String? = null): String =
        exchange(host, port) { out, inp ->
            out.writeInt(LiveProtocol.CMD_INSPECT_TREE)
            writeOptionalUtf8(out, filter)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_INSPECT_TREE).decodeToString()
        }

    fun inspectGraph(host: String, port: Int, filter: String? = null): String =
        exchange(host, port) { out, inp ->
            out.writeInt(LiveProtocol.CMD_INSPECT_GRAPH)
            writeOptionalUtf8(out, filter)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_INSPECT_GRAPH).decodeToString()
        }

    fun hitTest(host: String, port: Int, x: Float, y: Float): String =
        exchange(host, port) { out, inp ->
            out.writeInt(LiveProtocol.CMD_HIT_TEST)
            out.writeFloat(x)
            out.writeFloat(y)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_HIT_TEST).decodeToString()
        }

    fun snapshotPng(host: String, port: Int): ByteArray = screenshot(host, port, "")

    fun screenshot(host: String, port: Int, optionsJson: String = ""): ByteArray =
        exchange(host, port) { out, inp ->
            out.writeInt(LiveProtocol.CMD_SNAPSHOT_PNG)
            val bytes = optionsJson.encodeToByteArray()
            out.writeInt(bytes.size)
            if (bytes.isNotEmpty()) out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_SNAPSHOT_OK)
        }

    fun captureTrace(host: String, port: Int, durationMs: Int): String =
        exchange(host, port) { out, inp ->
            out.writeInt(LiveProtocol.CMD_TRACE_CAPTURE)
            out.writeInt(durationMs)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_TRACE_DATA).decodeToString()
        }

    fun act(host: String, port: Int, actionJson: String): String =
        exchange(host, port) { out, inp ->
            out.writeInt(LiveProtocol.CMD_ACT)
            val bytes = actionJson.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_ACT_RESULT).decodeToString()
        }

    fun semanticSnapshot(host: String, port: Int, argsJson: String = "{}"): String =
        exchange(host, port) { out, inp ->
            out.writeInt(LiveProtocol.CMD_SEMANTIC_SNAPSHOT)
            val bytes = argsJson.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_SEMANTIC_SNAPSHOT).decodeToString()
        }

    fun semanticQuery(host: String, port: Int, argsJson: String = "{}"): String =
        exchange(host, port) { out, inp ->
            out.writeInt(LiveProtocol.CMD_SEMANTIC_QUERY)
            val bytes = argsJson.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_SEMANTIC_QUERY).decodeToString()
        }

    fun semanticAct(
        host: String,
        port: Int,
        argsJson: String,
        readTimeoutMs: Int = SEMANTIC_ACT_TIMEOUT_MS,
    ): String =
        exchange(host, port, readTimeoutMs = readTimeoutMs) { out, inp ->
            out.writeInt(LiveProtocol.CMD_SEMANTIC_ACT)
            val bytes = argsJson.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_SEMANTIC_ACT_RESULT).decodeToString()
        }

    /**
     * Direct-ADB-protocol target (`host:transport:<serial>` -> `localabstract:crow-dev:<appId>`),
     * avoiding `adb forward` completely (`AGENTIC-CLOUD.md §5.3`).
     */
    internal data class AdbTarget(
        val applicationId: String,
        val serial: String? = null,
        val env: Map<String, String>? = null,
    )

    fun inspectTree(adb: AdbTarget, filter: String? = null): String =
        exchangeAdb(adb) { out, inp ->
            out.writeInt(LiveProtocol.CMD_INSPECT_TREE)
            writeOptionalUtf8(out, filter)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_INSPECT_TREE).decodeToString()
        }

    fun inspectGraph(adb: AdbTarget, filter: String? = null): String =
        exchangeAdb(adb) { out, inp ->
            out.writeInt(LiveProtocol.CMD_INSPECT_GRAPH)
            writeOptionalUtf8(out, filter)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_INSPECT_GRAPH).decodeToString()
        }

    fun hitTest(adb: AdbTarget, x: Float, y: Float): String =
        exchangeAdb(adb) { out, inp ->
            out.writeInt(LiveProtocol.CMD_HIT_TEST)
            out.writeFloat(x)
            out.writeFloat(y)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_HIT_TEST).decodeToString()
        }

    fun screenshot(adb: AdbTarget, optionsJson: String = ""): ByteArray =
        exchangeAdb(adb) { out, inp ->
            out.writeInt(LiveProtocol.CMD_SNAPSHOT_PNG)
            val bytes = optionsJson.encodeToByteArray()
            out.writeInt(bytes.size)
            if (bytes.isNotEmpty()) out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_SNAPSHOT_OK)
        }

    fun captureTrace(adb: AdbTarget, durationMs: Int): String =
        exchangeAdb(adb) { out, inp ->
            out.writeInt(LiveProtocol.CMD_TRACE_CAPTURE)
            out.writeInt(durationMs)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_TRACE_DATA).decodeToString()
        }

    fun act(adb: AdbTarget, actionJson: String): String =
        exchangeAdb(adb) { out, inp ->
            out.writeInt(LiveProtocol.CMD_ACT)
            val bytes = actionJson.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_ACT_RESULT).decodeToString()
        }

    fun semanticSnapshot(adb: AdbTarget, argsJson: String = "{}"): String =
        exchangeAdb(adb) { out, inp ->
            out.writeInt(LiveProtocol.CMD_SEMANTIC_SNAPSHOT)
            val bytes = argsJson.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_SEMANTIC_SNAPSHOT).decodeToString()
        }

    fun semanticQuery(adb: AdbTarget, argsJson: String = "{}"): String =
        exchangeAdb(adb) { out, inp ->
            out.writeInt(LiveProtocol.CMD_SEMANTIC_QUERY)
            val bytes = argsJson.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_SEMANTIC_QUERY).decodeToString()
        }

    fun semanticAct(
        adb: AdbTarget,
        argsJson: String,
        readTimeoutMs: Int = SEMANTIC_ACT_TIMEOUT_MS,
    ): String =
        exchangeAdb(adb, readTimeoutMs = readTimeoutMs) { out, inp ->
            out.writeInt(LiveProtocol.CMD_SEMANTIC_ACT)
            val bytes = argsJson.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_SEMANTIC_ACT_RESULT).decodeToString()
        }

    private fun <T> exchangeAdb(
        adb: AdbTarget,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        block: (DataOutputStream, DataInputStream) -> T,
    ): T {
        AdbDirectSocket.openDevAgentConnection(
            applicationId = adb.applicationId,
            serial = adb.serial,
            env = adb.env,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = readTimeoutMs,
        ).use { conn ->
            val out = DataOutputStream(BufferedOutputStream(conn.output))
            val inp = DataInputStream(BufferedInputStream(conn.input))
            return try {
                block(out, inp)
            } finally {
                runCatching {
                    out.writeInt(LiveProtocol.CMD_QUIT)
                    out.flush()
                }
            }
        }
    }

    private fun <T> exchange(
        host: String,
        port: Int,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        block: (DataOutputStream, DataInputStream) -> T,
    ): T {
        Socket().use { sock ->
            try {
                sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            } catch (e: IOException) {
                throw ConnectException("Can't reach the app at $host:$port").apply { initCause(e) }
            }
            sock.tcpNoDelay = true
            sock.soTimeout = readTimeoutMs
            val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
            val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
            return try {
                block(out, inp)
            } finally {
                runCatching {
                    out.writeInt(LiveProtocol.CMD_QUIT)
                    out.flush()
                }
            }
        }
    }

    private fun writeOptionalUtf8(out: DataOutputStream, value: String?) {
        if (value.isNullOrEmpty()) {
            out.writeInt(0)
        } else {
            val bytes = value.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
        }
    }

    /**
     * Reads one `[i32be event][i32be length][bytes]` response, checking `evt == expectedEvent`
     * *before* reading `length` so a misbehaving peer cannot stall on a short reply or trigger a
     * large allocation with a bogus event opcode.
     */
    internal fun readExpectedBytes(inp: DataInputStream, expectedEvent: Int): ByteArray {
        val evt = inp.readInt()
        require(evt == expectedEvent) {
            "Unexpected LiveProtocol event $evt (expected $expectedEvent)"
        }
        val len = inp.readInt()
        require(len in 0..MAX_FRAME_BYTES) {
            "Invalid LiveProtocol frame size: $len (max $MAX_FRAME_BYTES)"
        }
        val payload = ByteArray(len)
        if (len > 0) inp.readFully(payload)
        return payload
    }
}
