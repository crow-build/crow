package crow.app.gradle

import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import crow.codegen.app.CrowAssistantResources
import crow.codegen.app.CrowBackupResources
import crow.codegen.app.CrowConfigGenerator
import crow.codegen.app.CrowShortcutsResources
import crow.codegen.app.CrowThemeConfig
import crow.codegen.app.CrowThemeResources
import crow.codegen.app.SymbolKeepChecker
import crow.codegen.lint.CrowLinter
import crow.codegen.lint.LintOptions
import crow.codegen.lint.LintSeverity
import crow.codegen.app.buildSourceManifestOverlayModel
import crow.codegen.app.checkCapabilityLibraries
import crow.codegen.app.checkSourceManifestTheme
import crow.codegen.app.renderCrowManifest
import crow.codegen.manifest.AndroidBackupConfig
import crow.codegen.manifest.AndroidSharesConfig
import crow.codegen.manifest.AndroidShortcutConfig
import crow.codegen.manifest.AndroidSigningConfig
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.ConfigValue
import crow.codegen.manifest.CrowToolchainConfig
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.LoadedManifest
import crow.codegen.manifest.ManifestEnvExpander
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.ManifestParseException
import crow.codegen.manifest.ManifestValidationException
import crow.codegen.manifest.toCanonicalJson
import crow.routes.gradle.RoutesExtension
import java.io.File
import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.ModuleDependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.artifacts.component.ProjectComponentSelector
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.kotlin.gradle.dsl.KotlinBaseExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin
import org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

/**
 * Gradle plugin for Crow Android applications (`docs/proposal/BUILD-PATHS.md §3`,
 * `docs/proposal/APP-HOST.md §6`, `docs/proposal/APP-PROCESS.md §6`).
 *
 * When a `crow.jsonc` (or `crow.toml`) manifest exists in the project directory, `crow.app` treats
 * it as the single source of truth and configures AGP, dependencies, the Crow compiler plugin,
 * permissions, routes, and Material Symbols font subsetting from it — failing the build if any
 * manifest-owned setting is also set in `build.gradle.kts`.
 *
 * Notes on manifest-driven defaults and conflict detection:
 * - `android.testOptions.unitTests.isIncludeAndroidResources` is enabled automatically (`true`) for
 *   every app so Robolectric (`crow-ui-test`) unit tests work without extra Gradle boilerplate,
 *   even though `crow.jsonc` does not expose a knob for it.
 * - Without a manifest, Crow's compiler plugin (`crow-compiler` at this plugin's version) is wired
 *   too, unless the build declares its own.
 * - `android.buildTypes.release` defaults to R8 code shrinking (`isMinifyEnabled = true`), resource
 *   shrinking (`isShrinkResources = true`), and `proguard-android-optimize.txt` (plus any
 *   `android.proguardFiles` listed in `crow.jsonc`). Build scripts can still override those flags
 *   or add extra ProGuard files inside `android { buildTypes { release { ... } } }`.
 * - Release signing follows a fixed convention for manifest apps: credentials are read from
 *   environment variables (`CROW_RELEASE_STORE_FILE`, `CROW_RELEASE_STORE_PASSWORD`,
 *   `CROW_RELEASE_KEY_ALIAS`, `CROW_RELEASE_KEY_PASSWORD`, winning per field) or a gitignored
 *   `keystore.properties` in the app module directory (`storeFile`, `storePassword`, `keyAlias`,
 *   `keyPassword`). Setting `android.buildTypes.release.signingConfig` directly in
 *   `build.gradle.kts` opts out. Debug builds and unit tests work without signing secrets; release
 *   bundling/packaging tasks fail with a clear error if secrets are missing (never falling back to
 *   the debug keystore).
 * - `android.compileOptions` (`sourceCompatibility` / `targetCompatibility`) is applied from
 *   `crow.jvmTarget` when the plugin applies and verified against the finalized AGP values before
 *   variant tasks run; if `build.gradle.kts` sets a different `JavaVersion`, the build fails naming
 *   both files. Because AGP does not distinguish an explicit assignment of the same version from
 *   the pre-applied value, a duplicate `compileOptions` entry with the *same* `JavaVersion` cannot
 *   be detected.
 *
 * Also scans `src/main/kotlin` at build time and generates `@CrowApp` / `@CrowApplication` entry
 * points and a merged `AndroidManifest.xml` overlay.
 *
 * ```kotlin
 * plugins { id("build.crow.app") }
 * ```
 */
