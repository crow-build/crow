package crow.build.manifest

import crow.codegen.app.CrowBackupResources
import crow.codegen.app.CrowConfigGenerator
import crow.codegen.app.CrowDeepLinks
import crow.codegen.app.CrowShortcutsResources
import crow.codegen.app.CrowSystemManifestContributor
import crow.codegen.app.CrowThemeResources
import crow.codegen.manifest.AndroidBackupConfig
import crow.codegen.manifest.AndroidConfig
import crow.codegen.manifest.AndroidMediaConfig
import crow.codegen.manifest.AndroidShareTargetConfig
import crow.codegen.manifest.AndroidShortcutConfig
import crow.codegen.manifest.AndroidSigningConfig
import crow.codegen.manifest.AndroidSplashConfig
import crow.codegen.manifest.AndroidSystemConfig
import crow.codegen.manifest.AndroidSystemForegroundConfig
import crow.codegen.manifest.BuildTarget
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.ConfigValue
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.FlavorAndroidOverride
import crow.codegen.manifest.FlavorConfig
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestValidationException
import crow.codegen.manifest.ManifestValidator
import crow.codegen.manifest.RepositorySpec
import crow.codegen.manifest.RoutesConfig
import crow.codegen.manifest.SourceRootsConfig
import crow.codegen.manifest.SymbolsConfig
import crow.codegen.manifest.toCanonicalJson
import crow.schema.ParseResult
import crow.schema.Schema
import crow.schema.Schemas

/**
 * Draft 2020-12 JSON Schema exporter for `crow.jsonc` / `crow.toml` editor autocomplete (`BUILD.md
 * §3.2`).
 *
 * Runtime manifest load enforcement runs exclusively through
 * `crow.codegen.manifest.ManifestValidator` in `crow-codegen` (shared by `:crow-build` and the
 * `crow.app` Gradle plugin); this `:crow-schema` mirror stays in `:crow-build` to export JSON
 * Schema for editors and is kept in lockstep via boundary agreement tests.
 */
public object CrowManifestSchema {
    private val NAME_REGEX = Regex("""^[A-Za-z][A-Za-z0-9_.-]*$""")
    private val PACKAGE_REGEX = Regex("""^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$""")
    private val COORD_KEY_REGEX = Regex("""^[A-Za-z0-9_.-]+(:[A-Za-z0-9_.-]+)?$""")

    /** Schema for a single [DependencySpec] entry (`"bom"` | `"<version>"` | `{ path }`). */
    public val dependencySpecSchema: Schema<DependencySpec> =
        Schemas.discriminatedUnion(
            discriminatorName = "kind",
            discriminatorOf = DependencySpec::kind,
            branches =
                mapOf(
                    "bom" to
                        Schemas.objectOf<DependencySpec.Bom> {
                                field(
                                    "excludes",
                                    DependencySpec.Bom::excludes,
                                    Schemas.list(Schemas.string().nonBlank()),
                                    required = false,
                                )
                            }
                            .describe("Version managed by the Crow BOM"),
                    "version" to
                        Schemas.objectOf<DependencySpec.Version> {
                                field(
                                    "version",
                                    DependencySpec.Version::version,
                                    Schemas.string().nonBlank(),
                                )
                                field(
                                    "excludes",
                                    DependencySpec.Version::excludes,
                                    Schemas.list(Schemas.string().nonBlank()),
                                    required = false,
                                )
                            }
                            .describe("Explicit Maven version specification"),
                    "path" to
                        Schemas.objectOf<DependencySpec.LocalPath> {
                                field(
                                    "path",
                                    DependencySpec.LocalPath::path,
                                    Schemas.string().nonBlank(),
                                )
                            }
                            .describe("Local sibling project path dependency"),
                ),
        )

    /** Schema for dependency coordinate maps (`dependencies`, `testDependencies`). */
    public val dependencyMapSchema: Schema<Map<String, DependencySpec>> =
        Schemas.map(
                valueSchema = dependencySpecSchema,
                keySchema =
                    Schemas.string()
                        .nonBlank()
                        .matches(
                            COORD_KEY_REGEX,
                            "Dependency key must be 'group:artifact' or 'crow-*'",
                        ),
            )
            .describe(
                "Map of Maven coordinates ('group:artifact') or 'crow-*' shorthands to version, 'bom', or local path specs"
            )

    private val androidSplashSchema: Schema<AndroidSplashConfig> =
        Schemas.objectOf<AndroidSplashConfig> {
                field(
                    "icon",
                    AndroidSplashConfig::icon,
                    Schemas.string()
                        .matches(
                            CrowThemeResources.ICON_REF_PATTERN,
                            CrowThemeResources.ICON_REF_ERROR,
                        )
                        .nullable()
                        .describe(
                            "Splash screen icon resource (@drawable/... or @mipmap/...); defaults to android.icon"
                        ),
                    required = false,
                )
                field(
                    "iconBackground",
                    AndroidSplashConfig::iconBackground,
                    Schemas.string()
                        .matches(CrowThemeResources.COLOR_PATTERN, CrowThemeResources.COLOR_ERROR)
                        .nullable()
                        .describe(
                            "Optional circular backdrop color (#RRGGBB or #AARRGGBB) behind the splash icon"
                        ),
                    required = false,
                )
            }
            .describe("Splash screen appearance (docs/proposal/SPLASH.md §1)")

    private val androidMediaSchema: Schema<AndroidMediaConfig> =
        Schemas.objectOf<AndroidMediaConfig> {
                field(
                    "backgroundAudio",
                    AndroidMediaConfig::backgroundAudio,
                    Schemas.boolean(),
                    required = false,
                )
                field(
                    "pictureInPicture",
                    AndroidMediaConfig::pictureInPicture,
                    Schemas.boolean(),
                    required = false,
                )
            }
            .describe("Android media playback capabilities")

    private val androidSystemForegroundSchema: Schema<AndroidSystemForegroundConfig> =
        Schemas.objectOf<AndroidSystemForegroundConfig> {
                field(
                    "types",
                    AndroidSystemForegroundConfig::types,
                    Schemas.list(
                            Schemas.string()
                                .oneOf(
                                    *CrowSystemManifestContributor.ALLOWED_FOREGROUND_TYPES
                                        .toTypedArray(),
                                    message = CrowSystemManifestContributor.INVALID_TYPE_MESSAGE,
                                )
                        )
                        .nonEmpty()
                        .unique(CrowSystemManifestContributor.DUPLICATE_TYPE_MESSAGE)
                        .describe(
                            "Foreground service types declared on crow.system.CrowForegroundService"
                        ),
                )
                field(
                    "specialUseReason",
                    AndroidSystemForegroundConfig::specialUseReason,
                    Schemas.string()
                        .nullable()
                        .describe(
                            "Play-review subtype description for specialUse foreground services"
                        ),
                    required = false,
                )
                refine(
                    "specialUseReason",
                    code = "required",
                    message = CrowSystemManifestContributor.SPECIAL_USE_REASON_REQUIRED,
                ) { fg ->
                    "specialUse" !in fg.types || !fg.specialUseReason.isNullOrBlank()
                }
                refine(
                    "specialUseReason",
                    code = "forbidden",
                    message = CrowSystemManifestContributor.SPECIAL_USE_REASON_FORBIDDEN,
                ) { fg ->
                    "specialUse" in fg.types || fg.specialUseReason == null
                }
            }
            .describe("Foreground service configuration for crow-system")

    private val androidSystemSchema: Schema<AndroidSystemConfig> =
        Schemas.objectOf<AndroidSystemConfig> {
                field(
                    "exactAlarms",
                    AndroidSystemConfig::exactAlarms,
                    Schemas.boolean(),
                    required = false,
                )
                field(
                    "foreground",
                    AndroidSystemConfig::foreground,
                    androidSystemForegroundSchema.nullable(),
                    required = false,
                )
                field(
                    "notificationListener",
                    AndroidSystemConfig::notificationListener,
                    Schemas.boolean()
                        .describe(
                            "Declares CrowNotificationListenerService (BIND_NOTIFICATION_LISTENER_SERVICE) so the app can observe and reply to notifications after the user grants Notification access"
                        ),
                    required = false,
                )
                field(
                    "assistant",
                    AndroidSystemConfig::assistant,
                    Schemas.boolean()
                        .describe(
                            "Declares CrowVoiceInteractionService, CrowVoiceInteractionSessionService, CrowRecognitionService, @xml/crow_voice_interaction, and ACTION_ASSIST so the app can be selected as the Android digital assistant"
                        ),
                    required = false,
                )
            }
            .describe(
                "Android system capabilities (exact alarms, foreground work, notification listener, and digital assistant)"
            )

