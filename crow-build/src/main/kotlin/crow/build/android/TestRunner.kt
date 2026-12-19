package crow.build.android

import crow.build.headless.HeadlessWorker
import crow.build.headless.RobolectricToolchain
import crow.build.headless.TestResourcesBuilder
import crow.build.headless.TestResourcesBundle
import crow.build.headless.WorkerTestClass
import crow.build.resolve.CrowLock
import crow.build.resolve.MavenResolver
import crow.build.resolve.ResolutionQuery
import crow.build.resolve.ResolvedGraphCache
import crow.codegen.app.AppSource
import crow.codegen.app.CrowConfigGenerator
import crow.codegen.app.findCrowAppPlanOrNull
import crow.codegen.app.generateCrowActivityKotlin
import crow.codegen.app.generateCrowApplicationKotlin
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.ManifestLoader
import crow.codegen.routes.RouteSource
import crow.codegen.routes.generateRoutes
import crow.live.CompileDiagnostic
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

/** Outcome of a single executed or skipped test method. */
public data class TestCaseResult(
    public val className: String,
    public val methodName: String,
    public val passed: Boolean,
    public val durationMs: Long,
    public val failureMessage: String? = null,
    public val stackTrace: String? = null,
    public val skipped: Boolean = false,
    public val failureLocation: String? = null,
)

/** Aggregate result of a zero-Gradle `crow test` execution. */
public data class TestRunResult(
    public val ok: Boolean,
    public val passed: Int,
    public val failed: Int,
    public val durationMs: Long,
    public val cases: List<TestCaseResult> = emptyList(),
    public val diagnostics: List<CompileDiagnostic> = emptyList(),
    public val errorMessage: String? = null,
    public val skipped: Int = 0,
)

/**
 * Zero-Gradle in-process JVM test runner (`crow test`) for Crow projects.
 *
 * Compiles main (+ generated routes/app code) and test Kotlin sources with [K2BuildCompiler] +
 * `:crow-compiler`, discovers `@Test` methods (`org.junit.Test`, `kotlin.test.Test`,
 * `org.junit.jupiter.api.Test`) along with `@Before`/`@After` lifecycle hooks (including inherited
 * methods), honors `@Ignore`/`@Disabled` and JUnit 4 `@Test(expected = ...)`, and runs tests in an
 * isolated [URLClassLoader] where real JVM libraries precede `android.jar` stubs.
 */
public class TestRunner(private val k2Compiler: K2BuildCompiler = K2BuildCompiler()) {
    internal var graphCache: ResolvedGraphCache = ResolvedGraphCache()
    internal var headlessWorkerSpawns: Int = 0
        private set

    /** Options controlling [TestRunner.run]. */
    public data class Options(
        public val filter: String? = null,
        public val locked: Boolean = false,
        public val androidSdkDir: File? = null,
        public val cacheDir: File = MavenResolver.defaultCacheDir(),
        public val crowCompilerPluginJar: File? = K2BuildCompiler.findCrowCompilerPluginJar(),
        public val extraClasspath: List<File> = emptyList(),
        public val env: Map<String, String>? = null,
    )

    private data class MethodMeta(
        val ownerInternalName: String,
        val name: String,
        val isPrivate: Boolean = false,
        val isTest: Boolean = false,
        val isBefore: Boolean = false,
        val isAfter: Boolean = false,
        val isIgnored: Boolean = false,
        val expectedExceptionInternalName: String? = null,
    )

    private data class HookRef(
        val ownerClassName: String,
        val methodName: String,
        val isPrivate: Boolean,
    )

    private class ClassMeta(
        val internalName: String,
        val superInternalName: String?,
        val isAbstractOrInterface: Boolean,
        val classIgnored: Boolean,
        val runWithRunner: String?,
        val methods: List<MethodMeta>,
    )

    private class DiscoveredTestClass(
        val className: String,
        val testMethods: List<MethodMeta>,
        val beforeMethods: List<HookRef>,
        val afterMethods: List<HookRef>,
        val runWithRunner: String?,
    )