public class CrowAppPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        applyWithKotlinVersionProvider(project, ::detectProjectKotlinPluginVersion)
    }

    internal fun applyWithKotlinVersionProvider(
        project: Project,
        kotlinVersionProvider: (Project) -> String?,
    ) {
        val pinnedKotlinVersion = CrowToolchainConfig().kotlinVersion
        checkKotlinPluginVersionCompatibility(
            detectedVersion = kotlinVersionProvider(project),
            pinnedVersion = pinnedKotlinVersion,
        )
        project.plugins.withType(KotlinBasePlugin::class.java).configureEach {
            checkKotlinPluginVersionCompatibility(
                detectedVersion = pluginVersion,
                pinnedVersion = pinnedKotlinVersion,
            )
        }

        val loadedManifest: LoadedManifest? =
            try {
                val manifestFile = ManifestLoader.findManifestFile(project.projectDir)
                manifestFile?.let { ManifestLoader.loadFile(it) }
            } catch (e: ManifestParseException) {
                throw GradleException(
                    "Failed to parse Crow manifest in ${project.projectDir}: ${e.message}",
                    e,
                )
            } catch (e: ManifestValidationException) {
                throw GradleException(
                    "Invalid Crow manifest in ${project.projectDir}:\n${e.message}",
                    e,
                )
            }

        val crowGroup = project.providers.gradleProperty("crow.group").orElse("build.crow").get()
        val versionCodeOverride =
            project.providers
                .gradleProperty("crow.versionCode")
                .orNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { raw ->
                    raw.toIntOrNull()
                        ?: throw GradleException(
                            "Invalid -Pcrow.versionCode='$raw': expected a positive integer"
                        )
                }
        val versionNameOverride =
            project.providers
                .gradleProperty("crow.versionName")
                .orNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        val envLookup: (String) -> String? = { name ->
            project.providers.environmentVariable(name).orNull
        }
        val manifestPlan: CrowManifestGradlePlan? = loadedManifest?.let { loaded ->
            buildManifestGradlePlan(
                loaded = loaded,
                crowGroup = crowGroup,
                hasSiblingProject = { path -> project.rootProject.findProject(path) != null },
                versionCodeOverride = versionCodeOverride,
                versionNameOverride = versionNameOverride,
                envLookup = envLookup,
                expandConfig = false,
            )
        }

        val mediaExtension =
            project.extensions.create("crowMedia", CrowMediaManifestExtension::class.java)
        val systemExtension =
            project.extensions.create("crowSystem", CrowSystemManifestExtension::class.java)
        val splashExtension = project.objects.newInstance(CrowSplashManifestExtension::class.java)
        val extension =
            project.extensions.create(
                "crowApp",
                CrowAppExtension::class.java,
                mediaExtension,
                systemExtension,
                splashExtension,
            )

        if (manifestPlan != null) {
            // Leave manifest-owned properties unset during build.gradle.kts evaluation so any
            // duplicate assignment in build.gradle.kts is detected reliably in finalizeDsl.
            systemExtension.foregroundTypes.unsetConvention()
            extension.sourceDir.convention(project.layout.projectDirectory.dir("src/main/kotlin"))
            extension.permissions.unsetConvention()
            extension.configureIde.convention(true)
        } else {
            mediaExtension.backgroundAudio.convention(false)
            mediaExtension.pictureInPicture.convention(false)
            systemExtension.exactAlarms.convention(false)
            systemExtension.notificationListener.convention(false)
            systemExtension.assistant.convention(false)
            systemExtension.foregroundTypes.convention(emptyList())
            splashExtension.enabled.convention(false)
            extension.sourceDir.convention(project.layout.projectDirectory.dir("src/main/kotlin"))
            extension.theme.convention(CrowThemeResources.THEME)
            extension.background.convention(CrowThemeResources.DEFAULT_BACKGROUND)
            extension.supportsRtl.convention(true)
            extension.allowBackup.convention(false)
            extension.permissions.convention(emptyList())
            extension.configureIde.convention(true)
        }

        var routesAppliedByBuildScript = project.plugins.hasPlugin("build.crow.routes")
        var applyingRoutesFromManifest = false
        project.plugins.withId("build.crow.routes") {
            if (!applyingRoutesFromManifest) {
                routesAppliedByBuildScript = true
            }
        }

        if (manifestPlan != null) {
            if (!project.plugins.hasPlugin("com.android.application")) {
                project.plugins.apply("com.android.application")
            }
            if (manifestPlan.subsetSymbolFonts) {
                val symbolFontsScript = project.rootProject.file("gradle/symbol-fonts.gradle.kts")
                if (
                    symbolFontsScript.isFile && project.extensions.findByName("symbolFonts") == null
                ) {
                    project.apply(mapOf("from" to symbolFontsScript))
                }
            }
        }

        // Register com.android.application callbacks BEFORE applying crow.routes so CrowAppPlugin's
        // finalizeDsl always runs before RoutesPlugin's finalizeDsl.
        project.plugins.withId("com.android.application") {
            val androidDsl = project.extensions.getByType(ApplicationExtension::class.java)
            if (manifestPlan != null) {
                // Apply jvmTarget early so any conflicting compileOptions assignment in
                // build.gradle.kts overrides it and is caught once AGP finalizes CompileOptions.
                val javaVer = JavaVersion.toVersion(manifestPlan.jvmTarget)
                androidDsl.compileOptions.sourceCompatibility = javaVer
                androidDsl.compileOptions.targetCompatibility = javaVer
                (project.extensions.findByName("kotlin") as? KotlinBaseExtension)?.jvmToolchain(
                    manifestPlan.jvmTarget
                )
                // The app's code compiles under crow.jsonc's name, as crow-build compiles it:
                // Kotlin
                // mangles internal members with the module name, so the two APKs only match if it's
                // the same (checkBuildParity). Test compilations keep their own names; they reach
                // the
                // app's internals through its class files, which carry the main module name.
                project.tasks.withType(KotlinJvmCompile::class.java).configureEach {
                    if (!name.contains("UnitTest") && !name.contains("AndroidTest")) {
                        compilerOptions.moduleName.set(manifestPlan.kotlinModuleName)
                    }
                }

                // Enable R8 code + resource shrinking on release builds by default for manifest
                // apps; build.gradle.kts can still override these flags or append ProGuard files.
                androidDsl.buildTypes.getByName("release") {
                    isMinifyEnabled = true
                    isShrinkResources = true
                    proguardFiles(
                        androidDsl.getDefaultProguardFile("proguard-android-optimize.txt")
                    )
                }
            } else {
                // AGP defaults to Java 11, and Crow's inline functions are Java 17 bytecode. The
                // build script runs after this, so its own compileOptions still win.
                androidDsl.compileOptions.sourceCompatibility = MIN_JAVA_VERSION
                androidDsl.compileOptions.targetCompatibility = MIN_JAVA_VERSION
            }

            val components =
                project.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
            val mainManifest = project.layout.projectDirectory.file("src/main/AndroidManifest.xml")
            val mainResDir = project.layout.projectDirectory.dir("src/main/res")
            val rootDir = project.rootDir
            var compileOptionsVerified = false
            var releaseSigningActive = false

            val verifyReleaseSigning =
                if (manifestPlan != null) {
                    project.tasks.register(
                        VERIFY_RELEASE_SIGNING_TASK_NAME,
                        VerifyCrowReleaseSigningTask::class.java,
                    ) {
                        group = "verification"
                        description =
                            "Verifies release signing credentials and keystore file before packaging or bundling a release build."
                        outputs.upToDateWhen { false }
                    }
                } else {
                    null
                }
            val flavorVerifyReleaseSigning =
                LinkedHashMap<String, TaskProvider<VerifyCrowReleaseSigningTask>>()
            if (manifestPlan != null) {
                for (flavorPlan in manifestPlan.flavors) {
                    if (flavorPlan.signingEnvPrefix != null || flavorPlan.signing != null) {
                        val flavorCap = flavorPlan.name.replaceFirstChar { it.uppercaseChar() }
                        flavorVerifyReleaseSigning[flavorPlan.name] =
                            project.tasks.register(
                                "verifyCrow${flavorCap}ReleaseSigning",
                                VerifyCrowReleaseSigningTask::class.java,
                            ) {
                                group = "verification"
                                description =
                                    "Verifies release signing credentials and keystore file for flavor '${flavorPlan.name}'."
                                outputs.upToDateWhen { false }
                            }
                    }
                }
            }

            // Only from here on does AGP let the final compileOptions be read. An app with a
            // crow.jsonc has its own check below, which names that file.
            components.beforeVariants {
                if (manifestPlan != null) return@beforeVariants
                val target = androidDsl.compileOptions.targetCompatibility
                if (target < MIN_JAVA_VERSION) {
                    throw GradleException(
                        "Crow needs Java $MIN_JAVA_VERSION bytecode or newer, but " +
                            "android.compileOptions in ${project.buildFile.name} targets Java " +
                            "$target. Remove sourceCompatibility and targetCompatibility (Crow " +
                            "sets $MIN_JAVA_VERSION), or raise both to $MIN_JAVA_VERSION."
                    )
                }
            }
            components.finalizeDsl { dsl ->
                if (manifestPlan != null) {
                    applyManifestToAndroidDsl(
                        project = project,
                        plan = manifestPlan,
                        dsl = dsl,
                        extension = extension,
                        mediaExtension = mediaExtension,
                        systemExtension = systemExtension,
                        crowGroup = crowGroup,
                        routesAppliedByBuildScript = routesAppliedByBuildScript,
                    )
                    if (verifyReleaseSigning != null) {
                        releaseSigningActive =
                            configureReleaseSigning(
                                project = project,
                                dsl = dsl,
                                verifyTask = verifyReleaseSigning,
                                baseSigning = manifestPlan.signing,
                                flavors = manifestPlan.flavors,
                                flavorVerifyTasks = flavorVerifyReleaseSigning,
                            )
                    }
                } else {
                    wireCompilerPluginUnlessDeclared(project, crowGroup)
                    // As for manifest apps: crow-ui-test (Robolectric) needs the app's resources.
                    if (!dsl.testOptions.unitTests.isIncludeAndroidResources) {
                        dsl.testOptions.unitTests.isIncludeAndroidResources = true
                    }
                }

                if (extension.configureIde.get()) {
                    val isIdeSync =
                        System.getProperty("idea.sync.active") == "true" ||
                            System.getProperty("idea.active") == "true"
                    ensureCrowIdeConfig(rootDir, isIdeSync)
                }
                if (!mainManifest.asFile.exists()) {
                    val baseManifest =
                        project.layout.buildDirectory
                            .file("generated/crow/app/base/AndroidManifest.xml")
                            .get()
                            .asFile
                    baseManifest.parentFile.mkdirs()
                    val stub =
                        """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android" />
"""
                    if (!baseManifest.isFile || baseManifest.readText() != stub) {
                        baseManifest.writeText(stub)
                    }
                    dsl.sourceSets.getByName("main").manifest.srcFile(baseManifest)
                }
            }
            components.onVariants(components.selector().all()) { variant ->
                if (manifestPlan != null && !compileOptionsVerified) {
                    compileOptionsVerified = true
                    val expectedJavaVer = JavaVersion.toVersion(manifestPlan.jvmTarget)
                    val actualSource = androidDsl.compileOptions.sourceCompatibility
                    val actualTarget = androidDsl.compileOptions.targetCompatibility
                    if (actualSource != expectedJavaVer || actualTarget != expectedJavaVer) {
                        throw GradleException(
                            formatManifestGradleConflicts(
                                manifestFileName = manifestPlan.manifestFileName,
                                buildFileName = project.buildFile.name,
                                conflicts =
                                    listOf(
                                        ManifestGradleConflict(
                                            "jvmTarget",
                                            "crow.jvmTarget",
                                            "android.compileOptions",
                                        )
                                    ),
                            )
                        )
                    }
                }

                val cap = variant.name.replaceFirstChar { it.uppercaseChar() }
                val activeFlavorName = variant.productFlavors.firstOrNull()?.second
                val flavorPlan =
                    manifestPlan?.flavors?.firstOrNull { it.name == activeFlavorName }
                val flavorResDir =
                    activeFlavorName?.let { fname ->
                        project.layout.projectDirectory
                            .dir("src/$fname/res")
                            .takeIf { it.asFile.isDirectory }
                    }
                val verifyTaskForVariant =
                    activeFlavorName?.let { flavorVerifyReleaseSigning[it] } ?: verifyReleaseSigning
                if (
                    releaseSigningActive &&
                        verifyTaskForVariant != null &&
                        variant.buildType == "release"
                ) {
                    val guardedTasks = releaseSigningGuardedTaskNames(cap)
                    project.tasks
                        .matching { it.name in guardedTasks }
                        .configureEach {
                            dependsOn(verifyTaskForVariant)
                        }
                }
                if (manifestPlan != null) {
                    val resolvedForVariant =
                        flavorPlan?.resolvedManifest
                            ?: manifestPlan.manifest.resolveFlavor(
                                flavorName = null,
                                versionCodeOverride = manifestPlan.versionCodeOverride,
                                versionNameOverride = manifestPlan.versionNameOverride,
                                envLookup = envLookup,
                                includeReleaseSigning = false,
                                expandConfig = false,
                            )
                    val isDebugVariant = variant.buildType != "release"
                    val configPkg =
                        resolvedForVariant.manifest.packageName.ifBlank {
                            resolvedForVariant.applicationId
                        }
                    val encodedEntries =
                        resolvedForVariant.config.entries.map { (k, v) ->
                            encodeRawConfigEntry(k, v)
                        }
                    val referencedVars = LinkedHashSet<String>()
                    for (value in resolvedForVariant.config.values) {
                        if (value is ConfigValue.StringValue) {
                            referencedVars += ManifestEnvExpander.referencedVariables(value.value)
                        }
                    }
                    val genConfig =
                        project.tasks.register(
                            "generateCrowConfig$cap",
                            GenerateCrowConfigKotlin::class.java,
                        ) {
                            group = "build"
                            description = "Generates typed CrowConfig object from crow.jsonc ($cap)"
                            packageName.set(configPkg)
                            applicationId.set(resolvedForVariant.applicationId)
                            versionName.set(resolvedForVariant.versionName)
                            versionCode.set(resolvedForVariant.versionCode)
                            flavorName.set(resolvedForVariant.flavorName)
                            debugBuild.set(isDebugVariant)
                            rawConfigEntries.set(encodedEntries)
                            for (varName in referencedVars) {
                                envValues.put(
                                    varName,
                                    project.providers.environmentVariable(varName).orElse(""),
                                )
                            }
                            outputDir.set(
                                project.layout.buildDirectory.dir(
                                    "generated/crow/config/${variant.name}/kotlin"
                                )
                            )
                        }
                    variant.sources.kotlin?.addGeneratedSourceDirectory(
                        genConfig,
                        GenerateCrowConfigKotlin::outputDir,
                    )
                }
                val genKotlin =
                    project.tasks.register(
                        "generateCrowApp${cap}Kotlin",
                        GenerateCrowAppKotlin::class.java,
                    ) {
                        group = "build"
                        description =
                            "Generates CrowActivity and CrowApplication subclasses for @CrowApp/@CrowApplication ($cap)"
                        sourceDir.set(extension.sourceDir)
                        packageName.set(extension.packageName.orElse(variant.namespace))
                        applicationName.set(extension.applicationName)
                        accessor.set(extension.accessor)
                        if (mainManifest.asFile.exists()) {
                            sourceManifest.set(mainManifest)
                        }
                        outputDir.set(
                            project.layout.buildDirectory.dir(
                                "generated/crow/app/${variant.name}/kotlin"
                            )
                        )
                    }
                val variantAndroid = flavorPlan?.resolvedManifest?.manifest?.android
                val effectiveAndroid = variantAndroid ?: manifestPlan?.manifest?.android
                val variantShortcuts = effectiveAndroid?.shortcuts.orEmpty()
                val variantShares = effectiveAndroid?.shares
                val variantHasShortcutsXml =
                    variantShortcuts.isNotEmpty() ||
                        (variantShares?.directShare?.isNotEmpty() == true)
                val genManifest =
                    project.tasks.register(
                        "generateCrowApp${cap}Manifest",
                        GenerateCrowAppManifest::class.java,
                    ) {
                        group = "build"
                        description =
                            "Generates the AndroidManifest.xml overlay for @CrowApp/@CrowApplication ($cap)"
                        sourceDir.set(extension.sourceDir)
                        packageName.set(extension.packageName.orElse(variant.namespace))
                        applicationName.set(extension.applicationName)
                        accessor.set(extension.accessor)
                        if (variantAndroid != null) {
                            variantAndroid.label?.let { label.set(it) } ?: label.set(extension.label)
                            theme.set(variantAndroid.theme)
                            variantAndroid.icon?.let { icon.set(it) } ?: icon.set(extension.icon)
                            variantAndroid.roundIcon?.let { roundIcon.set(it) }
                                ?: roundIcon.set(extension.roundIcon)
                            permissions.set(variantAndroid.permissions)
                        } else {
                            label.set(extension.label)
                            theme.set(extension.theme)
                            icon.set(extension.icon)
                            roundIcon.set(extension.roundIcon)
                            permissions.set(extension.permissions)
                        }
                        supportsRtl.set(extension.supportsRtl)
                        allowBackup.set(extension.allowBackup)
                        backupRules.set(manifestPlan?.backup != null)
                        mediaBackgroundAudio.set(mediaExtension.backgroundAudio)
                        mediaPictureInPicture.set(mediaExtension.pictureInPicture)
                        runtimeLibraries.set(
                            variant.runtimeConfiguration.incoming.resolutionResult.rootComponent
                                .map(::runtimeLibraryNames)
                        )
                        systemExactAlarms.set(systemExtension.exactAlarms)
                        systemNotificationListener.set(systemExtension.notificationListener)
                        systemAssistant.set(systemExtension.assistant)
                        systemForegroundTypes.set(systemExtension.foregroundTypes)
                        systemSpecialUseReason.set(systemExtension.specialUseReason)
                        deepLinks.set(effectiveAndroid?.deepLinks.orEmpty())
                        hasShortcuts.set(variantHasShortcutsXml)
                        usesCrowJsonc.set(manifestPlan != null)
                        sharesEnabled.set(variantShares != null)
                        sharesMimeTypes.set(variantShares?.mimeTypes.orEmpty())
                        sharesMultipleMimeTypes.set(variantShares?.multipleMimeTypes.orEmpty())
                        sharesDirectShare.set(variantShares?.directShare.orEmpty())
                        queryLauncherApps.set(effectiveAndroid?.queryLauncherApps ?: false)
                        if (mainManifest.asFile.exists()) {
                            sourceManifest.set(mainManifest)
                        }
                        if (flavorResDir != null) {
                            resDir.set(flavorResDir)
                            if (mainResDir.asFile.exists()) {
                                fallbackResDir.set(mainResDir)
                            }
                        } else if (mainResDir.asFile.exists()) {
                            resDir.set(mainResDir)
                        }
                        outputFile.set(
                            project.layout.buildDirectory.file(
                                "generated/crow/app/${variant.name}/AndroidManifest.xml"
                            )
                        )
                    }
                val genTheme =
                    project.tasks.register(
                        "generateCrowApp${cap}ThemeResources",
                        GenerateCrowThemeResources::class.java,
                    ) {
                        group = "build"
                        description = "Generates Crow.Theme (window and splash) resources ($cap)"
                        if (variantAndroid != null) {
                            theme.set(variantAndroid.theme)
                            background.set(variantAndroid.background)
                            variantAndroid.backgroundDark?.let { backgroundDark.set(it) }
                                ?: backgroundDark.set(extension.backgroundDark)
                            splashEnabled.set(variantAndroid.splash != null)
                            variantAndroid.splash?.icon?.let { splashIcon.set(it) }
                            variantAndroid.splash?.iconBackground?.let {
                                splashIconBackground.set(it)
                            }
                            variantAndroid.icon?.let { appIcon.set(it) }
                                ?: appIcon.set(extension.icon)
                        } else {
                            theme.set(extension.theme)
                            background.set(extension.background)
                            backgroundDark.set(extension.backgroundDark)
                            splashEnabled.set(extension.splash.enabled)
                            splashIcon.set(extension.splash.icon)
                            splashIconBackground.set(extension.splash.iconBackground)
                            appIcon.set(extension.icon)
                        }
                        if (flavorResDir != null) {
                            resDir.set(flavorResDir)
                            if (mainResDir.asFile.exists()) {
                                fallbackResDir.set(mainResDir)
                            }
                        } else if (mainResDir.asFile.exists()) {
                            resDir.set(mainResDir)
                        }
                        outputDir.set(
                            project.layout.buildDirectory.dir(
                                "generated/crow/app/${variant.name}/res"
                            )
                        )
                    }
                variant.sources.res?.addGeneratedSourceDirectory(
                    genTheme,
                    GenerateCrowThemeResources::outputDir,
                )
                manifestPlan?.backup?.let { backup ->
                    val genBackup =
                        project.tasks.register(
                            "generateCrowApp${cap}BackupResources",
                            GenerateCrowBackupResources::class.java,
                        ) {
                            group = "build"
                            description =
                                "Generates the backup rules from crow.jsonc android.backup ($cap)"
                            exclude.set(backup.exclude)
                            excludeFromCloud.set(backup.excludeFromCloud)
                            outputDir.set(
                                project.layout.buildDirectory.dir(
                                    "generated/crow/app/${variant.name}/backup-res"
                                )
                            )
                        }
                    variant.sources.res?.addGeneratedSourceDirectory(
                        genBackup,
                        GenerateCrowBackupResources::outputDir,
                    )
                }
                val genAssistant =
                    project.tasks.register(
                        "generateCrowApp${cap}AssistantResources",
                        GenerateCrowAssistantResources::class.java,
                    ) {
                        group = "build"
                        description =
                            "Generates @xml/crow_voice_interaction when android.system.assistant is enabled ($cap)"
                        assistantEnabled.set(systemExtension.assistant)
                        outputDir.set(
                            project.layout.buildDirectory.dir(
                                "generated/crow/app/${variant.name}/assistant-res"
                            )
                        )
                    }
                variant.sources.res?.addGeneratedSourceDirectory(
                    genAssistant,
                    GenerateCrowAssistantResources::outputDir,
                )
                if (variantHasShortcutsXml) {
                    val genShortcuts =
                        project.tasks.register(
                            "generateCrowApp${cap}ShortcutsResources",
                            GenerateCrowShortcutsResources::class.java,
                        ) {
                            group = "build"
                            description =
                                "Generates @xml/crow_shortcuts and shortcut strings from crow.jsonc ($cap)"
                            sourceDir.set(extension.sourceDir)
                            packageName.set(extension.packageName.orElse(variant.namespace))
                            applicationId.set(variant.applicationId)
                            applicationName.set(extension.applicationName)
                            accessor.set(extension.accessor)
                            shortcutsJson.set(encodeShortcutsPayload(variantShortcuts))
                            sharesMimeTypes.set(variantShares?.mimeTypes.orEmpty())
                            sharesDirectShare.set(variantShares?.directShare.orEmpty())
                            outputDir.set(
                                project.layout.buildDirectory.dir(
                                    "generated/crow/app/${variant.name}/shortcuts-res"
                                )
                            )
                        }
                    variant.sources.res?.addGeneratedSourceDirectory(
                        genShortcuts,
                        GenerateCrowShortcutsResources::outputDir,
                    )
                }
                variant.sources.kotlin?.addGeneratedSourceDirectory(
                    genKotlin,
                    GenerateCrowAppKotlin::outputDir,
                )
                variant.sources.manifests.addGeneratedManifestFile(
                    genManifest,
                    GenerateCrowAppManifest::outputFile,
                )
            }
        }

        project.tasks.register("crowLint", CrowLintTask::class.java) {
            group = "verification"
            description =
                "Runs Crow architecture and code-health lint checks (CL1001–CL1004) over project Kotlin sources."
            projectRootDir.set(project.layout.projectDirectory)
            if (loadedManifest != null) {
                manifestFile.set(loadedManifest.file)
            }
            flavor.set(
                project.providers
                    .gradleProperty("crow.lint.flavor")
                    .map { it.trim() }
                    .map { it.ifEmpty { "" } }
            )
            sourceDirs.set(
                project.provider {
                    val dirs = ArrayList<File>()
                    val mainDir = extension.sourceDir.asFile.get()
                    if (mainDir.isDirectory) dirs += mainDir
                    manifestPlan?.routesDir?.let { rd ->
                        val f = project.file(rd)
                        if (f.isDirectory) dirs += f
                    }
                    dirs.distinctBy { it.canonicalPath }
                }
            )
            rootPackage.set(
                extension.packageName.orElse(
                    project.provider { manifestPlan?.namespace }
                )
            )
            maxLines.set(
                project.providers
                    .gradleProperty("crow.lint.maxLines")
                    .map { raw ->
                        raw.trim().toIntOrNull()?.takeIf { it > 0 }
                            ?: throw GradleException(
                                "Invalid -Pcrow.lint.maxLines='$raw': must be a positive integer"
                            )
                    }
                    .orElse(LintOptions.DEFAULT_MAX_LINES)
            )
            strict.set(
                project.providers
                    .gradleProperty("crow.lint.strict")
                    .map { it.toBoolean() }
                    .orElse(false)
            )
        }

        if (
            manifestPlan != null &&
                manifestPlan.routesEnabled &&
                !project.plugins.hasPlugin("build.crow.routes")
        ) {
            applyingRoutesFromManifest = true
            try {
                project.plugins.apply("build.crow.routes")
            } finally {
                applyingRoutesFromManifest = false
            }
            val routesExt = project.extensions.getByType(RoutesExtension::class.java)
            // Clear RoutesPlugin's defaults for fields owned by crow.jsonc so any build.gradle.kts
            // assignment (even with the same value) makes isPresent == true in finalizeDsl.
            if (manifestPlan.routesDir != null) {
                routesExt.routesDir.unsetConvention()
            }
            if (manifestPlan.routesPackageName != null) {
                routesExt.packageName.unsetConvention()
            }
        }
    }

    private fun applyManifestToAndroidDsl(
        project: Project,
        plan: CrowManifestGradlePlan,
        dsl: ApplicationExtension,
        extension: CrowAppExtension,
        mediaExtension: CrowMediaManifestExtension,
        systemExtension: CrowSystemManifestExtension,
        crowGroup: String,
        routesAppliedByBuildScript: Boolean,
    ) {
        val mainDepCoords =
            collectDeclaredDependencyCoordinates(
                project = project,
                configNames = listOf("implementation", "api", "compileOnly", "runtimeOnly"),
                crowGroup = crowGroup,
            )
        val testDepCoords =
            collectDeclaredDependencyCoordinates(
                project = project,
                configNames = listOf("testImplementation", "testCompileOnly", "testRuntimeOnly"),
                crowGroup = crowGroup,
            )
        val compilerPluginAlreadySet =
            project.configurations
                .filter { it.name.startsWith("kotlinCompilerPluginClasspath") }
                .any { cfg -> cfg.dependencies.any { it.name == "crow-compiler" } }

        val routesExt = project.extensions.findByType(RoutesExtension::class.java)
        val routesDirSet =
            routesExt != null && plan.routesDir != null && routesExt.routesDir.isPresent
        val routesPkgSet =
            routesExt != null && plan.routesPackageName != null && routesExt.packageName.isPresent

        val symbolFontsExt = project.extensions.findByName("symbolFonts")
        val symbolFontsKeepSet = readSymbolFontsKeptSymbols(symbolFontsExt).isNotEmpty()

        val snapshot =
            GradleBuildScriptSnapshot(
                buildFileName = project.buildFile.name,
                namespace = dsl.namespace,
                applicationId = dsl.defaultConfig.applicationId,
                compileSdkSet =
                    dsl.compileSdk != null ||
                        dsl.compileSdkPreview != null ||
                        dsl.compileSdkMinor != null,
                minSdkSet = dsl.defaultConfig.minSdk != null,
                targetSdkSet =
                    dsl.defaultConfig.targetSdk != null ||
                        dsl.defaultConfig.targetSdkPreview != null,
                versionCode = dsl.defaultConfig.versionCode,
                versionName = dsl.defaultConfig.versionName,
                crowAppPackageNameSet = extension.packageName.isPresent,
                crowAppPermissionsSet = extension.permissions.isPresent,
                crowAppLabelSet = extension.label.isPresent,
                crowAppThemeSet = extension.theme.isPresent,
                crowAppBackgroundSet = extension.background.isPresent,
                crowAppBackgroundDarkSet = extension.backgroundDark.isPresent,
                crowAppSplashSet = extension.splash.enabled.isPresent,
                crowAppSplashIconSet = extension.splash.icon.isPresent,
                crowAppSplashIconBackgroundSet = extension.splash.iconBackground.isPresent,
                crowAppIconSet = extension.icon.isPresent,
                crowAppRoundIconSet = extension.roundIcon.isPresent,
                crowAppSupportsRtlSet = extension.supportsRtl.isPresent,
                crowAppAllowBackupSet = extension.allowBackup.isPresent,
                crowMediaBackgroundAudioSet = mediaExtension.backgroundAudio.isPresent,
                crowMediaPictureInPictureSet = mediaExtension.pictureInPicture.isPresent,
                crowSystemExactAlarmsSet = systemExtension.exactAlarms.isPresent,
                crowSystemNotificationListenerSet = systemExtension.notificationListener.isPresent,
                crowSystemAssistantSet = systemExtension.assistant.isPresent,
                crowSystemForegroundTypesSet = systemExtension.foregroundTypes.isPresent,
                crowSystemSpecialUseReasonSet = systemExtension.specialUseReason.isPresent,
                routesPluginAppliedInBuildScript = routesAppliedByBuildScript,
                routesDirSet = routesDirSet,
                routesPackageSet = routesPkgSet,
                compilerPluginConfiguredInBuildScript = compilerPluginAlreadySet,
                declaredMainDependencyCoordinates = mainDepCoords,
                declaredTestDependencyCoordinates = testDepCoords,
                symbolFontsKeepSet = symbolFontsKeepSet,
                productFlavorsDeclared = dsl.productFlavors.names.toSet(),
                flavorDimensionsDeclared = dsl.flavorDimensions.toSet(),
            )

        checkNoManifestGradleConflicts(plan, snapshot)

        // 1. AGP Android identity & SDK configuration
        dsl.namespace = plan.namespace
        if (plan.compileSdkMinor > 0) {
            dsl.compileSdk {
                version =
                    release(plan.compileSdk) {
                        minorApiLevel = plan.compileSdkMinor
                    }
            }
        } else {
            dsl.compileSdk = plan.compileSdk
        }
        dsl.defaultConfig.applicationId = plan.applicationId
        dsl.defaultConfig.minSdk = plan.minSdk
        dsl.defaultConfig.targetSdk = plan.targetSdk
        dsl.defaultConfig.versionCode = plan.versionCode
        dsl.defaultConfig.versionName = plan.versionName

        if (!dsl.testOptions.unitTests.isIncludeAndroidResources) {
            dsl.testOptions.unitTests.isIncludeAndroidResources = true
        }
        if (plan.proguardFiles.isNotEmpty()) {
            val releaseType = dsl.buildTypes.getByName("release")
            releaseType.proguardFiles(*plan.proguardFiles.map { project.file(it) }.toTypedArray())
        }

        // 1b. Product flavors (single dimension "crow")
        val allProjectDirs =
            project.rootProject.allprojects.associate { it.projectDir.canonicalFile to it.path }
        if (plan.flavors.isNotEmpty()) {
            if ("crow" !in dsl.flavorDimensions) {
                dsl.flavorDimensions += "crow"
            }
            for (flavorPlan in plan.flavors) {
                dsl.productFlavors.maybeCreate(flavorPlan.name).apply {
                    dimension = "crow"
                    if (flavorPlan.isDefault) {
                        isDefault = true
                    }
                    flavorPlan.applicationId?.let { applicationId = it }
                    flavorPlan.applicationIdSuffix?.let { applicationIdSuffix = it }
                    flavorPlan.versionNameSuffix?.let { versionNameSuffix = it }
                    flavorPlan.minSdk?.let { minSdk = it }
                    flavorPlan.targetSdk?.let { targetSdk = it }
                    if (flavorPlan.proguardFiles.isNotEmpty()) {
                        proguardFiles(
                            *flavorPlan.proguardFiles.map { project.file(it) }.toTypedArray()
                        )
                    }
                }
                val flavorKotlinDir = project.file("src/${flavorPlan.name}/kotlin")
                val flavorResDir = project.file("src/${flavorPlan.name}/res")
                val flavorAssetsDir = project.file("src/${flavorPlan.name}/assets")
                val sourceSet = dsl.sourceSets.maybeCreate(flavorPlan.name)
                if (flavorKotlinDir.isDirectory) {
                    sourceSet.kotlin.directories.add("src/${flavorPlan.name}/kotlin")
                }
                if (flavorResDir.isDirectory) {
                    sourceSet.res.directories.add("src/${flavorPlan.name}/res")
                }
                if (flavorAssetsDir.isDirectory) {
                    sourceSet.assets.directories.add("src/${flavorPlan.name}/assets")
                }
                if (flavorPlan.implementationDependencies.isNotEmpty()) {
                    val cfgName = "${flavorPlan.name}Implementation"
                    if (project.configurations.findByName(cfgName) == null) {
                        throw GradleException(
                            "Flavor '${flavorPlan.name}' declares dependencies in " +
                                "${plan.manifestFileName}, but Gradle configuration '$cfgName' " +
                                "was not created by AGP."
                        )
                    }
                    addResolvedDependencies(
                        project,
                        cfgName,
                        flavorPlan.implementationDependencies,
                        allProjectDirs,
                        plan.manifestFileName,
                    )
                }
            }
        }

        // 2. CrowApp / CrowMedia manifest overlay properties
        extension.permissions.convention(plan.permissions)
        plan.label?.let { extension.label.convention(it) }
        extension.theme.convention(plan.theme)
        extension.background.convention(plan.background)
        plan.backgroundDark?.let { extension.backgroundDark.convention(it) }
        extension.splash.enabled.convention(plan.splash != null)
        plan.splash?.icon?.let { extension.splash.icon.convention(it) }
        plan.splash?.iconBackground?.let { extension.splash.iconBackground.convention(it) }
        plan.icon?.let { extension.icon.convention(it) }
        plan.roundIcon?.let { extension.roundIcon.convention(it) }
        extension.supportsRtl.convention(plan.supportsRtl)
        extension.allowBackup.convention(plan.allowBackup)
        mediaExtension.backgroundAudio.convention(plan.mediaBackgroundAudio)
        mediaExtension.pictureInPicture.convention(plan.mediaPictureInPicture)
        systemExtension.exactAlarms.convention(plan.systemExactAlarms)
        systemExtension.notificationListener.convention(plan.systemNotificationListener)
        systemExtension.assistant.convention(plan.systemAssistant)
        systemExtension.foregroundTypes.convention(plan.systemForegroundTypes)
        plan.systemForegroundSpecialUseReason?.let {
            systemExtension.specialUseReason.convention(it)
        }

        // 3. Routes configuration (locked after applying from manifest)
        if (plan.routesEnabled && routesExt != null) {
            plan.routesDir?.let {
                routesExt.routesDir.set(project.layout.projectDirectory.dir(it))
                routesExt.routesDir.disallowChanges()
            }
            plan.routesPackageName?.let {
                routesExt.packageName.set(it)
                routesExt.packageName.disallowChanges()
            }
        }

        // 4. Material Symbols keep rules
        if (plan.symbolKeep.isNotEmpty()) {
            for (warning in SymbolKeepChecker.check(plan.symbolKeep)) {
                project.logger.warn("warning: ${warning.message}")
            }
            if (symbolFontsExt != null) {
                addSymbolFontsKeep(symbolFontsExt, plan.symbolKeep)
            }
        }

        // 5. Dependencies & testDependencies
        addResolvedDependencies(
            project,
            "implementation",
            plan.implementationDependencies,
            allProjectDirs,
            plan.manifestFileName,
        )
        addResolvedDependencies(
            project,
            "testImplementation",
            plan.testDependencies,
            allProjectDirs,
            plan.manifestFileName,
        )
        if (plan.testDependencies.isNotEmpty()) {
            val kotlinTestCoord = "org.jetbrains.kotlin:kotlin-test-junit"
            val hasKotlinTest =
                plan.testDependencies.any { it.coordinate == kotlinTestCoord } ||
                    kotlinTestCoord in testDepCoords
            if (!hasKotlinTest) {
                project.dependencies.add(
                    "testImplementation",
                    "$kotlinTestCoord:${plan.kotlinVersion}",
                )
            }
        }

        // 6. Crow K2 compiler plugin
        project.configurations
            .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
            .configureEach {
                when (val cp = plan.compilerPlugin) {
                    is ResolvedCompilerPlugin.SiblingProject -> {
                        dependencies.add(
                            project.dependencies.project(mapOf("path" to cp.projectPath))
                        )
                    }
                    is ResolvedCompilerPlugin.External -> {
                        dependencies.add(project.dependencies.create(cp.notation))
                    }
                }
            }
    }

    /**
     * Without a manifest the app still needs Crow's K2 compiler plugin, or `@Ui` and `@Inject` code
     * compiles without Crow's lowering: wires `crow-compiler` at this plugin's own version (or the
     * sibling `:crow-compiler` project in Crow's own build) into every
     * `kotlinCompilerPluginClasspath*` configuration. A build that declares its own `crow-compiler`
     * there keeps it.
     */
    private fun wireCompilerPluginUnlessDeclared(project: Project, crowGroup: String) {
        val notation: Any =
            if (project.rootProject.findProject(":crow-compiler") != null) {
                project.dependencies.project(mapOf("path" to ":crow-compiler"))
            } else {
                "$crowGroup:crow-compiler:${crow.codegen.CrowVersion.CURRENT}"
            }
        project.configurations
            .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
            .configureEach {
                // At resolution, after every build script and plugin had its say: the variant
                // configurations of AGP's built-in Kotlin may not exist yet when the DSL is final.
                withDependencies {
                    if (none { it.name == "crow-compiler" }) {
                        add(project.dependencies.create(notation))
                    }
                }
            }
    }

    private fun configureReleaseSigning(
        project: Project,
        dsl: ApplicationExtension,
        verifyTask: TaskProvider<VerifyCrowReleaseSigningTask>,
        baseSigning: AndroidSigningConfig? = null,
        flavors: List<ResolvedFlavorGradlePlan> = emptyList(),
        flavorVerifyTasks: Map<String, TaskProvider<VerifyCrowReleaseSigningTask>> = emptyMap(),
    ): Boolean {
        val releaseBuildType = dsl.buildTypes.getByName("release")
        if (releaseBuildType.signingConfig != null) {
            // Build script explicitly set android.buildTypes.release.signingConfig — stay out.
            return false
        }

        val envLookup: (String) -> String? = { envName ->
            project.providers.environmentVariable(envName).orNull
        }
        val propsFile = project.layout.projectDirectory.file(KEYSTORE_PROPERTIES_FILE)
        val propsText = project.providers.fileContents(propsFile).asText.orNull
        val resolution =
            resolveReleaseSigning(
                projectPath = project.path,
                projectDir = project.projectDir,
                envLookup = envLookup,
                propertiesText = propsText,
                manifestSigning = baseSigning,
            )
        val hasPerFlavorSigning = flavorVerifyTasks.isNotEmpty()
        var baseSigningConfig: com.android.build.api.dsl.ApkSigningConfig? = null
        when (resolution) {
            is ReleaseSigningResolution.Configured -> {
                val signing = dsl.signingConfigs.maybeCreate(CROW_RELEASE_SIGNING_CONFIG_NAME)
                signing.storeFile = resolution.storeFile
                signing.storePassword = resolution.storePassword
                signing.keyAlias = resolution.keyAlias
                signing.keyPassword = resolution.keyPassword
                baseSigningConfig = signing
                // In AGP, `buildType.signingConfig` takes precedence over `productFlavor.signingConfig`.
                // When any flavor defines its own signing override, assign signing per-flavor instead
                // of on `releaseBuildType` so flavor overrides are never silently clobbered by base
                // signing (debug builds still use AGP's default `debug` buildType signingConfig).
                if (!hasPerFlavorSigning) {
                    releaseBuildType.signingConfig = signing
                }

                verifyTask.configure {
                    failureMessage.set(null as String?)
                    keystoreFilePath.set(resolution.storeFile.absolutePath)
                }
            }
            is ReleaseSigningResolution.Missing -> {
                verifyTask.configure {
                    failureMessage.set(resolution.errorMessage)
                    keystoreFilePath.set(null as String?)
                }
            }
        }
        // Per-flavor release signing override when `flavors.<name>.android.signingEnvPrefix` or
        // `flavors.<name>.android.signing` is set. Each such flavor gets its own verification task
        // so building that flavor never fails just because base signing credentials are absent.
        for (flavorPlan in flavors) {
            val flavorVerifyTask = flavorVerifyTasks[flavorPlan.name]
            if (flavorVerifyTask == null) {
                if (hasPerFlavorSigning && baseSigningConfig != null) {
                    dsl.productFlavors.findByName(flavorPlan.name)?.signingConfig = baseSigningConfig
                }
                continue
            }
            val prefix = flavorPlan.signingEnvPrefix ?: "CROW_RELEASE"
            val flavorPropsFileName = "keystore.${flavorPlan.name}.properties"
            val flavorPropsFile = project.layout.projectDirectory.file(flavorPropsFileName)
            val flavorPropsText = project.providers.fileContents(flavorPropsFile).asText.orNull
            val flavorRes =
                resolveReleaseSigning(
                    projectPath = "${project.path} (flavor '${flavorPlan.name}')",
                    projectDir = project.projectDir,
                    envLookup = envLookup,
                    propertiesText = flavorPropsText,
                    envPrefix = prefix,
                    propertiesFileName = flavorPropsFileName,
                    manifestSigning = flavorPlan.signing ?: baseSigning,
                )
            when (flavorRes) {
                is ReleaseSigningResolution.Configured -> {
                    val cfgName =
                        "${CROW_RELEASE_SIGNING_CONFIG_NAME}${flavorPlan.name.replaceFirstChar { it.uppercaseChar() }}"
                    val signing = dsl.signingConfigs.maybeCreate(cfgName)
                    signing.storeFile = flavorRes.storeFile
                    signing.storePassword = flavorRes.storePassword
                    signing.keyAlias = flavorRes.keyAlias
                    signing.keyPassword = flavorRes.keyPassword
                    dsl.productFlavors.findByName(flavorPlan.name)?.signingConfig = signing
                    flavorVerifyTask.configure {
                        failureMessage.set(null as String?)
                        keystoreFilePath.set(flavorRes.storeFile.absolutePath)
                    }
                }
                is ReleaseSigningResolution.Missing -> {
                    flavorVerifyTask.configure {
                        failureMessage.set(flavorRes.errorMessage)
                        keystoreFilePath.set(null as String?)
                    }
                }
            }
        }
        return true
    }

    private fun collectDeclaredDependencyCoordinates(
        project: Project,
        configNames: List<String>,
        crowGroup: String,
    ): Set<String> {
        val coords = HashSet<String>()
        for (cfgName in configNames) {
            val cfg = project.configurations.findByName(cfgName) ?: continue
            for (dep in cfg.dependencies) {
                when (dep) {
                    is ProjectDependency -> {
                        val projectName = dep.path.substringAfterLast(':')
                        coords += normalizeGradleDependencyCoordinate(null, projectName, crowGroup)
                    }
                    is ExternalModuleDependency -> {
                        coords +=
                            normalizeGradleDependencyCoordinate(dep.group, dep.name, crowGroup)
                    }
                    else -> {
                        coords +=
                            normalizeGradleDependencyCoordinate(dep.group, dep.name, crowGroup)
                    }
                }
            }
        }
        return coords
    }

    private fun addResolvedDependencies(
        project: Project,
        configurationName: String,
        deps: List<ResolvedGradleDependency>,
        allProjectDirs: Map<java.io.File, String>,
        manifestFileName: String,
    ) {
        val addedBoms = HashSet<String>()
        for (dep in deps) {
            val gradleDep =
                when (dep) {
                    is ResolvedGradleDependency.SiblingProject -> {
                        project.dependencies.project(mapOf("path" to dep.projectPath))
                    }
                    is ResolvedGradleDependency.BomManaged -> {
                        if (addedBoms.add(dep.bomCoordinate)) {
                            project.dependencies.add(
                                configurationName,
                                project.dependencies.platform(dep.bomCoordinate),
                            )
                        }
                        project.dependencies.create(dep.coordinate)
                    }
                    is ResolvedGradleDependency.External -> {
                        project.dependencies.create(dep.notation)
                    }
                    is ResolvedGradleDependency.LocalProjectPath -> {
                        val siblingPath =
                            resolveLocalProjectPath(project.projectDir, dep.path, allProjectDirs)
                                ?: throw GradleException(
                                    "Local path dependency '${dep.coordinate}' (path = '${dep.path}') in $manifestFileName " +
                                        "does not match any Gradle project in settings.gradle.kts."
                                )
                        project.dependencies.project(mapOf("path" to siblingPath))
                    }
                }
            if (dep.excludes.isNotEmpty() && gradleDep is ModuleDependency) {
                for (ex in dep.excludes) {
                    val parts = ex.split(':')
                    val map = LinkedHashMap<String, String>()
                    if (parts.isNotEmpty() && parts[0].isNotBlank()) map["group"] = parts[0]
                    if (parts.size > 1 && parts[1].isNotBlank()) map["module"] = parts[1]
                    if (map.isNotEmpty()) gradleDep.exclude(map)
                }
            }
            project.dependencies.add(configurationName, gradleDep)
        }
    }

    private fun readSymbolFontsKeptSymbols(symbolFontsExt: Any?): List<String> {
        if (symbolFontsExt == null) return emptyList()
        return runCatching {
                val prop =
                    symbolFontsExt.javaClass.getMethod("getKeptSymbols").invoke(symbolFontsExt)
                        as? ListProperty<*>
                prop?.orNull?.map { it.toString() }.orEmpty()
            }
            .getOrDefault(emptyList())
    }

    private fun addSymbolFontsKeep(symbolFontsExt: Any, entries: List<String>) {
        @Suppress("UNCHECKED_CAST") // SymbolFontsExtension.keptSymbols is ListProperty<String>.
        val prop =
            symbolFontsExt.javaClass.getMethod("getKeptSymbols").invoke(symbolFontsExt)
                as ListProperty<String>
        prop.addAll(entries)
    }
}

