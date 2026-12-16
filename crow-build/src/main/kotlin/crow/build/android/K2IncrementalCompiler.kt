package crow.build.android

import crow.build.resolve.CrowLock
import crow.codegen.CrowVersion
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.live.CompileDiagnostic
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import org.jetbrains.kotlin.buildtools.api.BaseCompilationOperation
import org.jetbrains.kotlin.buildtools.api.BaseIncrementalCompilationConfiguration
import org.jetbrains.kotlin.buildtools.api.BuildOperation
import org.jetbrains.kotlin.buildtools.api.CompilationResult
import org.jetbrains.kotlin.buildtools.api.CompilerMessageRenderer
import org.jetbrains.kotlin.buildtools.api.DelicateBuildToolsApi
import org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi
import org.jetbrains.kotlin.buildtools.api.KotlinLogger
import org.jetbrains.kotlin.buildtools.api.KotlinToolchains
import org.jetbrains.kotlin.buildtools.api.SourcesChanges
import org.jetbrains.kotlin.buildtools.api.arguments.CommonCompilerArguments
import org.jetbrains.kotlin.buildtools.api.arguments.CompilerPlugin
import org.jetbrains.kotlin.buildtools.api.arguments.CompilerPluginOption
import org.jetbrains.kotlin.buildtools.api.arguments.JvmCompilerArguments
import org.jetbrains.kotlin.buildtools.api.arguments.enums.JvmTarget
import org.jetbrains.kotlin.buildtools.api.jvm.ClassSnapshotGranularity
import org.jetbrains.kotlin.buildtools.api.jvm.JvmPlatformToolchain
import org.jetbrains.kotlin.buildtools.api.jvm.JvmSnapshotBasedIncrementalCompilationConfiguration
import org.jetbrains.kotlin.buildtools.api.jvm.operations.JvmClasspathSnapshottingOperation
import org.jetbrains.kotlin.buildtools.api.jvm.operations.JvmCompilationOperation

/**
 * Internal result of an incremental K2 compilation pass, wrapping [K2CompileOutcome] with
 * incremental compilation metadata used by callers and tests.
 */
internal data class K2IncrementalCompileOutcome(
    val outcome: K2CompileOutcome,
    val incremental: Boolean,
    val compiledFiles: List<File>,
    val fallbackReason: String? = null,
)

/**
 * Persisted metadata for an incremental Kotlin compilation directory (`<icCacheDir>/ic-key.json`).
 */
private data class IcStateRecord(
    val schemaVersion: Int,
    val savedAtEpochMillis: Long,
    val configKey: String,
    val sources: Map<String, FileSnapshot>,
    val classpathDigests: List<String>,
) {
    fun toConfigNode(): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(
            linkedMapOf(
                "classpathDigests" to
                    ConfigNode.ArrayNode(classpathDigests.map(ConfigNode::StringNode)),
                "configKey" to ConfigNode.StringNode(configKey),
                "savedAtEpochMillis" to ConfigNode.IntNode(savedAtEpochMillis),
                "schemaVersion" to ConfigNode.IntNode(schemaVersion.toLong()),
                "sources" to
                    ConfigNode.ArrayNode(
                        sources.values.sortedBy { it.path }.map { it.toConfigNode() }
                    ),
            )
        )

    companion object {
        fun fromConfigNode(node: ConfigNode?): IcStateRecord? {
            val obj = node as? ConfigNode.ObjectNode ?: return null
            val schemaVersion =
                (obj.entries["schemaVersion"] as? ConfigNode.IntNode)?.value?.toInt() ?: return null
            if (schemaVersion != K2IncrementalCompiler.IC_SCHEMA_VERSION) return null
            val savedAt =
                (obj.entries["savedAtEpochMillis"] as? ConfigNode.IntNode)?.value ?: return null
            val configKey =
                (obj.entries["configKey"] as? ConfigNode.StringNode)?.value ?: return null
            val cpArr = obj.entries["classpathDigests"] as? ConfigNode.ArrayNode ?: return null
            val cpDigests =
                cpArr.elements.map { (it as? ConfigNode.StringNode)?.value ?: return null }
            val srcArr = obj.entries["sources"] as? ConfigNode.ArrayNode ?: return null
            val srcMap = LinkedHashMap<String, FileSnapshot>(srcArr.elements.size)
            for (el in srcArr.elements) {
                val snap = FileSnapshot.fromConfigNode(el) ?: return null
                srcMap[snap.path] = snap
            }
            return IcStateRecord(
                schemaVersion = schemaVersion,
                savedAtEpochMillis = savedAt,
                configKey = configKey,
                sources = srcMap,
                classpathDigests = cpDigests,
            )
        }
    }
}