    private val backupRuleSchema: Schema<String> =
        Schemas.string()
            .refine("invalid_backup_rule", CrowBackupResources.BAD_FORMAT) {
                CrowBackupResources.problem(it) != CrowBackupResources.BAD_FORMAT
            }
            .refine("invalid_backup_rule", CrowBackupResources.UNKNOWN_DOMAIN) {
                CrowBackupResources.problem(it) != CrowBackupResources.UNKNOWN_DOMAIN
            }
            .refine("invalid_backup_rule", CrowBackupResources.BAD_PATH) {
                CrowBackupResources.problem(it) != CrowBackupResources.BAD_PATH
            }
            .describe(
                "\"<domain>:<path>\", such as \"file:media/\" (domains: ${CrowBackupResources.DOMAINS.joinToString()})"
            )

    private val androidBackupSchema: Schema<AndroidBackupConfig> =
        Schemas.objectOf<AndroidBackupConfig> {
                field(
                    "exclude",
                    AndroidBackupConfig::exclude,
                    Schemas.list(backupRuleSchema)
                        .unique(CrowBackupResources.DUPLICATE_RULE)
                        .describe("Kept out of cloud backup and device-to-device transfer"),
                    required = false,
                )
                field(
                    "excludeFromCloud",
                    AndroidBackupConfig::excludeFromCloud,
                    Schemas.list(backupRuleSchema)
                        .unique(CrowBackupResources.DUPLICATE_RULE)
                        .describe(
                            "Kept out of cloud backup only; still moves to a new phone in a device transfer"
                        ),
                    required = false,
                )
                refine(
                    "excludeFromCloud",
                    code = "duplicate",
                    message = CrowBackupResources.IN_BOTH_LISTS,
                ) { b ->
                    b.exclude.none { it in b.excludeFromCloud }
                }
            }
            .describe("What stays out of Android backup")

    private val projectPathSchema: Schema<String> =
        Schemas.string().nonBlank().refine(
            ManifestValidator.PATH_OUTSIDE_PROJECT_CODE,
            ManifestValidator.PATH_OUTSIDE_PROJECT_MESSAGE,
        ) {
            it.isBlank() || ManifestValidator.isLexicallyInsideProject(it)
        }

    private val shortcutLabelSchema: Schema<String> =
        Schemas.string()
            .nonBlank()
            .refine("invalid_regex", CrowShortcutsResources.LABEL_REF_ERROR) {
                CrowShortcutsResources.isValidLabel(it)
            }

    private val androidShortcutSchema: Schema<AndroidShortcutConfig> =
        Schemas.objectOf<AndroidShortcutConfig> {
                field(
                    "id",
                    AndroidShortcutConfig::id,
                    Schemas.string()
                        .nonBlank()
                        .matches(CrowShortcutsResources.ID_PATTERN, CrowShortcutsResources.ID_ERROR)
                        .describe("Unique static shortcut identifier (safe for XML resource naming)"),
                )
                field(
                    "shortLabel",
                    AndroidShortcutConfig::shortLabel,
                    shortcutLabelSchema.describe(
                        "Short launcher label (literal string or @string/... resource reference; recommended <= 10 chars)"
                    ),
                )
                field(
                    "route",
                    AndroidShortcutConfig::route,
                    Schemas.string()
                        .nonBlank()
                        .matches(
                            CrowShortcutsResources.ROUTE_PATTERN,
                            CrowShortcutsResources.ROUTE_ERROR,
                        )
                        .describe(
                            "Relative route path starting with '/' (opened via crow-shortcut://...) or full deep-link URI"
                        ),
                )
                field(
                    "longLabel",
                    AndroidShortcutConfig::longLabel,
                    shortcutLabelSchema
                        .nullable()
                        .describe(
                            "Optional longer launcher label (literal string or @string/...; recommended <= 25 chars)"
                        ),
                    required = false,
                )
                field(
                    "disabledMessage",
                    AndroidShortcutConfig::disabledMessage,
                    shortcutLabelSchema
                        .nullable()
                        .describe(
                            "Optional message shown when tapping a disabled pinned shortcut (literal string or @string/...)"
                        ),
                    required = false,
                )
                field(
                    "icon",
                    AndroidShortcutConfig::icon,
                    Schemas.string()
                        .matches(
                            CrowThemeResources.ICON_REF_PATTERN,
                            CrowThemeResources.ICON_REF_ERROR,
                        )
                        .nullable()
                        .describe("Optional @drawable/... or @mipmap/... icon reference"),
                    required = false,
                )
                field(
                    "enabled",
                    AndroidShortcutConfig::enabled,
                    Schemas.boolean()
                        .describe("Whether this static shortcut is enabled (defaults to true)"),
                    required = false,
                )
                field(
                    "categories",
                    AndroidShortcutConfig::categories,
                    Schemas.list(Schemas.string().nonBlank())
                        .describe("Optional Android shortcut category names"),
                    required = false,
                )
            }
            .describe("Static Android app shortcut entry")

    private val androidShareTargetSchema: Schema<AndroidShareTargetConfig> =
        Schemas.objectOf<AndroidShareTargetConfig> {
                field(
                    "category",
                    AndroidShareTargetConfig::category,
                    Schemas.string()
                        .nonBlank()
                        .describe("Shortcut category matched by this Direct Share target"),
                )
                field(
                    "mimeTypes",
                    AndroidShareTargetConfig::mimeTypes,
                    Schemas.list(
                            Schemas.string()
                                .matches(
                                    CrowShortcutsResources.MIME_TYPE_PATTERN,
                                    CrowShortcutsResources.MIME_TYPE_ERROR,
                                )
                        )
                        .nonEmpty()
                        .describe(
                            "MIME types accepted by this Direct Share target (defaults to [\"text/plain\"])"
                        ),
                    required = false,
                )
            }
            .describe("Direct Share target entry")

    private val androidShortcutsListSchema: Schema<List<AndroidShortcutConfig>> =
        Schemas.list(androidShortcutSchema)
            .max(CrowShortcutsResources.MAX_STATIC_SHORTCUTS)
            .unique(CrowShortcutsResources.DUPLICATE_ID, AndroidShortcutConfig::id)
            .describe(
                "Static Android app shortcuts emitted to @xml/crow_shortcuts (up to 10; launchers show at most 4); needs @CrowApp"
            )

    private val androidShareTargetsListSchema: Schema<List<AndroidShareTargetConfig>> =
        Schemas.list(androidShareTargetSchema)
            .unique(CrowShortcutsResources.DUPLICATE_CATEGORY, AndroidShareTargetConfig::category)
            .describe("Direct Share targets emitted to @xml/crow_shortcuts; needs @CrowApp")

    private val androidSigningSchema: Schema<AndroidSigningConfig> =
        Schemas.objectOf<AndroidSigningConfig> {
                field("storeFile", AndroidSigningConfig::storeFile, Schemas.string().nonBlank())
                field("keyAlias", AndroidSigningConfig::keyAlias, Schemas.string().nonBlank())
                field(
                    "storePasswordEnv",
                    AndroidSigningConfig::storePasswordEnv,
                    Schemas.string().nonBlank().nullable(),
                    required = false,
                )
                field(
                    "keyPasswordEnv",
                    AndroidSigningConfig::keyPasswordEnv,
                    Schemas.string().nonBlank().nullable(),
                    required = false,
                )
            }
            .describe(
                "Android release keystore signing configuration (referencing environment variables)"
            )

    private val sourceRootsSchema: Schema<SourceRootsConfig> =
        Schemas.objectOf<SourceRootsConfig> {
                field(
                    "main",
                    SourceRootsConfig::main,
                    Schemas.list(projectPathSchema),
                    required = false,
                )
                field(
                    "test",
                    SourceRootsConfig::test,
                    Schemas.list(projectPathSchema),
                    required = false,
                )
            }
            .describe("Explicit Kotlin source root directories overriding Crow's default layout")

