package crow.build.manifest

import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.ManifestParseException
import crow.codegen.manifest.toCanonicalJson
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** In-place editor for `crow.jsonc` and `crow.toml` manifests used by `crow add <dep>`. */
public object CrowManifestEditor {
    /**
     * Inserts or updates [coordinate] -> [spec] inside [manifestFile] (`crow.jsonc` or
     * `crow.toml`), in `testDependencies` when [test] is `true` (`crow add --test`) or
     * `dependencies` otherwise, validates the resulting manifest via [ManifestLoader], writes it
     * back atomically, and returns the normalized coordinate that was added.
     */
    public fun addDependency(
        manifestFile: File,
        coordinate: String,
        spec: DependencySpec = DependencySpec.Bom(),
        test: Boolean = false,
    ): String {
        require(manifestFile.isFile) { "Manifest file not found: ${manifestFile.absolutePath}" }
        val normalizedCoord = ManifestLoader.normalizeDependencyCoordinate(coordinate)
        val format =
            if (manifestFile.extension.equals("toml", ignoreCase = true)) {
                ManifestFormat.Toml
            } else {
                ManifestFormat.Jsonc
            }
        val sectionKey = if (test) "testDependencies" else "dependencies"
        val original = manifestFile.readText()
        val updated =
            when (format) {
                ManifestFormat.Jsonc ->
                    addDependencyToJsonc(original, normalizedCoord, spec, sectionKey)
                ManifestFormat.Toml ->
                    addDependencyToToml(original, normalizedCoord, spec, sectionKey)
            }
        // Validate round-trip before overwriting the user's manifest.
        ManifestLoader.parseString(updated, format, manifestFile.name)
        writeTextAtomically(manifestFile, updated)
        return normalizedCoord
    }

    internal fun addDependencyToJsonc(
        source: String,
        coord: String,
        spec: DependencySpec,
        sectionKey: String = "dependencies",
    ): String {
        val renderedValue = renderJsoncSpec(spec)
        val quotedCoord = quoteJson(coord)
        val entryLine = "    $quotedCoord: $renderedValue,"

        val rootOpen =
            findFirstNonCommentChar(source, 0, source.length)?.takeIf { source[it] == '{' }
                ?: throw ManifestParseException("Invalid crow.jsonc: missing root '{'")
        val rootClose =
            findMatchingDelim(source, rootOpen, '{', '}')
                ?: throw ManifestParseException("Invalid crow.jsonc: missing root closing '}'")

        val depsSpan = findTopLevelObjectProperty(source, rootOpen, rootClose, sectionKey)
        if (depsSpan != null) {
            val (openBrace, closeBrace) = depsSpan
            val existing = findJsoncDependencyEntry(source, openBrace, closeBrace, coord)
            if (existing != null) {
                return source.substring(0, existing.first) +
                    "$quotedCoord: $renderedValue" +
                    source.substring(existing.second)
            }
            return insertIntoJsoncObject(
                source,
                openBrace,
                closeBrace,
                entryLine,
                closingIndent = "  ",
            )
        }

        // No section block yet: insert before the root closing `}`.
        val block = "  \"$sectionKey\": {\n$entryLine\n  },"
        return insertIntoJsoncObject(source, rootOpen, rootClose, block, closingIndent = "")
    }

    internal fun addDependencyToToml(
        source: String,
        coord: String,
        spec: DependencySpec,
        sectionKey: String = "dependencies",
    ): String {
        val renderedValue = renderTomlSpec(spec)
        val quotedCoord = quoteJson(coord)
        val keyExpr = "$quotedCoord = $renderedValue"
        val headerRegex = Regex("""(?m)^\s*\[${Regex.escape(sectionKey)}\]\s*(?:#.*)?$""")
        val headerMatch = headerRegex.find(source)
        if (headerMatch != null) {
            val sectionStart = headerMatch.range.last + 1
            val nextHeader =
                Regex("""(?m)^\s*\[[A-Za-z0-9_.\-"\s]+\]\s*(?:#.*)?$""").find(source, sectionStart)
            val sectionEnd = nextHeader?.range?.first ?: source.length
            val section = source.substring(sectionStart, sectionEnd)

            val candidateKeys = buildList {
                add(Regex.escape(quotedCoord))
                if (coord.startsWith("build.crow:crow-")) {
                    val short = coord.removePrefix("build.crow:")
                    add(Regex.escape(quoteJson(short)))
                    add(Regex.escape(short))
                }
            }
            val existingRegex =
                Regex("""(?m)^[ \t]*(?:${candidateKeys.joinToString("|")})[ \t]*=[^\n]*""")
            val existing = existingRegex.find(section)
            val newSection =
                if (existing != null) {
                    section.replaceRange(existing.range, keyExpr)
                } else {
                    val trimmed = section.trimEnd()
                    val body = if (trimmed.isEmpty()) "\n$keyExpr\n" else "$trimmed\n$keyExpr\n"
                    if (nextHeader != null) "$body\n" else body
                }
            return source.substring(0, sectionStart) + newSection + source.substring(sectionEnd)
        }

        val trimmed = source.trimEnd()
        return "$trimmed\n\n[$sectionKey]\n$keyExpr\n"
    }