/**
 * In-process incremental Kotlin K2 compiler driver powered by the official Kotlin Build Tools API
 * (`kotlin-build-tools-api` + `kotlin-build-tools-impl`).
 *
 * Uses snapshot-based JVM incremental compilation (`JvmSnapshotBasedIncrementalCompilationConfiguration`)
 * with on-disk classpath snapshots cached per content digest, exact content-hashed source diffs
 * (`SourcesChanges.Known`), and fail-safe cache wipe + full-compile fallback on any internal error
 * or cache corruption. A failed compile leaves `ic-key.json` at the last successful compile, so the
 * next compile re-diffs every file changed since then.
 *
 * Keeps IC caches strictly on disk (`KEEP_IC_CACHES_IN_MEMORY = false`) and executes in-process
 * (`ExecutionPolicy.InProcess`) with zero extra daemons or processes to stay within the 2.5 GiB
 * small-machine memory budget.
 */
@OptIn(ExperimentalBuildToolsApi::class, DelicateBuildToolsApi::class)
internal class K2IncrementalCompiler {
    private val toolchains: KotlinToolchains by lazy {
        KotlinToolchains.loadImplementation(K2IncrementalCompiler::class.java.classLoader)
    }

    fun compile(
        moduleName: String,
        sources: List<File>,
        classpath: List<File>,
        outputDir: File,
        icCacheDir: File,
        snapshotCacheDir: File,
        rootProjectDir: File? = null,
        jvmTarget: Int = 17,
        crowCompilerPluginJar: File? = null,
        hotReload: Boolean = false,
        fullCompileFallback: () -> K2CompileOutcome,
    ): K2IncrementalCompileOutcome {
        val startNs = System.nanoTime()

        if (crowCompilerPluginJar != null && !crowCompilerPluginJar.isFile) {
            return K2IncrementalCompileOutcome(
                outcome =
                    K2CompileOutcome(
                        ok = false,
                        classesDir = outputDir,
                        classFiles = emptyList(),
                        durationMs = 0L,
                        diagnostics =
                            listOf(
                                CompileDiagnostic(
                                    severity = "error",
                                    file = null,
                                    line = 0,
                                    column = 0,
                                    message =
                                        "Configured crow-compiler plugin JAR not found: ${crowCompilerPluginJar.absolutePath}",
                                )
                            ),
                    ),
                incremental = false,
                compiledFiles = emptyList(),
            )
        }

        val allSources =
            sources
                .filter { it.isFile && it.extension == "kt" }
                .map { it.canonicalFile }
                .distinctBy { it.path }
                .sortedBy { it.path }

        if (allSources.isEmpty()) {
            return K2IncrementalCompileOutcome(
                outcome =
                    K2CompileOutcome(
                        ok = false,
                        classesDir = outputDir,
                        classFiles = emptyList(),
                        durationMs = 0L,
                        diagnostics =
                            listOf(
                                CompileDiagnostic(
                                    "error",
                                    null,
                                    0,
                                    0,
                                    "No Kotlin (.kt) source files found",
                                )
                            ),
                    ),
                incremental = false,
                compiledFiles = emptyList(),
            )
        }

        val effectiveClasspath =
            K2BuildCompiler.ensureKotlinStdlibOnClasspath(classpath)
                .filter { it.exists() }
                .distinctBy { it.canonicalPath }

        val canonicalOutputDir = outputDir.canonicalFile
        val canonicalIcDir = icCacheDir.canonicalFile
        val keyFile = File(canonicalIcDir, IC_KEY_FILENAME)
        val workingDir = File(canonicalIcDir, IC_WORKING_DIR_NAME)

        val configKey =
            computeConfigKey(
                moduleName = moduleName,
                jvmTarget = jvmTarget,
                crowCompilerPluginJar = crowCompilerPluginJar,
                hotReload = hotReload,
                canonicalOutputDir = canonicalOutputDir,
            )

        val keyFileExisted = keyFile.exists()
        val prevState = readIcState(keyFile)
        val corruptKeyFile = keyFileExisted && prevState == null

        val currentSources = LinkedHashMap<String, FileSnapshot>(allSources.size)
        val prevSources = prevState?.sources.orEmpty()
        val prevRefEpochMs = prevState?.savedAtEpochMillis ?: 0L
        for (src in allSources) {
            val canonical = src.canonicalPath
            val snap =
                BuildFingerprint.snapshotFile(
                    file = src,
                    key = canonical,
                    previous = prevSources[canonical],
                    referenceEpochMillis = prevRefEpochMs,
                    alwaysHash = false,
                )
                    ?: FileSnapshot(
                        key = canonical,
                        path = canonical,
                        size = src.length(),
                        mtimeSec = src.lastModified() / 1_000L,
                        mtimeNano = 0,
                        sha256 = CrowLock.sha256Hex(src),
                    )
            currentSources[canonical] = snap
        }

        val classpathDigests = effectiveClasspath.map(BuildFingerprint::classpathEntryDigest)

        val resetReason: String? =
            when {
                corruptKeyFile -> "corrupt IC state file (${keyFile.name})"
                prevState == null -> null // First clean incremental compile
                prevState.configKey != configKey -> "IC configuration key changed"
                !workingDir.isDirectory || !canonicalOutputDir.isDirectory ->
                    "missing IC working or classes directory"
                else -> null
            }

        val needsFreshIc = prevState == null || resetReason != null
        if (corruptKeyFile) {
            System.err.println(
                "crow-build: incremental Kotlin cache is corrupt ($resetReason); wiping IC cache and performing a full compile"
            )
        }
        if (needsFreshIc) {
            if (canonicalIcDir.exists()) canonicalIcDir.deleteRecursively()
            if (canonicalOutputDir.exists()) canonicalOutputDir.deleteRecursively()
        }
        workingDir.mkdirs()
        canonicalOutputDir.mkdirs()

        val sourcesChanges: SourcesChanges
        val forceRecompilation: Boolean
        val assuredNoClasspathChanges: Boolean
        if (needsFreshIc) {
            sourcesChanges = SourcesChanges.Unknown
            forceRecompilation = true
            assuredNoClasspathChanges = false
        } else {
            val modifiedFiles = ArrayList<File>()
            for ((path, snap) in currentSources) {
                val prev = prevSources[path]
                if (prev == null || prev.sha256 != snap.sha256) {
                    modifiedFiles += File(path)
                }
            }
            val removedFiles = ArrayList<File>()
            for (oldPath in prevSources.keys) {
                if (oldPath !in currentSources) {
                    removedFiles += File(oldPath)
                }
            }
            sourcesChanges = SourcesChanges.Known(modifiedFiles, removedFiles)
            forceRecompilation = false
            assuredNoClasspathChanges = (prevState.classpathDigests == classpathDigests)
        }

        return try {
            val jvmToolchain = toolchains.getToolchain(JvmPlatformToolchain::class.java)
            val inProcessPolicy = toolchains.createInProcessExecutionPolicy()

            toolchains.createBuildSession().use { session ->
                val snapshotPaths =
                    ensureClasspathSnapshots(
                        session = session,
                        jvmToolchain = jvmToolchain,
                        inProcessPolicy = inProcessPolicy,
                        effectiveClasspath = effectiveClasspath,
                        classpathDigests = classpathDigests,
                        snapshotCacheDir = snapshotCacheDir,
                    )

                val diagnostics = ArrayList<CompileDiagnostic>()
                var hasReportedErrors = false

                val renderer =
                    object : CompilerMessageRenderer {
                        override fun render(
                            severity: CompilerMessageRenderer.Severity,
                            message: String,
                            location: CompilerMessageRenderer.SourceLocation?,
                        ): String {
                            val isError = severity == CompilerMessageRenderer.Severity.ERROR
                            val isWarning = severity == CompilerMessageRenderer.Severity.WARNING
                            if (isError) hasReportedErrors = true
                            return if (isError || isWarning) {
                                diagnostics +=
                                    CompileDiagnostic(
                                        severity = if (isError) "error" else "warning",
                                        file = location?.path,
                                        line = location?.line ?: 0,
                                        column = location?.column ?: 0,
                                        message = message,
                                        code =
                                            CROW_CODE_REGEX.find(message.trimStart())
                                                ?.groupValues
                                                ?.get(1),
                                    )
                                message
                            } else {
                                // Suppress INFO/DEBUG compiler messages from hitting KotlinLogger
                                // while allowing BuildToolsApiBuildICReporter to log compile
                                // iterations.
                                ""
                            }
                        }
                    }

                val icLogger = IcTrackingLogger(rootProjectDir?.canonicalFile)
                val opBuilder =
                    jvmToolchain.jvmCompilationOperationBuilder(
                        sources = allSources.map { it.toPath() },
                        destinationDirectory = canonicalOutputDir.toPath(),
                    )
                opBuilder[BaseCompilationOperation.COMPILER_MESSAGE_RENDERER] = renderer
                opBuilder[BuildOperation.ENABLE_CLASSLOADER_CACHE] = true

                opBuilder.compilerArguments.apply {
                    this[JvmCompilerArguments.NO_STDLIB] = true
                    this[JvmCompilerArguments.NO_REFLECT] = true
                    this[JvmCompilerArguments.JVM_TARGET] = mapJvmTarget(jvmTarget)
                    this[JvmCompilerArguments.MODULE_NAME] = moduleName
                    if (effectiveClasspath.isNotEmpty()) {
                        this[JvmCompilerArguments.CLASSPATH] =
                            effectiveClasspath.map { it.toPath() }
                    }
                    if (crowCompilerPluginJar != null) {
                        val pluginOptions =
                            if (hotReload) {
                                listOf(CompilerPluginOption("hotReload", "true"))
                            } else {
                                emptyList()
                            }
                        this[CommonCompilerArguments.COMPILER_PLUGINS] =
                            listOf(
                                CompilerPlugin(
                                    pluginId = CROW_PLUGIN_ID,
                                    classpath = listOf(crowCompilerPluginJar.toPath()),
                                    rawArguments = pluginOptions,
                                    orderingRequirements = emptySet(),
                                )
                            )
                    }
                }

                val icBuilder =
                    opBuilder.snapshotBasedIcConfigurationBuilder(
                        workingDirectory = workingDir.toPath(),
                        sourcesChanges = sourcesChanges,
                        dependenciesSnapshotFiles = snapshotPaths,
                    )
                if (rootProjectDir != null) {
                    icBuilder[BaseIncrementalCompilationConfiguration.ROOT_PROJECT_DIR] =
                        rootProjectDir.canonicalFile.toPath()
                }
                icBuilder[BaseIncrementalCompilationConfiguration.MODULE_BUILD_DIR] =
                    canonicalIcDir.toPath()
                // BACKUP_CLASSES must match KEEP_IC_CACHES_IN_MEMORY=false: restoring .class files
                // while on-disk IC caches already cleared source->class mappings leaves orphan
                // .class files that cause "Conflicting overloads" on the next compile after a fix.
                icBuilder[BaseIncrementalCompilationConfiguration.BACKUP_CLASSES] = false
                icBuilder[BaseIncrementalCompilationConfiguration.KEEP_IC_CACHES_IN_MEMORY] = false
                icBuilder[BaseIncrementalCompilationConfiguration.FORCE_RECOMPILATION] =
                    forceRecompilation
                icBuilder[BaseIncrementalCompilationConfiguration.OUTPUT_DIRS] =
                    setOf(canonicalOutputDir.toPath(), workingDir.toPath())
                icBuilder[
                    JvmSnapshotBasedIncrementalCompilationConfiguration
                        .ASSURED_NO_CLASSPATH_SNAPSHOT_CHANGES] = assuredNoClasspathChanges
                opBuilder[JvmCompilationOperation.INCREMENTAL_COMPILATION] = icBuilder.build()

                val result =
                    session.executeOperation(opBuilder.build(), inProcessPolicy, icLogger)
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

                when {
                    result == CompilationResult.COMPILATION_SUCCESS && !hasReportedErrors -> {
                        pruneEmptyDirectories(canonicalOutputDir)
                        val classFiles =
                            canonicalOutputDir
                                .walkTopDown()
                                .filter { it.isFile && it.extension == "class" }
                                .sortedBy { it.canonicalPath }
                                .toList()
                        BuildFingerprint.writeJsonAtomically(
                            keyFile,
                            IcStateRecord(
                                    schemaVersion = IC_SCHEMA_VERSION,
                                    savedAtEpochMillis = System.currentTimeMillis(),
                                    configKey = configKey,
                                    sources = currentSources,
                                    classpathDigests = classpathDigests,
                                )
                                .toConfigNode(),
                        )
                        val wasIncremental = !needsFreshIc && !icLogger.sawNonIncrementalRebuild
                        if (!needsFreshIc && icLogger.sawNonIncrementalRebuild) {
                            System.err.println(
                                "crow-build: incremental Kotlin compile fell back to full rebuild (${icLogger.nonIncrementalReason ?: "unknown reason"})"
                            )
                        }
                        K2IncrementalCompileOutcome(
                            outcome =
                                K2CompileOutcome(
                                    ok = true,
                                    classesDir = outputDir,
                                    classFiles = classFiles,
                                    durationMs = elapsedMs,
                                    diagnostics = diagnostics,
                                ),
                            incremental = wasIncremental,
                            compiledFiles = icLogger.compiledFiles(allSources),
                            fallbackReason =
                                if (icLogger.sawNonIncrementalRebuild) {
                                    icLogger.nonIncrementalReason ?: "Kotlin IC performed full rebuild"
                                } else {
                                    resetReason
                                },
                        )
                    }
                    result == CompilationResult.COMPILATION_ERROR &&
                        (hasReportedErrors || diagnostics.any { it.severity == "error" }) -> {
                        // Normal user compilation error: do NOT wipe caches or update ic-key.json,
                        // so the next compile treats every file changed since the last success as
                        // modified (covered by the signature-break and property tests).
                        K2IncrementalCompileOutcome(
                            outcome =
                                K2CompileOutcome(
                                    ok = false,
                                    classesDir = outputDir,
                                    classFiles = emptyList(),
                                    durationMs = elapsedMs,
                                    diagnostics = diagnostics,
                                ),
                            incremental = !needsFreshIc && !icLogger.sawNonIncrementalRebuild,
                            compiledFiles = icLogger.compiledFiles(allSources),
                        )
                    }
                    else -> {
                        val reason =
                            "Kotlin IC returned $result" +
                                (icLogger.lastErrorMessage?.let { ": $it" } ?: "")
                        fallbackToFullCompile(
                            reason = reason,
                            canonicalIcDir = canonicalIcDir,
                            canonicalOutputDir = canonicalOutputDir,
                            allSources = allSources,
                            fullCompileFallback = fullCompileFallback,
                        )
                    }
                }
            }
        } catch (e: BuildCancelledException) {
            throw e
        } catch (e: OutOfMemoryError) {
            throw e
        } catch (e: ThreadDeath) {
            throw e
        } catch (t: Throwable) {
            val reason = "${t::class.simpleName ?: "Throwable"}: ${t.message ?: "unknown error"}"
            fallbackToFullCompile(
                reason = reason,
                canonicalIcDir = canonicalIcDir,
                canonicalOutputDir = canonicalOutputDir,
                allSources = allSources,
                fullCompileFallback = fullCompileFallback,
            )
        }
    }

