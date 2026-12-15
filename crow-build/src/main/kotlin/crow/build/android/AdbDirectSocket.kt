package crow.build.android

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Path

/** Resolved adb server endpoint derived from `ADB_SERVER_SOCKET` / `ANDROID_ADB_SERVER_*`. */
public sealed class AdbServerEndpoint {
    public data class Tcp(public val host: String, public val port: Int) : AdbServerEndpoint() {
        override fun toString(): String = "tcp:$host:$port"
    }

    public data class LocalFilesystem(public val path: Path) : AdbServerEndpoint() {
        override fun toString(): String = "localfilesystem:$path"
    }
}

/** An authenticated, transport-selected byte stream straight to a device's `CrowDevAgent`. */
public class AdbDirectConnection internal constructor(
    public val input: InputStream,
    public val output: OutputStream,
    private val timeoutSetter: (Int) -> Unit,
    private val closeable: AutoCloseable,
) : AutoCloseable {
    /** Sets socket read timeout in milliseconds when backed by a TCP socket. */
    public fun setSoTimeout(timeoutMs: Int) {
        timeoutSetter(timeoutMs)
    }

    override fun close() {
        closeable.close()
    }
}

/** Result of probing an adb server with `host:version`. */
public data class AdbServerProbe(
    public val endpoint: AdbServerEndpoint,
    public val protocolVersion: Int,
    public val latencyMs: Long,
    public val isRemote: Boolean,
)

/**
 * Direct ADB smartsocket protocol client (`AGENTIC-CLOUD.md §5.3`).
 *
 * Connects directly to the adb server specified by `ADB_SERVER_SOCKET`,
 * `ANDROID_ADB_SERVER_ADDRESS`, and `ANDROID_ADB_SERVER_PORT` (defaulting to `127.0.0.1:5037`),
 * selects the target device via `host:transport:<serial>`, and opens
 * `localabstract:crow-dev:<applicationId>` directly over that connection — eliminating `adb
 * forward` port allocation and working seamlessly over SSH `-R` tunnels and Tailscale.
 */
public object AdbDirectSocket {
    public const val DEFAULT_ADB_HOST: String = "127.0.0.1"
    public const val DEFAULT_ADB_PORT: Int = 5037
    public const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 3_000

    /** Env variable names that control adb server routing and must be forwarded from CLI clients. */
    public val ADB_ENV_KEYS: Set<String> =
        setOf("ADB_SERVER_SOCKET", "ANDROID_ADB_SERVER_ADDRESS", "ANDROID_ADB_SERVER_PORT")

    /** Resolves the adb server endpoint from [env] (falling back to process environment). */
    public fun resolveEndpoint(env: Map<String, String>? = null): AdbServerEndpoint {
        fun lookup(key: String): String? =
            env?.get(key)?.trim()?.takeIf { it.isNotEmpty() }
                ?: System.getenv(key)?.trim()?.takeIf { it.isNotEmpty() }

        val socketSpec = lookup("ADB_SERVER_SOCKET")
        if (socketSpec != null) {
            return parseAdbServerSocket(socketSpec)
        }
        val host = lookup("ANDROID_ADB_SERVER_ADDRESS") ?: DEFAULT_ADB_HOST
        val portStr = lookup("ANDROID_ADB_SERVER_PORT")
        val port =
            if (portStr != null) {
                portStr.toIntOrNull()?.takeIf { it in 1..65535 }
                    ?: throw IllegalArgumentException(
                        "Invalid ANDROID_ADB_SERVER_PORT '$portStr' (expected 1..65535)"
                    )
            } else {
                DEFAULT_ADB_PORT
            }
        return AdbServerEndpoint.Tcp(host, port)
    }

