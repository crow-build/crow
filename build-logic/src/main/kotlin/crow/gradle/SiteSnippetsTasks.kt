package crow.gradle

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/** Fence verification mode parsed from a Kotlin code block's info string. */
public sealed interface SnippetMode {
    /** Must compile cleanly against local Crow modules with `crow-compiler`. */
    public data object Compile : SnippetMode

    /** Must fail compilation with the exact diagnostic [diagnosticCode] (e.g. `CR1001`). */
    public data class ExpectError(public val diagnosticCode: String) : SnippetMode

    /** Skipped from compilation (allowed only for Jetpack Compose comparison blocks; listed in CI). */
    public data object NoCompile : SnippetMode
}

/** A Kotlin snippet extracted from a documentation `.md`/`.mdx` file or landing page source file. */
public data class ExtractedSnippet(
    public val sourcePath: String,
    public val startLine: Int,
    public val meta: String,
    public val mode: SnippetMode,
    public val rawCode: String,
)

/**
 * Extracts Kotlin snippets from docs Markdown/MDX files (` ```kotlin ` / ` ```kt ` fences)
 * and landing-page TypeScript/TSX files (tagged `/* kotlin [meta] */ \`...\`` template literals
 * or embedded ` ```kotlin ` fences).
 */
public object SiteSnippetExtractor {
    private val FENCE_OPEN_RE = Regex("""^(\s*)(`{3,}|~{3,})\s*([A-Za-z0-9_-]*)(.*)$""")
    private val EXPECT_ERROR_RE = Regex("""(?:^|\s)expect-error=([^\s]+)""")
    private val DIAGNOSTIC_CODE_RE = Regex("""^CR\d{4}$""")
    private val NO_COMPILE_RE = Regex("""(?:^|\s)no-compile(?:\s|$)""")
    private val HIDE_LINE_RE = Regex("""(?:^|\s)//\s*hide\s*$""")
    /** `/* kotlin [meta] */` before a template literal; the literal itself is scanned by hand. */
    private val TSX_KOTLIN_MARKER_RE = Regex("""/\*\s*kotlin(?:\s+([^*]*?))?\s*\*/\s*`""")

    /** Extracts all Kotlin snippets from [file], labeled with [displayPath]. */
    public fun extract(file: File, displayPath: String = file.invariantSeparatorsPath): List<ExtractedSnippet> {
        val text = file.readText()
        return when (file.extension.lowercase()) {
            "md", "mdx" -> extractMarkdown(text, displayPath)
            "ts", "tsx" -> extractTypeScript(text, displayPath)
            else -> emptyList()
        }
    }

    /** Extracts fenced `kotlin` / `kt` blocks from Markdown or MDX [content]. */
    public fun extractMarkdown(content: String, displayPath: String): List<ExtractedSnippet> {
        val lines = content.lines()
        val snippets = mutableListOf<ExtractedSnippet>()
        var i = 0
        while (i < lines.size) {
            val match = FENCE_OPEN_RE.matchEntire(lines[i])
            if (match == null) {
                i++
                continue
            }
            val fenceChars = match.groupValues[2]
            val lang = match.groupValues[3].lowercase()
            val meta = match.groupValues[4].trim()
            val startLine = i + 1
            val fenceChar = fenceChars.first()
            val fenceLen = fenceChars.length
            val bodyLines = mutableListOf<String>()
            i++
            var closed = false
            while (i < lines.size) {
                val trimmed = lines[i].trim()
                if (trimmed.length >= fenceLen && trimmed.all { it == fenceChar }) {
                    closed = true
                    i++
                    break
                }
                bodyLines.add(lines[i])
                i++
            }
            if (!closed) {
                throw GradleException("$displayPath:$startLine: Unterminated fenced code block.")
            }
            if (lang == "kotlin" || lang == "kt") {
                val mode = parseMode(meta, displayPath, startLine)
                snippets.add(
                    ExtractedSnippet(
                        sourcePath = displayPath,
                        startLine = startLine,
                        meta = meta,
                        mode = mode,
                        rawCode = bodyLines.joinToString("\n"),
                    )
                )
            }
        }
        return snippets
    }

    /**
     * Extracts tagged Kotlin template literals (`/* kotlin [meta] */ \`...\``) from landing-page
     * TypeScript/TSX sources.
     */
    public fun extractTypeScript(content: String, displayPath: String): List<ExtractedSnippet> {
        val snippets = mutableListOf<ExtractedSnippet>()
        var searchFrom = 0
        while (true) {
            val match = TSX_KOTLIN_MARKER_RE.find(content, searchFrom) ?: break
            // The template body, scanned to its closing backtick: a regex over the whole body
            // (`(?:\\.|[^`\\])*`) recurses once per character in java.util.regex and overflowed
            // the stack on a long snippet in CI.
            val startLine = content.substring(0, match.range.first).count { it == '\n' } + 1
            val bodyStart = match.range.last + 1
            var i = bodyStart
            while (i < content.length && content[i] != '`') i += if (content[i] == '\\') 2 else 1
            if (i >= content.length) {
                throw GradleException(
                    "$displayPath:$startLine: Kotlin snippet template literal is never closed."
                )
            }
            val rawTemplate = content.substring(bodyStart, i)
            searchFrom = i + 1
            val meta = match.groupValues[1].trim()
            val unescaped =
                rawTemplate
                    .replace("""\`""", "`")
                    .replace("""\${'$'}""", "$")
                    .replace("""\\""", "\\")
            val mode = parseMode(meta, displayPath, startLine)
            snippets.add(
                ExtractedSnippet(
                    sourcePath = displayPath,
                    startLine = startLine,
                    meta = meta,
                    mode = mode,
                    rawCode = unescaped,
                )
            )
        }
        return snippets
    }

    /** Parses fence meta into a [SnippetMode], failing on invalid `expect-error` codes or conflicts. */
    public fun parseMode(meta: String, displayPath: String, startLine: Int): SnippetMode {
        val hasNoCompile = NO_COMPILE_RE.containsMatchIn(meta)
        val expectMatch = EXPECT_ERROR_RE.find(meta)
        if (hasNoCompile && expectMatch != null) {
            throw GradleException(
                "$displayPath:$startLine: Snippet cannot combine `no-compile` and `expect-error`."
            )
        }
        if (hasNoCompile) return SnippetMode.NoCompile
        if (expectMatch != null) {
            val code = expectMatch.groupValues[1]
            if (!DIAGNOSTIC_CODE_RE.matches(code)) {
                throw GradleException(
                    "$displayPath:$startLine: Invalid `expect-error=$code`; expected format CRxxxx (e.g. CR1001)."
                )
            }
            return SnippetMode.ExpectError(code)
        }
        return SnippetMode.Compile
    }

    /**
     * Strips lines marked `// hide` from [code], matching the site's rendered output
     * (`site/src/lib/remark-strip-hide.mjs`). The full [code] (including `// hide` lines) is
     * what gets compiled.
     */
    public fun stripHiddenLines(code: String): String {
        val lines = code.lines()
        var hadHidden = false
        val kept = ArrayList<String>(lines.size)
        for (line in lines) {
            if (HIDE_LINE_RE.containsMatchIn(line)) {
                hadHidden = true
                continue
            }
            kept.add(line)
        }
        if (!hadHidden) return code
        while (kept.isNotEmpty() && kept.first().isBlank()) kept.removeAt(0)
        while (kept.isNotEmpty() && kept.last().isBlank()) kept.removeAt(kept.lastIndex)
        return kept.joinToString("\n")
    }

    /**
     * Prepares a snippet as a standalone `.kt` source file by adding a unique package declaration
     * unless the snippet already declares one, preserving `// hide` lines so imports and
     * scaffolding compile intact.
     */
    public fun toCompilableSource(snippet: ExtractedSnippet, index: Int): String {
        val trimmedStart = snippet.rawCode.trimStart()
        val hasPackage =
            trimmedStart.lines().any { line ->
                val t = line.trimStart()
                t.startsWith("package ") && !t.startsWith("//")
            }
        val header =
            "// Source: ${snippet.sourcePath}:${snippet.startLine}" +
                if (snippet.meta.isNotBlank()) " [${snippet.meta}]" else ""
        return if (hasPackage) {
            "$header\n${snippet.rawCode}\n"
        } else {
            val pkg = "crow.site.snippet_%04d".format(index)
            "$header\npackage $pkg\n${snippet.rawCode}\n"
        }
    }
}