private fun detectProjectKotlinPluginVersion(project: Project): String? {
    project.plugins
        .withType(KotlinBasePlugin::class.java)
        .firstOrNull()
        ?.pluginVersion
        ?.takeIf { it.isNotBlank() }
        ?.let {
            return it
        }
    return runCatching { project.getKotlinPluginVersion() }.getOrNull()?.takeIf { it.isNotBlank() }
}

/**
 * Media manifest contributor DSL for `crow.app` (`crowMedia { backgroundAudio = true;
 * pictureInPicture = true }`).
 */
public abstract class CrowMediaManifestExtension {
    /**
     * Emits `FOREGROUND_SERVICE_MEDIA_PLAYBACK` and `crow.media.CrowMediaSessionService`. Defaults
     * to `false`.
     */
    public abstract val backgroundAudio: Property<Boolean>

    /**
     * Emits `android:supportsPictureInPicture="true"` on the generated Activity. Defaults to
     * `false`.
     */
    public abstract val pictureInPicture: Property<Boolean>
}

/**
 * System manifest contributor DSL for `crow.app` (`crowSystem { exactAlarms = true; foregroundTypes
 * = listOf("dataSync") }`).
 */
public abstract class CrowSystemManifestExtension {
    /** Emits `android.permission.SCHEDULE_EXACT_ALARM`. Defaults to `false`. */
    public abstract val exactAlarms: Property<Boolean>

