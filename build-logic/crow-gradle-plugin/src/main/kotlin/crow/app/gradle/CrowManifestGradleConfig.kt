package crow.app.gradle

import crow.codegen.manifest.AndroidBackupConfig
import crow.codegen.manifest.AndroidSigningConfig
import crow.codegen.manifest.AndroidSplashConfig
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.LoadedManifest
import crow.codegen.manifest.ManifestEnvExpander
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.ResolvedFlavorManifest
import java.io.File
import org.gradle.api.GradleException

/** Resolved Gradle dependency action computed from a [CrowManifest] entry. */
internal sealed interface ResolvedGradleDependency {
    /** Normalized Maven coordinate (`"group:artifact"`) or key from `crow.jsonc`. */
    val coordinate: String

    /** Optional transitive exclusions (`"group:artifact"`). */
    val excludes: List<String>

    /** Sibling Gradle project inside the Crow repository (for example `":crow-ui"`). */
    data class SiblingProject(
        val projectPath: String,
        override val coordinate: String,
        override val excludes: List<String> = emptyList(),
    ) : ResolvedGradleDependency

    /** External dependency whose version is managed by the Crow BOM platform. */
    data class BomManaged(
        override val coordinate: String,
        val bomCoordinate: String,
        override val excludes: List<String> = emptyList(),
    ) : ResolvedGradleDependency

    /** Explicit external Maven dependency (`"group:artifact:version"`). */
    data class External(
        val notation: String,
        override val coordinate: String,
        override val excludes: List<String> = emptyList(),
    ) : ResolvedGradleDependency

    /** Local sibling directory dependency (`{ "path": "../shared" }`). */
    data class LocalProjectPath(
        val path: String,
        override val coordinate: String,
    ) : ResolvedGradleDependency {
        override val excludes: List<String>
            get() = emptyList()
    }
}

/** Resolved Crow Kotlin compiler plugin coordinate. */
internal sealed interface ResolvedCompilerPlugin {
    /** In-repo Gradle project (`":crow-compiler"`). */
    data class SiblingProject(val projectPath: String) : ResolvedCompilerPlugin

    /** Published Maven artifact (`"build.crow:crow-compiler:<version>"`). */
    data class External(val notation: String) : ResolvedCompilerPlugin
}

/** Resolved per-flavor AGP & Gradle plan derived from `flavors.<name>` in `crow.jsonc`. */
internal data class ResolvedFlavorGradlePlan(
    val name: String,
    val isDefault: Boolean,
    val applicationId: String?,
    val applicationIdSuffix: String?,
    val versionNameSuffix: String?,
    val minSdk: Int?,
    val targetSdk: Int?,
    val proguardFiles: List<String>,
    val signing: AndroidSigningConfig? = null,
    val signingEnvPrefix: String?,
    val implementationDependencies: List<ResolvedGradleDependency>,
    val resolvedManifest: ResolvedFlavorManifest,
)

