package crow.build.android

import crow.build.resolve.CrowLock
import crow.build.resolve.MavenResolver
import crow.build.resolve.ResolutionQuery
import crow.build.resolve.ResolvedGraphCache
import crow.codegen.app.AppSource
import crow.codegen.app.CrowAppException
import crow.codegen.app.CrowAssistantResources
import crow.codegen.app.CrowBackupResources
import crow.codegen.app.CrowConfigGenerator
import crow.codegen.app.CrowManifestOptions
import crow.codegen.app.CrowMediaManifestConfig
import crow.codegen.app.CrowSharesManifest
import crow.codegen.app.CrowShortcutsResources
import crow.codegen.app.CrowSystemManifestConfig
import crow.codegen.app.CrowThemeConfig
import crow.codegen.app.CrowThemeResources
import crow.codegen.app.buildSourceManifestOverlayModel
import crow.codegen.app.checkCapabilityLibraries
import crow.codegen.app.checkManifestApplicationNameConflict
import crow.codegen.app.checkSourceManifestTheme
import crow.codegen.app.checkSystemRequiresCrowApplication
import crow.codegen.app.detectLauncherIcons
import crow.codegen.app.findCrowAppPlan
import crow.codegen.app.findCrowAppPlanOrNull
import crow.codegen.app.generateCrowActivityKotlin
import crow.codegen.app.generateCrowAppManifest
import crow.codegen.app.generateCrowApplicationKotlin
import crow.codegen.app.parseSourceManifestApplicationAttributes
import crow.codegen.app.renderCrowManifest
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.RepositorySpec
import crow.codegen.routes.RouteSource
import crow.codegen.routes.generateRoutes
import crow.live.CompileDiagnostic
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Streaming progress event emitted by build pipelines (forwarded over `crow-daemon` JSON-RPC).
 *
 * @property phase Stable machine-readable stage identifier (`"manifest"`, `"resolve"`, `"compile"`,
 *   `"dex"`, `"package"`, etc.).
 * @property message Human-readable label describing the active or finished step.
 * @property percent Overall completion percentage (`0..100`).
 * @property status Step lifecycle state: `"running"`, `"done"`, or `"failed"`.
 * @property durationMs Elapsed milliseconds when [status] is `"done"` or `"failed"`, else `null`.
 * @property count Optional item count for the step (dependencies, source files, tests, etc.).
 * @property subStep When `true`, marks a fine-grained sub-step shown only in `--verbose` mode.
 * @property done Completed work units within an active step (e.g. artifacts downloaded, jars
 *   dexed); `null` when the step does not report inner counts.
 * @property total Known total work units within an active step; `null` when the total is unknown
 *   (CLI renders an honest indeterminate line rather than a fake percent).
 * @property bytesDone Cumulative bytes transferred so far inside a download step; `null` outside
 *   downloads or before any bytes are reported.
 * @property bytesTotal Known total bytes for the download batch or file; `null` unless every
 *   in-batch artifact has a reliable `Content-Length`.
 * @property item Short name of the current artifact or batch being processed (e.g. `crow-ui`).
 * @property unit Optional unit label for [done]/[total] (e.g. `"jars"`, `"resolved"`).
 * @property label Optional short action prefix (e.g. `"Downloading"`, `"Dexing"`) paired with
 *   structured fields while [message] stays a full fallback string for older CLIs.
 */
public data class BuildProgressEvent(
    public val phase: String,
    public val message: String,
    public val percent: Int = 0,
    public val status: String = STATUS_RUNNING,
    public val durationMs: Long? = null,
    public val count: Int? = null,
    public val subStep: Boolean = false,
    public val done: Long? = null,
    public val total: Long? = null,
    public val bytesDone: Long? = null,
    public val bytesTotal: Long? = null,
    public val item: String? = null,
    public val unit: String? = null,
    public val label: String? = null,
) {
    public companion object {
        public const val STATUS_RUNNING: String = "running"
        public const val STATUS_DONE: String = "done"
        public const val STATUS_FAILED: String = "failed"
    }
}

/** Configuration options for [AndroidBuildPipeline.build]. */
public data class AndroidBuildOptions(
    public val release: Boolean = false,
    public val minify: Boolean = release,
    public val locked: Boolean = false,
    public val androidSdkDir: File? = null,
    public val cacheDir: File = MavenResolver.defaultCacheDir(),
    public val crowCompilerPluginJar: File? = K2BuildCompiler.findCrowCompilerPluginJar(),
    public val extraClasspath: List<File> = emptyList(),
    public val keystoreFile: File = ApkSigner.defaultDebugKeystore(),
    public val writeLockfile: Boolean = true,
    /**
     * Repositories searched before the manifest's own, without editing it: a local staging
     * repository of Crow modules, for building an app inside the Crow repository (the parity
     * check).
     */
    public val extraRepositories: List<RepositorySpec> = emptyList(),
    /**
     * Compiles hot-reload shells into a debug build (`crow dev`; the manifest's `android.hotReload`
     * can also turn them off). Off for a debug build meant to match Gradle's, which has none.
     */
    public val hotReload: Boolean = true,
    /** Optional product flavor name declared under `flavors` in `crow.jsonc`. */
    public val flavor: String? = null,
    /** Optional CLI override for `android.versionCode` (`--version-code`). */
    public val versionCodeOverride: Int? = null,
    /** Optional CLI override for `android.versionName` (`--version-name`). */
    public val versionNameOverride: String? = null,
    /**
     * The requesting client's environment (the `crow` CLI's shell), used for `${env:...}`
     * expansion and release-signing secrets instead of the long-lived daemon's own environment.
     * `null` falls back to this process's environment (in-process callers, tests).
     */
    public val env: Map<String, String>? = null,
    /** When `true`, packages a signed Android App Bundle (`.aab`) via pinned `bundletool`. */
    public val bundle: Boolean = false,
    /** When `true`, also produces a universal sideloadable `.apks` archive from the `.aab`. */
    public val apks: Boolean = false,
) {
    /** Environment lookup honoring [env] when the client sent one. */
    public fun envLookup(): (String) -> String? = clientEnvLookup(env)
}

/**
 * Returns an environment lookup over [env] when a client supplied one (never consulting this
 * process's environment, so a long-lived daemon can't leak its own stale variables into a build),
 * otherwise over [System.getenv].
 */
public fun clientEnvLookup(env: Map<String, String>?): (String) -> String? =
    if (env != null) { name -> env[name] } else { name -> System.getenv(name) }

/**
 * Output directory of an Android build: `.crow/build/android/<flavor>/<variant>` for a flavored
 * app, `.crow/build/android/<variant>` otherwise. Shared by the build, hot reload, `crow test`,
 * and the LSP so all of them find the same `r-classes.jar` and `classes`.
 */
public fun androidBuildRoot(projectDir: File, flavor: String?, variant: String): File =
    if (!flavor.isNullOrEmpty()) {
        File(projectDir, ".crow/build/android/$flavor/$variant")
    } else {
        File(projectDir, ".crow/build/android/$variant")
    }

/** The flavor a build picks when none is requested (`defaultFlavor`, else the first declared). */
internal fun defaultFlavorOf(manifest: CrowManifest?): String? =
    manifest?.defaultFlavor?.takeIf { it.isNotBlank() } ?: manifest?.flavors?.keys?.firstOrNull()

/**
 * Dependency-resolution query for [flavor]: flavors that declare their own `dependencies` lock
 * under their own `crow.lock` variant key, so switching flavors never clobbers another flavor's
 * locked graph.
 */
