package crow.codegen.app

import crow.codegen.manifest.AndroidSharesConfig
import java.io.File

/** Source file input for `@CrowApp` / `@CrowApplication` scanning (relative path + UTF-8 text). */
public data class AppSource(
    public val path: String,
    public val text: String,
)

/** Parsed `@CrowApp` entry-point metadata. */
public data class CrowAppEntry(
    public val sourcePath: String,
    public val line: Int,
    public val packageName: String,
    public val functionName: String,
    public val label: String = "",
    public val edgeToEdge: Boolean = true,
    public val activityName: String = "CrowMainActivity",
    public val processClass: String? = null,
    public val parameterCount: Int = 0,
    public val imports: List<String> = emptyList(),
)

/** Parsed `@CrowApplication` top-level function metadata. */
public data class CrowApplicationEntry(
    public val sourcePath: String,
    public val line: Int,
    public val packageName: String,
    public val functionName: String,
    public val className: String = "CrowApplication",
    public val accessor: String = "crowApp",
    public val parameterCount: Int = 0,
    public val returnType: String? = null,
    public val imports: List<String> = emptyList(),
)

/**
 * Resolved process-level codegen plan (from Tier 2A `@CrowApp(process = ...)` or Tier 2B
 * `@CrowApplication`).
 */
public data class CrowProcessSpec(
    public val sourcePath: String,
    public val line: Int,
    public val declaringPackage: String,
    public val className: String,
    public val accessor: String,
    public val containerType: String?,
    public val initExpression: String,
    public val imports: List<String>,
)

/** Complete resolved entry-point plan for a module applying `crow.app`. */
public data class CrowAppPlan(
    public val app: CrowAppEntry?,
    public val process: CrowProcessSpec?,
) {
    /** Default package name inferred from the declared entry point(s). */
    public val defaultPackageName: String
        get() = app?.packageName?.takeIf { it.isNotEmpty() } ?: process?.declaringPackage ?: ""
}

/** Manifest `<activity>` entry in [CrowManifestModel]. */
public data class ActivityManifestEntry(
    public val name: String,
    public val label: String = "",
    public val exported: Boolean = true,
    public val launcher: Boolean = true,
    public val windowSoftInputMode: String = "adjustResize",
    public val configChanges: String = DEFAULT_CONFIG_CHANGES,
    public val supportsPictureInPicture: Boolean = false,
    /** Whether this activity handles `android.intent.action.ASSIST` (`android.system.assistant`). */
    public val supportsAssist: Boolean = false,
    /** Links this activity opens, each as a `VIEW` + `BROWSABLE` intent filter. */
    public val deepLinks: List<DeepLink> = emptyList(),
    /**
     * Optional `@xml/...` shortcuts resource emitted as `<meta-data
     * android:name="android.app.shortcuts" android:resource="..." />` on this activity
     * (`SHORTCUTS.md` §3.3).
     */
    public val shortcutsResource: String? = null,
)

/**
 * Composable contributor hook transforming a [CrowManifestModel] before rendering (MEDIA.md §3.5).
 *
 * Feature modules (such as `crow-media`) extend the generated manifest declaratively without raw
 * XML string surgery or forcing users to maintain a handwritten `AndroidManifest.xml`.
 */
public fun interface CrowManifestContributor {
    /** Returns the updated [CrowManifestModel] with this contributor's entries applied. */
    public fun contribute(model: CrowManifestModel): CrowManifestModel
}

/**
 * Declarative media manifest configuration for the `crowMedia { }` DSL (MEDIA.md §3.5).
 *
 * @param backgroundAudio Emits `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, and the
 *   `crow.media.CrowMediaSessionService` declaration with the Media3 `MediaSessionService`
 *   intent-filter.
 * @param pictureInPicture Enables `android:supportsPictureInPicture="true"` on generated
 *   activities.
 */
public data class CrowMediaManifestConfig(
    public val backgroundAudio: Boolean = false,
    public val pictureInPicture: Boolean = false,
)

/** Built-in [CrowManifestContributor] applying [CrowMediaManifestConfig] (MEDIA.md §3.5). */
public class CrowMediaManifestContributor(public val config: CrowMediaManifestConfig) :
    CrowManifestContributor {
    public override fun contribute(model: CrowManifestModel): CrowManifestModel {
        if (!config.backgroundAudio && !config.pictureInPicture) return model
        val updatedPermissions =
            if (config.backgroundAudio) {
                (model.permissions +
                        listOf(
                            "android.permission.FOREGROUND_SERVICE",
                            "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK",
                        ))
                    .distinct()
            } else {
                model.permissions
            }
        val updatedServices =
            if (config.backgroundAudio) {
                val mediaService =
                    """
                    <service
                                android:name="crow.media.CrowMediaSessionService"
                                android:exported="true"
                                android:foregroundServiceType="mediaPlayback">
                                <intent-filter>
                                    <action android:name="androidx.media3.session.MediaSessionService" />
                                </intent-filter>
                            </service>
                    """
                        .trimIndent()
                if (model.services.any { "crow.media.CrowMediaSessionService" in it }) {
                    model.services
                } else {
                    model.services + mediaService
                }
            } else {
                model.services
            }
        val updatedActivities =
            if (config.pictureInPicture) {
                model.activities.map { it.copy(supportsPictureInPicture = true) }
            } else {
                model.activities
            }
        return model.copy(
            activities = updatedActivities,
            services = updatedServices,
            permissions = updatedPermissions,
        )
    }
}

/**
 * Declarative system manifest configuration for `android.system` / `crowSystem { }` (`SYSTEM.md`).
 *
 * @param exactAlarms Emits `android.permission.SCHEDULE_EXACT_ALARM`.
 * @param foregroundTypes Foreground service types declared on `crow.system.CrowForegroundService`
 *   (limited to `dataSync`, `specialUse`, and `mediaProcessing`).
 * @param specialUseReason Play-review subtype description emitted via
 *   `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE`; required when `specialUse` is listed and
 *   forbidden otherwise.
 * @param notificationListener Emits `crow.system.CrowNotificationListenerService` with
 *   `android.permission.BIND_NOTIFICATION_LISTENER_SERVICE` and the `NotificationListenerService`
 *   intent filter (`android:exported="true"`).
 * @param assistant Emits `crow.system.CrowVoiceInteractionService` (with
 *   `android.permission.BIND_VOICE_INTERACTION` and `@xml/crow_voice_interaction` meta-data),
 *   `crow.system.CrowVoiceInteractionSessionService`, `crow.system.CrowRecognitionService`, and an
 *   `android.intent.action.ASSIST` filter on generated launcher activities (`RAVEN-R8.md` §4.1,
 *   Decision 7).
 */
public data class CrowSystemManifestConfig(
    public val exactAlarms: Boolean = false,
    public val foregroundTypes: List<String> = emptyList(),
    public val specialUseReason: String? = null,
    public val notificationListener: Boolean = false,
    public val assistant: Boolean = false,
) {
    /** `true` when any `android.system` capability is enabled and requires a `CrowApplication`. */
    public val isEnabled: Boolean
        get() = exactAlarms || notificationListener || assistant || foregroundTypes.isNotEmpty()

    /**
     * `true` when any system field is populated (including an invalid standalone
     * `specialUseReason`).
     */
    public val hasAnyConfig: Boolean
        get() =
            exactAlarms ||
                notificationListener ||
                assistant ||
                foregroundTypes.isNotEmpty() ||
                specialUseReason != null
}

/**
 * Built-in [CrowManifestContributor] applying [CrowSystemManifestConfig] (`SYSTEM.md` Principle 3 &
 * §4).
 *
 * Emits `SCHEDULE_EXACT_ALARM`, `FOREGROUND_SERVICE` + per-type `FOREGROUND_SERVICE_*` permissions,
 * the `crow.system.CrowForegroundService` `<service>` declaration (`android:exported="false"`), the
 * `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE` `<property>` when `specialUse` is listed, and the
 * `crow.system.CrowNotificationListenerService` `<service>` declaration when `notificationListener`
 * is enabled.
 */