/** Complete AGP + Gradle configuration plan derived from a [LoadedManifest]. */
internal data class CrowManifestGradlePlan(
    val manifestFileName: String,
    val manifest: CrowManifest,
    /** [CrowManifest.kotlinModuleName]: the module name `crow-build` compiles the app with. */
    val kotlinModuleName: String,
    val namespace: String,
    val applicationId: String,
    val compileSdk: Int,
    val compileSdkMinor: Int,
    val minSdk: Int,
    val targetSdk: Int,
    val versionCode: Int,
    val versionName: String,
    val versionCodeOverride: Int? = null,
    val versionNameOverride: String? = null,
    val jvmTarget: Int,
    val kotlinVersion: String,
    val permissions: List<String>,
    val label: String?,
    val theme: String,
    val background: String,
    val backgroundDark: String?,
    val splash: AndroidSplashConfig?,
    val icon: String?,
    val roundIcon: String?,
    val supportsRtl: Boolean,
    val allowBackup: Boolean,
    /** `android.backup`; only `crow.jsonc` sets it (no `crowApp` property mirrors it). */
    val backup: AndroidBackupConfig?,
    val mediaBackgroundAudio: Boolean,
    val mediaPictureInPicture: Boolean,
    val systemExactAlarms: Boolean,
    val systemNotificationListener: Boolean,
    val systemAssistant: Boolean,
    val systemForegroundTypes: List<String>,
    val systemForegroundSpecialUseReason: String?,
    val routesEnabled: Boolean,
    val routesExplicitInManifest: Boolean,
    val routesDir: String?,
    val routesPackageName: String?,
    val subsetSymbolFonts: Boolean,
    val symbolKeep: List<String>,
    val implementationDependencies: List<ResolvedGradleDependency>,
    val testDependencies: List<ResolvedGradleDependency>,
    val compilerPlugin: ResolvedCompilerPlugin,
    val proguardFiles: List<String>,
    val signing: AndroidSigningConfig? = null,
    val defaultFlavor: String? = null,
    val flavors: List<ResolvedFlavorGradlePlan> = emptyList(),
)

/**
 * Snapshot of settings already configured in `build.gradle.kts` before `crow.app` applies values
 * from `crow.jsonc` / `crow.toml`. Any non-null / present value conflicts with the manifest.
 */
internal data class GradleBuildScriptSnapshot(
    val buildFileName: String = "build.gradle.kts",
    val namespace: String? = null,
    val applicationId: String? = null,
    val compileSdkSet: Boolean = false,
    val minSdkSet: Boolean = false,
    val targetSdkSet: Boolean = false,
    val versionCode: Int? = null,
    val versionName: String? = null,
    val compileOptionsChanged: Boolean = false,
    val crowAppPackageNameSet: Boolean = false,
    val crowAppPermissionsSet: Boolean = false,
    val crowAppLabelSet: Boolean = false,
    val crowAppThemeSet: Boolean = false,
    val crowAppBackgroundSet: Boolean = false,
    val crowAppBackgroundDarkSet: Boolean = false,
    val crowAppSplashSet: Boolean = false,
    val crowAppSplashIconSet: Boolean = false,
    val crowAppSplashIconBackgroundSet: Boolean = false,
    val crowAppIconSet: Boolean = false,
    val crowAppRoundIconSet: Boolean = false,
    val crowAppSupportsRtlSet: Boolean = false,
    val crowAppAllowBackupSet: Boolean = false,
    val crowMediaBackgroundAudioSet: Boolean = false,
    val crowMediaPictureInPictureSet: Boolean = false,
    val crowSystemExactAlarmsSet: Boolean = false,
    val crowSystemNotificationListenerSet: Boolean = false,
    val crowSystemAssistantSet: Boolean = false,
    val crowSystemForegroundTypesSet: Boolean = false,
    val crowSystemSpecialUseReasonSet: Boolean = false,
    val routesPluginAppliedInBuildScript: Boolean = false,
    val routesDirSet: Boolean = false,
    val routesPackageSet: Boolean = false,
    val compilerPluginConfiguredInBuildScript: Boolean = false,
    val declaredMainDependencyCoordinates: Set<String> = emptySet(),
    val declaredTestDependencyCoordinates: Set<String> = emptySet(),
    val symbolFontsKeepSet: Boolean = false,
    val productFlavorsDeclared: Set<String> = emptySet(),
    val flavorDimensionsDeclared: Set<String> = emptySet(),
)

/** A single configuration conflict between `crow.jsonc`/`crow.toml` and `build.gradle.kts`. */
internal data class ManifestGradleConflict(
    val setting: String,
    val manifestKey: String,
    val gradleDslPath: String,
)