    private fun fallbackToFullCompile(
        reason: String,
        canonicalIcDir: File,
        canonicalOutputDir: File,
        allSources: List<File>,
        fullCompileFallback: () -> K2CompileOutcome,
    ): K2IncrementalCompileOutcome {
        System.err.println(
            "crow-build: incremental Kotlin compile failed ($reason); wiping IC cache and falling back to full compile"
        )
        try {
            if (canonicalIcDir.exists()) canonicalIcDir.deleteRecursively()
        } catch (_: Throwable) {}
        try {
            if (canonicalOutputDir.exists()) canonicalOutputDir.deleteRecursively()
        } catch (_: Throwable) {}
        val fallback = fullCompileFallback()
        return K2IncrementalCompileOutcome(
            outcome = fallback,
            incremental = false,
            compiledFiles = allSources,
            fallbackReason = reason,
        )
    }

    private fun ensureClasspathSnapshots(
        session: KotlinToolchains.BuildSession,
        jvmToolchain: JvmPlatformToolchain,
        inProcessPolicy: org.jetbrains.kotlin.buildtools.api.ExecutionPolicy.InProcess,
        effectiveClasspath: List<File>,
        classpathDigests: List<String>,
        snapshotCacheDir: File,
    ): List<Path> {
        val versionDir = File(snapshotCacheDir, CrowVersion.KOTLIN).apply { mkdirs() }
        val out = ArrayList<Path>(effectiveClasspath.size)
        for (i in effectiveClasspath.indices) {
            BuildCancellation.checkCancelled()
            val entry = effectiveClasspath[i]
            val digest = classpathDigests[i]
            val snapKey = BuildFingerprint.sha256Hex("${CrowVersion.KOTLIN}|$digest")
            val snapFile = File(versionDir, "$snapKey.bin")
            if (!snapFile.isFile || snapFile.length() <= 0L) {
                val lock = snapshotLocks.computeIfAbsent(snapFile.canonicalPath) { Any() }
                synchronized(lock) {
                    if (!snapFile.isFile || snapFile.length() <= 0L) {
                        val opBuilder =
                            jvmToolchain.classpathSnapshottingOperationBuilder(entry.toPath())
                        opBuilder[JvmClasspathSnapshottingOperation.GRANULARITY] =
                            ClassSnapshotGranularity.CLASS_MEMBER_LEVEL
                        opBuilder[JvmClasspathSnapshottingOperation.PARSE_INLINED_LOCAL_CLASSES] =
                            true
                        val snapshot =
                            session.executeOperation(
                                opBuilder.build(),
                                inProcessPolicy,
                                SilentKotlinLogger,
                            )
                        val tmpFile =
                            File(
                                versionDir,
                                "$snapKey.tmp-${ProcessHandle.current().pid()}-${tmpCounter.incrementAndGet()}.bin",
                            )
                        try {
                            snapshot.saveSnapshot(tmpFile)
                            moveAtomically(tmpFile, snapFile)
                        } finally {
                            if (tmpFile.exists()) {
                                try {
                                    tmpFile.delete()
                                } catch (_: Throwable) {}
                            }
                        }
                    }
                }
            }
            out.add(snapFile.toPath())
        }
        return out
    }