internal fun flavorRuntimeQuery(manifest: CrowManifest, flavor: String?): ResolutionQuery {
    val f = flavor?.takeIf { it.isNotEmpty() } ?: return ResolutionQuery.AndroidRuntime
    val hasOwnDeps = manifest.flavors[f]?.dependencies?.isNotEmpty() == true
    return if (hasOwnDeps) {
        ResolutionQuery.AndroidRuntime.copy(
            variantKey = "${ResolutionQuery.AndroidRuntime.variantKey}:$f"
        )
    } else {
        ResolutionQuery.AndroidRuntime
    }
}

/** Final output of an AGP-free & Gradle-free Android APK build. */
public data class AndroidBuildResult(
    public val ok: Boolean,
    public val apkFile: File?,
    public val applicationId: String,
    public val launchActivity: String?,
    public val durationMs: Long,
    public val diagnostics: List<CompileDiagnostic> = emptyList(),
    public val errorMessage: String? = null,
    public val mappingFile: File? = null,
    public val aabFile: File? = null,
    public val apksFile: File? = null,
)

/**
 * Result of a fast K2 + `crow-compiler` typecheck pass (without resource linking or APK packaging).
 */
public data class DiagnosticsResult(
    public val ok: Boolean,
    public val durationMs: Long,
    public val diagnostics: List<CompileDiagnostic>,
    public val errorMessage: String? = null,
)

/**
 * What a crow dev (hot-reload debug) build adds: `crow-live-android`, whose manifest declares the
 * provider that starts the dev agent (`CrowDevAgentStarter`).
 */
private val DEV_AGENT_DEPENDENCY: Map<String, DependencySpec> =
    mapOf("build.crow:crow-live-android" to DependencySpec.Bom())

/**
 * End-to-end AGP-free & Gradle-free Android APK build pipeline (`BUILD.md §6`):
 *
 * 1. Manifest load & validation (`crow.jsonc` / `crow.toml`)
 * 2. Dependency resolution & lockfile (`crow.lock`, Maven `.module`/POM/BOM/`.aar`)
 * 3. Codegen (`RoutesGenerator` + `CrowAppGenerator` from `crow-codegen`)
 * 4. Resource compilation + fail-fast manifest merger + `aapt2 link`
 * 5. ASM `R.class` bytecode synthesis (`int` scalars + `int[] styleable` + non-final library `R`)
 * 6. In-process Kotlin K2 compilation (`K2BuildCompiler` + `:crow-compiler`)
 * 7. Offline-first in-process `R8` (release + `--minify`) or `D8` with per-library SHA-256 DEX
 *    cache
 * 8. Single-pass 4B / 16KB aligned APK assembly + `apksigner` signing
 */
public class AndroidBuildPipeline(private val k2Compiler: K2BuildCompiler = K2BuildCompiler()) {
    internal var graphCache: ResolvedGraphCache = ResolvedGraphCache()

