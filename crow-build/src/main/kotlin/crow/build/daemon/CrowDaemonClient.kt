package crow.build.daemon

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.toCanonicalJson
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicInteger

/** Thrown when a `crow-daemon` JSON-RPC call returns an error or transport failure occurs. */
public class DaemonRpcException(
    public val code: Int,
    message: String,
) : RuntimeException(message)

/**
 * Connected client speaking the unified `crow-daemon` v1 9-byte framed protocol over `AF_UNIX`
 * (macOS/Linux) or loopback TCP (Windows), supporting both Channel 1 JSON-RPC 2.0 and Channel 2 raw
 * binary `LiveProtocol` v2.1 frames (`BUILD.md §4.2`).
 */
public class CrowDaemonClient private constructor(private val channel: SocketChannel) :
    AutoCloseable {
    private val nextId = AtomicInteger(1)
    private val ioLock = Any()

    /**
     * Executes a JSON-RPC 2.0 request on Channel 1 (`ch=1`), forwarding any intermediate
     * `build/progress` notifications to [onNotification] and returning the final `result` node.
     */
    public fun callRpc(
        method: String,
        params: Map<String, ConfigNode> = emptyMap(),
        streamId: Int = 0,
        onNotification: (method: String, params: ConfigNode.ObjectNode) -> Unit = { _, _ -> },
    ): ConfigNode {
        synchronized(ioLock) {
            val reqId = nextId.getAndIncrement()
            val reqNode =
                ConfigNode.ObjectNode(
                    linkedMapOf(
                        "id" to ConfigNode.IntNode(reqId.toLong()),
                        "jsonrpc" to ConfigNode.StringNode("2.0"),
                        "method" to ConfigNode.StringNode(method),
                        "params" to ConfigNode.ObjectNode(params),
                    )
                )
            DaemonFraming.writeFrame(
                channel,
                DaemonFrame(
                    channelKind = DaemonFraming.CHANNEL_RPC,
                    streamId = streamId,
                    payload = reqNode.toCanonicalJson().encodeToByteArray(),
                ),
            )

            while (true) {
                val frame =
                    DaemonFraming.readFrame(channel)
                        ?: throw DaemonRpcException(
                            -32001,
                            "Daemon closed connection while awaiting response for '$method'",
                        )
                if (frame.channelKind != DaemonFraming.CHANNEL_RPC) continue
                val obj = JsoncParser.parseObject(frame.payload.decodeToString(), "rpc-response")
                val idNode = obj.entries["id"]
                // Server progress notification (missing or null "id" with "method")
                if ((idNode == null || idNode is ConfigNode.NullNode) && "method" in obj.entries) {
                    val m = (obj.entries["method"] as? ConfigNode.StringNode)?.value.orEmpty()
                    val p =
                        (obj.entries["params"] as? ConfigNode.ObjectNode)
                            ?: ConfigNode.ObjectNode(emptyMap())
                    onNotification(m, p)
                    continue
                }
                val errObj = obj.entries["error"] as? ConfigNode.ObjectNode
                if (
                    errObj != null &&
                        (idNode == null ||
                            idNode is ConfigNode.NullNode ||
                            (idNode as? ConfigNode.IntNode)?.value == reqId.toLong())
                ) {
                    val code =
                        (errObj.entries["code"] as? ConfigNode.IntNode)?.value?.toInt() ?: -32000
                    val msg =
                        (errObj.entries["message"] as? ConfigNode.StringNode)?.value
                            ?: "Unknown RPC error"
                    throw DaemonRpcException(code, msg)
                }
                val respId = (idNode as? ConfigNode.IntNode)?.value
                if (respId != reqId.toLong()) {
                    throw DaemonRpcException(
                        -32002,
                        "Unexpected JSON-RPC response id=$respId (expected $reqId) for '$method'",
                    )
                }
                return obj.entries["result"] ?: ConfigNode.NullNode()
            }
        }
    }

    /**
     * Sends a raw Channel 2 (`ch=2`) `LiveProtocol` v2.1 packet (`[i32be opcode][payload]`) on
     * [streamId] and reads [expectedReplies] raw binary event packets back.
     */
    public fun exchangeLiveBinary(
        streamId: Int,
        packet: ByteArray,
        expectedReplies: Int = 1,
    ): List<ByteArray> =
        synchronized(ioLock) {
            DaemonFraming.writeFrame(
                channel,
                DaemonFrame(
                    channelKind = DaemonFraming.CHANNEL_LIVE_BINARY,
                    streamId = streamId,
                    payload = packet,
                ),
            )
            val out = ArrayList<ByteArray>(expectedReplies)
            repeat(expectedReplies) {
                val frame =
                    DaemonFraming.readFrame(channel)
                        ?: throw DaemonRpcException(
                            -32001,
                            "Daemon closed connection while awaiting Channel 2 reply",
                        )
                check(
                    frame.channelKind == DaemonFraming.CHANNEL_LIVE_BINARY &&
                        frame.streamId == streamId
                ) {
                    "Unexpected frame ch=${frame.channelKind} stream=${frame.streamId} (expected ch=2 stream=$streamId)"
                }
                out += frame.payload
            }
            out
        }

    override fun close() {
        runCatching { channel.close() }
    }

    public companion object {
        /**
         * Connects to the daemon described by [info] and completes the mandatory `ch=0 HELLO`
         * handshake using [tokenOverride] (defaults to `info.token`).
         */
        public fun connect(
            info: DaemonInfo,
            tokenOverride: String = info.token,
        ): CrowDaemonClient {
            val channel =
                if (info.transport == "unix") {
                    SocketChannel.open(StandardProtocolFamily.UNIX).apply {
                        connect(UnixDomainSocketAddress.of(File(info.endpoint).toPath()))
                    }
                } else {
                    val host = info.endpoint.substringBeforeLast(':')
                    val port =
                        info.endpoint.substringAfterLast(':').toIntOrNull()
                            ?: throw IllegalArgumentException(
                                "Invalid TCP daemon endpoint: '${info.endpoint}'"
                            )
                    require(port in 1..65535) { "Invalid TCP daemon port: $port" }
                    val addr = InetAddress.getByName(host.removeSurrounding("[", "]"))
                    require(addr.isLoopbackAddress) {
                        "Refusing non-loopback daemon TCP endpoint '${info.endpoint}'"
                    }
                    SocketChannel.open().apply {
                        connect(InetSocketAddress(addr, port))
                    }
                }
            try {
                DaemonFraming.writeFrame(
                    channel,
                    DaemonFrame(
                        channelKind = DaemonFraming.CHANNEL_HELLO,
                        streamId = 0,
                        payload = DaemonFraming.encodeHelloPayload(tokenOverride),
                    ),
                )
                val ack =
                    DaemonFraming.readFrame(channel)
                        ?: throw DaemonRpcException(
                            -32002,
                            "Daemon rejected HELLO handshake (connection closed)",
                        )
                if (ack.channelKind != DaemonFraming.CHANNEL_HELLO) {
                    throw DaemonRpcException(
                        -32002,
                        "Unexpected HELLO reply channel ${ack.channelKind}",
                    )
                }
                val ver = DaemonFraming.decodeHelloOkPayload(ack.payload)
                if (ver != DaemonFraming.PROTOCOL_VERSION) {
                    throw DaemonRpcException(-32002, "Protocol version mismatch: daemon=$ver")
                }
                return CrowDaemonClient(channel)
            } catch (t: Throwable) {
                runCatching { channel.close() }
                throw t
            }
        }

        /** Connects to the running daemon in [crowHome] if alive, or returns `null`. */
        public fun connectIfRunning(
            crowHome: File = DaemonDiscovery.defaultCrowHome()
        ): CrowDaemonClient? {
            val info = DaemonDiscovery.readInfoOrNull(crowHome) ?: return null
            return runCatching { connect(info) }.getOrNull()
        }
    }
}
