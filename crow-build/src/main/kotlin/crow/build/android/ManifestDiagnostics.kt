package crow.build.android

import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.ManifestParseException
import crow.codegen.manifest.ManifestValidationException
import crow.live.CompileDiagnostic
import java.io.File

/**
 * Converts [ManifestValidationException] and [ManifestParseException] into [CompileDiagnostic]
 * entries so manifest errors join `diagnostics[]` in daemon RPC/JSON output and render locally with
 * source lines and carets in `crow` (`docs/proposal/CLI.md`).
 */
internal object ManifestDiagnostics {
    internal fun fromThrowable(t: Throwable, projectDir: File): List<CompileDiagnostic> {
        return when (t) {
            is ManifestValidationException -> {
                if (t.issues.isEmpty()) {
                    // Missing manifest or dual-manifest errors have no source span and stay in the
                    // top-level error envelope (`kind = "no_manifest"` / `"invalid_manifest"`).
                    return emptyList()
                }
                t.issues.map { issue ->
                    val span = issue.span
                    val file = resolveManifestFile(span?.file, projectDir)
                    val msg =
                        if (issue.pathString.isEmpty()) {
                            issue.message
                        } else {
                            "${issue.pathString}: ${issue.message}"
                        }
                    CompileDiagnostic(
                        severity = "error",
                        file = file,
                        line = span?.line ?: 1,
                        column = span?.column ?: 1,
                        message = msg,
                        code = issue.code,
                    )
                }
            }
            is ManifestParseException -> {
                val span = t.span
                val file = resolveManifestFile(span?.file, projectDir)
                val rawMsg = t.message.orEmpty()
                val prefix = span?.let { "$it: " }
                val cleanMsg =
                    if (prefix != null && rawMsg.startsWith(prefix)) {
                        rawMsg.removePrefix(prefix)
                    } else {
                        rawMsg.ifBlank { "Invalid manifest syntax" }
                    }
                listOf(
                    CompileDiagnostic(
                        severity = "error",
                        file = file,
                        line = span?.line ?: 1,
                        column = span?.column ?: 1,
                        message = cleanMsg,
                        code = "manifest_syntax",
                    )
                )
            }
            else -> emptyList()
        }
    }

    internal fun isManifestDiagnostic(d: CompileDiagnostic): Boolean {
        val name = d.file?.let { File(it).name } ?: return false
        return name == ManifestLoader.JSONC_FILENAME || name == ManifestLoader.TOML_FILENAME
    }

    private fun resolveManifestFile(spanFile: String?, projectDir: File): String? {
        val resolved =
            if (!spanFile.isNullOrBlank()) {
                val f = File(spanFile)
                if (f.isAbsolute) f else File(projectDir, spanFile)
            } else {
                runCatching { ManifestLoader.findManifestFile(projectDir) }.getOrNull()
            }
        return resolved?.let { runCatching { it.canonicalPath }.getOrElse { _ -> it.absolutePath } }
    }
}