/** Computes the AGP & Gradle configuration plan for [loaded]. */
internal fun buildManifestGradlePlan(
    loaded: LoadedManifest,
    crowGroup: String = "build.crow",
    versionCodeOverride: Int? = null,
    versionNameOverride: String? = null,
    envLookup: (String) -> String? = System::getenv,
    expandConfig: Boolean = true,
    hasSiblingProject: (String) -> Boolean,
): CrowManifestGradlePlan {
    val m: CrowManifest = loaded.manifest
    if (versionCodeOverride != null && versionCodeOverride <= 0) {
        throw GradleException(
            "Invalid -Pcrow.versionCode=$versionCodeOverride: must be greater than 0"
        )
    }
    val rawCrow = loaded.rawAst.entries["crow"] as? ConfigNode.ObjectNode
    val routesExplicit =
        "routes" in loaded.rawAst.entries || (rawCrow != null && "routes" in rawCrow.entries)

    val implDeps =
        m.dependencies.entries.map { (coord, spec) ->
            resolveManifestDependency(coord, spec, m.crow.version, crowGroup, hasSiblingProject)
        }
    val testDeps =
        m.testDependencies.entries.map { (coord, spec) ->
            resolveManifestDependency(coord, spec, m.crow.version, crowGroup, hasSiblingProject)
        }
    val compilerPlugin =
        if (hasSiblingProject(":crow-compiler")) {
            ResolvedCompilerPlugin.SiblingProject(":crow-compiler")
        } else {
            ResolvedCompilerPlugin.External("$crowGroup:crow-compiler:${m.crow.version}")
        }

    val hasCrowSymbols =
        m.dependencies.keys.any {
            it == "$crowGroup:crow-symbols" || it == "build.crow:crow-symbols"
        } ||
            m.flavors.values.any { fl ->
                fl.dependencies.keys.any {
                    it == "$crowGroup:crow-symbols" || it == "build.crow:crow-symbols"
                }
            }

    val defaultFlavorName = m.defaultFlavor ?: m.flavors.keys.firstOrNull()
    val resolvedFlavors =
        m.flavors.entries.map { (fname, fcfg) ->
            val resolved =
                m.resolveFlavor(
                    flavorName = fname,
                    versionCodeOverride = versionCodeOverride,
                    versionNameOverride = versionNameOverride,
                    envLookup = envLookup,
                    includeReleaseSigning = false,
                    expandConfig = expandConfig,
                )
            val flavorDeps =
                fcfg.dependencies.entries.map { (coord, spec) ->
                    resolveManifestDependency(
                        coord,
                        spec,
                        m.crow.version,
                        crowGroup,
                        hasSiblingProject,
                    )
                }
            ResolvedFlavorGradlePlan(
                name = fname,
                isDefault = fname == defaultFlavorName,
                applicationId = fcfg.applicationId?.let { ManifestEnvExpander.expand(it, envLookup) },
                applicationIdSuffix =
                    fcfg.applicationIdSuffix?.let { ManifestEnvExpander.expand(it, envLookup) },
                versionNameSuffix =
                    if (versionNameOverride != null) null
                    else fcfg.versionNameSuffix?.let { ManifestEnvExpander.expand(it, envLookup) },
                minSdk = fcfg.android?.minSdk,
                targetSdk = fcfg.android?.targetSdk,
                proguardFiles = fcfg.android?.proguardFiles.orEmpty(),
                signing = fcfg.android?.signing,
                signingEnvPrefix = resolved.signingEnvPrefix,
                implementationDependencies = flavorDeps,
                resolvedManifest = resolved,
            )
        }

    val baseApplicationId = ManifestEnvExpander.expand(m.resolvedApplicationId, envLookup)
    val baseVersionName =
        versionNameOverride?.takeIf { it.isNotBlank() }
            ?: ManifestEnvExpander.expand(m.resolvedVersionName, envLookup)
    val baseVersionCode = versionCodeOverride ?: m.android.versionCode
    val baseLabel = m.android.label?.let { ManifestEnvExpander.expand(it, envLookup) }

    return CrowManifestGradlePlan(
        manifestFileName = loaded.file.name,
        manifest = m,
        kotlinModuleName = m.kotlinModuleName,
        namespace = m.packageName,
        applicationId = baseApplicationId,
        compileSdk = m.android.compileSdk,
        compileSdkMinor = m.android.compileSdkMinor,
        minSdk = m.android.minSdk,
        targetSdk = m.android.targetSdk,
        versionCode = baseVersionCode,
        versionName = baseVersionName,
        versionCodeOverride = versionCodeOverride,
        versionNameOverride = versionNameOverride,
        jvmTarget = m.crow.jvmTarget,
        kotlinVersion = m.crow.kotlinVersion,
        permissions = m.android.permissions,
        label = baseLabel,
        theme = m.android.theme,
        background = ManifestEnvExpander.expand(m.android.background, envLookup),
        backgroundDark =
            m.android.backgroundDark?.let { ManifestEnvExpander.expand(it, envLookup) },
        splash = m.android.splash,
        icon = m.android.icon?.let { ManifestEnvExpander.expand(it, envLookup) },
        roundIcon = m.android.roundIcon?.let { ManifestEnvExpander.expand(it, envLookup) },
        supportsRtl = m.android.supportsRtl,
        allowBackup = m.android.allowBackup,
        backup = m.android.backup,
        mediaBackgroundAudio = m.android.media.backgroundAudio,
        mediaPictureInPicture = m.android.media.pictureInPicture,
        systemExactAlarms = m.android.system.exactAlarms,
        systemNotificationListener = m.android.system.notificationListener,
        systemAssistant = m.android.system.assistant,
        systemForegroundTypes = m.android.system.foreground?.types.orEmpty(),
        systemForegroundSpecialUseReason = m.android.system.foreground?.specialUseReason,
        routesEnabled = m.routes.enabled || m.crow.routes,
        routesExplicitInManifest = routesExplicit,
        routesDir = m.routes.dir,
        routesPackageName = m.routes.packageName,
        subsetSymbolFonts = m.symbols.subsetFonts && hasCrowSymbols,
        symbolKeep = m.symbols.keep,
        implementationDependencies = implDeps,
        testDependencies = testDeps,
        compilerPlugin = compilerPlugin,
        proguardFiles = m.android.proguardFiles,
        signing = m.android.signing,
        defaultFlavor = defaultFlavorName,
        flavors = resolvedFlavors,
    )
}

