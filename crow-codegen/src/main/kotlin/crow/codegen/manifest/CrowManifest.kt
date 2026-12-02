package crow.codegen.manifest

import crow.codegen.CrowVersion
import crow.codegen.app.CrowThemeResources
import java.io.File
import java.security.MessageDigest

private val NON_MODULE_NAME_CHARS = Regex("[^A-Za-z0-9_]")

/** Target platform supported by Crow Build (`BUILD.md §3.2`). */
public enum class BuildTarget(public val id: String) {
    Android("android");

    public companion object {
        /** Parses a target identifier string (`"android"`). */
        public fun fromId(raw: String): BuildTarget? = entries.firstOrNull {
            it.id.equals(raw.trim(), ignoreCase = true)
        }
    }
}

/**
 * Discriminated dependency specification (`"bom"` | `"<version>"` | `{ path, version, excludes }`).
 */
public sealed interface DependencySpec {
    /** Discriminator tag used by schema validation and canonical serialization. */
    public val kind: String

    /** Version managed by the Crow BOM (`build.crow:crow-bom:<crowVersion>`). */
    public data class Bom(public val excludes: List<String> = emptyList()) : DependencySpec {
        override val kind: String
            get() = "bom"
    }

    /** Explicit Maven artifact version with optional transitive exclusions (`"group:artifact"`). */
    public data class Version(
        public val version: String,
        public val excludes: List<String> = emptyList(),
    ) : DependencySpec {
        override val kind: String
            get() = "version"
    }

    /** Local sibling project path dependency (`{ "path": "../shared" }`). */
    public data class LocalPath(public val path: String) : DependencySpec {
        override val kind: String
            get() = "path"
    }
}

/** App identity metadata (accessible via top-level keys or `[app]` table). */
public data class AppMetadata(
    public val name: String,
    public val version: String = "0.1.0",
    public val packageName: String,
)

/** Crow toolchain & feature configuration (accessible via `"crow"` string or `[crow]` table). */
public data class CrowToolchainConfig(
    public val version: String = CrowVersion.CURRENT,
    public val kotlinVersion: String = CrowVersion.KOTLIN,
    public val jvmTarget: Int = 17,
    public val routes: Boolean = false,
)

/** Media manifest configuration mirrored from `crow-codegen`. */
public data class AndroidMediaConfig(
    public val backgroundAudio: Boolean = false,
    public val pictureInPicture: Boolean = false,
)

/** Foreground-service manifest configuration under `android.system.foreground` (`SYSTEM.md` §4). */
public data class AndroidSystemForegroundConfig(
    public val types: List<String> = emptyList(),
    public val specialUseReason: String? = null,
)

/** System capabilities manifest configuration under `android.system` (`SYSTEM.md`). */
public data class AndroidSystemConfig(
    public val exactAlarms: Boolean = false,
    public val foreground: AndroidSystemForegroundConfig? = null,
) {
    /** `true` when any `android.system` capability is enabled and requires a `CrowApplication`. */
    public val isEnabled: Boolean
        get() = exactAlarms || (foreground != null && foreground.types.isNotEmpty())
}

/**
 * What stays out of Android backup (`android.backup`). Each rule is `"<domain>:<path>"`, such as
 * `"file:media/"`. [exclude] stays out of cloud backup and device-to-device transfer;
 * [excludeFromCloud] stays out of cloud backup only, so it still moves to a new phone. Device
 * transfer runs on Android 12+ even with `allowBackup` off, so [exclude] matters either way.
 */
public data class AndroidBackupConfig(
    public val exclude: List<String> = emptyList(),
    public val excludeFromCloud: List<String> = emptyList(),
)

/**
 * Splash screen appearance under `android.splash` (`docs/proposal/SPLASH.md` §1).
 *
 * @property icon Optional `@drawable/...` or `@mipmap/...` resource reference shown on the splash
 *   screen; defaults to `android.icon` (or the detected launcher icon) when unset, matching Android
 *   12+.
 * @property iconBackground Optional `#RRGGBB` / `#AARRGGBB` circular backdrop behind [icon].
 */
public data class AndroidSplashConfig(
    public val icon: String? = null,
    public val iconBackground: String? = null,
)

/**
 * Optional signing configuration referencing secret environment variables (never plaintext
 * passwords).
 */
public data class AndroidSigningConfig(
    public val storeFile: String,
    public val keyAlias: String,
    public val storePasswordEnv: String? = null,
    public val keyPasswordEnv: String? = null,
)

/** Android build & manifest configuration (`BUILD.md §3.2`). */
public data class AndroidConfig(
    public val applicationId: String = "",
    public val minSdk: Int = 26,
    public val compileSdk: Int = 36,
    public val compileSdkMinor: Int = 0,
    public val targetSdk: Int = 36,
    public val versionCode: Int = 1,
    public val versionName: String = "",
    public val label: String? = null,
    public val theme: String = CrowThemeResources.THEME,
    /** Window and splash background (`#RRGGBB`/`#AARRGGBB`) for the generated `Crow.Theme`. */
    public val background: String = CrowThemeResources.DEFAULT_BACKGROUND,
    /**
     * Optional dark-mode window and splash background (`#RRGGBB`/`#AARRGGBB`) for `values-night/`.
     */
    public val backgroundDark: String? = null,
    /** Optional splash screen configuration (`docs/proposal/SPLASH.md` §1). */
    public val splash: AndroidSplashConfig? = null,
    public val icon: String? = null,
    public val roundIcon: String? = null,
    public val supportsRtl: Boolean = true,
    public val allowBackup: Boolean = false,
    /**
     * Backup rules; `null` leaves Android's defaults (everything the app keeps outside
     * `noBackupFilesDir`).
     */
    public val backup: AndroidBackupConfig? = null,
    public val permissions: List<String> = emptyList(),
    public val media: AndroidMediaConfig = AndroidMediaConfig(),
    public val system: AndroidSystemConfig = AndroidSystemConfig(),
    public val proguardFiles: List<String> = emptyList(),
    public val signing: AndroidSigningConfig? = null,
    public val hotReload: Boolean = true,
)

