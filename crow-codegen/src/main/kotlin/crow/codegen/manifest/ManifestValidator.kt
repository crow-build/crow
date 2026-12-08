package crow.codegen.manifest

import crow.codegen.app.CrowBackupResources
import crow.codegen.app.CrowConfigGenerator
import crow.codegen.app.CrowDeepLinks
import crow.codegen.app.CrowSharesManifest
import crow.codegen.app.CrowShortcutsResources
import crow.codegen.app.CrowSystemManifestContributor
import crow.codegen.app.CrowThemeResources
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Severity of a [ManifestValidationIssue]. */
public enum class ManifestIssueSeverity {
    /** Hard validation failure that prevents loading or building the manifest. */
    ERROR,

    /** Advisory warning (for example, a config key defined in only a subset of flavors). */
    WARNING,
}

/**
 * A single semantic validation failure or warning reported by [ManifestValidator].
 *
 * @property path Field/element path from the manifest root (for example `["android", "minSdk"]` or
 *   `["targets", "[1]"]`).
 * @property code Stable machine-readable error code matching Crow's schema conventions
 *   (`"required"`, `"invalid_regex"`, `"out_of_range"`, `"too_small"`, `"duplicate"`,
 *   `"sdk_order"`, `"reserved_keyword"`, `"partial_flavor_config"`).
 * @property message Human-readable error message.
 * @property span Source location inside `crow.jsonc` / `crow.toml` when validated alongside a raw
 *   AST.
 * @property severity [ManifestIssueSeverity.ERROR] or [ManifestIssueSeverity.WARNING].
 */
