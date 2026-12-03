package crow.build.manifest

import crow.build.manifest.CrowManifestEditor.findFirstNonCommentChar
import crow.build.manifest.CrowManifestEditor.findJsoncValueEnd
import crow.build.manifest.CrowManifestEditor.findMatchingDelim
import crow.build.manifest.CrowManifestEditor.findStringEnd
import crow.build.manifest.CrowManifestEditor.quoteJson
import crow.build.manifest.CrowManifestEditor.skipWhitespaceAndComments
import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import crow.codegen.CrowVersion
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.ManifestParseException
import java.io.File

/** One value `crow upgrade project` changes in a manifest: [key] goes from [from] to [to]. */
internal data class ManifestVersionChange(val key: String, val from: String, val to: String)

/**
 * A project's Crow version (`"crow"` in `crow.jsonc`) against the toolchain running it.
 *
 * Crow's compiler plugin always comes from the installed toolchain, but the libraries come from
 * the project's version, so a difference builds new compiler output against older (or newer)
 * runtime libraries. That works while the plugin emits nothing the libraries lack, so the CLI
 * warns and offers to move an older project to the toolchain's version ([update]).
 */
internal object ProjectVersion {
    /** How the project's version compares with the toolchain's. */
    enum class Relation {
        Same,
        /** The project names an older Crow than the toolchain: [update] moves it forward. */
        Older,
        /** The project names a newer Crow than the toolchain: upgrade the toolchain instead. */
        Newer,
    }

    /**
     * The comparison for one project. [changes] is what [update] would write, and is empty unless
     * the project is [Relation.Older].
     */
    data class Status(
        val manifestFile: File,
        val projectVersion: String,
        val toolchainVersion: String,
        val relation: Relation,
        val changes: List<ManifestVersionChange>,
    )

    /** Compares [projectDir]'s manifest with the toolchain; throws when it can't be loaded. */
    fun status(
        projectDir: File,
        toolchainVersion: String = CrowVersion.CURRENT,
        kotlinVersion: String = CrowVersion.KOTLIN,
    ): Status {
        val loaded = ManifestLoader.load(projectDir)
        val projectVersion = loaded.manifest.crow.version
        val cmp = MavenResolver.compareVersions(projectVersion, toolchainVersion)
        val relation =
            when {
                cmp == 0 -> Relation.Same
                cmp < 0 -> Relation.Older
                else -> Relation.Newer
            }
        val changes =
            when (relation) {
                Relation.Newer -> emptyList()
                Relation.Older ->
                    align(loaded.file.readText(), loaded.format, toolchainVersion, kotlinVersion)
                        .second + gradleChanges(projectDir, toolchainVersion)
                Relation.Same -> gradleChanges(projectDir, toolchainVersion)
            }
        val effectiveRelation =
            if (relation == Relation.Same && changes.isNotEmpty()) Relation.Older else relation
        return Status(loaded.file, projectVersion, toolchainVersion, effectiveRelation, changes)
    }