    /** Builds an Android APK for [projectDir] with zero Gradle or AGP invocations. */
    public fun build(
        projectDir: File,
        options: AndroidBuildOptions = AndroidBuildOptions(),
        onProgress: (BuildProgressEvent) -> Unit = {},
    ): AndroidBuildResult {
        val startNs = System.nanoTime()
        val canonicalDir = projectDir.canonicalFile
        var appId = ""
        var currentPhase = "manifest"
        var currentPhaseLabel = "Loading manifest"
        var currentPhasePercent = 5
        var currentPhaseSubStep = false
        var currentPhaseStartNs = startNs
        var currentPhaseOpen = false
        var r8PrefetchFuture: Future<File>? = null
        val r8FallbackMessage = AtomicReference<String?>(null)
        val r8DownloadProgress = AtomicReference<BuildProgressEvent?>(null)

        fun beginStep(
            phase: String,
            message: String,
            percent: Int,
            count: Int? = null,
            subStep: Boolean = false,
            // Reported instead of a plain event when the step opens with inner progress already
            // known (the D8/R8 download it waits on).
            event: BuildProgressEvent? = null,
        ) {
            BuildCancellation.checkCancelled()
            currentPhase = phase
            currentPhaseLabel = message
            currentPhasePercent = percent
            currentPhaseSubStep = subStep
            currentPhaseStartNs = System.nanoTime()
            currentPhaseOpen = true
            onProgress(
                event
                    ?: BuildProgressEvent(
                        phase = phase,
                        message = message,
                        percent = percent,
                        status = BuildProgressEvent.STATUS_RUNNING,
                        count = count,
                        subStep = subStep,
                    )
            )
        }

        fun finishStep(
            message: String,
            percent: Int = currentPhasePercent,
            count: Int? = null,
            durationMs: Long = (System.nanoTime() - currentPhaseStartNs) / 1_000_000L,
            status: String = BuildProgressEvent.STATUS_DONE,
        ) {
            currentPhaseOpen = false
            onProgress(
                BuildProgressEvent(
                    phase = currentPhase,
                    message = message,
                    percent = percent,
                    status = status,
                    durationMs = durationMs,
                    count = count,
                    subStep = currentPhaseSubStep,
                )
            )
        }

        return try {
            require(!options.minify || options.release) {
                "R8 minification (--minify) requires a release build (--release)"
            }
            beginStep("manifest", "Loading manifest", 5)
            val loaded = ManifestLoader.load(canonicalDir)
            val resolvedFlavor =
                loaded.manifest.resolveFlavor(
                    flavorName = options.flavor,
                    versionCodeOverride = options.versionCodeOverride,
                    versionNameOverride = options.versionNameOverride,
                    envLookup = options.envLookup(),
                    includeReleaseSigning = options.release,
                )
            val manifest = resolvedFlavor.manifest
            val activeFlavor = resolvedFlavor.flavorName
            val manifestWarnings = ManifestDiagnostics.symbolKeepWarnings(loaded)
            appId = resolvedFlavor.applicationId
            finishStep(
                if (activeFlavor.isNotEmpty()) {
                    "Loaded ${loaded.file.name} (flavor: $activeFlavor)"
                } else {
                    "Loaded ${loaded.file.name}"
                },
                8,
            )

            val variantName = if (options.release) "release" else "debug"
            if (options.release) {
                // Fail fast on missing release signing credentials (never fall back to debug key).
                ReleaseSigningResolver.resolve(
                        projectDir = canonicalDir,
                        manifest = manifest,
                        options = options,
                        signingEnvPrefix = resolvedFlavor.signingEnvPrefix,
                        flavorName = activeFlavor,
                        materializeBase64 = false,
                    )
                    .close()
            }
            val buildRoot = androidBuildRoot(canonicalDir, activeFlavor, variantName).apply { mkdirs() }
            val runtimeQuery = flavorRuntimeQuery(loaded.manifest, activeFlavor)

            // 1. Locate Android SDK tools
            beginStep("sdk", "Locating Android SDK tools", 10, subStep = true)
            val sdkTools =
                AndroidSdkLocator.locate(
                    projectDir = canonicalDir,
                    explicitSdkDir = options.androidSdkDir,
                )
            val androidJar =
                sdkTools.androidJar(manifest.android.compileSdk, manifest.android.compileSdkMinor)
            finishStep("Located Android SDK (build-tools ${sdkTools.buildToolsVersion})", 12)

            // A crow dev build: hot-reload shells, and crow-live-android, whose manifest starts the
            // dev agent (CrowDevAgentStarter) so `crow dev` has something to reload into.
            val hotReloadBuild = options.hotReload && !options.release && manifest.android.hotReload

            // 1b. Discover local sources & fail fast on invalid @CrowApp / android.system / theme
            // config before resolving network dependencies.
            val androidKt =
                discoverAndroidKotlinSources(canonicalDir, manifest, activeFlavor.ifEmpty { null })
            val appResDir = resolveAndroidResDir(canonicalDir)
            val flavorResDir =
                activeFlavor
                    .takeIf { it.isNotEmpty() }
                    ?.let { File(canonicalDir, "src/$it/res").takeIf { d -> d.isDirectory } }
            val userManifestFile = resolveUserManifestFile(canonicalDir)
            val userManifestXml = userManifestFile?.readText()
            val flavorManifestFile =
                activeFlavor
                    .takeIf { it.isNotEmpty() }
                    ?.let {
                        File(canonicalDir, "src/$it/AndroidManifest.xml").takeIf { f -> f.isFile }
                    }

            val allInitialSources = androidKt.map { f ->
                AppSource(
                    f.relativeTo(canonicalDir).path.replace(File.separatorChar, '/'),
                    f.readText(),
                )
            }
            val crowPlan = findCrowAppPlanOrNull(allInitialSources)
            if (crowPlan == null && userManifestXml == null) {
                // Re-run findCrowAppPlan to report the standard missing-entry-point error when no
                // user manifest exists.
                findCrowAppPlan(allInitialSources)
            }
            val systemConfig =
                CrowSystemManifestConfig(
                    exactAlarms = manifest.android.system.exactAlarms,
                    foregroundTypes = manifest.android.system.foreground?.types.orEmpty(),
                    specialUseReason = manifest.android.system.foreground?.specialUseReason,
                    notificationListener = manifest.android.system.notificationListener,
                    assistant = manifest.android.system.assistant,
                )
            checkSystemRequiresCrowApplication(
                system = systemConfig,
                plan = crowPlan,
                sourceManifestXml = userManifestXml,
                shares = manifest.android.shares,
            )
            checkSourceManifestTheme(userManifestXml, manifest.android.theme)

            // 2. Resolve dependencies & lockfile
            beginStep("resolve", "Resolving dependencies", 20)
            val lockFile = File(canonicalDir, CrowLock.FILENAME)
            val resolveManifest =
                if (options.extraRepositories.isEmpty()) {
                    manifest
                } else {
                    manifest.copy(repositories = options.extraRepositories + manifest.repositories)
                }
            val extraDeps = if (hotReloadBuild) DEV_AGENT_DEPENDENCY else emptyMap()
            val resolved =
                (if (options.extraRepositories.isEmpty()) {
                    graphCache.get(
                        projectDir = canonicalDir,
                        manifest = resolveManifest,
                        query = runtimeQuery,
                        extraDependencies = extraDeps,
                        cacheDir = options.cacheDir,
                        lockFile = lockFile,
                        locked = options.locked,
                    )
                } else {
                    null
                })
                    ?: run {
                        val existingLock = CrowLock.readOrNull(lockFile)
                        val resolver = MavenResolver(cacheDir = options.cacheDir)
                        val fresh =
                            resolver.resolve(
                                projectDir = canonicalDir,
                                manifest = resolveManifest,
                                query = runtimeQuery,
                                extraDependencies = extraDeps,
                                existingLock = existingLock,
                                locked = options.locked,
                                onResolveProgress = { prog ->
                                    onProgress(prog.toBuildProgressEvent("resolve", 24))
                                },
                            )
                        if (
                            options.writeLockfile &&
                                !options.locked &&
                                options.extraRepositories.isEmpty() &&
                                fresh.lock != existingLock
                        ) {
                            fresh.lock.writeTo(lockFile)
                        }
                        if (options.extraRepositories.isEmpty()) {
                            graphCache.put(
                                projectDir = canonicalDir,
                                manifest = resolveManifest,
                                query = runtimeQuery,
                                extraDependencies = extraDeps,
                                cacheDir = options.cacheDir,
                                lockFile = lockFile,
                                locked = options.locked,
                                graph = fresh,
                            )
                        }
                        fresh
                    }
            val depCount = resolved.artifacts.size
            finishStep(
                "Resolved $depCount ${plural(depCount, "dependency", "dependencies")}",
                percent = 28,
                count = depCount,
            )
            checkCapabilityLibraries(
                system = systemConfig,
                media =
                    CrowMediaManifestConfig(
                        backgroundAudio = manifest.android.media.backgroundAudio,
                        pictureInPicture = manifest.android.media.pictureInPicture,
                    ),
                presentLibraries =
                    resolved.artifacts.mapTo(HashSet()) { it.artifact } +
                        resolved.localProjects.map { it.name },
                shares = manifest.android.shares,
            )

            // Prefetch the pinned R8/D8 jar in the background while codegen, aapt2, and K2
            // compile run on CPU so a fresh CROW_HOME overlaps the ~20 MB download with local work.
            if (!R8Toolchain.isCached(options.cacheDir)) {
                val parentJob = BuildCancellation.currentJob()
                r8PrefetchFuture =
                    MavenResolver.fetchExecutor.submit(
                        Callable {
                            BuildCancellation.withInheritedJob(parentJob) {
                                R8Toolchain.jar(
                                    cacheDir = options.cacheDir,
                                    fallback = sdkTools.d8Jar,
                                    onFallback = { r8FallbackMessage.set(it) },
                                    onProgressEvent = { r8DownloadProgress.set(it) },
                                )
                            }
                        }
                    )
            }

            // 3. Prepare codegen output directory
            val generatedKt = ArrayList<File>()
            val genDir =
                File(buildRoot, "gen").apply {
                    if (exists()) deleteRecursively()
                    mkdirs()
                }

            val routesEnabled = manifest.routes.enabled || manifest.crow.routes
            val routesDir = if (routesEnabled) resolveRoutesDir(canonicalDir, manifest) else null
            beginStep("codegen", "Generating CrowConfig, routes, and entry points", 32, subStep = true)

            // 3.0 CrowConfig.kt (generated identically to build.crow.app)
            val configPkg = manifest.packageName.ifBlank { appId }
            val crowConfigKt = CrowConfigGenerator.generate(resolvedFlavor, isDebug = !options.release)
            val crowConfigFile =
                File(genDir, "config/${configPkg.replace('.', '/')}/CrowConfig.kt")
            crowConfigFile.parentFile.mkdirs()
            crowConfigFile.writeText(crowConfigKt)
            generatedKt += crowConfigFile

            // 3a. RoutesGenerator (when routes enabled)
            if (routesDir != null && routesDir.isDirectory) {
                val routeSources =
                    routesDir
                        .walkTopDown()
                        .filter { it.isFile && it.extension == "kt" }
                        .sortedBy { it.canonicalPath }
                        .map { f ->
                            RouteSource(
                                f.relativeTo(routesDir).path.replace(File.separatorChar, '/'),
                                f.readText(),
                            )
                        }
                        .toList()
                if (routeSources.isNotEmpty()) {
                    val routesPkg = manifest.routes.packageName ?: "${manifest.packageName}.routes"
                    val generatedRoutesKt = generateRoutes(routeSources, routesPkg)
                    val outFile = File(genDir, "routes/${routesPkg.replace('.', '/')}/Routes.kt")
                    outFile.parentFile.mkdirs()
                    outFile.writeText(generatedRoutesKt)
                    generatedKt += outFile
                }
            }

            // 3b. CrowAppGenerator (when @CrowApp or @CrowApplication is declared)
            val sharesConfig = manifest.android.shares
            val hasShortcutsXml =
                manifest.android.shortcuts.isNotEmpty() ||
                    (sharesConfig?.directShare?.isNotEmpty() == true)
            var generatedManifestXml: String? = null
            var launchActivity: String? = null
            if (crowPlan != null) {
                val targetPkg = manifest.packageName.ifBlank { crowPlan.defaultPackageName }
                val (flavorIcon, flavorRoundIcon) = detectLauncherIcons(flavorResDir)
                val (baseIcon, baseRoundIcon) = detectLauncherIcons(appResDir)
                val detectedIcon = flavorIcon ?: baseIcon
                val detectedRoundIcon = flavorRoundIcon ?: baseRoundIcon
                val existingAppAttrs = parseSourceManifestApplicationAttributes(userManifestXml)

                crowPlan.process?.let { proc ->
                    checkManifestApplicationNameConflict(userManifestXml, proc.className)
                    val appClassKt = generateCrowApplicationKotlin(proc, targetPkg)
                    val out =
                        File(genDir, "app/${targetPkg.replace('.', '/')}/${proc.className}.kt")
                    out.parentFile.mkdirs()
                    out.writeText(appClassKt)
                    generatedKt += out
                }
                crowPlan.app?.let { entry ->
                    val actKt = generateCrowActivityKotlin(entry, targetPkg, crowPlan.process)
                    val out =
                        File(genDir, "app/${targetPkg.replace('.', '/')}/${entry.activityName}.kt")
                    out.parentFile.mkdirs()
                    out.writeText(actKt)
                    generatedKt += out
                    if (hasShortcutsXml && targetPkg.isBlank()) {
                        throw CrowAppException(
                            listOf(CrowShortcutsResources.NEEDS_QUALIFIED_LAUNCHER_CLASS)
                        )
                    }
                    launchActivity =
                        if (targetPkg.isEmpty()) ".${entry.activityName}"
                        else "$targetPkg.${entry.activityName}"
                }

                val opts =
                    CrowManifestOptions(
                        label = manifest.android.label ?: manifest.name,
                        theme = manifest.android.theme,
                        icon = manifest.android.icon ?: detectedIcon,
                        roundIcon = manifest.android.roundIcon ?: detectedRoundIcon,
                        supportsRtl = manifest.android.supportsRtl,
                        allowBackup = manifest.android.allowBackup,
                        backupRules = manifest.android.backup != null,
                        permissions = manifest.android.permissions,
                        media =
                            CrowMediaManifestConfig(
                                backgroundAudio = manifest.android.media.backgroundAudio,
                                pictureInPicture = manifest.android.media.pictureInPicture,
                            ),
                        system = systemConfig,
                        deepLinks = manifest.android.deepLinks,
                        hasShortcuts = hasShortcutsXml,
                        shares = sharesConfig,
                        queryLauncherApps = manifest.android.queryLauncherApps,
                    )
                generatedManifestXml =
                    generateCrowAppManifest(
                        plan = crowPlan,
                        targetPackage = targetPkg,
                        options = opts,
                        existingAppAttrs = existingAppAttrs,
                    )
            } else if (userManifestXml != null) {
                launchActivity =
                    extractLaunchActivity(userManifestXml, manifest.packageName.ifBlank { appId })
                generatedManifestXml =
                    renderCrowManifest(
                        buildSourceManifestOverlayModel(
                            theme = manifest.android.theme,
                            permissions = manifest.android.permissions,
                            backgroundAudio = manifest.android.media.backgroundAudio,
                            system = systemConfig,
                            existingAppAttrs =
                                parseSourceManifestApplicationAttributes(userManifestXml),
                            deepLinks = manifest.android.deepLinks,
                            queryLauncherApps = manifest.android.queryLauncherApps,
                            hasShortcuts = hasShortcutsXml,
                            shares = sharesConfig,
                        )
                    )
            } else if (sharesConfig != null) {
                throw crow.codegen.app.CrowAppException(listOf(CrowSharesManifest.NEEDS_CROW_APP))
            } else if (hasShortcutsXml) {
                throw crow.codegen.app.CrowAppException(listOf(CrowShortcutsResources.NEEDS_CROW_APP))
            }
            finishStep(
                "Generated ${generatedKt.size} ${plural(generatedKt.size, "source file", "source files")}",
                percent = 38,
                count = generatedKt.size,
            )

            // 4. Merge manifests (fail-fast on unsupported tools:* directives)
            // Order libraries highest-priority first (dependents before dependencies) so
            // ManifestMerger,
            // assets, and native libs all follow the same dependency priority as resource linking.
            beginStep("manifest-merge", "Merging Android manifests", 42, subStep = true)
            val aarsLowestFirst =
                resourcePriorityOrder(resolved.artifacts).mapNotNull { it.unpackedAar }
            val aarsHighestFirst = aarsLowestFirst.asReversed()
            val libManifests = buildList {
                // AGP priority: flavor manifest > main manifest > libraries. When a flavor
                // manifest exists it is merged as the primary manifest with main below it.
                if (flavorManifestFile != null && userManifestXml != null) {
                    add(
                        LibraryManifestInput(
                            sourceLabel = userManifestFile?.name ?: "src/main/AndroidManifest.xml",
                            xml = userManifestXml,
                        )
                    )
                }
                for (aar in aarsHighestFirst) {
                    aar.manifestFile?.let { mf ->
                        add(
                            LibraryManifestInput(
                                sourceLabel = "AAR ${aar.coordinate} AndroidManifest.xml",
                                xml = mf.readText(),
                            )
                        )
                    }
                }
            }
            val mergedManifestXml =
                ManifestMerger.mergeWithPackage(
                    applicationId = appId,
                    packageName = manifest.packageName.ifBlank { appId },
                    minSdk = manifest.android.minSdk,
                    targetSdk = manifest.android.targetSdk,
                    versionCode = manifest.android.versionCode,
                    versionName = manifest.resolvedVersionName,
                    generatedManifestXml = generatedManifestXml,
                    userManifestXml = flavorManifestFile?.readText() ?: userManifestXml,
                    libraryManifests = libManifests,
                    debuggable = !options.release,
                )
            val mergedManifestFile =
                File(buildRoot, "AndroidManifest.xml").apply { writeText(mergedManifestXml) }
            val manifestCount = 1 + libManifests.size
            finishStep(
                "Merged $manifestCount ${plural(manifestCount, "manifest", "manifests")}",
                percent = 46,
                count = manifestCount,
            )

            // 5. aapt2 compile & link
            beginStep("aapt2", "Linking resources", 52)
            val aapt2 = Aapt2Driver(sdkTools.aapt2, options.cacheDir)
            // Lowest priority first: libraries after their dependencies, the app last.
            val compiledRes = ArrayList<File>()
            for (aar in aarsLowestFirst) {
                BuildCancellation.checkCancelled()
                aapt2.compileCachedAarRes(aar)?.let { compiledRes += it }
            }
            // Crow.Theme (window and splash), generated exactly as the Gradle plugin does.
            val splash = manifest.android.splash
            val resolvedSplashIcon =
                if (splash != null) {
                    splash.icon
                        ?: manifest.android.icon
                        ?: detectLauncherIcons(flavorResDir).first
                        ?: detectLauncherIcons(appResDir).first
                } else {
                    null
                }
            val themeConfig =
                CrowThemeConfig(
                    background = manifest.android.background,
                    backgroundDark = manifest.android.backgroundDark,
                    splash = splash != null,
                    splashIcon = resolvedSplashIcon,
                    splashIconBackground = splash?.iconBackground,
                    splashIconAnimated =
                        CrowThemeResources.isAnimatedVectorIcon(flavorResDir, resolvedSplashIcon) ||
                            CrowThemeResources.isAnimatedVectorIcon(appResDir, resolvedSplashIcon),
                )
            val themeResDir = File(buildRoot, "res-crow-theme").apply { deleteRecursively() }
            for ((path, content) in CrowThemeResources.files(themeConfig)) {
                File(themeResDir, path).apply { parentFile.mkdirs() }.writeText(content)
            }
            aapt2.compileResDir(themeResDir, File(buildRoot, "res-crow-theme.zip"))?.let {
                compiledRes += it
            }
            // Backup rules from crow.jsonc android.backup, also generated exactly as the Gradle
            // plugin does.
            manifest.android.backup?.let { backup ->
                val backupResDir = File(buildRoot, "res-crow-backup").apply { deleteRecursively() }
                for ((path, content) in CrowBackupResources.files(backup)) {
                    File(backupResDir, path).apply { parentFile.mkdirs() }.writeText(content)
                }
                aapt2.compileResDir(backupResDir, File(buildRoot, "res-crow-backup.zip"))?.let {
                    compiledRes += it
                }
            }
            if (manifest.android.system.assistant) {
                val assistantResDir =
                    File(buildRoot, "res-crow-assistant").apply { deleteRecursively() }
                for ((path, content) in CrowAssistantResources.files(true)) {
                    File(assistantResDir, path).apply { parentFile.mkdirs() }.writeText(content)
                }
                aapt2
                    .compileResDir(assistantResDir, File(buildRoot, "res-crow-assistant.zip"))
                    ?.let { compiledRes += it }
            }
            if (hasShortcutsXml) {
                val shortcutsResDir =
                    File(buildRoot, "res-crow-shortcuts").apply { deleteRecursively() }
                val launcherClass =
                    requireNotNull(launchActivity) { CrowShortcutsResources.NEEDS_CROW_APP }
                require(!launcherClass.startsWith(".") && '.' in launcherClass) {
                    CrowShortcutsResources.NEEDS_QUALIFIED_LAUNCHER_CLASS
                }
                for ((path, content) in
                    CrowShortcutsResources.files(
                        shortcuts = manifest.android.shortcuts,
                        applicationId = appId,
                        launcherActivityClass = launcherClass,
                        shares = sharesConfig,
                    )) {
                    File(shortcutsResDir, path).apply { parentFile.mkdirs() }.writeText(content)
                }
                aapt2
                    .compileResDir(shortcutsResDir, File(buildRoot, "res-crow-shortcuts.zip"))
                    ?.let { compiledRes += it }
            }
            if (appResDir != null) {
                aapt2.compileResDir(appResDir, File(buildRoot, "res-app.zip"))?.let {
                    compiledRes += it
                }
            }
            if (flavorResDir != null) {
                aapt2.compileResDir(flavorResDir, File(buildRoot, "res-flavor.zip"))?.let {
                    compiledRes += it
                }
            }
            val extraPkgs =
                resolved.unpackedAars.mapNotNull { aar ->
                    aar.manifestFile?.let { extractManifestPackage(it.readText()) }
                }
            val useR8 = options.release && options.minify
            val buildBundle = options.bundle || options.apks
            val aapt2ProguardOut = if (useR8) File(buildRoot, "aapt2-rules.pro") else null
            val bundleAssetDirs =
                if (buildBundle) {
                    buildList {
                        // Lowest priority first for aapt2 -A (later directories overlay earlier ones).
                        for (aar in aarsLowestFirst) aar.assetsDir?.let { add(it) }
                        resolveAndroidAssetsDir(canonicalDir)?.let { add(it) }
                        activeFlavor
                            .takeIf { it.isNotEmpty() }
                            ?.let { File(canonicalDir, "src/$it/assets").takeIf { d -> d.isDirectory } }
                            ?.let { add(it) }
                    }
                } else {
                    emptyList()
                }
            val linkResult =
                aapt2.link(
                    androidJar = androidJar,
                    mergedManifest = mergedManifestFile,
                    compiledResourceArchives = compiledRes,
                    outputApk = File(buildRoot, if (buildBundle) "base-proto.apk" else "base.apk"),
                    rTxtOut = File(buildRoot, "R.txt"),
                    minSdk = manifest.android.minSdk,
                    targetSdk = manifest.android.targetSdk,
                    versionCode = manifest.android.versionCode,
                    versionName = manifest.resolvedVersionName,
                    extraPackages = extraPkgs,
                    proguardRulesOut = aapt2ProguardOut,
                    assetsDirs = bundleAssetDirs,
                    protoFormat = buildBundle,
                )
            finishStep("Linked resources", percent = 58, count = compiledRes.size)

            // 6. Emit R.class JAR via ASM (scalars + styleable arrays + non-final AAR R classes)
            beginStep("r-class", "Synthesizing R.class bytecode", 60, subStep = true)
            val libPackagesAndRTxt =
                resolved.unpackedAars.mapNotNull { aar ->
                    val mf = aar.manifestFile ?: return@mapNotNull null
                    val rTxt = aar.rTxtFile ?: return@mapNotNull null
                    val pkg = extractManifestPackage(mf.readText()) ?: return@mapNotNull null
                    pkg to rTxt
                }
            val rClassesJar =
                RClassEmitter.emitJar(
                    appPackage = manifest.packageName.ifBlank { appId },
                    appRTxt = linkResult.rTxt,
                    outputJar = File(buildRoot, "r-classes.jar"),
                    libraryPackagesAndRTxt = libPackagesAndRTxt,
                )
            val rPkgCount = 1 + libPackagesAndRTxt.size
            finishStep(
                "Synthesized R.class ($rPkgCount ${plural(rPkgCount, "package", "packages")})",
                percent = 64,
                count = rPkgCount,
            )

            // 7. Compile Kotlin via K2 + crow-compiler
            val allAndroidSources = androidKt + generatedKt
            val ktCount = allAndroidSources.size
            beginStep(
                "compile",
                "Compiling $ktCount Kotlin ${plural(ktCount, "file", "files")}",
                72,
                count = ktCount,
            )
            val classesDir = File(buildRoot, "classes")
            val compileClasspath = buildList {
                add(androidJar)
                add(rClassesJar)
                addAll(resolved.classpathJars)
                addAll(options.extraClasspath)
            }
            val compileOutcome =
                k2Compiler.compile(
                    moduleName = manifest.kotlinModuleName,
                    sources = allAndroidSources,
                    classpath = compileClasspath,
                    outputDir = classesDir,
                    jvmTarget = manifest.crow.jvmTarget,
                    crowCompilerPluginJar = options.crowCompilerPluginJar,
                    hotReload = hotReloadBuild,
                )
            if (!compileOutcome.ok) {
                finishStep(
                    "Compiling $ktCount Kotlin ${plural(ktCount, "file", "files")}",
                    percent = 72,
                    count = ktCount,
                    durationMs = compileOutcome.durationMs,
                    status = BuildProgressEvent.STATUS_FAILED,
                )
                val msg =
                    compileOutcome.diagnostics
                        .joinToString("\n") { d ->
                            val loc =
                                if (d.file != null) "${d.file}:${d.line}:${d.column}: " else ""
                            "$loc${d.message}"
                        }
                        .ifBlank { "Kotlin K2 compilation failed" }
                return AndroidBuildResult(
                    ok = false,
                    apkFile = null,
                    applicationId = appId,
                    launchActivity = launchActivity,
                    durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                    diagnostics = manifestWarnings + compileOutcome.diagnostics,
                    errorMessage = msg,
                )
            }
            finishStep(
                "Compiled $ktCount Kotlin ${plural(ktCount, "file", "files")}",
                percent = 78,
                count = ktCount,
                durationMs = compileOutcome.durationMs,
            )

            // 8. Offline-first in-process R8 (release + minify) or D8 (+ cached per-library DEX)
            val dexDir = File(buildRoot, "dex")
            val runtimeLibJars =
                K2BuildCompiler.ensureKotlinStdlibOnClasspath(
                    resolved.classpathJars + options.extraClasspath
                )
            var mappingFile: File? = null
            val r8Jar =
                r8PrefetchFuture?.let { future ->
                    if (future.isDone) {
                        awaitR8Prefetch(future)
                    } else {
                        val initial = r8DownloadProgress.get()
                        beginStep(
                            "dex-toolchain",
                            initial?.message ?: "Downloading D8/R8 ${R8Toolchain.VERSION}",
                            80,
                            event = initial,
                        )
                        var lastShown = initial
                        var resolvedJar: File? = null
                        while (resolvedJar == null) {
                            BuildCancellation.checkCancelled()
                            try {
                                resolvedJar = future.get(100L, TimeUnit.MILLISECONDS)
                            } catch (_: TimeoutException) {
                                val ev = r8DownloadProgress.get()
                                if (ev != null && ev != lastShown) {
                                    lastShown = ev
                                    onProgress(ev)
                                }
                            } catch (e: ExecutionException) {
                                throw (e.cause ?: e)
                            }
                        }
                        finishStep("Prepared D8/R8 ${R8Toolchain.VERSION}", percent = 82)
                        resolvedJar
                    }.also {
                        r8PrefetchFuture = null
                        r8FallbackMessage.get()?.let { msg ->
                            onProgress(
                                BuildProgressEvent(
                                    phase = "dex-toolchain",
                                    message = msg,
                                    percent = 82,
                                    status = BuildProgressEvent.STATUS_RUNNING,
                                    subStep = true,
                                )
                            )
                        }
                    }
                }
                    ?: R8Toolchain.jar(
                        cacheDir = options.cacheDir,
                        fallback = sdkTools.d8Jar,
                        onFallback = {
                            onProgress(
                                BuildProgressEvent(
                                    phase = "dex-toolchain",
                                    message = it,
                                    percent = 80,
                                    status = BuildProgressEvent.STATUS_RUNNING,
                                    subStep = true,
                                )
                            )
                        },
                        onProgressEvent = { ev -> onProgress(ev) },
                    )
            val dexFiles: List<File> =
                if (useR8) {
                    beginStep("r8", "Shrinking and dexing with R8", 84)
                    val r8 = InProcessR8(r8Jar)
                    val proguardFiles = buildList {
                        add(AabPackager.extractBundledProguardRules(buildRoot))
                        linkResult.proguardRules?.let { add(it) }
                        for (aar in resolved.unpackedAars) addAll(aar.proguardFiles)
                        for (rel in manifest.android.proguardFiles) {
                            val f = resolvePath(canonicalDir, rel)
                            require(f.isFile) {
                                "Declared ProGuard rules file not found: ${f.absolutePath}"
                            }
                            add(f)
                        }
                    }
                    val r8Outcome =
                        r8.shrinkAndDex(
                            programInputs = listOf(classesDir, rClassesJar) + runtimeLibJars,
                            androidJar = androidJar,
                            proguardFiles = proguardFiles,
                            outputDir = dexDir,
                            minSdk = manifest.android.minSdk,
                            mappingOut = File(buildRoot, "mapping.txt"),
                        )
                    mappingFile = r8Outcome.mappingFile
                    finishStep(
                        "Shrank and dexed with R8 (${r8Outcome.dexFiles.size} dex ${plural(r8Outcome.dexFiles.size, "file", "files")})",
                        percent = 90,
                        count = r8Outcome.dexFiles.size,
                    )
                    r8Outcome.dexFiles
                } else {
                    beginStep("dex", "Dexing", 84)
                    val libraryLabels = buildMap<String, String> {
                        for (art in resolved.artifacts) {
                            val aar = art.unpackedAar
                            if (aar != null) {
                                for (jar in aar.jars) {
                                    val lbl =
                                        if (jar.name == "classes.jar") art.artifact
                                        else "${art.artifact}/${jar.nameWithoutExtension}"
                                    put(jar.canonicalPath, lbl)
                                }
                            } else if (art.localFile.extension.equals("jar", ignoreCase = true)) {
                                put(art.localFile.canonicalPath, art.artifact)
                            }
                        }
                    }
                    val d8 = InProcessD8(r8Jar, options.cacheDir)
                    val d8Outcome =
                        d8.dexAndMerge(
                            appClassDirsOrJars = listOf(classesDir, rClassesJar),
                            libraryJars = runtimeLibJars,
                            androidJar = androidJar,
                            outputDir = dexDir,
                            minSdk = manifest.android.minSdk,
                            release = options.release,
                            libraryLabels = libraryLabels,
                            onProgressEvent = { ev -> onProgress(ev) },
                        )
                    finishStep(
                        "Dexed ${d8Outcome.dexFiles.size} dex ${plural(d8Outcome.dexFiles.size, "file", "files")}",
                        percent = 90,
                        count = d8Outcome.dexFiles.size,
                        durationMs = d8Outcome.durationMs,
                    )
                    onProgress(
                        BuildProgressEvent(
                            phase = "dex-cache",
                            message =
                                "D8 library cache: ${d8Outcome.cachedLibCount} cached, ${d8Outcome.freshlyDexedLibCount} dexed",
                            percent = 91,
                            status = BuildProgressEvent.STATUS_DONE,
                            durationMs = d8Outcome.durationMs,
                            count = d8Outcome.cachedLibCount + d8Outcome.freshlyDexedLibCount,
                            subStep = true,
                        )
                    )
                    d8Outcome.dexFiles
                }

            val assetDirs = buildList {
                activeFlavor
                    .takeIf { it.isNotEmpty() }
                    ?.let { File(canonicalDir, "src/$it/assets").takeIf { d -> d.isDirectory } }
                    ?.let { add(it) }
                resolveAndroidAssetsDir(canonicalDir)?.let { add(it) }
                for (aar in aarsHighestFirst) aar.assetsDir?.let { add(it) }
            }
            val jniDirs = buildList {
                activeFlavor
                    .takeIf { it.isNotEmpty() }
                    ?.let { File(canonicalDir, "src/$it/jniLibs").takeIf { d -> d.isDirectory } }
                    ?.let { add(it) }
                resolveAndroidJniDir(canonicalDir)?.let { add(it) }
                for (aar in aarsHighestFirst) aar.jniDir?.let { add(it) }
            }

            if (buildBundle) {
                beginStep("package", "Packaging and signing Android App Bundle (.aab)", 94)
                val baseModuleZip = File(buildRoot, "base.zip")
                AabPackager.buildBaseModuleZip(
                    protoApk = linkResult.baseApk,
                    dexFiles = dexFiles,
                    nativeLibDirs = jniDirs,
                    libraryJars = runtimeLibJars,
                    outputZip = baseModuleZip,
                )
                val bundleConfigJson =
                    AabPackager.writeBundleConfig(File(buildRoot, "BundleConfig.json"))
                val signedAab = File(buildRoot, "${manifest.name}-$variantName.aab")
                var universalApks: File? = null
                ReleaseSigningResolver.resolve(
                        projectDir = canonicalDir,
                        manifest = manifest,
                        options = options,
                        signingEnvPrefix = resolvedFlavor.signingEnvPrefix,
                        flavorName = activeFlavor,
                        materializeBase64 = true,
                    )
                    .use { resolvedSigning ->
                        AabPackager.buildSignedAab(
                            baseModuleZip = baseModuleZip,
                            bundleConfigJson = bundleConfigJson,
                            outputAab = signedAab,
                            signing = resolvedSigning.credentials,
                            cacheDir = options.cacheDir,
                            locked = options.locked,
                        )
                        if (options.apks) {
                            universalApks =
                                AabPackager.buildUniversalApks(
                                    aabFile = signedAab,
                                    outputApks = File(buildRoot, "${manifest.name}-$variantName.apks"),
                                    signing = resolvedSigning.credentials,
                                    cacheDir = options.cacheDir,
                                    locked = options.locked,
                                )
                        }
                    }
                finishStep("Packaged and signed Android App Bundle", percent = 100)
                val totalMs = (System.nanoTime() - startNs) / 1_000_000L
                return AndroidBuildResult(
                    ok = true,
                    apkFile = null,
                    applicationId = appId,
                    launchActivity = launchActivity,
                    durationMs = totalMs,
                    diagnostics = manifestWarnings + compileOutcome.diagnostics,
                    mappingFile = mappingFile,
                    aabFile = signedAab,
                    apksFile = universalApks,
                )
            }

            // 9. Package aligned APK (4B resources, 16KB .so libs) + Sign with apksigner
            beginStep("package", "Packaging and signing APK", 94)
            val unsignedApk = File(buildRoot, "${manifest.name}-$variantName-unsigned.apk")
            val signedApk = File(buildRoot, "${manifest.name}-$variantName.apk")
            ApkPackager.packageApk(
                baseApk = linkResult.baseApk,
                dexFiles = dexFiles,
                assetDirs = assetDirs,
                jniDirs = jniDirs,
                outputUnsignedApk = unsignedApk,
            )

            ReleaseSigningResolver.resolve(
                    projectDir = canonicalDir,
                    manifest = manifest,
                    options = options,
                    signingEnvPrefix = resolvedFlavor.signingEnvPrefix,
                    flavorName = activeFlavor,
                    materializeBase64 = true,
                )
                .use { resolved ->
                    ApkSigner.signApk(
                        sdkTools = sdkTools,
                        unsignedApk = unsignedApk,
                        signedApk = signedApk,
                        credentials = resolved.credentials,
                        minSdk = manifest.android.minSdk,
                    )
                }
            finishStep("Packaged and signed APK", percent = 100)

            val totalMs = (System.nanoTime() - startNs) / 1_000_000L
            AndroidBuildResult(
                ok = true,
                apkFile = signedApk,
                applicationId = appId,
                launchActivity = launchActivity,
                durationMs = totalMs,
                diagnostics = manifestWarnings + compileOutcome.diagnostics,
                mappingFile = mappingFile,
            )
        } catch (e: BuildCancelledException) {
            currentPhaseOpen = false
            throw e
        } catch (t: Throwable) {
            if (currentPhaseOpen) {
                finishStep(currentPhaseLabel, status = BuildProgressEvent.STATUS_FAILED)
            }
            AndroidBuildResult(
                ok = false,
                apkFile = null,
                applicationId = appId,
                launchActivity = null,
                durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                diagnostics = ManifestDiagnostics.fromThrowable(t, canonicalDir),
                errorMessage = t.message ?: t::class.simpleName,
            )
        } finally {
            r8PrefetchFuture?.cancel(true)
        }
    }