public data class ManifestValidationIssue(
    public val path: List<String>,
    public val code: String,
    public val message: String,
    public val span: SourceSpan? = null,
    public val severity: ManifestIssueSeverity = ManifestIssueSeverity.ERROR,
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
    internal val PACKAGE_REGEX = Regex("""^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$""")
    private val COORD_KEY_REGEX = Regex("""^[A-Za-z0-9_.-]+(:[A-Za-z0-9_.-]+)?$""")
    /** Valid product flavor name (`^[a-z][a-zA-Z0-9]*$`). */
    public val FLAVOR_NAME_REGEX: Regex = Regex("""^[a-z][a-zA-Z0-9]*$""")
    private val ENV_PREFIX_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
    private val RESERVED_FLAVOR_NAMES =
        setOf("main", "debug", "release", "test", "androidTest", "crow", "lint", "testFixtures")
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
        envLookup: (String) -> String? = System::getenv,
    ): List<ManifestValidationIssue> {
        val issues = ArrayList<ManifestValidationIssue>()

        fun add(
            path: List<String>,
            code: String,
            message: String,
            severity: ManifestIssueSeverity = ManifestIssueSeverity.ERROR,
        ) {
            issues +=
                ManifestValidationIssue(
                    path = path,
                    code = code,
                    message = message,
                    span = rawAst?.let { resolveSpan(it, path) },
                    severity = severity,
                )
        }

        // Validate `${env:...}` syntax eagerly at manifest load; missing env variables are
        // checked lazily in `CrowManifest.resolveFlavor(...)` for only the active flavor so
        // unset secrets in unrelated flavors or release-only signing never break debug/lint/LSP.
        fun checkEnvRefs(path: List<String>, raw: String) {
            for (envIssue in ManifestEnvExpander.validateSyntax(raw)) {
                add(path, envIssue.code, envIssue.message)
            }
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

        fun checkShortcutLabel(
            path: List<String>,
            value: String,
            recommendedMaxLength: Int? = null,
            tooLongWarning: String? = null,
        ) {
            if (value.isBlank()) {
                add(path, "required", "Must not be blank")
            } else if (!CrowShortcutsResources.isValidLabel(value)) {
                add(path, "invalid_regex", CrowShortcutsResources.LABEL_REF_ERROR)
            } else if (
                recommendedMaxLength != null &&
                    tooLongWarning != null &&
                    !value.startsWith("@") &&
                    value.length > recommendedMaxLength
            ) {
                add(path, "too_long", tooLongWarning, ManifestIssueSeverity.WARNING)
            }
        }

        // Same checks, order, and messages as CrowManifestSchema's android.shortcuts.
        fun validateShortcuts(basePath: List<String>, shortcuts: List<AndroidShortcutConfig>) {
            if (shortcuts.size > CrowShortcutsResources.MAX_STATIC_SHORTCUTS) {
                add(
                    basePath,
                    "too_big",
                    "Must contain at most ${CrowShortcutsResources.MAX_STATIC_SHORTCUTS} item(s)",
                )
            } else if (shortcuts.size > CrowShortcutsResources.RECOMMENDED_STATIC_SHORTCUTS) {
                add(
                    basePath,
                    "too_big",
                    CrowShortcutsResources.TOO_MANY_SHORTCUTS_WARNING,
                    ManifestIssueSeverity.WARNING,
                )
            }
            val seenSanitizedIds = HashSet<String>(shortcuts.size)
            shortcuts.forEachIndexed { idx, shortcut ->
                val sPath = basePath + "[$idx]"
                val errorsBefore = issues.count { it.severity == ManifestIssueSeverity.ERROR }
                checkNonBlank(sPath + "id", shortcut.id)
                checkRegex(
                    sPath + "id",
                    shortcut.id,
                    CrowShortcutsResources.ID_PATTERN,
                    CrowShortcutsResources.ID_ERROR,
                )
                checkShortcutLabel(
                    path = sPath + "shortLabel",
                    value = shortcut.shortLabel,
                    recommendedMaxLength = CrowShortcutsResources.RECOMMENDED_SHORT_LABEL_LENGTH,
                    tooLongWarning = CrowShortcutsResources.SHORT_LABEL_TOO_LONG_WARNING,
                )
                checkNonBlank(sPath + "route", shortcut.route)
                checkRegex(
                    sPath + "route",
                    shortcut.route,
                    CrowShortcutsResources.ROUTE_PATTERN,
                    CrowShortcutsResources.ROUTE_ERROR,
                )
                shortcut.longLabel?.let { lbl ->
                    checkShortcutLabel(
                        path = sPath + "longLabel",
                        value = lbl,
                        recommendedMaxLength = CrowShortcutsResources.RECOMMENDED_LONG_LABEL_LENGTH,
                        tooLongWarning = CrowShortcutsResources.LONG_LABEL_TOO_LONG_WARNING,
                    )
                }
                shortcut.disabledMessage?.let { msg ->
                    checkShortcutLabel(path = sPath + "disabledMessage", value = msg)
                }
                shortcut.icon?.let { icon ->
                    if (!CrowThemeResources.isIconRef(icon)) {
                        add(sPath + "icon", "invalid_regex", CrowThemeResources.ICON_REF_ERROR)
                    }
                }
                checkNonBlankList(sPath + "categories", shortcut.categories)
                if (
                    issues.count { it.severity == ManifestIssueSeverity.ERROR } == errorsBefore &&
                        !seenSanitizedIds.add(CrowShortcutsResources.sanitizeId(shortcut.id))
                ) {
                    add(sPath, "duplicate", CrowShortcutsResources.DUPLICATE_ID)
                }
            }
        }

        // Same checks, order, and messages as CrowManifestSchema's android.shares.
        fun validateShares(basePath: List<String>, shares: AndroidSharesConfig) {
            val mimePath = basePath + "mimeTypes"
            if (shares.mimeTypes.isEmpty()) {
                add(mimePath, "too_small", "Must contain at least 1 item(s)")
            }
            val seenMime = HashSet<String>(shares.mimeTypes.size)
            shares.mimeTypes.forEachIndexed { idx, mime ->
                val elPath = mimePath + "[$idx]"
                when {
                    !CrowSharesManifest.MIME_TYPE_PATTERN.matches(mime) ->
                        add(elPath, "invalid_regex", CrowSharesManifest.MIME_TYPE_ERROR)
                    !seenMime.add(mime) ->
                        add(elPath, "duplicate", CrowSharesManifest.DUPLICATE_MIME_TYPE)
                    mime == "*/*" ->
                        add(
                            elPath,
                            "broad_mime_type",
                            CrowSharesManifest.BROAD_MIME_TYPE_WARNING,
                            ManifestIssueSeverity.WARNING,
                        )
                }
            }
            val validBaseMimes =
                shares.mimeTypes.filter { CrowSharesManifest.MIME_TYPE_PATTERN.matches(it) }
            val multiPath = basePath + "multipleMimeTypes"
            val seenMulti = HashSet<String>(shares.multipleMimeTypes.size)
            shares.multipleMimeTypes.forEachIndexed { idx, mime ->
                val elPath = multiPath + "[$idx]"
                when {
                    !CrowSharesManifest.MIME_TYPE_PATTERN.matches(mime) ->
                        add(elPath, "invalid_regex", CrowSharesManifest.MIME_TYPE_ERROR)
                    !seenMulti.add(mime) ->
                        add(elPath, "duplicate", CrowSharesManifest.DUPLICATE_MIME_TYPE)
                    else -> {
                        if (mime == "*/*") {
                            add(
                                elPath,
                                "broad_mime_type",
                                CrowSharesManifest.BROAD_MIME_TYPE_WARNING,
                                ManifestIssueSeverity.WARNING,
                            )
                        }
                        if (
                            validBaseMimes.isNotEmpty() &&
                                validBaseMimes.none { CrowSharesManifest.mimeCovers(it, mime) }
                        ) {
                            add(
                                elPath,
                                "uncovered_multiple_mime",
                                CrowSharesManifest.UNCOVERED_MULTIPLE_MIME_WARNING,
                                ManifestIssueSeverity.WARNING,
                            )
                        }
                    }
                }
            }
            val directPath = basePath + "directShare"
            val seenDirect = HashSet<String>(shares.directShare.size)
            shares.directShare.forEachIndexed { idx, category ->
                val elPath = directPath + "[$idx]"
                when {
                    !CrowSharesManifest.DIRECT_SHARE_CATEGORY_PATTERN.matches(category) ->
                        add(
                            elPath,
                            "invalid_regex",
                            CrowSharesManifest.DIRECT_SHARE_CATEGORY_ERROR,
                        )
                    !seenDirect.add(category) ->
                        add(
                            elPath,
                            "duplicate",
                            CrowSharesManifest.DUPLICATE_DIRECT_SHARE_CATEGORY,
                        )
                }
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
        checkEnvRefs(listOf("version"), manifest.version)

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
        checkEnvRefs(listOf("android", "applicationId"), android.applicationId)
        checkEnvRefs(listOf("android", "versionName"), android.versionName)
        checkInRange(listOf("android", "minSdk"), android.minSdk, 21..40)
        checkInRange(listOf("android", "compileSdk"), android.compileSdk, 26..40)
        checkNonNegative(listOf("android", "compileSdkMinor"), android.compileSdkMinor)
        checkInRange(listOf("android", "targetSdk"), android.targetSdk, 26..40)
        checkPositive(listOf("android", "versionCode"), android.versionCode)
        android.label?.let {
            checkNonBlank(listOf("android", "label"), it)
            checkEnvRefs(listOf("android", "label"), it)
        }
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
        // Same check and message as CrowManifestSchema's android.deepLinks.
        android.deepLinks.forEachIndexed { idx, link ->
            if (!CrowDeepLinks.PATTERN.matches(link)) {
                add(listOf("android", "deepLinks", "[$idx]"), "invalid_regex", CrowDeepLinks.ERROR)
            }
        }
        validateShortcuts(listOf("android", "shortcuts"), android.shortcuts)
        android.shares?.let { validateShares(listOf("android", "shares"), it) }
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
            checkEnvRefs(listOf("android", "signing", "storeFile"), s.storeFile)
            checkNonBlank(listOf("android", "signing", "keyAlias"), s.keyAlias)
            checkEnvRefs(listOf("android", "signing", "keyAlias"), s.keyAlias)
            s.storePasswordEnv?.let {
                checkNonBlank(listOf("android", "signing", "storePasswordEnv"), it)
                checkEnvRefs(listOf("android", "signing", "storePasswordEnv"), it)
            }
            s.keyPasswordEnv?.let {
                checkNonBlank(listOf("android", "signing", "keyPasswordEnv"), it)
                checkEnvRefs(listOf("android", "signing", "keyPasswordEnv"), it)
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

        // config (base typed CrowConfig entries)
        fun validateConfigMap(
            basePath: List<String>,
            cfg: Map<String, ConfigValue>,
            baseTypes: Map<String, ConfigValue>? = null,
        ) {
            for ((key, value) in cfg) {
                val entryPath = basePath + key
                if (!CrowConfigGenerator.CONFIG_KEY_REGEX.matches(key)) {
                    add(
                        entryPath,
                        "invalid_regex",
                        "Config key '$key' must be a valid Kotlin identifier ([A-Za-z_][A-Za-z0-9_]*)",
                    )
                } else if (key in CrowConfigGenerator.BUILTIN_KEYS) {
                    add(
                        entryPath,
                        "forbidden",
                        "Config key '$key' is reserved by CrowConfig (${CrowConfigGenerator.BUILTIN_KEYS.sorted().joinToString()})",
                    )
                } else if (key in CrowConfigGenerator.KOTLIN_HARD_KEYWORDS) {
                    add(
                        entryPath,
                        "reserved_keyword",
                        "Config key '$key' is a reserved Kotlin keyword and cannot be used as a CrowConfig property name",
                    )
                }
                if (value is ConfigValue.StringValue) {
                    checkEnvRefs(entryPath, value.value)
                }
                if (value is ConfigValue.DoubleValue && !value.value.isFinite()) {
                    add(entryPath, "invalid_value", "Config number '$key' must be finite")
                }
                if (baseTypes != null) {
                    val baseVal = baseTypes[key]
                    if (baseVal != null && !configTypesCompatible(baseVal, value)) {
                        add(
                            entryPath,
                            "config_type_mismatch",
                            "Flavor config key '$key' has type '${value.kind}', which conflicts with base config type '${baseVal.kind}'",
                        )
                    }
                }
            }
        }

        validateConfigMap(listOf("config"), manifest.config)

        // defaultFlavor
        manifest.defaultFlavor?.let { df ->
            if (df.isBlank()) {
                add(listOf("defaultFlavor"), "required", "Must not be blank")
            } else if (manifest.flavors.isEmpty()) {
                add(
                    listOf("defaultFlavor"),
                    "unknown_flavor",
                    "defaultFlavor '$df' is set, but no 'flavors' are declared",
                )
            } else if (df !in manifest.flavors) {
                add(
                    listOf("defaultFlavor"),
                    "unknown_flavor",
                    "defaultFlavor '$df' does not match any declared flavor (${manifest.flavors.keys.sorted().joinToString()})",
                )
            }
        }

        // flavors
        val flavorConfigSamples = LinkedHashMap<String, Pair<String, ConfigValue>>()
        val baseAppId = manifest.resolvedApplicationId
        for ((flavorName, flavor) in manifest.flavors) {
            val fPath = listOf("flavors", flavorName)
            if (!FLAVOR_NAME_REGEX.matches(flavorName)) {
                add(
                    fPath,
                    "invalid_regex",
                    "Flavor name '$flavorName' must start with a lowercase letter and contain only ASCII letters and digits ([a-z][a-zA-Z0-9]*)",
                )
            } else if (flavorName in RESERVED_FLAVOR_NAMES || flavorName.startsWith("test")) {
                add(
                    fPath,
                    "forbidden",
                    "Flavor name '$flavorName' is reserved by Crow/AGP (reserved: ${RESERVED_FLAVOR_NAMES.sorted().joinToString()}, or starting with 'test')",
                )
            }
            if (flavor.applicationId != null && flavor.applicationIdSuffix != null) {
                add(
                    fPath + "applicationIdSuffix",
                    "forbidden",
                    "Flavor '$flavorName' cannot set both 'applicationId' and 'applicationIdSuffix'",
                )
            }
            flavor.applicationId?.let { appId ->
                checkNonBlank(fPath + "applicationId", appId)
                checkEnvRefs(fPath + "applicationId", appId)
                if (appId.isNotBlank() && !ManifestEnvExpander.containsEnvRef(appId)) {
                    checkRegex(
                        fPath + "applicationId",
                        appId,
                        PACKAGE_REGEX,
                        "Must be a reverse-DNS Android application ID (e.g. com.example.app)",
                    )
                }
            }
            flavor.applicationIdSuffix?.let { suffix ->
                checkNonBlank(fPath + "applicationIdSuffix", suffix)
                checkEnvRefs(fPath + "applicationIdSuffix", suffix)
                if (
                    suffix.isNotBlank() &&
                        !ManifestEnvExpander.containsEnvRef(suffix) &&
                        !ManifestEnvExpander.containsEnvRef(baseAppId) &&
                        baseAppId.isNotBlank()
                ) {
                    val merged = baseAppId + suffix
                    if (!PACKAGE_REGEX.matches(merged)) {
                        add(
                            fPath + "applicationIdSuffix",
                            "invalid_regex",
                            "Merged applicationId '$merged' is not a valid reverse-DNS Android application ID",
                        )
                    }
                }
            }
            flavor.versionNameSuffix?.let { suffix ->
                checkNonBlank(fPath + "versionNameSuffix", suffix)
                checkEnvRefs(fPath + "versionNameSuffix", suffix)
            }
            flavor.label?.let { lbl ->
                checkNonBlank(fPath + "label", lbl)
                checkEnvRefs(fPath + "label", lbl)
            }
            flavor.icon?.let {
                checkNonBlank(fPath + "icon", it)
                checkEnvRefs(fPath + "icon", it)
            }
            flavor.roundIcon?.let {
                checkNonBlank(fPath + "roundIcon", it)
                checkEnvRefs(fPath + "roundIcon", it)
            }
            flavor.android?.let { fa ->
                val faPath = fPath + "android"
                fa.minSdk?.let { checkInRange(faPath + "minSdk", it, 21..40) }
                fa.targetSdk?.let { checkInRange(faPath + "targetSdk", it, 26..40) }
                val effectiveMin = fa.minSdk ?: android.minSdk
                val effectiveTarget = fa.targetSdk ?: android.targetSdk
                if (effectiveTarget < effectiveMin) {
                    add(faPath + "targetSdk", "sdk_order", "targetSdk must be >= minSdk")
                }
                if (android.compileSdk < effectiveMin) {
                    add(faPath + "minSdk", "sdk_order", "compileSdk must be >= minSdk")
                }
                fa.background?.let { bg ->
                    checkEnvRefs(faPath + "background", bg)
                    if (!ManifestEnvExpander.containsEnvRef(bg) && !CrowThemeResources.isColor(bg)) {
                        add(faPath + "background", "invalid_regex", CrowThemeResources.COLOR_ERROR)
                    }
                }
                fa.backgroundDark?.let { bgDark ->
                    checkEnvRefs(faPath + "backgroundDark", bgDark)
                    if (!ManifestEnvExpander.containsEnvRef(bgDark) && !CrowThemeResources.isColor(bgDark)) {
                        add(faPath + "backgroundDark", "invalid_regex", CrowThemeResources.COLOR_ERROR)
                    }
                }
                fa.splash?.let { splash ->
                    if (android.theme != CrowThemeResources.THEME) {
                        add(
                            faPath + "splash",
                            "forbidden",
                            CrowThemeResources.CUSTOM_THEME_WITH_SPLASH_ERROR,
                        )
                    }
                    splash.icon?.let { icon ->
                        if (!CrowThemeResources.isIconRef(icon)) {
                            add(faPath + "splash" + "icon", "invalid_regex", CrowThemeResources.ICON_REF_ERROR)
                        }
                    }
                    splash.iconBackground?.let { iconBg ->
                        if (!CrowThemeResources.isColor(iconBg)) {
                            add(
                                faPath + "splash" + "iconBackground",
                                "invalid_regex",
                                CrowThemeResources.COLOR_ERROR,
                            )
                        }
                    }
                }
                checkNonBlankList(faPath + "permissions", fa.permissions)
                fa.shortcuts?.let { validateShortcuts(faPath + "shortcuts", it) }
                fa.shares?.let { validateShares(faPath + "shares", it) }
                checkProjectPathList(faPath + "proguardFiles", fa.proguardFiles)
                fa.signing?.let { s ->
                    checkNonBlank(faPath + "signing" + "storeFile", s.storeFile)
                    checkEnvRefs(faPath + "signing" + "storeFile", s.storeFile)
                    checkNonBlank(faPath + "signing" + "keyAlias", s.keyAlias)
                    checkEnvRefs(faPath + "signing" + "keyAlias", s.keyAlias)
                    s.storePasswordEnv?.let {
                        checkNonBlank(faPath + "signing" + "storePasswordEnv", it)
                        checkEnvRefs(faPath + "signing" + "storePasswordEnv", it)
                    }
                    s.keyPasswordEnv?.let {
                        checkNonBlank(faPath + "signing" + "keyPasswordEnv", it)
                        checkEnvRefs(faPath + "signing" + "keyPasswordEnv", it)
                    }
                }
                fa.signingEnvPrefix?.let { prefix ->
                    checkNonBlank(faPath + "signingEnvPrefix", prefix)
                    checkRegex(
                        faPath + "signingEnvPrefix",
                        prefix,
                        ENV_PREFIX_REGEX,
                        "signingEnvPrefix must match [A-Za-z_][A-Za-z0-9_]* (e.g. CROW_RELEASE_PRO)",
                    )
                }
            }
            validateDependencyMapAt(
                fPath + "dependencies",
                flavor.dependencies,
                ::add,
                ::checkNonBlank,
                ::checkRegex,
                ::checkNonBlankList,
            )
            validateConfigMap(fPath + "config", flavor.config, baseTypes = manifest.config)
            for ((k, v) in flavor.config) {
                if (k !in manifest.config) {
                    val prev = flavorConfigSamples[k]
                    if (prev == null) {
                        flavorConfigSamples[k] = flavorName to v
                    } else if (!configTypesCompatible(prev.second, v)) {
                        add(
                            fPath + listOf("config", k),
                            "config_type_mismatch",
                            "Flavor config key '$k' has type '${v.kind}', which conflicts with flavor '${prev.first}' type '${prev.second.kind}'",
                        )
                    }
                }
            }
        }

        // Warn when a config key is declared in only a subset of flavors (not in base config and
        // not in every declared flavor), because shared sources referencing `CrowConfig.<KEY>`
        // would fail to compile on flavors that omit it.
        if (manifest.flavors.size > 1) {
            for ((key, sample) in flavorConfigSamples) {
                val missingIn = manifest.flavors.keys.filter { key !in manifest.flavors.getValue(it).config }
                if (missingIn.isNotEmpty()) {
                    add(
                        path = listOf("flavors", sample.first, "config", key),
                        code = "partial_flavor_config",
                        message =
                            "Config key '$key' is not in base 'config' and is missing from flavor(s) ${missingIn.sorted().joinToString()}. " +
                                "Add a default in top-level 'config' or define it in every flavor so shared code compiles across all flavors.",
                        severity = ManifestIssueSeverity.WARNING,
                    )
                }
            }
        }

        return issues
    }

    private fun configTypesCompatible(base: ConfigValue, override: ConfigValue): Boolean =
        base::class == override::class ||
            (base is ConfigValue.IntValue && override is ConfigValue.LongValue) ||
            (base is ConfigValue.LongValue && override is ConfigValue.IntValue)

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
        envLookup: (String) -> String? = System::getenv,
    ): CrowManifest {
        val issues = validate(manifest, rawAst, projectDir, envLookup)
        val errors = issues.filter { it.severity == ManifestIssueSeverity.ERROR }
        if (errors.isNotEmpty()) {
            throw ManifestValidationException(
                errors = errors.map(ManifestValidationIssue::format),
                issues = errors,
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
        validateDependencyMapAt(
            listOf(fieldName),
            deps,
            add,
            checkNonBlank,
            checkRegex,
            checkNonBlankList,
        )
    }

    private fun validateDependencyMapAt(
        basePath: List<String>,
        deps: Map<String, DependencySpec>,
        add: (List<String>, String, String) -> Unit,
        checkNonBlank: (List<String>, String) -> Unit,
        checkRegex: (List<String>, String, Regex, String) -> Unit,
        checkNonBlankList: (List<String>, List<String>) -> Unit,
    ) {
        for ((key, spec) in deps) {
            val keyPath = basePath + key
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
