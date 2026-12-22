package crow.build.daemon

import crow.build.live.LoopbackHostValidator
import crow.codegen.manifest.ConfigNode
import java.io.File

/** Fails a call with JSON-RPC error [code]; the error's `kind` follows from the code. */
internal open class RpcException(val code: Int, message: String) : RuntimeException(message)

/** A parameter the client sent is missing or malformed. */
internal class InvalidParamsException(message: String) : RpcException(-32602, message)

private val VALID_ADB_SERIAL: Regex = Regex("""^[A-Za-z0-9._:@/\-]+$""")

internal fun strParam(params: ConfigNode.ObjectNode, key: String): String? =
    (params.entries[key] as? ConfigNode.StringNode)?.value

internal fun boolParam(params: ConfigNode.ObjectNode, key: String): Boolean? =
    (params.entries[key] as? ConfigNode.BoolNode)?.value

internal fun intParam(params: ConfigNode.ObjectNode, key: String): Int? {
    val raw = (params.entries[key] as? ConfigNode.IntNode)?.value ?: return null
    return raw.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
}

internal fun doubleParam(params: ConfigNode.ObjectNode, key: String): Double? =
    when (val n = params.entries[key]) {
        is ConfigNode.DoubleNode -> n.value
        is ConfigNode.IntNode -> n.value.toDouble()
        else -> null
    }

internal fun optionalPositiveIntParam(params: ConfigNode.ObjectNode, key: String): Int? {
    val node = params.entries[key] ?: return null
    if (node is ConfigNode.NullNode) return null
    val raw =
        (node as? ConfigNode.IntNode)?.value
            ?: throw InvalidParamsException(
                "Invalid '$key' parameter (expected positive 32-bit integer)"
            )
    if (raw !in 1L..Int.MAX_VALUE.toLong()) {
        throw InvalidParamsException("Invalid '$key' parameter $raw (expected 1..${Int.MAX_VALUE})")
    }
    return raw.toInt()
}

internal fun envParam(params: ConfigNode.ObjectNode): Map<String, String>? {
    val node = params.entries["env"] ?: return null
    if (node is ConfigNode.NullNode) return null
    val obj =
        node as? ConfigNode.ObjectNode
            ?: throw InvalidParamsException("Invalid 'env' parameter (expected JSON object)")
    val out = LinkedHashMap<String, String>(obj.entries.size)
    for ((k, v) in obj.entries) {
        val s =
            (v as? ConfigNode.StringNode)?.value
                ?: throw InvalidParamsException("Invalid 'env.$k' value (expected string)")
        out[k] = s
    }
    return out
}

internal fun requirePortParam(params: ConfigNode.ObjectNode, defaultPort: Int): Int {
    val node = params.entries["port"] ?: return defaultPort
    if (node is ConfigNode.NullNode) return defaultPort
    val raw =
        (node as? ConfigNode.IntNode)?.value
            ?: throw InvalidParamsException("Invalid 'port' parameter (expected integer 1..65535)")
    if (raw !in 1L..65535L) {
        throw InvalidParamsException("Invalid 'port' parameter $raw (expected 1..65535)")
    }
    return raw.toInt()
}

internal fun requireLoopbackHostParam(params: ConfigNode.ObjectNode): String {
    val node = params.entries["host"] ?: return "127.0.0.1"
    if (node is ConfigNode.NullNode) return "127.0.0.1"
    val raw =
        (node as? ConfigNode.StringNode)?.value
            ?: throw InvalidParamsException(
                "Invalid 'host' parameter (expected loopback host: 127.0.0.1, ::1, or localhost)"
            )
    return try {
        LoopbackHostValidator.normalizeAndRequireLoopback(raw)
    } catch (e: IllegalArgumentException) {
        throw InvalidParamsException(e.message ?: "Invalid 'host' parameter '$raw'")
    }
}

internal fun requireValidDeviceSerial(params: ConfigNode.ObjectNode): String? {
    val node = params.entries["device"] ?: return null
    if (node is ConfigNode.NullNode) return null
    val serial =
        (node as? ConfigNode.StringNode)?.value
            ?: throw InvalidParamsException("Invalid 'device' parameter (expected string)")
    if (serial.isBlank()) return null
    if (serial.startsWith("-") || !VALID_ADB_SERIAL.matches(serial)) {
        throw InvalidParamsException("Invalid ADB device serial '$serial'")
    }
    return serial
}

internal fun resolvePath(base: File, raw: String): File =
    if (File(raw).isAbsolute) File(raw) else File(base, raw)
