package crow.live

import java.io.File
import java.nio.file.Files
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services

/** Structured compiler diagnostic returned by [WarmK2Compiler]. */
public data class CompileDiagnostic(
    public val severity: String,
    public val file: String?,
    public val line: Int,
    public val column: Int,
    public val message: String,
    public val code: String? = null,
)

/** Result of compiling one or more Crow Kotlin source files in-process. */
public sealed interface CompileResult {
    public val durationMs: Long
    public val diagnostics: List<CompileDiagnostic>

    public data class Success(
        public val classes: Map<String, ByteArray>,
        override val durationMs: Long,
        override val diagnostics: List<CompileDiagnostic>,
    ) : CompileResult

    public data class Failure(
        override val durationMs: Long,
        override val diagnostics: List<CompileDiagnostic>,
    ) : CompileResult
}

/**
 * Persistent in-process K2 + `crow-compiler` engine running with `hotReload=true`.
 *
 * Reusing the warm JVM `K2JVMCompiler` instance with a pre-built classpath avoids Gradle startup
 * overhead and produces structured [CompileDiagnostic] errors without disrupting the live UI.
 */
public class WarmK2Compiler(
    private val pluginJar: File,
    classpathEntries: List<File>,
) {
    private val compiler = K2JVMCompiler()
    private val compileLock = Any()
    private val classpathString: String =
        classpathEntries
            .filter { it.exists() }
            .distinctBy { it.absolutePath }
            .joinToString(File.pathSeparator) { it.absolutePath }

    /**
     * Compiles [sourceFiles] into an in-memory map of binary JVM class names (`pkg.FooKt`) to
     * bytecode, optionally prepending [extraClassDirs] onto the classpath.
     */
    public fun compile(
        moduleName: String,
        sourceFiles: List<File>,
        extraClassDirs: List<File> = emptyList(),
        hotReload: Boolean = true,
    ): CompileResult =
        compileInternal(
            moduleName = moduleName,
            sourceFiles = sourceFiles,
            extraClassDirs = extraClassDirs,
            friendPaths = emptyList(),
            hotReload = hotReload,
            onOutputDirReady = null,
        )

    internal fun compileWithModules(
        moduleName: String,
        sourceFiles: List<File>,
        extraClassDirs: List<File> = emptyList(),
        friendPaths: List<File> = emptyList(),
        hotReload: Boolean = true,
    ): Pair<CompileResult, Map<String, ByteArray>> {
        val moduleFiles = LinkedHashMap<String, ByteArray>()
        val result =
            compileInternal(
                moduleName = moduleName,
                sourceFiles = sourceFiles,
                extraClassDirs = extraClassDirs,
                friendPaths = friendPaths,
                hotReload = hotReload,
            ) { outDir ->
                val metaInf = File(outDir, "META-INF")
                if (metaInf.isDirectory) {
                    metaInf
                        .listFiles()
                        ?.filter { it.isFile && it.extension == "kotlin_module" }
                        ?.sortedBy { it.name }
                        ?.forEach { mf -> moduleFiles[mf.name] = mf.readBytes() }
                }
            }
        return result to moduleFiles
    }

    private fun compileInternal(
        moduleName: String,
        sourceFiles: List<File>,
        extraClassDirs: List<File>,
        friendPaths: List<File>,
        hotReload: Boolean,
        onOutputDirReady: ((File) -> Unit)?,
    ): CompileResult =
        synchronized(compileLock) {
            val start = System.nanoTime()
            val outDir = Files.createTempDirectory("crow-live-out-").toFile()
            val diagnostics = ArrayList<CompileDiagnostic>()
            try {
                val cpParts = ArrayList<String>()
                for (dir in extraClassDirs) {
                    if (dir.exists()) cpParts.add(dir.absolutePath)
                }
                if (classpathString.isNotEmpty()) cpParts.add(classpathString)
                val cp = cpParts.joinToString(File.pathSeparator)
                val args =
                    ArrayList<String>().apply {
                        add("-no-stdlib")
                        add("-no-reflect")
                        add("-jvm-target")
                        add("17")
                        add("-module-name")
                        add(moduleName)
                        add("-classpath")
                        add(cp)
                        add("-d")
                        add(outDir.absolutePath)
                        if (friendPaths.isNotEmpty()) {
                            val joined =
                                friendPaths
                                    .filter { it.exists() }
                                    .joinToString(",") { it.absolutePath }
                            if (joined.isNotEmpty()) add("-Xfriend-paths=$joined")
                        }
                        if (pluginJar.isFile) {
                            add("-Xplugin=${pluginJar.absolutePath}")
                            if (hotReload) {
                                add("-P")
                                add("plugin:build.crow:hotReload=true")
                            }
                        }
                        for (f in sourceFiles) add(f.absolutePath)
                    }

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
                                diagnostics.add(
                                    CompileDiagnostic(
                                        severity = severity.presentableName,
                                        file = location?.path?.substringAfterLast('/'),
                                        line = location?.line ?: 0,
                                        column = location?.column ?: 0,
                                        message = message,
                                        code = extractDiagnosticCode(message),
                                    )
                                )
                            }
                        }
                    }

                val exit =
                    compiler.exec(
                        collector,
                        Services.EMPTY,
                        compiler.createArguments().also {
                            compiler.parseArguments(args.toTypedArray(), it)
                        },
                    )
                val elapsedMs = (System.nanoTime() - start) / 1_000_000L

                if (exit != ExitCode.OK || collector.hasErrors()) {
                    return@synchronized CompileResult.Failure(elapsedMs, diagnostics)
                }

                onOutputDirReady?.invoke(outDir)

                val classes = LinkedHashMap<String, ByteArray>()
                outDir
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "class" }
                    .sortedBy { it.path }
                    .forEach { clsFile ->
                        val rel = clsFile.relativeTo(outDir).path.replace(File.separatorChar, '.')
                        val binaryName = rel.removeSuffix(".class")
                        classes[binaryName] = clsFile.readBytes()
                    }
                return@synchronized CompileResult.Success(classes, elapsedMs, diagnostics)
            } finally {
                outDir.deleteRecursively()
            }
        }

    public companion object {
        private val CROW_DIAGNOSTIC_CODE = Regex("^\\[(CR\\d{4})\\]")

        internal fun extractDiagnosticCode(message: String): String? =
            CROW_DIAGNOSTIC_CODE.find(message.trimStart())?.groupValues?.get(1)

        /**
         * Builds a [WarmK2Compiler] from the current JVM runtime classpath and `crow.plugin.jar`.
         */
        public fun fromCurrentProcess(): WarmK2Compiler {
            val pluginPath =
                System.getProperty("crow.plugin.jar")
                    ?: System.getenv("CROW_PLUGIN_JAR")
                    ?: error("Set -Dcrow.plugin.jar or CROW_PLUGIN_JAR to crow-compiler.jar")
            val cpEntries =
                System.getProperty("java.class.path")
                    .split(File.pathSeparator)
                    .filter { it.isNotBlank() }
                    .map { File(it) }
            return WarmK2Compiler(File(pluginPath), cpEntries)
        }
    }
}
