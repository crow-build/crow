package crow.build.android

import crow.build.resolve.MavenResolver
import java.io.File
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile

/** Result of an in-process offline `D8` invocation. */
public data class D8Outcome(
    public val dexFiles: List<File>,
    public val durationMs: Long,
    public val cachedLibCount: Int,
    public val freshlyDexedLibCount: Int,
)

/**
 * Offline-first in-process `D8` driver (`BUILD.md`).
 *
 * Loads a D8 jar ([R8Toolchain]'s pinned R8, or the SDK build-tools `lib/d8.jar`) inside an
 * isolated cached [URLClassLoader] (with parent [ClassLoader.getPlatformClassLoader] so ASM/Kotlin
 * classes never conflict) and invokes `com.android.tools.r8.D8.run(D8Command)` directly in-process
 * — zero subprocess spawn, 100% offline.
 *
 * Includes a global SHA-256 per-library intermediate DEX cache (`<cacheDir>/dex/<d8
 * version>/min<minSdk>-<mode>/`) so dependency JARs are only dexed once per D8 version and merged
 * with app classes on every build.
 */
public class InProcessD8(
    private val d8Jar: File,
    private val cacheDir: File,
) {
    /**
     * Dexes [appClassDirsOrJars] together with [libraryJars] (pre-dexed and cached per SHA-256)
     * into [outputDir] containing `classes.dex` (and `classes2.dex`, ... if multidex).
     */
    public fun dexAndMerge(
        appClassDirsOrJars: List<File>,
        libraryJars: List<File>,
        androidJar: File,
        outputDir: File,
        minSdk: Int = 26,
        release: Boolean = false,
    ): D8Outcome =
        dexAndMerge(
            appClassDirsOrJars = appClassDirsOrJars,
            libraryJars = libraryJars,
            androidJar = androidJar,
            outputDir = outputDir,
            minSdk = minSdk,
            release = release,
            onProgress = {},
        )

    internal fun dexAndMerge(
        appClassDirsOrJars: List<File>,
        libraryJars: List<File>,
        androidJar: File,
        outputDir: File,
        minSdk: Int = 26,
        release: Boolean = false,
        libraryLabels: Map<String, String> = emptyMap(),
        onProgress: (String) -> Unit = {},
        onProgressEvent: (BuildProgressEvent) -> Unit = {},
    ): D8Outcome {
        val startNs = System.nanoTime()
        if (outputDir.exists()) outputDir.deleteRecursively()
        outputDir.mkdirs()

        val validLibs =
            libraryJars
                .filter { it.isFile && it.length() > 0L }
                .distinctBy { it.canonicalPath }
                .sortedBy { it.canonicalPath }

        val appInputs = collectClassFilesAndJars(appClassDirsOrJars)
        require(appInputs.isNotEmpty() || validLibs.isNotEmpty()) {
            "No .class or .jar inputs provided to InProcessD8"
        }

        fun emit(ev: BuildProgressEvent) {
            onProgress(ev.message)
            onProgressEvent(ev)
        }

        // 1. Pre-dex each uncached library JAR once into the global SHA-256 DEX cache
        // (intermediate mode). Cached JARs emit zero progress events so cache hits never flash.
        val libCacheDir = libraryDexCacheDir(cacheDir, d8Jar, minSdk, release)
        val libWithCache =
            validLibs.map { lib ->
                BuildCancellation.checkCancelled()
                val sha = MavenResolver.cachedSha256Hex(lib)
                Triple(lib, sha, File(libCacheDir, "$sha.dex.zip"))
            }
        val toPreDexTotal = libWithCache.count { (_, _, zip) -> !zip.isFile || zip.length() <= 0L }
        val unitLabel = if (toPreDexTotal == 1) "jar" else "jars"
        var cachedLibs = 0
        var freshLibs = 0
        val preDexedArchives = ArrayList<File>(validLibs.size)

        for ((lib, sha, cachedDexZip) in libWithCache) {
            BuildCancellation.checkCancelled()
            if (cachedDexZip.isFile && cachedDexZip.length() > 0L) {
                cachedLibs++
                preDexedArchives += cachedDexZip
            } else {
                val displayName = libraryLabels[lib.canonicalPath] ?: lib.name
                val doneBefore = freshLibs
                emit(
                    BuildProgressEvent(
                        phase = "dex",
                        message = "Dexing $doneBefore/$toPreDexTotal $unitLabel: $displayName",
                        percent = 84 + ((doneBefore * 5) / toPreDexTotal.coerceAtLeast(1)).coerceIn(0, 5),
                        status = BuildProgressEvent.STATUS_RUNNING,
                        done = doneBefore.toLong(),
                        total = toPreDexTotal.toLong(),
                        item = displayName,
                        unit = unitLabel,
                        label = "Dexing",
                    )
                )
                val tmpZip =
                    File(
                        libCacheDir,
                        "$sha.tmp-${ProcessHandle.current().pid()}-${tmpCounter.incrementAndGet()}.zip",
                    )
                tmpZip.parentFile?.mkdirs()
                try {
                    val args =
                        ArrayList<String>().apply {
                            add(if (release) "--release" else "--debug")
                            add("--intermediate")
                            add("--min-api")
                            add(minSdk.toString())
                            add("--lib")
                            add(androidJar.absolutePath)
                            for (other in validLibs) {
                                if (other.canonicalPath != lib.canonicalPath) {
                                    add("--classpath")
                                    add(other.absolutePath)
                                }
                            }
                            add("--output")
                            add(tmpZip.absolutePath)
                            add(lib.absolutePath)
                        }
                    runD8InProcess(args)
                    moveFileAtomically(tmpZip, cachedDexZip)
                } finally {
                    if (tmpZip.exists()) runCatching { tmpZip.delete() }
                }
                freshLibs++
                preDexedArchives += cachedDexZip
            }
        }
        if (toPreDexTotal > 0) {
            emit(
                BuildProgressEvent(
                    phase = "dex",
                    message = "Dexing $freshLibs/$toPreDexTotal $unitLabel",
                    percent = 89,
                    status = BuildProgressEvent.STATUS_RUNNING,
                    done = freshLibs.toLong(),
                    total = toPreDexTotal.toLong(),
                    unit = unitLabel,
                    label = "Dexing",
                )
            )
        }

        // 2. For debug builds on native-multidex APIs (minSdk >= 21), pre-merge the library DEX
        // archives once into the global cache and only dex app classes on each edit, avoiding a
        // full multi-megabyte library DEX merge on every Kotlin edit. Release builds and minSdk <
        // 21 keep a single merged pass for minimal dex count.
        if (!release && minSdk >= 21 && preDexedArchives.isNotEmpty()) {
            val libShas = libWithCache.map { (_, sha, _) -> sha }
            val mergedLibDir =
                ensureMergedLibraryDex(
                    libCacheDir = libCacheDir,
                    libShas = libShas,
                    preDexedArchives = preDexedArchives,
                    minSdk = minSdk,
                    emitProgress = toPreDexTotal > 0,
                    emit = ::emit,
                )
            if (appInputs.isNotEmpty()) {
                if (toPreDexTotal > 0) {
                    emit(
                        BuildProgressEvent(
                            phase = "dex",
                            message = "Dexing app classes",
                            percent = 89,
                            status = BuildProgressEvent.STATUS_RUNNING,
                        )
                    )
                }
                val appArgs =
                    ArrayList<String>().apply {
                        add("--debug")
                        add("--min-api")
                        add(minSdk.toString())
                        add("--lib")
                        add(androidJar.absolutePath)
                        for (lib in validLibs) {
                            add("--classpath")
                            add(lib.absolutePath)
                        }
                        add("--output")
                        add(outputDir.absolutePath)
                        for (inp in appInputs) add(inp.absolutePath)
                    }
                runD8InProcess(appArgs)
            }
            val appDexFiles =
                outputDir
                    .listFiles()
                    ?.filter { it.isFile && it.extension == "dex" }
                    ?.sortedWith(compareBy({ dexIndexOf(it.name) }, { it.name }))
                    .orEmpty()
            val libDexFiles =
                mergedLibDir
                    .listFiles()
                    ?.filter { it.isFile && it.extension == "dex" }
                    ?.sortedWith(compareBy({ dexIndexOf(it.name) }, { it.name }))
                    .orEmpty()
            check(libDexFiles.isNotEmpty()) {
                "Cached pre-merged library DEX directory has no .dex files: ${mergedLibDir.absolutePath}"
            }
            var nextIndex = appDexFiles.size + 1
            for (libDex in libDexFiles) {
                val targetName = if (nextIndex == 1) "classes.dex" else "classes$nextIndex.dex"
                Files.copy(
                    libDex.toPath(),
                    File(outputDir, targetName).toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
                nextIndex++
            }
        } else {
            // Dex app classes into an intermediate archive (so desugaring has full classpath), then
            // merge. Only report these sub-stages when cold pre-dexing ran so warm builds stay
            // calm.
            val finalInputs = ArrayList<File>()
            val tmpAppDexDir = Files.createTempDirectory("crow-app-dex-").toFile()
            try {
                if (appInputs.isNotEmpty()) {
                    if (toPreDexTotal > 0) {
                        emit(
                            BuildProgressEvent(
                                phase = "dex",
                                message = "Dexing app classes",
                                percent = 89,
                                status = BuildProgressEvent.STATUS_RUNNING,
                            )
                        )
                    }
                    val appDexZip = File(tmpAppDexDir, "app.dex.zip")
                    val appArgs =
                        ArrayList<String>().apply {
                            add(if (release) "--release" else "--debug")
                            if (preDexedArchives.isNotEmpty()) add("--intermediate")
                            add("--min-api")
                            add(minSdk.toString())
                            add("--lib")
                            add(androidJar.absolutePath)
                            for (lib in validLibs) {
                                add("--classpath")
                                add(lib.absolutePath)
                            }
                            add("--output")
                            add(
                                if (preDexedArchives.isNotEmpty()) appDexZip.absolutePath
                                else outputDir.absolutePath
                            )
                            for (inp in appInputs) add(inp.absolutePath)
                        }
                    runD8InProcess(appArgs)
                    if (preDexedArchives.isNotEmpty()) {
                        finalInputs += appDexZip
                    }
                }

                if (preDexedArchives.isNotEmpty()) {
                    finalInputs.addAll(preDexedArchives)
                    if (toPreDexTotal > 0) {
                        emit(
                            BuildProgressEvent(
                                phase = "dex",
                                message = "Merging ${finalInputs.size} dex archives",
                                percent = 89,
                                status = BuildProgressEvent.STATUS_RUNNING,
                            )
                        )
                    }
                    val mergeArgs =
                        ArrayList<String>().apply {
                            add(if (release) "--release" else "--debug")
                            add("--min-api")
                            add(minSdk.toString())
                            add("--output")
                            add(outputDir.absolutePath)
                            for (dexIn in finalInputs) add(dexIn.absolutePath)
                        }
                    runD8InProcess(mergeArgs)
                }
            } finally {
                tmpAppDexDir.deleteRecursively()
            }
        }

        val dexFiles =
            outputDir
                .listFiles()
                ?.filter { it.isFile && it.extension == "dex" }
                ?.sortedWith(compareBy({ dexIndexOf(it.name) }, { it.name }))
                .orEmpty()
        check(dexFiles.isNotEmpty()) {
            "InProcessD8 completed without producing classes.dex in ${outputDir.absolutePath}"
        }

        return D8Outcome(
            dexFiles = dexFiles,
            durationMs = (System.nanoTime() - startNs) / 1_000_000L,
            cachedLibCount = cachedLibs,
            freshlyDexedLibCount = freshLibs,
        )
    }

    /**
     * Dexes a set of app `.class` files directly into a single delta `classes.dex` in-process (used
     * by hot-reload without spawning a subprocess).
     */
    public fun dexDelta(
        classFiles: List<File>,
        classpathJars: List<File>,
        androidJar: File?,
        outputDir: File,
        minSdk: Int = 26,
    ): File {
        outputDir.mkdirs()
        outputDir
            .listFiles()
            ?.filter { it.isFile && it.extension == "dex" }
            ?.forEach { it.delete() }
        val args =
            ArrayList<String>().apply {
                add("--debug")
                add("--min-api")
                add(minSdk.toString())
                if (androidJar != null && androidJar.isFile) {
                    add("--lib")
                    add(androidJar.absolutePath)
                }
                for (cp in classpathJars) {
                    if (cp.exists()) {
                        add("--classpath")
                        add(cp.absolutePath)
                    }
                }
                add("--output")
                add(outputDir.absolutePath)
                for (cf in classFiles) add(cf.absolutePath)
            }
        runD8InProcess(args)
        return File(outputDir, "classes.dex").also {
            check(it.isFile) { "Delta D8 did not emit classes.dex" }
        }
    }

    private fun runD8InProcess(args: List<String>) {
        val loader = cachedLoaderFor(d8Jar)
        val errors = Collections.synchronizedList(ArrayList<String>())

        val originClass = loader.loadClass("com.android.tools.r8.origin.Origin")
        val unknownOrigin = originClass.getMethod("unknown").invoke(null)

        val diagHandlerClass = loader.loadClass("com.android.tools.r8.DiagnosticsHandler")
        val diagProxy =
            Proxy.newProxyInstance(loader, arrayOf(diagHandlerClass)) { proxy, method, mArgs ->
                when (method.name) {
                    "error" -> {
                        val diag = mArgs?.firstOrNull()
                        val msg =
                            diag
                                ?.javaClass
                                ?.getMethod("getDiagnosticMessage")
                                ?.invoke(diag)
                                ?.toString() ?: diag?.toString() ?: "Unknown D8 error"
                        errors += msg
                        null
                    }
                    "warning",
                    "info" -> null
                    "modifyDiagnosticsLevel" -> mArgs?.firstOrNull()
                    "equals" -> proxy === mArgs?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "InProcessD8.DiagnosticsHandler"
                    else -> null
                }
            }

        val d8CommandClass = loader.loadClass("com.android.tools.r8.D8Command")
        val parseMethod =
            d8CommandClass.getMethod(
                "parse",
                Array<String>::class.java,
                originClass,
                diagHandlerClass,
            )
        val builder =
            try {
                parseMethod.invoke(null, args.toTypedArray(), unknownOrigin, diagProxy)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                val cause = e.targetException ?: e
                val snap = synchronized(errors) { errors.joinToString("\n") }
                throw IllegalStateException(
                    "InProcessD8 argument parse failed: ${cause.message}\n$snap",
                    cause,
                )
            }
        val buildMethod = builder.javaClass.getMethod("build")
        val command =
            try {
                buildMethod.invoke(builder)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                val cause = e.targetException ?: e
                val snap = synchronized(errors) { errors.joinToString("\n") }
                throw IllegalStateException(
                    "InProcessD8 command build failed: ${cause.message}\n$snap",
                    cause,
                )
            }

        val d8Class = loader.loadClass("com.android.tools.r8.D8")
        val runMethod = d8Class.getMethod("run", d8CommandClass)
        try {
            runMethod.invoke(null, command)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            val cause = e.targetException ?: e
            val snap = synchronized(errors) { errors.joinToString("\n") }
            throw IllegalStateException(
                "InProcessD8 failed: ${cause.message}\n$snap",
                cause,
            )
        }
        val snapshot = synchronized(errors) { errors.toList() }
        if (snapshot.isNotEmpty()) {
            throw IllegalStateException(
                "InProcessD8 reported errors:\n${snapshot.joinToString("\n")}"
            )
        }
    }

    private fun ensureMergedLibraryDex(
        libCacheDir: File,
        libShas: List<String>,
        preDexedArchives: List<File>,
        minSdk: Int,
        emitProgress: Boolean,
        emit: (BuildProgressEvent) -> Unit,
    ): File {
        val mergeKey =
            BuildFingerprint.Hasher().putList("libShas", libShas.sorted()).digestHex()
        val targetDir = File(libCacheDir, "merged-$mergeKey")
        val marker = File(targetDir, MERGED_MARKER_FILE)
        if (marker.isFile) return targetDir

        val lock = mergeLocks.computeIfAbsent(targetDir.canonicalPath) { Any() }
        synchronized(lock) {
            if (marker.isFile) return targetDir
            if (emitProgress) {
                emit(
                    BuildProgressEvent(
                        phase = "dex",
                        message = "Merging ${preDexedArchives.size} dex archives",
                        percent = 89,
                        status = BuildProgressEvent.STATUS_RUNNING,
                    )
                )
            }
            val tmpDir =
                File(
                    libCacheDir,
                    "merged-$mergeKey.tmp-${ProcessHandle.current().pid()}-${tmpCounter.incrementAndGet()}",
                )
            tmpDir.mkdirs()
            try {
                val mergeArgs =
                    ArrayList<String>().apply {
                        add("--debug")
                        add("--min-api")
                        add(minSdk.toString())
                        add("--output")
                        add(tmpDir.absolutePath)
                        for (dexIn in preDexedArchives) add(dexIn.absolutePath)
                    }
                runD8InProcess(mergeArgs)
                val produced =
                    tmpDir.listFiles()?.filter { it.isFile && it.extension == "dex" }.orEmpty()
                check(produced.isNotEmpty()) {
                    "InProcessD8 library merge produced no .dex files in ${tmpDir.absolutePath}"
                }
                val tmpMarker = File(tmpDir, MERGED_MARKER_FILE).apply { writeText("ok\n") }
                targetDir.parentFile?.mkdirs()
                if (targetDir.exists() && !marker.isFile) {
                    targetDir.deleteRecursively()
                }
                val moved =
                    try {
                        Files.move(
                            tmpDir.toPath(),
                            targetDir.toPath(),
                            StandardCopyOption.ATOMIC_MOVE,
                        )
                        true
                    } catch (_: Exception) {
                        false
                    }
                if (!moved && !marker.isFile) {
                    tmpMarker.delete()
                    if (targetDir.exists()) targetDir.deleteRecursively()
                    tmpDir.copyRecursively(targetDir, overwrite = true)
                    File(targetDir, MERGED_MARKER_FILE).writeText("ok\n")
                }
                return targetDir
            } finally {
                if (tmpDir.exists()) {
                    try {
                        tmpDir.deleteRecursively()
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun moveFileAtomically(tmp: File, dest: File) {
        dest.parentFile?.mkdirs()
        try {
            Files.move(
                tmp.toPath(),
                dest.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun collectClassFilesAndJars(inputs: List<File>): List<File> {
        val out = ArrayList<File>()
        for (f in inputs) {
            when {
                f.isFile && (f.extension == "class" || f.extension == "jar") -> out += f
                f.isDirectory -> {
                    f.walkTopDown()
                        .filter { it.isFile && it.extension == "class" }
                        .sortedBy { it.canonicalPath }
                        .forEach { out += it }
                }
            }
        }
        return out
    }

    public companion object {
        private const val MERGED_MARKER_FILE: String = ".merged-ok"
        private val loaderCache = ConcurrentHashMap<String, URLClassLoader>()
        private val versionCache = ConcurrentHashMap<String, String>()
        private val mergeLocks = ConcurrentHashMap<String, Any>()
        private val tmpCounter = AtomicLong(0L)
        private val SAFE_VERSION = Regex("""[A-Za-z0-9._-]+""")
        private val DEX_INDEX_REGEX = Regex("""^classes(\d*)\.dex$""")

        internal fun dexIndexOf(fileName: String): Int {
            val m = DEX_INDEX_REGEX.matchEntire(fileName) ?: return Int.MAX_VALUE
            val digits = m.groupValues[1]
            return if (digits.isEmpty()) 1 else digits.toIntOrNull() ?: Int.MAX_VALUE
        }

        /**
         * Where [d8Jar]'s per-library DEX goes: keyed by D8 version, so a newer D8 never reuses an
         * older one's.
         */
        internal fun libraryDexCacheDir(
            cacheDir: File,
            d8Jar: File,
            minSdk: Int,
            release: Boolean,
        ): File =
            File(cacheDir, "dex/${d8VersionOf(d8Jar)}/min$minSdk-${if (release) "rel" else "dbg"}")

        /**
         * [d8Jar]'s D8 version and commit (`r8-version.properties`, e.g. `9.4.24-61dc59bf`), or its
         * size and modification time when it has none: a cache directory name per D8.
         */
        internal fun d8VersionOf(d8Jar: File): String {
            val key = "${d8Jar.canonicalPath}:${d8Jar.lastModified()}:${d8Jar.length()}"
            return versionCache.computeIfAbsent(key) {
                val props = runCatching {
                    ZipFile(d8Jar).use { zip ->
                        zip.getEntry("r8-version.properties")?.let { e ->
                            java.util.Properties().apply { zip.getInputStream(e).use(::load) }
                        }
                    }
                }
                    .getOrNull()
                val version = props?.getProperty("version.version")
                val sha = props?.getProperty("version.sha")?.take(8)
                val id =
                    when {
                        version != null && sha != null -> "$version-$sha"
                        version != null -> version
                        else -> "jar-${d8Jar.length()}-${d8Jar.lastModified()}"
                    }
                id.takeIf { SAFE_VERSION.matches(it) }
                    ?: "jar-${d8Jar.length()}-${d8Jar.lastModified()}"
            }
        }

        internal fun cachedLoaderFor(d8Jar: File): URLClassLoader {
            require(d8Jar.isFile) { "d8.jar not found at ${d8Jar.absolutePath}" }
            val key = "${d8Jar.canonicalPath}:${d8Jar.lastModified()}:${d8Jar.length()}"
            return loaderCache.computeIfAbsent(key) {
                URLClassLoader(arrayOf(d8Jar.toURI().toURL()), ClassLoader.getPlatformClassLoader())
            }
        }

        /**
         * Drops and closes the cached [URLClassLoader] for [d8Jar] so R8/D8 metaspace and heap
         * allocations can be reclaimed after a release build (`AGENTIC-CLOUD.md §5.4`).
         */
        internal fun evictCachedLoader(d8Jar: File) {
            val key = "${d8Jar.canonicalPath}:${d8Jar.lastModified()}:${d8Jar.length()}"
            loaderCache.remove(key)?.let { loader ->
                try {
                    loader.close()
                } catch (_: Throwable) {
                    // Best-effort close on eviction.
                }
            }
        }

        internal fun cachedLoaderCount(): Int = loaderCache.size
    }
}