/** File-based routing configuration (`crow-codegen` `RoutesGenerator`). */
public data class RoutesConfig(
    public val enabled: Boolean = false,
    public val dir: String? = null,
    public val packageName: String? = null,
)

/** Material Symbols font subsetting configuration. */
public data class SymbolsConfig(
    public val subsetFonts: Boolean = true,
    public val keep: List<String> = emptyList(),
)

/** Maven repository specification (`mavenCentral`, `google`, `mavenLocal`, or custom URL/dir). */
public data class RepositorySpec(
    public val name: String,
    public val url: String,
) {
    public companion object {
        public val MAVEN_CENTRAL: RepositorySpec =
            RepositorySpec("mavenCentral", "https://repo1.maven.org/maven2")
        public val GOOGLE: RepositorySpec =
            RepositorySpec("google", "https://dl.google.com/dl/android/maven2")
        public val MAVEN_LOCAL: RepositorySpec = RepositorySpec("mavenLocal", "mavenLocal")

        /** Default ordered repository list for Crow projects (Maven Central, then Google Maven). */
        public val DEFAULTS: List<RepositorySpec> = listOf(MAVEN_CENTRAL, GOOGLE)
    }
}

/**
 * Optional explicit source roots overriding Crow's standard `src/main/kotlin` / `src/`
 * auto-detection.
 */
public data class SourceRootsConfig(
    public val main: List<String> = emptyList(),
    public val test: List<String> = emptyList(),
)

/**
 * Canonical Crow Build manifest IR produced identically from `crow.jsonc` and `crow.toml`
 * (`BUILD.md §3.2`).
 */