    private fun computeConfigKey(
        moduleName: String,
        jvmTarget: Int,
        crowCompilerPluginJar: File?,
        hotReload: Boolean,
        canonicalOutputDir: File,
    ): String =
        BuildFingerprint.Hasher()
            .put("icSchemaVersion", IC_SCHEMA_VERSION)
            .put("crowVersion", BuildFingerprint.toolVersionOverrideForTests ?: CrowVersion.CURRENT)
            .put("kotlinVersion", CrowVersion.KOTLIN)
            .put("btaCompilerVersion", toolchains.getCompilerVersion())
            .put(
                "crowBuildCodeSource",
                BuildFingerprint.codeSourceIdentity(K2BuildCompiler::class.java),
            )
            .put(
                "crowCompilerPlugin",
                BuildFingerprint.toolFileIdentity(crowCompilerPluginJar, alwaysHashIfSmall = true),
            )
            .put("moduleName", moduleName)
            .put("jvmTarget", jvmTarget)
            .put("hotReload", hotReload)
            .put("noStdlib", true)
            .put("noReflect", true)
            .put("outputDir", canonicalOutputDir.path)
            .digestHex()

    private fun readIcState(file: File): IcStateRecord? {
        if (!file.isFile) return null
        return runCatching {
            val node = JsoncParser.parseObject(file.readText(), file.name)
            IcStateRecord.fromConfigNode(node)
        }
            .getOrNull()
    }

