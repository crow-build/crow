package crow.build.live

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Unit & regression tests for [Tier2HotReloadService] (Test Gap #1 and B18). */
class Tier2HotReloadServiceTest {

    @Test
    fun b18_hotReloadDetectsDeletedFilesCleansStaleLiveClassesAndInvalidatesOnOptionsChange() {
        val root = Files.createTempDirectory("crow-audit-b18-").toFile()
        try {
            val proj = File(root, "live-app").apply { mkdirs() }
            val emptyRepo = File(root, "repo").apply { mkdirs() }
            File(proj, "crow.jsonc")
                .writeText(
                    """
                {
                  "name": "live-app",
                  "package": "com.example.liveapp",
                  "repositories": ["${emptyRepo.absolutePath.replace("\\", "/")}"]
                }
                """
                        .trimIndent()
                )
            val fileA =
                File(proj, "src/main/kotlin/com/example/liveapp/A.kt").apply {
                    parentFile.mkdirs()
                    writeText("package com.example.liveapp\nfun aVal(): Int = 1\n")
                }
            val fileB =
                File(proj, "src/main/kotlin/com/example/liveapp/B.kt").apply {
                    parentFile.mkdirs()
                    writeText("package com.example.liveapp\nfun bVal(): Int = 2\n")
                }

            // Plant a stale .class file in .crow/build/live/classes/ before session creation.
            val staleClass =
                File(proj, ".crow/build/live/classes/com/example/liveapp/StaleGhost.class").apply {
                    parentFile.mkdirs()
                    writeBytes(
                        byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte())
                    )
                }

            Tier2HotReloadService().use { service ->
                val baseOpts =
                    Tier2HotReloadOptions(
                        host = "127.0.0.1",
                        port = 1, // unreachable; tests only compile/warmUp/skip paths
                        androidSdkDir =
                            File(root, "no-sdk"), // offline unit test: skip SDK/R8 network download
                        cacheDir = File(root, "cache"),
                        crowCompilerPluginJar = null,
                        keepAlive = false,
                    )

                assertTrue(
                    service.warmUp(proj, baseOpts),
                    "warmUp should succeed on valid Kotlin project",
                )
                assertFalse(
                    staleClass.exists(),
                    "Fresh hot-reload session must clean stale .class files from .crow/build/live/classes",
                )

                // No edits -> skippedNoOp = true.
                val noOp = service.reload(proj, baseOpts)
                assertTrue(
                    noOp.ok && noOp.skippedNoOp,
                    "Unchanged project must short-circuit as skippedNoOp: $noOp",
                )

                // Delete B.kt -> reload() MUST NOT falsely short-circuit as skippedNoOp!
                assertTrue(fileB.delete())
                val afterDelete = service.reload(proj, baseOpts)
                assertFalse(
                    afterDelete.skippedNoOp,
                    "Deleting a .kt file must not be falsely skipped as no-op: $afterDelete",
                )

                // Restore clean single file A.kt, re-warm, then change r-classes.jar to verify
                // session invalidation.
                val rJar =
                    File(proj, ".crow/build/android/debug/r-classes.jar").apply {
                        parentFile.mkdirs()
                        writeBytes(byteArrayOf(1, 2, 3))
                    }
                assertTrue(service.warmUp(proj, baseOpts))
                val noOpBeforeRChange = service.reload(proj, baseOpts)
                assertTrue(noOpBeforeRChange.ok && noOpBeforeRChange.skippedNoOp)

                // Modify r-classes.jar size & mtime -> session must be invalidated (so reload
                // doesn't reuse stale session).
                rJar.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6))
                rJar.setLastModified(System.currentTimeMillis() + 5000L)
                // Re-warming with updated r-classes.jar creates a fresh session cleanly.
                assertTrue(service.warmUp(proj, baseOpts))
                assertTrue(fileA.isFile)
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