    /** Compiles and runs all matching `@Test` methods in [projectDir]. */
    public fun run(
        projectDir: File,
        options: Options = Options(),
        onProgress: (BuildProgressEvent) -> Unit = {},
    ): TestRunResult {
        val startNs = System.nanoTime()
        val canonicalDir = projectDir.canonicalFile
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
            beginStep("manifest", "Loading manifest", 5)
            val loaded = ManifestLoader.load(canonicalDir)
            val manifest = loaded.manifest
            finishStep("Loaded ${loaded.file.name}", 10)
            val buildRoot = File(canonicalDir, ".crow/build/test").apply { mkdirs() }

            val layout = SourceLayout(canonicalDir, manifest)
            val mainSources = layout.mainSources()
            val testSources = layout.testSources()
            if (testSources.isEmpty()) {
                val filterText = options.filter?.trim().orEmpty()
                if (filterText.isNotEmpty()) {
                    return TestRunResult(
                        ok = false,
                        passed = 0,
                        failed = 0,
                        durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                        errorMessage = "No tests matched filter '$filterText'",
                    )
                }
                return TestRunResult(
                    ok = true,
                    passed = 0,
                    failed = 0,
                    durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                )
            }

            beginStep("resolve", "Resolving test dependencies", 15)
            val lockFile = File(canonicalDir, CrowLock.FILENAME)
            val resolved =
                graphCache.get(
                    projectDir = canonicalDir,
                    manifest = manifest,
                    query = ResolutionQuery.AndroidTest,
                    extraDependencies = manifest.testDependencies,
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
                                query = ResolutionQuery.AndroidTest,
                                extraDependencies = manifest.testDependencies,
                                existingLock = existingLock,
                                locked = options.locked,
                                onResolveProgress = { prog ->
                                    onProgress(prog.toBuildProgressEvent("resolve", 20))
                                },
                            )
                        if (!options.locked && fresh.lock != existingLock) {
                            fresh.lock.writeTo(lockFile)
                        }
                        graphCache.put(
                            projectDir = canonicalDir,
                            manifest = manifest,
                            query = ResolutionQuery.AndroidTest,
                            extraDependencies = manifest.testDependencies,
                            cacheDir = options.cacheDir,
                            lockFile = lockFile,
                            locked = options.locked,
                            graph = fresh,
                        )
                        fresh
                    }
            val resolvedJars = resolved.classpathJars
            val depCount = resolved.artifacts.size
            finishStep(
                "Resolved $depCount ${plural(depCount, "dependency", "dependencies")}",
                percent = 25,
                count = depCount,
            )
            val androidJar = runCatching {
                AndroidSdkLocator.locate(
                        projectDir = canonicalDir,
                        explicitSdkDir = options.androidSdkDir,
                    )
                    .androidJar(manifest.android.compileSdk, manifest.android.compileSdkMinor)
            }
                .getOrNull()

            val existingTestClasspath =
                buildList {
                    addAll(resolvedJars)
                    addAll(options.extraClasspath)
                }
            val hostTestLibs = hostTestLibraries(existingClasspath = existingTestClasspath)

            var testResourcesBundle: TestResourcesBundle? = null
            val cachedRJar =
                listOf(
                        File(androidBuildRoot(canonicalDir, defaultFlavorOf(manifest), "debug"), "r-classes.jar"),
                        File(androidBuildRoot(canonicalDir, defaultFlavorOf(manifest), "release"), "r-classes.jar"),
                    )
                    .firstOrNull { it.isFile }
                    ?: run {
                        // On a fresh checkout with Android resources (before `crow build`), link
                        // test resources once so `R.*` compiles cleanly.
                        val hasAppRes =
                            File(canonicalDir, "src/main/res").isDirectory ||
                                File(canonicalDir, "src/res").isDirectory
                        if (hasAppRes && androidJar != null && androidJar.isFile) {
                            val built =
                                TestResourcesBuilder.build(
                                    projectDir = canonicalDir,
                                    manifest = manifest,
                                    resolved = resolved,
                                    mainSources = mainSources,
                                    androidSdkDir = options.androidSdkDir,
                                    cacheDir = options.cacheDir,
                                )
                            testResourcesBundle = built
                            built.rClassesJar
                        } else {
                            null
                        }
                    }

            // Order real JVM libraries BEFORE android.jar so real org.json / junit / Robolectric
            // classes are never shadowed by android.jar RuntimeException("Stub!") stubs.
            val orderedRuntimeLibsWithoutAndroidJar =
                K2BuildCompiler.ensureKotlinStdlibOnClasspath(
                    buildList {
                        if (cachedRJar != null) add(cachedRJar)
                        addAll(resolvedJars)
                        addAll(options.extraClasspath)
                        addAll(hostTestLibs)
                    }
                        .distinctBy { it.canonicalPath }
                )
            val orderedRuntimeLibs =
                buildList {
                    addAll(orderedRuntimeLibsWithoutAndroidJar)
                    if (androidJar != null && androidJar.isFile) add(androidJar)
                }
                    .distinctBy { it.canonicalPath }

            // Lightweight codegen for main sources (Routes + @CrowApp).
            val genDir =
                File(buildRoot, "gen").apply {
                    if (exists()) deleteRecursively()
                    mkdirs()
                }
            val generatedMain =
                generateMainSources(canonicalDir, manifest, mainSources, genDir, options.env)
            val allMainSources = mainSources + generatedMain

