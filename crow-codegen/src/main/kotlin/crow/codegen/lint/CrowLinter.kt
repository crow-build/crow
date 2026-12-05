package crow.codegen.lint

import crow.codegen.app.CrowSourceLayout
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.ManifestValidationException
import crow.codegen.manifest.ManifestValidationIssue
import java.io.File

/** Severity level of a [LintFinding] reported by [CrowLinter]. */
public enum class LintSeverity {
    /** Architectural boundary violation that fails `crow lint` and `crowLint`. */
    ERROR,

    /** Advisory finding (such as file size); fails only under `--strict`. */
    WARNING,
}

/** A single source file input for [CrowLinter]. */
public data class LintSource(
    public val path: String,
    public val text: String,
)

/**
 * A single architectural or code-health finding produced by [CrowLinter].
 *
 * @property rule Stable rule identifier (`CL1001`–`CL1004`).
 * @property severity [LintSeverity.ERROR] or [LintSeverity.WARNING].
 * @property file Source file path (relative to project root when known).
 * @property line 1-based line number in [file].
 * @property column 1-based column number in [file].
 * @property message Human-readable diagnostic with suggested fix.
 */
public data class LintFinding(
    public val rule: String,
    public val severity: LintSeverity,
    public val file: String,
    public val line: Int,
    public val column: Int = 1,
    public val message: String,
) {
    /** Formats this finding in `path:line:col: severity: [RULE] message` form. */
    public fun format(): String {
        val sev = if (severity == LintSeverity.ERROR) "error" else "warning"
        return "$file:$line:$column: $sev: [$rule] $message"
    }
}

/** Configuration options for [CrowLinter]. */
public data class LintOptions(
    /** Line-count threshold for `CL1004` (warning only, never a hard error). */
    public val maxLines: Int = DEFAULT_MAX_LINES,
    /**
     * Optional root application package (e.g. `com.example.app` from `crow.jsonc`). Used by
     * `CL1001` to distinguish project-internal feature packages from third-party libraries that
     * happen to have an `.internal.` package segment.
     */
    public val rootPackage: String? = null,
) {
    public companion object {
        /** Default line-count advisory threshold for `CL1004`. */
        public const val DEFAULT_MAX_LINES: Int = 600
    }
}

/** Aggregate result returned by [CrowLinter.lint] and [CrowLinter.lintDirectory]. */
public data class LintResult(
    public val findings: List<LintFinding>,
    public val filesScanned: Int,
) {
    /** Number of [LintSeverity.ERROR] findings. */
    public val errorCount: Int
        get() = findings.count { it.severity == LintSeverity.ERROR }

    /** Number of [LintSeverity.WARNING] findings. */
    public val warningCount: Int
        get() = findings.count { it.severity == LintSeverity.WARNING }

    /** `true` when at least one [LintSeverity.ERROR] finding was reported. */
    public val hasErrors: Boolean
        get() = errorCount > 0
}

/**
 * Shared pure-JVM architecture and code-health linter for Crow apps (`docs/APP-STRUCTURE.md` §2,
 * §10; `docs/ROADMAP.md` `crow-lint`).
 *
 * Shared by `crow lint` (via `crow-build` daemon), `crow_diagnostics` in `crow mcp`, and the
 * `crowLint` task in `build.crow.app` so both build paths enforce identical rules:
 * - `CL1001` (error): Cross-feature internal import (`*.<featureA>.*` importing
 *   `*.<featureB>.internal.*`).
 * - `CL1002` (error): UI file (`@Ui`) importing low-level network/storage backends
 *   (`java.net.HttpURLConnection`, `javax.net.ssl.HttpsURLConnection`, `okhttp3.*`, `java.sql.*`,
 *   `android.database.sqlite.*`).
 * - `CL1003` (error): State/data/model file (`*.data.*`, `*.state.*`, `*.model.*`, with no `@Ui`)
 *   importing `android.*`, `crow.ui.*`, `crow.lens.*`, or `crow.material3.*`.
 * - `CL1004` (warning only): Kotlin source file exceeds [LintOptions.maxLines] lines.
 *
 * Supports suppression comments:
 * - Inline or preceding line: `// crow-lint:disable CL1001` (or comma/space-separated rules / `ALL`)
 * - File-wide: `// crow-lint:disable-file CL1004` or `// crow-lint:disable CL1004` before code.
 */