    internal fun insertIntoJsoncObject(
        source: String,
        openBrace: Int,
        closeBrace: Int,
        entryLine: String,
        closingIndent: String,
    ): String {
        val lastTokIdx = findLastSignificantChar(source, openBrace + 1, closeBrace)
        if (lastTokIdx == null) {
            return source.substring(0, openBrace + 1) +
                "\n$entryLine\n$closingIndent" +
                source.substring(closeBrace)
        }
        val needsComma = source[lastTokIdx] != ','
        val withComma =
            if (needsComma) {
                source.substring(0, lastTokIdx + 1) +
                    "," +
                    source.substring(lastTokIdx + 1, closeBrace)
            } else {
                source.substring(0, closeBrace)
            }
        val trimmedTail = withComma.trimEnd()
        return "$trimmedTail\n$entryLine\n$closingIndent" + source.substring(closeBrace)
    }

    private fun findTopLevelObjectProperty(
        src: String,
        objOpen: Int,
        objClose: Int,
        propertyName: String,
    ): Pair<Int, Int>? {
        var i = objOpen + 1
        while (i < objClose) {
            i = skipWhitespaceAndComments(src, i, objClose)
            if (i >= objClose) break
            if (src[i] == ',') {
                i++
                continue
            }
            if (src[i] != '"') {
                i++
                continue
            }
            val keyEnd = findStringEnd(src, i, objClose) ?: return null
            val rawKey = src.substring(i + 1, keyEnd)
            val colonIdx = skipWhitespaceAndComments(src, keyEnd + 1, objClose)
            if (colonIdx >= objClose || src[colonIdx] != ':') {
                i = keyEnd + 1
                continue
            }
            val valStart = skipWhitespaceAndComments(src, colonIdx + 1, objClose)
            if (valStart >= objClose) return null
            val valEnd = findJsoncValueEnd(src, valStart, objClose) ?: return null
            if (rawKey == propertyName && src[valStart] == '{') {
                return valStart to (valEnd - 1)
            }
            i = valEnd
        }
        return null
    }

    private fun findJsoncDependencyEntry(
        src: String,
        objOpen: Int,
        objClose: Int,
        normalizedCoord: String,
    ): Pair<Int, Int>? {
        var i = objOpen + 1
        while (i < objClose) {
            i = skipWhitespaceAndComments(src, i, objClose)
            if (i >= objClose) break
            if (src[i] == ',') {
                i++
                continue
            }
            if (src[i] != '"') {
                i++
                continue
            }
            val keyStart = i
            val keyEnd = findStringEnd(src, i, objClose) ?: return null
            val rawKey = src.substring(i + 1, keyEnd)
            val colonIdx = skipWhitespaceAndComments(src, keyEnd + 1, objClose)
            if (colonIdx >= objClose || src[colonIdx] != ':') {
                i = keyEnd + 1
                continue
            }
            val valStart = skipWhitespaceAndComments(src, colonIdx + 1, objClose)
            if (valStart >= objClose) return null
            val valEnd = findJsoncValueEnd(src, valStart, objClose) ?: return null
            if (ManifestLoader.normalizeDependencyCoordinate(rawKey) == normalizedCoord) {
                return keyStart to valEnd
            }
            i = valEnd
        }
        return null
    }

    internal fun findJsoncValueEnd(src: String, start: Int, limit: Int): Int? {
        if (start >= limit) return null
        return when (src[start]) {
            '"' -> findStringEnd(src, start, limit)?.plus(1)
            '{' -> findMatchingDelim(src, start, '{', '}', limit)?.plus(1)
            '[' -> findMatchingDelim(src, start, '[', ']', limit)?.plus(1)
            else -> {
                var i = start
                while (
                    i < limit && src[i] !in charArrayOf(',', '}', ']', '\n', '\r', ' ', '\t', '/')
                ) {
                    i++
                }
                i
            }
        }
    }

    internal fun findFirstNonCommentChar(src: String, from: Int, limit: Int): Int? {
        val idx = skipWhitespaceAndComments(src, from, limit)
        return if (idx < limit) idx else null
    }