/** Result of invoking the embedded K2 JVM compiler with `crow-compiler`. */
public data class SnippetCompileResult(
    public val ok: Boolean,
    public val exitCodeName: String,
    public val output: String,
)

/**
 * Loads `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler` from [compilerClasspath] once and compiles
 * Kotlin source files against [snippetClasspath] with `-Xplugin=[pluginJar]`.
 */
public class EmbeddedCrowSnippetCompiler(
    compilerClasspath: Set<File>,
    private val pluginJar: File,
    private val snippetClasspath: List<File>,
) : AutoCloseable {
    private val classLoader: URLClassLoader =
        URLClassLoader(
            compilerClasspath.map { it.toURI().toURL() }.toTypedArray(),
            ClassLoader.getPlatformClassLoader(),
        )
    private val compilerClass: Class<*> =
        classLoader.loadClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
    private val execMethod =
        compilerClass.getMethod("exec", PrintStream::class.java, Array<String>::class.java)

    public fun compile(moduleName: String, sourceFiles: List<File>, outputDir: File): SnippetCompileResult {
        outputDir.mkdirs()
        val cp =
            snippetClasspath
                .filter(File::exists)
                .distinctBy { it.canonicalPath }
                .joinToString(File.pathSeparator) { it.absolutePath }
        val args = buildList {
            add("-no-stdlib")
            add("-no-reflect")
            add("-jvm-target")
            add("17")
            add("-module-name")
            add(moduleName)
            add("-opt-in=crow.signals.GeneratedCodeApi")
            add("-classpath")
            add(cp)
            add("-d")
            add(outputDir.absolutePath)
            add("-Xplugin=${pluginJar.absolutePath}")
            addAll(sourceFiles.map { it.absolutePath })
        }
        val buffer = ByteArrayOutputStream()
        val instance = compilerClass.getDeclaredConstructor().newInstance()
        val exitCode =
            PrintStream(buffer, true, Charsets.UTF_8).use { ps ->
                execMethod.invoke(instance, ps, args.toTypedArray())
            }
        val exitName = exitCode.toString()
        return SnippetCompileResult(
            ok = exitName == "OK",
            exitCodeName = exitName,
            output = buffer.toString(Charsets.UTF_8),
        )
    }

    override fun close() {
        classLoader.close()
    }
}