public object CrowLinter {
    public const val RULE_FEATURE_BOUNDARY: String = "CL1001"
    public const val RULE_UI_BACKEND_SEPARATION: String = "CL1002"
    public const val RULE_STATE_DATA_PURITY: String = "CL1003"
    public const val RULE_FILE_SIZE: String = "CL1004"

    private const val IDENT_SEGMENT = """(?:[A-Za-z_][A-Za-z0-9_]*|`[^`\r\n]+`)"""
    private val PACKAGE_LINE_REGEX =
        Regex("""^\s*package\s+($IDENT_SEGMENT(?:\s*\.\s*$IDENT_SEGMENT)*)""")
    private val IMPORT_LINE_REGEX =
        Regex(
            """^\s*import\s+($IDENT_SEGMENT(?:\s*\.\s*(?:$IDENT_SEGMENT|\*))*)""" +
                """(?:\s+as\s+$IDENT_SEGMENT)?"""
        )
    private val UI_ANNOTATION_REGEX = Regex("""@(?:crow\.runtime\.)?Ui\b""")
    private val DISABLE_FILE_REGEX = Regex("""//\s*crow-lint:disable-file\s+([A-Za-z0-9_,\s]+)""")
    private val DISABLE_REGEX = Regex("""//\s*crow-lint:disable\s+([A-Za-z0-9_,\s]+)""")
    private val PURE_LAYER_SEGMENTS = setOf("data", "state", "model")

    private val FORBIDDEN_UI_BACKEND_EXACT =
        setOf(
            "java.net.HttpURLConnection",
            "javax.net.ssl.HttpsURLConnection",
            "okhttp3",
            "java.sql",
            "android.database.sqlite",
        )
    private val FORBIDDEN_UI_BACKEND_PREFIXES =
        listOf(
            "okhttp3.",
            "java.sql.",
            "android.database.sqlite.",
        )

    private val FORBIDDEN_PURE_LAYER_PREFIXES =
        listOf(
            "android.",
            "crow.ui.",
            "crow.lens.",
            "crow.material3.",
        )
    private val FORBIDDEN_PURE_LAYER_EXACT =
        setOf(
            "android",
            "crow.ui",
            "crow.lens",
            "crow.material3",
        )