    private fun awaitR8Prefetch(future: Future<File>): File =
        try {
            future.get()
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
        }

    /**
     * Runs a fast Kotlin K2 + `:crow-compiler` (`CR1001`–`CR2007`) diagnostic check on [projectDir]
     * without running `aapt2`, `D8`/`R8`, or APK packaging.
     */
    public fun checkDiagnostics(
        projectDir: File,
        options: AndroidBuildOptions = AndroidBuildOptions(),
    ): DiagnosticsResult {
        val startNs = System.nanoTime()
        val canonicalDir = projectDir.canonicalFile
        return try {
            val loaded = ManifestLoader.load(canonicalDir)
            val resolvedFlavor =
                loaded.manifest.resolveFlavor(
                    flavorName = options.flavor,
                    versionCodeOverride = options.versionCodeOverride,
                    versionNameOverride = options.versionNameOverride,
                    envLookup = options.envLookup(),
                )
            val manifest = resolvedFlavor.manifest
            val activeFlavor = resolvedFlavor.flavorName
            val manifestWarnings = ManifestDiagnostics.symbolKeepWarnings(loaded)
            val buildRoot = File(canonicalDir, ".crow/build/diagnostics").apply { mkdirs() }
            val runtimeQuery = flavorRuntimeQuery(loaded.manifest, activeFlavor)
            val androidJar = runCatching {
                AndroidSdkLocator.locate(
                        projectDir = canonicalDir,
                        explicitSdkDir = options.androidSdkDir,
                    )
                    .androidJar(manifest.android.compileSdk, manifest.android.compileSdkMinor)
            }
                .getOrNull()

            val lockFile = File(canonicalDir, CrowLock.FILENAME)
            val resolveManifest =
                if (options.extraRepositories.isEmpty()) {
                    manifest
                } else {
                    manifest.copy(repositories = options.extraRepositories + manifest.repositories)
                }
            val resolved =
                (if (options.extraRepositories.isEmpty()) {
                    graphCache.get(
                        projectDir = canonicalDir,
                        manifest = resolveManifest,
                        query = runtimeQuery,
                        extraDependencies = emptyMap(),
                        cacheDir = options.cacheDir,
                        lockFile = lockFile,
                        locked = options.locked,
                    )
                } else {
                    null
                })
                    ?: run {
                        val existingLock = CrowLock.readOrNull(lockFile)
                        val resolver = MavenResolver(cacheDir = options.cacheDir)
                        val fresh =
                            resolver.resolve(
                                projectDir = canonicalDir,
                                manifest = resolveManifest,
                                query = runtimeQuery,
                                existingLock = existingLock,
                                locked = options.locked,
                            )
                        if (options.extraRepositories.isEmpty()) {
                            graphCache.put(
                                projectDir = canonicalDir,
                                manifest = resolveManifest,
                                query = runtimeQuery,
                                extraDependencies = emptyMap(),
                                cacheDir = options.cacheDir,
                                lockFile = lockFile,
                                locked = options.locked,
                                graph = fresh,
                            )
                        }
                        fresh
                    }

            val sources =
                discoverAndroidKotlinSources(canonicalDir, manifest, activeFlavor.ifEmpty { null })
            if (sources.isEmpty()) {
                return DiagnosticsResult(
                    ok = true,
                    durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                    diagnostics = manifestWarnings,
                )
            }

            // Include lightweight in-memory codegen (CrowConfig + RoutesGenerator + CrowAppGenerator)
            // and any previously emitted r-classes.jar so real Android Crow apps don't report false errors.
            val genDir =
                File(buildRoot, "gen").apply {
                    if (exists()) deleteRecursively()
                    mkdirs()
                }
            val generated = ArrayList<File>()
            val configPkg = manifest.packageName.ifBlank { resolvedFlavor.applicationId }
            val crowConfigFile =
                File(genDir, "config/${configPkg.replace('.', '/')}/CrowConfig.kt")
            crowConfigFile.parentFile.mkdirs()
            crowConfigFile.writeText(
                CrowConfigGenerator.generate(resolvedFlavor, isDebug = !options.release)
            )
            generated += crowConfigFile
            if (manifest.routes.enabled || manifest.crow.routes) {
                val routesDir = resolveRoutesDir(canonicalDir, manifest)
                if (routesDir != null && routesDir.isDirectory) {
                    val routeSources =
                        routesDir
                            .walkTopDown()
                            .filter { it.isFile && it.extension == "kt" }
                            .sortedBy { it.canonicalPath }
                            .map { f ->
                                RouteSource(
                                    f.relativeTo(routesDir).path.replace(File.separatorChar, '/'),
                                    f.readText(),
                                )
                            }
                            .toList()
                    if (routeSources.isNotEmpty()) {
                        val routesPkg =
                            manifest.routes.packageName ?: "${manifest.packageName}.routes"
                        val outFile =
                            File(genDir, "routes/${routesPkg.replace('.', '/')}/Routes.kt")
                        outFile.parentFile.mkdirs()
                        outFile.writeText(generateRoutes(routeSources, routesPkg))
                        generated += outFile
                    }
                }
            }
            val initialAppSources = sources.map { f ->
                AppSource(
                    f.relativeTo(canonicalDir).path.replace(File.separatorChar, '/'),
                    f.readText(),
                )
            }
            val crowPlan = findCrowAppPlanOrNull(initialAppSources)
            if (crowPlan != null) {
                val targetPkg = manifest.packageName.ifBlank { crowPlan.defaultPackageName }
                crowPlan.process?.let { proc ->
                    val out =
                        File(genDir, "app/${targetPkg.replace('.', '/')}/${proc.className}.kt")
                    out.parentFile.mkdirs()
                    out.writeText(generateCrowApplicationKotlin(proc, targetPkg))
                    generated += out
                }
                crowPlan.app?.let { entry ->
                    val out =
                        File(genDir, "app/${targetPkg.replace('.', '/')}/${entry.activityName}.kt")
                    out.parentFile.mkdirs()
                    out.writeText(generateCrowActivityKotlin(entry, targetPkg, crowPlan.process))
                    generated += out
                }
            }

            val cachedRJar =
                listOf(
                        File(androidBuildRoot(canonicalDir, activeFlavor, "debug"), "r-classes.jar"),
                        File(androidBuildRoot(canonicalDir, activeFlavor, "release"), "r-classes.jar"),
                    )
                    .firstOrNull { it.isFile }

            val cp = buildList {
                if (androidJar != null && androidJar.isFile) add(androidJar)
                if (cachedRJar != null) add(cachedRJar)
                addAll(resolved.classpathJars)
                addAll(options.extraClasspath)
            }
            val classesDir = File(buildRoot, "classes")
            val outcome =
                k2Compiler.compile(
                    moduleName = manifest.kotlinModuleName,
                    sources = sources + generated,
                    classpath = cp,
                    outputDir = classesDir,
                    jvmTarget = manifest.crow.jvmTarget,
                    crowCompilerPluginJar = options.crowCompilerPluginJar,
                    hotReload = false,
                )
            DiagnosticsResult(
                ok = outcome.ok,
                durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                diagnostics = manifestWarnings + outcome.diagnostics,
                errorMessage =
                    if (outcome.ok) null
                    else "Compilation reported ${outcome.diagnostics.size} diagnostic(s)",
            )
        } catch (e: BuildCancelledException) {
            throw e
        } catch (t: Throwable) {
            DiagnosticsResult(
                ok = false,
                durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                diagnostics = ManifestDiagnostics.fromThrowable(t, canonicalDir),
                errorMessage = t.message ?: t::class.simpleName,
            )
        }
    }