    /**
     * Emits `crow.system.CrowNotificationListenerService` with
     * `android.permission.BIND_NOTIFICATION_LISTENER_SERVICE` and the
     * `NotificationListenerService` intent filter (`android:exported="true"`). Defaults to `false`.
     */
    public abstract val notificationListener: Property<Boolean>

    /**
     * Emits `crow.system.CrowVoiceInteractionService`, `crow.system.CrowVoiceInteractionSessionService`,
     * `crow.system.CrowRecognitionService`, `res/xml/crow_voice_interaction.xml`, and an
     * `ACTION_ASSIST` filter on generated launcher activities. Defaults to `false`.
     */
    public abstract val assistant: Property<Boolean>

    /**
     * Foreground service types declared for `crow.system.CrowForegroundService` (`dataSync`,
     * `specialUse`, `mediaProcessing`). Empty by default.
     */
    public abstract val foregroundTypes: ListProperty<String>

    /**
     * Play-review subtype description for `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE`. Required
     * when `specialUse` is listed in [foregroundTypes], and forbidden otherwise.
     */
    public abstract val specialUseReason: Property<String>
}

/**
 * Splash screen configuration DSL for `crow.app` (`crowApp { splash {
 * icon.set("@drawable/splash_icon"); iconBackground.set("#1F1F23") } }`).
 */