    private fun findLastSignificantChar(src: String, from: Int, limit: Int): Int? {
        var i = from
        var last: Int? = null
        while (i < limit) {
            val c = src[i]
            when {
                c.isWhitespace() -> i++
                c == '/' && i + 1 < limit && src[i + 1] == '/' -> {
                    val nl = src.indexOf('\n', i + 2)
                    i = if (nl < 0 || nl >= limit) limit else nl + 1
                }
                c == '/' && i + 1 < limit && src[i + 1] == '*' -> {
                    val end = src.indexOf("*/", i + 2)
                    i = if (end < 0 || end + 2 > limit) limit else end + 2
                }
                c == '"' -> {
                    val strEnd = findStringEnd(src, i, limit) ?: return last
                    last = strEnd
                    i = strEnd + 1
                }
                else -> {
                    last = i
                    i++
                }
            }
        }
        return last
    }

    internal fun skipWhitespaceAndComments(src: String, start: Int, limit: Int): Int {
        var i = start
        while (i < limit) {
            val c = src[i]
            when {
                c.isWhitespace() -> i++
                c == '/' && i + 1 < limit && src[i + 1] == '/' -> {
                    val nl = src.indexOf('\n', i + 2)
                    i = if (nl < 0 || nl >= limit) limit else nl + 1
                }
                c == '/' && i + 1 < limit && src[i + 1] == '*' -> {
                    val end = src.indexOf("*/", i + 2)
                    i = if (end < 0 || end + 2 > limit) limit else end + 2
                }
                else -> return i
            }
        }
        return i
    }

    internal fun findStringEnd(src: String, openQuote: Int, limit: Int): Int? {
        var i = openQuote + 1
        var escaped = false
        while (i < limit) {
            val c = src[i]
            if (escaped) {
                escaped = false
            } else if (c == '\\') {
                escaped = true
            } else if (c == '"') {
                return i
            }
            i++
        }
        return null
    }

    internal fun findMatchingDelim(
        src: String,
        openIdx: Int,
        openChar: Char,
        closeChar: Char,
        limit: Int = src.length,
    ): Int? {
        var depth = 0
        var i = openIdx
        var inStr = false
        var escaped = false
        while (i < limit) {
            val c = src[i]
            if (inStr) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inStr = false
                }
            } else {
                when {
                    c == '"' -> inStr = true
                    c == '/' && i + 1 < limit && src[i + 1] == '/' -> {
                        val nl = src.indexOf('\n', i + 2)
                        i = if (nl < 0 || nl >= limit) limit else nl
                    }
                    c == '/' && i + 1 < limit && src[i + 1] == '*' -> {
                        val end = src.indexOf("*/", i + 2)
                        if (end < 0 || end + 2 > limit) return null
                        i = end + 1
                    }
                    c == openChar -> depth++
                    c == closeChar -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return null
    }

    /** Writes [content] to [dest] through a temp file and an atomic move (also used to roll back). */
    internal fun writeTextAtomically(dest: File, content: String) {
        val parent = dest.absoluteFile.parentFile
        parent?.mkdirs()
        val tmp =
            File(
                parent ?: File("."),
                "${dest.name}.tmp-${ProcessHandle.current().pid()}-${System.nanoTime()}",
            )
        try {
            tmp.writeText(content)
            try {
                Files.move(
                    tmp.toPath(),
                    dest.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    internal fun quoteJson(text: String): String = ConfigNode.StringNode(text).toCanonicalJson()

    private fun renderJsoncSpec(spec: DependencySpec): String =
        when (spec) {
            is DependencySpec.Bom ->
                if (spec.excludes.isEmpty()) {
                    "\"bom\""
                } else {
                    """{ "bom": true, "excludes": [${spec.excludes.joinToString(", ") { quoteJson(it) }}] }"""
                }
            is DependencySpec.Version ->
                if (spec.excludes.isEmpty()) {
                    quoteJson(spec.version)
                } else {
                    """{ "version": ${quoteJson(spec.version)}, "excludes": [${spec.excludes.joinToString(", ") { quoteJson(it) }}] }"""
                }
            is DependencySpec.LocalPath -> """{ "path": ${quoteJson(spec.path)} }"""
        }

    private fun renderTomlSpec(spec: DependencySpec): String =
        when (spec) {
            is DependencySpec.Bom ->
                if (spec.excludes.isEmpty()) {
                    "\"bom\""
                } else {
                    """{ bom = true, excludes = [${spec.excludes.joinToString(", ") { quoteJson(it) }}] }"""
                }
            is DependencySpec.Version ->
                if (spec.excludes.isEmpty()) {
                    quoteJson(spec.version)
                } else {
                    """{ version = ${quoteJson(spec.version)}, excludes = [${spec.excludes.joinToString(", ") { quoteJson(it) }}] }"""
                }
            is DependencySpec.LocalPath -> """{ path = ${quoteJson(spec.path)} }"""
        }
}