            val mainClassesDir = File(buildRoot, "main-classes")
            if (allMainSources.isNotEmpty()) {
                val mainCount = allMainSources.size
                beginStep(
                    "compile-main",
                    "Compiling $mainCount main Kotlin ${plural(mainCount, "file", "files")}",
                    35,
                    count = mainCount,
                )
                val mainCompile =
                    k2Compiler.compile(
                        moduleName = "${manifest.kotlinModuleName}_main",
                        sources = allMainSources,
                        classpath = orderedRuntimeLibs,
                        outputDir = mainClassesDir,
                        jvmTarget = manifest.crow.jvmTarget,
                        crowCompilerPluginJar = options.crowCompilerPluginJar,
                        hotReload = false,
                    )
                if (!mainCompile.ok) {
                    finishStep(
                        "Compiling $mainCount main Kotlin ${plural(mainCount, "file", "files")}",
                        percent = 35,
                        count = mainCount,
                        durationMs = mainCompile.durationMs,
                        status = BuildProgressEvent.STATUS_FAILED,
                    )
                    return TestRunResult(
                        ok = false,
                        passed = 0,
                        failed = 0,
                        durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                        diagnostics = mainCompile.diagnostics,
                        errorMessage =
                            formatCompileError("Main compilation failed", mainCompile.diagnostics),
                    )
                }
                finishStep(
                    "Compiled $mainCount main Kotlin ${plural(mainCount, "file", "files")}",
                    percent = 45,
                    count = mainCount,
                    durationMs = mainCompile.durationMs,
                )
            } else if (mainClassesDir.exists()) {
                // Prevent stale classes from previous runs polluting test-only projects.
                mainClassesDir.deleteRecursively()
            }

            val testCount = testSources.size
            beginStep(
                "compile-test",
                "Compiling $testCount test Kotlin ${plural(testCount, "file", "files")}",
                55,
                count = testCount,
            )
            val testClassesDir = File(buildRoot, "test-classes")
            val testCompileCp =
                if (mainClassesDir.isDirectory) listOf(mainClassesDir) + orderedRuntimeLibs
                else orderedRuntimeLibs
            val testCompile =
                k2Compiler.compile(
                    moduleName = "${manifest.kotlinModuleName}_test",
                    sources = testSources,
                    classpath = testCompileCp,
                    outputDir = testClassesDir,
                    jvmTarget = manifest.crow.jvmTarget,
                    crowCompilerPluginJar = options.crowCompilerPluginJar,
                    hotReload = false,
                )
            if (!testCompile.ok) {
                finishStep(
                    "Compiling $testCount test Kotlin ${plural(testCount, "file", "files")}",
                    percent = 55,
                    count = testCount,
                    durationMs = testCompile.durationMs,
                    status = BuildProgressEvent.STATUS_FAILED,
                )
                return TestRunResult(
                    ok = false,
                    passed = 0,
                    failed = 0,
                    durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                    diagnostics = testCompile.diagnostics,
                    errorMessage =
                        formatCompileError("Test compilation failed", testCompile.diagnostics),
                )
            }
            finishStep(
                "Compiled $testCount test Kotlin ${plural(testCount, "file", "files")}",
                percent = 65,
                count = testCount,
                durationMs = testCompile.durationMs,
            )

            beginStep("discover", "Discovering @Test methods", 70, subStep = true)
            val discovered = discoverTests(testClassesDir, options.filter)
            val discoveredTestCount = discovered.sumOf { it.testMethods.size }
            finishStep(
                "Discovered $discoveredTestCount ${plural(discoveredTestCount, "test", "tests")} in ${discovered.size} ${plural(discovered.size, "class", "classes")}",
                percent = 75,
                count = discoveredTestCount,
            )
            if (discovered.isEmpty()) {
                val filterText = options.filter?.trim().orEmpty()
                if (filterText.isNotEmpty()) {
                    return TestRunResult(
                        ok = false,
                        passed = 0,
                        failed = 0,
                        durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                        errorMessage = "No tests matched filter '$filterText'",
                    )
                }
                return TestRunResult(
                    ok = true,
                    passed = 0,
                    failed = 0,
                    durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                )
            }

            val allKnownSources = testSources + mainSources
            val plainClasses = discovered.filter { it.runWithRunner == null }
            val workerClasses = discovered.filter { it.runWithRunner != null }

            val resourceDirs =
                listOf(
                        File(canonicalDir, "src/test/resources"),
                        File(canonicalDir, "src/main/resources"),
                    )
                    .filter { it.isDirectory }