public abstract class CrowSplashManifestExtension {
    /**
     * Whether `android.splash` is enabled (set automatically when `crowApp { splash { ... } }` is
     * called).
     */
    public abstract val enabled: Property<Boolean>

    /**
     * Optional `@drawable/...` or `@mipmap/...` resource reference (defaults to `crowApp.icon`).
     */
    public abstract val icon: Property<String>

    /** Optional `#RRGGBB` / `#AARRGGBB` circular backdrop behind [icon]. */
    public abstract val iconBackground: Property<String>
}

/** Optional configuration DSL for [CrowAppPlugin]. */
public abstract class CrowAppExtension
@javax.inject.Inject
constructor(
    /** Nested view of the project's `crowMedia { }` manifest contributor extension. */
    public val crowMedia: CrowMediaManifestExtension,
    /** Nested view of the project's `crowSystem { }` manifest contributor extension. */
    public val crowSystem: CrowSystemManifestExtension,
    /** Nested `splash { }` configuration for `Crow.Theme` (`docs/proposal/SPLASH.md` §1). */
    public val splash: CrowSplashManifestExtension,
) {
    /**
     * Configures `crow-media` manifest contributions (background audio service &
     * Picture-in-Picture).
     */
    public fun crowMedia(action: Action<in CrowMediaManifestExtension>) {
        action.execute(crowMedia)
    }

    /**
     * Configures `crow-system` manifest contributions (exact alarms & foreground service types).
     */
    public fun crowSystem(action: Action<in CrowSystemManifestExtension>) {
        action.execute(crowSystem)
    }

    /** Configures `Crow.Theme` splash screen resources (`docs/proposal/SPLASH.md` §1). */
    public fun splash(action: Action<in CrowSplashManifestExtension>) {
        splash.enabled.set(true)
        action.execute(splash)
    }

    /** Package for generated classes (defaults to the Android `namespace`). */
    public abstract val packageName: Property<String>

    /**
     * Kotlin source directory scanned for `@CrowApp` and `@CrowApplication` (defaults to
     * `src/main/kotlin`).
     */
    public abstract val sourceDir: DirectoryProperty

    /**
     * Optional override for the generated `CrowApplication` class name (defaults to
     * `"CrowApplication"`).
     */
    public abstract val applicationName: Property<String>

    /**
     * Optional override for the generated `Context.<accessor>` extension name (defaults to
     * `"crowApp"`, `""` to omit).
     */
    public abstract val accessor: Property<String>

    /** Optional `<application android:label>` override (defaults to `@CrowApp.label`). */
    public abstract val label: Property<String>

    /** `<application android:theme>` (defaults to the generated `@style/Crow.Theme`). */
    public abstract val theme: Property<String>

    /**
     * Window and splash background of the generated `Crow.Theme` (`#RRGGBB` or `#AARRGGBB`, default
     * black): what shows before the first frame instead of wallpaper colors.
     */
    public abstract val background: Property<String>

    /**
     * Optional dark-mode window and splash background of the generated `Crow.Theme` (`#RRGGBB` or
     * `#AARRGGBB`), emitted in `values-night/crow_theme.xml`.
     */
    public abstract val backgroundDark: Property<String>

    /** Optional `<application android:icon>` (e.g. `"@mipmap/ic_launcher"`). */
    public abstract val icon: Property<String>

    /** Optional `<application android:roundIcon>` (e.g. `"@mipmap/ic_launcher_round"`). */
    public abstract val roundIcon: Property<String>

    /** Whether `<application android:supportsRtl>` is enabled (defaults to `true`). */
    public abstract val supportsRtl: Property<Boolean>

    /** Whether `<application android:allowBackup>` is enabled (defaults to `false`). */
    public abstract val allowBackup: Property<Boolean>

    /**
     * Android permissions to emit as `<uses-permission>` entries (for example
     * `"android.permission.INTERNET"`).
     */
    public abstract val permissions: ListProperty<String>

    /**
     * Automatically configures `.idea/inspectionProfiles/` (suppressing Kotlin's `FunctionName`
     * warning on PascalCase `@Ui` functions) and seeds `.editorconfig` during Android Studio /
     * IntelliJ Gradle sync so deleting `.idea/` regenerates Crow's IDE settings cleanly. Defaults
     * to `true`.
     */
    public abstract val configureIde: Property<Boolean>
}

