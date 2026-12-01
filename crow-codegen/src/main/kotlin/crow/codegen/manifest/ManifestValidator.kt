package crow.codegen.manifest

import crow.codegen.app.CrowBackupResources
import crow.codegen.app.CrowSystemManifestContributor
import crow.codegen.app.CrowThemeResources
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * A single semantic validation failure reported by [ManifestValidator].
 *
 * @property path Field/element path from the manifest root (for example `["android", "minSdk"]` or
 *   `["targets", "[1]"]`).
 * @property code Stable machine-readable error code matching Crow's schema conventions
 *   (`"required"`, `"invalid_regex"`, `"out_of_range"`, `"too_small"`, `"duplicate"`,
 *   `"sdk_order"`).
 * @property message Human-readable error message.
 * @property span Source location inside `crow.jsonc` / `crow.toml` when validated alongside a raw
 *   AST.
 */
public data class ManifestValidationIssue(
    public val path: List<String>,
    public val code: String,
    public val message: String,
    public val span: SourceSpan? = null,
) {
    /** Dot/bracket formatted key path (for example `"android.permissions[0]"`). */
    public val pathString: String
        get() = buildString {
            for (seg in path) {
                if (seg.startsWith("[")) {
                    append(seg)
                } else {
                    if (isNotEmpty()) append('.')
                    append(seg)
                }
            }
        }

    /** Formats this issue with its source position (when known) and key path. */
    public fun format(): String {
        val loc = span?.let { "$it: " }.orEmpty()
        val p = pathString
        return if (p.isEmpty()) "$loc$message" else "$loc$p: $message"
    }
}

/**
 * Authoritative pure-Kotlin semantic validator for [CrowManifest].
 *
 * Enforces the single source of validation rules for both `:crow-build` and `crow.app` without
 * depending on `:crow-schema`. Rule codes, messages, and key paths match `CrowManifestSchema`.
 */
public object ManifestValidator {
    private val NAME_REGEX = Regex("""^[A-Za-z][A-Za-z0-9_.-]*$""")
    private val PACKAGE_REGEX = Regex("""^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$""")
    private val COORD_KEY_REGEX = Regex("""^[A-Za-z0-9_.-]+(:[A-Za-z0-9_.-]+)?$""")
    private const val MAX_SYMLINK_HOPS: Int = 40

    /**
     * Validation issue code emitted when a manifest file/directory path escapes the project root.
     */
    public const val PATH_OUTSIDE_PROJECT_CODE: String = "path_outside_project"

    /**
     * Human-readable error message emitted when a manifest file/directory path escapes the project
     * root.
     */
    public const val PATH_OUTSIDE_PROJECT_MESSAGE: String =
        "Path must stay inside the project directory"