/** Shared verification engine used by both the live site task and the fixture self-test task. */
public object SiteSnippetVerifier {
    public data class Summary(
        public val compiledCount: Int,
        public val expectErrorCount: Int,
        public val noCompileSnippets: List<ExtractedSnippet>,
    )

    /**
     * Verifies [snippets] using [compiler], writing generated sources into [workDir].
     * Throws [GradleException] on any compilation error or mismatched `expect-error` diagnostic.
     */
    public fun verify(
        snippets: List<ExtractedSnippet>,
        compiler: EmbeddedCrowSnippetCompiler,
        workDir: File,
        log: (String) -> Unit,
    ): Summary {
        if (workDir.exists()) workDir.deleteRecursively()
        workDir.mkdirs()

        val compileSnippets = mutableListOf<Pair<Int, ExtractedSnippet>>()
        val expectErrorSnippets = mutableListOf<Pair<Int, ExtractedSnippet>>()
        val noCompileSnippets = mutableListOf<ExtractedSnippet>()

        snippets.forEachIndexed { idx, snippet ->
            when (snippet.mode) {
                is SnippetMode.Compile -> compileSnippets.add(idx + 1 to snippet)
                is SnippetMode.ExpectError -> expectErrorSnippets.add(idx + 1 to snippet)
                is SnippetMode.NoCompile -> noCompileSnippets.add(snippet)
            }
        }

        if (noCompileSnippets.isNotEmpty()) {
            log("[checkSiteSnippets] `no-compile` blocks (allowed only for Jetpack Compose comparisons):")
            for (s in noCompileSnippets) {
                val preview =
                    s.rawCode
                        .lines()
                        .firstOrNull { it.isNotBlank() }
                        ?.trim()
                        ?.take(80)
                        ?: "(empty)"
                log("  - ${s.sourcePath}:${s.startLine} -> $preview")
            }
        }

        val failures = mutableListOf<String>()

        if (compileSnippets.isNotEmpty()) {
            val validSrcDir = File(workDir, "valid-src").apply { mkdirs() }
            val validOutDir = File(workDir, "valid-out").apply { mkdirs() }
            val generatedFiles =
                compileSnippets.map { (idx, snippet) ->
                    val file = File(validSrcDir, "Snippet_%04d.kt".format(idx))
                    file.writeText(SiteSnippetExtractor.toCompilableSource(snippet, idx))
                    file
                }
            val result = compiler.compile("crow_site_snippets", generatedFiles, validOutDir)
            if (!result.ok) {
                val indexMap =
                    compileSnippets.joinToString("\n") { (idx, s) ->
                        "  Snippet_%04d.kt -> ${s.sourcePath}:${s.startLine}".format(idx)
                    }
                failures.add(
                    "Default Kotlin snippets failed compilation (${result.exitCodeName}):\n" +
                        result.output.trim() +
                        "\nSnippet map:\n$indexMap"
                )
            }
        }

        for ((idx, snippet) in expectErrorSnippets) {
            val expectedCode = (snippet.mode as SnippetMode.ExpectError).diagnosticCode
            val srcDir = File(workDir, "expect-error-%04d-src".format(idx)).apply { mkdirs() }
            val outDir = File(workDir, "expect-error-%04d-out".format(idx)).apply { mkdirs() }
            val file = File(srcDir, "ExpectError_%04d.kt".format(idx))
            file.writeText(SiteSnippetExtractor.toCompilableSource(snippet, idx))

            val result = compiler.compile("crow_site_expect_error_$idx", listOf(file), outDir)
            if (result.ok) {
                failures.add(
                    "${snippet.sourcePath}:${snippet.startLine}: Expected compile error [$expectedCode], " +
                        "but snippet compiled without error."
                )
            } else if (
                // The code must be on a reported error, not merely mentioned in a warning or note.
                result.output.lines().none { it.contains("error:") && it.contains(expectedCode) }
            ) {
                failures.add(
                    "${snippet.sourcePath}:${snippet.startLine}: Expected compile error [$expectedCode], " +
                        "but compiler output did not mention $expectedCode:\n${result.output.trim()}"
                )
            }
        }

        if (failures.isNotEmpty()) {
            throw GradleException(
                "Site Kotlin snippet verification failed (${failures.size} failure(s)):\n\n" +
                    failures.joinToString("\n\n")
            )
        }

        return Summary(
            compiledCount = compileSnippets.size,
            expectErrorCount = expectErrorSnippets.size,
            noCompileSnippets = noCompileSnippets,
        )
    }
}

