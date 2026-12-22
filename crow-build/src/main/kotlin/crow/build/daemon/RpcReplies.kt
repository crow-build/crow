package crow.build.daemon

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.toCanonicalJson
import crow.live.CompileDiagnostic

internal fun rpcSuccess(idNode: ConfigNode?, result: ConfigNode): String =
    ConfigNode.ObjectNode(
            linkedMapOf(
                "id" to (idNode ?: ConfigNode.NullNode()),
                "jsonrpc" to ConfigNode.StringNode("2.0"),
                "result" to result,
            )
        )
        .toCanonicalJson()

internal fun rpcError(
    idNode: ConfigNode?,
    code: Int,
    message: String,
    kind: String? = null,
    help: String? = null,
    docs: String? = null,
    diagnostics: List<CompileDiagnostic> = emptyList(),
): String {
    val resolvedKind = kind ?: DaemonErrorEnvelope.defaultKindForRpcCode(code)
    val baseData =
        DaemonErrorEnvelope.errorNode(
            kind = resolvedKind,
            message = message,
            help = help,
            docs = docs,
        )
    val dataNode =
        if (diagnostics.isEmpty()) {
            baseData
        } else {
            val merged = LinkedHashMap(baseData.entries)
            merged["diagnostics"] = diagnosticsArrayNode(diagnostics)
            ConfigNode.ObjectNode(merged)
        }
    return ConfigNode.ObjectNode(
            linkedMapOf(
                "error" to
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "code" to ConfigNode.IntNode(code.toLong()),
                            "data" to dataNode,
                            "message" to ConfigNode.StringNode(message),
                        )
                    ),
                "id" to (idNode ?: ConfigNode.NullNode()),
                "jsonrpc" to ConfigNode.StringNode("2.0"),
            )
        )
        .toCanonicalJson()
}

/** Sends a JSON-RPC notification [method] with [params] on [streamId]. */
internal fun sendNotification(
    sendFrame: (DaemonFrame) -> Unit,
    streamId: Int,
    method: String,
    params: LinkedHashMap<String, ConfigNode>,
) {
    val note =
        ConfigNode.ObjectNode(
            linkedMapOf(
                "jsonrpc" to ConfigNode.StringNode("2.0"),
                "method" to ConfigNode.StringNode(method),
                "params" to ConfigNode.ObjectNode(params),
            )
        )
    sendFrame(
        DaemonFrame(
            DaemonFraming.CHANNEL_RPC,
            streamId,
            note.toCanonicalJson().encodeToByteArray(),
        )
    )
}

internal fun cancelledResult(): ConfigNode.ObjectNode =
    ConfigNode.ObjectNode(
        linkedMapOf(
            "cancelled" to ConfigNode.BoolNode(true),
            "error" to DaemonErrorEnvelope.errorNode("interrupted", "Cancelled"),
            "exitCode" to ConfigNode.IntNode(130L),
            "ok" to ConfigNode.BoolNode(false),
            "output" to ConfigNode.StringNode("Cancelled"),
        )
    )

internal fun diagnosticsArrayNode(diagnostics: List<CompileDiagnostic>): ConfigNode.ArrayNode =
    ConfigNode.ArrayNode(
        diagnostics.map { d ->
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "code" to (d.code?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                    "column" to ConfigNode.IntNode(d.column.toLong()),
                    "file" to (d.file?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                    "line" to ConfigNode.IntNode(d.line.toLong()),
                    "message" to ConfigNode.StringNode(d.message),
                    "severity" to ConfigNode.StringNode(d.severity),
                )
            )
        }
    )

internal fun manifestFailureResult(
    t: Throwable,
    diagnostics: List<CompileDiagnostic>,
    durationMs: Long,
): ConfigNode.ObjectNode {
    val msg = t.message?.takeIf { it.isNotBlank() } ?: "Invalid manifest"
    val err =
        DaemonErrorEnvelope.classifyBuildFailure(
            msg,
            hasDiagnostics = diagnostics.isNotEmpty(),
            fallbackKind = "invalid_manifest",
            diagnostics = diagnostics,
        )
    return ConfigNode.ObjectNode(
        linkedMapOf(
            "diagnostics" to diagnosticsArrayNode(diagnostics),
            "durationMs" to ConfigNode.IntNode(durationMs),
            "error" to DaemonErrorEnvelope.errorNode(err.kind, err.message, err.help, err.docs),
            "exitCode" to ConfigNode.IntNode(1L),
            "ok" to ConfigNode.BoolNode(false),
            "output" to ConfigNode.StringNode(msg),
        )
    )
}
