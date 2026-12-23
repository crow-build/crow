package crow.build.live

import crow.build.android.AdbDirectSocket
import crow.build.android.AndroidSdkLocator
import crow.build.android.androidBuildRoot
import crow.build.android.clientEnvLookup
import crow.build.android.flavorRuntimeQuery
import crow.build.android.InProcessD8
import crow.build.android.K2BuildCompiler
import crow.build.android.R8Toolchain
import crow.build.resolve.CrowLock
import crow.build.resolve.MavenResolver
import crow.build.resolve.ResolvedGraphCache
import crow.codegen.app.CrowConfigGenerator
import crow.codegen.app.CrowSourceLayout
import crow.codegen.manifest.ResolvedFlavorManifest
import crow.codegen.manifest.ManifestLoader
import crow.live.AndroidHotReloadClient
import crow.live.HotReloadOutcome
import crow.live.IncrementalHotReloader
import crow.live.WarmK2Compiler
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Options for a Tier-2 single-file incremental hot reload via [Tier2HotReloadService].
 *
 * @property changedFiles Explicit changed `.kt` files to compile incrementally; when empty,
 *   [Tier2HotReloadService] automatically detects modified `.kt` files since the last reload.
 * @property host Target `CrowDevAgent` host (default `127.0.0.1`).
 * @property port Target `CrowDevAgent` TCP port (default `19876`).
 * @property minSdk Optional override for Android `minSdk` passed to `InProcessD8`.
 * @property androidSdkDir Optional explicit Android SDK directory override.
 * @property cacheDir Cache directory used for Maven/AAR resolution and D8 caches.
 * @property crowCompilerPluginJar Optional explicit path to `crow-compiler.jar`.
 * @property extraClasspath Additional compile/dex classpath entries.
 * @property keepAlive Whether to keep a persistent TCP socket open to `CrowDevAgent`.
 * @property dexCompilerOverride Optional custom dexer callback (defaults to offline
 *   [InProcessD8.dexDelta]).
 * @property flavor Product flavor the running app was built with (`crow dev --flavor`), so the
 *   session compiles `src/<flavor>` and reads that flavor's build output.
 * @property versionCodeOverride `--version-code` the running app was built with.
 * @property versionNameOverride `--version-name` the running app was built with.
 * @property env The `crow` client's environment for `${env:...}` expansion in `CrowConfig`
 *   (`null` uses this process's environment).
 */
public data class Tier2HotReloadOptions(
    public val changedFiles: List<File> = emptyList(),
    public val host: String = "127.0.0.1",
    public val port: Int = 19876,
    public val minSdk: Int? = null,
    public val androidSdkDir: File? = null,
    public val cacheDir: File = MavenResolver.defaultCacheDir(),
    public val crowCompilerPluginJar: File? = K2BuildCompiler.findCrowCompilerPluginJar(),
    public val extraClasspath: List<File> = emptyList(),
    public val keepAlive: Boolean = true,
    public val dexCompilerOverride:
        ((classFiles: List<File>, outputDir: File, minSdk: Int) -> File)? =
        null,
    public val flavor: String? = null,
    public val versionCodeOverride: Int? = null,
    public val versionNameOverride: String? = null,
    public val env: Map<String, String>? = null,
    /**
     * When set, connects directly through adb's own protocol (`host:transport:<adbSerial>` then
     * `localabstract:crow-dev:<adbApplicationId>`) without `adb forward` (`AGENTIC-CLOUD.md §5.3`).
     */
    public val adbApplicationId: String? = null,
    /** Optional ADB device serial paired with [adbApplicationId]. */
    public val adbSerial: String? = null,
)

/**
 * Persistent coordinator for Tier-2 single-file incremental delta-DEX hot reloads across
 * `crow-daemon` (`live/dev`, `live/reload`) and `crow mcp` (`crow_hot_reload`).
 *
 * Maintains a warm [IncrementalHotReloader] (with cached project `.class` directory + ASM
 * normalized bytecode hashes), an offline [InProcessD8] driver, and a persistent keep-alive
 * [AndroidHotReloadClient] per `(projectDir, host, port)` session.
 */
public class Tier2HotReloadService : AutoCloseable {
    private data class SessionKey(
        val projectPath: String,
        val host: String,
        val port: Int,
    )

    private class ProjectSession(
        val projectDir: File,
        val sessionFingerprint: String,
        val moduleName: String,
        val minSdk: Int,
        val sourceRoots: List<File>,
        val excludedSourceDirs: Set<String>,
        val classpathJars: List<File>,
        val androidJar: File?,
        val d8: InProcessD8?,
        val reloader: IncrementalHotReloader,
        val pushClient: AndroidHotReloadClient,
    ) : AutoCloseable {
        val lock = Any()
        val lastFileHashes = LinkedHashMap<String, String>()

        override fun close() {
            runCatching { pushClient.close() }
            runCatching { reloader.close() }
        }
    }

    internal var graphCache: ResolvedGraphCache = ResolvedGraphCache()

    private val sessions = ConcurrentHashMap<SessionKey, ProjectSession>()
    private val sessionCreationLocks = ConcurrentHashMap<SessionKey, Any>()

    /** Number of currently cached hot-reload sessions (exposed for DS-35 session-ownership tests). */
    internal fun activeSessionCount(): Int = sessions.size

    /**
     * Executes a Tier-2 incremental hot reload for [projectDir] and pushes the minimal delta
     * `classes.dex` to `CrowDevAgent` at `[options.host]:[options.port]`.
     */
    public fun reload(
        projectDir: File,
        options: Tier2HotReloadOptions = Tier2HotReloadOptions(),
    ): HotReloadOutcome {
        val totalStart = System.nanoTime()
        val validatedHost =
            try {
                LoopbackHostValidator.normalizeAndRequireLoopback(options.host)
            } catch (e: IllegalArgumentException) {
                return errorOutcome(
                    totalStart = totalStart,
                    message = e.message ?: "Invalid host '${options.host}'",
                )
            }
        val normalizedOptions =
            if (validatedHost == options.host) options else options.copy(host = validatedHost)
        val canonicalDir = projectDir.canonicalFile
        if (!canonicalDir.isDirectory) {
            return errorOutcome(
                totalStart = totalStart,
                message = "Project directory does not exist: ${canonicalDir.absolutePath}",
            )
        }

        val session =
            try {
                getOrCreateSession(canonicalDir, normalizedOptions)
            } catch (t: Throwable) {
                return errorOutcome(
                    totalStart = totalStart,
                    message =
                        t.message
                            ?: t::class.simpleName
                            ?: "Failed to initialize Tier-2 hot-reload session",
                )
            }

        return synchronized(session.lock) {
            val allKt = collectKotlinSources(session.sourceRoots, session.excludedSourceDirs)
            if (allKt.isEmpty()) {
                return@synchronized errorOutcome(
                    totalStart = totalStart,
                    message =
                        "No Kotlin (.kt) source files found under ${canonicalDir.absolutePath}",
                )
            }

            val currentDigests = LinkedHashMap<String, String>(allKt.size)
            for (f in allKt) {
                currentDigests[f.canonicalPath] = sha256File(f)
            }

            val deletedSources = session.lastFileHashes.keys - currentDigests.keys
            val explicitChanged =
                options.changedFiles
                    .map {
                        if (it.isAbsolute) it.canonicalFile
                        else File(canonicalDir, it.path).canonicalFile
                    }
                    .filter { it.isFile && it.extension == "kt" }
                    .distinctBy { it.canonicalPath }

            val targetChanged: List<File> =
                when {
                    deletedSources.isNotEmpty() -> {
                        // A source file was deleted: purge stale cached .class files and recompile
                        // cleanly.
                        session.reloader.warmUp(allKt)
                        allKt
                    }
                    explicitChanged.isNotEmpty() -> explicitChanged
                    session.reloader.isInitialized && session.lastFileHashes.isNotEmpty() -> {
                        allKt.filter { f ->
                            val path = f.canonicalPath
                            session.lastFileHashes[path] != currentDigests[path]
                        }
                    }
                    else -> allKt
                }

            // Fast short-circuit when auto-detecting and zero source files changed or were deleted.
            if (
                explicitChanged.isEmpty() &&
                    deletedSources.isEmpty() &&
                    targetChanged.isEmpty() &&
                    session.reloader.isInitialized
            ) {
                val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
                return@synchronized HotReloadOutcome(
                    ok = true,
                    skippedNoOp = true,
                    incremental = true,
                    compileMs = 0L,
                    diffMs = 0L,
                    dexMs = 0L,
                    pushMs = 0L,
                    applyMs = 0L,
                    totalMs = totalMs,
                    changedClassCount = 0,
                    dexBytes = 0,
                    reloadedKeys = emptyList(),
                    message = "No source changes detected; skipped hot reload",
                )
            }

            val effectiveMinSdk = options.minSdk ?: session.minSdk
            val dexFn: (List<File>, File, Int) -> File =
                options.dexCompilerOverride
                    ?: { classFiles, outDir, minSdk ->
                        val d8 =
                            session.d8
                                ?: throw IllegalStateException(
                                    "Android build-tools d8.jar not found. Set ANDROID_HOME or configure androidSdkDir."
                                )
                        d8.dexDelta(
                            classFiles = classFiles,
                            classpathJars = session.classpathJars,
                            androidJar = session.androidJar,
                            outputDir = outDir,
                            minSdk = minSdk,
                        )
                    }

            val outcome =
                if (deletedSources.isNotEmpty()) {
                    // After purging deleted .class files, perform a full compile & delta push of
                    // remaining sources.
                    val fullOutcome =
                        session.reloader.reload(
                            changedFiles = allKt,
                            allSourceFiles = allKt,
                            minSdk = effectiveMinSdk,
                            dexCompiler = dexFn,
                            pushClient = session.pushClient,
                        )
                    if (fullOutcome.skippedNoOp) {
                        fullOutcome.copy(
                            skippedNoOp = false,
                            message =
                                "Purged ${deletedSources.size} deleted source file(s) from hot-reload cache",
                        )
                    } else {
                        fullOutcome
                    }
                } else {
                    session.reloader.reload(
                        changedFiles = targetChanged,
                        allSourceFiles = allKt,
                        minSdk = effectiveMinSdk,
                        dexCompiler = dexFn,
                        pushClient = session.pushClient,
                    )
                }

            if (outcome.ok) {
                session.lastFileHashes.clear()
                session.lastFileHashes.putAll(currentDigests)
            }
            outcome
        }
    }

    /**
     * Seeds or warms up the session for [projectDir] without pushing to a device, recording
     * baseline class hashes and source digests so the next edit is a pure single-file delta.
     */
    public fun warmUp(
        projectDir: File,
        options: Tier2HotReloadOptions = Tier2HotReloadOptions(),
    ): Boolean {
        val validatedHost = LoopbackHostValidator.normalizeAndRequireLoopback(options.host)
        val normalizedOptions =
            if (validatedHost == options.host) options else options.copy(host = validatedHost)
        val canonicalDir = projectDir.canonicalFile
        if (!canonicalDir.isDirectory) return false
        val session = getOrCreateSession(canonicalDir, normalizedOptions)
        return synchronized(session.lock) {
            val allKt = collectKotlinSources(session.sourceRoots, session.excludedSourceDirs)
            if (allKt.isEmpty()) return@synchronized false
            if (!session.reloader.isInitialized) {
                val res = session.reloader.warmUp(allKt)
                if (res !is crow.live.CompileResult.Success) return@synchronized false
            }
            session.lastFileHashes.clear()
            for (f in allKt) {
                session.lastFileHashes[f.canonicalPath] = sha256File(f)
            }
            true
        }
    }

    /** Closes and removes any cached hot-reload session for [projectDir] / [host] / [port]. */
    public fun closeSession(
        projectDir: File,
        host: String = "127.0.0.1",
        port: Int = 19876,
    ) {
        val key = SessionKey(projectDir.canonicalPath, host, port)
        val createLock = sessionCreationLocks.computeIfAbsent(key) { Any() }
        val removed = synchronized(createLock) { sessions.remove(key) }
        if (removed != null) {
            synchronized(removed.lock) { removed.close() }
        }
    }

    /** Closes all active hot-reload sessions and their persistent keep-alive sockets. */
    override fun close() {
        val snapshot = sessions.values.toList()
        sessions.clear()
        for (s in snapshot) {
            runCatching { synchronized(s.lock) { s.close() } }
        }
    }

    private fun getOrCreateSession(
        canonicalDir: File,
        options: Tier2HotReloadOptions,
    ): ProjectSession {
        val key = SessionKey(canonicalDir.canonicalPath, options.host, options.port)
        val createLock = sessionCreationLocks.computeIfAbsent(key) { Any() }
        return synchronized(createLock) {
            val manifestFile = ManifestLoader.findManifestFile(canonicalDir)
            val resolvedFlavor =
                manifestFile?.let {
                    ManifestLoader.load(canonicalDir)
                        .manifest
                        .resolveFlavor(
                            flavorName = options.flavor,
                            versionCodeOverride = options.versionCodeOverride,
                            versionNameOverride = options.versionNameOverride,
                            envLookup = clientEnvLookup(options.env),
                        )
                }
            val currentFingerprint =
                computeSessionFingerprint(canonicalDir, resolvedFlavor, options)

            val existing = sessions[key]
            if (existing != null && existing.sessionFingerprint == currentFingerprint) {
                return@synchronized existing
            }

            if (existing != null) {
                // Wait for any in-flight reload on the old session before replacing its shared
                // cache dir.
                synchronized(existing.lock) {
                    existing.close()
                }
            }
            val created = buildSession(canonicalDir, resolvedFlavor, currentFingerprint, options)
            sessions[key] = created
            created
        }
    }

    private fun cachedRJarFor(canonicalDir: File, flavor: String?): File? =
        listOf(
                File(androidBuildRoot(canonicalDir, flavor, "debug"), "r-classes.jar"),
                File(androidBuildRoot(canonicalDir, flavor, "release"), "r-classes.jar"),
            )
            .firstOrNull { it.isFile }

    private fun computeSessionFingerprint(
        canonicalDir: File,
        resolved: ResolvedFlavorManifest?,
        options: Tier2HotReloadOptions,
    ): String {
        val manifest = resolved?.manifest
        val cachedRJar = cachedRJarFor(canonicalDir, resolved?.flavorName)
        val rJarSig =
            cachedRJar?.let { "${it.canonicalPath}:${it.length()}:${it.lastModified()}" } ?: "none"
        return buildString {
            append(manifest?.manifestHash() ?: "no-manifest").append('|')
            append(resolved?.flavorName.orEmpty()).append('|')
            // CrowConfig contents (expanded env values) only as a digest, never stored raw.
            append(resolved?.let { sha256Text(CrowConfigGenerator.generate(it, isDebug = true)) } ?: "")
                .append('|')
            append(rJarSig).append('|')
            append(options.minSdk).append('|')
            append(options.androidSdkDir?.canonicalPath ?: "auto").append('|')
            append(options.cacheDir.canonicalPath).append('|')
            append(options.crowCompilerPluginJar?.canonicalPath ?: "none").append('|')
            append(options.keepAlive).append('|')
            append(options.extraClasspath.joinToString(",") { it.canonicalPath })
        }
    }

    private fun buildSession(
        canonicalDir: File,
        resolved: ResolvedFlavorManifest?,
        sessionFingerprint: String,
        options: Tier2HotReloadOptions,
    ): ProjectSession {
        val manifest = resolved?.manifest
        val flavor = resolved?.flavorName?.takeIf { it.isNotEmpty() }
        val pluginJar = options.crowCompilerPluginJar ?: File("crow-compiler-missing.jar")
        val minSdk = options.minSdk ?: manifest?.android?.minSdk ?: 26
        val compileSdk = manifest?.android?.compileSdk ?: 36
        val compileSdkMinor = manifest?.android?.compileSdkMinor ?: 0
        // The app's own module name, so internal members mangle the same as in the installed APK.
        val moduleName =
            (manifest?.kotlinModuleName ?: canonicalDir.name.replace(Regex("[^A-Za-z0-9_]"), "_"))
                .ifBlank { "crow_app" }

        val resolvedJars = ArrayList<File>()
        val sourceRoots = ArrayList<File>()
        val excludedSourceDirs = HashSet<String>()

        if (resolved != null && manifest != null) {
            val runtimeQuery = flavorRuntimeQuery(manifest, flavor)
            val lockFile = File(canonicalDir, CrowLock.FILENAME)
            val graph =
                graphCache.get(
                    projectDir = canonicalDir,
                    manifest = manifest,
                    query = runtimeQuery,
                    extraDependencies = emptyMap(),
                    cacheDir = options.cacheDir,
                    lockFile = lockFile,
                    locked = false,
                )
                    ?: run {
                        val existingLock = CrowLock.readOrNull(lockFile)
                        val resolver = MavenResolver(cacheDir = options.cacheDir)
                        val fresh =
                            resolver.resolve(
                                projectDir = canonicalDir,
                                manifest = manifest,
                                query = runtimeQuery,
                                existingLock = existingLock,
                                locked = false,
                            )
                        if (fresh.lock != existingLock) {
                            runCatching { fresh.lock.writeTo(lockFile) }
                        }
                        graphCache.put(
                            projectDir = canonicalDir,
                            manifest = manifest,
                            query = runtimeQuery,
                            extraDependencies = emptyMap(),
                            cacheDir = options.cacheDir,
                            lockFile = lockFile,
                            locked = false,
                            graph = fresh,
                        )
                        fresh
                    }
            resolvedJars.addAll(graph.classpathJars)
            val layout = CrowSourceLayout(canonicalDir, manifest, flavor)
            sourceRoots.addAll(layout.mainRoots)
            excludedSourceDirs.addAll(layout.excludedDirs)
            // CrowConfig for the running flavor, as the build generated it, so code using it
            // compiles in the session.
            val cfgPkg = manifest.packageName.ifBlank { resolved.applicationId }
            val cfgFile =
                File(
                    canonicalDir,
                    ".crow/build/live/gen/config/${cfgPkg.replace('.', '/')}/CrowConfig.kt",
                )
            cfgFile.parentFile.mkdirs()
            cfgFile.writeText(CrowConfigGenerator.generate(resolved, isDebug = true))
            sourceRoots.add(cfgFile)
        } else {
            val kotlinDir = File(canonicalDir, "src/main/kotlin")
            val mainDir = File(canonicalDir, "src/main")
            val srcDir = File(canonicalDir, "src")
            when {
                kotlinDir.isDirectory -> sourceRoots.add(kotlinDir)
                mainDir.isDirectory -> sourceRoots.add(mainDir)
                srcDir.isDirectory -> {
                    sourceRoots.add(srcDir)
                    excludedSourceDirs.add(File(srcDir, "test").canonicalPath)
                    excludedSourceDirs.add(File(srcDir, "androidTest").canonicalPath)
                }
                else -> sourceRoots.add(canonicalDir)
            }
        }

        val sdkTools = runCatching {
            AndroidSdkLocator.locate(
                projectDir = canonicalDir,
                explicitSdkDir = options.androidSdkDir,
            )
        }
            .getOrNull()
        val androidJar = sdkTools?.let {
            runCatching { it.androidJar(compileSdk, compileSdkMinor) }.getOrNull()
        }
        // The app's own D8 (R8Toolchain), so a delta dexes like the build it lands in. Falling back
        // to the build-tools D8 here is harmless: only synthetic names inside the delta differ.
        val d8 = sdkTools?.let {
            InProcessD8(R8Toolchain.jar(options.cacheDir, it.d8Jar) {}, options.cacheDir)
        }

        val cachedRJar = cachedRJarFor(canonicalDir, flavor)

        // An app compiles against its own resolved jars, as in its build: with the daemon's
        // classpath too, app code could resolve the daemon's library versions (the compiler,
        // kotlinx, crow-build) and a reload could compile where the build doesn't. Without a
        // manifest there are no resolved jars, so the daemon's classpath stands in.
        val daemonCp =
            if (manifest != null) {
                emptyList()
            } else {
                System.getProperty("java.class.path")
                    .orEmpty()
                    .split(File.pathSeparator)
                    .filter { it.isNotBlank() }
                    .map(::File)
                    .filter { it.exists() }
            }

        val runtimeJars =
            K2BuildCompiler.ensureKotlinStdlibOnClasspath(resolvedJars + options.extraClasspath)
        val compileCp = buildList {
            if (androidJar != null && androidJar.isFile) add(androidJar)
            if (cachedRJar != null) add(cachedRJar)
            addAll(runtimeJars)
            addAll(daemonCp)
        }
            .distinctBy { it.canonicalPath }

        val dexClasspathJars = buildList {
            if (cachedRJar != null) add(cachedRJar)
            addAll(runtimeJars)
        }
            .distinctBy { it.canonicalPath }

        val compiler = WarmK2Compiler(pluginJar, compileCp)
        val reloaderCacheDir =
            File(canonicalDir, ".crow/build/live/classes").apply {
                if (exists()) deleteRecursively()
                mkdirs()
            }
        val reloader =
            IncrementalHotReloader(
                compiler = compiler,
                moduleName = moduleName,
                classesCacheDir = reloaderCacheDir,
            )

        // Seed from existing debug APK classes directory if present so the first edit is instant.
        val debugClassesDir = File(androidBuildRoot(canonicalDir, flavor, "debug"), "classes")
        if (debugClassesDir.isDirectory) {
            reloader.seedFromClassesDir(debugClassesDir)
            reloader.recordCompiledSources(collectKotlinSources(sourceRoots, excludedSourceDirs))
        }
        // Generated code (routes, the DI graph) that the session doesn't compile itself still uses
        // the app's classes: index it so an edit it depends on restarts the app.
        reloader.indexInstalledReferences(debugClassesDir)

        val adbAppId = options.adbApplicationId?.takeIf { it.isNotBlank() }
        val adbSerial = options.adbSerial?.takeIf { it.isNotBlank() }
        val adbEnv = options.env
        val pushClient =
            AndroidHotReloadClient(
                compiler = compiler,
                androidSdkDir =
                    sdkTools?.sdkDir
                        ?: File(System.getProperty("user.home"), "Library/Android/sdk"),
                port = options.port,
                host = options.host,
                keepAlive = options.keepAlive,
                socketFactory =
                    if (adbAppId != null) {
                        {
                            AdbDirectSocket.openDevAgentTcpSocket(
                                applicationId = adbAppId,
                                serial = adbSerial,
                                env = adbEnv,
                            )
                        }
                    } else {
                        null
                    },
            )

        return ProjectSession(
            projectDir = canonicalDir,
            sessionFingerprint = sessionFingerprint,
            moduleName = moduleName,
            minSdk = minSdk,
            sourceRoots = sourceRoots,
            excludedSourceDirs = excludedSourceDirs,
            classpathJars = dexClasspathJars,
            androidJar = androidJar,
            d8 = d8,
            reloader = reloader,
            pushClient = pushClient,
        )
    }

    private fun collectKotlinSources(
        roots: List<File>,
        excludedDirPaths: Set<String> = emptySet(),
    ): List<File> =
        roots
            .flatMap { r ->
                if (r.isDirectory) {
                    r.walkTopDown()
                        .onEnter { dir -> dir.canonicalPath !in excludedDirPaths }
                        .filter { it.isFile && it.extension == "kt" }
                        .toList()
                } else if (r.isFile && r.extension == "kt") {
                    listOf(r)
                } else {
                    emptyList()
                }
            }
            .distinctBy { it.canonicalPath }
            .sortedBy { it.canonicalPath }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4])
            sb.append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private fun sha256Text(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
        return digest.joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }
    }

    private fun errorOutcome(totalStart: Long, message: String): HotReloadOutcome =
        HotReloadOutcome(
            ok = false,
            skippedNoOp = false,
            incremental = false,
            compileMs = 0L,
            diffMs = 0L,
            dexMs = 0L,
            pushMs = 0L,
            applyMs = 0L,
            totalMs = (System.nanoTime() - totalStart) / 1_000_000L,
            changedClassCount = 0,
            dexBytes = 0,
            reloadedKeys = emptyList(),
            message = message,
        )

    private companion object {
        private val HEX: CharArray = "0123456789abcdef".toCharArray()
    }
}