    /**
     * Validates [manifest] against all semantic manifest rules, returning an empty list when valid
     * or every [ManifestValidationIssue] found (annotated with [SourceSpan] from [rawAst] when
     * known).
     *
     * When [projectDir] is provided (as in [ManifestLoader.load] and [ManifestLoader.loadFile]),
     * project file/directory path fields are also resolved canonically (following symlinks) and
     * required to stay inside [projectDir].
     */
    public fun validate(
        manifest: CrowManifest,
        rawAst: ConfigNode.ObjectNode? = null,
        projectDir: File? = null,
    ): List<ManifestValidationIssue> {
        val issues = ArrayList<ManifestValidationIssue>()

        fun add(path: List<String>, code: String, message: String) {
            issues +=
                ManifestValidationIssue(
                    path = path,
                    code = code,
                    message = message,
                    span = rawAst?.let { resolveSpan(it, path) },
                )
        }

        fun checkNonBlank(path: List<String>, value: String) {
            if (value.isBlank()) add(path, "required", "Must not be blank")
        }

        fun checkRegex(path: List<String>, value: String, regex: Regex, message: String) {
            if (!regex.matches(value)) add(path, "invalid_regex", message)
        }

        fun checkInRange(path: List<String>, value: Int, range: IntRange) {
            if (value !in range) {
                add(path, "out_of_range", "Must be between ${range.first} and ${range.last}")
            }
        }

        fun checkPositive(path: List<String>, value: Int) {
            if (value <= 0) add(path, "too_small", "Must be greater than 0")
        }

        fun checkNonNegative(path: List<String>, value: Int) {
            if (value < 0) add(path, "too_small", "Must be 0 or greater")
        }

        fun checkNonBlankList(basePath: List<String>, values: List<String>) {
            values.forEachIndexed { idx, value ->
                if (value.isBlank()) add(basePath + "[$idx]", "required", "Must not be blank")
            }
        }

        fun checkProjectPath(path: List<String>, raw: String) {
            if (raw.isBlank()) {
                add(path, "required", "Must not be blank")
                return
            }
            if (!isLexicallyInsideProject(raw)) {
                add(path, PATH_OUTSIDE_PROJECT_CODE, PATH_OUTSIDE_PROJECT_MESSAGE)
                return
            }
            if (projectDir != null && !isCanonicallyInsideProject(projectDir, raw)) {
                add(path, PATH_OUTSIDE_PROJECT_CODE, PATH_OUTSIDE_PROJECT_MESSAGE)
            }
        }

        fun checkProjectPathList(basePath: List<String>, values: List<String>) {
            values.forEachIndexed { idx, value ->
                checkProjectPath(basePath + "[$idx]", value)
            }
        }

        // $schema (nullable)
        manifest.schemaRef?.let { checkNonBlank(listOf("\$schema"), it) }

        // schemaVersion
        checkInRange(listOf("schemaVersion"), manifest.schemaVersion, 1..1)

        // name
        checkNonBlank(listOf("name"), manifest.name)
        checkRegex(
            listOf("name"),
            manifest.name,
            NAME_REGEX,
            "Project name must start with a letter and use letters, digits, '-', '_', or '.'",
        )

        // version
        checkNonBlank(listOf("version"), manifest.version)

        // package
        checkNonBlank(listOf("package"), manifest.packageName)
        checkRegex(
            listOf("package"),
            manifest.packageName,
            PACKAGE_REGEX,
            "Package must be lowercase dot-separated segments (e.g. com.example.app)",
        )

        // crow / kotlin / jvmTarget
        checkNonBlank(listOf("crow"), manifest.crow.version)
        checkNonBlank(listOf("kotlin"), manifest.crow.kotlinVersion)
        checkInRange(listOf("jvmTarget"), manifest.crow.jvmTarget, 11..25)

        // targets
        if (manifest.targets.isEmpty()) {
            add(listOf("targets"), "too_small", "Must contain at least 1 item(s)")
        }
        val seenTargets = HashSet<String>()
        manifest.targets.forEachIndexed { idx, target ->
            if (!seenTargets.add(target.id)) {
                add(listOf("targets", "[$idx]"), "duplicate", "Duplicate target")
            }
        }

        // android
        val android = manifest.android
        checkInRange(listOf("android", "minSdk"), android.minSdk, 21..40)
        checkInRange(listOf("android", "compileSdk"), android.compileSdk, 26..40)
        checkNonNegative(listOf("android", "compileSdkMinor"), android.compileSdkMinor)
        checkInRange(listOf("android", "targetSdk"), android.targetSdk, 26..40)
        checkPositive(listOf("android", "versionCode"), android.versionCode)
        android.label?.let { checkNonBlank(listOf("android", "label"), it) }
        checkNonBlank(listOf("android", "theme"), android.theme)
        if (!CrowThemeResources.isColor(android.background)) {
            add(listOf("android", "background"), "invalid_regex", CrowThemeResources.COLOR_ERROR)
        }
        android.backgroundDark?.let { dark ->
            if (!CrowThemeResources.isColor(dark)) {
                add(
                    listOf("android", "backgroundDark"),
                    "invalid_regex",
                    CrowThemeResources.COLOR_ERROR,
                )
            }
        }
        android.splash?.let { splash ->
            splash.icon?.let { icon ->
                if (!CrowThemeResources.isIconRef(icon)) {
                    add(
                        listOf("android", "splash", "icon"),
                        "invalid_regex",
                        CrowThemeResources.ICON_REF_ERROR,
                    )
                }
            }
            splash.iconBackground?.let { iconBg ->
                if (!CrowThemeResources.isColor(iconBg)) {
                    add(
                        listOf("android", "splash", "iconBackground"),
                        "invalid_regex",
                        CrowThemeResources.COLOR_ERROR,
                    )
                }
            }
        }
        android.icon?.let { checkNonBlank(listOf("android", "icon"), it) }
        android.roundIcon?.let { checkNonBlank(listOf("android", "roundIcon"), it) }
        // Same checks, order and messages as CrowManifestSchema's android.backup.
        android.backup?.let { backup ->
            for ((key, rules) in
                listOf(
                    "exclude" to backup.exclude,
                    "excludeFromCloud" to backup.excludeFromCloud,
                )) {
                val seen = HashSet<String>()
                rules.forEachIndexed { idx, rule ->
                    val path = listOf("android", "backup", key, "[$idx]")
                    val problem = CrowBackupResources.problem(rule)
                    when {
                        problem != null -> add(path, "invalid_backup_rule", problem)
                        !seen.add(rule) ->
                            add(path, "duplicate", CrowBackupResources.DUPLICATE_RULE)
                    }
                }
            }
            if (backup.exclude.any { it in backup.excludeFromCloud }) {
                add(
                    listOf("android", "backup", "excludeFromCloud"),
                    "duplicate",
                    CrowBackupResources.IN_BOTH_LISTS,
                )
            }
        }
        checkNonBlankList(listOf("android", "permissions"), android.permissions)
        // Same checks, order, and messages as CrowManifestSchema's android.system.
        android.system.foreground?.let { fg ->
            val typesPath = listOf("android", "system", "foreground", "types")
            if (fg.types.isEmpty()) {
                add(typesPath, "too_small", "Must contain at least 1 item(s)")
            }
            val seenTypes = HashSet<String>()
            fg.types.forEachIndexed { idx, type ->
                val elPath = typesPath + "[$idx]"
                when {
                    type !in CrowSystemManifestContributor.ALLOWED_FOREGROUND_TYPES ->
                        add(
                            elPath,
                            "invalid_enum",
                            CrowSystemManifestContributor.INVALID_TYPE_MESSAGE,
                        )
                    !seenTypes.add(type) ->
                        add(
                            elPath,
                            "duplicate",
                            CrowSystemManifestContributor.DUPLICATE_TYPE_MESSAGE,
                        )
                }
            }
            val hasSpecialUse = "specialUse" in fg.types
            if (hasSpecialUse && fg.specialUseReason.isNullOrBlank()) {
                add(
                    listOf("android", "system", "foreground", "specialUseReason"),
                    "required",
                    CrowSystemManifestContributor.SPECIAL_USE_REASON_REQUIRED,
                )
            }
            if (!hasSpecialUse && fg.specialUseReason != null) {
                add(
                    listOf("android", "system", "foreground", "specialUseReason"),
                    "forbidden",
                    CrowSystemManifestContributor.SPECIAL_USE_REASON_FORBIDDEN,
                )
            }
        }
        checkProjectPathList(listOf("android", "proguardFiles"), android.proguardFiles)
        android.signing?.let { s ->
            // The release keystore may live outside the project (and should: never commit it), so
            // unlike source and rule paths it isn't confined; signing only reads it.
            checkNonBlank(listOf("android", "signing", "storeFile"), s.storeFile)
            checkNonBlank(listOf("android", "signing", "keyAlias"), s.keyAlias)
            s.storePasswordEnv?.let {
                checkNonBlank(listOf("android", "signing", "storePasswordEnv"), it)
            }
            s.keyPasswordEnv?.let {
                checkNonBlank(listOf("android", "signing", "keyPasswordEnv"), it)
            }
        }
        if (android.targetSdk < android.minSdk) {
            add(listOf("android", "targetSdk"), "sdk_order", "targetSdk must be >= minSdk")
        }
        if (android.compileSdk < android.minSdk) {
            add(listOf("android", "compileSdk"), "sdk_order", "compileSdk must be >= minSdk")
        }
        if (android.splash != null && android.theme != CrowThemeResources.THEME) {
            add(
                listOf("android", "splash"),
                "forbidden",
                CrowThemeResources.CUSTOM_THEME_WITH_SPLASH_ERROR,
            )
        }

        // routes
        manifest.routes.dir?.let { checkProjectPath(listOf("routes", "dir"), it) }
        manifest.routes.packageName?.let {
            checkRegex(listOf("routes", "package"), it, PACKAGE_REGEX, "Invalid routes package")
        }

        // symbols
        checkNonBlankList(listOf("symbols", "keep"), manifest.symbols.keep)

        // repositories
        if (manifest.repositories.isEmpty()) {
            add(listOf("repositories"), "too_small", "Must contain at least 1 item(s)")
        }
        manifest.repositories.forEachIndexed { idx, repo ->
            checkNonBlank(listOf("repositories", "[$idx]", "name"), repo.name)
            checkNonBlank(listOf("repositories", "[$idx]", "url"), repo.url)
        }

        // dependencies & testDependencies
        validateDependencyMap(
            "dependencies",
            manifest.dependencies,
            ::add,
            ::checkNonBlank,
            ::checkRegex,
            ::checkNonBlankList,
        )
        validateDependencyMap(
            "testDependencies",
            manifest.testDependencies,
            ::add,
            ::checkNonBlank,
            ::checkRegex,
            ::checkNonBlankList,
        )

        // overrides
        for ((k, v) in manifest.overrides) {
            checkNonBlank(listOf("overrides", k), v)
        }

        // sourceRoots
        checkProjectPathList(listOf("sourceRoots", "main"), manifest.sourceRoots.main)
        checkProjectPathList(listOf("sourceRoots", "test"), manifest.sourceRoots.test)

        return issues
    }

