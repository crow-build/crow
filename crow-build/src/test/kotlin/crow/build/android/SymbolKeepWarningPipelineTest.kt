package crow.build.android

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Verifies Item 4 end-to-end in [AndroidBuildPipeline]: unknown `symbols.keep` entries emit located
 * build warnings naming the entry and closest real Material Symbol names without failing the build.
 */
class SymbolKeepWarningPipelineTest {

    @Test
    fun checkDiagnosticsEmitsLocatedWarningForUnknownSymbolsKeepEntry() {
        val root = Files.createTempDirectory("crow-sym-warn-").toFile()
        try {
            val emptyRepo = File(root, "repo").apply { mkdirs() }
            val proj = File(root, "app").apply { mkdirs() }
            val manifestFile =
                File(proj, "crow.jsonc").apply {
                    writeText(
                        """
                        {
                          "name": "sym-demo",
                          "package": "com.example.symdemo",
                          "repositories": ["${emptyRepo.absolutePath.replace("\\", "/")}"],
                          "symbols": {
                            "keep": ["rounded:home", "rounded:auto_awesome", "rounded:setings"]
                          }
                        }
                        """
                            .trimIndent() + "\n"
                    )
                }
            File(proj, "src/main/kotlin/com/example/symdemo/Main.kt").apply {
                parentFile.mkdirs()
                writeText("package com.example.symdemo\nfun main() {}\n")
            }

            val diag =
                AndroidBuildPipeline()
                    .checkDiagnostics(
                        proj,
                        AndroidBuildOptions(
                            cacheDir = File(root, "cache"),
                            crowCompilerPluginJar = null,
                        ),
                    )
            assertTrue(diag.ok, "Unknown symbols.keep must warn, not fail: ${diag.errorMessage}")
            val warnings = diag.diagnostics.filter { it.severity == "warning" }
            assertTrue(
                warnings.size == 2,
                "Expected 2 warnings (auto_awesome and rounded:setings), got: $warnings",
            )
            val autoWarn = warnings.first { "auto_awesome" in it.message }
            assertTrue(
                "auto_awesome_mosaic" in autoWarn.message,
                "Warning must suggest closest real names: ${autoWarn.message}",
            )
            assertTrue(
                autoWarn.file == manifestFile.canonicalPath && autoWarn.line == 6,
                "Warning must point at crow.jsonc line 6, got ${autoWarn.file}:${autoWarn.line}",
            )
            val settingsWarn = warnings.first { "rounded:setings" in it.message }
            assertTrue(
                "rounded:settings" in settingsWarn.message,
                "Warning must suggest rounded:settings: ${settingsWarn.message}",
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
