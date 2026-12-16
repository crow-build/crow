package crow.build.android

import crow.live.CompileDiagnostic
import java.io.File
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services

/** Result of an in-process K2 compilation pass inside `:crow-build`. */
public data class K2CompileOutcome(
    public val ok: Boolean,
    public val classesDir: File,
    public val classFiles: List<File>,
    public val durationMs: Long,
    public val diagnostics: List<CompileDiagnostic>,
)

/**
 * In-process Kotlin K2 JVM/Android compiler driver (`K2JVMCompiler` + optional `:crow-compiler`
 * plugin JAR) for Android-native Crow builds (`BUILD.md`).
 */
public class K2BuildCompiler {
    private val compiler = K2JVMCompiler()
    private val incrementalCompiler = K2IncrementalCompiler()
    private val compileLock = Any()

    /**
     * Last [K2IncrementalCompileOutcome] produced by [compileIncremental] on this compiler
     * instance, exposed internally so integration tests can verify incremental file sets.
     */
    @Volatile internal var lastIncrementalOutcomeForTests: K2IncrementalCompileOutcome? = null

    /**
     * Compiles [sources] incrementally into [outputDir] against [classpath] using the Kotlin Build
     * Tools API, storing IC caches under [icCacheDir] and classpath snapshots under
     * [snapshotCacheDir]. Falls back safely to [compile] on any IC error or corrupt cache.
     */
    internal fun compileIncremental(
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
    ): K2IncrementalCompileOutcome =
        synchronized(compileLock) {
            incrementalCompiler
                .compile(
                    moduleName = moduleName,
                    sources = sources,
                    classpath = classpath,
                    outputDir = outputDir,
                    icCacheDir = icCacheDir,
                    snapshotCacheDir = snapshotCacheDir,
                    rootProjectDir = rootProjectDir,
                    jvmTarget = jvmTarget,
                    crowCompilerPluginJar = crowCompilerPluginJar,
                    hotReload = hotReload,
                    fullCompileFallback = {
                        compile(
                            moduleName = moduleName,
                            sources = sources,
                            classpath = classpath,
                            outputDir = outputDir,
                            jvmTarget = jvmTarget,
                            crowCompilerPluginJar = crowCompilerPluginJar,
                            hotReload = hotReload,
                        )
                    },
                )
                .also { lastIncrementalOutcomeForTests = it }
        }

    /** Compiles [sources] into [outputDir] against [classpath]. */
    public fun compile(
        moduleName: String,
        sources: List<File>,
        classpath: List<File>,
        outputDir: File,
        jvmTarget: Int = 17,
        crowCompilerPluginJar: File? = null,
        hotReload: Boolean = false,
    ): K2CompileOutcome {
        return synchronized(compileLock) {
            val startNs = System.nanoTime()
            if (outputDir.exists()) outputDir.deleteRecursively()
            outputDir.mkdirs()

            if (crowCompilerPluginJar != null && !crowCompilerPluginJar.isFile) {
                return K2CompileOutcome(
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
                )
            }

            val allSources =
                sources
                    .filter { it.isFile && it.extension == "kt" }
                    .distinctBy { it.canonicalPath }
                    .sortedBy { it.canonicalPath }

            if (allSources.isEmpty()) {
                return K2CompileOutcome(
                    ok = false,
                    classesDir = outputDir,
                    classFiles = emptyList(),
                    durationMs = 0,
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
                )
            }

            val effectiveClasspath = ensureKotlinStdlibOnClasspath(classpath)
            val cpString =
                effectiveClasspath
                    .filter { it.exists() }
                    .distinctBy { it.canonicalPath }
                    .joinToString(File.pathSeparator) { it.absolutePath }

            val args =
                ArrayList<String>().apply {
                    add("-no-stdlib")
                    add("-no-reflect")
                    add("-jvm-target")
                    add(jvmTarget.toString())
                    add("-module-name")
                    add(moduleName)
                    if (cpString.isNotEmpty()) {
                        add("-classpath")
                        add(cpString)
                    }
                    add("-d")
                    add(outputDir.absolutePath)

                    if (crowCompilerPluginJar != null) {
                        add("-Xplugin=${crowCompilerPluginJar.absolutePath}")
                        if (hotReload) {
                            add("-P")
                            add("plugin:build.crow:hotReload=true")
                        }
                    }

                    for (f in allSources) add(f.absolutePath)
                }

            val diagnostics = ArrayList<CompileDiagnostic>()
            val collector =
                object : MessageCollector {
                    private var hasErr = false

                    override fun clear() {
                        diagnostics.clear()
                        hasErr = false
                    }

                    override fun hasErrors(): Boolean = hasErr

                    override fun report(
                        severity: CompilerMessageSeverity,
                        message: String,
                        location: CompilerMessageSourceLocation?,
                    ) {
                        if (
                            severity == CompilerMessageSeverity.ERROR ||
                                severity == CompilerMessageSeverity.EXCEPTION
                        ) {
                            hasErr = true
                        }
                        if (
                            severity == CompilerMessageSeverity.ERROR ||
                                severity == CompilerMessageSeverity.EXCEPTION ||
                                severity == CompilerMessageSeverity.STRONG_WARNING ||
                                severity == CompilerMessageSeverity.WARNING
                        ) {
                            diagnostics +=
                                CompileDiagnostic(
                                    severity = severity.presentableName,
                                    file = location?.path,
                                    line = location?.line ?: 0,
                                    column = location?.column ?: 0,
                                    message = message,
                                    code =
                                        CROW_CODE_REGEX.find(message.trimStart())
                                            ?.groupValues
                                            ?.get(1),
                                )
                        }
                    }
                }

            val k2Args = compiler.createArguments()
            compiler.parseArguments(args.toTypedArray(), k2Args)
            val exitCode = compiler.exec(collector, Services.EMPTY, k2Args)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            val ok = exitCode == ExitCode.OK && !collector.hasErrors()
            val classFiles =
                if (ok) {
                    outputDir
                        .walkTopDown()
                        .filter { it.isFile && it.extension == "class" }
                        .sortedBy { it.canonicalPath }
                        .toList()
                } else {
                    emptyList()
                }

            K2CompileOutcome(
                ok = ok,
                classesDir = outputDir,
                classFiles = classFiles,
                durationMs = elapsedMs,
                diagnostics = diagnostics,
            )
        }
    }

