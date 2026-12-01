package crow.routes.gradle

import com.android.build.api.dsl.CommonExtension
import com.android.build.api.variant.AndroidComponentsExtension
import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SkipWhenEmpty
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskAction

/**
 * File-based routing (docs/proposal/ROUTING.md): a `routes` folder inside the module's Kotlin
 * package (default: `src/main/kotlin/<namespace>/routes`, with fallback to `src/main/routes`)
 * defines the app's URLs, and `generateRoutes` writes `Routes` (a class per page) and its
 * `RouteTable` into [RoutesExtension.packageName] (default on Android: `<namespace>.routes`).
 *
 * ```kotlin
 * plugins { id("build.crow.routes") }
 * ```
 */
public class RoutesPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val extension = project.extensions.create("crowRoutes", RoutesExtension::class.java)
        val mainKotlinRoot = project.layout.projectDirectory.dir("src/main/kotlin")
        val legacyMainRoutes = project.layout.projectDirectory.dir("src/main/routes")

        fun resolveDefaultRoutesDir(pkg: String?): File {
            val rel = pkg?.replace('.', '/')
            val inMain = rel?.let { mainKotlinRoot.dir(it).asFile }
            if (inMain != null && (inMain.exists() || !legacyMainRoutes.asFile.exists()))
                return inMain
            return legacyMainRoutes.asFile
        }

        extension.routesDir.convention(
            extension.packageName
                .map { pkg ->
                    project.layout.projectDirectory.dir(
                        project.relativePath(resolveDefaultRoutesDir(pkg))
                    )
                }
                .orElse(legacyMainRoutes)
        )
        val generate =
            project.tasks.register("generateRoutes", GenerateRoutes::class.java) {
                group = "build"
                description = "Generates Routes and its RouteTable from the routes folder"
                routesDir.set(extension.routesDir)
                packageName.set(extension.packageName)
                outputDir.set(project.layout.buildDirectory.dir("generated/crow/routes"))
            }

        for (androidPluginId in listOf("com.android.application", "com.android.library")) {
            project.plugins.withId(androidPluginId) {
                val components =
                    project.extensions.getByType(AndroidComponentsExtension::class.java)
                components.finalizeDsl { dsl ->
                    val ns = (dsl as? CommonExtension)?.namespace
                    if (!ns.isNullOrBlank() && !extension.packageName.isPresent) {
                        extension.packageName.convention("$ns.routes")
                    }
                }
                components.onVariants(components.selector().all()) { variant ->
                    val kotlin = variant.sources.kotlin ?: return@onVariants
                    val dir = extension.routesDir.get().asFile
                    if (!isInsideDirectory(dir, mainKotlinRoot.asFile)) {
                        kotlin.addStaticSourceDirectory(project.relativePath(dir))
                    }
                    kotlin.addGeneratedSourceDirectory(generate, GenerateRoutes::outputDir)
                }
            }
        }

        project.plugins.withId("org.jetbrains.kotlin.jvm") {
            val main =
                project.extensions.getByType(SourceSetContainer::class.java).getByName("main")
            val kotlin = main.extensions.getByName("kotlin") as SourceDirectorySet
            project.afterEvaluate {
                val dir = extension.routesDir.get().asFile
                if (!isInsideDirectory(dir, mainKotlinRoot.asFile)) {
                    kotlin.srcDir(dir)
                }
            }
            kotlin.srcDir(generate.flatMap { it.outputDir })
        }
    }
}

private fun isInsideDirectory(child: File, parent: File): Boolean =
    child.canonicalFile.toPath().startsWith(parent.canonicalFile.toPath())

/** Settings for [RoutesPlugin]. */
public abstract class RoutesExtension {
    /** The package `Routes` is generated in (defaults on Android to `<namespace>.routes`). */
    public abstract val packageName: Property<String>

    /**
     * The routes folder (defaults to `src/main/kotlin/<packageName as path>`, falling back to
     * `src/main/routes` when only that folder exists).
     */
    public abstract val routesDir: DirectoryProperty
}

/**
 * Reads the routes folder and writes `Routes.kt`; fails with every problem found, at its file and
 * line.
 */
@CacheableTask
public abstract class GenerateRoutes : DefaultTask() {
    @get:InputDirectory
    @get:SkipWhenEmpty
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val routesDir: DirectoryProperty

    @get:Input public abstract val packageName: Property<String>

    @get:OutputDirectory public abstract val outputDir: DirectoryProperty

    @TaskAction
    public fun generate() {
        val root = routesDir.get().asFile
        val sources =
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .map { RouteSource(it.relativeTo(root).invariantSeparatorsPath, it.readText()) }
                .toList()
        val code =
            try {
                generateRoutes(sources, packageName.get())
            } catch (e: RoutesException) {
                throw GradleException(
                    "The routes folder has problems:\n" +
                        e.errors.joinToString("\n") { "  ${root.path}/$it" }
                )
            }
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val file = out.resolve(packageName.get().replace('.', '/')).resolve("Routes.kt")
        file.parentFile.mkdirs()
        file.writeText(code)
    }
}
