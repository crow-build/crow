package crow.live

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * Result of a Tier-2 incremental single-file compilation and selective ASM bytecode diff pass.
 *
 * @property ok `true` when K2 compilation succeeded.
 * @property incremental `true` when only the changed file(s) were compiled against the cached
 *   project classes without falling back to a full project compile.
 * @property skippedNoOp `true` when compilation succeeded and zero `.class` files changed after ASM
 *   debug-attribute normalization (e.g. comment or whitespace-only edit).
 * @property compileMs Milliseconds spent in K2 compilation.
 * @property diffMs Milliseconds spent normalizing, hashing, and diffing bytecode via ASM.
 * @property changedClasses Binary names of `.class` files whose normalized bytecode actually
 *   changed.
 * @property deltaClasses Map of binary class name -> bytecode for the minimal set of classes to dex
 *   (includes every changed class plus its enclosing top-level class when an inner/lambda class
 *   changed so `CrowDevAgent.discoverHotBodies` finds its `@HotComponent` methods).
 * @property affectedHotKeys `@HotComponent` keys discovered across [deltaClasses].
 * @property diagnostics Compiler diagnostics reported during compilation.
 */
public data class IncrementalCompileOutcome(
    public val ok: Boolean,
    public val incremental: Boolean,
    public val skippedNoOp: Boolean,
    public val compileMs: Long,
    public val diffMs: Long,
    public val changedClasses: List<String>,
    public val deltaClasses: Map<String, ByteArray>,
    public val affectedHotKeys: List<String>,
    public val diagnostics: List<CompileDiagnostic>,
)

/**
 * End-to-end result and phase timings of a Tier-2 fast incremental hot reload.
 *
 * @property ok `true` when compilation, dexing, and device apply all succeeded (or cleanly no-op
 *   skipped).
 * @property skippedNoOp `true` when no semantic bytecode changed (zero dexing, zero device push).
 * @property incremental `true` when single-file incremental compilation against cached classes was
 *   used.
 * @property compileMs Milliseconds spent in warm K2 compilation.
 * @property diffMs Milliseconds spent in ASM normalized bytecode hashing & diffing.
 * @property dexMs Milliseconds spent dexing the minimal delta `.class` files.
 * @property pushMs Milliseconds spent streaming delta DEX over loopback TCP + awaiting reply.
 * @property applyMs Milliseconds reported by on-device `CrowDevAgent` (`elapsedMs`) to load &
 *   remount.
 * @property totalMs End-to-end wall-clock duration in milliseconds.
 * @property changedClassCount Number of `.class` files whose normalized bytecode changed.
 * @property dexBytes Size in bytes of the generated delta `classes.dex` (`0` on no-op skip or
 *   error).
 * @property reloadedKeys `@HotComponent` keys reloaded on device (or affected keys when dry-run).
 * @property reusedConnection `true` when the delta DEX was sent over an existing keep-alive TCP
 *   socket.
 * @property diagnostics Any compiler diagnostics reported during the reload attempt.
 * @property message Human-readable status summary or error message.
 */
public data class HotReloadOutcome(
    public val ok: Boolean,
    public val skippedNoOp: Boolean,
    public val incremental: Boolean,
    public val compileMs: Long,
    public val diffMs: Long,
    public val dexMs: Long,
    public val pushMs: Long,
    public val applyMs: Long,
    public val totalMs: Long,
    public val changedClassCount: Int,
    public val dexBytes: Int,
    public val reloadedKeys: List<String>,
    public val reusedConnection: Boolean = false,
    public val diagnostics: List<CompileDiagnostic> = emptyList(),
    public val message: String = "",
)