public data class CrowManifest(
    public val schemaVersion: Int = 1,
    public val schemaRef: String? = null,
    public val app: AppMetadata,
    public val crow: CrowToolchainConfig = CrowToolchainConfig(),
    public val targets: List<BuildTarget> = listOf(BuildTarget.Android),
    public val android: AndroidConfig = AndroidConfig(),
    public val routes: RoutesConfig = RoutesConfig(),
    public val symbols: SymbolsConfig = SymbolsConfig(),
    public val repositories: List<RepositorySpec> = RepositorySpec.DEFAULTS,
    public val dependencies: Map<String, DependencySpec> = emptyMap(),
    public val testDependencies: Map<String, DependencySpec> = emptyMap(),
    public val overrides: Map<String, String> = emptyMap(),
    public val sourceRoots: SourceRootsConfig = SourceRootsConfig(),
) {
    /** Convenience alias for [AppMetadata.name]. */
    public val name: String
        get() = app.name

    /**
     * The Kotlin module name both build paths compile the app with: [name] with every character
     * outside `[A-Za-z0-9_]` replaced by `_`. Kotlin mangles `internal` members with it (a
     * generated `@AppGraph`'s `get${'$'}0${'$'}crow_showcase()`), so `crow-build` and the Gradle
     * `crow.app` plugin must agree on it or their APKs differ.
     */
    public val kotlinModuleName: String
        get() = name.replace(NON_MODULE_NAME_CHARS, "_")

    /** Convenience alias for [AppMetadata.version]. */
    public val version: String
        get() = app.version

    /** Convenience alias for [AppMetadata.packageName]. */
    public val packageName: String
        get() = app.packageName

    /** Resolved Android applicationId (defaults to [packageName]). */
    public val resolvedApplicationId: String
        get() = android.applicationId.ifBlank { packageName }

    /** Resolved Android versionName (defaults to [version]). */
    public val resolvedVersionName: String
        get() = android.versionName.ifBlank { version }

    /**
     * Converts this canonical manifest into a deterministic [ConfigNode.ObjectNode] excluding
     * `"$schema"` so JSONC/TOML variants and schema URL edits hash identically.
     *
     * `compileSdkMinor` is written only when non-zero so existing `crow.lock` hashes stay
     * unchanged.
     */
    public fun toCanonicalConfigNode(): ConfigNode.ObjectNode {
        val root = LinkedHashMap<String, ConfigNode>()
        root["schemaVersion"] = ConfigNode.IntNode(schemaVersion.toLong())
        root["name"] = ConfigNode.StringNode(app.name)
        root["version"] = ConfigNode.StringNode(app.version)
        root["package"] = ConfigNode.StringNode(app.packageName)
        root["crow"] = ConfigNode.StringNode(crow.version)
        root["kotlin"] = ConfigNode.StringNode(crow.kotlinVersion)
        root["jvmTarget"] = ConfigNode.IntNode(crow.jvmTarget.toLong())
        root["targets"] = ConfigNode.ArrayNode(targets.map { ConfigNode.StringNode(it.id) })

        val androidMap =
            linkedMapOf<String, ConfigNode>(
                "applicationId" to ConfigNode.StringNode(resolvedApplicationId),
                "minSdk" to ConfigNode.IntNode(android.minSdk.toLong()),
                "compileSdk" to ConfigNode.IntNode(android.compileSdk.toLong()),
                "targetSdk" to ConfigNode.IntNode(android.targetSdk.toLong()),
                "versionCode" to ConfigNode.IntNode(android.versionCode.toLong()),
                "versionName" to ConfigNode.StringNode(resolvedVersionName),
                "label" to (android.label?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "theme" to ConfigNode.StringNode(android.theme),
                "background" to ConfigNode.StringNode(android.background),
                "icon" to (android.icon?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "roundIcon" to
                    (android.roundIcon?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "supportsRtl" to ConfigNode.BoolNode(android.supportsRtl),
                "allowBackup" to ConfigNode.BoolNode(android.allowBackup),
                "permissions" to
                    ConfigNode.ArrayNode(android.permissions.sorted().map(ConfigNode::StringNode)),
                "media" to
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "backgroundAudio" to ConfigNode.BoolNode(android.media.backgroundAudio),
                            "pictureInPicture" to
                                ConfigNode.BoolNode(android.media.pictureInPicture),
                        )
                    ),
                "proguardFiles" to
                    ConfigNode.ArrayNode(android.proguardFiles.map(ConfigNode::StringNode)),
                "hotReload" to ConfigNode.BoolNode(android.hotReload),
            )
        if (android.compileSdkMinor != 0) {
            androidMap["compileSdkMinor"] = ConfigNode.IntNode(android.compileSdkMinor.toLong())
        }
        // Written only when set, so existing crow.lock hashes stay unchanged.
        android.backgroundDark?.let { dark ->
            androidMap["backgroundDark"] = ConfigNode.StringNode(dark)
        }
        android.splash?.let { splash ->
            androidMap["splash"] =
                ConfigNode.ObjectNode(
                    linkedMapOf(
                        "icon" to
                            (splash.icon?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                        "iconBackground" to
                            (splash.iconBackground?.let(ConfigNode::StringNode)
                                ?: ConfigNode.NullNode()),
                    )
                )
        }
        if (android.system.exactAlarms || android.system.foreground != null) {
            val sysMap =
                linkedMapOf<String, ConfigNode>(
                    "exactAlarms" to ConfigNode.BoolNode(android.system.exactAlarms)
                )
            android.system.foreground?.let { fg ->
                sysMap["foreground"] =
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "types" to ConfigNode.ArrayNode(fg.types.map(ConfigNode::StringNode)),
                            "specialUseReason" to
                                (fg.specialUseReason?.let(ConfigNode::StringNode)
                                    ?: ConfigNode.NullNode()),
                        )
                    )
            }
            androidMap["system"] = ConfigNode.ObjectNode(sysMap)
        }
        android.backup?.let { backup ->
            androidMap["backup"] =
                ConfigNode.ObjectNode(
                    linkedMapOf(
                        "exclude" to
                            ConfigNode.ArrayNode(backup.exclude.map(ConfigNode::StringNode)),
                        "excludeFromCloud" to
                            ConfigNode.ArrayNode(
                                backup.excludeFromCloud.map(ConfigNode::StringNode)
                            ),
                    )
                )
        }
        root["android"] = ConfigNode.ObjectNode(androidMap)

        root["routes"] =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "enabled" to ConfigNode.BoolNode(routes.enabled || crow.routes),
                    "dir" to (routes.dir?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                    "package" to
                        (routes.packageName?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                )
            )

        root["symbols"] =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "subsetFonts" to ConfigNode.BoolNode(symbols.subsetFonts),
                    "keep" to
                        ConfigNode.ArrayNode(symbols.keep.sorted().map(ConfigNode::StringNode)),
                )
            )

        root["repositories"] =
            ConfigNode.ArrayNode(
                repositories.map { r ->
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "name" to ConfigNode.StringNode(r.name),
                            "url" to ConfigNode.StringNode(r.url),
                        )
                    )
                }
            )

        root["dependencies"] = encodeDepsNode(dependencies)
        root["testDependencies"] = encodeDepsNode(testDependencies)
        root["overrides"] =
            ConfigNode.ObjectNode(
                overrides.entries
                    .sortedBy { it.key }
                    .associate { it.key to ConfigNode.StringNode(it.value) }
            )
        root["sourceRoots"] =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "main" to ConfigNode.ArrayNode(sourceRoots.main.map(ConfigNode::StringNode)),
                    "test" to ConfigNode.ArrayNode(sourceRoots.test.map(ConfigNode::StringNode)),
                )
            )

        return ConfigNode.ObjectNode(root)
    }

    /**
     * Deterministic SHA-256 fingerprint of this manifest (prefixed `"sha256:"`), strictly excluding
     * `"$schema"` so schema URL changes never invalidate `crow.lock` (`BUILD.md §3.2`).
     */
    public fun manifestHash(): String {
        val canonical =
            toCanonicalConfigNode().toCanonicalJson(excludeTopLevelKeys = setOf("\$schema"))
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.encodeToByteArray())
        return "sha256:" + digest.joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }
    }

    private fun encodeDepsNode(deps: Map<String, DependencySpec>): ConfigNode.ObjectNode {
        val map = LinkedHashMap<String, ConfigNode>(deps.size)
        for (key in deps.keys.sorted()) {
            val spec = deps.getValue(key)
            map[key] =
                when (spec) {
                    is DependencySpec.Bom ->
                        if (spec.excludes.isEmpty()) {
                            ConfigNode.StringNode("bom")
                        } else {
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "bom" to ConfigNode.BoolNode(true),
                                    "excludes" to
                                        ConfigNode.ArrayNode(
                                            spec.excludes.sorted().map(ConfigNode::StringNode)
                                        ),
                                )
                            )
                        }
                    is DependencySpec.Version ->
                        if (spec.excludes.isEmpty()) {
                            ConfigNode.StringNode(spec.version)
                        } else {
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "version" to ConfigNode.StringNode(spec.version),
                                    "excludes" to
                                        ConfigNode.ArrayNode(
                                            spec.excludes.sorted().map(ConfigNode::StringNode)
                                        ),
                                )
                            )
                        }
                    is DependencySpec.LocalPath ->
                        ConfigNode.ObjectNode(
                            linkedMapOf("path" to ConfigNode.StringNode(spec.path))
                        )
                }
        }
        return ConfigNode.ObjectNode(map)
    }
}