    /**
     * Moves [projectDir]'s manifest to [toolchainVersion]: the `"crow"` version, any explicit
     * `"kotlin"` and `kotlin-test` versions (they must match the Kotlin compiler), and, for a
     * pre-release, Crow's own repository (pre-release libraries are published only there).
     * When Gradle files (`build.gradle.kts`, `settings.gradle.kts`) are present, updates pinned
     * `build.crow.app` / `build.crow.routes` plugin versions and (for a pre-release) adds Crow's
     * repository to `settings.gradle.kts` as well.
     * Comments and layout are kept; the manifest is validated before it replaces the file. Returns
     * the changes made (none when the project already matches). A project on a newer Crow is left
     * alone and reported as [Relation.Newer].
     */
    fun update(
        projectDir: File,
        toolchainVersion: String = CrowVersion.CURRENT,
        kotlinVersion: String = CrowVersion.KOTLIN,
    ): Status {
        val current = status(projectDir, toolchainVersion, kotlinVersion)
        // Never a downgrade: a project on a newer Crow needs a newer crow, not an older manifest.
        if (current.relation == Relation.Newer) return current
        val loaded = ManifestLoader.load(projectDir)
        val (text, manifestChanges) =
            align(loaded.file.readText(), loaded.format, toolchainVersion, kotlinVersion)
        if (manifestChanges.isNotEmpty()) {
            ManifestLoader.parseString(text, loaded.format, loaded.file.name)
            CrowManifestEditor.writeTextAtomically(loaded.file, text)
        }
        val allChanges = ArrayList(manifestChanges)
        val buildGradle = File(projectDir, "build.gradle.kts")
        if (buildGradle.isFile) {
            val (updatedBuild, buildChanges) =
                alignGradleBuildScript(buildGradle.readText(), toolchainVersion)
            if (buildChanges.isNotEmpty()) {
                CrowManifestEditor.writeTextAtomically(buildGradle, updatedBuild)
                allChanges += buildChanges
            }
        }
        val settingsGradle = File(projectDir, "settings.gradle.kts")
        if (settingsGradle.isFile) {
            val (updatedSettings, settingsChanges) =
                alignGradleSettings(settingsGradle.readText(), toolchainVersion)
            if (settingsChanges.isNotEmpty()) {
                CrowManifestEditor.writeTextAtomically(settingsGradle, updatedSettings)
                allChanges += settingsChanges
            }
        }
        return Status(
            loaded.file,
            loaded.manifest.crow.version,
            toolchainVersion,
            if (allChanges.isEmpty()) Relation.Same else Relation.Older,
            allChanges,
        )
    }

    /** The manifest text moved to [crow] and [kotlin], and what changed. */
    internal fun align(
        source: String,
        format: ManifestFormat,
        crow: String,
        kotlin: String,
    ): Pair<String, List<ManifestVersionChange>> =
        when (format) {
            ManifestFormat.Jsonc -> alignJsonc(source, crow, kotlin)
            ManifestFormat.Toml -> alignToml(source, crow, kotlin)
        }

    private fun isKotlinTest(coordinate: String): Boolean {
        val parts = coordinate.trim().split(':')
        return parts.size >= 2 &&
            parts[0] == "org.jetbrains.kotlin" &&
            parts[1].startsWith("kotlin-test")
    }

    private class Span(val start: Int, val end: Int)

    private class Edit(val start: Int, val end: Int, val text: String)

    /** Top-level properties of the JSONC object between [open] and [close] (its braces). */
    private fun properties(src: String, open: Int, close: Int): LinkedHashMap<String, Span> {
        val out = LinkedHashMap<String, Span>()
        var i = open + 1
        while (i < close) {
            i = skipWhitespaceAndComments(src, i, close)
            if (i >= close) break
            if (src[i] != '"') {
                i++
                continue
            }
            val keyEnd = findStringEnd(src, i, close) ?: break
            val key = src.substring(i + 1, keyEnd)
            val colon = skipWhitespaceAndComments(src, keyEnd + 1, close)
            if (colon >= close || src[colon] != ':') {
                i = keyEnd + 1
                continue
            }
            val valueStart = skipWhitespaceAndComments(src, colon + 1, close)
            val valueEnd = findJsoncValueEnd(src, valueStart, close) ?: break
            out[key] = Span(valueStart, valueEnd)
            i = valueEnd
        }
        return out
    }