/**
 * Resolves a single [DependencySpec] from `crow.jsonc`:
 * - `"bom"` maps to the sibling `:<artifact>` Gradle project inside the Crow repo, and to
 *   `build.crow:crow-bom:<crowVersion>` + versionless coordinates outside it.
 */
internal fun resolveManifestDependency(
    coordinate: String,
    spec: DependencySpec,
    crowVersion: String,
    crowGroup: String = "build.crow",
    hasSiblingProject: (String) -> Boolean,
): ResolvedGradleDependency {
    val normalized = ManifestLoader.normalizeDependencyCoordinate(coordinate)
    return when (spec) {
        is DependencySpec.Bom -> {
            val siblingPath = siblingProjectPathFor(normalized, crowGroup, hasSiblingProject)
            if (siblingPath != null) {
                ResolvedGradleDependency.SiblingProject(
                    projectPath = siblingPath,
                    coordinate = normalized,
                    excludes = spec.excludes,
                )
            } else {
                ResolvedGradleDependency.BomManaged(
                    coordinate = normalized,
                    bomCoordinate = "$crowGroup:crow-bom:$crowVersion",
                    excludes = spec.excludes,
                )
            }
        }
        is DependencySpec.Version ->
            ResolvedGradleDependency.External(
                notation = "$normalized:${spec.version}",
                coordinate = normalized,
                excludes = spec.excludes,
            )
        is DependencySpec.LocalPath ->
            ResolvedGradleDependency.LocalProjectPath(
                path = spec.path,
                coordinate = normalized,
            )
    }
}