    /** Schema for [AndroidConfig]. */
    public val androidSchema: Schema<AndroidConfig> =
        Schemas.objectOf<AndroidConfig> {
                field(
                    "applicationId",
                    AndroidConfig::applicationId,
                    Schemas.string(),
                    required = false,
                )
                field(
                    "minSdk",
                    AndroidConfig::minSdk,
                    Schemas.int().inRange(21..40),
                    required = false,
                )
                field(
                    "compileSdk",
                    AndroidConfig::compileSdk,
                    Schemas.int().inRange(26..40),
                    required = false,
                )
                field(
                    "compileSdkMinor",
                    AndroidConfig::compileSdkMinor,
                    Schemas.int().nonNegative(),
                    required = false,
                )
                field(
                    "targetSdk",
                    AndroidConfig::targetSdk,
                    Schemas.int().inRange(26..40),
                    required = false,
                )
                field(
                    "versionCode",
                    AndroidConfig::versionCode,
                    Schemas.int().positive(),
                    required = false,
                )
                field("versionName", AndroidConfig::versionName, Schemas.string(), required = false)
                field(
                    "label",
                    AndroidConfig::label,
                    Schemas.string().nonBlank().nullable(),
                    required = false,
                )
                field("theme", AndroidConfig::theme, Schemas.string().nonBlank(), required = false)
                field(
                    "background",
                    AndroidConfig::background,
                    Schemas.string()
                        .matches(CrowThemeResources.COLOR_PATTERN, CrowThemeResources.COLOR_ERROR),
                    required = false,
                )
                field(
                    "backgroundDark",
                    AndroidConfig::backgroundDark,
                    Schemas.string()
                        .matches(CrowThemeResources.COLOR_PATTERN, CrowThemeResources.COLOR_ERROR)
                        .nullable(),
                    required = false,
                )
                field(
                    "splash",
                    AndroidConfig::splash,
                    androidSplashSchema.nullable(),
                    required = false,
                )
                field(
                    "icon",
                    AndroidConfig::icon,
                    Schemas.string().nonBlank().nullable(),
                    required = false,
                )
                field(
                    "roundIcon",
                    AndroidConfig::roundIcon,
                    Schemas.string().nonBlank().nullable(),
                    required = false,
                )
                field(
                    "supportsRtl",
                    AndroidConfig::supportsRtl,
                    Schemas.boolean(),
                    required = false,
                )
                field(
                    "allowBackup",
                    AndroidConfig::allowBackup,
                    Schemas.boolean(),
                    required = false,
                )
                field(
                    "backup",
                    AndroidConfig::backup,
                    androidBackupSchema.nullable(),
                    required = false,
                )
                field(
                    "permissions",
                    AndroidConfig::permissions,
                    Schemas.list(Schemas.string().nonBlank()),
                    required = false,
                )
                field(
                    "deepLinks",
                    AndroidConfig::deepLinks,
                    Schemas.list(
                            Schemas.string().matches(CrowDeepLinks.PATTERN, CrowDeepLinks.ERROR)
                        )
                        .describe(
                            "Links the launch activity opens, like raven://agent or https://example.com/app (scheme://host[/path]); needs @CrowApp"
                        ),
                    required = false,
                )
                field(
                    "shortcuts",
                    AndroidConfig::shortcuts,
                    androidShortcutsListSchema,
                    required = false,
                )
                field(
                    "shareTargets",
                    AndroidConfig::shareTargets,
                    androidShareTargetsListSchema,
                    required = false,
                )
                field(
                    "queryLauncherApps",
                    AndroidConfig::queryLauncherApps,
                    Schemas.boolean()
                        .describe(
                            "Lets the app list installed apps that have a launcher icon (a MAIN/LAUNCHER <queries> entry, never QUERY_ALL_PACKAGES)"
                        ),
                    required = false,
                )
                field("media", AndroidConfig::media, androidMediaSchema, required = false)
                field("system", AndroidConfig::system, androidSystemSchema, required = false)
                field(
                    "proguardFiles",
                    AndroidConfig::proguardFiles,
                    Schemas.list(projectPathSchema),
                    required = false,
                )
                field(
                    "signing",
                    AndroidConfig::signing,
                    androidSigningSchema.nullable(),
                    required = false,
                )
                field("hotReload", AndroidConfig::hotReload, Schemas.boolean(), required = false)
                refine("targetSdk", code = "sdk_order", message = "targetSdk must be >= minSdk") {
                    it.targetSdk >= it.minSdk
                }
                refine("compileSdk", code = "sdk_order", message = "compileSdk must be >= minSdk") {
                    it.compileSdk >= it.minSdk
                }
                refine(
                    "splash",
                    code = "forbidden",
                    message = CrowThemeResources.CUSTOM_THEME_WITH_SPLASH_ERROR,
                ) {
                    it.splash == null || it.theme == CrowThemeResources.THEME
                }
            }
            .describe("Android APK & manifest build settings")

    /** Schema for [RoutesConfig]. */
    public val routesSchema: Schema<RoutesConfig> =
        Schemas.objectOf<RoutesConfig> {
                field("enabled", RoutesConfig::enabled, Schemas.boolean(), required = false)
                field("dir", RoutesConfig::dir, projectPathSchema.nullable(), required = false)
                field(
                    "package",
                    RoutesConfig::packageName,
                    Schemas.string().matches(PACKAGE_REGEX, "Invalid routes package").nullable(),
                    required = false,
                )
            }
            .describe("File-based routing codegen configuration")

    /** Schema for [SymbolsConfig]. */
    public val symbolsSchema: Schema<SymbolsConfig> =
        Schemas.objectOf<SymbolsConfig> {
                field(
                    "subsetFonts",
                    SymbolsConfig::subsetFonts,
                    Schemas.boolean(),
                    required = false,
                )
                field(
                    "keep",
                    SymbolsConfig::keep,
                    Schemas.list(Schemas.string().nonBlank()),
                    required = false,
                )
            }
            .describe("Material Symbols font subsetting configuration")

    /** Schema for [RepositorySpec]. */
    public val repositorySchema: Schema<RepositorySpec> =
        Schemas.objectOf<RepositorySpec> {
            field("name", RepositorySpec::name, Schemas.string().nonBlank())
            field("url", RepositorySpec::url, Schemas.string().nonBlank())
        }

    private val configValueSchema: Schema<ConfigValue> =
        Schemas.discriminatedUnion(
            discriminatorName = "kind",
            discriminatorOf = ConfigValue::kind,
            branches =
                mapOf(
                    "string" to
                        Schemas.objectOf<ConfigValue.StringValue> {
                            field("value", ConfigValue.StringValue::value, Schemas.string())
                        },
                    "boolean" to
                        Schemas.objectOf<ConfigValue.BoolValue> {
                            field("value", ConfigValue.BoolValue::value, Schemas.boolean())
                        },
                    "int" to
                        Schemas.objectOf<ConfigValue.IntValue> {
                            field("value", ConfigValue.IntValue::value, Schemas.int())
                        },
                    "long" to
                        Schemas.objectOf<ConfigValue.LongValue> {
                            field("value", ConfigValue.LongValue::value, Schemas.long())
                        },
                    "double" to
                        Schemas.objectOf<ConfigValue.DoubleValue> {
                            field("value", ConfigValue.DoubleValue::value, Schemas.double())
                        },
                ),
        )

    private val configMapSchema: Schema<Map<String, ConfigValue>> =
        Schemas.map(
                valueSchema = configValueSchema,
                keySchema =
                    Schemas.string()
                        .matches(
                            CrowConfigGenerator.CONFIG_KEY_REGEX,
                            "Config key must be a valid Kotlin identifier ([A-Za-z_][A-Za-z0-9_]*)",
                        )
                        .refine(
                            "forbidden",
                            "Config key is reserved by CrowConfig (${CrowConfigGenerator.BUILTIN_KEYS.sorted().joinToString()})",
                        ) {
                            it !in CrowConfigGenerator.BUILTIN_KEYS
                        }
                        .refine(
                            "reserved_keyword",
                            "Config key is a reserved Kotlin keyword and cannot be used as a CrowConfig property name",
                        ) {
                            it !in CrowConfigGenerator.KOTLIN_HARD_KEYWORDS
                        },
            )
            .describe("Typed key-value config entries emitted onto <package>.CrowConfig")

