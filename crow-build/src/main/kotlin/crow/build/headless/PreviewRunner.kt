package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.android.BuildCancellation
import crow.build.android.BuildCancelledException
import crow.build.android.BuildFingerprint
import crow.build.android.BuildProgressEvent
import crow.build.android.K2BuildCompiler
import crow.build.android.ManifestDiagnostics
import crow.build.android.SourceLayout
import crow.build.android.clientEnvLookup
import crow.build.android.hostTestLibraries
import crow.build.android.plural
import crow.build.android.routesDirCandidates
import crow.build.resolve.CrowLock
import crow.build.resolve.MavenResolver
import crow.build.resolve.ResolutionQuery
import crow.build.resolve.ResolvedGraphCache
import crow.codegen.app.AppSource
import crow.codegen.app.CrowConfigGenerator
import crow.codegen.app.findCrowAppPlanOrNull
import crow.codegen.app.generateCrowActivityKotlin
import crow.codegen.app.generateCrowApplicationKotlin
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.toPrettyJson
import crow.codegen.routes.RouteSource
import crow.codegen.routes.generateRoutes
import crow.live.CompileDiagnostic
import java.io.File

/** Rendered metadata for a single `@Preview` entry returned by [PreviewRunner.run]. */
public data class PreviewEntryResult(
    public val function: String,
    public val name: String,
    public val widthDp: Int,
    public val heightDp: Int,
    public val widthPx: Int,
    public val heightPx: Int,
    public val darkTheme: Boolean,
    public val rtl: Boolean,
    public val fontScale: Float,
    public val png: String,
    public val durationMs: Long,
    public val tree: String? = null,
    public val ok: Boolean = true,
    public val error: String? = null,
)

/** Aggregate result of a `crow preview --out` execution. */
public data class PreviewRunResult(
    public val ok: Boolean,
    public val durationMs: Long,
    public val outDir: String,
    public val previews: List<PreviewEntryResult> = emptyList(),
    public val diagnostics: List<CompileDiagnostic> = emptyList(),
    public val errorMessage: String? = null,
) {
    /** Encodes the `--json` / `previews.json` payload matching `DX-TESTING-0.1.1.md §2.4`. */
    public fun toJsonNode(): ConfigNode.ObjectNode {
        val entries =
            linkedMapOf<String, ConfigNode>(
                "ok" to ConfigNode.BoolNode(ok),
                "durationMs" to ConfigNode.IntNode(durationMs),
                "outDir" to ConfigNode.StringNode(outDir),
                "previews" to
                    ConfigNode.ArrayNode(
                        previews.map { p ->
                            val item =
                                linkedMapOf<String, ConfigNode>(
                                    "function" to ConfigNode.StringNode(p.function),
                                    "name" to ConfigNode.StringNode(p.name),
                                    "widthDp" to ConfigNode.IntNode(p.widthDp.toLong()),
                                    "heightDp" to ConfigNode.IntNode(p.heightDp.toLong()),
                                    "widthPx" to ConfigNode.IntNode(p.widthPx.toLong()),
                                    "heightPx" to ConfigNode.IntNode(p.heightPx.toLong()),
                                    "darkTheme" to ConfigNode.BoolNode(p.darkTheme),
                                    "rtl" to ConfigNode.BoolNode(p.rtl),
                                    "fontScale" to ConfigNode.DoubleNode(p.fontScale.toDouble()),
                                    "png" to ConfigNode.StringNode(p.png),
                                    "durationMs" to ConfigNode.IntNode(p.durationMs),
                                )
                            if (p.tree != null) {
                                item["tree"] = ConfigNode.StringNode(p.tree)
                            }
                            if (!p.ok && p.error != null) {
                                item["ok"] = ConfigNode.BoolNode(false)
                                item["error"] = ConfigNode.StringNode(p.error)
                            }
                            ConfigNode.ObjectNode(item)
                        }
                    ),
            )
        return ConfigNode.ObjectNode(entries)
    }
}