    /**
     * Lints a Crow project's main sources discovered via [CrowSourceLayout] (covering
     * `sourceRoots.main`, flat `src/`, active flavor, and routes without following symlinks outside
     * [projectDir]).
     */
    public fun lintProject(
        projectDir: File,
        manifest: CrowManifest,
        flavor: String? = null,
        options: LintOptions = LintOptions(rootPackage = manifest.packageName),
    ): LintResult {
        val explicitFlavor = flavor?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitFlavor != null) {
            if (manifest.flavors.isEmpty()) {
                val msg =
                    "Unknown flavor '$explicitFlavor': this project does not define any flavors in crow.jsonc"
                throw ManifestValidationException(
                    errors = listOf(msg),
                    issues =
                        listOf(
                            ManifestValidationIssue(
                                path = listOf("flavors"),
                                code = "unknown_flavor",
                                message = msg,
                            )
                        ),
                )
            }
            if (explicitFlavor !in manifest.flavors) {
                val msg =
                    "Unknown flavor '$explicitFlavor'. Available flavors: ${manifest.flavors.keys.sorted().joinToString(", ")}"
                throw ManifestValidationException(
                    errors = listOf(msg),
                    issues =
                        listOf(
                            ManifestValidationIssue(
                                path = listOf("flavors"),
                                code = "unknown_flavor",
                                message = msg,
                            )
                        ),
                )
            }
        }
        val canonicalProject = projectDir.canonicalFile
        val layout = CrowSourceLayout(canonicalProject, manifest, explicitFlavor)
        val effectiveOptions =
            if (options.rootPackage.isNullOrBlank()) {
                options.copy(rootPackage = manifest.packageName)
            } else {
                options
            }
        val sources =
            layout.mainSources().map { file ->
                val rel =
                    runCatching { file.canonicalFile.relativeTo(canonicalProject).path }
                        .getOrElse { file.path }
                        .replace(File.separatorChar, '/')
                LintSource(path = rel, text = file.readText())
            }
        return lint(sources, effectiveOptions)
    }

    /**
     * Lints all `.kt` files under [sourceRoots] relative to [projectDir], without following
     * symlinks or leaving [projectDir].
     */
    public fun lintDirectories(
        projectDir: File,
        sourceRoots: List<File>,
        options: LintOptions = LintOptions(),
    ): LintResult {
        val canonicalProject = projectDir.canonicalFile
        val files =
            CrowSourceLayout.collectKotlinFiles(
                projectRootPath = canonicalProject.toPath(),
                roots = sourceRoots,
            )
        val sources =
            files.map { file ->
                val rel =
                    runCatching { file.canonicalFile.relativeTo(canonicalProject).path }
                        .getOrElse { file.path }
                        .replace(File.separatorChar, '/')
                LintSource(path = rel, text = file.readText())
            }
        return lint(sources, options)
    }

    /** Lints an explicit list of in-memory [sources]. */
    public fun lint(
        sources: List<LintSource>,
        options: LintOptions = LintOptions(),
    ): LintResult {
        val findings = ArrayList<LintFinding>()
        val knownPackages = HashSet<String>()
        val parsedSources =
            sources.sortedBy { it.path }.map { src ->
                val parsed = parseSource(src)
                if (parsed.packageName.isNotEmpty()) {
                    knownPackages += parsed.packageName
                }
                parsed
            }

        for (parsed in parsedSources) {
            val fileSuppressed = parsed.fileSuppressedRules
            val isPureLayer = isPureLayerPackage(parsed.packageName)

            for (imp in parsed.imports) {
                val lineSuppressed = parsed.lineSuppressedRules[imp.line].orEmpty()

                fun isSuppressed(rule: String): Boolean =
                    isRuleSuppressed(rule, fileSuppressed, lineSuppressed)

                // CL1001: Cross-feature internal import.
                if (!isSuppressed(RULE_FEATURE_BOUNDARY)) {
                    val internalOwner = extractInternalOwnerPrefix(imp.target)
                    if (
                        internalOwner != null &&
                            isProjectPackage(
                                ownerPrefix = internalOwner,
                                filePkg = parsed.packageName,
                                rootPackage = options.rootPackage,
                                knownPackages = knownPackages,
                            ) &&
                            !isInsideOwnerPackage(parsed.packageName, internalOwner)
                    ) {
                        findings +=
                            LintFinding(
                                rule = RULE_FEATURE_BOUNDARY,
                                severity = LintSeverity.ERROR,
                                file = parsed.path,
                                line = imp.line,
                                column = imp.column,
                                message =
                                    "Cross-feature internal import '${imp.target}': package '${parsed.packageName.ifEmpty { "<default>" }}' " +
                                        "must not import internals of '$internalOwner'. Import its public surface or move shared code to 'data/' or 'chrome/'.",
                            )
                    }
                }

                // CL1002: UI file importing low-level network/storage backend.
                if (
                    parsed.hasUiAnnotation &&
                        !isSuppressed(RULE_UI_BACKEND_SEPARATION) &&
                        isForbiddenUiBackendImport(imp.target)
                ) {
                    findings +=
                        LintFinding(
                            rule = RULE_UI_BACKEND_SEPARATION,
                            severity = LintSeverity.ERROR,
                            file = parsed.path,
                            line = imp.line,
                            column = imp.column,
                            message =
                                "UI file must not import low-level backend '${imp.target}'. " +
                                    "Move network/storage I/O behind a repository or interface so UI stays previewable and testable with fakes.",
                        )
                }

                // CL1003: State/data/model file importing Android or UI/design-system packages.
                if (
                    isPureLayer &&
                        !parsed.hasUiAnnotation &&
                        !isSuppressed(RULE_STATE_DATA_PURITY) &&
                        isForbiddenPureLayerImport(imp.target)
                ) {
                    findings +=
                        LintFinding(
                            rule = RULE_STATE_DATA_PURITY,
                            severity = LintSeverity.ERROR,
                            file = parsed.path,
                            line = imp.line,
                            column = imp.column,
                            message =
                                "State/data file in '${parsed.packageName}' must not import '${imp.target}'. " +
                                    "Keep state, data, and model packages pure JVM (no android.*, crow.ui.*, crow.lens.*, or crow.material3.*).",
                        )
                }
            }

            // CL1004: File size advisory warning (never a hard error).
            if (
                options.maxLines > 0 &&
                    parsed.lineCount > options.maxLines &&
                    !isRuleSuppressed(
                        RULE_FILE_SIZE,
                        fileSuppressed,
                        parsed.lineSuppressedRules[1].orEmpty(),
                    )
            ) {
                findings +=
                    LintFinding(
                        rule = RULE_FILE_SIZE,
                        severity = LintSeverity.WARNING,
                        file = parsed.path,
                        line = 1,
                        column = 1,
                        message =
                            "File has ${parsed.lineCount} lines (threshold: ${options.maxLines}). " +
                                "Consider splitting by responsibility if it does more than one job (see docs/APP-STRUCTURE.md §10).",
                    )
            }
        }

        return LintResult(findings = findings, filesScanned = sources.size)
    }

    private data class ImportEntry(
        val target: String,
        val line: Int,
        val column: Int,
    )

    private data class ParsedSource(
        val path: String,
        val packageName: String,
        val imports: List<ImportEntry>,
        val hasUiAnnotation: Boolean,
        val lineCount: Int,
        val fileSuppressedRules: Set<String>,
        val lineSuppressedRules: Map<Int, Set<String>>,
    )

    private fun parseSource(source: LintSource): ParsedSource {
        val text = source.text
        val lines = if (text.isEmpty()) emptyList() else text.split('\n')
        val lineCount =
            if (text.isEmpty()) 0 else if (text.endsWith('\n')) lines.size - 1 else lines.size

        val fileSuppressed = HashSet<String>()
        val lineSuppressed = HashMap<Int, MutableSet<String>>()

        var seenCode = false
        for (idx in lines.indices) {
            val lineNum = idx + 1
            val rawLine = lines[idx].removeSuffix("\r")
            val trimmed = rawLine.trim()

            // Parse disable-file anywhere in the file.
            DISABLE_FILE_REGEX.find(rawLine)?.let { m ->
                fileSuppressed += parseRuleTokens(m.groupValues[1])
            }

            // Parse disable comments (inline or standalone).
            DISABLE_REGEX.find(rawLine)?.let { m ->
                val rules = parseRuleTokens(m.groupValues[1])
                val isStandaloneComment = trimmed.startsWith("//")
                if (isStandaloneComment) {
                    if (!seenCode) {
                        // A standalone disable comment at the top of the file suppresses file-wide.
                        fileSuppressed += rules
                    }
                    // Also suppresses the immediately following line.
                    lineSuppressed.getOrPut(lineNum + 1) { HashSet() } += rules
                } else {
                    // Trailing inline comment suppresses this line.
                    lineSuppressed.getOrPut(lineNum) { HashSet() } += rules
                }
            }

            if (trimmed.isNotEmpty() && !trimmed.startsWith("//") && !trimmed.startsWith("/*") && !trimmed.startsWith("*")) {
                seenCode = true
            }
        }

        val stripped = stripCommentsAndStringsPreservingNewlines(text)
        val strippedLines = if (stripped.isEmpty()) emptyList() else stripped.split('\n')
        var packageName = ""
        val imports = ArrayList<ImportEntry>()
        for (idx in strippedLines.indices) {
            val line = strippedLines[idx]
            if (packageName.isEmpty()) {
                PACKAGE_LINE_REGEX.find(line)?.let { m ->
                    packageName = normalizeQualifiedName(m.groupValues[1])
                }
            }
            IMPORT_LINE_REGEX.find(line)?.let { m ->
                val target = normalizeQualifiedName(m.groupValues[1])
                val col = line.indexOf("import").let { if (it >= 0) it + 1 else 1 }
                imports += ImportEntry(target = target, line = idx + 1, column = col)
            }
        }

        val hasUi = UI_ANNOTATION_REGEX.containsMatchIn(stripped)
        return ParsedSource(
            path = source.path,
            packageName = packageName,
            imports = imports,
            hasUiAnnotation = hasUi,
            lineCount = lineCount,
            fileSuppressedRules = fileSuppressed,
            lineSuppressedRules = lineSuppressed,
        )
    }

    private fun parseRuleTokens(raw: String): Set<String> =
        raw.split(',', ' ', '\t')
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun isRuleSuppressed(
        rule: String,
        fileSuppressed: Set<String>,
        lineSuppressed: Set<String>,
    ): Boolean {
        val norm = rule.uppercase()
        return "ALL" in fileSuppressed ||
            norm in fileSuppressed ||
            "ALL" in lineSuppressed ||
            norm in lineSuppressed
    }

    private fun extractInternalOwnerPrefix(importTarget: String): String? {
        val segments = importTarget.split('.')
        val internalIdx = segments.indexOf("internal")
        if (internalIdx <= 0) return null
        return segments.subList(0, internalIdx).joinToString(".")
    }

    private fun isInsideOwnerPackage(filePkg: String, ownerPrefix: String): Boolean {
        if (filePkg.isEmpty()) return false
        return filePkg == ownerPrefix || filePkg.startsWith("$ownerPrefix.")
    }

    private fun isProjectPackage(
        ownerPrefix: String,
        filePkg: String,
        rootPackage: String?,
        knownPackages: Set<String>,
    ): Boolean {
        if (!rootPackage.isNullOrBlank()) {
            return ownerPrefix == rootPackage || ownerPrefix.startsWith("$rootPackage.")
        }
        // Check if ownerPrefix matches any known package in the scanned sources.
        if (knownPackages.any { it == ownerPrefix || it.startsWith("$ownerPrefix.") }) {
            return true
        }
        // Fallback: share at least a 2-segment root prefix with the current file's package
        // (e.g. com.example.featureA vs com.example.featureB.internal).
        if (filePkg.isEmpty()) return false
        val fileSegs = filePkg.split('.')
        val ownerSegs = ownerPrefix.split('.')
        if (fileSegs.size < 2 || ownerSegs.size < 2) return false
        return fileSegs[0] == ownerSegs[0] && fileSegs[1] == ownerSegs[1]
    }

    private fun isPureLayerPackage(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        return pkg.split('.').any { it in PURE_LAYER_SEGMENTS }
    }

    private fun isForbiddenUiBackendImport(target: String): Boolean {
        val clean = target.removeSuffix(".*")
        if (clean in FORBIDDEN_UI_BACKEND_EXACT) return true
        return FORBIDDEN_UI_BACKEND_PREFIXES.any { target.startsWith(it) }
    }

    private fun isForbiddenPureLayerImport(target: String): Boolean {
        val clean = target.removeSuffix(".*")
        if (clean in FORBIDDEN_PURE_LAYER_EXACT) return true
        return FORBIDDEN_PURE_LAYER_PREFIXES.any { target.startsWith(it) }
    }

    private fun normalizeQualifiedName(raw: String): String =
        raw.split('.')
            .map { seg -> seg.trim().removeSurrounding("`") }
            .filter { it.isNotEmpty() }
            .joinToString(".")

    /**
     * Strips Kotlin comments (`//`, nested `/* */`) and string/char literals (`"..."`, `"""..."""`,
     * `'...'`, including nested `${...}` template expressions and 4+ trailing quotes in raw
     * strings) while preserving every `\n` so 1-based line numbers remain exact.
     */
    private fun stripCommentsAndStringsPreservingNewlines(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        val n = text.length

        fun skipLineComment() {
            while (i < n && text[i] != '\n') i++
        }

        fun skipBlockComment() {
            var depth = 1
            i += 2
            while (i < n && depth > 0) {
                if (text[i] == '\n') {
                    sb.append('\n')
                    i++
                } else if (text[i] == '/' && i + 1 < n && text[i + 1] == '*') {
                    depth++
                    i += 2
                } else if (text[i] == '*' && i + 1 < n && text[i + 1] == '/') {
                    depth--
                    i += 2
                } else {
                    i++
                }
            }
        }

        fun skipCharLiteral() {
            i++
            while (i < n && text[i] != '\'' && text[i] != '\n') {
                i += if (text[i] == '\\' && i + 1 < n) 2 else 1
            }
            if (i < n && text[i] == '\'') i++
        }

        lateinit var skipQuotedString: () -> Unit
        lateinit var skipRawString: () -> Unit

        fun skipTemplateBlock() {
            // Starts right after "${".
            var braceDepth = 1
            while (i < n && braceDepth > 0) {
                val ch = text[i]
                val nx = if (i + 1 < n) text[i + 1] else '\u0000'
                when {
                    ch == '\n' -> {
                        sb.append('\n')
                        i++
                    }
                    ch == '/' && nx == '/' -> skipLineComment()
                    ch == '/' && nx == '*' -> skipBlockComment()
                    ch == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"' ->
                        skipRawString()
                    ch == '"' -> skipQuotedString()
                    ch == '\'' -> skipCharLiteral()
                    ch == '{' -> {
                        braceDepth++
                        i++
                    }
                    ch == '}' -> {
                        braceDepth--
                        i++
                    }
                    else -> i++
                }
            }
        }

        skipRawString = {
            i += 3
            while (i < n) {
                if (text[i] == '\n') {
                    sb.append('\n')
                    i++
                } else if (text[i] == '$' && i + 1 < n && text[i + 1] == '{') {
                    i += 2
                    skipTemplateBlock()
                } else if (text[i] == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                    // Kotlin closes a raw string at the LAST three quotes of a 3+ quote run.
                    while (i < n && text[i] == '"') i++
                    break
                } else {
                    i++
                }
            }
        }

        skipQuotedString = {
            i++
            while (i < n && text[i] != '"' && text[i] != '\n') {
                if (text[i] == '\\' && i + 1 < n) {
                    i += 2
                } else if (text[i] == '$' && i + 1 < n && text[i + 1] == '{') {
                    i += 2
                    skipTemplateBlock()
                } else {
                    i++
                }
            }
            if (i < n && text[i] == '"') i++
        }

        while (i < n) {
            val c = text[i]
            val next = if (i + 1 < n) text[i + 1] else '\u0000'
            when {
                c == '/' && next == '/' -> skipLineComment()
                c == '/' && next == '*' -> skipBlockComment()
                c == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"' -> skipRawString()
                c == '"' -> skipQuotedString()
                c == '\'' -> skipCharLiteral()
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return sb.toString()
    }
}