@CacheableTask
public abstract class GenerateCrowAppKotlin : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val sourceDir: DirectoryProperty

    @get:Input @get:Optional public abstract val packageName: Property<String>

    @get:Input @get:Optional public abstract val applicationName: Property<String>

    @get:Input @get:Optional public abstract val accessor: Property<String>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val sourceManifest: RegularFileProperty

    @get:OutputDirectory public abstract val outputDir: DirectoryProperty

    @TaskAction
    public fun generate() {
        val root = sourceDir.get().asFile
        val sources =
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .map { AppSource(it.relativeTo(root).invariantSeparatorsPath, it.readText()) }
                .toList()
        val hasUserManifest = sourceManifest.orNull?.asFile?.isFile == true
        val plan =
            try {
                findCrowAppPlanOrNull(
                    sources = sources,
                    applicationNameOverride = applicationName.orNull,
                    accessorOverride = accessor.orNull,
                )
            } catch (e: CrowAppException) {
                throw GradleException(
                    "@CrowApp codegen failed:\n" + e.errors.joinToString("\n") { "  $it" }
                )
            }
        if (plan == null) {
            if (hasUserManifest) {
                val out = outputDir.get().asFile
                out.deleteRecursively()
                out.mkdirs()
                return
            }
            throw GradleException(
                "@CrowApp codegen failed:\n  No @CrowApp or @CrowApplication function found. " +
                    "Annotate a top-level @Ui fun App() with @CrowApp (or provide src/main/AndroidManifest.xml)."
            )
        }
        val pkg = packageName.orNull?.takeIf { it.isNotBlank() } ?: plan.defaultPackageName
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val pkgDir = if (pkg.isEmpty()) out else out.resolve(pkg.replace('.', '/'))
        pkgDir.mkdirs()

        plan.process?.let { proc ->
            val appCode = generateCrowApplicationKotlin(proc, pkg)
            pkgDir.resolve("${proc.className}.kt").writeText(appCode)
        }
        plan.app?.let { entry ->
            val actCode = generateCrowActivityKotlin(entry, pkg, plan.process)
            pkgDir.resolve("${entry.activityName}.kt").writeText(actCode)
        }
    }
}

@CacheableTask
/** Writes the `Crow.Theme` resources from [CrowThemeResources] for one variant. */
public abstract class GenerateCrowThemeResources : DefaultTask() {
    @get:Input @get:Optional public abstract val theme: Property<String>

    @get:Input public abstract val background: Property<String>

    @get:Input @get:Optional public abstract val backgroundDark: Property<String>

    @get:Input @get:Optional public abstract val splashEnabled: Property<Boolean>

    @get:Input @get:Optional public abstract val splashIcon: Property<String>

    @get:Input @get:Optional public abstract val splashIconBackground: Property<String>

    @get:Input @get:Optional public abstract val appIcon: Property<String>

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val resDir: DirectoryProperty

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val fallbackResDir: DirectoryProperty

    @get:OutputDirectory public abstract val outputDir: DirectoryProperty

    @TaskAction
    public fun generate() {
        val enabled =
            splashEnabled.getOrElse(false) || splashIcon.isPresent || splashIconBackground.isPresent
        val configuredTheme = theme.getOrElse(CrowThemeResources.THEME)
        if (enabled && configuredTheme != CrowThemeResources.THEME) {
            throw GradleException(CrowThemeResources.CUSTOM_THEME_WITH_SPLASH_ERROR)
        }
        val primaryRes = resDir.orNull?.asFile
        val fallbackRes = fallbackResDir.orNull?.asFile
        val resolvedSplashIcon =
            if (enabled) {
                splashIcon.orNull
                    ?: appIcon.orNull
                    ?: detectLauncherIcons(primaryRes).first
                    ?: detectLauncherIcons(fallbackRes).first
            } else {
                null
            }
        val effectiveSplashResDir =
            if (primaryRes != null && hasDrawableResource(primaryRes, resolvedSplashIcon)) {
                primaryRes
            } else {
                fallbackRes ?: primaryRes
            }
        val config =
            CrowThemeConfig(
                background = background.get(),
                backgroundDark = backgroundDark.orNull,
                splash = enabled,
                splashIcon = resolvedSplashIcon,
                splashIconBackground = if (enabled) splashIconBackground.orNull else null,
                splashIconAnimated =
                    CrowThemeResources.isAnimatedVectorIcon(
                        effectiveSplashResDir,
                        resolvedSplashIcon,
                    ),
            )
        val files =
            try {
                CrowThemeResources.files(config)
            } catch (e: IllegalArgumentException) {
                throw GradleException("Invalid Crow theme configuration: ${e.message}", e)
            }
        val root = outputDir.get().asFile
        root.deleteRecursively()
        for ((path, content) in files) {
            File(root, path).apply { parentFile.mkdirs() }.writeText(content)
        }
    }
}

@CacheableTask
/** Writes the backup rules from [CrowBackupResources] for one variant. */
public abstract class GenerateCrowBackupResources : DefaultTask() {
    @get:Input public abstract val exclude: ListProperty<String>

    @get:Input public abstract val excludeFromCloud: ListProperty<String>

    @get:OutputDirectory public abstract val outputDir: DirectoryProperty

    @TaskAction
    public fun generate() {
        val root = outputDir.get().asFile
        root.deleteRecursively()
        val backup =
            AndroidBackupConfig(exclude = exclude.get(), excludeFromCloud = excludeFromCloud.get())
        for ((path, content) in CrowBackupResources.files(backup)) {
            File(root, path).apply { parentFile.mkdirs() }.writeText(content)
        }
    }
}

@CacheableTask
/** Writes `@xml/crow_voice_interaction` from [CrowAssistantResources] when assistant is enabled. */
public abstract class GenerateCrowAssistantResources : DefaultTask() {
    @get:Input public abstract val assistantEnabled: Property<Boolean>

    @get:OutputDirectory public abstract val outputDir: DirectoryProperty

    @TaskAction
    public fun generate() {
        val root = outputDir.get().asFile
        root.deleteRecursively()
        root.mkdirs()
        for ((path, content) in CrowAssistantResources.files(assistantEnabled.get())) {
            File(root, path).apply { parentFile.mkdirs() }.writeText(content)
        }
    }
}

@CacheableTask
/**
 * Writes `@xml/crow_shortcuts` and optional `values/crow_shortcuts_strings.xml` from
 * [CrowShortcutsResources] for one variant (`SHORTCUTS.md` §3.3).
 */