public class CrowSystemManifestContributor(public val config: CrowSystemManifestConfig) :
    CrowManifestContributor {
    public override fun contribute(model: CrowManifestModel): CrowManifestModel {
        if (!config.hasAnyConfig) return model
        validate(config)

        val addedPermissions = buildList {
            if (config.exactAlarms) {
                add("android.permission.SCHEDULE_EXACT_ALARM")
            }
            if (config.foregroundTypes.isNotEmpty()) {
                add("android.permission.FOREGROUND_SERVICE")
                for (type in config.foregroundTypes) {
                    add(permissionForForegroundType(type))
                }
            }
        }
        val updatedPermissions = (model.permissions + addedPermissions).distinct()

        val updatedServices = buildList {
            addAll(model.services)
            if (
                config.foregroundTypes.isNotEmpty() &&
                    none { FOREGROUND_SERVICE_CLASS in it }
            ) {
                val typeAttr = config.foregroundTypes.joinToString("|")
                val systemService =
                    if ("specialUse" in config.foregroundTypes) {
                        val reason = escapeXml(config.specialUseReason.orEmpty())
                        """
                <service
                            android:name="$FOREGROUND_SERVICE_CLASS"
                            android:exported="false"
                            android:foregroundServiceType="$typeAttr">
                            <property
                                android:name="$SPECIAL_USE_PROPERTY_NAME"
                                android:value="$reason" />
                        </service>
                """
                            .trimIndent()
                    } else {
                        """
                <service
                            android:name="$FOREGROUND_SERVICE_CLASS"
                            android:exported="false"
                            android:foregroundServiceType="$typeAttr" />
                """
                            .trimIndent()
                    }
                add(systemService)
            }
            if (
                config.notificationListener &&
                    none { NOTIFICATION_LISTENER_SERVICE_CLASS in it }
            ) {
                add(
                    """
                    <service
                        android:name="$NOTIFICATION_LISTENER_SERVICE_CLASS"
                        android:exported="true"
                        android:permission="$BIND_NOTIFICATION_LISTENER_PERMISSION">
                        <intent-filter>
                            <action android:name="$NOTIFICATION_LISTENER_ACTION" />
                        </intent-filter>
                    </service>
                    """
                        .trimIndent()
                )
            }
            if (config.assistant && none { VOICE_INTERACTION_SERVICE_CLASS in it }) {
                add(
                    """
                    <service
                        android:name="$VOICE_INTERACTION_SERVICE_CLASS"
                        android:exported="true"
                        android:permission="$BIND_VOICE_INTERACTION_PERMISSION">
                        <meta-data
                            android:name="$VOICE_INTERACTION_META_DATA_NAME"
                            android:resource="$VOICE_INTERACTION_RESOURCE" />
                        <intent-filter>
                            <action android:name="$VOICE_INTERACTION_ACTION" />
                        </intent-filter>
                    </service>
                    """
                        .trimIndent()
                )
            }
            if (config.assistant && none { VOICE_INTERACTION_SESSION_SERVICE_CLASS in it }) {
                add(
                    """
                    <service
                        android:name="$VOICE_INTERACTION_SESSION_SERVICE_CLASS"
                        android:exported="false"
                        android:permission="$BIND_VOICE_INTERACTION_PERMISSION" />
                    """
                        .trimIndent()
                )
            }
            if (config.assistant && none { RECOGNITION_SERVICE_CLASS in it }) {
                add(
                    """
                    <service
                        android:name="$RECOGNITION_SERVICE_CLASS"
                        android:exported="true">
                        <intent-filter>
                            <action android:name="$RECOGNITION_SERVICE_ACTION" />
                        </intent-filter>
                    </service>
                    """
                        .trimIndent()
                )
            }
        }

        val updatedActivities =
            if (config.assistant) {
                model.activities.map { if (it.launcher) it.copy(supportsAssist = true) else it }
            } else {
                model.activities
            }

        return model.copy(
            activities = updatedActivities,
            services = updatedServices,
            permissions = updatedPermissions,
        )
    }

    public companion object {
        /** Allowed foreground service types in `crow-system` v1 (`SYSTEM.md` §4). */
        public val ALLOWED_FOREGROUND_TYPES: List<String> =
            listOf(
                "dataSync",
                "specialUse",
                "mediaProcessing",
            )

        /** Fully qualified Android `Service` class hosted by `crow-system` (`SYSTEM.md` §4). */
        public const val FOREGROUND_SERVICE_CLASS: String = "crow.system.CrowForegroundService"

        /**
         * Fully qualified Android `NotificationListenerService` class hosted by `crow-system`
         * (`RAVEN-R8.md` §3.1).
         */
        public const val NOTIFICATION_LISTENER_SERVICE_CLASS: String =
            "crow.system.CrowNotificationListenerService"

        /** Android permission guarding a `NotificationListenerService` `<service>` entry. */
        public const val BIND_NOTIFICATION_LISTENER_PERMISSION: String =
            "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"

        /** Intent-filter action Android binds `NotificationListenerService` implementations with. */
        public const val NOTIFICATION_LISTENER_ACTION: String =
            "android.service.notification.NotificationListenerService"

        /**
         * Fully qualified Android `VoiceInteractionService` class hosted by `crow-system`
         * (`RAVEN-R8.md` §4.1).
         */
        public const val VOICE_INTERACTION_SERVICE_CLASS: String =
            "crow.system.CrowVoiceInteractionService"

        /**
         * Fully qualified Android `VoiceInteractionSessionService` class hosted by `crow-system`
         * (`RAVEN-R8.md` §4.1).
         */
        public const val VOICE_INTERACTION_SESSION_SERVICE_CLASS: String =
            "crow.system.CrowVoiceInteractionSessionService"

        /**
         * Fully qualified stub `RecognitionService` class hosted by `crow-system` (`RAVEN-R8.md`
         * Decision 7). Required by AOSP's `VoiceInteractionServiceInfo`.
         */
        public const val RECOGNITION_SERVICE_CLASS: String = "crow.system.CrowRecognitionService"

        /** Android permission guarding `VoiceInteractionService` and its session service. */
        public const val BIND_VOICE_INTERACTION_PERMISSION: String =
            "android.permission.BIND_VOICE_INTERACTION"

        /** Intent-filter action Android binds `VoiceInteractionService` implementations with. */
        public const val VOICE_INTERACTION_ACTION: String =
            "android.service.voice.VoiceInteractionService"

        /** Manifest `<meta-data>` key pointing to [CrowAssistantResources.RESOURCE_REF]. */
        public const val VOICE_INTERACTION_META_DATA_NAME: String = "android.voice_interaction"

        /** Resource reference for the generated `<voice-interaction-service>` XML metadata. */
        public const val VOICE_INTERACTION_RESOURCE: String = CrowAssistantResources.RESOURCE_REF

        /** Intent-filter action Android binds `RecognitionService` implementations with. */
        public const val RECOGNITION_SERVICE_ACTION: String = "android.speech.RecognitionService"

        /**
         * Android manifest `<property>` name for Play-review `specialUse` foreground service
         * subtypes.
         */
        public const val SPECIAL_USE_PROPERTY_NAME: String =
            "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"

        /** Validation message when an unsupported foreground service type is listed. */
        public const val INVALID_TYPE_MESSAGE: String =
            "Must be one of: dataSync, specialUse, mediaProcessing"

        /** Validation message when a foreground service type appears more than once. */
        public const val DUPLICATE_TYPE_MESSAGE: String = "Duplicate foreground service type"

        /**
         * Validation message when `specialUse` is listed without a non-blank `specialUseReason`.
         */
        public const val SPECIAL_USE_REASON_REQUIRED: String =
            "specialUseReason is required when 'specialUse' is listed"

        /** Validation message when `specialUseReason` is provided without listing `specialUse`. */
        public const val SPECIAL_USE_REASON_FORBIDDEN: String =
            "specialUseReason is only allowed when 'specialUse' is listed"

        /**
         * Maps an allowed foreground service [type] to its Android `FOREGROUND_SERVICE_*`
         * permission.
         */
        public fun permissionForForegroundType(type: String): String =
            when (type) {
                "dataSync" -> "android.permission.FOREGROUND_SERVICE_DATA_SYNC"
                "specialUse" -> "android.permission.FOREGROUND_SERVICE_SPECIAL_USE"
                "mediaProcessing" -> "android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING"
                else ->
                    throw IllegalArgumentException(
                        "Unsupported foreground service type '$type' ($INVALID_TYPE_MESSAGE)"
                    )
            }

        /**
         * Validates [config] against `SYSTEM.md` §4 rules, throwing [CrowAppException] if any
         * foreground type is unsupported/duplicated or `specialUseReason` violates the `specialUse`
         * requirement.
         */
        public fun validate(config: CrowSystemManifestConfig) {
            val errors = ArrayList<String>()
            val seen = HashSet<String>()
            for ((idx, type) in config.foregroundTypes.withIndex()) {
                when {
                    type !in ALLOWED_FOREGROUND_TYPES ->
                        errors +=
                            "android.system.foreground.types[$idx]: $INVALID_TYPE_MESSAGE (got '$type')"
                    !seen.add(type) ->
                        errors +=
                            "android.system.foreground.types[$idx]: $DUPLICATE_TYPE_MESSAGE ('$type')"
                }
            }
            val hasSpecialUse = "specialUse" in config.foregroundTypes
            if (hasSpecialUse && config.specialUseReason.isNullOrBlank()) {
                errors += "android.system.foreground.specialUseReason: $SPECIAL_USE_REASON_REQUIRED"
            }
            if (!hasSpecialUse && config.specialUseReason != null) {
                errors +=
                    "android.system.foreground.specialUseReason: $SPECIAL_USE_REASON_FORBIDDEN"
            }
            if (errors.isNotEmpty()) throw CrowAppException(errors)
        }
    }
}

/**
 * Modular Android manifest model rendered by `crow.app` (APP-PROCESS.md §6.1).
 *
 * Structured so future Crow Android component plugins (`@CrowService`, `@CrowWorker`,
 * `@CrowWidget`, `@CrowReceiver`, `@CrowShareTarget`) compose into the same manifest overlay
 * without raw XML string concatenation.
 */