/** Manifest file format detected in a project directory. */
public enum class ManifestFormat(public val fileName: String) {
    Jsonc("crow.jsonc"),
    Toml("crow.toml"),
}

/** Loaded and validated Crow manifest together with its source file and format. */
public data class LoadedManifest(
    public val file: File,
    public val format: ManifestFormat,
    public val manifest: CrowManifest,
    public val rawAst: ConfigNode.ObjectNode,
)

/**
 * Discovers, parses, decodes, and validates `crow.jsonc` or `crow.toml` manifests (`BUILD.md
 * §3.1`).
 */
public object ManifestLoader {
    public const val JSONC_FILENAME: String = "crow.jsonc"
    public const val TOML_FILENAME: String = "crow.toml"

    private val ROOT_KEYS =
        setOf(
            "\$schema",
            "schemaVersion",
            "app",
            "name",
            "version",
            "package",
            "crow",
            "kotlin",
            "jvmTarget",
            "targets",
            "android",
            "routes",
            "symbols",
            "repositories",
            "dependencies",
            "testDependencies",
            "overrides",
            "sourceRoots",
        )
    private val APP_KEYS = setOf("name", "version", "package")
    private val CROW_KEYS = setOf("version", "kotlin", "jvmTarget", "routes")
    private val ANDROID_KEYS =
        setOf(
            "applicationId",
            "minSdk",
            "compileSdk",
            "targetSdk",
            "versionCode",
            "versionName",
            "label",
            "theme",
            "background",
            "backgroundDark",
            "splash",
            "icon",
            "roundIcon",
            "supportsRtl",
            "allowBackup",
            "backup",
            "permissions",
            "media",
            "system",
            "proguardFiles",
            "signing",
            "hotReload",
        )
    private val ANDROID_MEDIA_KEYS = setOf("backgroundAudio", "pictureInPicture")
    private val ANDROID_SPLASH_KEYS = setOf("icon", "iconBackground")
    private val ANDROID_SYSTEM_KEYS = setOf("exactAlarms", "foreground")
    private val ANDROID_SYSTEM_FOREGROUND_KEYS = setOf("types", "specialUseReason")
    private val ANDROID_BACKUP_KEYS = setOf("exclude", "excludeFromCloud")
    private val ANDROID_SIGNING_KEYS =
        setOf("storeFile", "keyAlias", "storePasswordEnv", "passwordEnv", "keyPasswordEnv")
    private val ROUTES_KEYS = setOf("enabled", "dir", "package")
    private val SYMBOLS_KEYS = setOf("subsetFonts", "keep")
    private val REPOSITORY_OBJECT_KEYS = setOf("name", "url")
    private val DEPENDENCY_OBJECT_KEYS = setOf("path", "version", "bom", "excludes")
    private val SOURCE_ROOTS_KEYS = setOf("main", "test")
    private val COMPILE_SDK_STRING_REGEX = Regex("""^(\d+)(?:\.(\d+))?$""")

    /**
     * Authoritative map of every fixed manifest object path to its accepted wire keys, used by
     * [decode] and cross-checked against `CrowManifestSchema.exportJsonSchema()` to prevent drift.
     */
    public val allowedKeysByObject: Map<String, Set<String>> =
        linkedMapOf(
            "" to ROOT_KEYS,
            "app" to APP_KEYS,
            "crow" to CROW_KEYS,
            "android" to ANDROID_KEYS,
            "android.splash" to ANDROID_SPLASH_KEYS,
            "android.media" to ANDROID_MEDIA_KEYS,
            "android.system" to ANDROID_SYSTEM_KEYS,
            "android.system.foreground" to ANDROID_SYSTEM_FOREGROUND_KEYS,
            "android.backup" to ANDROID_BACKUP_KEYS,
            "android.signing" to ANDROID_SIGNING_KEYS,
            "routes" to ROUTES_KEYS,
            "symbols" to SYMBOLS_KEYS,
            "repositories[]" to REPOSITORY_OBJECT_KEYS,
            "dependencies.*" to DEPENDENCY_OBJECT_KEYS,
            "sourceRoots" to SOURCE_ROOTS_KEYS,
        )

    /**
     * Loads the manifest from [projectDir], throwing [ManifestValidationException] if both
     * `crow.jsonc` and `crow.toml` exist simultaneously or if neither is found.
     */
    public fun load(projectDir: File): LoadedManifest {
        val jsonc = File(projectDir, JSONC_FILENAME)
        val toml = File(projectDir, TOML_FILENAME)
        if (jsonc.isFile && toml.isFile) {
            throw ManifestValidationException(
                listOf(
                    "Found both $JSONC_FILENAME and $TOML_FILENAME in ${projectDir.canonicalPath}. " +
                        "Crow requires a single manifest file per project directory; remove one of them."
                )
            )
        }
        val (file, format) =
            when {
                jsonc.isFile -> jsonc to ManifestFormat.Jsonc
                toml.isFile -> toml to ManifestFormat.Toml
                else ->
                    throw ManifestValidationException(
                        listOf(
                            "No $JSONC_FILENAME or $TOML_FILENAME found in ${projectDir.canonicalPath}"
                        )
                    )
            }
        return loadFile(file, format)
    }

    /**
     * Returns the manifest file in [projectDir], or `null` if neither exists (throws if both
     * exist).
     */
    public fun findManifestFile(projectDir: File): File? {
        val jsonc = File(projectDir, JSONC_FILENAME)
        val toml = File(projectDir, TOML_FILENAME)
        if (jsonc.isFile && toml.isFile) {
            throw ManifestValidationException(
                listOf(
                    "Found both $JSONC_FILENAME and $TOML_FILENAME in ${projectDir.canonicalPath}. " +
                        "Remove one to keep a single source of truth."
                )
            )
        }
        return when {
            jsonc.isFile -> jsonc
            toml.isFile -> toml
            else -> null
        }
    }