/**
 * Tier-2 fast incremental single-file delta-DEX hot-reload session (`ROADMAP.md` Phase 3).
 *
 * Maintains a persistent project-classes cache directory (`[classesCacheDir]`) and a map of
 * `binaryClassName -> normalizedSha256` computed via [BytecodeDiffer]. On subsequent single-file
 * edits:
 * 1. Builds a hard-linked classpath staging view excluding only the stale `.class` files previously
 *    emitted for the changed `.kt` file(s) so K2 never sees duplicate declarations.
 * 2. Compiles **only** the changed `.kt` file(s) with warm [WarmK2Compiler] (`hotReload=true`,
 *    `-Xfriend-paths` enabled so `internal` declarations stay accessible).
 * 3. Diffs emitted `.class` files using ASM debug-stripped SHA-256 hashes; comment/whitespace edits
 *    produce 0 changed classes and cleanly short-circuit as a no-op.
 * 4. Updates only changed `.class` files in `[classesCacheDir]` and returns only the minimal delta
 *    classes (plus any enclosing top-level `@HotComponent` class for changed inner lambdas) for
 *    in-process D8 dexing and keep-alive streaming to `CrowDevAgent`.
 */
public class IncrementalHotReloader(
    private val compiler: WarmK2Compiler,
    private val moduleName: String = "crow_app",
    classesCacheDir: File? = null,
) : AutoCloseable {
    private val ownedCacheDir: Boolean = classesCacheDir == null
    private val cacheDir: File =
        classesCacheDir?.apply { mkdirs() }
            ?: Files.createTempDirectory("crow-tier2-classes-").toFile()

    private val sessionLock = Any()
    private val deltaSeq = AtomicInteger(0)

    /** `binaryClassName -> normalizedSha256` of every class currently stored in [cacheDir]. */
    private val classHashes = LinkedHashMap<String, String>()

    /** `binaryClassName -> sourceFileName` (from JVM `SourceFile` attribute). */
    private val classSourceFile = LinkedHashMap<String, String>()

    /** `canonicalSourcePath -> set of binaryClassNames` last emitted for that source file. */
    private val sourceToClasses = LinkedHashMap<String, MutableSet<String>>()

    /** `binaryClassName -> @HotComponent keys` declared on that class. */
    private val hotKeysByClass = LinkedHashMap<String, List<String>>()

    @Volatile private var initialized: Boolean = false

    /**
     * `true` once [seedFromClassesDir] or [warmUp] / initial compile has populated the class cache.
     */
    public val isInitialized: Boolean
        get() = initialized

    /** Snapshot of the currently cached `binaryClassName -> normalizedSha256` table. */
    public val cachedClassHashes: Map<String, String>
        get() = synchronized(sessionLock) { LinkedHashMap(classHashes) }

    /** Persistent project `.class` cache directory managed by this session. */
    public val classesDirectory: File
        get() = cacheDir

    /**
     * Seeds this incremental session from an existing compiled classes directory (for example
     * `.crow/build/android/debug/classes` produced by `crow build`), enabling single-file Tier-2
     * compilation on the very first edit.
     */
    public fun seedFromClassesDir(existingClassesDir: File): Int =
        synchronized(sessionLock) {
            if (!existingClassesDir.isDirectory) return@synchronized 0
            var count = 0
            existingClassesDir
                .walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.canonicalPath }
                .forEach { src ->
                    val rel = src.relativeTo(existingClassesDir).path
                    val dest = File(cacheDir, rel)
                    dest.parentFile?.mkdirs()
                    val bytes = src.readBytes()
                    dest.writeBytes(bytes)
                    if (src.extension == "class") {
                        val binaryName = rel.replace(File.separatorChar, '.').removeSuffix(".class")
                        val info = BytecodeDiffer.inspect(bytes)
                        classHashes[binaryName] = info.normalizedHash
                        if (info.sourceFile != null) {
                            classSourceFile[binaryName] = info.sourceFile
                        }
                        if (info.hotComponentKeys.isNotEmpty()) {
                            hotKeysByClass[binaryName] = info.hotComponentKeys
                        }
                        count++
                    }
                }
            if (count > 0) {
                initialized = true
            }
            count
        }

    /**
     * Performs a baseline full compilation of [allSourceFiles] into [cacheDir] and records
     * normalized bytecode hashes for every emitted `.class` file.
     */
    public fun warmUp(allSourceFiles: List<File>): CompileResult =
        synchronized(sessionLock) {
            val validSources =
                allSourceFiles
                    .filter { it.isFile && it.extension == "kt" }
                    .distinctBy { it.canonicalPath }
                    .sortedBy { it.canonicalPath }
            val (res, moduleFiles) =
                compiler.compileWithModules(
                    moduleName = moduleName,
                    sourceFiles = validSources,
                    hotReload = true,
                )
            if (res is CompileResult.Success) {
                // Clear stale files and populate fresh baseline cache.
                cacheDir.listFiles()?.forEach { it.deleteRecursively() }
                classHashes.clear()
                classSourceFile.clear()
                sourceToClasses.clear()
                hotKeysByClass.clear()

                writeModuleFilesLocked(moduleFiles)
                val sourceNameToPaths = validSources.groupBy { it.name }
                for ((binName, bytes) in res.classes) {
                    writeClassToCacheLocked(binName, bytes)
                    val info = BytecodeDiffer.inspect(bytes)
                    classHashes[binName] = info.normalizedHash
                    if (info.sourceFile != null) {
                        classSourceFile[binName] = info.sourceFile
                        val matchingPaths = sourceNameToPaths[info.sourceFile].orEmpty()
                        if (matchingPaths.size == 1) {
                            sourceToClasses
                                .getOrPut(matchingPaths.single().canonicalPath) { LinkedHashSet() }
                                .add(binName)
                        }
                    }
                    if (info.hotComponentKeys.isNotEmpty()) {
                        hotKeysByClass[binName] = info.hotComponentKeys
                    }
                }
                initialized = true
            }
            res
        }

    /**
     * Compiles [changedFiles] incrementally against [cacheDir] and performs selective ASM bytecode
     * diffing.
     *
     * - If the session has not yet been warmed up or seeded, performs a baseline compile using
     *   [allSourceFiles] (when non-empty) or [changedFiles].
     * - When already initialized, compiles **only** [changedFiles] against a staged view of
     *   [cacheDir] that excludes stale `.class` files owned by [changedFiles].
     * - If single-file compilation fails and [fallbackToFullOnError] is `true` and [allSourceFiles]
     *   contains more files than [changedFiles] (e.g. cross-file signature change), retries a full
     *   compile so structural edits stay resilient.
     */
    public fun compileIncremental(
        changedFiles: List<File>,
        allSourceFiles: List<File> = emptyList(),
        fallbackToFullOnError: Boolean = true,
    ): IncrementalCompileOutcome =
        synchronized(sessionLock) {
            val validChanged =
                changedFiles
                    .filter { it.isFile && it.extension == "kt" }
                    .distinctBy { it.canonicalPath }
                    .sortedBy { it.canonicalPath }
            val validAll =
                allSourceFiles
                    .filter { it.isFile && it.extension == "kt" }
                    .distinctBy { it.canonicalPath }
                    .sortedBy { it.canonicalPath }

            if (validChanged.isEmpty() && validAll.isEmpty()) {
                return@synchronized IncrementalCompileOutcome(
                    ok = true,
                    incremental = true,
                    skippedNoOp = true,
                    compileMs = 0L,
                    diffMs = 0L,
                    changedClasses = emptyList(),
                    deltaClasses = emptyMap(),
                    affectedHotKeys = emptyList(),
                    diagnostics = emptyList(),
                )
            }

            if (!initialized) {
                val baselineSources = if (validAll.isNotEmpty()) validAll else validChanged
                val (res, moduleFiles) =
                    compiler.compileWithModules(
                        moduleName = moduleName,
                        sourceFiles = baselineSources,
                        hotReload = true,
                    )
                if (res is CompileResult.Failure) {
                    return@synchronized IncrementalCompileOutcome(
                        ok = false,
                        incremental = false,
                        skippedNoOp = false,
                        compileMs = res.durationMs,
                        diffMs = 0L,
                        changedClasses = emptyList(),
                        deltaClasses = emptyMap(),
                        affectedHotKeys = emptyList(),
                        diagnostics = res.diagnostics,
                    )
                }
                val ok = res as CompileResult.Success
                val diffStart = System.nanoTime()
                writeModuleFilesLocked(moduleFiles)
                val outcome =
                    diffAndUpdateCacheLocked(
                        emittedClasses = ok.classes,
                        compiledFiles = baselineSources,
                        compileMs = ok.durationMs,
                        incremental = false,
                        diagnostics = ok.diagnostics,
                        diffStartNs = diffStart,
                    )
                initialized = true
                return@synchronized outcome
            }

            val targets = if (validChanged.isNotEmpty()) validChanged else validAll
            val excludedClasses = findOwnedClassesLocked(targets)
            val stagingDir = buildStagingClasspathLocked(excludedClasses)
            try {
                val seq = deltaSeq.incrementAndGet()
                val (incRes, incModules) =
                    compiler.compileWithModules(
                        moduleName = moduleName,
                        sourceFiles = targets,
                        extraClassDirs = listOf(stagingDir),
                        friendPaths = listOf(stagingDir),
                        hotReload = true,
                    )
                if (incRes is CompileResult.Success) {
                    val diffStart = System.nanoTime()
                    // Preserve baseline .kotlin_module while saving incremental metadata under a
                    // unique
                    // filename so newly added top-level facade files are also discoverable on
                    // future edits.
                    val renamedModules =
                        incModules.entries.associate { (k, v) ->
                            k.removeSuffix(".kotlin_module") + "_inc_$seq.kotlin_module" to v
                        }
                    writeModuleFilesLocked(renamedModules, preserveExisting = true)
                    return@synchronized diffAndUpdateCacheLocked(
                        emittedClasses = incRes.classes,
                        compiledFiles = targets,
                        compileMs = incRes.durationMs,
                        incremental = true,
                        diagnostics = incRes.diagnostics,
                        diffStartNs = diffStart,
                    )
                }

                val failure = incRes as CompileResult.Failure
                if (fallbackToFullOnError && validAll.size > targets.size) {
                    val (fullRes, fullModules) =
                        compiler.compileWithModules(
                            moduleName = moduleName,
                            sourceFiles = validAll,
                            hotReload = true,
                        )
                    if (fullRes is CompileResult.Success) {
                        val diffStart = System.nanoTime()
                        writeModuleFilesLocked(fullModules, preserveExisting = false)
                        return@synchronized diffAndUpdateCacheLocked(
                            emittedClasses = fullRes.classes,
                            compiledFiles = validAll,
                            compileMs = failure.durationMs + fullRes.durationMs,
                            incremental = false,
                            diagnostics = fullRes.diagnostics,
                            diffStartNs = diffStart,
                        )
                    }
                    val fullFail = fullRes as CompileResult.Failure
                    return@synchronized IncrementalCompileOutcome(
                        ok = false,
                        incremental = false,
                        skippedNoOp = false,
                        compileMs = failure.durationMs + fullFail.durationMs,
                        diffMs = 0L,
                        changedClasses = emptyList(),
                        deltaClasses = emptyMap(),
                        affectedHotKeys = emptyList(),
                        diagnostics = fullFail.diagnostics,
                    )
                }

                return@synchronized IncrementalCompileOutcome(
                    ok = false,
                    incremental = true,
                    skippedNoOp = false,
                    compileMs = failure.durationMs,
                    diffMs = 0L,
                    changedClasses = emptyList(),
                    deltaClasses = emptyMap(),
                    affectedHotKeys = emptyList(),
                    diagnostics = failure.diagnostics,
                )
            } finally {
                stagingDir.deleteRecursively()
            }
        }

    /**
     * Runs the full Tier-2 hot-reload pipeline for [changedFiles]:
     * 1. Single-file incremental K2 compilation + ASM normalized bytecode diffing.
     * 2. Short-circuits with `skippedNoOp = true` if zero classes semantically changed.
     * 3. Dexes **only** the minimal delta `.class` files via [dexCompiler].
     * 4. Streams the delta `classes.dex` over [pushClient] (reusing keep-alive TCP when enabled)
     *    and parses `applyMs` and `reloadedKeys` from the `CrowDevAgent` JSON reply.
     */
    public fun reload(
        changedFiles: List<File>,
        allSourceFiles: List<File> = emptyList(),
        minSdk: Int = 26,
        dexCompiler: (classFiles: List<File>, outputDir: File, minSdk: Int) -> File,
        pushClient: AndroidHotReloadClient,
        fallbackToFullOnError: Boolean = true,
    ): HotReloadOutcome {
        val totalStart = System.nanoTime()
        val compiled =
            compileIncremental(
                changedFiles = changedFiles,
                allSourceFiles = allSourceFiles,
                fallbackToFullOnError = fallbackToFullOnError,
            )
        if (!compiled.ok) {
            val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
            return HotReloadOutcome(
                ok = false,
                skippedNoOp = false,
                incremental = compiled.incremental,
                compileMs = compiled.compileMs,
                diffMs = compiled.diffMs,
                dexMs = 0L,
                pushMs = 0L,
                applyMs = 0L,
                totalMs = totalMs,
                changedClassCount = 0,
                dexBytes = 0,
                reloadedKeys = emptyList(),
                diagnostics = compiled.diagnostics,
                message =
                    compiled.diagnostics
                        .joinToString("\n") { it.message }
                        .ifBlank { "Incremental compilation failed" },
            )
        }

        if (compiled.skippedNoOp || compiled.deltaClasses.isEmpty()) {
            val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
            return HotReloadOutcome(
                ok = true,
                skippedNoOp = true,
                incremental = compiled.incremental,
                compileMs = compiled.compileMs,
                diffMs = compiled.diffMs,
                dexMs = 0L,
                pushMs = 0L,
                applyMs = 0L,
                totalMs = totalMs,
                changedClassCount = 0,
                dexBytes = 0,
                reloadedKeys = emptyList(),
                diagnostics = compiled.diagnostics,
                message = "No bytecode changes detected; skipped hot reload",
            )
        }

        val tmpDir = Files.createTempDirectory("crow-tier2-dex-").toFile()
        try {
            val dexStart = System.nanoTime()
            val classFiles = ArrayList<File>(compiled.deltaClasses.size)
            for ((binName, bytes) in compiled.deltaClasses) {
                val f = File(tmpDir, "classes/${binName.replace('.', '/')}.class")
                f.parentFile.mkdirs()
                f.writeBytes(bytes)
                classFiles.add(f)
            }
            val dexOutDir = File(tmpDir, "dex").apply { mkdirs() }
            val dexFile = dexCompiler(classFiles, dexOutDir, minSdk)
            val dexBytes = dexFile.readBytes()
            val dexMs = (System.nanoTime() - dexStart) / 1_000_000L

            val pushReply = pushClient.pushDexBytes(dexBytes)
            val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
            if (!pushReply.ok) {
                return HotReloadOutcome(
                    ok = false,
                    skippedNoOp = false,
                    incremental = compiled.incremental,
                    compileMs = compiled.compileMs,
                    diffMs = compiled.diffMs,
                    dexMs = dexMs,
                    pushMs = pushReply.pushMs,
                    applyMs = 0L,
                    totalMs = totalMs,
                    changedClassCount = compiled.changedClasses.size,
                    dexBytes = dexBytes.size,
                    reloadedKeys = emptyList(),
                    reusedConnection = pushReply.reusedConnection,
                    diagnostics = compiled.diagnostics,
                    message = pushReply.replyJson,
                )
            }

            val parsed = parseAgentReply(pushReply.replyJson)
            val keys =
                if (parsed.reloadedKeys.isNotEmpty()) parsed.reloadedKeys
                else compiled.affectedHotKeys
            return HotReloadOutcome(
                ok = parsed.ok,
                skippedNoOp = false,
                incremental = compiled.incremental,
                compileMs = compiled.compileMs,
                diffMs = compiled.diffMs,
                dexMs = dexMs,
                pushMs = pushReply.pushMs,
                applyMs = parsed.elapsedMs,
                totalMs = totalMs,
                changedClassCount = compiled.changedClasses.size,
                dexBytes = dexBytes.size,
                reloadedKeys = keys,
                reusedConnection = pushReply.reusedConnection,
                diagnostics = compiled.diagnostics,
                message =
                    if (parsed.ok) pushReply.replyJson else (parsed.error ?: pushReply.replyJson),
            )
        } catch (t: Throwable) {
            val totalMs = (System.nanoTime() - totalStart) / 1_000_000L
            return HotReloadOutcome(
                ok = false,
                skippedNoOp = false,
                incremental = compiled.incremental,
                compileMs = compiled.compileMs,
                diffMs = compiled.diffMs,
                dexMs = 0L,
                pushMs = 0L,
                applyMs = 0L,
                totalMs = totalMs,
                changedClassCount = compiled.changedClasses.size,
                dexBytes = 0,
                reloadedKeys = emptyList(),
                diagnostics = compiled.diagnostics,
                message = "${t::class.simpleName}: ${t.message}",
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    /** Cleans up the owned temporary class cache directory (if created internally). */
    override fun close() {
        synchronized(sessionLock) {
            if (ownedCacheDir) {
                runCatching { cacheDir.deleteRecursively() }
            }
        }
    }

    private fun diffAndUpdateCacheLocked(
        emittedClasses: Map<String, ByteArray>,
        compiledFiles: List<File>,
        compileMs: Long,
        incremental: Boolean,
        diagnostics: List<CompileDiagnostic>,
        diffStartNs: Long,
    ): IncrementalCompileOutcome {
        val changed = ArrayList<String>()
        val sourceNameToPaths = compiledFiles.groupBy { it.name }
        val newlyOwnedByPath = LinkedHashMap<String, MutableSet<String>>()

        for ((binName, bytes) in emittedClasses) {
            val info = BytecodeDiffer.inspect(bytes)
            val prevHash = classHashes[binName]
            val isChanged = prevHash == null || prevHash != info.normalizedHash
            if (isChanged) {
                writeClassToCacheLocked(binName, bytes)
                classHashes[binName] = info.normalizedHash
                changed.add(binName)
            }
            if (info.sourceFile != null) {
                classSourceFile[binName] = info.sourceFile
                val matchingPaths = sourceNameToPaths[info.sourceFile].orEmpty()
                if (matchingPaths.size == 1) {
                    newlyOwnedByPath
                        .getOrPut(matchingPaths.single().canonicalPath) { LinkedHashSet() }
                        .add(binName)
                }
            }
            if (info.hotComponentKeys.isNotEmpty()) {
                hotKeysByClass[binName] = info.hotComponentKeys
            } else {
                hotKeysByClass.remove(binName)
            }
        }

        // Record updated source -> classes ownership and prune deleted nested classes for compiled
        // files.
        for ((srcPath, owned) in newlyOwnedByPath) {
            val prevOwned = sourceToClasses[srcPath].orEmpty()
            for (removed in prevOwned - owned) {
                classHashes.remove(removed)
                classSourceFile.remove(removed)
                hotKeysByClass.remove(removed)
                File(cacheDir, removed.replace('.', '/') + ".class").delete()
            }
            sourceToClasses[srcPath] = owned
        }

        // Build the delta class map: every class that belongs to the same top-level class as a
        // changed class (`Outer` and every `Outer$...`), not only the changed ones. The device loads
        // the delta in its own class loader, and on ART a runtime package is per class loader:
        // Kotlin lambda and nested classes are package-private, so an outer class in the delta
        // that references an unchanged lambda left in the app loader fails with
        // IllegalAccessError. Shipping the whole family keeps them in one runtime package, and the
        // top-level class lets CrowDevAgent.discoverHotBodies find @HotComponent.
        val families = LinkedHashSet<String>()
        for (binName in changed) {
            families.add(binName.substringBefore('$'))
        }
        val delta = LinkedHashMap<String, ByteArray>()
        for (binName in emittedClasses.keys + classHashes.keys) {
            if (binName in delta) continue
            val family = binName.substringBefore('$')
            if (family !in families) continue
            val bytes = emittedClasses[binName] ?: readCachedClassLocked(binName) ?: continue
            delta[binName] = bytes
        }

        val affectedHotKeys = LinkedHashSet<String>()
        for (binName in delta.keys) {
            hotKeysByClass[binName]?.let { affectedHotKeys.addAll(it) }
        }
        val diffMs = (System.nanoTime() - diffStartNs) / 1_000_000L

        return IncrementalCompileOutcome(
            ok = true,
            incremental = incremental,
            skippedNoOp = changed.isEmpty(),
            compileMs = compileMs,
            diffMs = diffMs,
            changedClasses = changed,
            deltaClasses = delta,
            affectedHotKeys = affectedHotKeys.toList(),
            diagnostics = diagnostics,
        )
    }

    private fun findOwnedClassesLocked(targets: List<File>): Set<String> {
        val owned = HashSet<String>()
        val targetNames = targets.map { it.name }.toSet()
        for (t in targets) {
            sourceToClasses[t.canonicalPath]?.let { owned.addAll(it) }
        }
        // Fallback for classes seeded from disk before sourceToClasses was populated:
        // match by SourceFile attribute recorded in the bytecode.
        for ((binName, srcName) in classSourceFile) {
            if (srcName in targetNames) {
                owned.add(binName)
            }
        }
        return owned
    }

    private fun buildStagingClasspathLocked(excludedClasses: Set<String>): File {
        val staging = Files.createTempDirectory("crow-tier2-stage-").toFile()
        cacheDir
            .walkTopDown()
            .filter { it.isFile }
            .forEach { src ->
                val rel = src.relativeTo(cacheDir).path
                if (src.extension == "class") {
                    val binName = rel.replace(File.separatorChar, '.').removeSuffix(".class")
                    if (binName in excludedClasses) return@forEach
                }
                val dest = File(staging, rel)
                dest.parentFile?.mkdirs()
                try {
                    Files.createLink(dest.toPath(), src.toPath())
                } catch (_: Throwable) {
                    src.copyTo(dest, overwrite = true)
                }
            }
        return staging
    }

    private fun writeClassToCacheLocked(binaryName: String, bytes: ByteArray) {
        val out = File(cacheDir, binaryName.replace('.', '/') + ".class")
        out.parentFile?.mkdirs()
        out.writeBytes(bytes)
    }

    private fun readCachedClassLocked(binaryName: String): ByteArray? {
        val f = File(cacheDir, binaryName.replace('.', '/') + ".class")
        return if (f.isFile) f.readBytes() else null
    }

    private fun writeModuleFilesLocked(
        moduleFiles: Map<String, ByteArray>,
        preserveExisting: Boolean = false,
    ) {
        if (moduleFiles.isEmpty()) return
        val metaInf = File(cacheDir, "META-INF").apply { mkdirs() }
        for ((name, bytes) in moduleFiles) {
            val out = File(metaInf, name)
            if (!preserveExisting || !out.exists()) {
                out.writeBytes(bytes)
            }
        }
    }

    private data class ParsedAgentReply(
        val ok: Boolean,
        val elapsedMs: Long,
        val reloadedKeys: List<String>,
        val error: String?,
    )

    private fun parseAgentReply(json: String): ParsedAgentReply {
        val ok = OK_TRUE_REGEX.containsMatchIn(json)
        val elapsedMs = ELAPSED_MS_REGEX.find(json)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val keysBlock = RELOADED_KEYS_REGEX.find(json)?.groupValues?.get(1).orEmpty()
        val keys = QUOTED_STRING_REGEX.findAll(keysBlock).map { it.groupValues[1] }.toList()
        val err = ERROR_STRING_REGEX.find(json)?.groupValues?.get(1)
        return ParsedAgentReply(ok = ok, elapsedMs = elapsedMs, reloadedKeys = keys, error = err)
    }

    private companion object {
        private val OK_TRUE_REGEX = Regex("\"ok\"\\s*:\\s*true")
        private val ELAPSED_MS_REGEX = Regex("\"elapsedMs\"\\s*:\\s*(\\d+)")
        private val RELOADED_KEYS_REGEX = Regex("\"reloadedKeys\"\\s*:\\s*\\[(.*?)]")
        private val QUOTED_STRING_REGEX = Regex("\"((?:\\\\.|[^\"\\\\])*)\"")
        private val ERROR_STRING_REGEX = Regex("\"error\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
    }
}