    /**
     * Validates [manifest] and throws [ManifestValidationException] with formatted errors on
     * failure.
     *
     * Pass [projectDir] when validating a manifest on disk so symlink escapes are also rejected.
     */
    public fun validateOrThrow(
        manifest: CrowManifest,
        rawAst: ConfigNode.ObjectNode? = null,
        projectDir: File? = null,
    ): CrowManifest {
        val issues = validate(manifest, rawAst, projectDir)
        if (issues.isNotEmpty()) {
            throw ManifestValidationException(
                errors = issues.map(ManifestValidationIssue::format),
                issues = issues,
            )
        }
        return manifest
    }

    /**
     * Returns `true` iff [rawPath] is a relative path that never climbs above its base directory
     * via `..` segments and contains no NUL byte or root/drive prefix.
     *
     * Shared by [ManifestValidator] and `:crow-build`'s `CrowManifestSchema` so schema validation
     * and manifest loading enforce the exact same lexical containment rules.
     */
    public fun isLexicallyInsideProject(rawPath: String): Boolean {
        if ('\u0000' in rawPath) return false
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("/") || trimmed.startsWith("\\")) return false
        if (trimmed.length >= 2 && trimmed[0].isLetter() && trimmed[1] == ':') return false
        if (File(trimmed).isAbsolute) return false
        var depth = 0
        for (seg in trimmed.split('/', '\\')) {
            when (seg) {
                "",
                "." -> Unit
                ".." -> {
                    depth--
                    if (depth < 0) return false
                }
                else -> depth++
            }
        }
        return true
    }

    /**
     * Resolves [file] to its real path component by component, following symlinks even when
     * trailing segments don't exist yet (a source root not created yet must still not escape
     * through a link), and failing on symlink cycles.
     */
    private fun resolveRealPath(file: File): Path {
        val abs = file.toPath().toAbsolutePath()
        val root = abs.root ?: return abs.normalize()
        val queue = ArrayDeque<String>()
        for (i in 0 until abs.nameCount) {
            queue.addLast(abs.getName(i).toString())
        }
        var resolved = root
        var hops = 0
        while (queue.isNotEmpty()) {
            val seg = queue.removeFirst()
            when (seg) {
                "",
                "." -> continue
                ".." -> resolved = resolved.parent ?: resolved
                else -> {
                    val next = resolved.resolve(seg)
                    if (Files.isSymbolicLink(next)) {
                        hops++
                        if (hops > MAX_SYMLINK_HOPS) {
                            throw IllegalArgumentException(
                                "Too many symlink levels resolving path: ${file.path}"
                            )
                        }
                        val target = Files.readSymbolicLink(next)
                        for (i in target.nameCount - 1 downTo 0) {
                            queue.addFirst(target.getName(i).toString())
                        }
                        if (target.isAbsolute) {
                            resolved = target.root ?: root
                        }
                    } else if (Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                        resolved = next.toRealPath(LinkOption.NOFOLLOW_LINKS)
                    } else {
                        resolved = next
                    }
                }
            }
        }
        return resolved
    }

    private fun isCanonicallyInsideProject(projectDir: File, rawPath: String): Boolean =
        try {
            val canonProject = resolveRealPath(projectDir)
            val resolvedTarget = resolveRealPath(File(canonProject.toFile(), rawPath))
            resolvedTarget.startsWith(canonProject)
        } catch (_: Exception) {
            false
        }

    private fun validateDependencyMap(
        fieldName: String,
        deps: Map<String, DependencySpec>,
        add: (List<String>, String, String) -> Unit,
        checkNonBlank: (List<String>, String) -> Unit,
        checkRegex: (List<String>, String, Regex, String) -> Unit,
        checkNonBlankList: (List<String>, List<String>) -> Unit,
    ) {
        for ((key, spec) in deps) {
            val keyPath = listOf(fieldName, key)
            checkNonBlank(keyPath, key)
            checkRegex(
                keyPath,
                key,
                COORD_KEY_REGEX,
                "Dependency key must be 'group:artifact' or 'crow-*'",
            )
            when (spec) {
                is DependencySpec.Bom -> {
                    checkNonBlankList(keyPath + "excludes", spec.excludes)
                }
                is DependencySpec.Version -> {
                    checkNonBlank(keyPath + "version", spec.version)
                    checkNonBlankList(keyPath + "excludes", spec.excludes)
                }
                is DependencySpec.LocalPath -> {
                    checkNonBlank(keyPath + "path", spec.path)
                }
            }
        }
    }

    private fun resolveSpan(root: ConfigNode.ObjectNode, path: List<String>): SourceSpan? {
        if (path.isEmpty()) return root.span
        // Account for table aliases (`[app]` for name/version/package, `[crow]` for
        // version/kotlin/jvmTarget,
        // `android.compileSdk` for compileSdkMinor, and `passwordEnv` for storePasswordEnv).
        val first = path[0]
        if (path.size == 1 && first in setOf("name", "version", "package")) {
            val direct = root.entries[first]
            if (direct != null) return direct.span
            val appTable = root.entries["app"] as? ConfigNode.ObjectNode
            appTable?.entries?.get(first)?.span?.let {
                return it
            }
            return root.span
        }
        if (path.size == 1 && first == "crow") {
            val crowNode = root.entries["crow"]
            if (crowNode is ConfigNode.ObjectNode) {
                return crowNode.entries["version"]?.span ?: crowNode.span
            }
            return crowNode?.span ?: root.span
        }
        if (path.size == 1 && first in setOf("kotlin", "jvmTarget")) {
            root.entries[first]?.span?.let {
                return it
            }
            val crowTable = root.entries["crow"] as? ConfigNode.ObjectNode
            crowTable?.entries?.get(first)?.span?.let {
                return it
            }
            return root.span
        }

        var current: ConfigNode = root
        for (idx in path.indices) {
            val seg = path[idx]
            val next: ConfigNode? =
                when {
                    seg.startsWith("[") && seg.endsWith("]") -> {
                        val i = seg.substring(1, seg.length - 1).toIntOrNull()
                        (current as? ConfigNode.ArrayNode)?.elements?.getOrNull(i ?: -1)
                    }
                    current is ConfigNode.ObjectNode -> {
                        val obj = current
                        obj.entries[seg]
                            ?: when {
                                seg == "compileSdkMinor" -> obj.entries["compileSdk"]
                                seg == "storePasswordEnv" -> obj.entries["passwordEnv"]
                                idx == 1 &&
                                    (path[0] == "dependencies" ||
                                        path[0] == "testDependencies" ||
                                        path[0] == "overrides") -> {
                                    val shorthand = seg.removePrefix("build.crow:")
                                    obj.entries[shorthand]
                                }
                                else -> null
                            }
                    }
                    else -> null
                }
            if (next == null) return current.span
            current = next
        }
        return current.span
    }
}
