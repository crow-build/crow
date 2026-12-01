import crow.gradle.CheckAndroidKotlinAbiTask
import crow.gradle.DumpAndroidKotlinAbiTask
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.tasks.Copy
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

/**
 * Enables binary-compatibility (ABI) validation for every Crow library module.
 *
 * - Kotlin/JVM modules use KGP's built-in `abiValidation()`.
 * - AGP 9 Android library modules use Kotlin's public `AbiValidationToolchain` Build Tools API over
 *   the release variant's compiled classes, producing `<module>/api/<module>.api` and exposing
 *   `updateKotlinAbi` / `checkKotlinAbi`.
 */
@OptIn(ExperimentalAbiValidation::class)
fun configureAbi() {
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            abiValidation()
        }
    }
    pluginManager.withPlugin("com.android.library") {
        val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")
        val kotlinVersion = libs.findVersion("kotlin").get().requiredVersion
        val abiTools =
            configurations.create("kotlinAbiTools") {
                isCanBeConsumed = false
                isCanBeResolved = true
            }
        dependencies.add(
            abiTools.name,
            "org.jetbrains.kotlin:kotlin-build-tools-impl:$kotlinVersion",
        )

        val actualDumpFile = layout.buildDirectory.file("kotlin/abi/${project.name}.api")
        val referenceDumpFile = layout.projectDirectory.file("api/${project.name}.api")

        val internalDump =
            tasks.register<DumpAndroidKotlinAbiTask>("internalDumpKotlinAbi") {
                group = "verification"
                description =
                    "Dumps the public release ABI of this Android library into the build directory."
                buildToolsClasspath.from(abiTools)
                outputFile.set(actualDumpFile)
            }

        afterEvaluate {
            internalDump.configure {
                classDirectories.from(
                    tasks.named<KotlinCompile>("compileReleaseKotlin").flatMap {
                        it.destinationDirectory
                    }
                )
                if (tasks.names.contains("compileReleaseJavaWithJavac")) {
                    classDirectories.from(
                        tasks
                            .named<org.gradle.api.tasks.compile.JavaCompile>(
                                "compileReleaseJavaWithJavac"
                            )
                            .flatMap { it.destinationDirectory }
                    )
                }
            }
        }

        val updateAbi =
            tasks.register<Copy>("updateKotlinAbi") {
                group = "verification"
                description =
                    "Writes the public release ABI of this Android library to api/${project.name}.api."
                from(internalDump.flatMap { it.outputFile })
                into(layout.projectDirectory.dir("api"))
            }

        val checkAbi =
            tasks.register<CheckAndroidKotlinAbiTask>("checkKotlinAbi") {
                group = "verification"
                description = "Checks that the public release ABI matches api/${project.name}.api."
                mustRunAfter(updateAbi)
                buildToolsClasspath.from(abiTools)
                referenceFile.set(referenceDumpFile)
                actualFile.set(internalDump.flatMap { it.outputFile })
            }

        tasks
            .matching { it.name == "check" }
            .configureEach {
                dependsOn(checkAbi)
            }
    }
}

configureAbi()