/**
 * Gradle verification task that extracts every Kotlin code block from `site/content/docs` and the
 * landing page, compiles them with `crow-compiler` against the local Crow modules, verifies
 * `expect-error=CRxxxx` diagnostics, and prints every `no-compile` block.
 */
public abstract class VerifySiteSnippetsTask : DefaultTask() {
    @get:Classpath public abstract val compilerClasspath: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val crowCompilerPluginJar: RegularFileProperty

    @get:Classpath public abstract val snippetClasspath: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val sourceFiles: ConfigurableFileCollection

    @get:Input public abstract val rootDirPath: Property<String>

    @get:OutputDirectory public abstract val generatedSourcesDir: DirectoryProperty

    @get:OutputFile public abstract val reportFile: RegularFileProperty

    @TaskAction
    public fun verify() {
        val rootDir = File(rootDirPath.get())
        val files = sourceFiles.files.filter(File::isFile).sortedBy { it.invariantSeparatorsPath }
        val snippets =
            files.flatMap { file ->
                val rel = file.relativeToOrSelf(rootDir).invariantSeparatorsPath
                SiteSnippetExtractor.extract(file, rel)
            }

        val summary =
            EmbeddedCrowSnippetCompiler(
                compilerClasspath = compilerClasspath.files,
                pluginJar = crowCompilerPluginJar.get().asFile,
                snippetClasspath = snippetClasspath.files.toList(),
            ).use { compiler ->
                SiteSnippetVerifier.verify(
                    snippets = snippets,
                    compiler = compiler,
                    workDir = generatedSourcesDir.get().asFile,
                    log = { msg -> logger.lifecycle(msg) },
                )
            }

        val report = buildString {
            appendLine("Site Kotlin snippet verification passed.")
            appendLine("Scanned files: ${files.size}")
            appendLine("Compiled snippets: ${summary.compiledCount}")
            appendLine("Expected-error snippets: ${summary.expectErrorCount}")
            appendLine("No-compile snippets: ${summary.noCompileSnippets.size}")
            for (s in summary.noCompileSnippets) {
                appendLine("  no-compile: ${s.sourcePath}:${s.startLine}")
            }
        }
        val out = reportFile.get().asFile
        out.parentFile.mkdirs()
        out.writeText(report)
        logger.lifecycle(
            "[checkSiteSnippets] OK: ${summary.compiledCount} compiled, " +
                "${summary.expectErrorCount} expect-error, ${summary.noCompileSnippets.size} no-compile " +
                "(scanned ${files.size} files)."
        )
    }
}