    internal fun discoverAndroidKotlinSources(
        projectDir: File,
        manifest: CrowManifest,
        flavor: String? = null,
    ): List<File> = SourceLayout(projectDir, manifest, flavor).mainSources()

    private fun resolveRoutesDir(projectDir: File, manifest: CrowManifest): File? =
        routesDirCandidates(projectDir, manifest).firstOrNull { it.isDirectory }

    private fun resolvePath(base: File, raw: String): File =
        if (File(raw).isAbsolute) File(raw) else File(base, raw)

    private fun resolveAndroidResDir(projectDir: File): File? =
        listOf(
                File(projectDir, "src/main/res"),
                File(projectDir, "src/res"),
            )
            .firstOrNull { it.isDirectory }

    private fun resolveAndroidAssetsDir(projectDir: File): File? =
        listOf(
                File(projectDir, "src/main/assets"),
                File(projectDir, "src/assets"),
            )
            .firstOrNull { it.isDirectory }

    private fun resolveAndroidJniDir(projectDir: File): File? =
        listOf(
                File(projectDir, "src/main/jniLibs"),
                File(projectDir, "src/jniLibs"),
            )
            .firstOrNull { it.isDirectory }

    private fun resolveUserManifestFile(projectDir: File): File? =
        listOf(
                File(projectDir, "src/main/AndroidManifest.xml"),
                File(projectDir, "AndroidManifest.xml"),
            )
            .firstOrNull { it.isFile }

