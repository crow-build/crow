package crow.build.daemon

import crow.build.android.ManifestDiagnostics
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.ManifestParseException
import crow.codegen.manifest.ManifestValidationException
import crow.live.CompileDiagnostic
import java.net.ConnectException

/**
 * Shared structured error object emitted by `crow-daemon` in both JSON-RPC error `data` and `ok =
 * false` RPC results so daemon failures match the CLI's `{ok, error: {kind, message, help}}`
 * contract (`docs/proposal/CLI.md`).
 */
internal object DaemonErrorEnvelope {
    internal data class ClassifiedError(
        val kind: String,
        val message: String,
        val help: String? = null,
        val docs: String? = null,
    )

    internal fun errorNode(
        kind: String,
        message: String,
        help: String? = null,
        docs: String? = null,
    ): ConfigNode.ObjectNode {
        val entries =
            linkedMapOf<String, ConfigNode>(
                "kind" to ConfigNode.StringNode(kind),
                "message" to ConfigNode.StringNode(message),
            )
        if (!help.isNullOrBlank()) {
            entries["help"] = ConfigNode.StringNode(help)
        }
        if (!docs.isNullOrBlank()) {
            entries["docs"] = ConfigNode.StringNode(docs)
        }
        return ConfigNode.ObjectNode(entries)
    }

    internal fun defaultKindForRpcCode(code: Int): String =
        when (code) {
            -32700 -> "parse_error"
            -32600 -> "invalid_request"
            -32601 -> "method_not_found"
            -32602 -> "invalid_params"
            else -> "daemon_error"
        }

    internal fun classifyThrowable(t: Throwable, rpcCode: Int): ClassifiedError {
        val msg =
            t.message?.takeIf { it.isNotBlank() } ?: t::class.simpleName ?: "Internal daemon error"
        return when {
            rpcCode == -32700 || rpcCode == -32600 || rpcCode == -32601 || rpcCode == -32602 ->
                ClassifiedError(kind = defaultKindForRpcCode(rpcCode), message = msg)
            t is ManifestValidationException || t is ManifestParseException ->
                ClassifiedError(
                    kind = "invalid_manifest",
                    message = msg,
                    help = "Fix the errors in crow.jsonc (or crow.toml) and retry.",
                    docs = "https://crow.build/docs/reference/crow-jsonc",
                )
            t is ConnectException || msg.contains("Connection refused", ignoreCase = true) ->
                ClassifiedError(
                    kind = "connection_refused",
                    message = msg,
                    help = "Start it with 'crow dev' (the dev agent listens while crow dev runs).",
                )
            msg.contains("No crow.jsonc", ignoreCase = true) ||
                msg.contains("No Crow manifest", ignoreCase = true) ->
                ClassifiedError(
                    kind = "no_manifest",
                    message = msg,
                    help =
                        "Run from a Crow project directory, pass -C/--project <dir>, or create one with 'crow new <name>'.",
                )
            else -> ClassifiedError(kind = "daemon_error", message = msg)
        }
    }

    internal fun classifyBuildFailure(
        errorMessage: String?,
        hasDiagnostics: Boolean,
        fallbackKind: String = "build_failed",
        diagnostics: List<CompileDiagnostic> = emptyList(),
    ): ClassifiedError {
        val msg = errorMessage?.takeIf { it.isNotBlank() } ?: "Build failed"
        return when {
            msg.contains("No crow.jsonc", ignoreCase = true) ||
                msg.contains("No Crow manifest", ignoreCase = true) ->
                ClassifiedError(
                    kind = "no_manifest",
                    message = msg,
                    help =
                        "Run from a Crow project directory, pass -C/--project <dir>, or create one with 'crow new <name>'.",
                )
            msg.contains("does not support Robolectric", ignoreCase = true) -> {
                val firstLine = msg.lineSequence().firstOrNull()?.trim().orEmpty().ifEmpty { msg }
                val rest = msg.lineSequence().drop(1).joinToString(" ").trim()
                ClassifiedError(
                    kind = "unsupported_test_runner",
                    message = firstLine,
                    help =
                        rest.ifEmpty {
                            "Run headless UI tests with Gradle (`gradle testDebugUnitTest`), or remove `build.crow:crow-ui-test` from `testDependencies` to run plain-JVM tests with `crow test`."
                        },
                    docs = "https://crow.build/docs/tools/ui-tests",
                )
            }
            msg.contains("No tests matched filter", ignoreCase = true) ->
                ClassifiedError(
                    kind = "no_matching_tests",
                    message = msg,
                    help = "Run 'crow test' without a filter to see all available tests.",
                )
            // Only the toolchain-lookup failures: an `aapt2 failed` resource error or a compile
            // error that mentions android.jar is the project's problem, not a missing SDK.
            msg.contains("Android SDK not found", ignoreCase = true) ||
                msg.contains("Android SDK directory not found", ignoreCase = true) ||
                msg.contains("No usable Android Build-Tools", ignoreCase = true) ->
                ClassifiedError(
                    kind = "missing_sdk",
                    message = msg,
                    help = "Run 'crow doctor' to inspect your Android SDK setup.",
                )
            diagnostics.isNotEmpty() &&
                diagnostics.all(ManifestDiagnostics::isManifestDiagnostic) ->
                ClassifiedError(
                    kind = "invalid_manifest",
                    message = msg,
                    help = "Fix the errors in crow.jsonc (or crow.toml) and retry.",
                    docs = "https://crow.build/docs/reference/crow-jsonc",
                )
            hasDiagnostics -> ClassifiedError(kind = "compile_error", message = msg)
            else -> ClassifiedError(kind = fallbackKind, message = msg)
        }
    }
}