/**
 * Self-test task that runs the 3 snippet fence-mode fixtures (`default` + `// hide`,
 * `expect-error=CRxxxx`, and `no-compile`) against the real `crow-compiler` plugin and proves each
 * mode both passes valid inputs and fails invalid inputs.
 */
public abstract class VerifySiteSnippetFixturesTask : DefaultTask() {
    @get:Classpath public abstract val compilerClasspath: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val crowCompilerPluginJar: RegularFileProperty

    @get:Classpath public abstract val snippetClasspath: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val fixtureFiles: ConfigurableFileCollection

    @get:Input public abstract val rootDirPath: Property<String>

    @get:OutputDirectory public abstract val workDir: DirectoryProperty

    @TaskAction
    public fun verifyFixtures() {
        val rootDir = File(rootDirPath.get())
        val files = fixtureFiles.files.filter(File::isFile).sortedBy { it.invariantSeparatorsPath }
        if (files.size < 3) {
            throw GradleException("Expected at least 3 snippet test fixtures, found ${files.size}.")
        }
        val baseWork = workDir.get().asFile
        if (baseWork.exists()) baseWork.deleteRecursively()
        baseWork.mkdirs()

        EmbeddedCrowSnippetCompiler(
            compilerClasspath = compilerClasspath.files,
            pluginJar = crowCompilerPluginJar.get().asFile,
            snippetClasspath = snippetClasspath.files.toList(),
        ).use { compiler ->
            // 1. Positive verification: all 3 fixture files must pass as written.
            val allSnippets =
                files.flatMap { file ->
                    SiteSnippetExtractor.extract(
                        file,
                        file.relativeToOrSelf(rootDir).invariantSeparatorsPath,
                    )
                }
            val logs = mutableListOf<String>()
            val summary =
                SiteSnippetVerifier.verify(
                    snippets = allSnippets,
                    compiler = compiler,
                    workDir = File(baseWork, "positive"),
                    log = { logs.add(it) },
                )
            if (summary.compiledCount < 1 || summary.expectErrorCount < 1 || summary.noCompileSnippets.isEmpty()) {
                throw GradleException(
                    "Fixtures must exercise all 3 modes (compile=${summary.compiledCount}, " +
                        "expectError=${summary.expectErrorCount}, noCompile=${summary.noCompileSnippets.size})."
                )
            }
            if (logs.none { it.contains("no-compile") && it.contains("03-no-compile.mdx") }) {
                throw GradleException("Expected `no-compile` fixture to be listed in CI output.")
            }

            // Prove `// hide` lines are stripped from rendered output while compiled above.
            val hideFixture =
                allSnippets.firstOrNull { it.rawCode.contains("// hide") }
                    ?: throw GradleException("Expected a fixture containing `// hide` lines.")
            val visible = SiteSnippetExtractor.stripHiddenLines(hideFixture.rawCode)
            if (visible.contains("// hide") || visible.contains("import ")) {
                throw GradleException("`// hide` stripping left hidden lines in visible output:\n$visible")
            }

            // 2. Negative check (default mode): a broken snippet must fail.
            assertFails("default mode must reject broken Kotlin") {
                val broken =
                    ExtractedSnippet(
                        sourcePath = "negative/broken-default.mdx",
                        startLine = 1,
                        meta = "",
                        mode = SnippetMode.Compile,
                        rawCode = "fun broken(): Int = \"not an int\"",
                    )
                SiteSnippetVerifier.verify(
                    listOf(broken),
                    compiler,
                    File(baseWork, "neg-default"),
                ) {}
            }

            // 3. Negative check (expect-error): valid code marked expect-error=CR1001 must fail.
            assertFails("expect-error must fail when snippet compiles cleanly") {
                val falsePositive =
                    ExtractedSnippet(
                        sourcePath = "negative/expect-error-clean.mdx",
                        startLine = 1,
                        meta = "expect-error=CR1001",
                        mode = SnippetMode.ExpectError("CR1001"),
                        rawCode = """
                            import crow.runtime.Ui // hide
                            import crow.signals.* // hide
                            import crow.ui.Text // hide
                            @Ui fun ValidCounter() {
                                var count by signal(0)
                                val doubled by { count * 2 }
                                Text("${'$'}doubled")
                            }
                        """.trimIndent(),
                    )
                SiteSnippetVerifier.verify(
                    listOf(falsePositive),
                    compiler,
                    File(baseWork, "neg-expect-clean"),
                ) {}
            }

            // 4. Negative check (expect-error wrong code): CR1002 error marked expect-error=CR1001 must fail.
            assertFails("expect-error must fail when compiler reports a different diagnostic") {
                val wrongCode =
                    ExtractedSnippet(
                        sourcePath = "negative/expect-error-wrong.mdx",
                        startLine = 1,
                        meta = "expect-error=CR1001",
                        mode = SnippetMode.ExpectError("CR1001"),
                        rawCode = """
                            import crow.runtime.Ui // hide
                            import crow.signals.* // hide
                            @Ui fun WriteInUi() {
                                var count by signal(0)
                                count = 1
                            }
                        """.trimIndent(),
                    )
                SiteSnippetVerifier.verify(
                    listOf(wrongCode),
                    compiler,
                    File(baseWork, "neg-expect-wrong"),
                ) {}
            }

            // 5. Negative check (no-compile): removing `no-compile` from the Compose fixture must fail.
            assertFails("Compose comparison snippet must fail when `no-compile` is removed") {
                val composeAsCompile =
                    summary.noCompileSnippets.first().copy(mode = SnippetMode.Compile, meta = "")
                SiteSnippetVerifier.verify(
                    listOf(composeAsCompile),
                    compiler,
                    File(baseWork, "neg-no-compile"),
                ) {}
            }
        }

        logger.lifecycle(
            "[checkSiteSnippetFixtures] OK: all 3 fence-mode fixtures passed positive and negative checks."
        )
    }

    private fun assertFails(reason: String, block: () -> Unit) {
        val failed =
            try {
                block()
                false
            } catch (_: GradleException) {
                true
            }
        if (!failed) {
            throw GradleException("Fixture self-test failed: $reason")
        }
    }
}