private fun siblingProjectPathFor(
    normalizedCoord: String,
    crowGroup: String,
    hasSiblingProject: (String) -> Boolean,
): String? {
    val colon = normalizedCoord.indexOf(':')
    if (colon <= 0 || colon == normalizedCoord.lastIndex) return null
    val group = normalizedCoord.substring(0, colon)
    val artifact = normalizedCoord.substring(colon + 1)
    if (group != crowGroup) return null
    val candidate = ":$artifact"
    return if (hasSiblingProject(candidate)) candidate else null
}

/**
 * Detects every setting configured in BOTH [plan] (`crow.jsonc` / `crow.toml`) and [snapshot]
 * (`build.gradle.kts`).
 */
internal fun detectManifestGradleConflicts(
    plan: CrowManifestGradlePlan,
    snapshot: GradleBuildScriptSnapshot,
): List<ManifestGradleConflict> {
    val conflicts = ArrayList<ManifestGradleConflict>()

    if (snapshot.namespace != null) {
        conflicts += ManifestGradleConflict("namespace", "package", "android.namespace")
    }
    if (snapshot.applicationId != null) {
        conflicts +=
            ManifestGradleConflict(
                "applicationId",
                "android.applicationId",
                "android.defaultConfig.applicationId",
            )
    }
    if (snapshot.compileSdkSet) {
        conflicts +=
            ManifestGradleConflict("compileSdk", "android.compileSdk", "android.compileSdk")
    }
    if (snapshot.minSdkSet) {
        conflicts +=
            ManifestGradleConflict("minSdk", "android.minSdk", "android.defaultConfig.minSdk")
    }
    if (snapshot.targetSdkSet) {
        conflicts +=
            ManifestGradleConflict(
                "targetSdk",
                "android.targetSdk",
                "android.defaultConfig.targetSdk",
            )
    }
    if (snapshot.versionCode != null) {
        conflicts +=
            ManifestGradleConflict(
                "versionCode",
                "android.versionCode",
                "android.defaultConfig.versionCode",
            )
    }
    if (snapshot.versionName != null) {
        conflicts +=
            ManifestGradleConflict(
                "versionName",
                "android.versionName",
                "android.defaultConfig.versionName",
            )
    }
    if (snapshot.compileOptionsChanged) {
        conflicts += ManifestGradleConflict("jvmTarget", "crow.jvmTarget", "android.compileOptions")
    }
    if (snapshot.crowAppPackageNameSet) {
        conflicts += ManifestGradleConflict("packageName", "package", "crowApp.packageName")
    }
    if (snapshot.crowAppPermissionsSet) {
        conflicts +=
            ManifestGradleConflict("permissions", "android.permissions", "crowApp.permissions")
    }
    if (snapshot.crowAppLabelSet) {
        conflicts += ManifestGradleConflict("label", "android.label", "crowApp.label")
    }
    if (snapshot.crowAppThemeSet) {
        conflicts += ManifestGradleConflict("theme", "android.theme", "crowApp.theme")
    }
    if (snapshot.crowAppBackgroundSet) {
        conflicts +=
            ManifestGradleConflict("background", "android.background", "crowApp.background")
    }
    if (snapshot.crowAppBackgroundDarkSet) {
        conflicts +=
            ManifestGradleConflict(
                "backgroundDark",
                "android.backgroundDark",
                "crowApp.backgroundDark",
            )
    }
    if (snapshot.crowAppSplashIconSet) {
        conflicts +=
            ManifestGradleConflict("splash.icon", "android.splash.icon", "crowApp.splash.icon")
    }
    if (snapshot.crowAppSplashIconBackgroundSet) {
        conflicts +=
            ManifestGradleConflict(
                "splash.iconBackground",
                "android.splash.iconBackground",
                "crowApp.splash.iconBackground",
            )
    }
    if (
        snapshot.crowAppSplashSet &&
            !snapshot.crowAppSplashIconSet &&
            !snapshot.crowAppSplashIconBackgroundSet
    ) {
        conflicts += ManifestGradleConflict("splash", "android.splash", "crowApp.splash")
    }
    if (snapshot.crowAppIconSet) {
        conflicts += ManifestGradleConflict("icon", "android.icon", "crowApp.icon")
    }
    if (snapshot.crowAppRoundIconSet) {
        conflicts += ManifestGradleConflict("roundIcon", "android.roundIcon", "crowApp.roundIcon")
    }
    if (snapshot.crowAppSupportsRtlSet) {
        conflicts +=
            ManifestGradleConflict("supportsRtl", "android.supportsRtl", "crowApp.supportsRtl")
    }
    if (snapshot.crowAppAllowBackupSet) {
        conflicts +=
            ManifestGradleConflict("allowBackup", "android.allowBackup", "crowApp.allowBackup")
    }
    if (snapshot.crowMediaBackgroundAudioSet) {
        conflicts +=
            ManifestGradleConflict(
                "media.backgroundAudio",
                "android.media.backgroundAudio",
                "crowMedia.backgroundAudio",
            )
    }
    if (snapshot.crowMediaPictureInPictureSet) {
        conflicts +=
            ManifestGradleConflict(
                "media.pictureInPicture",
                "android.media.pictureInPicture",
                "crowMedia.pictureInPicture",
            )
    }
    if (snapshot.crowSystemExactAlarmsSet) {
        conflicts +=
            ManifestGradleConflict(
                "system.exactAlarms",
                "android.system.exactAlarms",
                "crowSystem.exactAlarms",
            )
    }
    if (snapshot.crowSystemNotificationListenerSet) {
        conflicts +=
            ManifestGradleConflict(
                "system.notificationListener",
                "android.system.notificationListener",
                "crowSystem.notificationListener",
            )
    }
    if (snapshot.crowSystemAssistantSet) {
        conflicts +=
            ManifestGradleConflict(
                "system.assistant",
                "android.system.assistant",
                "crowSystem.assistant",
            )
    }
    if (snapshot.crowSystemForegroundTypesSet) {
        conflicts +=
            ManifestGradleConflict(
                "system.foreground.types",
                "android.system.foreground.types",
                "crowSystem.foregroundTypes",
            )
    }
    if (snapshot.crowSystemSpecialUseReasonSet) {
        conflicts +=
            ManifestGradleConflict(
                "system.foreground.specialUseReason",
                "android.system.foreground.specialUseReason",
                "crowSystem.specialUseReason",
            )
    }
    if (snapshot.compilerPluginConfiguredInBuildScript) {
        conflicts +=
            ManifestGradleConflict(
                "crow-compiler",
                "crow",
                "configurations.kotlinCompilerPluginClasspath*",
            )
    }
    if (
        snapshot.routesPluginAppliedInBuildScript &&
            (plan.routesEnabled || plan.routesExplicitInManifest)
    ) {
        conflicts +=
            ManifestGradleConflict("routes", "routes", "plugins { id(\"build.crow.routes\") }")
    }
    if (snapshot.routesDirSet && plan.routesDir != null) {
        conflicts += ManifestGradleConflict("routes.dir", "routes.dir", "crowRoutes.routesDir")
    }
    if (snapshot.routesPackageSet && plan.routesPackageName != null) {
        conflicts +=
            ManifestGradleConflict("routes.package", "routes.package", "crowRoutes.packageName")
    }
    if (snapshot.symbolFontsKeepSet && plan.symbolKeep.isNotEmpty()) {
        conflicts += ManifestGradleConflict("symbols.keep", "symbols.keep", "symbolFonts.keep")
    }
    if (plan.flavors.isNotEmpty()) {
        for (flavorName in snapshot.productFlavorsDeclared.sorted()) {
            conflicts +=
                ManifestGradleConflict(
                    setting = "productFlavor '$flavorName'",
                    manifestKey = "flavors",
                    gradleDslPath = "android.productFlavors",
                )
        }
        if (snapshot.flavorDimensionsDeclared.isNotEmpty()) {
            conflicts +=
                ManifestGradleConflict(
                    setting = "flavorDimensions",
                    manifestKey = "flavors",
                    gradleDslPath = "android.flavorDimensions",
                )
        }
    }

    for (dep in plan.implementationDependencies) {
        if (dep.coordinate in snapshot.declaredMainDependencyCoordinates) {
            conflicts +=
                ManifestGradleConflict(
                    setting = "dependency '${dep.coordinate}'",
                    manifestKey = "dependencies.${dep.coordinate}",
                    gradleDslPath = "dependencies { implementation(...) }",
                )
        }
    }
    for (dep in plan.testDependencies) {
        if (dep.coordinate in snapshot.declaredTestDependencyCoordinates) {
            conflicts +=
                ManifestGradleConflict(
                    setting = "testDependency '${dep.coordinate}'",
                    manifestKey = "testDependencies.${dep.coordinate}",
                    gradleDslPath = "dependencies { testImplementation(...) }",
                )
        }
    }

    return conflicts
}