    /** Loads and validates an explicit manifest [file]. */
    public fun loadFile(file: File, format: ManifestFormat = inferFormat(file)): LoadedManifest {
        val text = file.readText()
        val ast =
            when (format) {
                ManifestFormat.Jsonc -> JsoncParser.parseObject(text, file.name)
                ManifestFormat.Toml -> TomlParser.parse(text, file.name)
            }
        val manifest = decode(ast)
        ManifestValidator.validateOrThrow(manifest, ast, projectDir = file.absoluteFile.parentFile)
        return LoadedManifest(file = file, format = format, manifest = manifest, rawAst = ast)
    }

    /** Parses and validates a raw [source] string of [format] into a canonical [CrowManifest]. */
    public fun parseString(
        source: String,
        format: ManifestFormat,
        fileName: String = format.fileName,
    ): CrowManifest {
        val ast =
            when (format) {
                ManifestFormat.Jsonc -> JsoncParser.parseObject(source, fileName)
                ManifestFormat.Toml -> TomlParser.parse(source, fileName)
            }
        val manifest = decode(ast)
        ManifestValidator.validateOrThrow(manifest, ast)
        return manifest
    }

    /** Decodes a parsed [ConfigNode.ObjectNode] into a canonical [CrowManifest]. */
    public fun decode(root: ConfigNode.ObjectNode): CrowManifest {
        val errors = ArrayList<String>()
        val issues = ArrayList<ManifestValidationIssue>()

        fun recordError(
            formatted: String,
            path: List<String>,
            code: String,
            message: String,
            span: SourceSpan?,
        ) {
            errors += formatted
            issues += ManifestValidationIssue(path = path, code = code, message = message, span = span)
        }

        fun checkUnknownKeys(obj: ConfigNode.ObjectNode, allowed: Set<String>, prefix: String) {
            for ((k, v) in obj.entries) {
                if (k == "\$schema" && prefix.isEmpty()) continue
                if (k !in allowed) {
                    val path = if (prefix.isEmpty()) k else "$prefix.$k"
                    val loc = v.span?.let { "$it: " }.orEmpty()
                    val msg = "Unknown key '$path'"
                    val pathSegments =
                        if (prefix.isEmpty()) listOf(k) else prefix.split('.') + k
                    recordError("${loc}$msg", pathSegments, "unknown_key", msg, v.span)
                }
            }
        }

        fun optObj(parent: ConfigNode.ObjectNode, key: String): ConfigNode.ObjectNode? {
            val n = parent.entries[key] ?: return null
            if (n is ConfigNode.NullNode) return null
            return n as? ConfigNode.ObjectNode
                ?: run {
                    val msg = "'$key' must be an object/table"
                    recordError("${n.span ?: key}: $msg", listOf(key), "invalid_type", msg, n.span)
                    null
                }
        }

        fun optStr(parent: ConfigNode.ObjectNode, key: String): String? {
            val n = parent.entries[key] ?: return null
            if (n is ConfigNode.NullNode) return null
            return (n as? ConfigNode.StringNode)?.value
                ?: run {
                    val msg = "'$key' must be a string"
                    recordError("${n.span ?: key}: $msg", listOf(key), "invalid_type", msg, n.span)
                    null
                }
        }

        fun optInt(parent: ConfigNode.ObjectNode, key: String): Int? {
            val n = parent.entries[key] ?: return null
            if (n is ConfigNode.NullNode) return null
            return (n as? ConfigNode.IntNode)?.value?.toInt()
                ?: run {
                    val msg = "'$key' must be an integer"
                    recordError("${n.span ?: key}: $msg", listOf(key), "invalid_type", msg, n.span)
                    null
                }
        }

        fun optBool(parent: ConfigNode.ObjectNode, key: String): Boolean? {
            val n = parent.entries[key] ?: return null
            if (n is ConfigNode.NullNode) return null
            return (n as? ConfigNode.BoolNode)?.value
                ?: run {
                    val msg = "'$key' must be a boolean"
                    recordError("${n.span ?: key}: $msg", listOf(key), "invalid_type", msg, n.span)
                    null
                }
        }

        fun optStrList(parent: ConfigNode.ObjectNode, key: String): List<String>? {
            val n = parent.entries[key] ?: return null
            if (n is ConfigNode.NullNode) return null
            val arr =
                n as? ConfigNode.ArrayNode
                    ?: run {
                        val msg = "'$key' must be an array of strings"
                        recordError(
                            "${n.span ?: key}: $msg",
                            listOf(key),
                            "invalid_type",
                            msg,
                            n.span,
                        )
                        return null
                    }
            val out = ArrayList<String>(arr.elements.size)
            arr.elements.forEachIndexed { idx, el ->
                val s = (el as? ConfigNode.StringNode)?.value
                if (s != null) {
                    out += s
                } else {
                    val msg = "expected string element in '$key'"
                    recordError(
                        "${el.span ?: key}: $msg",
                        listOf(key, "[$idx]"),
                        "invalid_type",
                        msg,
                        el.span,
                    )
                }
            }
            return out
        }

        fun decodeCompileSdk(parent: ConfigNode.ObjectNode): Pair<Int, Int> {
            val node = parent.entries["compileSdk"] ?: return 36 to 0
            if (node is ConfigNode.NullNode) return 36 to 0
            return when (node) {
                is ConfigNode.IntNode -> node.value.toInt() to 0
                is ConfigNode.StringNode -> {
                    val m = COMPILE_SDK_STRING_REGEX.matchEntire(node.value.trim())
                    if (m != null) {
                        val major = m.groupValues[1].toIntOrNull()
                        val minor = m.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
                        if (major != null) {
                            major to minor
                        } else {
                            val msg = "invalid 'compileSdk' value '${node.value}'"
                            recordError(
                                "${node.span ?: "android.compileSdk"}: $msg",
                                listOf("android", "compileSdk"),
                                "invalid_value",
                                msg,
                                node.span,
                            )
                            36 to 0
                        }
                    } else {
                        val msg =
                            "'compileSdk' must be an integer or '<major>.<minor>' string (e.g. 37 or \"37.2\"), got '${node.value}'"
                        recordError(
                            "${node.span ?: "android.compileSdk"}: $msg",
                            listOf("android", "compileSdk"),
                            "invalid_value",
                            msg,
                            node.span,
                        )
                        36 to 0
                    }
                }
                else -> {
                    val msg =
                        "'compileSdk' must be an integer or '<major>.<minor>' string (e.g. 37 or \"37.2\")"
                    recordError(
                        "${node.span ?: "android.compileSdk"}: $msg",
                        listOf("android", "compileSdk"),
                        "invalid_type",
                        msg,
                        node.span,
                    )
                    36 to 0
                }
            }
        }

        fun decodeDeps(parent: ConfigNode.ObjectNode, key: String): Map<String, DependencySpec> {
            val obj = optObj(parent, key) ?: return emptyMap()
            val out = LinkedHashMap<String, DependencySpec>(obj.entries.size)
            for ((coordRaw, specNode) in obj.entries) {
                val coord = normalizeDependencyCoordinate(coordRaw)
                when (specNode) {
                    is ConfigNode.StringNode -> {
                        val v = specNode.value.trim()
                        out[coord] =
                            if (v.equals("bom", ignoreCase = true) || v.isEmpty()) {
                                DependencySpec.Bom()
                            } else {
                                DependencySpec.Version(v)
                            }
                    }
                    is ConfigNode.ObjectNode -> {
                        checkUnknownKeys(specNode, DEPENDENCY_OBJECT_KEYS, "$key.$coordRaw")
                        val path = optStr(specNode, "path")
                        val ver = optStr(specNode, "version")
                        val bomFlag = optBool(specNode, "bom") ?: false
                        val excludes = optStrList(specNode, "excludes").orEmpty()
                        out[coord] =
                            when {
                                path != null -> DependencySpec.LocalPath(path)
                                bomFlag || ver.equals("bom", ignoreCase = true) ->
                                    DependencySpec.Bom(excludes)
                                ver != null -> DependencySpec.Version(ver, excludes)
                                else -> {
                                    val msg =
                                        "dependency '$coordRaw' object must specify 'version', 'path', or 'bom = true'"
                                    recordError(
                                        "${specNode.span ?: coordRaw}: $msg",
                                        listOf(key, coordRaw),
                                        "invalid_value",
                                        msg,
                                        specNode.span,
                                    )
                                    DependencySpec.Bom(excludes)
                                }
                            }
                    }
                    else -> {
                        val msg =
                            "dependency '$coordRaw' must be a version string, \"bom\", or an object"
                        recordError(
                            "${specNode.span ?: coordRaw}: $msg",
                            listOf(key, coordRaw),
                            "invalid_type",
                            msg,
                            specNode.span,
                        )
                    }
                }
            }
            return out
        }

        checkUnknownKeys(root, ROOT_KEYS, "")

        val appTable = optObj(root, "app")?.also { checkUnknownKeys(it, APP_KEYS, "app") }
        val schemaVersion = optInt(root, "schemaVersion") ?: 1
        val schemaRef = optStr(root, "\$schema")
        val name = optStr(root, "name") ?: appTable?.let { optStr(it, "name") } ?: ""
        val version = optStr(root, "version") ?: appTable?.let { optStr(it, "version") } ?: "0.1.0"
        val packageName = optStr(root, "package") ?: appTable?.let { optStr(it, "package") } ?: ""

        // Crow section accepts either `"crow": "0.1.0"` or `[crow] version = "0.1.0", routes =
        // true`.
        val crowNode = root.entries["crow"]
        val crowTable =
            (crowNode as? ConfigNode.ObjectNode)?.also { checkUnknownKeys(it, CROW_KEYS, "crow") }
        val crowVersion =
            when (crowNode) {
                is ConfigNode.StringNode -> crowNode.value
                is ConfigNode.ObjectNode -> optStr(crowNode, "version") ?: CrowVersion.CURRENT
                null,
                is ConfigNode.NullNode -> CrowVersion.CURRENT
                else -> {
                    val msg = "'crow' must be a version string or table"
                    recordError(
                        "${crowNode.span ?: "crow"}: $msg",
                        listOf("crow"),
                        "invalid_type",
                        msg,
                        crowNode.span,
                    )
                    CrowVersion.CURRENT
                }
            }
        val kotlinVersion =
            optStr(root, "kotlin") ?: crowTable?.let { optStr(it, "kotlin") } ?: CrowVersion.KOTLIN
        val jvmTarget =
            optInt(root, "jvmTarget") ?: crowTable?.let { optInt(it, "jvmTarget") } ?: 17
        val crowRoutesFlag = crowTable?.let { optBool(it, "routes") } ?: false

        val targetsArrayNode = root.entries["targets"] as? ConfigNode.ArrayNode
        val rawTargets = optStrList(root, "targets")
        val targets =
            if (rawTargets == null) {
                listOf(BuildTarget.Android)
            } else {
                rawTargets.mapIndexedNotNull { idx, id ->
                    BuildTarget.fromId(id)
                        ?: run {
                            val elSpan = targetsArrayNode?.elements?.getOrNull(idx)?.span
                            val msg =
                                "unknown target '$id' (expected: ${BuildTarget.entries.joinToString { it.id }})"
                            recordError(
                                "targets: $msg",
                                listOf("targets", "[$idx]"),
                                "invalid_enum",
                                msg,
                                elSpan ?: targetsArrayNode?.span,
                            )
                            null
                        }
                }
            }

        val androidObj =
            optObj(root, "android")?.also { checkUnknownKeys(it, ANDROID_KEYS, "android") }
        val splashObj =
            androidObj
                ?.let { optObj(it, "splash") }
                ?.also { checkUnknownKeys(it, ANDROID_SPLASH_KEYS, "android.splash") }
        val mediaObj =
            androidObj
                ?.let { optObj(it, "media") }
                ?.also { checkUnknownKeys(it, ANDROID_MEDIA_KEYS, "android.media") }
        val systemObj =
            androidObj
                ?.let { optObj(it, "system") }
                ?.also { checkUnknownKeys(it, ANDROID_SYSTEM_KEYS, "android.system") }
        val systemForegroundObj =
            systemObj
                ?.let { optObj(it, "foreground") }
                ?.also {
                    checkUnknownKeys(
                        it,
                        ANDROID_SYSTEM_FOREGROUND_KEYS,
                        "android.system.foreground",
                    )
                }
        val backupObj =
            androidObj
                ?.let { optObj(it, "backup") }
                ?.also { checkUnknownKeys(it, ANDROID_BACKUP_KEYS, "android.backup") }
        val signingObj =
            androidObj
                ?.let { optObj(it, "signing") }
                ?.also { checkUnknownKeys(it, ANDROID_SIGNING_KEYS, "android.signing") }
        val (compileSdkMajor, compileSdkMinor) =
            androidObj?.let { decodeCompileSdk(it) } ?: (36 to 0)
        val androidConfig =
            AndroidConfig(
                applicationId = androidObj?.let { optStr(it, "applicationId") } ?: packageName,
                minSdk = androidObj?.let { optInt(it, "minSdk") } ?: 26,
                compileSdk = compileSdkMajor,
                compileSdkMinor = compileSdkMinor,
                targetSdk = androidObj?.let { optInt(it, "targetSdk") } ?: 36,
                versionCode = androidObj?.let { optInt(it, "versionCode") } ?: 1,
                versionName = androidObj?.let { optStr(it, "versionName") } ?: version,
                label = androidObj?.let { optStr(it, "label") },
                theme = androidObj?.let { optStr(it, "theme") } ?: CrowThemeResources.THEME,
                background =
                    androidObj?.let { optStr(it, "background") }
                        ?: CrowThemeResources.DEFAULT_BACKGROUND,
                backgroundDark = androidObj?.let { optStr(it, "backgroundDark") },
                splash =
                    splashObj?.let { s ->
                        AndroidSplashConfig(
                            icon = optStr(s, "icon"),
                            iconBackground = optStr(s, "iconBackground"),
                        )
                    },
                icon = androidObj?.let { optStr(it, "icon") },
                roundIcon = androidObj?.let { optStr(it, "roundIcon") },
                supportsRtl = androidObj?.let { optBool(it, "supportsRtl") } ?: true,
                allowBackup = androidObj?.let { optBool(it, "allowBackup") } ?: false,
                backup =
                    backupObj?.let { b ->
                        AndroidBackupConfig(
                            exclude = optStrList(b, "exclude") ?: emptyList(),
                            excludeFromCloud = optStrList(b, "excludeFromCloud") ?: emptyList(),
                        )
                    },
                permissions = androidObj?.let { optStrList(it, "permissions") } ?: emptyList(),
                media =
                    AndroidMediaConfig(
                        backgroundAudio = mediaObj?.let { optBool(it, "backgroundAudio") } ?: false,
                        pictureInPicture =
                            mediaObj?.let { optBool(it, "pictureInPicture") } ?: false,
                    ),
                system =
                    AndroidSystemConfig(
                        exactAlarms = systemObj?.let { optBool(it, "exactAlarms") } ?: false,
                        foreground =
                            systemForegroundObj?.let { fg ->
                                AndroidSystemForegroundConfig(
                                    types = optStrList(fg, "types") ?: emptyList(),
                                    specialUseReason = optStr(fg, "specialUseReason"),
                                )
                            },
                    ),
                proguardFiles = androidObj?.let { optStrList(it, "proguardFiles") } ?: emptyList(),
                signing =
                    signingObj?.let { s ->
                        AndroidSigningConfig(
                            storeFile = optStr(s, "storeFile") ?: "",
                            keyAlias = optStr(s, "keyAlias") ?: "",
                            storePasswordEnv =
                                optStr(s, "storePasswordEnv") ?: optStr(s, "passwordEnv"),
                            keyPasswordEnv = optStr(s, "keyPasswordEnv"),
                        )
                    },
                hotReload = androidObj?.let { optBool(it, "hotReload") } ?: true,
            )

        val routesNode = root.entries["routes"]
        val routesConfig =
            when (routesNode) {
                is ConfigNode.BoolNode -> RoutesConfig(enabled = routesNode.value || crowRoutesFlag)
                is ConfigNode.ObjectNode -> {
                    checkUnknownKeys(routesNode, ROUTES_KEYS, "routes")
                    RoutesConfig(
                        enabled = (optBool(routesNode, "enabled") ?: true) || crowRoutesFlag,
                        dir = optStr(routesNode, "dir"),
                        packageName = optStr(routesNode, "package"),
                    )
                }
                null,
                is ConfigNode.NullNode -> RoutesConfig(enabled = crowRoutesFlag)
                else -> {
                    val msg = "'routes' must be a boolean or object"
                    recordError(
                        "${routesNode.span ?: "routes"}: $msg",
                        listOf("routes"),
                        "invalid_type",
                        msg,
                        routesNode.span,
                    )
                    RoutesConfig(enabled = crowRoutesFlag)
                }
            }

        val symbolsObj =
            optObj(root, "symbols")?.also { checkUnknownKeys(it, SYMBOLS_KEYS, "symbols") }
        val symbolsConfig =
            SymbolsConfig(
                subsetFonts = symbolsObj?.let { optBool(it, "subsetFonts") } ?: true,
                keep = symbolsObj?.let { optStrList(it, "keep") } ?: emptyList(),
            )

        val repos =
            decodeRepositories(
                root.entries["repositories"],
                ::recordError,
                ::checkUnknownKeys,
            )

        val overridesObj = optObj(root, "overrides")
        val overrides = LinkedHashMap<String, String>()
        if (overridesObj != null) {
            for ((k, v) in overridesObj.entries) {
                val s = (v as? ConfigNode.StringNode)?.value
                if (s != null) {
                    overrides[normalizeDependencyCoordinate(k)] = s
                } else {
                    val msg = "override '$k' must be a version string"
                    recordError(
                        "${v.span ?: k}: $msg",
                        listOf("overrides", k),
                        "invalid_type",
                        msg,
                        v.span,
                    )
                }
            }
        }

        val srcObj =
            optObj(root, "sourceRoots")?.also {
                checkUnknownKeys(it, SOURCE_ROOTS_KEYS, "sourceRoots")
            }
        val sourceRoots =
            SourceRootsConfig(
                main = srcObj?.let { optStrList(it, "main") }.orEmpty(),
                test = srcObj?.let { optStrList(it, "test") }.orEmpty(),
            )

        val deps = decodeDeps(root, "dependencies")
        val testDeps = decodeDeps(root, "testDependencies")

        if (errors.isNotEmpty()) throw ManifestValidationException(errors, issues)

        return CrowManifest(
            schemaVersion = schemaVersion,
            schemaRef = schemaRef,
            app = AppMetadata(name = name, version = version, packageName = packageName),
            crow =
                CrowToolchainConfig(
                    version = crowVersion,
                    kotlinVersion = kotlinVersion,
                    jvmTarget = jvmTarget,
                    routes = routesConfig.enabled,
                ),
            targets = targets,
            android = androidConfig,
            routes = routesConfig,
            symbols = symbolsConfig,
            repositories = repos,
            dependencies = deps,
            testDependencies = testDeps,
            overrides = overrides,
            sourceRoots = sourceRoots,
        )
    }

