package crow.build.format

import crow.build.android.BuildCancellation
import crow.codegen.manifest.CrowManifest
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * `crow format`: formats Kotlin sources with ktfmt in the Kotlin language guidelines style.
 *
 * ktfmt runs in its own JVM from its pinned jar ([KtfmtToolchain]): it bundles a Kotlin compiler
 * that crashes next to the daemon's (`Extensions storage is not registered`). One dry run finds the
 * files that would change; only those are rewritten, so the result names exactly what changed.
 */
public class KotlinFormatter(
    private val jar: () -> File = { KtfmtToolchain.jar() },
    private val java: File = File(System.getProperty("java.home"), "bin/java"),
    private val timeoutMs: Long = 10 * 60 * 1000L,
) {
    /**
     * What a run found: files that changed (or would, when checking) and files ktfmt couldn't
     * parse.
     */
    public data class Result(val changed: List<File>, val failures: List<String>)

    /** Formats [files], or with [check] only reports which would change. */
    public fun format(files: List<File>, check: Boolean): Result {
        if (files.isEmpty()) return Result(emptyList(), emptyList())
        val dry = ktfmt(listOf("--dry-run"), files)
        val byPath = files.associateBy { it.path }
        // The dry run prints each file that would change on its own line, as passed.
        val changed = dry.stdout.lineSequence().map(String::trim).mapNotNull(byPath::get).toList()
        val failures = errors(dry.stderr)
        if (!check && changed.isNotEmpty()) {
            val write = ktfmt(emptyList(), changed)
            if (write.exitCode != 0) return Result(changed, failures + errors(write.stderr))
        }
        return Result(changed, failures)
    }

    private class Run(val exitCode: Int, val stdout: String, val stderr: String)

    private fun ktfmt(options: List<String>, files: List<File>): Run {
        // An argument file: a whole project's paths can be longer than a command line may be.
        val args = File.createTempFile("crow-ktfmt", ".args")
        try {
            args.writeText(
                (listOf("--kotlinlang-style") + options + files.map { it.path }).joinToString("\n")
            )
            val out = File.createTempFile("crow-ktfmt", ".out")
            val err = File.createTempFile("crow-ktfmt", ".err")
            try {
                val pb =
                    ProcessBuilder(java.path, "-jar", jar().path, "@${args.path}")
                        .redirectOutput(out)
                        .redirectError(err)
                return BuildCancellation.runTrackedProcess(pb) { process ->
                    if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                        throw IllegalStateException("ktfmt took longer than ${timeoutMs / 1000} s")
                    }
                    Run(process.exitValue(), out.readText(), err.readText())
                }
            } finally {
                out.delete()
                err.delete()
            }
        } finally {
            args.delete()
        }
    }

    /** ktfmt's parse errors (`File.kt:3:7: error: …`); its "Done formatting" lines aren't. */
    private fun errors(stderr: String): List<String> =
        stderr
            .lineSequence()
            .map(String::trim)
            .filter { ": error:" in it || it.startsWith("Error formatting") }
            .toList()

    public companion object {
        /**
         * The Kotlin files `crow format` covers: with no [paths], the project's `src/` and any
         * source roots its manifest adds; otherwise each path (relative to [cwd]), a directory
         * meaning every Kotlin file under it. Build outputs (`build/`, `.crow/`) are skipped.
         */
        public fun targets(
            projectDir: File,
            cwd: File,
            paths: List<String>,
            manifest: CrowManifest?,
        ): List<File> {
            val roots =
                if (paths.isEmpty()) {
                    val declared =
                        manifest
                            ?.sourceRoots
                            ?.let { it.main + it.test }
                            .orEmpty()
                            .map { File(projectDir, it) }
                    listOf(File(projectDir, "src")) + declared
                } else {
                    paths.map { p -> File(p).let { if (it.isAbsolute) it else File(cwd, p) } }
                }
            val out = LinkedHashSet<File>()
            for (root in roots) {
                when {
                    root.isFile -> if (isKotlin(root)) out += root.canonicalFile
                    root.isDirectory ->
                        root
                            .walkTopDown()
                            .onEnter {
                                it.name != "build" && it.name != ".crow" && it.name != ".gradle"
                            }
                            .filter { it.isFile && isKotlin(it) }
                            .forEach { out += it.canonicalFile }
                    paths.isNotEmpty() ->
                        throw IllegalArgumentException("No such file or directory: ${root.path}")
                }
            }
            return out.sortedBy { it.path }
        }

        private fun isKotlin(f: File): Boolean = f.name.endsWith(".kt") || f.name.endsWith(".kts")
    }
}
