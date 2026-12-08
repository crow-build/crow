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
    public val notificationListener: Boolean = false,
    public val assistant: Boolean = false,
) {
    /** `true` when any `android.system` capability is enabled and requires a `CrowApplication`. */
    public val isEnabled: Boolean
        get() =
            exactAlarms ||
                notificationListener ||
                assistant ||
                (foreground != null && foreground.types.isNotEmpty())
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
 * Static Android app shortcut declared under `android.shortcuts` (`docs/proposal/SHORTCUTS.md`
 * §3.1).
 *
 * Emitted into `res/xml/crow_shortcuts.xml` (and `res/values/crow_shortcuts_strings.xml` for
 * literal labels). Relative [route] paths are opened via `crow-shortcut://<path>` and reuse
 * `routeConfig { deepLink = true }` on `crow-router` pages; full URIs (such as
 * `raven://agent/primary`) are delivered verbatim.
 */
public data class AndroidShortcutConfig(
    public val id: String,
    public val shortLabel: String,
    public val route: String,
    public val longLabel: String? = null,
    public val disabledMessage: String? = null,
    public val icon: String? = null,
    public val enabled: Boolean = true,
    public val categories: List<String> = emptyList(),
)

/**
 * Direct Share target declared under `android.shareTargets` (`docs/proposal/SHORTCUTS.md` §3.1).
 *
 * Emitted as `<share-target>` inside `res/xml/crow_shortcuts.xml` targeting the app's generated
 * `@CrowApp` launcher activity.
 */
public data class AndroidShareTargetConfig(
    public val category: String,
    public val mimeTypes: List<String> = listOf("text/plain"),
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
    /**
     * Links the launch activity opens (`scheme://host[/path]`, see
     * [crow.codegen.app.CrowDeepLinks]), so an app needs no hand-written `AndroidManifest.xml`.
     */
    public val deepLinks: List<String> = emptyList(),
    /**
     * Static Android app shortcuts emitted into `res/xml/crow_shortcuts.xml` (`SHORTCUTS.md` §3.1);
     * requires `@CrowApp`.
     */
    public val shortcuts: List<AndroidShortcutConfig> = emptyList(),
    /**
     * Direct Share targets emitted into `res/xml/crow_shortcuts.xml` (`SHORTCUTS.md` §3.1);
     * requires `@CrowApp`.
     */
    public val shareTargets: List<AndroidShareTargetConfig> = emptyList(),
    /**
     * Lets the app see installed apps that have a launcher icon: a `<queries>` entry for
     * `MAIN`/`LAUNCHER` intents. Android 11+ hides other apps without it; this is the narrow,
     * Play-allowed way to list them (never `QUERY_ALL_PACKAGES`). Off by default, so apps that
     * don't list apps declare nothing.
     */
    public val queryLauncherApps: Boolean = false,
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
        public val CROW_MAVEN: RepositorySpec =
            RepositorySpec("crow", "https://maven.crow.build")
        public val MAVEN_CENTRAL: RepositorySpec =
            RepositorySpec("mavenCentral", "https://repo1.maven.org/maven2")
        public val GOOGLE: RepositorySpec =
            RepositorySpec("google", "https://dl.google.com/dl/android/maven2")
        public val MAVEN_LOCAL: RepositorySpec = RepositorySpec("mavenLocal", "mavenLocal")

        /**
         * Default ordered repository list for Crow projects: Crow's primary repository
         * (`https://maven.crow.build`, hosting all Crow releases and RCs), Maven Central, and
         * Google Maven.
         */
        public val DEFAULTS: List<RepositorySpec> = listOf(CROW_MAVEN, MAVEN_CENTRAL, GOOGLE)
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
 * Typed configuration value emitted onto `<package>.CrowConfig` (`docs/proposal/FLAVORS.md` §4).
 */
public sealed interface ConfigValue {
    /** Discriminator tag (`"string"`, `"boolean"`, `"int"`, `"long"`, `"double"`). */
    public val kind: String

    /** String config property (supports `${env:VAR}` / `${env:VAR:-default}` expansion). */
    public data class StringValue(public val value: String) : ConfigValue {
        override val kind: String
            get() = "string"
    }

    /** Boolean config property. */
    public data class BoolValue(public val value: Boolean) : ConfigValue {
        override val kind: String
            get() = "boolean"
    }

    /** 32-bit signed integer config property. */
    public data class IntValue(public val value: Int) : ConfigValue {
        override val kind: String
            get() = "int"
    }

    /** 64-bit signed integer config property. */
    public data class LongValue(public val value: Long) : ConfigValue {
        override val kind: String
            get() = "long"
    }

    /** 64-bit floating-point config property. */
    public data class DoubleValue(public val value: Double) : ConfigValue {
        override val kind: String
            get() = "double"
    }
}

/**
 * Per-flavor Android overrides under `flavors.<name>.android` (`docs/proposal/FLAVORS.md` §3).
 */
public data class FlavorAndroidOverride(
    public val background: String? = null,
    public val backgroundDark: String? = null,
    public val splash: AndroidSplashConfig? = null,
    public val minSdk: Int? = null,
    public val targetSdk: Int? = null,
    public val permissions: List<String> = emptyList(),
    public val shortcuts: List<AndroidShortcutConfig>? = null,
    public val shareTargets: List<AndroidShareTargetConfig>? = null,
    public val proguardFiles: List<String> = emptyList(),
    public val signing: AndroidSigningConfig? = null,
    public val signingEnvPrefix: String? = null,
)

/**
 * Product flavor configuration under `flavors.<name>` (`docs/proposal/FLAVORS.md` §2–§3).
 */
public data class FlavorConfig(
    public val applicationId: String? = null,
    public val applicationIdSuffix: String? = null,
    public val versionNameSuffix: String? = null,
    public val label: String? = null,
    public val icon: String? = null,
    public val roundIcon: String? = null,
    public val android: FlavorAndroidOverride? = null,
    public val dependencies: Map<String, DependencySpec> = emptyMap(),
    public val config: Map<String, ConfigValue> = emptyMap(),
)

/**
 * Result of merging a [CrowManifest] with a selected flavor, CLI/Gradle version overrides, and
 * `${env:...}` variable expansion (`docs/proposal/FLAVORS.md`).
 */
public data class ResolvedFlavorManifest(
    /** Merged [CrowManifest] with flavor overrides and env vars expanded. */
    public val manifest: CrowManifest,
    /** Active flavor name, or `""` when the manifest defines no flavors. */
    public val flavorName: String,
    /** Effective Android `applicationId`. */
    public val applicationId: String,
    /** Effective Android `versionName`. */
    public val versionName: String,
    /** Effective Android `versionCode`. */
    public val versionCode: Int,
    /** Effective merged typed config entries with `${env:...}` expanded. */
    public val config: Map<String, ConfigValue>,
    /** Optional per-flavor release signing env prefix (e.g. `CROW_RELEASE_PRO`). */
    public val signingEnvPrefix: String? = null,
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
    public val defaultFlavor: String? = null,
    public val config: Map<String, ConfigValue> = emptyMap(),
    public val flavors: Map<String, FlavorConfig> = emptyMap(),
    /**
     * Lockfile identity carried by a flavor-resolved manifest: the [manifestHash] of the raw,
     * unexpanded manifest it was resolved from. `crow.lock` keys on it, so CLI version overrides,
     * `${env:...}` values (secrets), and switching flavors never invalidate the lockfile or leak
     * expanded values into it. `null` for manifests loaded straight from disk.
     */
    public val lockIdentity: String? = null,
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
     * Resolves the effective flavor, applies CLI/Gradle version overrides, widens mixed `Int`/`Long`
     * config keys consistently across all flavors, and lazily expands `${env:...}` references for
     * the active flavor (`docs/proposal/FLAVORS.md` §3–§5).
     *
     * Release-signing `${env:...}` references (`android.signing.*` and `signingEnvPrefix`) are
     * expanded only when [includeReleaseSigning] is `true`, so debug builds, `crow lint`, LSP, and
     * Gradle sync never fail due to unset release signing secrets.
     */
    public fun resolveFlavor(
        flavorName: String? = null,
        versionCodeOverride: Int? = null,
        versionNameOverride: String? = null,
        envLookup: (String) -> String? = System::getenv,
        includeReleaseSigning: Boolean = false,
        expandConfig: Boolean = true,
    ): ResolvedFlavorManifest {
        if (versionCodeOverride != null && versionCodeOverride <= 0) {
            throw ManifestValidationException(
                listOf("versionCode override must be greater than 0 (got $versionCodeOverride)")
            )
        }
        val activeFlavorName: String
        val flavor: FlavorConfig?
        if (flavors.isEmpty()) {
            if (!flavorName.isNullOrBlank()) {
                throw ManifestValidationException(
                    listOf(
                        "Unknown flavor '$flavorName': this project does not define any flavors in crow.jsonc"
                    )
                )
            }
            activeFlavorName = ""
            flavor = null
        } else {
            val selected =
                flavorName?.takeIf { it.isNotBlank() } ?: defaultFlavor ?: flavors.keys.first()
            flavor =
                flavors[selected]
                    ?: throw ManifestValidationException(
                        listOf(
                            "Unknown flavor '$selected'. Available flavors: ${flavors.keys.sorted().joinToString(", ")}"
                        )
                    )
            activeFlavorName = selected
        }

        fun exp(raw: String): String = ManifestEnvExpander.expand(raw, envLookup)
        fun expOpt(raw: String?): String? = raw?.let(::exp)

        val baseAppId = exp(resolvedApplicationId)
        val mergedAppId =
            flavor?.applicationId?.let(::exp)
                ?: (baseAppId + (flavor?.applicationIdSuffix?.let(::exp) ?: ""))
        if (!ManifestValidator.PACKAGE_REGEX.matches(mergedAppId)) {
            throw ManifestValidationException(
                errors =
                    listOf(
                        "Resolved applicationId '$mergedAppId' must be a valid reverse-DNS Android application ID (e.g. com.example.app)"
                    ),
                issues =
                    listOf(
                        ManifestValidationIssue(
                            path =
                                if (activeFlavorName.isNotEmpty()) {
                                    listOf("flavors", activeFlavorName, "applicationId")
                                } else {
                                    listOf("android", "applicationId")
                                },
                            code = "invalid_regex",
                            message =
                                "Resolved applicationId '$mergedAppId' must be a valid reverse-DNS Android application ID (e.g. com.example.app)",
                        )
                    ),
            )
        }
        val baseVerName = exp(resolvedVersionName)
        val mergedVerName =
            versionNameOverride?.takeIf { it.isNotBlank() }
                ?: (baseVerName + (flavor?.versionNameSuffix?.let(::exp) ?: ""))
        val mergedVerCode = versionCodeOverride ?: android.versionCode

        val fa = flavor?.android
        val rawSigning = fa?.signing ?: android.signing
        val mergedSigning =
            if (includeReleaseSigning) {
                rawSigning?.let { s ->
                    s.copy(
                        storeFile = exp(s.storeFile),
                        keyAlias = exp(s.keyAlias),
                        storePasswordEnv = expOpt(s.storePasswordEnv),
                        keyPasswordEnv = expOpt(s.keyPasswordEnv),
                    )
                }
            } else {
                rawSigning
            }
        val mergedAndroid =
            android.copy(
                applicationId = mergedAppId,
                minSdk = fa?.minSdk ?: android.minSdk,
                targetSdk = fa?.targetSdk ?: android.targetSdk,
                versionCode = mergedVerCode,
                versionName = mergedVerName,
                label = expOpt(flavor?.label ?: android.label),
                background = exp(fa?.background ?: android.background),
                backgroundDark = expOpt(fa?.backgroundDark ?: android.backgroundDark),
                splash = fa?.splash ?: android.splash,
                icon = expOpt(flavor?.icon ?: android.icon),
                roundIcon = expOpt(flavor?.roundIcon ?: android.roundIcon),
                permissions = (android.permissions + fa?.permissions.orEmpty()).distinct(),
                shortcuts = fa?.shortcuts ?: android.shortcuts,
                shareTargets = fa?.shareTargets ?: android.shareTargets,
                proguardFiles = (android.proguardFiles + fa?.proguardFiles.orEmpty()).distinct(),
                signing = mergedSigning,
            )

        val mergedDeps = LinkedHashMap(dependencies).apply {
            flavor?.dependencies?.let(::putAll)
        }
        // Widen any key declared as Long in base or ANY flavor to Long across ALL flavors so
        // shared Kotlin sources referencing `CrowConfig.<KEY>` compile identically everywhere.
        val widenedLongKeys = HashSet<String>()
        for ((k, v) in config) {
            if (v is ConfigValue.LongValue) widenedLongKeys += k
        }
        for (f in flavors.values) {
            for ((k, v) in f.config) {
                if (v is ConfigValue.LongValue) widenedLongKeys += k
            }
        }
        fun resolveConfigValue(key: String, value: ConfigValue): ConfigValue =
            when (value) {
                is ConfigValue.StringValue ->
                    if (expandConfig) ConfigValue.StringValue(exp(value.value)) else value
                is ConfigValue.IntValue ->
                    if (key in widenedLongKeys) {
                        ConfigValue.LongValue(value.value.toLong())
                    } else {
                        value
                    }
                else -> value
            }

        val mergedConfig = LinkedHashMap<String, ConfigValue>()
        for ((k, v) in config) {
            mergedConfig[k] = resolveConfigValue(k, v)
        }
        flavor?.config?.forEach { (k, v) ->
            mergedConfig[k] = resolveConfigValue(k, v)
        }

        val mergedManifest =
            copy(
                app = app.copy(version = exp(app.version)),
                android = mergedAndroid,
                dependencies = mergedDeps,
                config = mergedConfig,
                lockIdentity = manifestHash(),
            )

        val resolvedSigningEnvPrefix =
            if (includeReleaseSigning) fa?.signingEnvPrefix?.let(::exp) else fa?.signingEnvPrefix

        return ResolvedFlavorManifest(
            manifest = mergedManifest,
            flavorName = activeFlavorName,
            applicationId = mergedAppId,
            versionName = mergedVerName,
            versionCode = mergedVerCode,
            config = mergedConfig,
            signingEnvPrefix = resolvedSigningEnvPrefix,
        )
    }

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
                "deepLinks" to ConfigNode.ArrayNode(android.deepLinks.map(ConfigNode::StringNode)),
                "queryLauncherApps" to ConfigNode.BoolNode(android.queryLauncherApps),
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
        if (
            android.system.exactAlarms ||
                android.system.notificationListener ||
                android.system.assistant ||
                android.system.foreground != null
        ) {
            val sysMap =
                linkedMapOf<String, ConfigNode>(
                    "exactAlarms" to ConfigNode.BoolNode(android.system.exactAlarms)
                )
            if (android.system.notificationListener) {
                sysMap["notificationListener"] = ConfigNode.BoolNode(true)
            }
            if (android.system.assistant) {
                sysMap["assistant"] = ConfigNode.BoolNode(true)
            }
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
        if (android.shortcuts.isNotEmpty()) {
            androidMap["shortcuts"] = encodeShortcutsNode(android.shortcuts)
        }
        if (android.shareTargets.isNotEmpty()) {
            androidMap["shareTargets"] = encodeShareTargetsNode(android.shareTargets)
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
        // Emitted only when set so existing crow.lock hashes stay unchanged.
        defaultFlavor?.let { root["defaultFlavor"] = ConfigNode.StringNode(it) }
        if (config.isNotEmpty()) {
            root["config"] = encodeConfigMapNode(config)
        }
        if (flavors.isNotEmpty()) {
            val flavorMap = LinkedHashMap<String, ConfigNode>(flavors.size)
            for (name in flavors.keys.sorted()) {
                flavorMap[name] = encodeFlavorNode(flavors.getValue(name))
            }
            root["flavors"] = ConfigNode.ObjectNode(flavorMap)
        }

        return ConfigNode.ObjectNode(root)
    }

    /**
     * Deterministic SHA-256 fingerprint of this manifest (prefixed `"sha256:"`), strictly excluding
     * `"$schema"` so schema URL changes never invalidate `crow.lock` (`BUILD.md §3.2`).
     */
    public fun manifestHash(): String {
        lockIdentity?.let { return it }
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

    private fun encodeConfigMapNode(cfg: Map<String, ConfigValue>): ConfigNode.ObjectNode {
        val map = LinkedHashMap<String, ConfigNode>(cfg.size)
        for (key in cfg.keys.sorted()) {
            map[key] =
                when (val v = cfg.getValue(key)) {
                    is ConfigValue.StringValue -> ConfigNode.StringNode(v.value)
                    is ConfigValue.BoolValue -> ConfigNode.BoolNode(v.value)
                    is ConfigValue.IntValue -> ConfigNode.IntNode(v.value.toLong())
                    is ConfigValue.LongValue -> ConfigNode.IntNode(v.value)
                    is ConfigValue.DoubleValue -> ConfigNode.DoubleNode(v.value)
                }
        }
        return ConfigNode.ObjectNode(map)
    }

    private fun encodeFlavorNode(flavor: FlavorConfig): ConfigNode.ObjectNode {
        val m = LinkedHashMap<String, ConfigNode>()
        flavor.applicationId?.let { m["applicationId"] = ConfigNode.StringNode(it) }
        flavor.applicationIdSuffix?.let { m["applicationIdSuffix"] = ConfigNode.StringNode(it) }
        flavor.versionNameSuffix?.let { m["versionNameSuffix"] = ConfigNode.StringNode(it) }
        flavor.label?.let { m["label"] = ConfigNode.StringNode(it) }
        flavor.icon?.let { m["icon"] = ConfigNode.StringNode(it) }
        flavor.roundIcon?.let { m["roundIcon"] = ConfigNode.StringNode(it) }
        flavor.android?.let { fa ->
            val am = LinkedHashMap<String, ConfigNode>()
            fa.background?.let { am["background"] = ConfigNode.StringNode(it) }
            fa.backgroundDark?.let { am["backgroundDark"] = ConfigNode.StringNode(it) }
            fa.splash?.let { splash ->
                am["splash"] =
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
            fa.minSdk?.let { am["minSdk"] = ConfigNode.IntNode(it.toLong()) }
            fa.targetSdk?.let { am["targetSdk"] = ConfigNode.IntNode(it.toLong()) }
            if (fa.permissions.isNotEmpty()) {
                am["permissions"] =
                    ConfigNode.ArrayNode(fa.permissions.sorted().map(ConfigNode::StringNode))
            }
            fa.shortcuts?.let { am["shortcuts"] = encodeShortcutsNode(it) }
            fa.shareTargets?.let { am["shareTargets"] = encodeShareTargetsNode(it) }
            if (fa.proguardFiles.isNotEmpty()) {
                am["proguardFiles"] =
                    ConfigNode.ArrayNode(fa.proguardFiles.map(ConfigNode::StringNode))
            }
            fa.signing?.let { s ->
                am["signing"] =
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "storeFile" to ConfigNode.StringNode(s.storeFile),
                            "keyAlias" to ConfigNode.StringNode(s.keyAlias),
                            "storePasswordEnv" to
                                (s.storePasswordEnv?.let(ConfigNode::StringNode)
                                    ?: ConfigNode.NullNode()),
                            "keyPasswordEnv" to
                                (s.keyPasswordEnv?.let(ConfigNode::StringNode)
                                    ?: ConfigNode.NullNode()),
                        )
                    )
            }
            fa.signingEnvPrefix?.let { am["signingEnvPrefix"] = ConfigNode.StringNode(it) }
            m["android"] = ConfigNode.ObjectNode(am)
        }
        if (flavor.dependencies.isNotEmpty()) {
            m["dependencies"] = encodeDepsNode(flavor.dependencies)
        }
        if (flavor.config.isNotEmpty()) {
            m["config"] = encodeConfigMapNode(flavor.config)
        }
        return ConfigNode.ObjectNode(m)
    }

    private fun encodeShortcutsNode(
        shortcuts: List<AndroidShortcutConfig>
    ): ConfigNode.ArrayNode =
        ConfigNode.ArrayNode(
            shortcuts.map { s ->
                ConfigNode.ObjectNode(
                    linkedMapOf(
                        "id" to ConfigNode.StringNode(s.id),
                        "shortLabel" to ConfigNode.StringNode(s.shortLabel),
                        "route" to ConfigNode.StringNode(s.route),
                        "longLabel" to
                            (s.longLabel?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                        "disabledMessage" to
                            (s.disabledMessage?.let(ConfigNode::StringNode)
                                ?: ConfigNode.NullNode()),
                        "icon" to (s.icon?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                        "enabled" to ConfigNode.BoolNode(s.enabled),
                        "categories" to
                            ConfigNode.ArrayNode(s.categories.map(ConfigNode::StringNode)),
                    )
                )
            }
        )

    private fun encodeShareTargetsNode(
        shareTargets: List<AndroidShareTargetConfig>
    ): ConfigNode.ArrayNode =
        ConfigNode.ArrayNode(
            shareTargets.map { t ->
                ConfigNode.ObjectNode(
                    linkedMapOf(
                        "category" to ConfigNode.StringNode(t.category),
                        "mimeTypes" to
                            ConfigNode.ArrayNode(t.mimeTypes.map(ConfigNode::StringNode)),
                    )
                )
            }
        )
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
            "defaultFlavor",
            "config",
            "flavors",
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
            "deepLinks",
            "shortcuts",
            "shareTargets",
            "queryLauncherApps",
            "media",
            "system",
            "proguardFiles",
            "signing",
            "hotReload",
        )
    private val ANDROID_MEDIA_KEYS = setOf("backgroundAudio", "pictureInPicture")
    private val ANDROID_SPLASH_KEYS = setOf("icon", "iconBackground")
    private val ANDROID_SYSTEM_KEYS =
        setOf("exactAlarms", "foreground", "notificationListener", "assistant")
    private val ANDROID_SYSTEM_FOREGROUND_KEYS = setOf("types", "specialUseReason")
    private val ANDROID_BACKUP_KEYS = setOf("exclude", "excludeFromCloud")
    private val ANDROID_SHORTCUT_KEYS =
        setOf(
            "id",
            "shortLabel",
            "route",
            "longLabel",
            "disabledMessage",
            "icon",
            "enabled",
            "categories",
        )
    private val ANDROID_SHARE_TARGET_KEYS = setOf("category", "mimeTypes")
    private val ANDROID_SIGNING_KEYS =
        setOf("storeFile", "keyAlias", "storePasswordEnv", "passwordEnv", "keyPasswordEnv")
    private val ROUTES_KEYS = setOf("enabled", "dir", "package")
    private val SYMBOLS_KEYS = setOf("subsetFonts", "keep")
    private val REPOSITORY_OBJECT_KEYS = setOf("name", "url")
    private val DEPENDENCY_OBJECT_KEYS = setOf("path", "version", "bom", "excludes")
    private val SOURCE_ROOTS_KEYS = setOf("main", "test")
    private val FLAVOR_KEYS =
        setOf(
            "applicationId",
            "applicationIdSuffix",
            "versionNameSuffix",
            "label",
            "icon",
            "roundIcon",
            "android",
            "dependencies",
            "config",
        )
    private val FLAVOR_ANDROID_KEYS =
        setOf(
            "background",
            "backgroundDark",
            "splash",
            "minSdk",
            "targetSdk",
            "permissions",
            "shortcuts",
            "shareTargets",
            "proguardFiles",
            "signing",
            "signingEnvPrefix",
        )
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
            "android.shortcuts[]" to ANDROID_SHORTCUT_KEYS,
            "android.shareTargets[]" to ANDROID_SHARE_TARGET_KEYS,
            "android.signing" to ANDROID_SIGNING_KEYS,
            "routes" to ROUTES_KEYS,
            "symbols" to SYMBOLS_KEYS,
            "repositories[]" to REPOSITORY_OBJECT_KEYS,
            "dependencies.*" to DEPENDENCY_OBJECT_KEYS,
            "sourceRoots" to SOURCE_ROOTS_KEYS,
            "flavors.*" to FLAVOR_KEYS,
            "flavors.*.android" to FLAVOR_ANDROID_KEYS,
        )

    /**
     * Loads the manifest from [projectDir], throwing [ManifestValidationException] if both
     * `crow.jsonc` and `crow.toml` exist simultaneously or if neither is found.
     */
    public fun load(
        projectDir: File,
        envLookup: (String) -> String? = System::getenv,
    ): LoadedManifest {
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
        return loadFile(file, format, envLookup)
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
    public fun loadFile(
        file: File,
        format: ManifestFormat = inferFormat(file),
        envLookup: (String) -> String? = System::getenv,
    ): LoadedManifest {
        val text = file.readText()
        val ast =
            when (format) {
                ManifestFormat.Jsonc -> JsoncParser.parseObject(text, file.name)
                ManifestFormat.Toml -> TomlParser.parse(text, file.name)
            }
        val manifest = decode(ast)
        ManifestValidator.validateOrThrow(
            manifest,
            ast,
            projectDir = file.absoluteFile.parentFile,
            envLookup = envLookup,
        )
        return LoadedManifest(file = file, format = format, manifest = manifest, rawAst = ast)
    }

    /** Parses and validates a raw [source] string of [format] into a canonical [CrowManifest]. */
    public fun parseString(
        source: String,
        format: ManifestFormat,
        fileName: String = format.fileName,
        envLookup: (String) -> String? = System::getenv,
    ): CrowManifest {
        val ast =
            when (format) {
                ManifestFormat.Jsonc -> JsoncParser.parseObject(source, fileName)
                ManifestFormat.Toml -> TomlParser.parse(source, fileName)
            }
        val manifest = decode(ast)
        ManifestValidator.validateOrThrow(manifest, ast, envLookup = envLookup)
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

        fun decodeShortcuts(
            parent: ConfigNode.ObjectNode,
            pathPrefix: List<String>,
        ): List<AndroidShortcutConfig>? {
            val node = parent.entries["shortcuts"] ?: return null
            if (node is ConfigNode.NullNode) return null
            val arr =
                node as? ConfigNode.ArrayNode
                    ?: run {
                        val msg = "'shortcuts' must be an array of shortcut objects"
                        recordError(
                            "${node.span ?: "shortcuts"}: $msg",
                            pathPrefix + "shortcuts",
                            "invalid_type",
                            msg,
                            node.span,
                        )
                        return null
                    }
            val prefixDot = (pathPrefix + "shortcuts").joinToString(".")
            val out = ArrayList<AndroidShortcutConfig>(arr.elements.size)
            arr.elements.forEachIndexed { idx, el ->
                val obj = el as? ConfigNode.ObjectNode
                if (obj == null) {
                    val msg = "shortcut entry must be an object"
                    recordError(
                        "${el.span ?: "$prefixDot[$idx]"}: $msg",
                        pathPrefix + listOf("shortcuts", "[$idx]"),
                        "invalid_type",
                        msg,
                        el.span,
                    )
                    return@forEachIndexed
                }
                checkUnknownKeys(obj, ANDROID_SHORTCUT_KEYS, "$prefixDot[$idx]")
                out +=
                    AndroidShortcutConfig(
                        id = optStr(obj, "id") ?: "",
                        shortLabel = optStr(obj, "shortLabel") ?: "",
                        route = optStr(obj, "route") ?: "",
                        longLabel = optStr(obj, "longLabel"),
                        disabledMessage = optStr(obj, "disabledMessage"),
                        icon = optStr(obj, "icon"),
                        enabled = optBool(obj, "enabled") ?: true,
                        categories = optStrList(obj, "categories") ?: emptyList(),
                    )
            }
            return out
        }

        fun decodeShareTargets(
            parent: ConfigNode.ObjectNode,
            pathPrefix: List<String>,
        ): List<AndroidShareTargetConfig>? {
            val node = parent.entries["shareTargets"] ?: return null
            if (node is ConfigNode.NullNode) return null
            val arr =
                node as? ConfigNode.ArrayNode
                    ?: run {
                        val msg = "'shareTargets' must be an array of share target objects"
                        recordError(
                            "${node.span ?: "shareTargets"}: $msg",
                            pathPrefix + "shareTargets",
                            "invalid_type",
                            msg,
                            node.span,
                        )
                        return null
                    }
            val prefixDot = (pathPrefix + "shareTargets").joinToString(".")
            val out = ArrayList<AndroidShareTargetConfig>(arr.elements.size)
            arr.elements.forEachIndexed { idx, el ->
                val obj = el as? ConfigNode.ObjectNode
                if (obj == null) {
                    val msg = "share target entry must be an object"
                    recordError(
                        "${el.span ?: "$prefixDot[$idx]"}: $msg",
                        pathPrefix + listOf("shareTargets", "[$idx]"),
                        "invalid_type",
                        msg,
                        el.span,
                    )
                    return@forEachIndexed
                }
                checkUnknownKeys(obj, ANDROID_SHARE_TARGET_KEYS, "$prefixDot[$idx]")
                out +=
                    AndroidShareTargetConfig(
                        category = optStr(obj, "category") ?: "",
                        mimeTypes = optStrList(obj, "mimeTypes") ?: listOf("text/plain"),
                    )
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
                deepLinks = androidObj?.let { optStrList(it, "deepLinks") } ?: emptyList(),
                shortcuts =
                    androidObj?.let { decodeShortcuts(it, listOf("android")) } ?: emptyList(),
                shareTargets =
                    androidObj?.let { decodeShareTargets(it, listOf("android")) } ?: emptyList(),
                queryLauncherApps = androidObj?.let { optBool(it, "queryLauncherApps") } ?: false,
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
                        notificationListener =
                            systemObj?.let { optBool(it, "notificationListener") } ?: false,
                        assistant = systemObj?.let { optBool(it, "assistant") } ?: false,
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

        fun decodeConfigMap(
            parent: ConfigNode.ObjectNode,
            key: String,
            pathPrefix: List<String>,
        ): Map<String, ConfigValue> {
            val obj = optObj(parent, key) ?: return emptyMap()
            val out = LinkedHashMap<String, ConfigValue>(obj.entries.size)
            for ((k, v) in obj.entries) {
                when (v) {
                    is ConfigNode.StringNode -> out[k] = ConfigValue.StringValue(v.value)
                    is ConfigNode.BoolNode -> out[k] = ConfigValue.BoolValue(v.value)
                    is ConfigNode.IntNode ->
                        out[k] =
                            if (v.value in Int.MIN_VALUE..Int.MAX_VALUE) {
                                ConfigValue.IntValue(v.value.toInt())
                            } else {
                                ConfigValue.LongValue(v.value)
                            }
                    is ConfigNode.DoubleNode -> out[k] = ConfigValue.DoubleValue(v.value)
                    else -> {
                        val msg =
                            "config entry '$k' must be a string, boolean, integer, or number"
                        recordError(
                            "${v.span ?: k}: $msg",
                            pathPrefix + k,
                            "invalid_type",
                            msg,
                            v.span,
                        )
                    }
                }
            }
            return out
        }

        val deps = decodeDeps(root, "dependencies")
        val testDeps = decodeDeps(root, "testDependencies")

        val defaultFlavor = optStr(root, "defaultFlavor")
        val baseConfig = decodeConfigMap(root, "config", listOf("config"))
        val flavorsObj = optObj(root, "flavors")
        val flavors = LinkedHashMap<String, FlavorConfig>()
        if (flavorsObj != null) {
            for ((flavorName, rawFlavorNode) in flavorsObj.entries) {
                val fObj = rawFlavorNode as? ConfigNode.ObjectNode
                if (fObj == null) {
                    val msg = "flavor '$flavorName' must be an object/table"
                    recordError(
                        "${rawFlavorNode.span ?: flavorName}: $msg",
                        listOf("flavors", flavorName),
                        "invalid_type",
                        msg,
                        rawFlavorNode.span,
                    )
                    continue
                }
                checkUnknownKeys(fObj, FLAVOR_KEYS, "flavors.$flavorName")
                val fAndroidObj =
                    optObj(fObj, "android")?.also {
                        checkUnknownKeys(it, FLAVOR_ANDROID_KEYS, "flavors.$flavorName.android")
                    }
                val fSplashObj =
                    fAndroidObj
                        ?.let { optObj(it, "splash") }
                        ?.also {
                            checkUnknownKeys(
                                it,
                                ANDROID_SPLASH_KEYS,
                                "flavors.$flavorName.android.splash",
                            )
                        }
                val fSigningObj =
                    fAndroidObj
                        ?.let { optObj(it, "signing") }
                        ?.also {
                            checkUnknownKeys(
                                it,
                                ANDROID_SIGNING_KEYS,
                                "flavors.$flavorName.android.signing",
                            )
                        }
                val flavorAndroid =
                    fAndroidObj?.let { fa ->
                        FlavorAndroidOverride(
                            background = optStr(fa, "background"),
                            backgroundDark = optStr(fa, "backgroundDark"),
                            splash =
                                fSplashObj?.let { s ->
                                    AndroidSplashConfig(
                                        icon = optStr(s, "icon"),
                                        iconBackground = optStr(s, "iconBackground"),
                                    )
                                },
                            minSdk = optInt(fa, "minSdk"),
                            targetSdk = optInt(fa, "targetSdk"),
                            permissions = optStrList(fa, "permissions") ?: emptyList(),
                            shortcuts =
                                decodeShortcuts(fa, listOf("flavors", flavorName, "android")),
                            shareTargets =
                                decodeShareTargets(fa, listOf("flavors", flavorName, "android")),
                            proguardFiles = optStrList(fa, "proguardFiles") ?: emptyList(),
                            signing =
                                fSigningObj?.let { s ->
                                    AndroidSigningConfig(
                                        storeFile = optStr(s, "storeFile") ?: "",
                                        keyAlias = optStr(s, "keyAlias") ?: "",
                                        storePasswordEnv =
                                            optStr(s, "storePasswordEnv")
                                                ?: optStr(s, "passwordEnv"),
                                        keyPasswordEnv = optStr(s, "keyPasswordEnv"),
                                    )
                                },
                            signingEnvPrefix = optStr(fa, "signingEnvPrefix"),
                        )
                    }
                flavors[flavorName] =
                    FlavorConfig(
                        applicationId = optStr(fObj, "applicationId"),
                        applicationIdSuffix = optStr(fObj, "applicationIdSuffix"),
                        versionNameSuffix = optStr(fObj, "versionNameSuffix"),
                        label = optStr(fObj, "label"),
                        icon = optStr(fObj, "icon"),
                        roundIcon = optStr(fObj, "roundIcon"),
                        android = flavorAndroid,
                        dependencies = decodeDeps(fObj, "dependencies"),
                        config = decodeConfigMap(fObj, "config", listOf("flavors", flavorName, "config")),
                    )
            }
        }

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
            defaultFlavor = defaultFlavor,
            config = baseConfig,
            flavors = flavors,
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
            "crow",
            "crowmaven",
            "crow-maven" -> RepositorySpec.CROW_MAVEN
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