public data class CrowManifestModel(
    public val applicationName: String? = null,
    public val applicationLabel: String? = null,
    public val applicationTheme: String? = null,
    public val applicationIcon: String? = null,
    public val applicationRoundIcon: String? = null,
    public val supportsRtl: Boolean? = null,
    public val allowBackup: Boolean? = null,
    /** `android:dataExtractionRules` (Android 12+), set when the app has backup rules. */
    public val dataExtractionRules: String? = null,
    /** `android:fullBackupContent` (Android 11 and below), set when the app has backup rules. */
    public val fullBackupContent: String? = null,
    public val enableOnBackInvokedCallback: Boolean? = true,
    public val activities: List<ActivityManifestEntry> = emptyList(),
    /** Additional raw `<activity>` XML blocks contributed by capabilities (e.g. `CrowShareActivity`). */
    public val extraActivities: List<String> = emptyList(),
    public val services: List<String> = emptyList(),
    public val receivers: List<String> = emptyList(),
    public val permissions: List<String> = emptyList(),
    public val queries: List<String> = emptyList(),
)

/**
 * Optional manifest `<application>` defaults/overrides from the `crowApp { }` DSL or manifest
 * config.
 */
public data class CrowManifestOptions(
    public val label: String? = null,
    public val theme: String = CrowThemeResources.THEME,
    public val icon: String? = null,
    public val roundIcon: String? = null,
    public val supportsRtl: Boolean = true,
    public val allowBackup: Boolean = false,
    /** Whether the app has backup rules, so the manifest points at [CrowBackupResources]' files. */
    public val backupRules: Boolean = false,
    public val permissions: List<String> = emptyList(),
    public val media: CrowMediaManifestConfig = CrowMediaManifestConfig(),
    public val system: CrowSystemManifestConfig = CrowSystemManifestConfig(),
    public val contributors: List<CrowManifestContributor> = emptyList(),
    /** `android.deepLinks` entries the launch activity opens ([CrowDeepLinks]). */
    public val deepLinks: List<String> = emptyList(),
    /**
     * Whether `android.shortcuts` is non-empty, so the generated launcher activity registers
     * `<meta-data android:name="android.app.shortcuts" android:resource="@xml/crow_shortcuts" />`
     * ([CrowShortcutsResources]).
     */
    public val hasShortcuts: Boolean = false,
    /**
     * `android.shares` incoming share receiving configuration (`SHARE-TARGETS.md` §10 decision 2).
     * Emits `crow.system.CrowShareActivity` and attaches `@xml/crow_shortcuts` when `directShare`
     * is non-empty.
     */
    public val shares: AndroidSharesConfig? = null,
    /** `android.queryLauncherApps`: adds [LAUNCHER_APPS_QUERY] so the app can list launcher apps. */
    public val queryLauncherApps: Boolean = false,
)

/**
 * The `<queries>` child `android.queryLauncherApps` adds: apps with a `MAIN`/`LAUNCHER` activity
 * become visible on Android 11+, the narrow alternative to `QUERY_ALL_PACKAGES`.
 */
public const val LAUNCHER_APPS_QUERY: String =
    "<intent><action android:name=\"android.intent.action.MAIN\" />" +
        "<category android:name=\"android.intent.category.LAUNCHER\" /></intent>"

/** Thrown when `@CrowApp` / `@CrowApplication` scanning or manifest validation fails. */
public class CrowAppException(public val errors: List<String>) :
    RuntimeException(errors.joinToString("\n"))

private const val DEFAULT_CONFIG_CHANGES: String =
    "orientation|screenSize|screenLayout|smallestScreenSize|density|uiMode|keyboard|keyboardHidden|navigation|fontScale|layoutDirection|locale"

private val VALID_IDENTIFIER = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
private val PACKAGE_REGEX = Regex("""(?m)^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)""")
private val IMPORT_REGEX =
    Regex("""(?m)^\s*import\s+([A-Za-z_][A-Za-z0-9_.*]*(?:\s+as\s+[A-Za-z_][A-Za-z0-9_]*)?)""")

/**
 * Scans [sources] for `@CrowApp` and/or `@CrowApplication` declarations and validates all static
 * rules from `APP-HOST.md §6` and `APP-PROCESS.md §6`. Throws [CrowAppException] when no entry
 * point is present or when static validation fails.
 *
 * @param applicationNameOverride Optional `crowApp { applicationName }` override.
 * @param accessorOverride Optional `crowApp { accessor }` override (`""` omits
 *   `Context.<accessor>`).
 */
public fun findCrowAppPlan(
    sources: List<AppSource>,
    applicationNameOverride: String? = null,
    accessorOverride: String? = null,
): CrowAppPlan =
    findCrowAppPlanOrNull(
        sources = sources,
        applicationNameOverride = applicationNameOverride,
        accessorOverride = accessorOverride,
    )
        ?: throw CrowAppException(
            listOf(
                "No @CrowApp or @CrowApplication function found. Annotate a top-level @Ui fun App() with @CrowApp (or a process startup function with @CrowApplication)."
            )
        )

/**
 * Scans [sources] for `@CrowApp` and/or `@CrowApplication` declarations and validates all static
 * rules from `APP-HOST.md §6` and `APP-PROCESS.md §6`, returning `null` when neither annotation is
 * present (for example, apps with a handwritten `CrowActivity` and `AndroidManifest.xml`).
 *
 * Static validation errors still throw [CrowAppException].
 */
public fun findCrowAppPlanOrNull(
    sources: List<AppSource>,
    applicationNameOverride: String? = null,
    accessorOverride: String? = null,
): CrowAppPlan? {
    val apps = ArrayList<CrowAppEntry>()
    val applications = ArrayList<CrowApplicationEntry>()
    val errors = ArrayList<String>()
    val strippedSources = sources.sortedBy { it.path }.map { it to stripComments(it.text) }

    for ((src, stripped) in strippedSources) {
        val pkg = PACKAGE_REGEX.find(stripped)?.groupValues?.get(1) ?: ""
        val imports = IMPORT_REGEX.findAll(stripped).map { it.groupValues[1].trim() }.toList()

        // Scan @CrowApp declarations.
        for (m in Regex("""@(?:crow\.runtime\.)?CrowApp\b""").findAll(stripped)) {
            val line = lineOf(stripped, m.range.first)
            val afterAnno = m.range.last + 1
            val (argsText, afterArgs) = parseOptionalParenBlock(stripped, afterAnno)
            val fn = parseFunctionAfterAnnotation(stripped, afterArgs)
            if (fn == null) {
                errors += "${src.path}:$line: @CrowApp must annotate a top-level @Ui function"
                continue
            }
            val paramList = splitParams(fn.paramsRaw)
            if (paramList.size > 1) {
                errors +=
                    "${src.path}:$line: @CrowApp function '${fn.name}' may take at most 1 parameter (found ${paramList.size}: ${fn.paramsRaw.trim()})"
                continue
            }
            val parsed = parseCrowAppArgs(argsText, src.path, line, errors)
            apps +=
                CrowAppEntry(
                    sourcePath = src.path,
                    line = line,
                    packageName = pkg,
                    functionName = fn.name,
                    label = parsed.label,
                    edgeToEdge = parsed.edgeToEdge,
                    activityName = parsed.activityName,
                    processClass = parsed.processClass,
                    parameterCount = paramList.size,
                    imports = imports,
                )
        }

        // Scan @CrowApplication declarations.
        for (m in Regex("""@(?:crow\.runtime\.)?CrowApplication\b""").findAll(stripped)) {
            val line = lineOf(stripped, m.range.first)
            val afterAnno = m.range.last + 1
            val (argsText, afterArgs) = parseOptionalParenBlock(stripped, afterAnno)
            val fn = parseFunctionAfterAnnotation(stripped, afterArgs)
            if (fn == null) {
                errors +=
                    "${src.path}:$line: @CrowApplication must annotate a top-level non-@Ui function"
                continue
            }
            val precedingAnnotations = extractPrecedingAnnotationBlock(stripped, m.range.first)
            val combinedAnnotations = "$precedingAnnotations\n${fn.betweenAnnotations}"
            if (Regex("""@(?:crow\.runtime\.)?Ui\b""").containsMatchIn(combinedAnnotations)) {
                errors +=
                    "${src.path}:$line: @CrowApplication function '${fn.name}' must not be annotated with @Ui"
                continue
            }
            val paramList = splitParams(fn.paramsRaw)
            if (paramList.size > 1) {
                errors +=
                    "${src.path}:$line: @CrowApplication function '${fn.name}' may take 0 or 1 parameter (ProcessHost), found ${paramList.size}"
                continue
            }
            if (fn.isExpressionBody && fn.returnType == null) {
                errors +=
                    "${src.path}:$line: @CrowApplication expression-body function '${fn.name}' must declare an explicit return type (for example ': MyProcess')"
                continue
            }
            val normalizedReturn =
                fn.returnType?.trim()?.takeUnless { it == "Unit" || it == "kotlin.Unit" }
            val parsed = parseCrowApplicationArgs(argsText, src.path, line, errors)
            applications +=
                CrowApplicationEntry(
                    sourcePath = src.path,
                    line = line,
                    packageName = pkg,
                    functionName = fn.name,
                    className = parsed.className,
                    accessor = parsed.accessor,
                    parameterCount = paramList.size,
                    returnType = normalizedReturn,
                    imports = imports,
                )
        }
    }

    if (errors.isNotEmpty()) throw CrowAppException(errors)

    if (apps.isEmpty() && applications.isEmpty()) {
        return null
    }
    if (apps.size > 1) {
        val locs = apps.joinToString("\n") { "  ${it.sourcePath}:${it.line} (${it.functionName})" }
        throw CrowAppException(
            listOf(
                "Expected a single @CrowApp entry point per app module, but found ${apps.size}:\n$locs"
            )
        )
    }
    if (applications.size > 1) {
        val locs =
            applications.joinToString("\n") { "  ${it.sourcePath}:${it.line} (${it.functionName})" }
        throw CrowAppException(
            listOf(
                "Expected a single @CrowApplication entry point per app module, but found ${applications.size}:\n$locs"
            )
        )
    }

    val app = apps.singleOrNull()
    val application = applications.singleOrNull()

    if (app != null && app.processClass != null && application != null) {
        throw CrowAppException(
            listOf(
                "Cannot combine @CrowApp(process = ${app.processClass}::class) (${app.sourcePath}:${app.line}) " +
                    "with @CrowApplication (${application.sourcePath}:${application.line}). Use one or the other as the single source of truth."
            )
        )
    }

    if (app != null && !VALID_IDENTIFIER.matches(app.activityName)) {
        throw CrowAppException(
            listOf("${app.sourcePath}:${app.line}: invalid activityName '${app.activityName}'")
        )
    }

    val process: CrowProcessSpec? =
        when {
            application != null -> {
                val resolvedClassName =
                    applicationNameOverride?.takeIf { it.isNotBlank() } ?: application.className
                val resolvedAccessor = accessorOverride ?: application.accessor
                validateProcessNames(
                    resolvedClassName,
                    resolvedAccessor,
                    application.sourcePath,
                    application.line,
                )
                val arg = if (application.parameterCount == 1) "processHost" else ""
                val call = "${application.functionName}($arg)"
                CrowProcessSpec(
                    sourcePath = application.sourcePath,
                    line = application.line,
                    declaringPackage = application.packageName,
                    className = resolvedClassName,
                    accessor = resolvedAccessor,
                    containerType = application.returnType,
                    initExpression = call,
                    imports = application.imports,
                )
            }
            app != null && app.processClass != null -> {
                val resolvedClassName =
                    applicationNameOverride?.takeIf { it.isNotBlank() } ?: "CrowApplication"
                val resolvedAccessor = accessorOverride ?: "crowApp"
                validateProcessNames(resolvedClassName, resolvedAccessor, app.sourcePath, app.line)
                val initExpr =
                    resolveProcessConstructorCall(
                        processClass = app.processClass,
                        declaringPackage = app.packageName,
                        declaringImports = app.imports,
                        strippedSources = strippedSources,
                        sourcePath = app.sourcePath,
                        line = app.line,
                    )
                CrowProcessSpec(
                    sourcePath = app.sourcePath,
                    line = app.line,
                    declaringPackage = app.packageName,
                    className = resolvedClassName,
                    accessor = resolvedAccessor,
                    containerType = app.processClass,
                    initExpression = initExpr,
                    imports = app.imports,
                )
            }
            else -> null
        }

    if (
        app != null && app.parameterCount == 1 && (process == null || process.containerType == null)
    ) {
        throw CrowAppException(
            listOf(
                "${app.sourcePath}:${app.line}: @CrowApp function '${app.functionName}' declares a parameter, " +
                    "but no typed process container is configured. Add @CrowApp(process = MyStore::class) or return a non-Unit type from @CrowApplication."
            )
        )
    }

    if (app != null && process != null && app.activityName == process.className) {
        throw CrowAppException(
            listOf(
                "Generated Activity '${app.activityName}' collides with generated Application '${process.className}'. " +
                    "Choose distinct names via activityName or applicationName."
            )
        )
    }

    return CrowAppPlan(app = app, process = process)
}