/**
 * Formats [conflicts] into a build-error message explicitly naming both [manifestFileName] and
 * [buildFileName].
 */
internal fun formatManifestGradleConflicts(
    manifestFileName: String,
    buildFileName: String,
    conflicts: List<ManifestGradleConflict>,
): String = buildString {
    append("Configuration conflict between ")
    append(manifestFileName)
    append(" and ")
    append(buildFileName)
    append(".\nWhen ")
    append(manifestFileName)
    append(" is present it is the single source of truth; remove the duplicate setting(s) from ")
    append(buildFileName)
    append(":\n")
    for (c in conflicts) {
        append("  - ")
        append(c.setting)
        append(": set in both ")
        append(manifestFileName)
        append(" (")
        append(c.manifestKey)
        append(") and ")
        append(buildFileName)
        append(" (")
        append(c.gradleDslPath)
        append(")\n")
    }
}

/** Throws [GradleException] when [conflicts] is non-empty. */
internal fun checkNoManifestGradleConflicts(
    plan: CrowManifestGradlePlan,
    snapshot: GradleBuildScriptSnapshot,
) {
    val conflicts = detectManifestGradleConflicts(plan, snapshot)
    if (conflicts.isNotEmpty()) {
        throw GradleException(
            formatManifestGradleConflicts(
                manifestFileName = plan.manifestFileName,
                buildFileName = snapshot.buildFileName,
                conflicts = conflicts,
            )
        )
    }
}