            val results = ArrayList<TestCaseResult>()
            var workerFatalError: String? = null

            if (plainClasses.isNotEmpty()) {
                val plainCount = plainClasses.sumOf { it.testMethods.size }
                beginStep(
                    "execute",
                    "Running $plainCount ${plural(plainCount, "test", "tests")}",
                    80,
                    count = plainCount,
                )
                val urls = buildList {
                    add(testClassesDir.toURI().toURL())
                    if (mainClassesDir.isDirectory) add(mainClassesDir.toURI().toURL())
                    for (rd in resourceDirs) add(rd.toURI().toURL())
                    for (cp in orderedRuntimeLibs) {
                        if (cp.exists()) add(cp.toURI().toURL())
                    }
                }
                    .toTypedArray()

                URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).use { loader ->
                    val prevCtx = Thread.currentThread().contextClassLoader
                    Thread.currentThread().contextClassLoader = loader
                    try {
                        for (tc in plainClasses) {
                            val clazz = loader.loadClass(tc.className)
                            if (Modifier.isAbstract(clazz.modifiers) || clazz.isInterface) continue
                            for (meta in tc.testMethods) {
                                BuildCancellation.checkCancelled()
                                if (meta.isIgnored) {
                                    results +=
                                        TestCaseResult(
                                            className = tc.className,
                                            methodName = meta.name,
                                            passed = true,
                                            durationMs = 0L,
                                            skipped = true,
                                        )
                                    continue
                                }
                                val caseStart = System.nanoTime()
                                val expectedClass =
                                    meta.expectedExceptionInternalName?.let {
                                        loader.loadClass(it.replace('/', '.'))
                                    }
                                var primaryFailure: Throwable? = null
                                try {
                                    val ctor =
                                        clazz.getDeclaredConstructor().apply { isAccessible = true }
                                    val instance = ctor.newInstance()
                                    try {
                                        // @Before failures must ALWAYS fail the test — never satisfy
                                        // @Test(expected = ...).
                                        for (bm in tc.beforeMethods) {
                                            resolveHookMethod(loader, clazz, bm).invoke(instance)
                                        }
                                        try {
                                            findNoArgMethod(clazz, meta.name).invoke(instance)
                                            if (expectedClass != null) {
                                                primaryFailure =
                                                    AssertionError(
                                                        "Expected exception ${expectedClass.name} was not thrown"
                                                    )
                                            }
                                        } catch (e: InvocationTargetException) {
                                            val cause = e.targetException ?: e
                                            if (
                                                expectedClass == null ||
                                                    !expectedClass.isInstance(cause)
                                            ) {
                                                primaryFailure = cause
                                            }
                                        } catch (t: Throwable) {
                                            primaryFailure = t
                                        }
                                    } catch (e: InvocationTargetException) {
                                        primaryFailure = e.targetException ?: e
                                    } catch (t: Throwable) {
                                        primaryFailure = t
                                    } finally {
                                        for (am in tc.afterMethods) {
                                            try {
                                                resolveHookMethod(loader, clazz, am).invoke(instance)
                                            } catch (e: InvocationTargetException) {
                                                val cause = e.targetException ?: e
                                                if (primaryFailure == null) {
                                                    primaryFailure = cause
                                                } else {
                                                    primaryFailure.addSuppressed(cause)
                                                }
                                            } catch (t: Throwable) {
                                                if (primaryFailure == null) {
                                                    primaryFailure = t
                                                } else {
                                                    primaryFailure.addSuppressed(t)
                                                }
                                            }
                                        }
                                    }
                                } catch (t: Throwable) {
                                    primaryFailure = t
                                }
                                val durMs = (System.nanoTime() - caseStart) / 1_000_000L
                                val failureLocation = primaryFailure?.let {
                                    extractFailureLocation(
                                        it,
                                        tc.className,
                                        canonicalDir,
                                        allKnownSources,
                                    )
                                }
                                results +=
                                    TestCaseResult(
                                        className = tc.className,
                                        methodName = meta.name,
                                        passed = primaryFailure == null,
                                        durationMs = durMs,
                                        failureMessage =
                                            primaryFailure?.let {
                                                "${it::class.java.name}: ${it.message.orEmpty()}"
                                            },
                                        stackTrace = primaryFailure?.stackTraceToString(),
                                        skipped = false,
                                        failureLocation = failureLocation,
                                    )
                            }
                        }
                    } finally {
                        Thread.currentThread().contextClassLoader = prevCtx
                    }
                }
                if (workerClasses.isNotEmpty()) {
                    val plainFailed = results.count { !it.passed && !it.skipped }
                    finishStep(
                        "Ran $plainCount plain JVM ${plural(plainCount, "test", "tests")}",
                        percent = 84,
                        count = plainCount,
                        status =
                            if (plainFailed == 0) BuildProgressEvent.STATUS_DONE
                            else BuildProgressEvent.STATUS_FAILED,
                    )
                }
            }

            if (workerClasses.isNotEmpty()) {
                RobolectricToolchain.validateProjectRobolectricProperties(canonicalDir)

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
                    86,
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
                                    percent = 87,
                                    status = BuildProgressEvent.STATUS_RUNNING,
                                    subStep = sdkAlreadyCached,
                                )
                            )
                        },
                    )
                finishStep("Android 15 headless runtime ready", percent = 88)

                beginStep("headless-resources", "Preparing Android test resources", 90, subStep = true)
                val bundle =
                    testResourcesBundle
                        ?: TestResourcesBuilder.build(
                            projectDir = canonicalDir,
                            manifest = manifest,
                            resolved = resolved,
                            mainSources = mainSources,
                            androidSdkDir = options.androidSdkDir,
                            cacheDir = options.cacheDir,
                        )
                finishStep(
                    if (bundle.cacheHit) "Reused cached Android test resources"
                    else "Linked Android test resources",
                    percent = 92,
                )

                val workerCount = workerClasses.sumOf { it.testMethods.size }
                beginStep(
                    "execute-headless",
                    "Running $workerCount headless UI ${plural(workerCount, "test", "tests")}",
                    94,
                    count = workerCount,
                )
                val workerClasspath =
                    buildList {
                        add(testClassesDir)
                        if (mainClassesDir.isDirectory) add(mainClassesDir)
                        // Project src/test/resources precedes fallback robolectric.properties so
                        // project overrides always win.
                        addAll(resourceDirs)
                        add(bundle.testConfigClasspathDir)
                        add(bundle.fallbackRobolectricConfigDir)
                        add(bundle.rClassesJar)
                        addAll(orderedRuntimeLibsWithoutAndroidJar)
                        if (androidJar != null && androidJar.isFile) add(androidJar)
                    }
                        .distinctBy { it.canonicalPath }

                headlessWorkerSpawns += 1
                val workerOutcome =
                    HeadlessWorker.runTests(
                        projectDir = canonicalDir,
                        classpath = workerClasspath,
                        offlineSdkDir = offlineSdkDir,
                        tests =
                            workerClasses.map { tc ->
                                WorkerTestClass(
                                    className = tc.className,
                                    methods = tc.testMethods.map { it.name },
                                )
                            },
                        knownSources = allKnownSources,
                    )
                results += workerOutcome.cases
                if (!workerOutcome.ok && workerOutcome.cases.none { !it.passed && !it.skipped }) {
                    workerFatalError = workerOutcome.errorMessage ?: "Headless test worker failed"
                }
            }

            val skipped = results.count { it.skipped }
            val passed = results.count { it.passed && !it.skipped }
            val failed = results.count { !it.passed && !it.skipped }
            val ranCount = passed + failed
            val totalMs = (System.nanoTime() - startNs) / 1_000_000L
            val allOk = failed == 0 && workerFatalError == null
            finishStep(
                "Ran $ranCount ${plural(ranCount, "test", "tests")}",
                percent = 100,
                count = ranCount,
                status =
                    if (allOk) BuildProgressEvent.STATUS_DONE
                    else BuildProgressEvent.STATUS_FAILED,
            )
            val failureSummary =
                when {
                    workerFatalError != null -> workerFatalError
                    failed == 0 -> null
                    else ->
                        buildString {
                            append("$failed of ${passed + failed} test(s) failed:")
                            for (c in results) {
                                if (!c.passed && !c.skipped) {
                                    append(
                                        "\n  - ${c.className}.${c.methodName}: ${c.failureMessage ?: "failed"}"
                                    )
                                }
                            }
                        }
                }
            TestRunResult(
                ok = allOk,
                passed = passed,
                failed = failed,
                skipped = skipped,
                durationMs = totalMs,
                cases = results,
                errorMessage = failureSummary,
            )
        } catch (e: BuildCancelledException) {
            currentPhaseOpen = false
            throw e
        } catch (t: Throwable) {
            if (currentPhaseOpen) {
                finishStep(currentPhaseLabel, status = BuildProgressEvent.STATUS_FAILED)
            }
            TestRunResult(
                ok = false,
                passed = 0,
                failed = 0,
                durationMs = (System.nanoTime() - startNs) / 1_000_000L,
                diagnostics = ManifestDiagnostics.fromThrowable(t, canonicalDir),
                errorMessage = t.message ?: t::class.simpleName,
            )
        }
    }

    private fun extractFailureLocation(
        failure: Throwable,
        testClassName: String,
        projectDir: File,
        knownSources: List<File>,
    ): String? {
        val frames = failure.stackTrace
        val frame =
            frames.firstOrNull { el ->
                el.lineNumber > 0 &&
                    el.fileName != null &&
                    (el.className == testClassName || el.className.startsWith("$testClassName$"))
            }
                ?: frames.firstOrNull { el ->
                    el.lineNumber > 0 &&
                        el.fileName != null &&
                        el.fileName.endsWith(".kt") &&
                        !el.className.startsWith("kotlin.test.") &&
                        !el.className.startsWith("org.junit.") &&
                        !el.className.startsWith("crow.build.android.TestRunner")
                }
                ?: return null

        val fileName = frame.fileName ?: return null
        val pkgDir = frame.className.substringBeforeLast('.', "").replace('.', '/')
        val matchingFiles = knownSources.filter { it.name == fileName }
        val resolved =
            when {
                matchingFiles.size == 1 -> matchingFiles[0]
                matchingFiles.size > 1 && pkgDir.isNotEmpty() ->
                    matchingFiles.firstOrNull {
                        it.path.replace(File.separatorChar, '/').endsWith("$pkgDir/$fileName")
                    } ?: matchingFiles[0]
                else -> null
            }
        val displayPath =
            resolved?.relativeToOrNull(projectDir)?.path?.replace(File.separatorChar, '/')
                ?: resolved?.absolutePath
                ?: fileName
        return "$displayPath:${frame.lineNumber}"
    }

    private fun resolveHookMethod(
        loader: ClassLoader,
        targetClass: Class<*>,
        hook: HookRef,
    ): Method =
        if (hook.isPrivate) {
            loader.loadClass(hook.ownerClassName).getDeclaredMethod(hook.methodName).apply {
                isAccessible = true
            }
        } else {
            findNoArgMethod(targetClass, hook.methodName)
        }

    private fun findNoArgMethod(clazz: Class<*>, name: String): Method {
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            val found = runCatching { cur.getDeclaredMethod(name) }.getOrNull()
            if (found != null) {
                found.isAccessible = true
                return found
            }
            cur = cur.superclass
        }
        throw NoSuchMethodException("${clazz.name}.$name()")
    }

    private fun discoverTests(classesDir: File, filter: String?): List<DiscoveredTestClass> {
        val query = filter?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        val byInternalName = LinkedHashMap<String, ClassMeta>()

        classesDir
            .walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .sortedBy { it.canonicalPath }
            .forEach { classFile ->
                var internalName = ""
                var superInternalName: String? = null
                var isAbstractOrInterface = false
                var classIgnored = false
                var runWithRunner: String? = null
                val methods = ArrayList<MethodMeta>()

                val reader = ClassReader(classFile.readBytes())
                reader.accept(
                    object : ClassVisitor(Opcodes.ASM9) {
                        override fun visit(
                            version: Int,
                            access: Int,
                            name: String,
                            signature: String?,
                            superName: String?,
                            interfaces: Array<out String>?,
                        ) {
                            internalName = name
                            superInternalName = superName
                            isAbstractOrInterface =
                                (access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE)) != 0
                        }

                        override fun visitAnnotation(
                            desc: String,
                            visible: Boolean,
                        ): AnnotationVisitor? {
                            if (desc in IGNORE_ANNOTATIONS) classIgnored = true
                            if (desc == RUN_WITH_ANNOTATION) {
                                return object : AnnotationVisitor(Opcodes.ASM9) {
                                    override fun visit(name: String?, value: Any?) {
                                        if (name == "value" && value is Type) {
                                            runWithRunner = value.className
                                        }
                                    }
                                }
                            }
                            return null
                        }

                        override fun visitMethod(
                            access: Int,
                            name: String,
                            descriptor: String,
                            signature: String?,
                            exceptions: Array<out String>?,
                        ): MethodVisitor? {
                            if (descriptor != "()V") return null
                            if ((access and Opcodes.ACC_STATIC) != 0) return null
                            var isTest = false
                            var isBefore = false
                            var isAfter = false
                            var isIgnored = false
                            var expectedExc: String? = null
                            return object : MethodVisitor(Opcodes.ASM9) {
                                override fun visitAnnotation(
                                    desc: String,
                                    visible: Boolean,
                                ): AnnotationVisitor? {
                                    when (desc) {
                                        "Lorg/junit/Test;" -> {
                                            isTest = true
                                            return object : AnnotationVisitor(Opcodes.ASM9) {
                                                override fun visit(attrName: String?, value: Any?) {
                                                    if (attrName == "expected" && value is Type) {
                                                        val iname = value.internalName
                                                        if (iname != "org/junit/Test\$None") {
                                                            expectedExc = iname
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        "Lkotlin/test/Test;",
                                        "Lorg/junit/jupiter/api/Test;" -> isTest = true
                                        "Lorg/junit/Before;",
                                        "Lkotlin/test/BeforeTest;",
                                        "Lorg/junit/jupiter/api/BeforeEach;" -> isBefore = true
                                        "Lorg/junit/After;",
                                        "Lkotlin/test/AfterTest;",
                                        "Lorg/junit/jupiter/api/AfterEach;" -> isAfter = true
                                        in IGNORE_ANNOTATIONS -> isIgnored = true
                                    }
                                    return null
                                }

                                override fun visitEnd() {
                                    if (isTest || isBefore || isAfter || isIgnored) {
                                        methods +=
                                            MethodMeta(
                                                ownerInternalName = internalName,
                                                name = name,
                                                isPrivate = (access and Opcodes.ACC_PRIVATE) != 0,
                                                isTest = isTest,
                                                isBefore = isBefore,
                                                isAfter = isAfter,
                                                isIgnored = isIgnored,
                                                expectedExceptionInternalName = expectedExc,
                                            )
                                    }
                                }
                            }
                        }
                    },
                    ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
                )

                if (internalName.isNotEmpty()) {
                    byInternalName[internalName] =
                        ClassMeta(
                            internalName = internalName,
                            superInternalName = superInternalName,
                            isAbstractOrInterface = isAbstractOrInterface,
                            classIgnored = classIgnored,
                            runWithRunner = runWithRunner,
                            methods = methods,
                        )
                }
            }

        val out = ArrayList<DiscoveredTestClass>()
        for (meta in byInternalName.values) {
            if (meta.isAbstractOrInterface) continue
            // Walk superclass chain (base -> subclass) so inherited @Before/@After/@Test methods
            // work.
            val hierarchy = ArrayList<ClassMeta>()
            var cur: ClassMeta? = meta
            while (cur != null) {
                hierarchy += cur
                cur = cur.superInternalName?.let { byInternalName[it] }
            }
            hierarchy.reverse()

            val effectiveTests = LinkedHashMap<String, MethodMeta>()
            val effectiveBefore = LinkedHashMap<String, HookRef>()
            val effectiveAfter = LinkedHashMap<String, HookRef>()
            val anyClassIgnored = hierarchy.any { it.classIgnored }
            val effectiveRunWith = hierarchy.lastOrNull { it.runWithRunner != null }?.runWithRunner

            for (cls in hierarchy) {
                for (m in cls.methods) {
                    val hookKey =
                        if (m.isPrivate) "${m.ownerInternalName}#${m.name}" else "#${m.name}"
                    val hookRef =
                        HookRef(
                            ownerClassName = m.ownerInternalName.replace('/', '.'),
                            methodName = m.name,
                            isPrivate = m.isPrivate,
                        )
                    if (m.isBefore) effectiveBefore[hookKey] = hookRef
                    if (m.isAfter) effectiveAfter[hookKey] = hookRef
                    if (m.isTest) {
                        effectiveTests[m.name] =
                            if (anyClassIgnored) m.copy(isIgnored = true) else m
                    } else if (m.isIgnored && m.name in effectiveTests) {
                        effectiveTests[m.name] =
                            effectiveTests.getValue(m.name).copy(isIgnored = true)
                    }
                }
            }
            if (effectiveTests.isEmpty()) continue

            val fqName = meta.internalName.replace('/', '.')
            val matching =
                if (query == null) {
                    effectiveTests.values.toList()
                } else {
                    effectiveTests.values.filter { m ->
                        fqName.lowercase().contains(query) ||
                            m.name.lowercase().contains(query) ||
                            "$fqName.${m.name}".lowercase().contains(query)
                    }
                }
            if (matching.isNotEmpty()) {
                out +=
                    DiscoveredTestClass(
                        className = fqName,
                        testMethods = matching.sortedBy { it.name },
                        beforeMethods = effectiveBefore.values.toList(),
                        afterMethods = effectiveAfter.values.toList().reversed(),
                        runWithRunner = effectiveRunWith,
                    )
            }
        }
        return out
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
            cfgOut.parentFile.mkdirs()
            cfgOut.writeText(CrowConfigGenerator.generate(resolvedFlavor, isDebug = true))
            generated += cfgOut
        }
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
                    val routesPkg = manifest.routes.packageName ?: "${manifest.packageName}.routes"
                    val outFile = File(genDir, "routes/${routesPkg.replace('.', '/')}/Routes.kt")
                    outFile.parentFile.mkdirs()
                    outFile.writeText(generateRoutes(routeSources, routesPkg))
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
        return generated
    }

    private fun resolveRoutesDir(projectDir: File, manifest: CrowManifest): File? {
        manifest.routes.dir?.let {
            return resolvePath(projectDir, it)
        }
        val pkgPath = manifest.packageName.replace('.', '/')
        return listOf(
                File(projectDir, "src/main/kotlin/$pkgPath/routes"),
                File(projectDir, "src/main/routes"),
                File(projectDir, "src/routes"),
            )
            .firstOrNull { it.isDirectory }
    }

    private fun formatCompileError(prefix: String, diags: List<CompileDiagnostic>): String {
        if (diags.isEmpty()) return prefix
        val details =
            diags.joinToString("\n") { d ->
                val loc = if (d.file != null) "${d.file}:${d.line}:${d.column}: " else ""
                val codeTag = if (!d.code.isNullOrBlank()) "[${d.code}] " else ""
                "  $loc$codeTag${d.message}"
            }
        return "$prefix (${diags.size} diagnostic(s)):\n$details"
    }

    private fun resolvePath(base: File, raw: String): File =
        if (File(raw).isAbsolute) File(raw) else File(base, raw)

    private companion object {
        const val RUN_WITH_ANNOTATION: String = "Lorg/junit/runner/RunWith;"

        val IGNORE_ANNOTATIONS: Set<String> =
            setOf(
                "Lorg/junit/Ignore;",
                "Lkotlin/test/Ignore;",
                "Lorg/junit/jupiter/api/Disabled;",
            )
    }
}

/**
 * Marker class entries identifying each host-shipped test library. Matching by class entry rather
 * than JAR filename prevents `org.robolectric:junit` (`junit-4.18.1.jar`) from masking real
 * `junit:junit`, while still omitting the host JAR when a project declares its own version.
 */
private val HOST_TEST_LIBRARY_MARKERS: List<String> =
    listOf(
        "org/junit/runner/Description.class",
        "org/hamcrest/Matcher.class",
        "kotlin/test/junit/JUnitAsserter.class",
        "kotlin/test/AssertionsKt.class",
        "org/opentest4j/AssertionFailedError.class",
        "kotlin/Unit.class",
    )

/** Source of the host daemon's classpath; overridable in tests to simulate `installDist` libs. */
internal var hostTestClasspathProvider: () -> List<File> = ::currentJvmClasspath

private fun currentJvmClasspath(): List<File> =
    System.getProperty("java.class.path")
        .orEmpty()
        .split(File.pathSeparator)
        .filter { it.isNotBlank() }
        .map(::File)

private fun markersPresentIn(entry: File, remaining: Set<String>): Set<String> {
    if (remaining.isEmpty()) return emptySet()
    val found = LinkedHashSet<String>()
    if (entry.isDirectory) {
        for (marker in remaining) {
            if (File(entry, marker).isFile) found += marker
        }
    } else if (entry.isFile && entry.extension.equals("jar", ignoreCase = true)) {
        runCatching {
            java.util.zip.ZipFile(entry).use { zip ->
                for (marker in remaining) {
                    if (zip.getEntry(marker) != null) found += marker
                }
            }
        }
    }
    return found
}

private fun isCandidateHostTestJar(file: File): Boolean =
    file.isFile &&
        file.extension.equals("jar", ignoreCase = true) &&
        (file.name.contains("kotlin-test") ||
            file.name.contains("junit") ||
            file.name.contains("hamcrest") ||
            file.name.contains("opentest4j") ||
            file.name.contains("kotlin-stdlib"))

/**
 * The test libraries Crow itself ships with (`junit:junit`, `hamcrest`, `kotlin-test`,
 * `kotlin-test-junit`, `opentest4j`, `kotlin-stdlib`), filtered so any library already provided by
 * [existingClasspath] is omitted and a project that declares its own JUnit version never gets two.
 */
internal fun hostTestLibraries(
    existingClasspath: List<File> = emptyList(),
    hostClasspath: List<File> = hostTestClasspathProvider(),
): List<File> {
    val allMarkers = HOST_TEST_LIBRARY_MARKERS.toSet()
    val covered = LinkedHashSet<String>()
    for (entry in existingClasspath) {
        if (covered.size == allMarkers.size) break
        covered += markersPresentIn(entry, allMarkers - covered)
    }
    val selected = ArrayList<File>()
    for (candidate in hostClasspath) {
        if (!isCandidateHostTestJar(candidate)) continue
        val provided = markersPresentIn(candidate, allMarkers)
        if (provided.isEmpty()) continue
        if (provided.any { it !in covered }) {
            selected += candidate
            covered += provided
        }
    }
    return selected
}
