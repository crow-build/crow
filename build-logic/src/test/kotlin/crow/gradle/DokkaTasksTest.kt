package crow.gradle

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.gradle.testfixtures.ProjectBuilder

class DokkaTasksTest {
    @Test
    fun `dokkaSourceLinkUri builds GitHub tree URL and trims extra slashes`() {
        val project = ProjectBuilder.builder().build()
        val uri =
            dokkaSourceLinkUri(
                    sourceRepo = project.providers.provider { " /crow-build/crow/ " },
                    sourceBranch = project.providers.provider { "/main/" },
                    moduleRelPath = "/crow-signals/",
                )
                .get()

        assertEquals("https://github.com/crow-build/crow/tree/main/crow-signals", uri.toString())
    }

    @Test
    fun `GenerateDokkaModuleDocTask writes module header, description, and optional extra markdown`() {
        val tempDir = Files.createTempDirectory("dokka-task-test").toFile()
        try {
            val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
            val outFile = File(tempDir, "build/generated/dokka/MODULE.md")
            val task =
                project.tasks
                    .register("genDoc", GenerateDokkaModuleDocTask::class.java) {
                        moduleName.set("crow-signals")
                        moduleDescription.set("  Fine-grained signals core.  ")
                        outputFile.set(outFile)
                    }
                    .get()

            task.generate()
            val plain = outFile.readText()
            assertEquals("# Module crow-signals\n\nFine-grained signals core.\n", plain)
            assertFalse(plain.contains("##"))

            task.extraMarkdown.set("## Extra\n\nDetails here.")
            task.generate()
            val withExtra = outFile.readText()
            assertTrue(
                withExtra.startsWith(
                    "# Module crow-signals\n\nFine-grained signals core.\n\n## Extra\n"
                )
            )
            assertTrue(withExtra.contains("Details here."))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