    private fun mapJvmTarget(jvmTarget: Int): JvmTarget {
        val targetStr = if (jvmTarget == 8) "1.8" else jvmTarget.toString()
        return JvmTarget.entries.firstOrNull { it.stringValue == targetStr }
            ?: error("Unsupported jvmTarget for incremental compilation: $jvmTarget")
    }

    private fun pruneEmptyDirectories(root: File) {
        if (!root.isDirectory) return
        root.walkBottomUp().forEach { dir ->
            if (dir != root && dir.isDirectory && dir.list()?.isEmpty() == true) {
                try {
                    dir.delete()
                } catch (_: Throwable) {}
            }
        }
    }

    private fun moveAtomically(tmp: File, dest: File) {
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

    /**
     * Captures Kotlin IC compile-iteration file lists and non-incremental rebuild notifications
     * emitted by `BuildToolsApiBuildICReporter` via `KotlinLogger.debug(...)`.
     */
    private class IcTrackingLogger(private val rootProjectDir: File?) : KotlinLogger {
        override val isDebugEnabled: Boolean = true

        private var inCompileIteration: Boolean = false
        private val rawCompiledEntries = LinkedHashSet<String>()
        var sawNonIncrementalRebuild: Boolean = false
            private set
        var nonIncrementalReason: String? = null
            private set
        var lastErrorMessage: String? = null
            private set

        override fun error(msg: String, throwable: Throwable?) {
            inCompileIteration = false
            lastErrorMessage = msg
        }

        override fun warn(msg: String, throwable: Throwable?) {
            inCompileIteration = false
        }

        override fun info(msg: String) {
            inCompileIteration = false
            checkRebuildMessage(msg)
        }

        override fun lifecycle(msg: String) {
            inCompileIteration = false
            checkRebuildMessage(msg)
        }

        override fun debug(msg: String) {
            checkRebuildMessage(msg)
            if (msg == "Compile iteration:") {
                inCompileIteration = true
                return
            }
            if (inCompileIteration) {
                if (msg.startsWith("  ")) {
                    val trimmed = msg.substring(2)
                    val pathPart = trimmed.substringBefore(" <-").trim()
                    if (pathPart.isNotEmpty()) {
                        rawCompiledEntries += pathPart
                    }
                } else {
                    inCompileIteration = false
                }
            }
        }

        private fun checkRebuildMessage(msg: String) {
            if (msg.contains("Non-incremental compilation will be performed")) {
                sawNonIncrementalRebuild = true
                nonIncrementalReason = msg
            }
        }

        fun compiledFiles(allSources: List<File>): List<File> {
            if (rawCompiledEntries.isEmpty()) return emptyList()
            val byCanonical = allSources.associateBy { it.canonicalPath }
            val resolved = LinkedHashSet<File>()
            for (raw in rawCompiledEntries) {
                val direct = File(raw)
                val candidate =
                    when {
                        direct.isAbsolute -> direct
                        rootProjectDir != null -> File(rootProjectDir, raw)
                        else -> direct
                    }
                val canonical = runCatching { candidate.canonicalPath }.getOrNull()
                if (canonical != null && canonical in byCanonical) {
                    resolved += byCanonical.getValue(canonical)
                } else if (candidate.isFile) {
                    resolved += candidate.canonicalFile
                }
            }
            return resolved.sortedBy { it.canonicalPath }
        }
    }

    private object SilentKotlinLogger : KotlinLogger {
        override val isDebugEnabled: Boolean = false

        override fun error(msg: String, throwable: Throwable?) {}

        override fun warn(msg: String, throwable: Throwable?) {}

        override fun info(msg: String) {}

        override fun debug(msg: String) {}

        override fun lifecycle(msg: String) {}
    }

    companion object {
        const val IC_SCHEMA_VERSION: Int = 1
        private const val IC_KEY_FILENAME: String = "ic-key.json"
        private const val IC_WORKING_DIR_NAME: String = "working"
        private const val CROW_PLUGIN_ID: String = "build.crow"
        private val CROW_CODE_REGEX = Regex("^\\[(CR\\d{4})\\]")
        private val snapshotLocks = ConcurrentHashMap<String, Any>()
        private val tmpCounter = AtomicLong(0L)
    }
}
