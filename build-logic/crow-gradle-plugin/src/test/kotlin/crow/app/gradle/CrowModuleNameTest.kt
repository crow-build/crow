package crow.app.gradle

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

class CrowModuleNameTest {
    @Test
    fun appCompilesUnderTheManifestNameNotTheGradleProjectName() {
        val dir = Files.createTempDirectory("crow-plugin-module-name-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "crow-demo.app",
                      "package": "com.example.demo"
                    }
                    """
                        .trimIndent()
                )
            // The Gradle project is called "demo"; crow-build compiles with crow.jsonc's name.
            val project = ProjectBuilder.builder().withProjectDir(dir).withName("demo").build()
            project.plugins.apply(CrowAppPlugin::class.java)
            (project as ProjectInternal).evaluate()

            val main = project.tasks.getByName("compileDebugKotlin") as KotlinJvmCompile
            assertEquals("crow_demo_app", main.compilerOptions.moduleName.orNull)
            val release = project.tasks.getByName("compileReleaseKotlin") as KotlinJvmCompile
            assertEquals("crow_demo_app", release.compilerOptions.moduleName.orNull)

            val unitTest = project.tasks.getByName("compileDebugUnitTestKotlin") as KotlinJvmCompile
            assertNotEquals("crow_demo_app", unitTest.compilerOptions.moduleName.orNull)
        } finally {
            dir.deleteRecursively()
        }
    }
}