    private fun alignJsonc(
        src: String,
        crow: String,
        kotlin: String,
    ): Pair<String, List<ManifestVersionChange>> {
        val rootOpen =
            findFirstNonCommentChar(src, 0, src.length)?.takeIf { src[it] == '{' }
                ?: throw ManifestParseException("Invalid crow.jsonc: missing root '{'")
        val rootClose =
            findMatchingDelim(src, rootOpen, '{', '}')
                ?: throw ManifestParseException("Invalid crow.jsonc: missing root closing '}'")
        val edits = mutableListOf<Edit>()
        val changes = mutableListOf<ManifestVersionChange>()

        fun setString(span: Span, key: String, target: String) {
            if (src[span.start] != '"') return
            val current = src.substring(span.start + 1, span.end - 1)
            if (current == target || current.equals("bom", ignoreCase = true)) return
            edits += Edit(span.start, span.end, quoteJson(target))
            changes += ManifestVersionChange(key, current, target)
        }

        fun inner(span: Span): LinkedHashMap<String, Span>? =
            if (src[span.start] == '{') properties(src, span.start, span.end - 1) else null

        val root = properties(src, rootOpen, rootClose)
        root["crow"]?.let { crowSpan ->
            setString(crowSpan, "crow", crow)
            inner(crowSpan)?.let { table ->
                table["version"]?.let { setString(it, "crow", crow) }
                table["kotlin"]?.let { setString(it, "kotlin", kotlin) }
            }
        }
        root["kotlin"]?.let { setString(it, "kotlin", kotlin) }
        root["testDependencies"]?.let(::inner)?.forEach { (coordinate, span) ->
            if (!isKotlinTest(coordinate)) return@forEach
            setString(span, coordinate, kotlin)
            inner(span)?.get("version")?.let { setString(it, coordinate, kotlin) }
        }

        val repo = ProjectScaffolder.PRE_RELEASE_REPOSITORY
        if (ProjectScaffolder.isPreRelease(crow) && !src.contains("\"$repo\"")) {
            val repos = root["repositories"]
            if (repos != null && src[repos.start] == '[') {
                val first = skipWhitespaceAndComments(src, repos.start + 1, repos.end - 1)
                val separator = if (first >= repos.end - 1) "" else ", "
                edits += Edit(repos.start + 1, repos.start + 1, quoteJson(repo) + separator)
            } else if (repos == null) {
                // Crow's default list is Maven Central then Google; the pre-release repository goes
                // first, as `crow new` writes it for a pre-release.
                val line =
                    "\n  \"repositories\": [${quoteJson(repo)}, \"mavenCentral\", \"google\"],"
                val crowSpan = root["crow"]
                val afterCrow =
                    crowSpan?.let { skipWhitespaceAndComments(src, it.end, rootClose) }
                if (afterCrow != null && afterCrow < rootClose && src[afterCrow] == ',') {
                    // After the whole `"crow"` line, so a trailing comment stays with it.
                    val newline = src.indexOf('\n', afterCrow).takeIf { it in 0 until rootClose }
                    val rest = newline?.let { src.substring(afterCrow + 1, it).trim() }
                    val at =
                        if (rest != null && (rest.isEmpty() || rest.startsWith("//"))) newline
                        else afterCrow + 1
                    edits += Edit(at, at, line)
                } else {
                    edits += Edit(rootOpen + 1, rootOpen + 1, line)
                }
            }
            if (repos == null || src[repos.start] == '[') {
                changes += ManifestVersionChange("repositories", "", repo)
            }
        }
        return applyEdits(src, edits) to changes
    }