public abstract class GenerateCrowShortcutsResources : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val sourceDir: DirectoryProperty

    @get:Input @get:Optional public abstract val packageName: Property<String>

    @get:Input public abstract val applicationId: Property<String>

    @get:Input @get:Optional public abstract val applicationName: Property<String>

    @get:Input @get:Optional public abstract val accessor: Property<String>

    @get:Input public abstract val shortcutsJson: Property<String>

    @get:Input public abstract val sharesMimeTypes: ListProperty<String>

    @get:Input public abstract val sharesDirectShare: ListProperty<String>

    @get:OutputDirectory public abstract val outputDir: DirectoryProperty

    @TaskAction
    public fun generate() {
        val root = sourceDir.get().asFile
        val sources =
            if (root.isDirectory) {
                root
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .map { AppSource(it.relativeTo(root).invariantSeparatorsPath, it.readText()) }
                    .toList()
            } else {
                emptyList()
            }
        val plan =
            try {
                findCrowAppPlanOrNull(
                    sources = sources,
                    applicationNameOverride = applicationName.orNull,
                    accessorOverride = accessor.orNull,
                )
            } catch (e: CrowAppException) {
                throw GradleException(
                    "@CrowApp shortcuts codegen failed:\n" + e.errors.joinToString("\n") { "  $it" }
                )
            }
        val appEntry =
            plan?.app
                ?: throw GradleException(
                    "@CrowApp shortcuts validation failed:\n  ${CrowShortcutsResources.NEEDS_CROW_APP}"
                )
        val pkg = packageName.orNull?.takeIf { it.isNotBlank() } ?: plan.defaultPackageName
        if (pkg.isBlank()) {
            throw GradleException(
                "@CrowApp shortcuts codegen failed:\n  ${CrowShortcutsResources.NEEDS_QUALIFIED_LAUNCHER_CLASS}"
            )
        }
        val launcherClass = "$pkg.${appEntry.activityName}"
        val shortcuts = decodeShortcutsPayload(shortcutsJson.get())
        val directShareCats = sharesDirectShare.getOrElse(emptyList())
        val sharesConfig =
            if (directShareCats.isNotEmpty()) {
                AndroidSharesConfig(
                    mimeTypes = sharesMimeTypes.getOrElse(emptyList()),
                    directShare = directShareCats,
                )
            } else {
                null
            }
        val files =
            try {
                CrowShortcutsResources.files(
                    shortcuts = shortcuts,
                    applicationId = applicationId.get(),
                    launcherActivityClass = launcherClass,
                    shares = sharesConfig,
                )
            } catch (e: IllegalArgumentException) {
                throw GradleException("Invalid Crow shortcuts configuration: ${e.message}", e)
            }
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        for ((path, content) in files) {
            File(out, path).apply { parentFile.mkdirs() }.writeText(content)
        }
    }
}

public abstract class GenerateCrowAppManifest : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val sourceDir: DirectoryProperty

    @get:Input @get:Optional public abstract val packageName: Property<String>

    @get:Input @get:Optional public abstract val applicationName: Property<String>

    @get:Input @get:Optional public abstract val accessor: Property<String>

    @get:Input @get:Optional public abstract val label: Property<String>

    @get:Input public abstract val theme: Property<String>

    @get:Input @get:Optional public abstract val icon: Property<String>

    @get:Input @get:Optional public abstract val roundIcon: Property<String>

    @get:Input public abstract val supportsRtl: Property<Boolean>

    @get:Input public abstract val allowBackup: Property<Boolean>

    /** Whether the project is configured by a `crow.jsonc`, which errors then point to. */
    @get:Input @get:Optional public abstract val usesCrowJsonc: Property<Boolean>

    /** Whether `crow.jsonc` has `android.backup`, so the manifest points at the generated rules. */
    @get:Input public abstract val backupRules: Property<Boolean>

    @get:Input public abstract val permissions: ListProperty<String>

    @get:Input public abstract val mediaBackgroundAudio: Property<Boolean>

    @get:Input public abstract val mediaPictureInPicture: Property<Boolean>

    /**
     * Artifact and project names on the variant's resolved runtime classpath, direct or
     * transitive, for [checkCapabilityLibraries].
     */
    @get:Input public abstract val runtimeLibraries: SetProperty<String>

    @get:Input public abstract val systemExactAlarms: Property<Boolean>

    @get:Input public abstract val systemNotificationListener: Property<Boolean>

    @get:Input public abstract val systemAssistant: Property<Boolean>

    @get:Input public abstract val systemForegroundTypes: ListProperty<String>

    @get:Input @get:Optional public abstract val systemSpecialUseReason: Property<String>

    /** `crow.jsonc` `android.deepLinks`, opened by the generated launch activity. */
    @get:Input public abstract val deepLinks: ListProperty<String>

    /** Whether `crow.jsonc` declares `android.shortcuts` or `android.shares.directShare`. */
    @get:Input public abstract val hasShortcuts: Property<Boolean>

    /** Whether `crow.jsonc` declares `android.shares`. */
    @get:Input public abstract val sharesEnabled: Property<Boolean>

    /** `crow.jsonc` `android.shares.mimeTypes`. */
    @get:Input public abstract val sharesMimeTypes: ListProperty<String>

    /** `crow.jsonc` `android.shares.multipleMimeTypes`. */
    @get:Input public abstract val sharesMultipleMimeTypes: ListProperty<String>

    /** `crow.jsonc` `android.shares.directShare`. */
    @get:Input public abstract val sharesDirectShare: ListProperty<String>

    /** `crow.jsonc` `android.queryLauncherApps`: a `MAIN`/`LAUNCHER` `<queries>` entry. */
    @get:Input public abstract val queryLauncherApps: Property<Boolean>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val sourceManifest: RegularFileProperty

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val resDir: DirectoryProperty

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val fallbackResDir: DirectoryProperty

    @get:OutputFile public abstract val outputFile: RegularFileProperty

    @TaskAction
    public fun generate() {
        val root = sourceDir.get().asFile
        val sources =
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .map { AppSource(it.relativeTo(root).invariantSeparatorsPath, it.readText()) }
                .toList()
        val manifestXml = sourceManifest.orNull?.asFile?.takeIf { it.isFile }?.readText()
        val plan =
            try {
                findCrowAppPlanOrNull(
                    sources = sources,
                    applicationNameOverride = applicationName.orNull,
                    accessorOverride = accessor.orNull,
                )
            } catch (e: CrowAppException) {
                throw GradleException(
                    "@CrowApp manifest codegen failed:\n" + e.errors.joinToString("\n") { "  $it" }
                )
            }
        val systemConfig =
            CrowSystemManifestConfig(
                exactAlarms = systemExactAlarms.getOrElse(false),
                foregroundTypes = systemForegroundTypes.getOrElse(emptyList()),
                specialUseReason = systemSpecialUseReason.orNull,
                notificationListener = systemNotificationListener.getOrElse(false),
                assistant = systemAssistant.getOrElse(false),
            )
        val sharesConfig =
            if (sharesEnabled.getOrElse(false)) {
                AndroidSharesConfig(
                    mimeTypes = sharesMimeTypes.getOrElse(emptyList()),
                    multipleMimeTypes = sharesMultipleMimeTypes.getOrElse(emptyList()),
                    directShare = sharesDirectShare.getOrElse(emptyList()),
                )
            } else {
                null
            }
        try {
            if (systemConfig.hasAnyConfig) {
                CrowSystemManifestContributor.validate(systemConfig)
            }
            checkSystemRequiresCrowApplication(
                system = systemConfig,
                plan = plan,
                sourceManifestXml = manifestXml,
                shares = sharesConfig,
            )
            checkCapabilityLibraries(
                system = systemConfig,
                media =
                    CrowMediaManifestConfig(
                        backgroundAudio = mediaBackgroundAudio.getOrElse(false),
                        pictureInPicture = mediaPictureInPicture.getOrElse(false),
                    ),
                presentLibraries = runtimeLibraries.get(),
                shares = sharesConfig,
            )
            checkSourceManifestTheme(manifestXml, theme.get(), usesCrowJsonc.getOrElse(true))
        } catch (e: CrowAppException) {
            throw GradleException(
                "Crow manifest validation failed:\n" + e.errors.joinToString("\n") { "  $it" }
            )
        }
        if (plan == null) {
            if (manifestXml != null) {
                val overlay =
                    try {
                        renderCrowManifest(
                            buildSourceManifestOverlayModel(
                                theme = theme.get(),
                                permissions = permissions.getOrElse(emptyList()),
                                backgroundAudio = mediaBackgroundAudio.getOrElse(false),
                                system = systemConfig,
                                existingAppAttrs =
                                    parseSourceManifestApplicationAttributes(manifestXml),
                                deepLinks = deepLinks.getOrElse(emptyList()),
                                queryLauncherApps = queryLauncherApps.getOrElse(false),
                                hasShortcuts = hasShortcuts.getOrElse(false),
                                shares = sharesConfig,
                            )
                        )
                    } catch (e: CrowAppException) {
                        throw GradleException(
                            "@CrowApp manifest validation failed:\n" +
                                e.errors.joinToString("\n") { "  $it" }
                        )
                    }
                val file = outputFile.get().asFile
                file.parentFile.mkdirs()
                file.writeText(overlay)
                return
            }
            throw GradleException(
                "@CrowApp manifest codegen failed:\n  No @CrowApp or @CrowApplication function found. " +
                    "Annotate a top-level @Ui fun App() with @CrowApp (or provide src/main/AndroidManifest.xml)."
            )
        }
        val pkg = packageName.orNull?.takeIf { it.isNotBlank() } ?: plan.defaultPackageName
        plan.process?.let { proc ->
            try {
                checkManifestApplicationNameConflict(
                    sourceManifestXml = manifestXml,
                    generatedApplicationName =
                        if (pkg.isEmpty()) ".${proc.className}" else "$pkg.${proc.className}",
                )
            } catch (e: CrowAppException) {
                throw GradleException(
                    "@CrowApp manifest validation failed:\n" +
                        e.errors.joinToString("\n") { "  $it" }
                )
            }
        }
        val existingAttrs = parseSourceManifestApplicationAttributes(manifestXml)
        val (primaryIcon, primaryRoundIcon) = detectLauncherIcons(resDir.orNull?.asFile)
        val (fallbackIcon, fallbackRoundIcon) = detectLauncherIcons(fallbackResDir.orNull?.asFile)
        val detectedIcon = primaryIcon ?: fallbackIcon
        val detectedRoundIcon = primaryRoundIcon ?: fallbackRoundIcon
        val options =
            CrowManifestOptions(
                label = label.orNull,
                theme = theme.get(),
                icon = icon.orNull ?: detectedIcon,
                roundIcon = roundIcon.orNull ?: detectedRoundIcon,
                supportsRtl = supportsRtl.get(),
                allowBackup = allowBackup.get(),
                backupRules = backupRules.get(),
                permissions = permissions.getOrElse(emptyList()),
                media =
                    CrowMediaManifestConfig(
                        backgroundAudio = mediaBackgroundAudio.getOrElse(false),
                        pictureInPicture = mediaPictureInPicture.getOrElse(false),
                    ),
                system = systemConfig,
                deepLinks = deepLinks.getOrElse(emptyList()),
                hasShortcuts = hasShortcuts.getOrElse(false),
                shares = sharesConfig,
                queryLauncherApps = queryLauncherApps.getOrElse(false),
            )
        val xml =
            try {
                generateCrowAppManifest(plan, pkg, options, existingAttrs)
            } catch (e: CrowAppException) {
                throw GradleException(
                    "@CrowApp manifest validation failed:\n" + e.errors.joinToString("\n") { "  $it" }
                )
            }
        val file = outputFile.get().asFile
        file.parentFile.mkdirs()
        file.writeText(xml)
    }
}