    private val flavorAndroidSchema: Schema<FlavorAndroidOverride> =
        Schemas.objectOf<FlavorAndroidOverride> {
                field(
                    "background",
                    FlavorAndroidOverride::background,
                    Schemas.string().nullable(),
                    required = false,
                )
                field(
                    "backgroundDark",
                    FlavorAndroidOverride::backgroundDark,
                    Schemas.string().nullable(),
                    required = false,
                )
                field(
                    "splash",
                    FlavorAndroidOverride::splash,
                    androidSplashSchema.nullable(),
                    required = false,
                )
                field(
                    "minSdk",
                    FlavorAndroidOverride::minSdk,
                    Schemas.int().inRange(21..40).nullable(),
                    required = false,
                )
                field(
                    "targetSdk",
                    FlavorAndroidOverride::targetSdk,
                    Schemas.int().inRange(26..40).nullable(),
                    required = false,
                )
                field(
                    "permissions",
                    FlavorAndroidOverride::permissions,
                    Schemas.list(Schemas.string().nonBlank()),
                    required = false,
                )
                field(
                    "shortcuts",
                    FlavorAndroidOverride::shortcuts,
                    androidShortcutsListSchema.nullable(),
                    required = false,
                )
                field(
                    "shareTargets",
                    FlavorAndroidOverride::shareTargets,
                    androidShareTargetsListSchema.nullable(),
                    required = false,
                )
                field(
                    "proguardFiles",
                    FlavorAndroidOverride::proguardFiles,
                    Schemas.list(projectPathSchema),
                    required = false,
                )
                field(
                    "signing",
                    FlavorAndroidOverride::signing,
                    androidSigningSchema.nullable(),
                    required = false,
                )
                field(
                    "signingEnvPrefix",
                    FlavorAndroidOverride::signingEnvPrefix,
                    Schemas.string().nonBlank().nullable(),
                    required = false,
                )
            }
            .describe("Per-flavor Android build and manifest overrides")

    private val flavorConfigSchema: Schema<FlavorConfig> =
        Schemas.objectOf<FlavorConfig> {
                field(
                    "applicationId",
                    FlavorConfig::applicationId,
                    Schemas.string().nonBlank().nullable(),
                    required = false,
                )
                field(
                    "applicationIdSuffix",
                    FlavorConfig::applicationIdSuffix,
                    Schemas.string().nonBlank().nullable(),
                    required = false,
                )
                field(
                    "versionNameSuffix",
                    FlavorConfig::versionNameSuffix,
                    Schemas.string().nonBlank().nullable(),
                    required = false,
                )
                field(
                    "label",
                    FlavorConfig::label,
                    Schemas.string().nonBlank().nullable(),
                    required = false,
                )
                field(
                    "icon",
                    FlavorConfig::icon,
                    Schemas.string().nonBlank().nullable(),
                    required = false,
                )
                field(
                    "roundIcon",
                    FlavorConfig::roundIcon,
                    Schemas.string().nonBlank().nullable(),
                    required = false,
                )
                field(
                    "android",
                    FlavorConfig::android,
                    flavorAndroidSchema.nullable(),
                    required = false,
                )
                field(
                    "dependencies",
                    FlavorConfig::dependencies,
                    dependencyMapSchema,
                    required = false,
                )
                field("config", FlavorConfig::config, configMapSchema, required = false)
            }
            .describe("Product flavor definition")

    /** Schema for [CrowManifest], including optional top-level `"$schema"`. */
    public val schema: Schema<CrowManifest> =
        Schemas.objectOf<CrowManifest> {
                field(
                    name = "\$schema",
                    getter = CrowManifest::schemaRef,
                    schema =
                        Schemas.string()
                            .nonBlank()
                            .nullable()
                            .describe(
                                "Optional JSON Schema URI for IDE autocomplete (excluded from crow.lock manifestHash)"
                            ),
                    required = false,
                )
                field(
                    name = "schemaVersion",
                    getter = CrowManifest::schemaVersion,
                    schema =
                        Schemas.int()
                            .inRange(1..1)
                            .describe("Crow manifest schema version (must be 1)"),
                    required = false,
                )
                field(
                    name = "name",
                    getter = CrowManifest::name,
                    schema =
                        Schemas.string()
                            .nonBlank()
                            .matches(
                                NAME_REGEX,
                                "Project name must start with a letter and use letters, digits, '-', '_', or '.'",
                            )
                            .describe("Project name"),
                )
                field(
                    name = "version",
                    getter = CrowManifest::version,
                    schema = Schemas.string().nonBlank().describe("Project semantic version"),
                    required = false,
                )
                field(
                    name = "package",
                    getter = CrowManifest::packageName,
                    schema =
                        Schemas.string()
                            .nonBlank()
                            .matches(
                                PACKAGE_REGEX,
                                "Package must be lowercase dot-separated segments (e.g. com.example.app)",
                            )
                            .describe("Root Kotlin/Android namespace"),
                )
                field(
                    name = "crow",
                    getter = { it.crow.version },
                    schema =
                        Schemas.string()
                            .nonBlank()
                            .describe("Crow BOM and compiler plugin version"),
                    required = false,
                )
                field(
                    name = "kotlin",
                    getter = { it.crow.kotlinVersion },
                    schema = Schemas.string().nonBlank().describe("Kotlin K2 compiler version"),
                    required = false,
                )
                field(
                    name = "jvmTarget",
                    getter = { it.crow.jvmTarget },
                    schema = Schemas.int().inRange(11..25).describe("JVM bytecode target version"),
                    required = false,
                )
                field(
                    name = "targets",
                    getter = { it.targets.map(BuildTarget::id) },
                    schema =
                        Schemas.list(
                                Schemas.string()
                                    .oneOf(*BuildTarget.entries.map(BuildTarget::id).toTypedArray())
                            )
                            .nonEmpty()
                            .unique("Duplicate target")
                            .describe("Enabled build targets"),
                    required = false,
                )
                field("android", CrowManifest::android, androidSchema, required = false)
                field("routes", CrowManifest::routes, routesSchema, required = false)
                field("symbols", CrowManifest::symbols, symbolsSchema, required = false)
                field(
                    "repositories",
                    CrowManifest::repositories,
                    Schemas.list(repositorySchema).nonEmpty(),
                    required = false,
                )
                field(
                    "dependencies",
                    CrowManifest::dependencies,
                    dependencyMapSchema,
                    required = false,
                )
                field(
                    "testDependencies",
                    CrowManifest::testDependencies,
                    dependencyMapSchema,
                    required = false,
                )
                field(
                    name = "overrides",
                    getter = CrowManifest::overrides,
                    schema =
                        Schemas.map(Schemas.string().nonBlank())
                            .describe("Forced dependency version overrides"),
                    required = false,
                )
                field("sourceRoots", CrowManifest::sourceRoots, sourceRootsSchema, required = false)
                field(
                    "defaultFlavor",
                    CrowManifest::defaultFlavor,
                    Schemas.string()
                        .nonBlank()
                        .nullable()
                        .describe("Default product flavor selected when --flavor is omitted"),
                    required = false,
                )
                field("config", CrowManifest::config, configMapSchema, required = false)
                field(
                    "flavors",
                    CrowManifest::flavors,
                    Schemas.map(
                            valueSchema = flavorConfigSchema,
                            keySchema =
                                Schemas.string()
                                    .matches(
                                        ManifestValidator.FLAVOR_NAME_REGEX,
                                        "Flavor name must start with a lowercase letter and use ASCII letters/digits",
                                    ),
                        )
                        .describe("Single-dimension product flavors (free, pro, staging, prod)"),
                    required = false,
                )
            }
            .describe("Crow declarative project manifest (crow.jsonc / crow.toml)")

    /**
     * Validates [manifest] against [schema], returning a structured `:crow-schema` [ParseResult].
     */
    public fun validate(manifest: CrowManifest): ParseResult<CrowManifest> =
        schema.safeParse(manifest)