/**
 * Convenience wrapper scanning [sources] for a single `@CrowApp` entry (Tier 1 compatibility).
 * Throws [CrowAppException] if no `@CrowApp` entry exists or validation fails.
 */
public fun findCrowAppEntry(sources: List<AppSource>): CrowAppEntry {
    val plan = findCrowAppPlan(sources)
    return plan.app
        ?: throw CrowAppException(
            listOf("No @CrowApp function found. Annotate a top-level @Ui fun App() with @CrowApp.")
        )
}

/**
 * Auto-detects conventional Android launcher icons inside [resDir] (`src/main/res`) so
 * zero-manifest Crow apps get `android:icon` and `android:roundIcon` automatically without
 * boilerplate.
 *
 * Prefers `mipmap*` over `drawable*` when both exist (matching standard Android adaptive icon
 * packaging). Returns `(iconRef, roundIconRef)` where each entry is e.g. `"@mipmap/ic_launcher"` or
 * `null` if not found.
 */
public fun detectLauncherIcons(resDir: File?): Pair<String?, String?> {
    if (resDir == null || !resDir.isDirectory) return null to null
    val dirs = resDir.listFiles()?.filter { it.isDirectory } ?: return null to null

    fun findRes(baseName: String): String? {
        val exts = setOf("xml", "png", "webp")
        val hasMipmap = dirs.any { d ->
            (d.name == "mipmap" || d.name.startsWith("mipmap-")) &&
                d.listFiles().orEmpty().any { f ->
                    f.isFile &&
                        f.nameWithoutExtension == baseName &&
                        f.extension.lowercase() in exts
                }
        }
        if (hasMipmap) return "@mipmap/$baseName"
        val hasDrawable = dirs.any { d ->
            (d.name == "drawable" || d.name.startsWith("drawable-")) &&
                d.listFiles().orEmpty().any { f ->
                    f.isFile &&
                        f.nameWithoutExtension == baseName &&
                        f.extension.lowercase() in exts
                }
        }
        return if (hasDrawable) "@drawable/$baseName" else null
    }

    return findRes("ic_launcher") to findRes("ic_launcher_round")
}

/**
 * Extracts a non-blank `<application android:name="...">` value from [sourceManifestXml], or `null`
 * if absent or blank.
 */
