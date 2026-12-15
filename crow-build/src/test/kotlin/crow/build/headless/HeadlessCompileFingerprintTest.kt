package crow.build.headless

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertNotEquals

/** The headless compile stamp must change when anything that feeds the compile changes. */
class HeadlessCompileFingerprintTest {
    @Test
    fun editingAFileInsideAClasspathDirectoryChangesTheFingerprint() {
        val root = Files.createTempDirectory("crow-cp-fp-").toFile()
        try {
            val cpDir = File(root, "classes").apply { mkdirs() }
            val classFile = File(cpDir, "a/B.class").apply { parentFile.mkdirs(); writeText("v1") }
            val src = File(root, "Main.kt").apply { writeText("fun main() {}") }
            fun fp() =
                HeadlessSessionManager().computeHeadlessCompileFingerprint(
                    moduleName = "m",
                    jvmTarget = 17,
                    applicationId = "com.example",
                    resourceFingerprint = "r",
                    sources = listOf(src),
                    compileClasspath = listOf(cpDir),
                    pluginJar = null,
                )
            val before = fp()
            classFile.writeText("v2-longer")
            classFile.setLastModified(classFile.lastModified() + 5_000)
            // The directory's own mtime stays put; only the file inside changed.
            assertNotEquals(before, fp(), "A changed class inside a classpath directory must change the stamp")
        } finally {
            root.deleteRecursively()
        }
    }
}