/**
 * Gradle task registered as `crowLint` by `build.crow.app` running [CrowLinter] over the project's
 * Kotlin sources (`docs/APP-STRUCTURE.md` §2, §10).
 */
public abstract class CrowLintTask : DefaultTask() {
    @get:org.gradle.api.tasks.Internal public abstract val projectRootDir: DirectoryProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val manifestFile: RegularFileProperty

    @get:Input @get:Optional public abstract val flavor: Property<String>

    @get:org.gradle.api.tasks.Internal public abstract val sourceDirs: ListProperty<File>

    @get:Input @get:Optional public abstract val rootPackage: Property<String>

    @get:Input public abstract val maxLines: Property<Int>

    @get:Input public abstract val strict: Property<Boolean>

    @TaskAction
    public fun runLint() {
        val options =
            LintOptions(
                maxLines = maxLines.getOrElse(LintOptions.DEFAULT_MAX_LINES),
                rootPackage = rootPackage.orNull?.takeIf { it.isNotBlank() },
            )
        val manifestOnDisk = manifestFile.orNull?.asFile?.takeIf { it.isFile }
        val result =
            if (manifestOnDisk != null) {
                val loaded =
                    try {
                        ManifestLoader.loadFile(manifestOnDisk)
                    } catch (e: ManifestParseException) {
                        throw GradleException(
                            "Failed to parse ${manifestOnDisk.name}: ${e.message}",
                            e,
                        )
                    } catch (e: ManifestValidationException) {
                        throw GradleException(
                            "Invalid ${manifestOnDisk.name}:\n${e.message}",
                            e,
                        )
                    }
                CrowLinter.lintProject(
                    projectDir = projectRootDir.get().asFile,
                    manifest = loaded.manifest,
                    flavor = flavor.orNull?.takeIf { it.isNotBlank() },
                    options = options,
                )
            } else {
                CrowLinter.lintDirectories(
                    projectDir = projectRootDir.get().asFile,
                    sourceRoots = sourceDirs.getOrElse(emptyList()),
                    options = options,
                )
            }
        for (f in result.findings) {
            if (f.severity == LintSeverity.ERROR) {
                logger.error(f.format())
            } else {
                logger.warn(f.format())
            }
        }
        val isStrict = strict.getOrElse(false)
        if (result.hasErrors || (isStrict && result.warningCount > 0)) {
            val summary =
                result.findings.joinToString("\n") { "  ${it.format()}" }
            throw GradleException(
                "crowLint failed with ${result.errorCount} error(s) and ${result.warningCount} warning(s):\n$summary"
            )
        }
        logger.lifecycle(
            "crowLint passed: scanned ${result.filesScanned} file(s), ${result.warningCount} warning(s)."
        )
    }
}

/**
 * Generates `<package>.CrowConfig` (`CrowConfig.kt`) for one Android variant, matching
 * `crow-build`'s `CrowConfigGenerator` output byte-for-byte (`docs/proposal/FLAVORS.md` §4).
 *
 * Caching is disabled because `CrowConfig` may contain expanded `${env:...}` secrets.
 */
@DisableCachingByDefault(
    because = "Generated CrowConfig may contain expanded environment secrets and must not be stored in build caches"
)
public abstract class GenerateCrowConfigKotlin : DefaultTask() {
    @get:Input public abstract val packageName: Property<String>

    @get:Input public abstract val applicationId: Property<String>

    @get:Input public abstract val versionName: Property<String>

    @get:Input public abstract val versionCode: Property<Int>

    @get:Input public abstract val flavorName: Property<String>

    @get:Input public abstract val debugBuild: Property<Boolean>

    @get:Input public abstract val rawConfigEntries: ListProperty<String>

    @get:Input public abstract val envValues: MapProperty<String, String>

    @get:OutputDirectory public abstract val outputDir: DirectoryProperty

    @TaskAction
    public fun generate() {
        val envMap = envValues.getOrElse(emptyMap())
        val envLookup: (String) -> String? = { name -> envMap[name]?.takeIf { it.isNotEmpty() } }
        val config = LinkedHashMap<String, ConfigValue>()
        for (encoded in rawConfigEntries.getOrElse(emptyList())) {
            val parts = encoded.split('\u0000', limit = 3)
            if (parts.size != 3) continue
            val kind = parts[0]
            val key = parts[1]
            val raw = parts[2]
            config[key] =
                when (kind) {
                    "string" -> {
                        val expanded =
                            try {
                                ManifestEnvExpander.expand(raw, envLookup)
                            } catch (e: ManifestValidationException) {
                                throw GradleException(
                                    "Failed to expand CrowConfig key '$key': ${e.message}",
                                    e,
                                )
                            }
                        ConfigValue.StringValue(expanded)
                    }
                    "boolean" -> ConfigValue.BoolValue(raw.toBooleanStrict())
                    "int" -> ConfigValue.IntValue(raw.toInt())
                    "long" -> ConfigValue.LongValue(raw.toLong())
                    "double" -> ConfigValue.DoubleValue(raw.toDouble())
                    else -> throw GradleException("Unsupported CrowConfig value kind '$kind'")
                }
        }
        val pkg = packageName.get()
        val source =
            try {
                CrowConfigGenerator.generate(
                    packageName = pkg,
                    applicationId = applicationId.get(),
                    versionName = versionName.get(),
                    versionCode = versionCode.get(),
                    flavor = flavorName.get(),
                    isDebug = debugBuild.get(),
                    config = config,
                )
            } catch (e: IllegalArgumentException) {
                throw GradleException("Failed to generate CrowConfig: ${e.message}", e)
            }
        val root = outputDir.get().asFile
        root.deleteRecursively()
        val pkgPath = pkg.replace('.', '/')
        val outFile =
            if (pkgPath.isNotEmpty()) File(root, "$pkgPath/CrowConfig.kt")
            else File(root, "CrowConfig.kt")
        outFile.parentFile.mkdirs()
        outFile.writeText(source)
    }
}

private fun encodeShortcutsPayload(shortcuts: List<AndroidShortcutConfig>): String =
    ConfigNode.ObjectNode(
            linkedMapOf(
                "shortcuts" to
                    ConfigNode.ArrayNode(
                        shortcuts.map { s ->
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "id" to ConfigNode.StringNode(s.id),
                                    "shortLabel" to ConfigNode.StringNode(s.shortLabel),
                                    "route" to ConfigNode.StringNode(s.route),
                                    "longLabel" to
                                        (s.longLabel?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "disabledMessage" to
                                        (s.disabledMessage?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "icon" to
                                        (s.icon?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "enabled" to ConfigNode.BoolNode(s.enabled),
                                    "categories" to
                                        ConfigNode.ArrayNode(
                                            s.categories.map(ConfigNode::StringNode)
                                        ),
                                )
                            )
                        }
                    )
            )
        )
        .toCanonicalJson()

private fun decodeShortcutsPayload(rawJson: String): List<AndroidShortcutConfig> {
    val root = JsoncParser.parseObject(rawJson, "crow-shortcuts-task-input.json")
    return (root.entries["shortcuts"] as? ConfigNode.ArrayNode)
        ?.elements
        .orEmpty()
        .map { el ->
            val obj = el as ConfigNode.ObjectNode
            AndroidShortcutConfig(
                id = (obj.entries["id"] as ConfigNode.StringNode).value,
                shortLabel = (obj.entries["shortLabel"] as ConfigNode.StringNode).value,
                route = (obj.entries["route"] as ConfigNode.StringNode).value,
                longLabel = (obj.entries["longLabel"] as? ConfigNode.StringNode)?.value,
                disabledMessage = (obj.entries["disabledMessage"] as? ConfigNode.StringNode)?.value,
                icon = (obj.entries["icon"] as? ConfigNode.StringNode)?.value,
                enabled = (obj.entries["enabled"] as? ConfigNode.BoolNode)?.value ?: true,
                categories =
                    (obj.entries["categories"] as? ConfigNode.ArrayNode)
                        ?.elements
                        .orEmpty()
                        .map { (it as ConfigNode.StringNode).value },
            )
        }
}

private fun encodeRawConfigEntry(key: String, value: ConfigValue): String {
    val raw =
        when (value) {
            is ConfigValue.StringValue -> value.value
            is ConfigValue.BoolValue -> value.value.toString()
            is ConfigValue.IntValue -> value.value.toString()
            is ConfigValue.LongValue -> value.value.toString()
            is ConfigValue.DoubleValue -> value.value.toString()
        }
    return "${value.kind}\u0000$key\u0000$raw"
}

private fun hasDrawableResource(resDir: File, iconRef: String?): Boolean {
    if (iconRef == null || !iconRef.startsWith("@drawable/")) return false
    val name = iconRef.removePrefix("@drawable/")
    return resDir
        .listFiles()
        .orEmpty()
        .any { dir ->
            dir.isDirectory &&
                (dir.name == "drawable" || dir.name.startsWith("drawable-")) &&
                dir.listFiles().orEmpty().any { it.isFile && it.nameWithoutExtension == name }
        }
}

/**
 * Names of every component reachable from [root]: a project's name or a module's artifact name
 * (`crow-system`, `media3-session`), plus the requested name of any dependency that didn't
 * resolve. The app's own project is included and is harmless.
 */
internal fun runtimeLibraryNames(root: ResolvedComponentResult): Set<String> {
    val names = HashSet<String>()
    val seen = HashSet<ResolvedComponentResult>()
    val queue = ArrayDeque<ResolvedComponentResult>().apply { add(root) }
    while (queue.isNotEmpty()) {
        val component = queue.removeFirst()
        if (!seen.add(component)) continue
        when (val id = component.id) {
            is ProjectComponentIdentifier -> names += id.projectName
            is ModuleComponentIdentifier -> names += id.module
        }
        for (dep in component.dependencies) {
            when (dep) {
                is ResolvedDependencyResult -> queue.add(dep.selected)
                // Requested but unresolved: the build fails on it elsewhere with its own error,
                // so it counts as present here rather than adding a second, misleading one.
                is UnresolvedDependencyResult ->
                    when (val requested = dep.requested) {
                        is ProjectComponentSelector -> names += requested.projectPath.substringAfterLast(':')
                        is ModuleComponentSelector -> names += requested.module
                    }
            }
        }
    }
    return names
}

/** The bytecode level Crow's libraries are built for: their inline functions need it in the app. */
private val MIN_JAVA_VERSION = JavaVersion.VERSION_17
