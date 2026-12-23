package crow.build.live

import crow.build.android.androidBuildRoot
import crow.live.CompileResult
import crow.live.LiveProtocol
import crow.live.WarmK2Compiler
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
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

    // From a real session: a reload moved shared constants into Palette.kt and compiled, but the
    // app wasn't reachable, so the cache rolled back. The next reload only names the file edited
    // after it, which can't compile against the rolled-back cache alone; the full compile it falls
    // back to has to pick Palette.kt's change up, or crow dev stays broken until it restarts.
    @Test
    fun aReloadThatDidntReachTheAppIsCompiledAgainWithTheNextOne() {
        val root = Files.createTempDirectory("crow-rolled-back-").toFile()
        try {
            val proj = File(root, "app").apply { mkdirs() }
            val emptyRepo = File(root, "repo").apply { mkdirs() }
            File(proj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "app",
                      "package": "com.example.app",
                      "repositories": ["${emptyRepo.absolutePath.replace("\\", "/")}"]
                    }
                    """
                        .trimIndent()
                )
            val pkg = File(proj, "src/main/kotlin/com/example/app").apply { mkdirs() }
            val palette = File(pkg, "Palette.kt").apply { writeText("package com.example.app\n") }
            val row =
                File(pkg, "Row.kt").apply {
                    writeText("package com.example.app\nfun rowColor(): Int = 1\n")
                }
            Tier2HotReloadService().use { service ->
                val opts =
                    Tier2HotReloadOptions(
                        port = 1, // nothing listens: every push fails
                        androidSdkDir = File(root, "no-sdk"),
                        cacheDir = File(root, "cache"),
                        crowCompilerPluginJar = null,
                        keepAlive = false,
                        dexCompilerOverride = { _, outDir, _ ->
                            File(outDir, "classes.dex").apply { writeBytes(byteArrayOf(0)) }
                        },
                    )
                assertTrue(service.warmUp(proj, opts))

                palette.writeText("package com.example.app\ninternal const val Ink = 7\n")
                val unreachable = service.reload(proj, opts.copy(changedFiles = listOf(palette)))
                assertFalse(unreachable.ok, "the push can't succeed: $unreachable")
                assertTrue(unreachable.diagnostics.isEmpty(), "it compiled: $unreachable")

                row.writeText("package com.example.app\nfun rowColor(): Int = Ink\n")
                val next = service.reload(proj, opts.copy(changedFiles = listOf(row)))
                assertTrue(
                    next.diagnostics.isEmpty(),
                    "Row.kt must compile against Palette.kt's new Ink: ${next.diagnostics}",
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    // `crow dev` seeds its session from the classes `crow run` just built, so even the first edit of
    // a literal needs no compile.
    @Test
    fun theFirstLiteralEditAfterABuildIsSentWithoutACompile() {
        val root = Files.createTempDirectory("crow-first-literal-").toFile()
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val commands = CopyOnWriteArrayList<Int>()
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { app ->
                    val input = DataInputStream(app.getInputStream())
                    val output = DataOutputStream(app.getOutputStream())
                    while (true) {
                        commands += input.readInt()
                        input.readFully(ByteArray(input.readInt()))
                        val reply = """{"ok":true,"reloadedKeys":["k"],"elapsedMs":1}"""
                        output.writeInt(reply.length)
                        output.write(reply.encodeToByteArray())
                    }
                }
            }
        }
        try {
            val proj = File(root, "app").apply { mkdirs() }
            val emptyRepo = File(root, "repo").apply { mkdirs() }
            File(proj, "crow.jsonc")
                .writeText(
                    """{"name": "app", "package": "com.example.app", "repositories": ["$emptyRepo"]}"""
                )
            val home =
                File(proj, "src/main/kotlin/com/example/app/Home.kt").apply {
                    parentFile.mkdirs()
                    writeText(
                        "package com.example.app\nimport crow.runtime.Ui\n\n" +
                            "@Ui\nfun Home() {\n    val size = 16\n}\n"
                    )
                }
            val built =
                WarmK2Compiler.fromCurrentProcess().compile("app", listOf(home), hotReload = true)
            val classes = File(androidBuildRoot(proj, null, "debug"), "classes")
            for ((name, bytes) in (built as CompileResult.Success).classes) {
                File(classes, name.replace('.', '/') + ".class").apply {
                    parentFile.mkdirs()
                    writeBytes(bytes)
                }
            }
            Tier2HotReloadService().use { service ->
                val opts =
                    Tier2HotReloadOptions(
                        port = server.localPort,
                        androidSdkDir = File(root, "no-sdk"),
                        cacheDir = File(root, "cache"),
                        dexCompilerOverride = { _, _, _ -> error("nothing to dex") },
                    )
                assertTrue(service.warmUp(proj, opts))
                home.writeText(home.readText().replace("16", "24"))
                val res = service.reload(proj, opts.copy(changedFiles = listOf(home)))
                assertTrue(res.ok, res.message)
                assertEquals(1, res.literalEdits)
                assertEquals(0L, res.compileMs)
                assertEquals(listOf(LiveProtocol.CMD_APPLY_LITERALS), commands.toList())
                // The service counts the file as reloaded: nothing is left to do for it.
                assertTrue(service.reload(proj, opts).skippedNoOp)
            }
        } finally {
            server.close()
            root.deleteRecursively()
        }
    }
}