/**
 * Zero-Gradle headless `@Preview` renderer (`crow preview --out`, `DX-TESTING-0.1.1.md §2.4`).
 *
 * Compiles main sources with K2 + `crow-compiler`, scans compiled classes with [PreviewScanner],
 * resolves `build.crow:crow-ui-test` (reusing the global cache without dirtying `crow.lock`),
 * builds cached Android resources via [TestResourcesBuilder], and renders all matched previews in a
 * single warm Robolectric sandbox inside the forked [HeadlessWorker] JVM.
 */
public class PreviewRunner(private val k2Compiler: K2BuildCompiler = K2BuildCompiler()) {
    internal var graphCache: ResolvedGraphCache = ResolvedGraphCache()

    /** Options controlling [PreviewRunner.run]. */
    public data class Options(
        public val outDir: File,
        public val filter: String? = null,
        public val density: Float = DEFAULT_DENSITY,
        public val dumpTree: Boolean = false,
        public val locked: Boolean = false,
        public val androidSdkDir: File? = null,
        public val cacheDir: File = MavenResolver.defaultCacheDir(),
        public val crowCompilerPluginJar: File? = K2BuildCompiler.findCrowCompilerPluginJar(),
        public val extraClasspath: List<File> = emptyList(),
        public val env: Map<String, String>? = null,
    )