    private fun parseManifestDoc(xml: String) = runCatching {
        val dbf =
            DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching {
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                }
            }
        dbf.newDocumentBuilder().parse(ByteArrayInputStream(xml.encodeToByteArray()))
    }
        .getOrNull()

    private fun extractManifestPackage(xml: String): String? =
        parseManifestDoc(xml)?.documentElement?.getAttribute("package")?.takeIf { it.isNotBlank() }

    private fun extractLaunchActivity(xml: String, fallbackPackage: String): String? {
        val doc = parseManifestDoc(xml) ?: return null
        val root = doc.documentElement ?: return null
        val pkg = root.getAttribute("package").orEmpty().ifBlank { fallbackPackage }
        val app = directChildElements(root, "application").firstOrNull() ?: return null
        val candidates =
            directChildElements(app, "activity") + directChildElements(app, "activity-alias")

        fun androidAttr(el: Element, localName: String): String? =
            el.getAttributeNS(ANDROID_NS, localName).takeIf { it.isNotEmpty() }
                ?: el.getAttribute("android:$localName").takeIf { it.isNotEmpty() }

        fun hasMainLauncherIntent(el: Element): Boolean =
            directChildElements(el, "intent-filter").any { filter ->
                val hasMain =
                    directChildElements(filter, "action").any {
                        androidAttr(it, "name") == "android.intent.action.MAIN"
                    }
                val hasLauncher =
                    directChildElements(filter, "category").any {
                        androidAttr(it, "name") == "android.intent.category.LAUNCHER"
                    }
                hasMain && hasLauncher
            }

        val chosen =
            candidates.firstOrNull(::hasMainLauncherIntent)
                ?: directChildElements(app, "activity").firstOrNull()
                ?: return null
        val raw = androidAttr(chosen, "name") ?: return null
        return when {
            raw.startsWith(".") -> "$pkg$raw"
            '.' !in raw -> "$pkg.$raw"
            else -> raw
        }
    }

    private fun directChildElements(parent: Element, tagName: String): List<Element> {
        val out = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n is Element && (n.localName == tagName || n.tagName == tagName)) out += n
        }
        return out
    }

    private companion object {
        private const val ANDROID_NS: String = "http://schemas.android.com/apk/res/android"
    }
}

internal fun plural(count: Int, singular: String, pluralForm: String): String =
    if (count == 1) singular else pluralForm

/**
 * Where a project's file routes can be, most specific first: `routes.dir` from the manifest (it
 * alone, when set), else `src/main/kotlin/<package>/routes` (what `crow new --routes` writes),
 * `src/main/routes`, `src/routes`. The build and the LSP both look here, so an editor finds the
 * routes the build generates.
 */
internal fun routesDirCandidates(projectDir: File, manifest: CrowManifest?): List<File> =
    crow.codegen.app.CrowSourceLayout.routesDirCandidates(projectDir, manifest)
