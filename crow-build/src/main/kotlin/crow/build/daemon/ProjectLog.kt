package crow.build.daemon

import crow.codegen.manifest.ManifestLoader
import java.io.File

/**
 * Resolves the project name used to tag lines in `daemon.log`, preferring `name` from `crow.jsonc`
 * / `crow.toml` and falling back to the directory basename.
 */
internal fun resolveProjectLogName(projectDir: File): String =
    runCatching { ManifestLoader.load(projectDir).manifest.name }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: runCatching { projectDir.canonicalFile.name }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: projectDir.name.ifBlank { "project" }

/** Prefixes every line of [message] with `"[<projectName>] "` for `crow daemon logs`. */
internal fun formatProjectLog(projectName: String, message: String): String {
    val tag = "[$projectName] "
    return message.lineSequence().joinToString("\n") { line -> "$tag$line" }
}

internal fun writeProjectDaemonLog(projectName: String, message: String) {
    System.err.println(formatProjectLog(projectName, message))
}