    /** Parses an `ADB_SERVER_SOCKET` specification (`tcp:host:port`, `tcp:port`, `localfilesystem:path`). */
    public fun parseAdbServerSocket(spec: String): AdbServerEndpoint {
        val trimmed = spec.trim()
        return when {
            trimmed.startsWith("tcp:", ignoreCase = true) -> {
                val rest = trimmed.substring(4)
                if (rest.all(Char::isDigit)) {
                    val port =
                        rest.toIntOrNull()?.takeIf { it in 1..65535 }
                            ?: throw IllegalArgumentException("Invalid ADB_SERVER_SOCKET port: '$spec'")
                    AdbServerEndpoint.Tcp(DEFAULT_ADB_HOST, port)
                } else if (rest.startsWith("[")) {
                    val close = rest.indexOf(']')
                    require(close > 1 && close + 2 <= rest.length && rest[close + 1] == ':') {
                        "Invalid IPv6 ADB_SERVER_SOCKET: '$spec'"
                    }
                    val host = rest.substring(1, close)
                    val port =
                        rest.substring(close + 2).toIntOrNull()?.takeIf { it in 1..65535 }
                            ?: throw IllegalArgumentException("Invalid ADB_SERVER_SOCKET port: '$spec'")
                    AdbServerEndpoint.Tcp(host, port)
                } else {
                    val colon = rest.lastIndexOf(':')
                    if (colon < 0) {
                        AdbServerEndpoint.Tcp(rest.ifBlank { DEFAULT_ADB_HOST }, DEFAULT_ADB_PORT)
                    } else {
                        val host = rest.substring(0, colon).ifBlank { DEFAULT_ADB_HOST }
                        val port =
                            rest.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 }
                                ?: throw IllegalArgumentException("Invalid ADB_SERVER_SOCKET port: '$spec'")
                        AdbServerEndpoint.Tcp(host, port)
                    }
                }
            }
            trimmed.startsWith("localfilesystem:", ignoreCase = true) -> {
                val path = trimmed.substring("localfilesystem:".length)
                require(path.isNotBlank()) { "Empty path in ADB_SERVER_SOCKET: '$spec'" }
                AdbServerEndpoint.LocalFilesystem(Path.of(path))
            }
            else ->
                throw IllegalArgumentException(
                    "Unsupported ADB_SERVER_SOCKET '$spec' (expected tcp:<host>:<port> or localfilesystem:<path>)"
                )
        }
    }

    /** Returns `true` when [endpoint] points to a non-default / remote adb server. */
    public fun isRemoteEndpoint(endpoint: AdbServerEndpoint, env: Map<String, String>? = null): Boolean {
        val explicitSocket =
            env?.get("ADB_SERVER_SOCKET")?.isNotBlank() == true ||
                System.getenv("ADB_SERVER_SOCKET")?.isNotBlank() == true
        return when (endpoint) {
            is AdbServerEndpoint.LocalFilesystem -> true
            is AdbServerEndpoint.Tcp -> {
                val isLoopback =
                    endpoint.host == "127.0.0.1" ||
                        endpoint.host.equals("localhost", ignoreCase = true) ||
                        endpoint.host == "::1"
                !isLoopback || endpoint.port != DEFAULT_ADB_PORT || explicitSocket
            }
        }
    }

    /**
     * Opens a direct stream to `localabstract:crow-dev:<applicationId>` on [serial] (or the sole
     * connected device when [serial] is null/blank) through adb's own protocol without `adb forward`.
     */
    public fun openDevAgentConnection(
        applicationId: String,
        serial: String? = null,
        env: Map<String, String>? = null,
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = 15_000,
    ): AdbDirectConnection {
        validateAdbApplicationId(applicationId)
        val endpoint = resolveEndpoint(env)
        val conn = connectRaw(endpoint, connectTimeoutMs, readTimeoutMs)
        try {
            val inp = DataInputStream(conn.input)
            val transportCmd =
                if (!serial.isNullOrBlank()) "host:transport:$serial" else "host:transport-any"
            writeAdbFrame(conn.output, transportCmd)
            expectOkay(inp, transportCmd)

            val serviceCmd = "localabstract:crow-dev:$applicationId"
            writeAdbFrame(conn.output, serviceCmd)
            expectOkay(inp, serviceCmd)

            return conn
        } catch (t: Throwable) {
            runCatching { conn.close() }
            throw t
        }
    }

    /**
     * Opens a TCP [Socket] wired straight to `localabstract:crow-dev:<applicationId>` when the adb
     * server is TCP-backed (the standard case for local, SSH `-R`, and Tailscale routes).
     */
    public fun openDevAgentTcpSocket(
        applicationId: String,
        serial: String? = null,
        env: Map<String, String>? = null,
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = 15_000,
    ): Socket {
        validateAdbApplicationId(applicationId)
        val endpoint = resolveEndpoint(env)
        require(endpoint is AdbServerEndpoint.Tcp) {
            "Expected TCP ADB server endpoint for Socket connection, got $endpoint"
        }
        val sock = Socket()
        try {
            sock.connect(InetSocketAddress(endpoint.host, endpoint.port), connectTimeoutMs)
            sock.tcpNoDelay = true
            sock.soTimeout = readTimeoutMs
            val out = sock.getOutputStream()
            val inp = DataInputStream(sock.getInputStream())
            val transportCmd =
                if (!serial.isNullOrBlank()) "host:transport:$serial" else "host:transport-any"
            writeAdbFrame(out, transportCmd)
            expectOkay(inp, transportCmd)
            val serviceCmd = "localabstract:crow-dev:$applicationId"
            writeAdbFrame(out, serviceCmd)
            expectOkay(inp, serviceCmd)
            return sock
        } catch (t: Throwable) {
            runCatching { sock.close() }
            throw t
        }
    }

    /** Probes the configured adb server (`host:version`) and returns protocol version + RTT ms. */
    public fun probeServer(
        env: Map<String, String>? = null,
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    ): AdbServerProbe {
        val endpoint = resolveEndpoint(env)
        val startNs = System.nanoTime()
        connectRaw(endpoint, connectTimeoutMs, 3_000).use { conn ->
            val inp = DataInputStream(conn.input)
            writeAdbFrame(conn.output, "host:version")
            expectOkay(inp, "host:version")
            val payload = readAdbLengthPrefixedString(inp)
            val version =
                payload.trim().toIntOrNull(16)
                    ?: throw IOException("Malformed adb host:version reply: '$payload'")
            val latencyMs = maxOf(0L, (System.nanoTime() - startNs) / 1_000_000L)
            return AdbServerProbe(
                endpoint = endpoint,
                protocolVersion = version,
                latencyMs = latencyMs,
                isRemote = isRemoteEndpoint(endpoint, env),
            )
        }
    }

    /** Encodes one ADB 4-hex-length-prefixed command frame (e.g. `000chost:version`). */
    internal fun encodeAdbFrame(command: String): ByteArray {
        val body = command.encodeToByteArray()
        require(body.size <= 0xFFFF) { "ADB command exceeds 64 KiB: ${body.size}" }
        val header = "%04x".format(body.size).encodeToByteArray()
        return header + body
    }

    internal fun writeAdbFrame(out: OutputStream, command: String) {
        out.write(encodeAdbFrame(command))
        out.flush()
    }

    internal fun expectOkay(inp: DataInputStream, command: String) {
        val status = ByteArray(4)
        inp.readFully(status)
        val tag = status.decodeToString()
        when (tag) {
            "OKAY" -> return
            "FAIL" -> {
                val reason = readAdbLengthPrefixedString(inp)
                throw IOException("adb '$command' failed: $reason")
            }
            else -> throw IOException("Unexpected adb status '$tag' for '$command'")
        }
    }

    internal fun readAdbLengthPrefixedString(inp: DataInputStream): String {
        val lenBytes = ByteArray(4)
        inp.readFully(lenBytes)
        val len =
            lenBytes.decodeToString().toIntOrNull(16)
                ?: throw IOException("Invalid adb hex length '${lenBytes.decodeToString()}'")
        if (len == 0) return ""
        require(len in 0..(4 * 1024 * 1024)) { "Invalid adb payload length $len" }
        val data = ByteArray(len)
        inp.readFully(data)
        return data.decodeToString()
    }

    private fun connectRaw(
        endpoint: AdbServerEndpoint,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): AdbDirectConnection =
        when (endpoint) {
            is AdbServerEndpoint.Tcp -> {
                val sock = Socket()
                try {
                    sock.connect(InetSocketAddress(endpoint.host, endpoint.port), connectTimeoutMs)
                    sock.tcpNoDelay = true
                    sock.soTimeout = readTimeoutMs
                    AdbDirectConnection(
                        input = BufferedInputStream(sock.getInputStream()),
                        output = BufferedOutputStream(sock.getOutputStream()),
                        timeoutSetter = { ms -> sock.soTimeout = ms },
                        closeable = sock,
                    )
                } catch (t: Throwable) {
                    runCatching { sock.close() }
                    throw IOException(
                        "Cannot connect to adb server at ${endpoint.host}:${endpoint.port}: ${t.message}",
                        t,
                    )
                }
            }
            is AdbServerEndpoint.LocalFilesystem -> {
                val ch = SocketChannel.open(StandardProtocolFamily.UNIX)
                try {
                    ch.connect(UnixDomainSocketAddress.of(endpoint.path))
                    AdbDirectConnection(
                        input = BufferedInputStream(Channels.newInputStream(ch)),
                        output = BufferedOutputStream(Channels.newOutputStream(ch)),
                        timeoutSetter = {},
                        closeable = ch,
                    )
                } catch (t: Throwable) {
                    runCatching { ch.close() }
                    throw IOException(
                        "Cannot connect to adb server at ${endpoint.path}: ${t.message}",
                        t,
                    )
                }
            }
        }
}