    /** Expands Crow shorthand dependency names (`"crow-ui"` -> `"build.crow:crow-ui"`). */
    public fun normalizeDependencyCoordinate(raw: String): String {
        val trimmed = raw.trim()
        return if (':' !in trimmed && trimmed.startsWith("crow-")) {
            "build.crow:$trimmed"
        } else {
            trimmed
        }
    }

    private fun decodeRepositories(
        node: ConfigNode?,
        recordError: (String, List<String>, String, String, SourceSpan?) -> Unit,
        checkUnknownKeys: (ConfigNode.ObjectNode, Set<String>, String) -> Unit,
    ): List<RepositorySpec> {
        if (node == null || node is ConfigNode.NullNode) return RepositorySpec.DEFAULTS
        return when (node) {
            is ConfigNode.ArrayNode ->
                node.elements.mapIndexedNotNull { idx, el ->
                    when (el) {
                        is ConfigNode.StringNode -> repoFromToken(el.value)
                        is ConfigNode.ObjectNode -> {
                            checkUnknownKeys(el, REPOSITORY_OBJECT_KEYS, "repositories[$idx]")
                            val name = (el.entries["name"] as? ConfigNode.StringNode)?.value
                            val url = (el.entries["url"] as? ConfigNode.StringNode)?.value
                            if (url != null) {
                                RepositorySpec(name ?: url, url)
                            } else {
                                val msg = "repository object must declare 'url'"
                                recordError(
                                    "${el.span ?: "repositories"}: $msg",
                                    listOf("repositories", "[$idx]", "url"),
                                    "required",
                                    msg,
                                    el.span,
                                )
                                null
                            }
                        }
                        else -> {
                            val msg = "repository entry must be a string or object"
                            recordError(
                                "${el.span ?: "repositories"}: $msg",
                                listOf("repositories", "[$idx]"),
                                "invalid_type",
                                msg,
                                el.span,
                            )
                            null
                        }
                    }
                }
            is ConfigNode.ObjectNode -> {
                // Supports TOML `[repositories]` table: `mavenCentral = true` or `custom =
                // "https://..."`
                val out = ArrayList<RepositorySpec>()
                for ((k, v) in node.entries) {
                    when (v) {
                        is ConfigNode.BoolNode -> if (v.value) out += repoFromToken(k)
                        is ConfigNode.StringNode -> out += RepositorySpec(k, v.value)
                        else -> {
                            val msg = "repository '$k' must be a boolean or URL string"
                            recordError(
                                "${v.span ?: k}: $msg",
                                listOf("repositories", k),
                                "invalid_type",
                                msg,
                                v.span,
                            )
                        }
                    }
                }
                out.ifEmpty { RepositorySpec.DEFAULTS }
            }
            else -> {
                val msg = "'repositories' must be an array or table"
                recordError(
                    "${node.span ?: "repositories"}: $msg",
                    listOf("repositories"),
                    "invalid_type",
                    msg,
                    node.span,
                )
                RepositorySpec.DEFAULTS
            }
        }
    }

    private fun repoFromToken(raw: String): RepositorySpec =
        when (raw.trim().lowercase()) {
            "mavencentral",
            "maven-central",
            "central" -> RepositorySpec.MAVEN_CENTRAL
            "google" -> RepositorySpec.GOOGLE
            "mavenlocal",
            "maven-local",
            "local" -> RepositorySpec.MAVEN_LOCAL
            else -> RepositorySpec(name = raw.trim(), url = raw.trim())
        }

    private fun inferFormat(file: File): ManifestFormat =
        when (file.extension.lowercase()) {
            "toml" -> ManifestFormat.Toml
            else -> ManifestFormat.Jsonc
        }
}
