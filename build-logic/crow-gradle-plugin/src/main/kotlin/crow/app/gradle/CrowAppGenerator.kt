package crow.app.gradle

import java.io.File

/** Source file input for `@CrowApp` / `@CrowApplication` scanning (relative path + UTF-8 text). */
public typealias AppSource = crow.codegen.app.AppSource

/** Parsed `@CrowApp` entry-point metadata. */
public typealias CrowAppEntry = crow.codegen.app.CrowAppEntry

/** Parsed `@CrowApplication` top-level function metadata. */
public typealias CrowApplicationEntry = crow.codegen.app.CrowApplicationEntry

/**
 * Resolved process-level codegen plan (from Tier 2A `@CrowApp(process = ...)` or Tier 2B
 * `@CrowApplication`).
 */
public typealias CrowProcessSpec = crow.codegen.app.CrowProcessSpec

/** Complete resolved entry-point plan for a module applying `crow.app`. */
public typealias CrowAppPlan = crow.codegen.app.CrowAppPlan

/** Manifest `<activity>` entry in [CrowManifestModel]. */
public typealias ActivityManifestEntry = crow.codegen.app.ActivityManifestEntry

/**
 * Composable contributor hook transforming a [CrowManifestModel] before rendering (MEDIA.md §3.5).
 */
public typealias CrowManifestContributor = crow.codegen.app.CrowManifestContributor

/** Declarative media manifest configuration for the `crowMedia { }` DSL (MEDIA.md §3.5). */
public typealias CrowMediaManifestConfig = crow.codegen.app.CrowMediaManifestConfig

/** Built-in [CrowManifestContributor] applying [CrowMediaManifestConfig] (MEDIA.md §3.5). */
public typealias CrowMediaManifestContributor = crow.codegen.app.CrowMediaManifestContributor

/**
 * Declarative system manifest configuration for `android.system` / `crowSystem { }` (`SYSTEM.md`).
 */
public typealias CrowSystemManifestConfig = crow.codegen.app.CrowSystemManifestConfig

/** Built-in [CrowManifestContributor] applying [CrowSystemManifestConfig] (`SYSTEM.md`). */
public typealias CrowSystemManifestContributor = crow.codegen.app.CrowSystemManifestContributor

/** Modular Android manifest model rendered by `crow.app` (APP-PROCESS.md §6.1). */
public typealias CrowManifestModel = crow.codegen.app.CrowManifestModel

/** Optional manifest `<application>` defaults/overrides from the `crowApp { }` Gradle DSL. */
public typealias CrowManifestOptions = crow.codegen.app.CrowManifestOptions

/** Thrown when `@CrowApp` / `@CrowApplication` scanning or manifest validation fails. */
public typealias CrowAppException = crow.codegen.app.CrowAppException

/**
 * Scans [sources] for `@CrowApp` and/or `@CrowApplication` declarations and validates all static
 * rules from `APP-HOST.md §6` and `APP-PROCESS.md §6`.
 */
public fun findCrowAppPlan(
    sources: List<AppSource>,
    applicationNameOverride: String? = null,
    accessorOverride: String? = null,
): CrowAppPlan =
    crow.codegen.app.findCrowAppPlan(
        sources = sources,
        applicationNameOverride = applicationNameOverride,
        accessorOverride = accessorOverride,
    )

/**
 * Scans [sources] for `@CrowApp` and/or `@CrowApplication` declarations and validates all static
 * rules from `APP-HOST.md §6` and `APP-PROCESS.md §6`, returning `null` when neither annotation is
 * present.
 */
public fun findCrowAppPlanOrNull(
    sources: List<AppSource>,
    applicationNameOverride: String? = null,
    accessorOverride: String? = null,
): CrowAppPlan? =
    crow.codegen.app.findCrowAppPlanOrNull(
        sources = sources,
        applicationNameOverride = applicationNameOverride,
        accessorOverride = accessorOverride,
    )

/**
 * Convenience wrapper scanning [sources] for a single `@CrowApp` entry (Tier 1 compatibility).
 * Throws [CrowAppException] if no `@CrowApp` entry exists or validation fails.
 */
public fun findCrowAppEntry(sources: List<AppSource>): CrowAppEntry =
    crow.codegen.app.findCrowAppEntry(sources)

