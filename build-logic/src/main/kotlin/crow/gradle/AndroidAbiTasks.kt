package crow.gradle

import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi
import org.jetbrains.kotlin.buildtools.api.KotlinToolchains
import org.jetbrains.kotlin.buildtools.api.abi.AbiValidationToolchain

/**
 * Dumps the public JVM ABI of an AGP 9 Android library module using Kotlin's public
 * [AbiValidationToolchain] Build Tools API.
 *
 * Used by `crow.abi` for `com.android.library` modules because AGP 9's built-in Kotlin compilation
 * does not populate KGP's legacy `KotlinAndroidTarget.compilations` container.
 */
@OptIn(ExperimentalBuildToolsApi::class)
public abstract class DumpAndroidKotlinAbiTask : DefaultTask() {

    /** Classpath providing `kotlin-build-tools-impl` for [KotlinToolchains.loadImplementation]. */
    @get:Classpath public abstract val buildToolsClasspath: ConfigurableFileCollection

    /** Compiled release class directories (Kotlin + Java) whose public ABI should be dumped. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val classDirectories: ConfigurableFileCollection

    /** Destination `.api` dump file (e.g. `api/<module>.api`). */
    @get:OutputFile public abstract val outputFile: RegularFileProperty

    @TaskAction
    public fun dump() {
        val out = outputFile.get().asFile
        out.parentFile.mkdirs()
        val rendered = renderJvmAbi(buildToolsClasspath.files, classDirectories.files)
        out.writeText(rendered)
    }
}

/**
 * Compares the generated ABI dump of an AGP 9 Android library module against its committed
 * reference `.api` file, failing with a unified diff on any unreviewed change.
 */
@OptIn(ExperimentalBuildToolsApi::class)
public abstract class CheckAndroidKotlinAbiTask : DefaultTask() {

    /** Classpath providing `kotlin-build-tools-impl` for [KotlinToolchains.loadImplementation]. */
    @get:Classpath public abstract val buildToolsClasspath: ConfigurableFileCollection

    /** Committed reference `.api` dump file under `<module>/api/`. */
    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val referenceFile: RegularFileProperty

    /** Freshly dumped `.api` file produced in `build/`. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    public abstract val actualFile: RegularFileProperty

    @TaskAction
    public fun check() {
        val expected = referenceFile.get().asFile
        val actual = actualFile.get().asFile
        if (!expected.isFile) {
            throw GradleException(
                "Missing reference ABI dump: ${expected.path}. Run `gradle updateApi` to generate it."
            )
        }
        val diff = StringBuilder()
        val toolchains =
            KotlinToolchains.loadImplementation(buildToolsClasspath.files.map(File::toPath))
        val abi = toolchains.getToolchain(AbiValidationToolchain::class.java)
        toolchains.createBuildSession().use { session ->
            val op =
                abi.compareAbiTextFilesOperationBuilder(diff, expected.toPath(), actual.toPath())
                    .build()
            session.executeOperation(op)
        }
        if (diff.isNotEmpty()) {
            throw GradleException(
                "Public ABI differs from ${expected.name}. Review the diff and run `gradle updateApi` if intentional:\n$diff"
            )
        }
    }
}

@OptIn(ExperimentalBuildToolsApi::class)
private fun renderJvmAbi(toolchainJars: Set<File>, classDirs: Set<File>): String {
    val inputFiles =
        classDirs
            .filter(File::exists)
            .flatMap { entry ->
                if (entry.isDirectory) {
                    entry
                        .walkTopDown()
                        .filter { it.isFile && (it.extension == "class" || it.extension == "jar") }
                        .toList()
                } else {
                    listOf(entry)
                }
            }
            .sortedBy { it.invariantSeparatorsPath }
            .map(File::toPath)
    if (inputFiles.isEmpty()) {
        throw GradleException("No compiled .class or .jar files found to dump ABI from: $classDirs")
    }
    val sb = StringBuilder()
    val toolchains = KotlinToolchains.loadImplementation(toolchainJars.map(File::toPath))
    val abi = toolchains.getToolchain(AbiValidationToolchain::class.java)
    toolchains.createBuildSession().use { session ->
        val op = abi.dumpJvmAbiToStringOperationBuilder(sb, inputFiles).build()
        session.executeOperation(op)
    }
    return sb.toString()
}