/**
 * Fails early when the project's active Kotlin Gradle plugin version differs from the Kotlin
 * version Crow's K2 compiler plugin is pinned to (preventing opaque compiler linkage crashes during
 * `compile*Kotlin`).
 */
internal fun checkKotlinPluginVersionCompatibility(
    detectedVersion: String?,
    pinnedVersion: String,
) {
    val actual = detectedVersion?.trim()?.takeIf { it.isNotEmpty() } ?: return
    if (actual != pinnedVersion) {
        throw GradleException(
            "Crow's compiler plugin requires Kotlin $pinnedVersion, but this project is using " +
                "Kotlin Gradle plugin $actual. Align the Kotlin Gradle plugin version to " +
                "$pinnedVersion (or use the Crow release built for Kotlin $actual)."
        )
    }
}

/**
 * Normalizes a Gradle dependency entry's group and name (or sibling project path) into the
 * canonical coordinate format used in [CrowManifest.dependencies].
 */
internal fun normalizeGradleDependencyCoordinate(
    group: String?,
    name: String,
    crowGroup: String = "build.crow",
): String =
    when {
        !group.isNullOrBlank() -> "$group:$name"
        name.startsWith("crow-") -> "$crowGroup:$name"
        else -> name
    }

/** Resolves a local path dependency directory against all Gradle projects in the build. */
internal fun resolveLocalProjectPath(
    projectDir: File,
    relativePath: String,
    allProjectDirs: Map<File, String>,
): String? {
    val target = File(projectDir, relativePath).canonicalFile
    return allProjectDirs[target]
}