    /** Compiles [projectDir] and renders matched `@Preview` functions into [Options.outDir]. */
    public fun run(
        projectDir: File,
        options: Options,
        onProgress: (BuildProgressEvent) -> Unit = {},
    ): PreviewRunResult {
        val startNs = System.nanoTime()
        val canonicalDir = projectDir.canonicalFile
        val resolvedOutDir =
            if (options.outDir.isAbsolute) options.outDir.canonicalFile
            else File(canonicalDir, options.outDir.path).canonicalFile
        val displayOutDir = formatDisplayPath(resolvedOutDir, canonicalDir)

        var currentPhase = "manifest"
        var currentPhaseLabel = "Loading manifest"
        var currentPhasePercent = 5
        var currentPhaseSubStep = false
        var currentPhaseStartNs = startNs
        var currentPhaseOpen = false

        fun beginStep(
            phase: String,
            message: String,
            percent: Int,
            count: Int? = null,
            subStep: Boolean = false,
        ) {
            BuildCancellation.checkCancelled()
            currentPhase = phase
            currentPhaseLabel = message
            currentPhasePercent = percent
            currentPhaseSubStep = subStep
            currentPhaseStartNs = System.nanoTime()
            currentPhaseOpen = true
            onProgress(
                BuildProgressEvent(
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
            require(options.density.isFinite() && options.density > 0f) {
                "Invalid --density value '${options.density}': must be a positive finite number."
            }

            beginStep("manifest", "Loading manifest", 5)
            val loaded = ManifestLoader.load(canonicalDir)
            val manifest = loaded.manifest
            finishStep("Loaded ${loaded.file.name}", 10)

            RobolectricToolchain.validateProjectRobolectricProperties(canonicalDir)

            val layout = SourceLayout(canonicalDir, manifest)
            val mainSources = layout.mainSources()
            if (mainSources.isEmpty()) {
                return PreviewRunResult(
                    ok = false,
                    durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                    outDir = displayOutDir,
                    errorMessage = "No Kotlin source files found in this project.",
                )
            }

            // Ensure crow-ui-test is present for headless rendering even if the project didn't
            // declare it in testDependencies; never dirty crow.lock with synthetic preview deps.
            val extraDeps = LinkedHashMap<String, DependencySpec>(manifest.testDependencies)
            val hasUiTest =
                (manifest.dependencies.keys + manifest.testDependencies.keys).any { raw ->
                    ManifestLoader.normalizeDependencyCoordinate(raw) == "build.crow:crow-ui-test"
                }
            if (!hasUiTest) {
                extraDeps["build.crow:crow-ui-test"] = DependencySpec.Bom()
            }

            beginStep("resolve", "Resolving preview dependencies", 15)
            val lockFile = File(canonicalDir, CrowLock.FILENAME)
            val query =
                ResolutionQuery(
                    variantKey = "android-preview",
                    preferredUsages = ResolutionQuery.AndroidTest.preferredUsages,
                    preferredPlatforms = ResolutionQuery.AndroidTest.preferredPlatforms,
                    preferredJvmEnvironments = ResolutionQuery.AndroidTest.preferredJvmEnvironments,
                )
            val resolved =
                graphCache.get(
                    projectDir = canonicalDir,
                    manifest = manifest,
                    query = query,
                    extraDependencies = extraDeps,
                    cacheDir = options.cacheDir,
                    lockFile = lockFile,
                    locked = options.locked,
                )
                    ?: run {
                        val existingLock = CrowLock.readOrNull(lockFile)
                        val resolver = MavenResolver(cacheDir = options.cacheDir)
                        val fresh =
                            resolver.resolve(
                                projectDir = canonicalDir,
                                manifest = manifest,
                                query = query,
                                extraDependencies = extraDeps,
                                existingLock = existingLock,
                                locked = options.locked,
                                onResolveProgress = { prog ->
                                    onProgress(prog.toBuildProgressEvent("resolve", 22))
                                },
                            )
                        graphCache.put(
                            projectDir = canonicalDir,
                            manifest = manifest,
                            query = query,
                            extraDependencies = extraDeps,
                            cacheDir = options.cacheDir,
                            lockFile = lockFile,
                            locked = options.locked,
                            graph = fresh,
                        )
                        fresh
                    }
            val depCount = resolved.artifacts.size
            finishStep(
                "Resolved $depCount ${plural(depCount, "dependency", "dependencies")}",
                percent = 30,
                count = depCount,
            )

            val sdkTools =
                AndroidSdkLocator.locate(
                    projectDir = canonicalDir,
                    explicitSdkDir = options.androidSdkDir,
                )
            val androidJar =
                sdkTools.androidJar(manifest.android.compileSdk, manifest.android.compileSdkMinor)

            beginStep("headless-resources", "Preparing Android preview resources", 36, subStep = true)
            val testResources =
                TestResourcesBuilder.build(
                    projectDir = canonicalDir,
                    manifest = manifest,
                    resolved = resolved,
                    mainSources = mainSources,
                    androidSdkDir = options.androidSdkDir,
                    cacheDir = options.cacheDir,
                )
            finishStep(
                if (testResources.cacheHit) "Reused cached Android preview resources"
                else "Linked Android preview resources",
                percent = 40,
            )

            val buildRoot = File(canonicalDir, ".crow/build/headless/preview").apply { mkdirs() }
            val genDir = File(buildRoot, "gen").apply { mkdirs() }
            val generatedMain =
                generateMainSources(canonicalDir, manifest, mainSources, genDir, options.env)
            val allMainSources = mainSources + generatedMain

            val projectRuntimeLibs =
                buildList {
                    add(testResources.rClassesJar)
                    addAll(resolved.classpathJars)
                    addAll(options.extraClasspath)
                }
            val orderedRuntimeLibsWithoutAndroidJar =
                K2BuildCompiler.ensureKotlinStdlibOnClasspath(
                    buildList {
                        addAll(projectRuntimeLibs)
                        addAll(hostTestLibraries(existingClasspath = projectRuntimeLibs))
                    }
                        .distinctBy { it.canonicalPath }
                )
            val compileClasspath =
                buildList {
                    addAll(orderedRuntimeLibsWithoutAndroidJar)
                    add(androidJar)
                }
                    .distinctBy { it.canonicalPath }

            val mainClassesDir = File(buildRoot, "main-classes")
            beginStep(
                "compile-main",
                "Compiling ${allMainSources.size} Kotlin ${plural(allMainSources.size, "file", "files")}",
                50,
                count = allMainSources.size,
            )
            val mainCompile =
                k2Compiler.compileIncremental(
                    moduleName = "${manifest.kotlinModuleName}_main",
                    sources = allMainSources,
                    classpath = compileClasspath,
                    outputDir = mainClassesDir,
                    icCacheDir = File(buildRoot, "ic"),
                    snapshotCacheDir = File(options.cacheDir, "ic-classpath-snapshots"),
                    rootProjectDir = canonicalDir,
                    jvmTarget = manifest.crow.jvmTarget,
                    crowCompilerPluginJar = options.crowCompilerPluginJar,
                    hotReload = false,
                ).outcome
            if (!mainCompile.ok) {
                finishStep(
                    "Compiling ${allMainSources.size} Kotlin ${plural(allMainSources.size, "file", "files")}",
                    percent = 50,
                    count = allMainSources.size,
                    durationMs = mainCompile.durationMs,
                    status = BuildProgressEvent.STATUS_FAILED,
                )
                return PreviewRunResult(
                    ok = false,
                    durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                    outDir = displayOutDir,
                    diagnostics = mainCompile.diagnostics,
                    errorMessage = formatCompileError(mainCompile.diagnostics),
                )
            }
            finishStep(
                "Compiled ${allMainSources.size} Kotlin ${plural(allMainSources.size, "file", "files")}",
                percent = 62,
                count = allMainSources.size,
                durationMs = mainCompile.durationMs,
            )

            beginStep("discover", "Scanning @Preview functions", 68, subStep = true)
            val scan = PreviewScanner.scan(mainClassesDir, canonicalDir, allMainSources)
            if (scan.diagnostics.isNotEmpty()) {
                finishStep(
                    "Invalid @Preview declaration(s)",
                    percent = 68,
                    status = BuildProgressEvent.STATUS_FAILED,
                )
                return PreviewRunResult(
                    ok = false,
                    durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                    outDir = displayOutDir,
                    diagnostics = scan.diagnostics,
                    errorMessage = formatCompileError(scan.diagnostics),
                )
            }
            val allWithStems = PreviewScanner.assignOutputStems(scan.previews)
            val matched = PreviewScanner.filter(scan.previews, options.filter)
            val matchedSet =
                java.util.IdentityHashMap<DiscoveredPreview, Boolean>().apply {
                    for (p in matched) put(p, true)
                }
            val withStems = allWithStems.filter { (p, _) -> p in matchedSet }
            finishStep(
                "Found ${matched.size} ${plural(matched.size, "preview", "previews")}",
                percent = 72,
                count = matched.size,
            )

            if (matched.isEmpty()) {
                val filterText = options.filter?.trim().orEmpty()
                val msg =
                    if (filterText.isNotEmpty()) {
                        "No @Preview functions matched filter '$filterText'"
                    } else {
                        "No @Preview functions found in this project. Annotate a top-level @Ui function with @Preview."
                    }
                return PreviewRunResult(
                    ok = false,
                    durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                    outDir = displayOutDir,
                    errorMessage = msg,
                )
            }

            val sdkAlreadyCached =
                File(
                        RobolectricToolchain.sdkDir(options.cacheDir),
                        RobolectricToolchain.JAR_NAME,
                    )
                    .isFile
            beginStep(
                "headless-runtime",
                if (sdkAlreadyCached) {
                    "Checking Android 15 headless runtime"
                } else {
                    "Downloading Android 15 headless runtime…"
                },
                76,
                subStep = sdkAlreadyCached,
            )
            val offlineSdkDir =
                RobolectricToolchain.ensureOfflineSdkDir(
                    cacheDir = options.cacheDir,
                    locked = options.locked,
                    onProgress = { msg ->
                        onProgress(
                            BuildProgressEvent(
                                phase = "headless-runtime",
                                message = msg,
                                percent = 78,
                                status = BuildProgressEvent.STATUS_RUNNING,
                                subStep = sdkAlreadyCached,
                            )
                        )
                    },
                )
            finishStep("Android 15 headless runtime ready", percent = 82)

            resolvedOutDir.mkdirs()
            val workerTargets =
                withStems.map { (preview, stem) ->
                    WorkerPreviewTarget(
                        className = preview.className,
                        functionName = preview.functionName,
                        name = preview.name,
                        widthDp = preview.widthDp,
                        heightDp = preview.heightDp,
                        darkTheme = preview.darkTheme,
                        fontScale = preview.fontScale,
                        rtl = preview.rtl,
                        graphClassName = preview.graphClassName,
                        outPng = File(resolvedOutDir, "$stem.png"),
                        outTree =
                            if (options.dumpTree) File(resolvedOutDir, "$stem.tree.txt") else null,
                    )
                }

            val resourceDirs =
                listOf(
                        File(canonicalDir, "src/test/resources"),
                        File(canonicalDir, "src/main/resources"),
                    )
                    .filter { it.isDirectory }
            val workerClasspath =
                buildList {
                    add(mainClassesDir)
                    addAll(resourceDirs)
                    add(testResources.testConfigClasspathDir)
                    add(testResources.fallbackRobolectricConfigDir)
                    add(testResources.rClassesJar)
                    addAll(orderedRuntimeLibsWithoutAndroidJar)
                    add(androidJar)
                }
                    .distinctBy { it.canonicalPath }

            beginStep(
                "render",
                "Rendering ${workerTargets.size} ${plural(workerTargets.size, "preview", "previews")}",
                88,
                count = workerTargets.size,
            )
            val workerOutcome =
                HeadlessWorker.runPreviews(
                    projectDir = canonicalDir,
                    classpath = workerClasspath,
                    offlineSdkDir = offlineSdkDir,
                    previews = workerTargets,
                    density = options.density,
                    dumpTree = options.dumpTree,
                )

            val entries =
                workerOutcome.previews.map { item ->
                    PreviewEntryResult(
                        function = item.function,
                        name = item.name,
                        widthDp = item.widthDp,
                        heightDp = item.heightDp,
                        widthPx = item.widthPx,
                        heightPx = item.heightPx,
                        darkTheme = item.darkTheme,
                        rtl = item.rtl,
                        fontScale = item.fontScale,
                        png = formatDisplayPath(File(item.png), canonicalDir),
                        durationMs = item.durationMs,
                        tree = item.tree?.let { formatDisplayPath(File(it), canonicalDir) },
                        ok = item.ok,
                        error = item.error,
                    )
                }
            val totalMs = (System.nanoTime() - startNs) / 1_000_000L
            finishStep(
                "Rendered ${entries.count { it.ok }} ${plural(entries.count { it.ok }, "preview", "previews")}",
                percent = 100,
                count = entries.size,
                status =
                    if (workerOutcome.ok) BuildProgressEvent.STATUS_DONE
                    else BuildProgressEvent.STATUS_FAILED,
            )

            val result =
                PreviewRunResult(
                    ok = workerOutcome.ok,
                    durationMs = totalMs,
                    outDir = displayOutDir,
                    previews = entries,
                    errorMessage = workerOutcome.errorMessage,
                )
            if (result.ok) {
                File(resolvedOutDir, "previews.json")
                    .writeText(result.toJsonNode().toPrettyJson() + "\n")
            }
            result
        } catch (e: BuildCancelledException) {
            currentPhaseOpen = false
            throw e
        } catch (t: Throwable) {
            if (currentPhaseOpen) {
                finishStep(currentPhaseLabel, status = BuildProgressEvent.STATUS_FAILED)
            }
            PreviewRunResult(
                ok = false,
                durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                outDir = displayOutDir,
                diagnostics = ManifestDiagnostics.fromThrowable(t, canonicalDir),
                errorMessage = t.message ?: t::class.simpleName,
            )
        }
    }

    private fun generateMainSources(
        canonicalDir: File,
        manifest: CrowManifest,
        mainSources: List<File>,
        genDir: File,
        env: Map<String, String>? = null,
    ): List<File> {
        val generated = ArrayList<File>()
        // Not wrapped in runCatching: a missing `${env:...}` for the active flavor must surface
        // as a manifest error instead of silently dropping CrowConfig from the compile.
        run {
            val resolvedFlavor =
                manifest.resolveFlavor(
                    envLookup = clientEnvLookup(env),
                    includeReleaseSigning = false,
                )
            val cfgPkg = resolvedFlavor.manifest.packageName.ifBlank { resolvedFlavor.applicationId }
            val cfgOut = File(genDir, "config/${cfgPkg.replace('.', '/')}/CrowConfig.kt")
            BuildFingerprint.writeTextIfChanged(
                cfgOut,
                CrowConfigGenerator.generate(resolvedFlavor, isDebug = true),
            )
            generated += cfgOut
        }
        if (manifest.routes.enabled || manifest.crow.routes) {
            val routesDir = routesDirCandidates(canonicalDir, manifest).firstOrNull { it.isDirectory }
            if (routesDir != null) {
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
                    val outFile = File(genDir, "routes/${routesPkg.replace('.', '/')}/Routes.kt")
                    BuildFingerprint.writeTextIfChanged(
                        outFile,
                        generateRoutes(routeSources, routesPkg),
                    )
                    generated += outFile
                }
            }
        }
        val initialAppSources = mainSources.map { f ->
            AppSource(
                f.relativeTo(canonicalDir).path.replace(File.separatorChar, '/'),
                f.readText(),
            )
        }
        val crowPlan = findCrowAppPlanOrNull(initialAppSources)
        if (crowPlan != null) {
            val targetPkg = manifest.packageName.ifBlank { crowPlan.defaultPackageName }
            crowPlan.process?.let { proc ->
                val out = File(genDir, "app/${targetPkg.replace('.', '/')}/${proc.className}.kt")
                BuildFingerprint.writeTextIfChanged(
                    out,
                    generateCrowApplicationKotlin(proc, targetPkg),
                )
                generated += out
            }
            crowPlan.app?.let { entry ->
                val out =
                    File(genDir, "app/${targetPkg.replace('.', '/')}/${entry.activityName}.kt")
                BuildFingerprint.writeTextIfChanged(
                    out,
                    generateCrowActivityKotlin(entry, targetPkg, crowPlan.process),
                )
                generated += out
            }
        }
        val activeGenPaths = generated.map { it.canonicalPath }.toSet()
        genDir.walkBottomUp().forEach { f ->
            if (f != genDir) {
                if (f.isFile && f.canonicalPath !in activeGenPaths) {
                    f.delete()
                } else if (f.isDirectory && f.list()?.isEmpty() == true) {
                    f.delete()
                }
            }
        }
        return generated
    }

    private fun formatDisplayPath(target: File, projectDir: File): String {
        val rel = target.canonicalFile.relativeToOrNull(projectDir.canonicalFile)?.path
        return if (rel != null && !rel.startsWith("..")) {
            rel.replace(File.separatorChar, '/').ifEmpty { "." }
        } else {
            target.canonicalPath
        }
    }

    private fun formatCompileError(diags: List<CompileDiagnostic>): String {
        if (diags.isEmpty()) return "Preview compilation failed"
        val details =
            diags.joinToString("\n") { d ->
                val loc = if (d.file != null) "${d.file}:${d.line}:${d.column}: " else ""
                val codeTag = if (!d.code.isNullOrBlank()) "[${d.code}] " else ""
                "  $loc$codeTag${d.message}"
            }
        return "Preview failed (${diags.size} diagnostic(s)):\n$details"
    }

    public companion object {
        /** Default display density in px/dp (matching `headless()`'s 411×891 phone default). */
        public const val DEFAULT_DENSITY: Float = 2.625f
    }
}