    public companion object {
        private val CROW_CODE_REGEX = Regex("^\\[(CR\\d{4})\\]")
        private val CORE_STDLIB_JAR_REGEX = Regex("""^kotlin-stdlib(?:-\d[^/\\]*)?\.jar$""")

        /**
         * Resolves the Kotlin standard library JAR from the running daemon JVM if not already
         * provided on [classpath], ensuring offline zero-Gradle builds work out of the box.
         */
        public fun ensureKotlinStdlibOnClasspath(classpath: List<File>): List<File> {
            val hasStdlib = classpath.any {
                CORE_STDLIB_JAR_REGEX.matches(it.name) &&
                    !it.name.endsWith("-sources.jar") &&
                    !it.name.endsWith("-javadoc.jar")
            }
            if (hasStdlib) return classpath
            val stdlibJar = findJarForClass(Unit::class.java)
            return if (stdlibJar != null) classpath + stdlibJar else classpath
        }

        /**
         * Locates the `crow-compiler` plugin JAR from system property, env var, or current process
         * classpath.
         */
        public fun findCrowCompilerPluginJar(): File? {
            val explicit = System.getProperty("crow.plugin.jar") ?: System.getenv("CROW_PLUGIN_JAR")
            if (!explicit.isNullOrBlank()) {
                File(explicit)
                    .takeIf { it.isFile }
                    ?.let {
                        return it
                    }
            }
            val cp = System.getProperty("java.class.path").orEmpty().split(File.pathSeparator)
            val found =
                cp.map(::File).firstOrNull {
                    it.isFile && it.name.startsWith("crow-compiler") && it.extension == "jar"
                }
            if (found == null && missingPluginReported.compareAndSet(false, true)) {
                System.err.println("warning: $MISSING_PLUGIN_MESSAGE")
            }
            return found
        }

        /**
         * Without the plugin K2 still compiles, but none of Crow's checks run and `@Ui` code isn't
         * lowered, so every compile says so instead of passing quietly (lsp-mcp review #12).
         */
        internal const val MISSING_PLUGIN_MESSAGE: String =
            "Crow's compiler plugin (crow-compiler*.jar) is not on the daemon classpath and -Dcrow.plugin.jar " +
                "is not set: CR1001-CR2007 checks and @Ui lowering did not run. Reinstall Crow " +
                "(curl -fsSL https://crow.build/install.sh | sh)."

        private val missingPluginReported = java.util.concurrent.atomic.AtomicBoolean(false)

        private fun findJarForClass(cls: Class<*>): File? {
            val loc = cls.protectionDomain?.codeSource?.location ?: return null
            return runCatching { File(loc.toURI()) }.getOrNull()?.takeIf { it.exists() }
        }
    }
}