    private fun alignToml(
        src: String,
        crow: String,
        kotlin: String,
    ): Pair<String, List<ManifestVersionChange>> {
        val edits = mutableListOf<Edit>()
        val changes = mutableListOf<ManifestVersionChange>()
        val header = Regex("""^\s*\[\s*([A-Za-z0-9_.\-]+)\s*]\s*(?:#.*)?$""")
        val stringKey = Regex("""^(\s*"?([A-Za-z0-9_.:\-]+)"?\s*=\s*)"([^"]*)"""")
        val inlineVersion = Regex("""(\bversion\s*=\s*)"([^"]*)"""")
        var section = ""
        var offset = 0
        var rootReposLine: Pair<Int, String>? = null
        var rootCrowLineEnd: Int? = null
        for (line in src.split('\n')) {
            val lineStart = offset
            offset += line.length + 1
            val h = header.find(line)
            if (h != null) {
                section = h.groupValues[1]
                continue
            }
            val m = stringKey.find(line) ?: continue
            val key = m.groupValues[2]
            val valueStart = lineStart + m.groupValues[1].length
            val current = m.groupValues[3]
            fun set(changeKey: String, target: String, start: Int, value: String) {
                if (value == target || value.equals("bom", ignoreCase = true)) return
                edits += Edit(start, start + value.length + 2, quoteJson(target))
                changes += ManifestVersionChange(changeKey, value, target)
            }
            when {
                section == "" && key == "crow" -> {
                    set("crow", crow, valueStart, current)
                    rootCrowLineEnd = lineStart + line.length
                }
                section == "" && key == "kotlin" -> set("kotlin", kotlin, valueStart, current)
                section == "crow" && key == "version" -> set("crow", crow, valueStart, current)
                section == "crow" && key == "kotlin" -> set("kotlin", kotlin, valueStart, current)
                section == "testDependencies" && isKotlinTest(key) ->
                    set(key, kotlin, valueStart, current)
            }
            if (section == "" && key == "repositories") rootReposLine = lineStart to line
        }
        // `"coordinate" = { version = "…" }` in [testDependencies].
        section = ""
        offset = 0
        for (line in src.split('\n')) {
            val lineStart = offset
            offset += line.length + 1
            val h = header.find(line)
            if (h != null) {
                section = h.groupValues[1]
                continue
            }
            if (section != "testDependencies") continue
            val key = Regex("""^\s*"?([A-Za-z0-9_.:\-]+)"?\s*=\s*\{""").find(line)?.groupValues?.get(1)
            if (key == null || !isKotlinTest(key)) continue
            val v = inlineVersion.find(line) ?: continue
            val value = v.groupValues[2]
            if (value == kotlin) continue
            val start = lineStart + v.range.first + v.groupValues[1].length
            edits += Edit(start, start + value.length + 2, quoteJson(kotlin))
            changes += ManifestVersionChange(key, value, kotlin)
        }

        // `repositories = [...]` arrays in TOML use JSON string syntax in Crow's manifests.
        val repo = ProjectScaffolder.PRE_RELEASE_REPOSITORY
        if (ProjectScaffolder.isPreRelease(crow) && !src.contains("\"$repo\"")) {
            val reposLine = rootReposLine
            if (reposLine != null) {
                val bracket = reposLine.second.indexOf('[')
                if (bracket >= 0) {
                    val rest = reposLine.second.substring(bracket + 1).trimStart()
                    val separator = if (rest.startsWith("]")) "" else ", "
                    val at = reposLine.first + bracket + 1
                    edits += Edit(at, at, quoteJson(repo) + separator)
                    changes += ManifestVersionChange("repositories", "", repo)
                }
            } else {
                val at = rootCrowLineEnd ?: 0
                val text = "repositories = [${quoteJson(repo)}, \"mavenCentral\", \"google\"]"
                edits += if (rootCrowLineEnd != null) Edit(at, at, "\n$text") else Edit(0, 0, "$text\n")
                changes += ManifestVersionChange("repositories", "", repo)
            }
        }
        return applyEdits(src, edits) to changes
    }

    private val GRADLE_CROW_PLUGIN_VERSION =
        Regex(
            """(id\s*\(\s*"(build\.crow\.(?:app|routes))"\s*\)\s*(?:\.\s*version\s*\(|\s+version\s+))"([^"]*)""""
        )

    private fun gradleChanges(projectDir: File, crow: String): List<ManifestVersionChange> {
        val out = ArrayList<ManifestVersionChange>()
        val buildGradle = File(projectDir, "build.gradle.kts")
        if (buildGradle.isFile) {
            out += alignGradleBuildScript(buildGradle.readText(), crow).second
        }
        val settingsGradle = File(projectDir, "settings.gradle.kts")
        if (settingsGradle.isFile) {
            out += alignGradleSettings(settingsGradle.readText(), crow).second
        }
        return out
    }

    /**
     * Updates pinned `id("build.crow.app") version "..."` / `id("build.crow.routes") version "..."`
     * entries in `build.gradle.kts` forward to [crow], leaving comments, AGP versions, and any
     * newer version untouched.
     */
    internal fun alignGradleBuildScript(
        src: String,
        crow: String,
    ): Pair<String, List<ManifestVersionChange>> {
        val edits = mutableListOf<Edit>()
        val changes = mutableListOf<ManifestVersionChange>()
        for (match in GRADLE_CROW_PLUGIN_VERSION.findAll(src)) {
            val lineStart = src.lastIndexOf('\n', match.range.first).let { if (it < 0) 0 else it + 1 }
            val prefixOnLine = src.substring(lineStart, match.range.first)
            if ("//" in prefixOnLine) continue
            val pluginId = match.groupValues[2]
            val current = match.groupValues[3]
            if (current == crow || MavenResolver.compareVersions(current, crow) >= 0) continue
            val verGroup = match.groups[3] ?: continue
            edits += Edit(verGroup.range.first, verGroup.range.last + 1, crow)
            changes += ManifestVersionChange("build.gradle.kts ($pluginId)", current, crow)
        }
        return applyEdits(src, edits) to changes
    }

    /**
     * For a pre-release [crow], adds `maven("https://maven.crow.build")` to `pluginManagement` and
     * `dependencyResolutionManagement` `repositories { ... }` blocks in `settings.gradle.kts` when
     * not already present.
     */
    internal fun alignGradleSettings(
        src: String,
        crow: String,
    ): Pair<String, List<ManifestVersionChange>> {
        val repo = ProjectScaffolder.PRE_RELEASE_REPOSITORY
        if (!ProjectScaffolder.isPreRelease(crow)) {
            return src to emptyList()
        }
        val edits = mutableListOf<Edit>()
        for (sectionName in listOf("pluginManagement", "dependencyResolutionManagement")) {
            val sectionRegex = Regex("""\b$sectionName\s*\{""")
            val sectionMatch = sectionRegex.find(src) ?: continue
            val sectionOpen = sectionMatch.range.last
            val sectionClose = findMatchingDelim(src, sectionOpen, '{', '}') ?: continue
            val reposRegex = Regex("""\brepositories\s*\{""")
            val reposMatch = reposRegex.find(src, sectionOpen + 1) ?: continue
            if (reposMatch.range.last >= sectionClose) continue
            val reposOpen = reposMatch.range.last
            val reposClose = findMatchingDelim(src, reposOpen, '{', '}') ?: continue
            val reposBody = src.substring(reposOpen + 1, reposClose)
            val alreadyConfigured =
                reposBody.lineSequence().any { line ->
                    val trimmed = line.trimStart()
                    !trimmed.startsWith("//") && trimmed.contains(repo)
                }
            if (alreadyConfigured) continue
            val lineStart = src.lastIndexOf('\n', reposMatch.range.first).let { if (it < 0) 0 else it + 1 }
            val reposIndent = src.substring(lineStart, reposMatch.range.first).takeWhile { it == ' ' || it == '\t' }
            val entryIndent = "$reposIndent    "
            edits += Edit(reposOpen + 1, reposOpen + 1, "\n${entryIndent}maven(\"$repo\")")
        }
        if (edits.isEmpty()) return src to emptyList()
        return applyEdits(src, edits) to
            listOf(ManifestVersionChange("settings.gradle.kts (repositories)", "", repo))
    }

    private fun applyEdits(src: String, edits: List<Edit>): String {
        val sb = StringBuilder(src)
        for (e in edits.sortedByDescending { it.start }) sb.replace(e.start, e.end, e.text)
        return sb.toString()
    }
}
