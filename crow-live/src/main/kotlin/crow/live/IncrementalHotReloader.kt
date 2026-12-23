package crow.live

import crow.runtime.HotLiteral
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
 * @property restartReason Why the running app can't take this edit in place (code outside the delta
 *   that isn't UI still uses an edited class), or `null`. When set, nothing is pushed: the app has
 *   to be reinstalled and restarted.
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
    public val restartReason: String? = null,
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
 * @property literalEdits How many literals got a new value in the running app without a compile
 *   (nothing but literals changed); `0` for every other reload.
 * @property restartReason Why the app must be restarted to run the edit, or `null`: code outside
 *   the delta still uses an edited class ([IncrementalCompileOutcome.restartReason]), or the device
 *   rolled the reload back with a linkage error, which is what a live instance of an edited class
 *   meets in a reloaded body.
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
    public val restartReason: String? = null,
    public val literalEdits: Int = 0,
)

/**
 * Tier-2 fast incremental single-file delta-DEX hot-reload session (`ROADMAP.md` Phase 3).
 *
 * Maintains a persistent project-classes cache directory (`[classesCacheDir]`) and a map of
 * `binaryClassName -> normalizedSha256` computed via [BytecodeDiffer]. On subsequent single-file
 * edits (an edit that only changes literals skips all of it and is sent as values, see
 * [LiteralEdits]):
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

    /**
     * `binaryClassName -> classes it references`, for every cached class and for the installed
     * classes indexed by [indexInstalledReferences]: who still links to an edited class.
     */
    private val refsByClass = LinkedHashMap<String, Set<String>>()

    /** `binaryClassName -> classes whose inline functions it holds copies of` (from its SMAP). */
    private val inlinedByClass = LinkedHashMap<String, Set<String>>()

    /** `binaryClassName -> names of the inline functions it holds copies of`. */
    private val inlinedFunctionsByClass = LinkedHashMap<String, Set<String>>()

    /** `binaryClassName -> component key -> literal table` ([ClassBytecodeInfo.literalTables]). */
    private val literalTablesByClass = LinkedHashMap<String, Map<String, LiteralTable>>()

    /**
     * `canonicalSourcePath -> the text its cached classes were compiled from`, as far as this session
     * knows: their literal tables, whose offsets point into it, hold its hash.
     */
    private val compiledText = LinkedHashMap<String, String>()

    /**
     * `canonicalSourcePath -> component key -> literals`: the values the app uses instead of the
     * ones in the cached classes. Those classes stay as compiled, like the app's.
     */
    private val replacedLiterals = LinkedHashMap<String, Map<String, List<HotLiteral>>>()

    /**
     * While a [reload] waits for the device: each cache file's bytes before this reload wrote or
     * deleted it (`null`: it didn't exist). Rolled back unless the device applied the reload, so
     * the cache never runs ahead of what the app is running.
     */
    private var pendingUndo: LinkedHashMap<String, ByteArray?>? = null

    /** The bookkeeping maps as they were before the pending reload, for [rollbackLocked]. */
    private var pendingState: List<Any>? = null

    /** The installed build's classes, re-indexed after a full [warmUp] clears [refsByClass]. */
    private var installedClassesDir: File? = null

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
                        refsByClass[binaryName] = info.referencedClasses
                        inlinedByClass[binaryName] = info.inlinedFrom
                        inlinedFunctionsByClass[binaryName] = info.inlinedFunctions
                        recordLiteralTablesLocked(binaryName, info)
                        count++
                    }
                }
            if (count > 0) {
                initialized = true
            }
            count
        }

    /**
     * Reads [sourceFiles] as what the cached classes were compiled from, which lets an edit that
     * only changes literals skip the compiler. For a session seeded from a build
     * ([seedFromClassesDir]); [warmUp] and [reload] do it themselves. A file edited since that build
     * is found out by its hash, and compiled.
     */
    public fun recordCompiledSources(sourceFiles: List<File>): Unit =
        synchronized(sessionLock) { compiledText.putAll(textsOf(sourceFiles)) }

    private fun textsOf(files: List<File>): Map<String, String> =
        files.filter { it.isFile }.associate { it.canonicalPath to it.readText() }

    private fun recordLiteralTablesLocked(binaryName: String, info: ClassBytecodeInfo) {
        if (info.literalTables.isEmpty()) literalTablesByClass.remove(binaryName)
        else literalTablesByClass[binaryName] = info.literalTables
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
            val texts = textsOf(validSources)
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
                refsByClass.clear()
                inlinedByClass.clear()
                inlinedFunctionsByClass.clear()
                literalTablesByClass.clear()
                compiledText.clear()
                replacedLiterals.clear()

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
                    refsByClass[binName] = info.referencedClasses
                    inlinedByClass[binName] = info.inlinedFrom
                    inlinedFunctionsByClass[binName] = info.inlinedFunctions
                    recordLiteralTablesLocked(binName, info)
                }
                compiledText.putAll(texts)
                installedClassesDir?.let { indexInstalledReferencesLocked(it) }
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
     * Reloads [changedFiles] into the app behind [pushClient]. An edit that only changes literals of
     * components is sent as their new values, with no compile. Any other edit runs the full Tier-2
     * pipeline:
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
        reloadLiterals(changedFiles, pushClient)?.let { return it }
        synchronized(sessionLock) { beginReloadLocked() }
        var outcome: HotReloadOutcome? = null
        try {
            // If a file changes before the compiler reads it, its table has another text's hash and
            // its next edit is compiled.
            val texts = textsOf(changedFiles)
            val pushed =
                pushReload(
                    changedFiles,
                    allSourceFiles,
                    minSdk,
                    dexCompiler,
                    pushClient,
                    fallbackToFullOnError,
                )
            outcome = pushed
            if (pushed.ok) {
                val compiled = if (pushed.incremental) texts else textsOf(allSourceFiles) + texts
                outcome = settleLiterals(pushed, compiled, pushClient)
            }
            return outcome
        } finally {
            // The cache keeps an edit only once the app runs it; otherwise the next save of the
            // same file is seen as a change again (and fails, or restarts, again).
            synchronized(sessionLock) {
                if (outcome?.ok == true) commitReloadLocked() else rollbackLocked()
            }
        }
    }

    /**
     * Applies [changedFiles] without compiling, if only literals of components changed since the
     * app's code was compiled (or nothing did, but whitespace and comments). `null` if the edit has
     * to be compiled, which includes every way this can fail: the compile path then reports it.
     */
    private fun reloadLiterals(
        changedFiles: List<File>,
        pushClient: AndroidHotReloadClient,
    ): HotReloadOutcome? =
        synchronized(sessionLock) {
            val start = System.nanoTime()
            if (changedFiles.isEmpty()) return null
            val planned = LinkedHashMap<String, Map<String, List<HotLiteral>>>()
            val toSend = LinkedHashMap<String, List<HotLiteral>>()
            var edits = 0
            for (file in changedFiles) {
                if (!file.isFile) return null
                val path = file.canonicalPath
                val compiled = compiledText[path] ?: return null
                val plan =
                    LiteralEdits.plan(compiled, file.readText(), literalTablesOfLocked(file, compiled))
                        ?: return null
                val before = replacedLiterals[path].orEmpty()
                val keys = before.keys + plan.keys
                val changed =
                    keys.sumOf { key ->
                        val old = before[key].orEmpty().toSet()
                        val new = plan[key].orEmpty().toSet()
                        ((old - new) + (new - old)).distinctBy { it.ordinal }.size
                    }
                // All of the file's replacements, not only the new ones: an app relaunched since
                // the last edit has none of them. It leaves alone what it already has.
                if (changed > 0) keys.associateWithTo(toSend) { plan[it].orEmpty() }
                edits += changed
                planned[path] = plan
            }
            var push = AndroidHotReloadClient.DexPushReply(true, 0L, "", false)
            var reply: ParsedAgentReply? = null
            if (toSend.isNotEmpty()) {
                push = pushClient.pushLiterals(toSend)
                reply = parseAgentReply(push.replyJson)
                if (!push.ok || !reply.ok) return null
            }
            for ((path, plan) in planned) {
                if (plan.isEmpty()) replacedLiterals.remove(path) else replacedLiterals[path] = plan
            }
            HotReloadOutcome(
                ok = true,
                skippedNoOp = toSend.isEmpty(),
                incremental = true,
                compileMs = 0L,
                diffMs = 0L,
                dexMs = 0L,
                pushMs = push.pushMs,
                applyMs = reply?.elapsedMs ?: 0L,
                totalMs = (System.nanoTime() - start) / 1_000_000L,
                changedClassCount = 0,
                dexBytes = 0,
                reloadedKeys = reply?.reloadedKeys.orEmpty(),
                reusedConnection = push.reusedConnection,
                message =
                    if (toSend.isEmpty()) "No code changes detected; skipped hot reload"
                    else push.replyJson,
                literalEdits = edits,
            )
        }

    /** The literal tables of the components in [file], whose compiled text is [text]. */
    private fun literalTablesOfLocked(file: File, text: String): Map<String, LiteralTable> {
        val pkg = PACKAGE_REGEX.find(text)?.groupValues?.get(1)?.replace("`", "")
        val owner = (if (pkg == null) "" else "$pkg.") + file.name.removeSuffix(".kt")
        val tables = LinkedHashMap<String, LiteralTable>()
        for (byKey in literalTablesByClass.values) {
            for ((key, table) in byKey) {
                // A component's key is `<package>.<file>.<name>(<parameter types>)`.
                if (key.substringBefore('(').substringBeforeLast('.') == owner) tables[key] = table
            }
        }
        return tables
    }

    /**
     * Brings the app's replaced literals in line after [pushed], a reload that compiled the files in
     * [compiled]. The app dropped the replacements of every component it got new code for. So ones
     * in files compiled now, whose classes came out the same, are dropped too; and ones in files not
     * compiled, shipped again only because they use an edited class, are sent again.
     */
    private fun settleLiterals(
        pushed: HotReloadOutcome,
        compiled: Map<String, String>,
        pushClient: AndroidHotReloadClient,
    ): HotReloadOutcome =
        synchronized(sessionLock) {
            val toSend = LinkedHashMap<String, List<HotLiteral>>()
            for ((path, byKey) in replacedLiterals) {
                for ((key, literals) in byKey) {
                    val dropped = key in pushed.reloadedKeys
                    if (path in compiled) {
                        if (!dropped) toSend[key] = emptyList()
                    } else if (dropped) {
                        toSend[key] = literals
                    }
                }
            }
            if (toSend.isNotEmpty()) {
                val push = pushClient.pushLiterals(toSend)
                val reply = parseAgentReply(push.replyJson)
                if (!push.ok || !reply.ok) {
                    // It runs the new code, but with values from before this edit, or without ones
                    // it still needs. Neither side can tell which, so start over.
                    val why = "the values edited earlier couldn't be applied to the new code"
                    return pushed.copy(
                        ok = false,
                        message = reply.error ?: push.replyJson,
                        restartReason = why,
                    )
                }
            }
            compiledText.putAll(compiled)
            replacedLiterals.keys.removeAll(compiled.keys)
            if (!pushed.skippedNoOp || toSend.isEmpty()) pushed
            else pushed.copy(skippedNoOp = false, literalEdits = toSend.size)
        }

    private fun pushReload(
        changedFiles: List<File>,
        allSourceFiles: List<File>,
        minSdk: Int,
        dexCompiler: (classFiles: List<File>, outputDir: File, minSdk: Int) -> File,
        pushClient: AndroidHotReloadClient,
        fallbackToFullOnError: Boolean,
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
                message = errorSummary(compiled.diagnostics),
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

        if (compiled.restartReason != null) {
            // Pushing would leave the app running a mix of old and new code: restart instead.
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
                message = "Needs a restart: ${compiled.restartReason}",
                restartReason = compiled.restartReason,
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
                restartReason =
                    if (parsed.ok || !parsed.needsRestart) null
                    else "the reloaded code met a live object of an edited class (${parsed.error})",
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
        val changedConstants = sortedSetOf<String>()
        // Edited classes whose objects or statics carry state: the app's old ones live on.
        val changedStateful = sortedSetOf<String>()
        // `class -> its methods this edit changed, added or removed`, for inline copies.
        val changedMethods = LinkedHashMap<String, Set<String>>()
        val sourceNameToPaths = compiledFiles.groupBy { it.name }
        val newlyOwnedByPath = LinkedHashMap<String, MutableSet<String>>()

        for ((binName, bytes) in emittedClasses) {
            val info = BytecodeDiffer.inspect(bytes)
            val prevHash = classHashes[binName]
            val isChanged = prevHash == null || prevHash != info.normalizedHash
            if (isChanged && prevHash != null) {
                val before = readCachedClassLocked(binName)?.let { BytecodeDiffer.inspect(it) }
                for ((name, value) in before?.constants.orEmpty()) {
                    if (info.constants[name] != value) {
                        changedConstants += "${simpleName(binName)}.$name"
                    }
                }
                val old = before?.methodHashes.orEmpty()
                // By source name: `foo$default` (default arguments) and `foo$<module>` (internal)
                // are copies of `foo` as far as inlining callers are concerned.
                changedMethods[binName] =
                    (old.keys + info.methodHashes.keys)
                        .filter { old[it] != info.methodHashes[it] }
                        .mapTo(HashSet()) { it.substringBefore('$') }
                if (info.holdsState || before?.holdsState == true) changedStateful += binName
            }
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
            refsByClass[binName] = info.referencedClasses
            inlinedByClass[binName] = info.inlinedFrom
            inlinedFunctionsByClass[binName] = info.inlinedFunctions
            recordLiteralTablesLocked(binName, info)
        }

        // Record updated source -> classes ownership and prune deleted nested classes for compiled
        // files.
        for ((srcPath, owned) in newlyOwnedByPath) {
            val prevOwned = sourceToClasses[srcPath].orEmpty()
            for (removed in prevOwned - owned) {
                classHashes.remove(removed)
                classSourceFile.remove(removed)
                hotKeysByClass.remove(removed)
                refsByClass.remove(removed)
                inlinedByClass.remove(removed)
                inlinedFunctionsByClass.remove(removed)
                literalTablesByClass.remove(removed)
                recordUndoLocked(removed)
                File(cacheDir, removed.replace('.', '/') + ".class").delete()
            }
            sourceToClasses[srcPath] = owned
        }

        // Build the delta class map: every class that belongs to the same top-level class as a
        // changed class (`Outer` and every `Outer$...`), not only the changed ones. The device
        // loads
        // the delta in its own class loader, and on ART a runtime package is per class loader:
        // Kotlin lambda and nested classes are package-private, so an outer class in the delta
        // that references an unchanged lambda left in the app loader fails with
        // IllegalAccessError. Shipping the whole family keeps them in one runtime package, and the
        // top-level class lets CrowDevAgent.discoverHotBodies find @HotComponent.
        val families = LinkedHashSet<String>()
        for (binName in changed) {
            families.add(familyOf(binName))
        }
        val restartReason =
            addUsersOfEditsLocked(
                families,
                emittedClasses.keys,
                changedConstants,
                changedMethods,
                changedStateful,
            )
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
            restartReason = restartReason,
        )
    }

    /**
     * Records the references of the installed build's classes in [classesDir] that this session
     * doesn't compile itself (generated routes, the DI graph, the activity), so an edit used by
     * them is known to need a restart. Classes the session already tracks are left alone.
     */
    public fun indexInstalledReferences(classesDir: File): Int =
        synchronized(sessionLock) {
            installedClassesDir = classesDir
            indexInstalledReferencesLocked(classesDir)
        }

    private fun indexInstalledReferencesLocked(classesDir: File): Int {
        if (!classesDir.isDirectory) return 0
        var count = 0
        classesDir
            .walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .forEach { f ->
                val rel = f.relativeTo(classesDir).path
                val binaryName = rel.replace(File.separatorChar, '.').removeSuffix(".class")
                if (binaryName in refsByClass) return@forEach
                val info = runCatching { BytecodeDiffer.inspect(f.readBytes()) }.getOrNull()
                refsByClass[binaryName] = info?.referencedClasses.orEmpty()
                inlinedByClass[binaryName] = info?.inlinedFrom.orEmpty()
                inlinedFunctionsByClass[binaryName] = info?.inlinedFunctions.orEmpty()
                count++
            }
        return count
    }

    /**
     * Grows [families] (the families of the changed classes) with what the edit needs to take
     * effect, and returns why it can't take effect without a restart, if so.
     *
     * The device loads each delta over the previous one, so the new classes are what later deltas
     * see; but code loaded earlier still links to the old ones. For an edit to *plain* code (a
     * family with no `@HotComponent` body): UI code that uses it ships again, since its bodies
     * remount and link to the new classes; plain code compiled in this same pass ships too (its
     * fresh version is at hand); any other plain code that uses it (a repository, the DI graph)
     * keeps running the old class, so the app has to restart. So does an edit that callers hold a
     * copy of, which only recompiling them would update: a changed public constant
     * ([changedConstants]), or an inline function another class inlined.
     */
    private fun addUsersOfEditsLocked(
        families: MutableSet<String>,
        emittedNow: Set<String>,
        changedConstants: Set<String>,
        changedMethods: Map<String, Set<String>>,
        changedStateful: Set<String>,
    ): String? {
        if (changedConstants.isNotEmpty()) {
            return "the constant ${changedConstants.first()} changed, and code compiled against it " +
                "keeps the old value"
        }
        val changedFamilies = families.toSet()
        for ((cls, from) in inlinedByClass) {
            if (cls in emittedNow || familyOf(cls) in changedFamilies) continue
            val copies = inlinedFunctionsByClass[cls].orEmpty()
            for (source in from) {
                val edited = changedMethods[source].orEmpty().firstOrNull { it in copies }
                if (edited != null) {
                    return "${simpleName(cls)} has a copy of the edited inline function " +
                        "${simpleName(source)}.$edited"
                }
            }
        }
        val uiFamilies = hotKeysByClass.keys.mapTo(HashSet(), ::familyOf)
        val plain = families.filterTo(HashSet()) { it !in uiFamilies }
        if (plain.isEmpty()) return null
        // A reloaded class with state can't take over: the app keeps objects (or statics) of the
        // old one, in signals and lists a reloaded screen would later read as the new class.
        changedStateful
            .firstOrNull { familyOf(it) in plain }
            ?.let {
                return "${simpleName(it)} holds state, and the running app keeps objects of the old " +
                    "version"
            }
        val emittedPlain = emittedNow.mapTo(HashSet(), ::familyOf).apply { removeAll(uiFamilies) }
        do {
            var grew = false
            for ((cls, refs) in refsByClass) {
                val family = familyOf(cls)
                if (family in plain || family !in emittedPlain) continue
                if (refs.any { familyOf(it) in plain }) grew = plain.add(family) || grew
            }
        } while (grew)
        families += plain
        val blockers = sortedSetOf<String>()
        for ((cls, refs) in refsByClass) {
            val family = familyOf(cls)
            if (family in families) continue
            val used = refs.firstOrNull { familyOf(it) in plain } ?: continue
            if (family in uiFamilies) families += family
            else blockers += "${simpleName(cls)} uses the edited ${simpleName(used)}"
        }
        if (blockers.isEmpty()) return null
        val more = if (blockers.size > 1) " and ${blockers.size - 1} more" else ""
        return "${blockers.first()}$more, and the running app can't swap it"
    }

    private fun familyOf(binName: String): String = binName.substringBefore('$')

    private fun simpleName(binName: String): String = familyOf(binName).substringAfterLast('.')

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
        recordUndoLocked(binaryName)
        val out = File(cacheDir, binaryName.replace('.', '/') + ".class")
        out.parentFile?.mkdirs()
        out.writeBytes(bytes)
    }

    private fun recordUndoLocked(binaryName: String) {
        val undo = pendingUndo ?: return
        if (binaryName !in undo) undo[binaryName] = readCachedClassLocked(binaryName)
    }

    private fun maps(): List<MutableMap<String, *>> =
        listOf(
            classHashes,
            classSourceFile,
            sourceToClasses,
            hotKeysByClass,
            refsByClass,
            inlinedByClass,
            inlinedFunctionsByClass,
            literalTablesByClass,
        )

    private fun beginReloadLocked() {
        pendingUndo = LinkedHashMap()
        pendingState =
            maps().map { m ->
                LinkedHashMap(m).also { copy ->
                    // sourceToClasses holds mutable sets: copy them too.
                    for ((k, v) in copy) if (v is MutableSet<*>) copy[k] = LinkedHashSet(v)
                }
            }
    }

    private fun commitReloadLocked() {
        pendingUndo = null
        pendingState = null
    }

    /** Puts the cache and its bookkeeping back to how they were before the pending reload. */
    @Suppress("UNCHECKED_CAST") // Each saved map is the copy of the live map at the same index.
    private fun rollbackLocked() {
        val undo = pendingUndo ?: return
        for ((binaryName, bytes) in undo) {
            val f = File(cacheDir, binaryName.replace('.', '/') + ".class")
            if (bytes == null) f.delete()
            else {
                f.parentFile?.mkdirs()
                f.writeBytes(bytes)
            }
        }
        val saved = pendingState.orEmpty()
        maps().forEachIndexed { i, live ->
            live.clear()
            (live as MutableMap<String, Any?>).putAll(saved[i] as Map<String, Any?>)
        }
        commitReloadLocked()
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
        /** The device judged the failure a clash with live old classes (`needsRestart`). */
        val needsRestart: Boolean,
    )

    private fun parseAgentReply(json: String): ParsedAgentReply {
        val ok = OK_TRUE_REGEX.containsMatchIn(json)
        val elapsedMs = ELAPSED_MS_REGEX.find(json)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val keysBlock = RELOADED_KEYS_REGEX.find(json)?.groupValues?.get(1).orEmpty()
        val keys = QUOTED_STRING_REGEX.findAll(keysBlock).map { it.groupValues[1] }.toList()
        val err = ERROR_STRING_REGEX.find(json)?.groupValues?.get(1)
        return ParsedAgentReply(
            ok = ok,
            elapsedMs = elapsedMs,
            reloadedKeys = keys,
            error = err,
            needsRestart = NEEDS_RESTART_REGEX.containsMatchIn(json),
        )
    }

    private companion object {
        private val PACKAGE_REGEX = Regex("""^\s*package\s+([\w.`]+)""", RegexOption.MULTILINE)
        private val OK_TRUE_REGEX = Regex("\"ok\"\\s*:\\s*true")
        private val ELAPSED_MS_REGEX = Regex("\"elapsedMs\"\\s*:\\s*(\\d+)")
        private val RELOADED_KEYS_REGEX = Regex("\"reloadedKeys\"\\s*:\\s*\\[(.*?)]")
        private val QUOTED_STRING_REGEX = Regex("\"((?:\\\\.|[^\"\\\\])*)\"")
        private val ERROR_STRING_REGEX = Regex("\"error\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        private val NEEDS_RESTART_REGEX = Regex("\"needsRestart\"\\s*:\\s*true")
    }
}
