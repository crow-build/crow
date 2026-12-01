package crow.compiler

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader
import java.nio.file.Files
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler

/**
 * Compiles Kotlin sources with the Crow plugin through the real K2 JVM compiler, against the test's
 * classpath (stdlib, crow-signals, crow-runtime), and loads the result.
 */
object TestCompiler {
    private val pluginJar: String =
        System.getProperty("crow.plugin.jar")
            ?: error("crow.plugin.jar is not set; run through Gradle")
    private val baseClasspath: List<String> =
        System.getProperty("java.class.path").split(File.pathSeparator)

    class Result(
        val exitCode: ExitCode,
        val messages: String,
        val outDir: File,
        private val classpath: List<File>,
    ) {
        val ok: Boolean
            get() = exitCode == ExitCode.OK

        fun assertOk(): Result {
            check(ok) { "Compilation failed ($exitCode):\n$messages" }
            return this
        }

        /** Loads the compiled classes (plus [classpath] dirs from earlier modules). */
        fun classLoader(): ClassLoader =
            URLClassLoader(
                (classpath + outDir).map { it.toURI().toURL() }.toTypedArray(),
                TestCompiler::class.java.classLoader,
            )

        /** Calls a top-level function `fileFacade.name()` and returns its result. */
        fun call(fileFacade: String, name: String): Any? {
            val cls = classLoader().loadClass(fileFacade)
            return cls.getMethod(name).invoke(null)
        }
    }

    /**
     * Compiles [sources] (file name → code) as module [moduleName]. [dependencies] are earlier
     * results whose output is on this module's classpath (multi-module tests).
     */
    fun compile(
        moduleName: String,
        sources: Map<String, String>,
        dependencies: List<Result> = emptyList(),
        hotReload: Boolean = false,
    ): Result {
        val srcDir = Files.createTempDirectory("crow-src-$moduleName").toFile()
        val outDir = Files.createTempDirectory("crow-out-$moduleName").toFile()
        val files = sources.map { (name, code) -> File(srcDir, name).also { it.writeText(code) } }
        val depDirs = dependencies.flatMap { it.depChain() }
        val classpath =
            (baseClasspath + depDirs.map { it.absolutePath }).joinToString(File.pathSeparator)
        val args = buildList {
            add("-no-stdlib")
            add("-no-reflect")
            add("-jvm-target")
            add("17")
            add("-module-name")
            add(moduleName)
            add("-classpath")
            add(classpath)
            add("-d")
            add(outDir.absolutePath)
            add("-Xplugin=$pluginJar")
            if (hotReload) {
                add("-P")
                add("plugin:build.crow:hotReload=true")
            }
            addAll(files.map { it.absolutePath })
        }
        val buffer = ByteArrayOutputStream()
        val exit = K2JVMCompiler().exec(PrintStream(buffer), *args.toTypedArray())
        return Result(exit, buffer.toString(), outDir, depDirs)
    }

    private fun Result.depChain(): List<File> = listOf(outDir) + classpathDirs()

    private fun Result.classpathDirs(): List<File> {
        val field = Result::class.java.getDeclaredField("classpath").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return field.get(this) as List<File>
    }
}