    /**
     * Validates [manifest] and throws [ManifestValidationException] with formatted issue paths on
     * failure.
     */
    public fun validateOrThrow(manifest: CrowManifest): CrowManifest =
        when (val res = validate(manifest)) {
            is ParseResult.Success -> res.value
            is ParseResult.Failure ->
                throw ManifestValidationException(
                    res.issues.map { issue ->
                        val p = issue.pathString
                        if (p.isEmpty()) issue.message else "$p: ${issue.message}"
                    }
                )
        }

    /**
     * Exports the authoritative JSON Schema Draft 2020-12 document directly from `:crow-schema`,
     * augmented with JSONC wire-format shorthands (string or object dependencies, boolean or object
     * `routes`, string or object `repositories`, string or object `crow`, and integer or
     * `"<major>.<minor>"` `android.compileSdk`).
     */
    public fun exportJsonSchema(): String {
        val base = JsoncParser.parseObject(schema.toJsonSchema(), "crow.schema.json")
        val props =
            (base.entries["properties"] as? ConfigNode.ObjectNode)?.entries?.toMutableMap()
                ?: return schema.toJsonSchema()

        // 1. Dependency maps accept string ("bom" / "1.0.0") OR object ({ version, excludes }, {
        // bom, excludes }, { path }).
        val wireDepSpec =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "oneOf" to
                        ConfigNode.ArrayNode(
                            listOf(
                                ConfigNode.ObjectNode(
                                    linkedMapOf(
                                        "description" to
                                            ConfigNode.StringNode(
                                                "'bom' or explicit Maven version string"
                                            ),
                                        "minLength" to ConfigNode.IntNode(1L),
                                        "type" to ConfigNode.StringNode("string"),
                                    )
                                ),
                                ConfigNode.ObjectNode(
                                    linkedMapOf(
                                        "additionalProperties" to ConfigNode.BoolNode(false),
                                        "description" to
                                            ConfigNode.StringNode(
                                                "Version managed by the Crow BOM with optional exclusions"
                                            ),
                                        "properties" to
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "bom" to
                                                        ConfigNode.ObjectNode(
                                                            linkedMapOf(
                                                                "const" to
                                                                    ConfigNode.BoolNode(true),
                                                                "type" to
                                                                    ConfigNode.StringNode(
                                                                        "boolean"
                                                                    ),
                                                            )
                                                        ),
                                                    "excludes" to
                                                        ConfigNode.ObjectNode(
                                                            linkedMapOf(
                                                                "items" to
                                                                    ConfigNode.ObjectNode(
                                                                        linkedMapOf(
                                                                            "minLength" to
                                                                                ConfigNode.IntNode(
                                                                                    1L
                                                                                ),
                                                                            "type" to
                                                                                ConfigNode
                                                                                    .StringNode(
                                                                                        "string"
                                                                                    ),
                                                                        )
                                                                    ),
                                                                "type" to
                                                                    ConfigNode.StringNode("array"),
                                                            )
                                                        ),
                                                )
                                            ),
                                        "required" to
                                            ConfigNode.ArrayNode(
                                                listOf(ConfigNode.StringNode("bom"))
                                            ),
                                        "type" to ConfigNode.StringNode("object"),
                                    )
                                ),
                                ConfigNode.ObjectNode(
                                    linkedMapOf(
                                        "additionalProperties" to ConfigNode.BoolNode(false),
                                        "description" to
                                            ConfigNode.StringNode(
                                                "Explicit Maven version specification"
                                            ),
                                        "properties" to
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "excludes" to
                                                        ConfigNode.ObjectNode(
                                                            linkedMapOf(
                                                                "items" to
                                                                    ConfigNode.ObjectNode(
                                                                        linkedMapOf(
                                                                            "minLength" to
                                                                                ConfigNode.IntNode(
                                                                                    1L
                                                                                ),
                                                                            "type" to
                                                                                ConfigNode
                                                                                    .StringNode(
                                                                                        "string"
                                                                                    ),
                                                                        )
                                                                    ),
                                                                "type" to
                                                                    ConfigNode.StringNode("array"),
                                                            )
                                                        ),
                                                    "version" to
                                                        ConfigNode.ObjectNode(
                                                            linkedMapOf(
                                                                "minLength" to
                                                                    ConfigNode.IntNode(1L),
                                                                "type" to
                                                                    ConfigNode.StringNode("string"),
                                                            )
                                                        ),
                                                )
                                            ),
                                        "required" to
                                            ConfigNode.ArrayNode(
                                                listOf(ConfigNode.StringNode("version"))
                                            ),
                                        "type" to ConfigNode.StringNode("object"),
                                    )
                                ),
                                ConfigNode.ObjectNode(
                                    linkedMapOf(
                                        "additionalProperties" to ConfigNode.BoolNode(false),
                                        "description" to
                                            ConfigNode.StringNode(
                                                "Local sibling project path dependency"
                                            ),
                                        "properties" to
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "path" to
                                                        ConfigNode.ObjectNode(
                                                            linkedMapOf(
                                                                "minLength" to
                                                                    ConfigNode.IntNode(1L),
                                                                "type" to
                                                                    ConfigNode.StringNode("string"),
                                                            )
                                                        )
                                                )
                                            ),
                                        "required" to
                                            ConfigNode.ArrayNode(
                                                listOf(ConfigNode.StringNode("path"))
                                            ),
                                        "type" to ConfigNode.StringNode("object"),
                                    )
                                ),
                            )
                        )
                )
            )
        for (depField in listOf("dependencies", "testDependencies")) {
            val cur = props[depField] as? ConfigNode.ObjectNode ?: continue
            val updated = LinkedHashMap(cur.entries)
            updated["additionalProperties"] = wireDepSpec
            props[depField] = ConfigNode.ObjectNode(updated)
        }

        // 2. routes accepts either a boolean shorthand (`"routes": true`) or an object (`{ enabled,
        // dir, package }`).
        (props["routes"] as? ConfigNode.ObjectNode)?.let { routesObj ->
            val closedRoutesObj =
                ConfigNode.ObjectNode(
                    routesObj.entries + ("additionalProperties" to ConfigNode.BoolNode(false))
                )
            props["routes"] =
                ConfigNode.ObjectNode(
                    linkedMapOf(
                        "description" to
                            (routesObj.entries["description"]
                                ?: ConfigNode.StringNode(
                                    "File-based routing codegen configuration"
                                )),
                        "oneOf" to
                            ConfigNode.ArrayNode(
                                listOf(
                                    ConfigNode.ObjectNode(
                                        linkedMapOf("type" to ConfigNode.StringNode("boolean"))
                                    ),
                                    closedRoutesObj,
                                )
                            ),
                    )
                )
        }

        // 3. repositories accepts an array of string shorthands/URLs or `{ name?, url }` objects,
        // or a table map.
        val repoObjectItem =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "additionalProperties" to ConfigNode.BoolNode(false),
                    "properties" to
                        ConfigNode.ObjectNode(
                            linkedMapOf(
                                "name" to
                                    ConfigNode.ObjectNode(
                                        linkedMapOf(
                                            "minLength" to ConfigNode.IntNode(1L),
                                            "type" to ConfigNode.StringNode("string"),
                                        )
                                    ),
                                "url" to
                                    ConfigNode.ObjectNode(
                                        linkedMapOf(
                                            "minLength" to ConfigNode.IntNode(1L),
                                            "type" to ConfigNode.StringNode("string"),
                                        )
                                    ),
                            )
                        ),
                    "required" to ConfigNode.ArrayNode(listOf(ConfigNode.StringNode("url"))),
                    "type" to ConfigNode.StringNode("object"),
                )
            )
        val repoArraySchema =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "items" to
                        ConfigNode.ObjectNode(
                            linkedMapOf(
                                "oneOf" to
                                    ConfigNode.ArrayNode(
                                        listOf(
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "minLength" to ConfigNode.IntNode(1L),
                                                    "type" to ConfigNode.StringNode("string"),
                                                )
                                            ),
                                            repoObjectItem,
                                        )
                                    )
                            )
                        ),
                    "minItems" to ConfigNode.IntNode(1L),
                    "type" to ConfigNode.StringNode("array"),
                )
            )
        val repoMapSchema =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "additionalProperties" to
                        ConfigNode.ObjectNode(
                            linkedMapOf(
                                "oneOf" to
                                    ConfigNode.ArrayNode(
                                        listOf(
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "type" to ConfigNode.StringNode("boolean")
                                                )
                                            ),
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "minLength" to ConfigNode.IntNode(1L),
                                                    "type" to ConfigNode.StringNode("string"),
                                                )
                                            ),
                                        )
                                    )
                            )
                        ),
                    "type" to ConfigNode.StringNode("object"),
                )
            )
        props["repositories"] =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "description" to
                        ConfigNode.StringNode(
                            "Ordered Maven repositories ('mavenLocal', 'mavenCentral', 'google', URL strings, or { name, url } objects)"
                        ),
                    "oneOf" to ConfigNode.ArrayNode(listOf(repoArraySchema, repoMapSchema)),
                )
            )

        // 4. crow accepts either a version string (`"0.1.0"`) or a toolchain config object.
        (props["crow"] as? ConfigNode.ObjectNode)?.let { crowStr ->
            props["crow"] =
                ConfigNode.ObjectNode(
                    linkedMapOf(
                        "description" to
                            (crowStr.entries["description"]
                                ?: ConfigNode.StringNode(
                                    "Crow BOM and compiler plugin version or toolchain table"
                                )),
                        "oneOf" to
                            ConfigNode.ArrayNode(
                                listOf(
                                    crowStr,
                                    ConfigNode.ObjectNode(
                                        linkedMapOf(
                                            "additionalProperties" to ConfigNode.BoolNode(false),
                                            "properties" to
                                                ConfigNode.ObjectNode(
                                                    linkedMapOf(
                                                        "jvmTarget" to
                                                            ConfigNode.ObjectNode(
                                                                linkedMapOf(
                                                                    "maximum" to
                                                                        ConfigNode.IntNode(25L),
                                                                    "minimum" to
                                                                        ConfigNode.IntNode(11L),
                                                                    "type" to
                                                                        ConfigNode.StringNode(
                                                                            "integer"
                                                                        ),
                                                                )
                                                            ),
                                                        "kotlin" to
                                                            ConfigNode.ObjectNode(
                                                                linkedMapOf(
                                                                    "minLength" to
                                                                        ConfigNode.IntNode(1L),
                                                                    "type" to
                                                                        ConfigNode.StringNode(
                                                                            "string"
                                                                        ),
                                                                )
                                                            ),
                                                        "routes" to
                                                            ConfigNode.ObjectNode(
                                                                linkedMapOf(
                                                                    "type" to
                                                                        ConfigNode.StringNode(
                                                                            "boolean"
                                                                        )
                                                                )
                                                            ),
                                                        "version" to
                                                            ConfigNode.ObjectNode(
                                                                linkedMapOf(
                                                                    "minLength" to
                                                                        ConfigNode.IntNode(1L),
                                                                    "type" to
                                                                        ConfigNode.StringNode(
                                                                            "string"
                                                                        ),
                                                                )
                                                            ),
                                                    )
                                                ),
                                            "type" to ConfigNode.StringNode("object"),
                                        )
                                    ),
                                )
                            ),
                    )
                )
        }

        // 5. Optional [app] table (TOML / nested JSONC alternative to top-level
        // name/version/package).
        props["app"] =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "additionalProperties" to ConfigNode.BoolNode(false),
                    "description" to
                        ConfigNode.StringNode(
                            "Optional app identity table (alternative to top-level name/version/package)"
                        ),
                    "properties" to
                        ConfigNode.ObjectNode(
                            linkedMapOf(
                                "name" to
                                    (props["name"]
                                        ?: ConfigNode.ObjectNode(
                                            linkedMapOf(
                                                "minLength" to ConfigNode.IntNode(1L),
                                                "type" to ConfigNode.StringNode("string"),
                                            )
                                        )),
                                "package" to
                                    (props["package"]
                                        ?: ConfigNode.ObjectNode(
                                            linkedMapOf(
                                                "minLength" to ConfigNode.IntNode(1L),
                                                "type" to ConfigNode.StringNode("string"),
                                            )
                                        )),
                                "version" to
                                    (props["version"]
                                        ?: ConfigNode.ObjectNode(
                                            linkedMapOf(
                                                "minLength" to ConfigNode.IntNode(1L),
                                                "type" to ConfigNode.StringNode("string"),
                                            )
                                        )),
                            )
                        ),
                    "type" to ConfigNode.StringNode("object"),
                )
            )

        // 6. android.compileSdk accepts an integer (37) or "<major>.<minor>" string ("37.2");
        //    compileSdkMinor is an internal model field and not a separate wire key.
        //    Close android, android.media, android.backup and android.signing (adding wire alias
        // passwordEnv).
        (props["android"] as? ConfigNode.ObjectNode)?.let { androidObj ->
            val androidProps =
                (androidObj.entries["properties"] as? ConfigNode.ObjectNode)
                    ?.entries
                    ?.toMutableMap()
            if (androidProps != null) {
                val compileSdkInt = androidProps["compileSdk"] as? ConfigNode.ObjectNode
                if (compileSdkInt != null) {
                    androidProps["compileSdk"] =
                        ConfigNode.ObjectNode(
                            linkedMapOf(
                                "description" to
                                    ConfigNode.StringNode(
                                        "Android compileSdk integer (e.g. 37) or '<major>.<minor>' string (e.g. '37.2')"
                                    ),
                                "oneOf" to
                                    ConfigNode.ArrayNode(
                                        listOf(
                                            compileSdkInt,
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "pattern" to
                                                        ConfigNode.StringNode("^\\d+(\\.\\d+)?$"),
                                                    "type" to ConfigNode.StringNode("string"),
                                                )
                                            ),
                                        )
                                    ),
                            )
                        )
                }
                androidProps.remove("compileSdkMinor")
                (androidProps["splash"] as? ConfigNode.ObjectNode)?.let { splashNullable ->
                    val anyOf = (splashNullable.entries["anyOf"] as? ConfigNode.ArrayNode)?.elements
                    if (anyOf != null) {
                        val closed = anyOf.map { branch ->
                            val bObj = branch as? ConfigNode.ObjectNode
                            if (
                                bObj != null &&
                                    (bObj.entries["type"] as? ConfigNode.StringNode)?.value ==
                                        "object"
                            ) {
                                val faProps =
                                    (bObj.entries["properties"] as? ConfigNode.ObjectNode)
                                        ?.entries
                                        ?.toMutableMap()
                                if (faProps != null) {
                                    for (arrayField in listOf("shortcuts", "shareTargets")) {
                                        (faProps[arrayField] as? ConfigNode.ObjectNode)?.let {
                                            nullableArr ->
                                            val arrAnyOf =
                                                (nullableArr.entries["anyOf"]
                                                        as? ConfigNode.ArrayNode)
                                                    ?.elements
                                            if (arrAnyOf != null) {
                                                val closedArrAnyOf = arrAnyOf.map { arrBranch ->
                                                    val abObj = arrBranch as? ConfigNode.ObjectNode
                                                    val items =
                                                        abObj?.entries?.get("items")
                                                            as? ConfigNode.ObjectNode
                                                    if (
                                                        abObj != null &&
                                                            items != null &&
                                                            (abObj.entries["type"]
                                                                    as? ConfigNode.StringNode)
                                                                ?.value == "array"
                                                    ) {
                                                        ConfigNode.ObjectNode(
                                                            abObj.entries +
                                                                ("items" to
                                                                    ConfigNode.ObjectNode(
                                                                        items.entries +
                                                                            ("additionalProperties" to
                                                                                ConfigNode.BoolNode(
                                                                                    false
                                                                                ))
                                                                    ))
                                                        )
                                                    } else {
                                                        arrBranch
                                                    }
                                                }
                                                faProps[arrayField] =
                                                    ConfigNode.ObjectNode(
                                                        nullableArr.entries +
                                                            ("anyOf" to
                                                                ConfigNode.ArrayNode(
                                                                    closedArrAnyOf
                                                                ))
                                                    )
                                            }
                                        }
                                    }
                                    ConfigNode.ObjectNode(
                                        bObj.entries +
                                            mapOf(
                                                "properties" to ConfigNode.ObjectNode(faProps),
                                                "additionalProperties" to ConfigNode.BoolNode(false),
                                            )
                                    )
                                } else {
                                    ConfigNode.ObjectNode(
                                        bObj.entries +
                                            ("additionalProperties" to ConfigNode.BoolNode(false))
                                    )
                                }
                            } else {
                                branch
                            }
                        }
                        androidProps["splash"] =
                            ConfigNode.ObjectNode(
                                splashNullable.entries + ("anyOf" to ConfigNode.ArrayNode(closed))
                            )
                    }
                }
                (androidProps["media"] as? ConfigNode.ObjectNode)?.let { mediaObj ->
                    androidProps["media"] =
                        ConfigNode.ObjectNode(
                            mediaObj.entries +
                                ("additionalProperties" to ConfigNode.BoolNode(false))
                        )
                }
                (androidProps["system"] as? ConfigNode.ObjectNode)?.let { systemObj ->
                    val sysProps =
                        (systemObj.entries["properties"] as? ConfigNode.ObjectNode)
                            ?.entries
                            ?.toMutableMap()
                    if (sysProps != null) {
                        (sysProps["foreground"] as? ConfigNode.ObjectNode)?.let { fgNullable ->
                            val anyOf =
                                (fgNullable.entries["anyOf"] as? ConfigNode.ArrayNode)?.elements
                            if (anyOf != null) {
                                val closed = anyOf.map { branch ->
                                    val bObj = branch as? ConfigNode.ObjectNode
                                    if (
                                        bObj != null &&
                                            (bObj.entries["type"] as? ConfigNode.StringNode)
                                                ?.value == "object"
                                    ) {
                                        ConfigNode.ObjectNode(
                                            bObj.entries +
                                                ("additionalProperties" to
                                                    ConfigNode.BoolNode(false))
                                        )
                                    } else {
                                        branch
                                    }
                                }
                                sysProps["foreground"] =
                                    ConfigNode.ObjectNode(
                                        fgNullable.entries +
                                            ("anyOf" to ConfigNode.ArrayNode(closed))
                                    )
                            }
                        }
                        androidProps["system"] =
                            ConfigNode.ObjectNode(
                                systemObj.entries +
                                    mapOf(
                                        "properties" to ConfigNode.ObjectNode(sysProps),
                                        "additionalProperties" to ConfigNode.BoolNode(false),
                                    )
                            )
                    } else {
                        androidProps["system"] =
                            ConfigNode.ObjectNode(
                                systemObj.entries +
                                    ("additionalProperties" to ConfigNode.BoolNode(false))
                            )
                    }
                }
                (androidProps["signing"] as? ConfigNode.ObjectNode)?.let { signingNullable ->
                    val anyOf =
                        (signingNullable.entries["anyOf"] as? ConfigNode.ArrayNode)?.elements
                    if (anyOf != null) {
                        val updatedAnyOf = anyOf.map { branch ->
                            val bObj = branch as? ConfigNode.ObjectNode
                            if (
                                bObj != null &&
                                    (bObj.entries["type"] as? ConfigNode.StringNode)?.value ==
                                        "object"
                            ) {
                                val sProps =
                                    (bObj.entries["properties"] as? ConfigNode.ObjectNode)
                                        ?.entries
                                        ?.toMutableMap() ?: LinkedHashMap()
                                sProps["passwordEnv"] =
                                    ConfigNode.ObjectNode(
                                        linkedMapOf(
                                            "anyOf" to
                                                ConfigNode.ArrayNode(
                                                    listOf(
                                                        ConfigNode.ObjectNode(
                                                            linkedMapOf(
                                                                "minLength" to
                                                                    ConfigNode.IntNode(1L),
                                                                "type" to
                                                                    ConfigNode.StringNode("string"),
                                                            )
                                                        ),
                                                        ConfigNode.ObjectNode(
                                                            linkedMapOf(
                                                                "type" to
                                                                    ConfigNode.StringNode("null")
                                                            )
                                                        ),
                                                    )
                                                )
                                        )
                                    )
                                ConfigNode.ObjectNode(
                                    bObj.entries +
                                        mapOf(
                                            "properties" to ConfigNode.ObjectNode(sProps),
                                            "additionalProperties" to ConfigNode.BoolNode(false),
                                        )
                                )
                            } else {
                                branch
                            }
                        }
                        androidProps["signing"] =
                            ConfigNode.ObjectNode(
                                signingNullable.entries +
                                    ("anyOf" to ConfigNode.ArrayNode(updatedAnyOf))
                            )
                    }
                }
                (androidProps["backup"] as? ConfigNode.ObjectNode)?.let { backupNullable ->
                    val anyOf = (backupNullable.entries["anyOf"] as? ConfigNode.ArrayNode)?.elements
                    if (anyOf != null) {
                        val closed = anyOf.map { branch ->
                            val bObj = branch as? ConfigNode.ObjectNode
                            if (
                                bObj != null &&
                                    (bObj.entries["type"] as? ConfigNode.StringNode)?.value ==
                                        "object"
                            ) {
                                val faProps =
                                    (bObj.entries["properties"] as? ConfigNode.ObjectNode)
                                        ?.entries
                                        ?.toMutableMap()
                                if (faProps != null) {
                                    for (arrayField in listOf("shortcuts", "shareTargets")) {
                                        (faProps[arrayField] as? ConfigNode.ObjectNode)?.let {
                                            nullableArr ->
                                            val arrAnyOf =
                                                (nullableArr.entries["anyOf"]
                                                        as? ConfigNode.ArrayNode)
                                                    ?.elements
                                            if (arrAnyOf != null) {
                                                val closedArrAnyOf = arrAnyOf.map { arrBranch ->
                                                    val abObj = arrBranch as? ConfigNode.ObjectNode
                                                    val items =
                                                        abObj?.entries?.get("items")
                                                            as? ConfigNode.ObjectNode
                                                    if (
                                                        abObj != null &&
                                                            items != null &&
                                                            (abObj.entries["type"]
                                                                    as? ConfigNode.StringNode)
                                                                ?.value == "array"
                                                    ) {
                                                        ConfigNode.ObjectNode(
                                                            abObj.entries +
                                                                ("items" to
                                                                    ConfigNode.ObjectNode(
                                                                        items.entries +
                                                                            ("additionalProperties" to
                                                                                ConfigNode.BoolNode(
                                                                                    false
                                                                                ))
                                                                    ))
                                                        )
                                                    } else {
                                                        arrBranch
                                                    }
                                                }
                                                faProps[arrayField] =
                                                    ConfigNode.ObjectNode(
                                                        nullableArr.entries +
                                                            ("anyOf" to
                                                                ConfigNode.ArrayNode(
                                                                    closedArrAnyOf
                                                                ))
                                                    )
                                            }
                                        }
                                    }
                                    ConfigNode.ObjectNode(
                                        bObj.entries +
                                            mapOf(
                                                "properties" to ConfigNode.ObjectNode(faProps),
                                                "additionalProperties" to ConfigNode.BoolNode(false),
                                            )
                                    )
                                } else {
                                    ConfigNode.ObjectNode(
                                        bObj.entries +
                                            ("additionalProperties" to ConfigNode.BoolNode(false))
                                    )
                                }
                            } else {
                                branch
                            }
                        }
                        androidProps["backup"] =
                            ConfigNode.ObjectNode(
                                backupNullable.entries + ("anyOf" to ConfigNode.ArrayNode(closed))
                            )
                    }
                }
                for (arrayField in listOf("shortcuts", "shareTargets")) {
                    (androidProps[arrayField] as? ConfigNode.ObjectNode)?.let { arrObj ->
                        val items = arrObj.entries["items"] as? ConfigNode.ObjectNode
                        if (items != null) {
                            androidProps[arrayField] =
                                ConfigNode.ObjectNode(
                                    arrObj.entries +
                                        ("items" to
                                            ConfigNode.ObjectNode(
                                                items.entries +
                                                    ("additionalProperties" to
                                                        ConfigNode.BoolNode(false))
                                            ))
                                )
                        }
                    }
                }
                val updatedAndroid = LinkedHashMap(androidObj.entries)
                updatedAndroid["properties"] = ConfigNode.ObjectNode(androidProps)
                updatedAndroid["additionalProperties"] = ConfigNode.BoolNode(false)
                props["android"] = ConfigNode.ObjectNode(updatedAndroid)
            }
        }

        // 7. Close symbols and sourceRoots objects against unknown keys.
        for (closedField in listOf("symbols", "sourceRoots")) {
            (props[closedField] as? ConfigNode.ObjectNode)?.let { obj ->
                props[closedField] =
                    ConfigNode.ObjectNode(
                        obj.entries + ("additionalProperties" to ConfigNode.BoolNode(false))
                    )
            }
        }

        // 8. Wire-format schemas for `config` (primitive JSON scalars) and `flavors` (closed
        // flavor objects with wire-format `dependencies` and `config`).
        val wireConfigValueSchema =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "oneOf" to
                        ConfigNode.ArrayNode(
                            listOf(
                                ConfigNode.ObjectNode(
                                    linkedMapOf("type" to ConfigNode.StringNode("string"))
                                ),
                                ConfigNode.ObjectNode(
                                    linkedMapOf("type" to ConfigNode.StringNode("boolean"))
                                ),
                                ConfigNode.ObjectNode(
                                    linkedMapOf("type" to ConfigNode.StringNode("integer"))
                                ),
                                ConfigNode.ObjectNode(
                                    linkedMapOf("type" to ConfigNode.StringNode("number"))
                                ),
                            )
                        )
                )
            )
        val wireConfigMapSchema =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "additionalProperties" to wireConfigValueSchema,
                    "description" to
                        ConfigNode.StringNode(
                            "Typed key-value config entries emitted onto <package>.CrowConfig"
                        ),
                    "propertyNames" to
                        ConfigNode.ObjectNode(
                            linkedMapOf(
                                "not" to
                                    ConfigNode.ObjectNode(
                                        linkedMapOf(
                                            "enum" to
                                                ConfigNode.ArrayNode(
                                                    CrowConfigGenerator.RESERVED_KEYS.sorted()
                                                        .map(ConfigNode::StringNode)
                                                )
                                        )
                                    ),
                                "pattern" to
                                    ConfigNode.StringNode(
                                        CrowConfigGenerator.CONFIG_KEY_REGEX.pattern
                                    ),
                            )
                        ),
                    "type" to ConfigNode.StringNode("object"),
                )
            )
        props["config"] = wireConfigMapSchema

        (props["flavors"] as? ConfigNode.ObjectNode)?.let { flavorsObj ->
            val flavorVal = flavorsObj.entries["additionalProperties"] as? ConfigNode.ObjectNode
            if (flavorVal != null) {
                val fProps =
                    (flavorVal.entries["properties"] as? ConfigNode.ObjectNode)
                        ?.entries
                        ?.toMutableMap() ?: LinkedHashMap()
                fProps["config"] = wireConfigMapSchema
                (fProps["dependencies"] as? ConfigNode.ObjectNode)?.let { depObj ->
                    fProps["dependencies"] =
                        ConfigNode.ObjectNode(
                            depObj.entries + ("additionalProperties" to wireDepSpec)
                        )
                }
                (fProps["android"] as? ConfigNode.ObjectNode)?.let { faNullable ->
                    val anyOf = (faNullable.entries["anyOf"] as? ConfigNode.ArrayNode)?.elements
                    if (anyOf != null) {
                        val closedBranches = anyOf.map { branch ->
                            val bObj = branch as? ConfigNode.ObjectNode
                            if (
                                bObj != null &&
                                    (bObj.entries["type"] as? ConfigNode.StringNode)?.value ==
                                        "object"
                            ) {
                                val faProps =
                                    (bObj.entries["properties"] as? ConfigNode.ObjectNode)
                                        ?.entries
                                        ?.toMutableMap()
                                if (faProps != null) {
                                    for (arrayField in listOf("shortcuts", "shareTargets")) {
                                        (faProps[arrayField] as? ConfigNode.ObjectNode)?.let {
                                            nullableArr ->
                                            val arrAnyOf =
                                                (nullableArr.entries["anyOf"]
                                                        as? ConfigNode.ArrayNode)
                                                    ?.elements
                                            if (arrAnyOf != null) {
                                                val closedArrAnyOf = arrAnyOf.map { arrBranch ->
                                                    val abObj = arrBranch as? ConfigNode.ObjectNode
                                                    val items =
                                                        abObj?.entries?.get("items")
                                                            as? ConfigNode.ObjectNode
                                                    if (
                                                        abObj != null &&
                                                            items != null &&
                                                            (abObj.entries["type"]
                                                                    as? ConfigNode.StringNode)
                                                                ?.value == "array"
                                                    ) {
                                                        ConfigNode.ObjectNode(
                                                            abObj.entries +
                                                                ("items" to
                                                                    ConfigNode.ObjectNode(
                                                                        items.entries +
                                                                            ("additionalProperties" to
                                                                                ConfigNode.BoolNode(
                                                                                    false
                                                                                ))
                                                                    ))
                                                        )
                                                    } else {
                                                        arrBranch
                                                    }
                                                }
                                                faProps[arrayField] =
                                                    ConfigNode.ObjectNode(
                                                        nullableArr.entries +
                                                            ("anyOf" to
                                                                ConfigNode.ArrayNode(
                                                                    closedArrAnyOf
                                                                ))
                                                    )
                                            }
                                        }
                                    }
                                    ConfigNode.ObjectNode(
                                        bObj.entries +
                                            mapOf(
                                                "properties" to ConfigNode.ObjectNode(faProps),
                                                "additionalProperties" to ConfigNode.BoolNode(false),
                                            )
                                    )
                                } else {
                                    ConfigNode.ObjectNode(
                                        bObj.entries +
                                            ("additionalProperties" to ConfigNode.BoolNode(false))
                                    )
                                }
                            } else {
                                branch
                            }
                        }
                        fProps["android"] =
                            ConfigNode.ObjectNode(
                                faNullable.entries + ("anyOf" to ConfigNode.ArrayNode(closedBranches))
                            )
                    }
                }
                val closedFlavor =
                    ConfigNode.ObjectNode(
                        flavorVal.entries +
                            mapOf(
                                "properties" to ConfigNode.ObjectNode(fProps),
                                "additionalProperties" to ConfigNode.BoolNode(false),
                            )
                    )
                props["flavors"] =
                    ConfigNode.ObjectNode(
                        flavorsObj.entries + ("additionalProperties" to closedFlavor)
                    )
            }
        }

        val rootOut = LinkedHashMap(base.entries)
        rootOut["properties"] = ConfigNode.ObjectNode(props)
        rootOut["additionalProperties"] = ConfigNode.BoolNode(false)
        // Because `name` and `package` may be declared either at root or inside the `app` table,
        // express their requirement via `allOf` + `anyOf` instead of unconditional root `required`.
        val remainingRequired =
            (rootOut["required"] as? ConfigNode.ArrayNode)
                ?.elements
                ?.filterNot { (it as? ConfigNode.StringNode)?.value in setOf("name", "package") }
                .orEmpty()
        if (remainingRequired.isEmpty()) {
            rootOut.remove("required")
        } else {
            rootOut["required"] = ConfigNode.ArrayNode(remainingRequired)
        }
        fun rootOrAppRequired(fieldName: String): ConfigNode.ObjectNode =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "anyOf" to
                        ConfigNode.ArrayNode(
                            listOf(
                                ConfigNode.ObjectNode(
                                    linkedMapOf(
                                        "required" to
                                            ConfigNode.ArrayNode(
                                                listOf(ConfigNode.StringNode(fieldName))
                                            )
                                    )
                                ),
                                ConfigNode.ObjectNode(
                                    linkedMapOf(
                                        "properties" to
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "app" to
                                                        ConfigNode.ObjectNode(
                                                            linkedMapOf(
                                                                "required" to
                                                                    ConfigNode.ArrayNode(
                                                                        listOf(
                                                                            ConfigNode.StringNode(
                                                                                fieldName
                                                                            )
                                                                        )
                                                                    )
                                                            )
                                                        )
                                                )
                                            ),
                                        "required" to
                                            ConfigNode.ArrayNode(
                                                listOf(ConfigNode.StringNode("app"))
                                            ),
                                    )
                                ),
                            )
                        )
                )
            )
        rootOut["allOf"] =
            ConfigNode.ArrayNode(listOf(rootOrAppRequired("name"), rootOrAppRequired("package")))
        return ConfigNode.ObjectNode(rootOut).toCanonicalJson()
    }
}