/** Auto-detects conventional Android launcher icons inside [resDir] (`src/main/res`). */
public fun detectLauncherIcons(resDir: File?): Pair<String?, String?> =
    crow.codegen.app.detectLauncherIcons(resDir)

/**
 * Extracts a non-blank `<application android:name="...">` value from [sourceManifestXml], or
 * `null`.
 */
public fun parseSourceManifestApplicationName(sourceManifestXml: String?): String? =
    crow.codegen.app.parseSourceManifestApplicationName(sourceManifestXml)

/**
 * Checks [sourceManifestXml] (from `src/main/AndroidManifest.xml`) for an existing `<application
 * android:name="...">` declaration when `crow.app` is generating a `CrowApplication`.
 */
public fun checkManifestApplicationNameConflict(
    sourceManifestXml: String?,
    generatedApplicationName: String,
): Unit =
    crow.codegen.app.checkManifestApplicationNameConflict(
        sourceManifestXml = sourceManifestXml,
        generatedApplicationName = generatedApplicationName,
    )

/**
 * Enforces `SYSTEM.md` Principle 4: configuring `android.system` requires a generated or
 * manifest-declared `CrowApplication`.
 */
public fun checkSystemRequiresCrowApplication(
    system: CrowSystemManifestConfig,
    plan: CrowAppPlan?,
    sourceManifestXml: String?,
    shares: crow.codegen.manifest.AndroidSharesConfig? = null,
): Unit =
    crow.codegen.app.checkSystemRequiresCrowApplication(
        system = system,
        plan = plan,
        sourceManifestXml = sourceManifestXml,
        shares = shares,
    )

/** Extracts all `android:<attr>` names declared on `<application ...>` in [sourceManifestXml]. */
public fun parseSourceManifestApplicationAttributes(sourceManifestXml: String?): Set<String> =
    crow.codegen.app.parseSourceManifestApplicationAttributes(sourceManifestXml)

/**
 * Builds a [CrowManifestModel] for [plan] in [targetPackage], skipping defaults already set in
 * [existingAppAttrs].
 */
public fun buildCrowManifestModel(
    plan: CrowAppPlan,
    targetPackage: String,
    options: CrowManifestOptions = CrowManifestOptions(),
    existingAppAttrs: Set<String> = emptySet(),
): CrowManifestModel =
    crow.codegen.app.buildCrowManifestModel(
        plan = plan,
        targetPackage = targetPackage,
        options = options,
        existingAppAttrs = existingAppAttrs,
    )

/** Renders [model] into a deterministic AndroidManifest.xml overlay. */
public fun renderCrowManifest(model: CrowManifestModel): String =
    crow.codegen.app.renderCrowManifest(model)

/** Generates the merged AndroidManifest.xml overlay for [plan] inside [targetPackage]. */
public fun generateCrowAppManifest(
    plan: CrowAppPlan,
    targetPackage: String,
    options: CrowManifestOptions = CrowManifestOptions(),
    existingAppAttrs: Set<String> = emptySet(),
): String =
    crow.codegen.app.generateCrowAppManifest(
        plan = plan,
        targetPackage = targetPackage,
        options = options,
        existingAppAttrs = existingAppAttrs,
    )

/**
 * Generates the merged AndroidManifest.xml overlay for a single [entry] inside [activityPackage].
 */
public fun generateCrowAppManifest(entry: CrowAppEntry, activityPackage: String): String =
    crow.codegen.app.generateCrowAppManifest(entry, activityPackage)

/**
 * Generates the direct-call `CrowActivity` subclass Kotlin source for [entry] inside
 * [activityPackage], optionally passing the typed [process] container into a 1-arg `@CrowApp`.
 */
public fun generateCrowActivityKotlin(
    entry: CrowAppEntry,
    activityPackage: String,
    process: CrowProcessSpec? = null,
): String = crow.codegen.app.generateCrowActivityKotlin(entry, activityPackage, process)

/**
 * Generates the direct-call `CrowApplication` subclass (and optional `Context.<accessor>`
 * extension) for [process] inside [targetPackage].
 */
public fun generateCrowApplicationKotlin(
    process: CrowProcessSpec,
    targetPackage: String,
): String = crow.codegen.app.generateCrowApplicationKotlin(process, targetPackage)