public fun parseSourceManifestApplicationName(sourceManifestXml: String?): String? {
    if (sourceManifestXml.isNullOrBlank()) return null
    val withoutComments = sourceManifestXml.replace(Regex("""(?s)<!--.*?-->"""), "")
    val appTag = Regex("""(?s)<application\b([^>]*)>""").find(withoutComments) ?: return null
    val attrs = appTag.groupValues[1]
    val nameMatch = Regex("""\bandroid:name\s*=\s*"([^"]*)"""").find(attrs) ?: return null
    return nameMatch.groupValues[1].trim().takeIf { it.isNotEmpty() }
}

/**
 * Checks [sourceManifestXml] (from `src/main/AndroidManifest.xml`) for an existing `<application
 * android:name="...">` declaration when `crow.app` is generating a `CrowApplication`. Fails fast
 * with [CrowAppException] naming the conflicting attribute value.
 */
public fun checkManifestApplicationNameConflict(
    sourceManifestXml: String?,
    generatedApplicationName: String,
) {
    val existing = parseSourceManifestApplicationName(sourceManifestXml) ?: return
    throw CrowAppException(
        listOf(
            "src/main/AndroidManifest.xml already declares <application android:name=\"$existing\">, " +
                "which conflicts with generated $generatedApplicationName. Remove android:name from " +
                "src/main/AndroidManifest.xml to let crow.app manage the Application class, or remove " +
                "@CrowApplication / @CrowApp(process = ...) to keep your manual Application."
        )
    )
}

/**
 * Enforces `SYSTEM.md` Principle 4: enabling `android.system` requires a generated
 * (`@CrowApplication` or `@CrowApp(process = ...)`) or manually declared (`<application
 * android:name="...">` extending `CrowApplication`) Application class so background wake-ups
 * initialize the process entry before delivering alarms or foreground work.
 *
 * Throws [CrowAppException] with actionable instructions when neither is configured.
 */
public fun checkSystemRequiresCrowApplication(
    system: CrowSystemManifestConfig,
    plan: CrowAppPlan?,
    sourceManifestXml: String?,
    shares: AndroidSharesConfig? = null,
) {
    val needsApp = system.isEnabled || shares != null
    if (!needsApp) return
    val hasGenerated = plan?.process != null
    val hasConfigured = parseSourceManifestApplicationName(sourceManifestXml) != null
    if (!hasGenerated && !hasConfigured) {
        val reason =
            when {
                system.isEnabled && shares != null ->
                    "android.system and android.shares require a CrowApplication so background wake-ups and incoming share handoffs run your process host."
                shares != null ->
                    "android.shares requires a CrowApplication so CrowShareActivity can stage incoming shares on ProcessHost.shares."
                else ->
                    "android.system requires a CrowApplication so background wake-ups run your process entry before delivering alarms or foreground work."
            }
        throw CrowAppException(
            listOf(
                "$reason Add @CrowApplication on a top-level startup function, pass " +
                    "@CrowApp(process = MyProcess::class), or declare a CrowApplication subclass " +
                    "via <application android:name=\"...\"> in src/main/AndroidManifest.xml."
            )
        )
    }
}

/**
 * Fails the build when a `crow.jsonc` flag declares a service or receiver whose class lives in a
 * library the app doesn't ship. Android accepts the manifest entry and only fails when it binds
 * the component (a `ClassNotFoundException` the first time it starts an alarm, a foreground
 * service, a notification listener or the assistant), so without this check the mistake ships.
 *
 * [presentLibraries] holds the artifact names on the app's resolved runtime classpath, direct or
 * transitive (`crow-system`, `crow-media`; a `group:` prefix is ignored). Both build paths call
 * this with their own resolved graph.
 */
public fun checkCapabilityLibraries(
    system: CrowSystemManifestConfig,
    media: CrowMediaManifestConfig,
    presentLibraries: Set<String>,
    shares: AndroidSharesConfig? = null,
) {
    val names = presentLibraries.mapTo(HashSet()) { it.substringAfterLast(':') }
    val errors = buildList {
        if (system.isEnabled && CROW_SYSTEM_ARTIFACT !in names) {
            add(
                "android.system declares crow-system's services and receivers, but crow-system isn't " +
                    "a dependency. Add \"$CROW_SYSTEM_ARTIFACT\": \"bom\" to dependencies in crow.jsonc."
            )
        }
        if (shares != null && CROW_SYSTEM_ARTIFACT !in names) {
            add(
                "android.shares declares crow-system's CrowShareActivity, but crow-system isn't " +
                    "a dependency. Add \"$CROW_SYSTEM_ARTIFACT\": \"bom\" to dependencies in crow.jsonc."
            )
        }
        if (media.backgroundAudio && CROW_MEDIA_ARTIFACT !in names) {
            add(
                "android.media.backgroundAudio declares crow-media's playback service, but crow-media " +
                    "isn't a dependency. Add \"$CROW_MEDIA_ARTIFACT\": \"bom\" to dependencies in crow.jsonc."
            )
        }
    }
    if (errors.isNotEmpty()) throw CrowAppException(errors)
}

private const val CROW_SYSTEM_ARTIFACT: String = "crow-system"
private const val CROW_MEDIA_ARTIFACT: String = "crow-media"

/**
 * Extracts all `android:<attr>` names declared on `<application ...>` in [sourceManifestXml] so
 * generated defaults never collide with attributes a user explicitly declared in
 * `src/main/AndroidManifest.xml`.
 */
public fun parseSourceManifestApplicationAttributes(sourceManifestXml: String?): Set<String> {
    if (sourceManifestXml.isNullOrBlank()) return emptySet()
    val withoutComments = sourceManifestXml.replace(Regex("""(?s)<!--.*?-->"""), "")
    val appTag = Regex("""(?s)<application\b([^>]*)>""").find(withoutComments) ?: return emptySet()
    val attrs = appTag.groupValues[1]
    return Regex("""\b(android:[A-Za-z0-9_]+)\s*=""")
        .findAll(attrs)
        .map { it.groupValues[1] }
        .toSet()
}

/**
 * Builds a [CrowManifestModel] for [plan] in [targetPackage], skipping defaults already set in
 * [existingAppAttrs].
 */
public fun buildCrowManifestModel(
    plan: CrowAppPlan,
    targetPackage: String,
    options: CrowManifestOptions = CrowManifestOptions(),
    existingAppAttrs: Set<String> = emptySet(),
): CrowManifestModel {
    val appName = plan.process?.let { qualifyClassName(targetPackage, it.className) }
    val resolvedLabel =
        options.label?.takeIf { it.isNotEmpty() } ?: plan.app?.label?.takeIf { it.isNotEmpty() }
    if (options.deepLinks.isNotEmpty() && plan.app == null) {
        throw CrowAppException(listOf(CrowDeepLinks.NEEDS_CROW_APP))
    }
    val hasShortcutsXml =
        options.hasShortcuts || (options.shares?.directShare?.isNotEmpty() == true)
    if (options.shares != null && plan.app == null) {
        throw CrowAppException(listOf(CrowSharesManifest.NEEDS_CROW_APP))
    }
    if (hasShortcutsXml && plan.app == null) {
        throw CrowAppException(listOf(CrowShortcutsResources.NEEDS_CROW_APP))
    }
    val deepLinks =
        options.deepLinks.map { raw ->
            CrowDeepLinks.parse(raw)
                ?: throw CrowAppException(listOf("android.deepLinks: ${CrowDeepLinks.ERROR} (got '$raw')"))
        }
    val activities =
        plan.app?.let { entry ->
            listOf(
                ActivityManifestEntry(
                    name = qualifyClassName(targetPackage, entry.activityName),
                    label = entry.label,
                    deepLinks = deepLinks,
                    shortcutsResource =
                        CrowShortcutsResources.RESOURCE_REF.takeIf { hasShortcutsXml },
                )
            )
        } ?: emptyList()
    val baseModel =
        CrowManifestModel(
            applicationName = appName,
            applicationLabel = resolvedLabel?.takeUnless { "android:label" in existingAppAttrs },
            applicationTheme =
                options.theme
                    .takeIf { it.isNotEmpty() }
                    ?.takeUnless { "android:theme" in existingAppAttrs },
            applicationIcon =
                options.icon
                    ?.takeIf { it.isNotEmpty() }
                    ?.takeUnless { "android:icon" in existingAppAttrs },
            applicationRoundIcon =
                options.roundIcon
                    ?.takeIf { it.isNotEmpty() }
                    ?.takeUnless { "android:roundIcon" in existingAppAttrs },
            supportsRtl =
                options.supportsRtl.takeUnless { "android:supportsRtl" in existingAppAttrs },
            allowBackup =
                options.allowBackup.takeUnless { "android:allowBackup" in existingAppAttrs },
            dataExtractionRules =
                CrowBackupResources.DATA_EXTRACTION_RULES.takeIf { options.backupRules }
                    ?.takeUnless { "android:dataExtractionRules" in existingAppAttrs },
            fullBackupContent =
                CrowBackupResources.FULL_BACKUP_CONTENT.takeIf { options.backupRules }
                    ?.takeUnless { "android:fullBackupContent" in existingAppAttrs },
            enableOnBackInvokedCallback =
                true.takeUnless { "android:enableOnBackInvokedCallback" in existingAppAttrs },
            activities = activities,
            permissions = options.permissions.distinct(),
            queries = launcherQueries(options.queryLauncherApps),
        )
    val allContributors = buildList {
        if (options.media.backgroundAudio || options.media.pictureInPicture) {
            add(CrowMediaManifestContributor(options.media))
        }
        if (options.system.hasAnyConfig) {
            add(CrowSystemManifestContributor(options.system))
        }
        options.shares?.let { shares -> add(CrowSharesManifestContributor(shares)) }
        addAll(options.contributors)
    }
    return allContributors.fold(baseModel) { acc, contributor -> contributor.contribute(acc) }
}

/**
 * Builds the overlay merged into a hand-written `src/main/AndroidManifest.xml` when the app has no
 * `@CrowApp`: permissions, media and system entries, and [theme] on `<application>` unless the
 * manifest already sets `android:theme` ([checkSourceManifestTheme] has checked that it matches).
 * Without the theme such apps fell back to the platform default, so `crow.jsonc`
 * `android.background` and `android.splash` did nothing. Shared by both build paths.
 */
public fun buildSourceManifestOverlayModel(
    theme: String,
    permissions: List<String>,
    backgroundAudio: Boolean,
    system: CrowSystemManifestConfig,
    existingAppAttrs: Set<String>,
    deepLinks: List<String> = emptyList(),
    queryLauncherApps: Boolean = false,
    hasShortcuts: Boolean = false,
    shares: AndroidSharesConfig? = null,
): CrowManifestModel {
    // Such apps declare their own activities, so there is no generated one to give the links,
    // shares, or shortcuts to.
    if (deepLinks.isNotEmpty()) throw CrowAppException(listOf(CrowDeepLinks.NEEDS_CROW_APP))
    if (shares != null) throw CrowAppException(listOf(CrowSharesManifest.NEEDS_CROW_APP))
    if (hasShortcuts) throw CrowAppException(listOf(CrowShortcutsResources.NEEDS_CROW_APP))
    val base =
        CrowManifestModel(
            applicationTheme =
                theme
                    .takeIf { it.isNotEmpty() }
                    ?.takeUnless { "android:theme" in existingAppAttrs },
            enableOnBackInvokedCallback = null,
            permissions = permissions,
            queries = launcherQueries(queryLauncherApps),
        )
    val withMedia =
        CrowMediaManifestContributor(
                CrowMediaManifestConfig(backgroundAudio = backgroundAudio, pictureInPicture = false)
            )
            .contribute(base)
    return CrowSystemManifestContributor(system).contribute(withMedia)
}

private fun launcherQueries(enabled: Boolean): List<String> =
    if (enabled) listOf(LAUNCHER_APPS_QUERY) else emptyList()

/** Renders [model] into a deterministic AndroidManifest.xml overlay. */
public fun renderCrowManifest(model: CrowManifestModel): String = buildString {
    appendLine("""<?xml version="1.0" encoding="utf-8"?>""")
    appendLine("""<manifest xmlns:android="http://schemas.android.com/apk/res/android">""")
    for (perm in model.permissions) {
        appendLine("""    <uses-permission android:name="${escapeXml(perm)}" />""")
    }
    if (model.queries.isNotEmpty()) {
        appendLine("""    <queries>""")
        for (q in model.queries) appendLine("        $q")
        appendLine("""    </queries>""")
    }
    val appAttrs = buildString {
        model.applicationName?.let { append(""" android:name="${escapeXml(it)}"""") }
        model.applicationLabel?.let { append(""" android:label="${escapeXml(it)}"""") }
        model.applicationIcon?.let { append(""" android:icon="${escapeXml(it)}"""") }
        model.applicationRoundIcon?.let { append(""" android:roundIcon="${escapeXml(it)}"""") }
        model.allowBackup?.let { append(""" android:allowBackup="$it"""") }
        model.dataExtractionRules?.let {
            append(""" android:dataExtractionRules="${escapeXml(it)}"""")
        }
        model.fullBackupContent?.let { append(""" android:fullBackupContent="${escapeXml(it)}"""") }
        model.supportsRtl?.let { append(""" android:supportsRtl="$it"""") }
        model.applicationTheme?.let { append(""" android:theme="${escapeXml(it)}"""") }
        model.enableOnBackInvokedCallback?.let {
            append(""" android:enableOnBackInvokedCallback="$it"""")
        }
    }
    val hasChildren =
        model.activities.isNotEmpty() ||
            model.extraActivities.isNotEmpty() ||
            model.services.isNotEmpty() ||
            model.receivers.isNotEmpty()
    if (!hasChildren) {
        appendLine("""    <application$appAttrs />""")
    } else {
        appendLine("""    <application$appAttrs>""")
        for (act in model.activities) {
            val labelAttr =
                if (act.label.isNotEmpty())
                    "\n            android:label=\"${escapeXml(act.label)}\""
                else ""
            val pipAttr =
                if (act.supportsPictureInPicture)
                    "\n            android:supportsPictureInPicture=\"true\""
                else ""
            appendLine("""        <activity""")
            appendLine("""            android:name="${escapeXml(act.name)}"""")
            appendLine("""            android:exported="${act.exported}"$labelAttr$pipAttr""")
            appendLine(
                """            android:windowSoftInputMode="${escapeXml(act.windowSoftInputMode)}""""
            )
            appendLine("""            android:configChanges="${escapeXml(act.configChanges)}">""")
            if (act.launcher) {
                appendLine("""            <intent-filter>""")
                appendLine(
                    """                <action android:name="android.intent.action.MAIN" />"""
                )
                appendLine(
                    """                <category android:name="android.intent.category.LAUNCHER" />"""
                )
                appendLine("""            </intent-filter>""")
            }
            if (act.supportsAssist) {
                appendLine("""            <intent-filter>""")
                appendLine(
                    """                <action android:name="android.intent.action.ASSIST" />"""
                )
                appendLine(
                    """                <category android:name="android.intent.category.DEFAULT" />"""
                )
                appendLine("""            </intent-filter>""")
            }
            for (link in act.deepLinks) {
                val verify = if (link.autoVerify) """ android:autoVerify="true"""" else ""
                val path =
                    link.pathPrefix?.let { """ android:pathPrefix="${escapeXml(it)}"""" } ?: ""
                appendLine("""            <intent-filter$verify>""")
                appendLine("""                <action android:name="android.intent.action.VIEW" />""")
                appendLine(
                    """                <category android:name="android.intent.category.DEFAULT" />"""
                )
                appendLine(
                    """                <category android:name="android.intent.category.BROWSABLE" />"""
                )
                appendLine(
                    """                <data android:scheme="${escapeXml(link.scheme)}" android:host="${escapeXml(link.host)}"$path />"""
                )
                appendLine("""            </intent-filter>""")
            }
            act.shortcutsResource?.let { resRef ->
                appendLine("""            <meta-data""")
                appendLine("""                android:name="${CrowShortcutsResources.META_DATA_NAME}"""")
                appendLine("""                android:resource="${escapeXml(resRef)}" />""")
            }
            appendLine("""        </activity>""")
        }
        for (extraAct in model.extraActivities) {
            for (line in extraAct.lines()) appendLine("        $line")
        }
        for (svc in model.services) {
            for (line in svc.lines()) appendLine("        $line")
        }
        for (rcv in model.receivers) {
            for (line in rcv.lines()) appendLine("        $line")
        }
        appendLine("""    </application>""")
    }
    appendLine("""</manifest>""")
}

/** Generates the merged AndroidManifest.xml overlay for [plan] inside [targetPackage]. */
public fun generateCrowAppManifest(
    plan: CrowAppPlan,
    targetPackage: String,
    options: CrowManifestOptions = CrowManifestOptions(),
    existingAppAttrs: Set<String> = emptySet(),
): String =
    renderCrowManifest(buildCrowManifestModel(plan, targetPackage, options, existingAppAttrs))

/**
 * Generates the merged AndroidManifest.xml overlay for a single [entry] inside [activityPackage].
 */
public fun generateCrowAppManifest(entry: CrowAppEntry, activityPackage: String): String =
    generateCrowAppManifest(CrowAppPlan(app = entry, process = null), activityPackage)

/**
 * Generates the direct-call `CrowActivity` subclass Kotlin source for [entry] inside
 * [activityPackage], optionally passing the typed [process] container into a 1-arg `@CrowApp`.
 */
public fun generateCrowActivityKotlin(
    entry: CrowAppEntry,
    activityPackage: String,
    process: CrowProcessSpec? = null,
): String {
    val callTarget =
        if (entry.packageName.isEmpty() || entry.packageName == activityPackage) {
            entry.functionName
        } else {
            "${entry.packageName}.${entry.functionName}"
        }
    val callLine =
        if (entry.parameterCount == 1 && process != null && process.containerType != null) {
            "$callTarget((application as ${process.className}).instance)"
        } else {
            "$callTarget()"
        }
    return buildString {
        appendLine("// Generated by crow.app from ${entry.sourcePath}:${entry.line}. Do not edit.")
        if (activityPackage.isNotEmpty()) {
            appendLine("package $activityPackage")
            appendLine()
        }
        appendLine("import crow.ui.node.CrowActivity")
        appendLine("import crow.runtime.Ui")
        appendLine()
        appendLine("public class ${entry.activityName} : CrowActivity() {")
        appendLine("    override val edgeToEdge: Boolean = ${entry.edgeToEdge}")
        appendLine()
        appendLine("    @Ui")
        appendLine("    override fun Content() {")
        appendLine("        $callLine")
        appendLine("    }")
        appendLine("}")
    }
}

/**
 * Generates the direct-call `CrowApplication` subclass (and optional `Context.<accessor>`
 * extension) for [process] inside [targetPackage].
 */
public fun generateCrowApplicationKotlin(
    process: CrowProcessSpec,
    targetPackage: String,
): String {
    val containerType = process.containerType
    val carriedImports = LinkedHashSet<String>()
    for (imp in process.imports) {
        val stripped = imp.trim()
        // Never re-import annotations or base/conflicting CrowApplication names.
        if (
            stripped == "crow.runtime.CrowApp" ||
                stripped == "crow.runtime.CrowApplication" ||
                stripped == "crow.runtime.Ui" ||
                stripped == "crow.ui.node.CrowApplication" ||
                stripped.endsWith(".${process.className}") ||
                stripped.endsWith(" as ${process.className}")
        ) {
            continue
        }
        carriedImports += stripped
    }
    if (process.declaringPackage.isNotEmpty() && process.declaringPackage != targetPackage) {
        // Bring sibling declarations from the declaring package into scope if referenced without
        // FQN.
        carriedImports += "${process.declaringPackage}.*"
    }

    val initExpr =
        if (
            process.declaringPackage.isNotEmpty() &&
                process.declaringPackage != targetPackage &&
                containerType == null &&
                '.' !in process.initExpression.substringBefore('(')
        ) {
            "${process.declaringPackage}.${process.initExpression}"
        } else {
            process.initExpression
        }

    return buildString {
        appendLine(
            "// Generated by crow.app from ${process.sourcePath}:${process.line}. Do not edit."
        )
        if (targetPackage.isNotEmpty()) {
            appendLine("package $targetPackage")
            appendLine()
        }
        appendLine("import crow.ui.node.CrowApplication as CrowBaseApplication")
        for (imp in carriedImports) {
            appendLine("import $imp")
        }
        appendLine()
        appendLine("public class ${process.className} : CrowBaseApplication() {")
        if (containerType != null) {
            val nullableType = if (containerType.endsWith("?")) containerType else "$containerType?"
            appendLine("    @Volatile")
            appendLine("    private var _instance: $nullableType = null")
            appendLine()
            appendLine(
                "    /** Process-scoped container initialized once per OS process (ContentProvider-safe). */"
            )
            appendLine("    public val instance: $containerType")
            appendLine("        get() = _instance ?: synchronized(this) {")
            appendLine("            _instance ?: run {")
            appendLine("                ensureProcessAttached()")
            appendLine("                ($initExpr).also { _instance = it }")
            appendLine("            }")
            appendLine("        }")
            appendLine()
            appendLine("    override fun onCreate() {")
            appendLine("        super.onCreate()")
            appendLine("        instance")
            appendLine("    }")
        } else {
            appendLine("    override fun onCreate() {")
            appendLine("        super.onCreate()")
            appendLine("        $initExpr")
            appendLine("    }")
        }
        appendLine("}")
        if (containerType != null && process.accessor.isNotEmpty()) {
            val fqApp =
                if (targetPackage.isEmpty()) process.className
                else "$targetPackage.${process.className}"
            appendLine()
            appendLine(
                "/** Typed process container accessor for Services, Workers, Receivers, Providers, and Widgets. */"
            )
            appendLine("public val android.content.Context.${process.accessor}: $containerType")
            appendLine(
                "    get() = ((this as? ${process.className}) ?: (applicationContext as? ${process.className}))?.instance"
            )
            appendLine("        ?: throw IllegalStateException(\"Application is not $fqApp\")")
        }
    }
}

private fun qualifyClassName(pkg: String, simpleName: String): String =
    if (pkg.isEmpty()) ".$simpleName" else "$pkg.$simpleName"

private fun validateProcessNames(className: String, accessor: String, path: String, line: Int) {
    val errors = ArrayList<String>()
    if (!VALID_IDENTIFIER.matches(className)) {
        errors += "$path:$line: invalid Application className '$className'"
    }
    if (accessor.isNotEmpty() && !VALID_IDENTIFIER.matches(accessor)) {
        errors +=
            "$path:$line: invalid Context accessor '$accessor' (must be a valid Kotlin identifier or empty)"
    }
    if (errors.isNotEmpty()) throw CrowAppException(errors)
}

private fun resolveProcessConstructorCall(
    processClass: String,
    declaringPackage: String,
    declaringImports: List<String>,
    strippedSources: List<Pair<AppSource, String>>,
    sourcePath: String,
    line: Int,
): String {
    val simpleName = processClass.substringAfterLast('.')
    val expectedPackage: String? =
        when {
            '.' in processClass -> processClass.substringBeforeLast('.')
            else -> {
                val directImport = declaringImports.firstOrNull { imp ->
                    val target = imp.substringBefore(" as ").trim()
                    val alias = imp.substringAfter(" as ", missingDelimiterValue = "").trim()
                    (alias.isNotEmpty() && alias == simpleName) ||
                        (alias.isEmpty() && target.substringAfterLast('.') == simpleName)
                }
                if (directImport != null) {
                    directImport
                        .substringBefore(" as ")
                        .trim()
                        .substringBeforeLast('.', missingDelimiterValue = "")
                } else {
                    declaringPackage
                }
            }
        }

    val matchedClass =
        findSameModuleClassCtor(simpleName, expectedPackage, strippedSources)
            ?: return "$processClass(processHost)" // External-module class defaults to
                                                   // (ProcessHost).

    val params = splitParams(matchedClass.paramsRaw)
    if (params.isEmpty()) return "$processClass()"
    val requiredCount = params.count { findTopLevelEquals(it) < 0 }
    val firstParamType = extractParamType(params[0])
    val firstIsProcessHost =
        firstParamType == "ProcessHost" || firstParamType == "crow.runtime.ProcessHost"
    return when {
        params.size == 1 -> {
            if (requiredCount == 0 && !firstIsProcessHost) "$processClass()"
            else "$processClass(processHost)"
        }
        requiredCount == 0 -> "$processClass()"
        requiredCount == 1 && firstIsProcessHost -> "$processClass(processHost)"
        else ->
            throw CrowAppException(
                listOf(
                    "$sourcePath:$line: process class '$processClass' has $requiredCount required primary constructor parameters. " +
                        "Use a () or (ProcessHost) primary constructor, or declare a @CrowApplication factory function."
                )
            )
    }
}

private data class SameModuleClassCtor(val paramsRaw: String)

private fun findSameModuleClassCtor(
    simpleName: String,
    expectedPackage: String?,
    strippedSources: List<Pair<AppSource, String>>,
): SameModuleClassCtor? {
    val classRegex =
        Regex(
            """(?m)\b(?:(?:public|internal|private|open|final|abstract|data|value|sealed)\s+)*class\s+${Regex.escape(simpleName)}\b"""
        )
    var fallbackMatch: SameModuleClassCtor? = null
    for ((_, stripped) in strippedSources) {
        val pkg = PACKAGE_REGEX.find(stripped)?.groupValues?.get(1) ?: ""
        val match = classRegex.find(stripped) ?: continue
        val ctorParams = parseClassPrimaryCtorParams(stripped, match.range.last + 1)
        val candidate = SameModuleClassCtor(ctorParams)
        if (expectedPackage == null || pkg == expectedPackage) {
            return candidate
        }
        if (fallbackMatch == null) fallbackMatch = candidate
    }
    return fallbackMatch
}

private fun parseClassPrimaryCtorParams(text: String, start: Int): String {
    var i = skipWhitespace(text, start)
    // Optional generic type parameters <...>
    if (i < text.length && text[i] == '<') {
        i = skipBalanced(text, i, '<', '>')
        i = skipWhitespace(text, i)
    }
    // Optional annotations / visibility / `constructor` keyword before `(`
    while (i < text.length) {
        when {
            text[i] == '@' -> {
                i++
                while (
                    i < text.length &&
                        (text[i].isLetterOrDigit() || text[i] == '_' || text[i] == '.')
                ) i++
                val (_, after) = parseOptionalParenBlock(text, i)
                i = skipWhitespace(text, after)
            }
            text.startsWith("public", i) ||
                text.startsWith("internal", i) ||
                text.startsWith("private", i) ||
                text.startsWith("protected", i) ||
                text.startsWith("constructor", i) -> {
                val wordEnd = consumeIdent(text, i)
                if (wordEnd == i) break
                i = skipWhitespace(text, wordEnd)
            }
            else -> break
        }
    }
    if (i < text.length && text[i] == '(') {
        val (params, _) = parseOptionalParenBlock(text, i)
        return params ?: ""
    }
    return ""
}

private fun extractParamType(param: String): String {
    val withoutDefault =
        findTopLevelEquals(param).let { eq -> if (eq >= 0) param.substring(0, eq) else param }
    val colon = findTopLevelColon(withoutDefault)
    if (colon < 0) return ""
    return withoutDefault.substring(colon + 1).trim().removeSuffix("?").trim()
}

private data class ParsedFunctionHeader(
    val name: String,
    val paramsRaw: String,
    val returnType: String?,
    val isExpressionBody: Boolean,
    val betweenAnnotations: String,
)

private fun parseFunctionAfterAnnotation(text: String, start: Int): ParsedFunctionHeader? {
    val fnStartRegex =
        Regex(
            """(?s)^((?:\s*(?:@[A-Za-z0-9_.]+(?:\s*\([^)]*\))?|public|internal|private|inline|suspend))*)\s*fun\s+(?:<[^>]*>\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*\("""
        )
    val match = fnStartRegex.find(text.substring(start)) ?: return null
    val betweenAnnotations = match.groupValues[1]
    val fnName = match.groupValues[2]
    val openParenIdx = start + match.range.last
    val (paramsRaw, afterParams) = parseOptionalParenBlock(text, openParenIdx)
    if (paramsRaw == null) return null

    var i = skipWhitespace(text, afterParams)
    var returnType: String? = null
    if (i < text.length && text[i] == ':') {
        i = skipWhitespace(text, i + 1)
        val typeStart = i
        var angleDepth = 0
        var parenDepth = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '<' -> angleDepth++
                c == '>' && angleDepth > 0 -> angleDepth--
                c == '(' -> parenDepth++
                c == ')' && parenDepth > 0 -> parenDepth--
                angleDepth == 0 && parenDepth == 0 && (c == '{' || c == '=' || c == '\n') -> {
                    if (c == '\n') {
                        // Look ahead past whitespace to see if `where` / `{` / `=` follows; stop at
                        // body delimiter.
                        val next = skipWhitespace(text, i + 1)
                        if (next < text.length && (text[next] == '{' || text[next] == '=')) break
                    } else {
                        break
                    }
                }
            }
            i++
        }
        returnType = text.substring(typeStart, i).trim().takeIf { it.isNotEmpty() }
    }
    i = skipWhitespace(text, i)
    val isExpressionBody = i < text.length && text[i] == '='
    return ParsedFunctionHeader(
        name = fnName,
        paramsRaw = paramsRaw,
        returnType = returnType,
        isExpressionBody = isExpressionBody,
        betweenAnnotations = betweenAnnotations,
    )
}

private fun extractPrecedingAnnotationBlock(text: String, annotationStart: Int): String {
    val lines = text.substring(0, annotationStart).lines()
    val collected = ArrayList<String>()
    for (idx in lines.indices.reversed()) {
        val trimmed = lines[idx].trim()
        if (trimmed.isEmpty()) {
            if (collected.isNotEmpty()) break
            continue
        }
        if (trimmed.startsWith("@") || trimmed in setOf("public", "internal", "private")) {
            collected += trimmed
        } else {
            break
        }
    }
    return collected.reversed().joinToString("\n")
}

private data class ParsedCrowAppArgs(
    val label: String = "",
    val edgeToEdge: Boolean = true,
    val activityName: String = "CrowMainActivity",
    val processClass: String? = null,
)

private fun parseCrowAppArgs(
    argsText: String?,
    path: String,
    line: Int,
    errors: MutableList<String>,
): ParsedCrowAppArgs {
    if (argsText.isNullOrBlank()) return ParsedCrowAppArgs()
    var label = ""
    var edgeToEdge = true
    var activityName = "CrowMainActivity"
    var processClass: String? = null
    val parts = splitTopLevelCommas(argsText)
    var positionalIndex = 0
    for (raw in parts) {
        val part = raw.trim()
        if (part.isEmpty()) continue
        val eq = findTopLevelEquals(part)
        val key: String
        val value: String
        if (eq >= 0) {
            key = part.substring(0, eq).trim()
            value = part.substring(eq + 1).trim()
        } else {
            key =
                when (positionalIndex++) {
                    0 -> "label"
                    1 -> "edgeToEdge"
                    2 -> "activityName"
                    3 -> "process"
                    else -> {
                        errors += "$path:$line: too many positional arguments on @CrowApp"
                        continue
                    }
                }
            value = part
        }
        when (key) {
            "label" ->
                label =
                    parseStringLiteral(value)
                        ?: run {
                            errors +=
                                "$path:$line: @CrowApp label must be a string literal (got: $value)"
                            label
                        }
            "edgeToEdge" ->
                edgeToEdge =
                    when (value) {
                        "true" -> true
                        "false" -> false
                        else -> {
                            errors +=
                                "$path:$line: @CrowApp edgeToEdge must be true or false (got: $value)"
                            edgeToEdge
                        }
                    }
            "activityName" ->
                activityName =
                    parseStringLiteral(value)
                        ?: run {
                            errors +=
                                "$path:$line: @CrowApp activityName must be a string literal (got: $value)"
                            activityName
                        }
            "process" -> {
                if (!value.endsWith("::class")) {
                    errors +=
                        "$path:$line: @CrowApp process must be a class reference like MyStore::class (got: $value)"
                } else {
                    val cls = value.removeSuffix("::class").trim()
                    if (cls.isEmpty() || !Regex("""^[A-Za-z_][A-Za-z0-9_.]*$""").matches(cls)) {
                        errors += "$path:$line: invalid @CrowApp process class reference '$value'"
                    } else if (cls != "Unit" && cls != "kotlin.Unit") {
                        processClass = cls
                    }
                }
            }
            else -> errors += "$path:$line: unknown @CrowApp argument '$key'"
        }
    }
    return ParsedCrowAppArgs(
        label = label,
        edgeToEdge = edgeToEdge,
        activityName = activityName,
        processClass = processClass,
    )
}

private data class ParsedCrowApplicationArgs(
    val className: String = "CrowApplication",
    val accessor: String = "crowApp",
)

private fun parseCrowApplicationArgs(
    argsText: String?,
    path: String,
    line: Int,
    errors: MutableList<String>,
): ParsedCrowApplicationArgs {
    if (argsText.isNullOrBlank()) return ParsedCrowApplicationArgs()
    var className = "CrowApplication"
    var accessor = "crowApp"
    val parts = splitTopLevelCommas(argsText)
    var positionalIndex = 0
    for (raw in parts) {
        val part = raw.trim()
        if (part.isEmpty()) continue
        val eq = findTopLevelEquals(part)
        val key: String
        val value: String
        if (eq >= 0) {
            key = part.substring(0, eq).trim()
            value = part.substring(eq + 1).trim()
        } else {
            key =
                when (positionalIndex++) {
                    0 -> "className"
                    1 -> "accessor"
                    else -> {
                        errors += "$path:$line: too many positional arguments on @CrowApplication"
                        continue
                    }
                }
            value = part
        }
        when (key) {
            "className" ->
                className =
                    parseStringLiteral(value)
                        ?: run {
                            errors +=
                                "$path:$line: @CrowApplication className must be a string literal (got: $value)"
                            className
                        }
            "accessor" ->
                accessor =
                    parseStringLiteral(value)
                        ?: run {
                            errors +=
                                "$path:$line: @CrowApplication accessor must be a string literal (got: $value)"
                            accessor
                        }
            else -> errors += "$path:$line: unknown @CrowApplication argument '$key'"
        }
    }
    return ParsedCrowApplicationArgs(className = className, accessor = accessor)
}

private fun lineOf(text: String, offset: Int): Int =
    1 + text.substring(0, offset).count { it == '\n' }

private fun skipWhitespace(text: String, start: Int): Int {
    var i = start
    while (i < text.length && text[i].isWhitespace()) i++
    return i
}

private fun consumeIdent(text: String, start: Int): Int {
    var i = start
    while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
    return i
}

private fun skipBalanced(text: String, start: Int, open: Char, close: Char): Int {
    var i = start
    var depth = 0
    while (i < text.length) {
        when (text[i]) {
            open -> depth++
            close -> {
                depth--
                if (depth == 0) return i + 1
            }
        }
        i++
    }
    return i
}

private fun parseOptionalParenBlock(text: String, start: Int): Pair<String?, Int> {
    var i = start
    while (i < text.length && text[i].isWhitespace()) i++
    if (i >= text.length || text[i] != '(') return null to start
    var depth = 0
    var inString = false
    var escaped = false
    val bodyStart = i + 1
    while (i < text.length) {
        val c = text[i]
        if (inString) {
            if (escaped) escaped = false
            else if (c == '\\') escaped = true else if (c == '"') inString = false
        } else {
            when (c) {
                '"' -> inString = true
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return text.substring(bodyStart, i) to (i + 1)
                }
            }
        }
        i++
    }
    return null to start
}

private fun splitParams(raw: String): List<String> =
    splitTopLevelCommas(raw).map { it.trim() }.filter { it.isNotEmpty() }

private fun splitTopLevelCommas(s: String): List<String> {
    val result = ArrayList<String>()
    var start = 0
    var inString = false
    var escaped = false
    var parenDepth = 0
    var angleDepth = 0
    var bracketDepth = 0
    for (i in s.indices) {
        val c = s[i]
        if (inString) {
            if (escaped) escaped = false
            else if (c == '\\') escaped = true else if (c == '"') inString = false
        } else {
            when (c) {
                '"' -> inString = true
                '(' -> parenDepth++
                ')' -> if (parenDepth > 0) parenDepth--
                '<' -> angleDepth++
                '>' -> if (angleDepth > 0) angleDepth--
                '[' -> bracketDepth++
                ']' -> if (bracketDepth > 0) bracketDepth--
                ',' ->
                    if (parenDepth == 0 && angleDepth == 0 && bracketDepth == 0) {
                        result += s.substring(start, i)
                        start = i + 1
                    }
            }
        }
    }
    result += s.substring(start)
    return result
}

private fun findTopLevelEquals(s: String): Int = findTopLevelChar(s, '=')

private fun findTopLevelColon(s: String): Int = findTopLevelChar(s, ':')

private fun findTopLevelChar(s: String, target: Char): Int {
    var inString = false
    var escaped = false
    var parenDepth = 0
    var angleDepth = 0
    for (i in s.indices) {
        val c = s[i]
        if (inString) {
            if (escaped) escaped = false
            else if (c == '\\') escaped = true else if (c == '"') inString = false
        } else {
            when (c) {
                '"' -> inString = true
                '(' -> parenDepth++
                ')' -> if (parenDepth > 0) parenDepth--
                '<' -> angleDepth++
                '>' -> if (angleDepth > 0) angleDepth--
                target -> if (parenDepth == 0 && angleDepth == 0) return i
            }
        }
    }
    return -1
}

private fun parseStringLiteral(s: String): String? {
    if (s.length < 2 || !s.startsWith('"') || !s.endsWith('"')) return null
    val inner = s.substring(1, s.length - 1)
    return buildString(inner.length) {
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            if (c == '\\' && i + 1 < inner.length) {
                when (inner[i + 1]) {
                    'n' -> append('\n')
                    't' -> append('\t')
                    '"' -> append('"')
                    '\\' -> append('\\')
                    else -> append(inner[i + 1])
                }
                i += 2
            } else {
                append(c)
                i++
            }
        }
    }
}

/** Strips line and block comments while preserving line breaks and string literals. */
private fun stripComments(src: String): String =
    buildString(src.length) {
        var i = 0
        var inString = false
        var escaped = false
        while (i < src.length) {
            val c = src[i]
            if (inString) {
                append(c)
                if (escaped) escaped = false
                else if (c == '\\') escaped = true else if (c == '"') inString = false
                i++
            } else if (c == '"') {
                inString = true
                append(c)
                i++
            } else if (c == '/' && i + 1 < src.length && src[i + 1] == '/') {
                i += 2
                while (i < src.length && src[i] != '\n') i++
            } else if (c == '/' && i + 1 < src.length && src[i + 1] == '*') {
                i += 2
                var depth = 1
                while (i < src.length && depth > 0) {
                    if (src[i] == '/' && i + 1 < src.length && src[i + 1] == '*') {
                        depth++
                        i += 2
                    } else if (src[i] == '*' && i + 1 < src.length && src[i + 1] == '/') {
                        depth--
                        i += 2
                    } else {
                        if (src[i] == '\n') append('\n')
                        i++
                    }
                }
            } else {
                append(c)
                i++
            }
        }
    }

internal fun escapeXml(s: String): String =
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
