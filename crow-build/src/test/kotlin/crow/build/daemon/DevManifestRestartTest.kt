package crow.build.daemon

import crow.build.android.AdbCommandResult
import crow.build.android.BuildProgressEvent
import crow.build.resolve.CrowLock
import crow.build.resolve.LockedArtifact
import crow.build.resolve.LockedVariant
import crow.codegen.manifest.ConfigNode
import crow.live.HotReloadOutcome
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end `CrowDaemonServer` `live/dev` tests for manifest/lock auto-restart
 * (`DX-TESTING-0.1.1.md §3.5`).
 */
class DevManifestRestartTest {
    private fun manifestText(
        appId: String = "com.example.dev",
        extraAndroid: String = "",
        extraDeps: String = "",
        mainRoots: List<String> = listOf("src/main/kotlin"),
        testDeps: String = """"org.jetbrains.kotlin:kotlin-test-junit": "2.4.21"""",
    ): String {
        val rootsJson = mainRoots.joinToString(", ") { "\"$it\"" }
        return """
            {
              "schemaVersion": 1,
              "name": "dev-app",
              "version": "1.0.0",
              "package": "com.example.dev",
              "crow": "0.1.0",
              "android": {
                "applicationId": "$appId",
                "minSdk": 26,
                "compileSdk": 36,
                "targetSdk": 36
                ${if (extraAndroid.isBlank()) "" else ", $extraAndroid"}
              },
              "dependencies": {
                "build.crow:crow-ui": "bom"
                ${if (extraDeps.isBlank()) "" else ", $extraDeps"}
              },
              "testDependencies": {
                $testDeps
              },
              "sourceRoots": {
                "main": [$rootsJson]
              }
            }
            """
            .trimIndent()
    }

    private fun awaitCondition(
        timeoutMs: Long = 10_000L,
        describe: () -> String,
        check: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!check()) {
            assertTrue(System.nanoTime() < deadline, "Timed out waiting: ${describe()}")
            Thread.sleep(30)
        }
    }

    @Test
    fun brokenManifestStaysAliveFixingRestartsSelfTriggerIsSuppressedAndAppIdAndRootsUpdate() {
        val base = Files.createTempDirectory("crow-dev-restart-").toFile()
        try {
            val project = File(base, "app").apply { mkdirs() }
            val srcMain = File(project, "src/main/kotlin").apply { mkdirs() }
            val mainKt = File(srcMain, "Main.kt").apply { writeText("fun main() = 1\n") }
            val srcExtra = File(project, "src/extra/kotlin").apply { mkdirs() }
            val extraKt = File(srcExtra, "Extra.kt").apply { writeText("fun extra() = 1\n") }
            val manifestFile = File(project, "crow.jsonc").apply { writeText(manifestText()) }
            val lockFile = File(project, CrowLock.FILENAME)

            val runCount = AtomicInteger(0)
            val forwardedAppIds = CopyOnWriteArrayList<String>()
            val reloadedFiles = CopyOnWriteArrayList<String>()
            val progressPhases = CopyOnWriteArrayList<String>()
            val logLines = Collections.synchronizedList(ArrayList<String>())
            val liveEvents = CopyOnWriteArrayList<ConfigNode.ObjectNode>()
            val watching = CountDownLatch(1)

            CrowDaemonServer(CrowDaemonConfig(crowHome = File(base, "home"), forceTcp = true))
                .use { srv ->
                    srv.devConfigSettleMs = 100L
                    srv.devRunOnDeviceOverride = { dir, _, _, emitProgress ->
                        val n = runCount.incrementAndGet()
                        emitProgress(
                            BuildProgressEvent(
                                phase = "build",
                                message = "Rebuilding #$n",
                                percent = 50,
                                status = BuildProgressEvent.STATUS_RUNNING,
                            )
                        )
                        // Simulate runOnDevice updating crow.lock with a brand-new runtime sha256
                        // on
                        // every build — must NEVER self-trigger a second rebuild!
                        CrowLock(
                                manifestHash = "sha256:build-$n",
                                repositories = listOf("https://repo1.maven.org/maven2"),
                                artifacts =
                                    mapOf(
                                        "build.crow:crow-ui:0.1.0" to
                                            LockedArtifact(
                                                metadata = "pom",
                                                variants =
                                                    mapOf(
                                                        "android-runtime" to
                                                            LockedVariant(
                                                                url = "https://example.test/ui.aar",
                                                                sha256 = "sha-build-$n",
                                                                packaging = "aar",
                                                            )
                                                    ),
                                            )
                                    ),
                            )
                            .writeTo(File(dir, CrowLock.FILENAME))
                        ConfigNode.ObjectNode(
                            linkedMapOf(
                                "device" to ConfigNode.StringNode("emulator-5554"),
                                "exitCode" to ConfigNode.IntNode(0L),
                                "ok" to ConfigNode.BoolNode(true),
                                "output" to ConfigNode.StringNode("installed"),
                            )
                        )
                    }
                    srv.devForwardToAgentOverride = { _, appId, _ ->
                        forwardedAppIds += appId
                        AdbCommandResult(ok = true, exitCode = 0, output = "ok")
                    }
                    srv.devWarmUpOverride = { _, _ -> true }
                    srv.devReloadOverride = { _, options ->
                        reloadedFiles += options.changedFiles.map { it.name }
                        HotReloadOutcome(
                            ok = true,
                            skippedNoOp = false,
                            incremental = true,
                            compileMs = 2,
                            diffMs = 1,
                            dexMs = 1,
                            pushMs = 1,
                            applyMs = 0,
                            totalMs = 5,
                            changedClassCount = 1,
                            dexBytes = 128,
                            reloadedKeys = emptyList(),
                        )
                    }

                    val info = srv.startAsync()
                    CrowDaemonClient.connect(info).use { dev ->
                        val call = CompletableFuture.runAsync {
                            runCatching {
                                dev.callRpc(
                                    "live/dev",
                                    mapOf(
                                        "projectDir" to ConfigNode.StringNode(project.absolutePath),
                                        "port" to ConfigNode.IntNode(19921),
                                    ),
                                    streamId = 1,
                                ) { method, params ->
                                    when (method) {
                                        "live/log" -> {
                                            val line =
                                                (params.entries["line"] as? ConfigNode.StringNode)
                                                    ?.value
                                                    .orEmpty()
                                            logLines += line
                                            if (line.startsWith("Watching")) watching.countDown()
                                        }
                                        "live/event" -> liveEvents += params
                                        "build/progress" -> {
                                            (params.entries["phase"] as? ConfigNode.StringNode)
                                                ?.value
                                                ?.let { progressPhases += it }
                                        }
                                    }
                                }
                            }
                        }

                        assertTrue(
                            watching.await(15, TimeUnit.SECONDS),
                            "Expected Watching: $logLines",
                        )
                        assertEquals(1, runCount.get(), "Initial startup runs runOnDevice once")
                        assertEquals(listOf("com.example.dev"), forwardedAppIds)

                        // 1. Non-runtime edit (comment + testDependencies): NO rebuild!
                        manifestFile.writeText(
                            "// comment\n" +
                                manifestText(
                                    testDeps =
                                        """"org.jetbrains.kotlin:kotlin-test-junit": "2.4.21", "build.crow:crow-runtime-test": "bom""""
                                )
                        )
                        Thread.sleep(450)
                        assertEquals(
                            1,
                            runCount.get(),
                            "Non-runtime edit must not rebuild: $logLines",
                        )

                        // 2. Broken manifest: emits error event, stays alive, skips .kt reload
                        // while broken.
                        manifestFile.writeText("{ broken jsonc")
                        awaitCondition(describe = { "error event: $liveEvents / $logLines" }) {
                            liveEvents.any {
                                (it.entries["event"] as? ConfigNode.StringNode)?.value == "error"
                            }
                        }
                        assertEquals(
                            1,
                            runCount.get(),
                            "Broken manifest must not invoke runOnDevice",
                        )

                        mainKt.writeText("fun main() = 2\n")
                        awaitCondition(describe = { "skipped reload log: $logLines" }) {
                            logLines.any { "skipped reload" in it && "crow.jsonc" in it }
                        }
                        assertTrue(
                            reloadedFiles.isEmpty(),
                            "Must not delta-reload while crow.jsonc is broken: $reloadedFiles",
                        )

                        // 3. Fix manifest with new applicationId + permission (keeping
                        //    sourceRoots unchanged so the same SourceWatcher stays alive):
                        //    triggers ONE rebuild (despite runOnDevice rewriting crow.lock!),
                        //    forwards progress, and re-forwards adb with new applicationId.
                        progressPhases.clear()
                        manifestFile.writeText(
                            manifestText(
                                appId = "com.example.dev2",
                                extraAndroid = """"permissions": ["android.permission.CAMERA"]""",
                            )
                        )
                        awaitCondition(describe = { "restarted event: $liveEvents / $logLines" }) {
                            liveEvents.any {
                                (it.entries["event"] as? ConfigNode.StringNode)?.value ==
                                    "restarted"
                            }
                        }
                        // Wait past settle window to confirm runOnDevice's crow.lock write did NOT
                        // self-trigger on the still-running watcher!
                        Thread.sleep(450)
                        assertEquals(
                            2,
                            runCount.get(),
                            "Self-trigger guard must prevent second rebuild after runOnDevice writes crow.lock",
                        )
                        assertTrue(
                            "build" in progressPhases,
                            "Manifest rebuild must forward progress events: $progressPhases",
                        )
                        assertEquals(
                            listOf("com.example.dev", "com.example.dev2"),
                            forwardedAppIds,
                            "Changing android.applicationId must re-run adb forward",
                        )
                        assertTrue(
                            liveEvents.any {
                                (it.entries["event"] as? ConfigNode.StringNode)?.value ==
                                    "rebuilding"
                            },
                            "Expected rebuilding event: $liveEvents",
                        )
                        assertTrue(lockFile.isFile)

                        // 4. Adding a new sourceRoots.main directory restarts the app and begins
                        //    watching .kt files in the newly added directory!
                        manifestFile.writeText(
                            manifestText(
                                appId = "com.example.dev2",
                                extraAndroid = """"permissions": ["android.permission.CAMERA"]""",
                                mainRoots = listOf("src/main/kotlin", "src/extra/kotlin"),
                            )
                        )
                        awaitCondition(describe = { "second restarted event: $liveEvents" }) {
                            liveEvents.count {
                                (it.entries["event"] as? ConfigNode.StringNode)?.value ==
                                    "restarted"
                            } >= 2
                        }
                        assertEquals(3, runCount.get())
                        Thread.sleep(150)
                        extraKt.writeText("fun extra() = 2\n")
                        awaitCondition(
                            describe = { "Extra.kt reload: $reloadedFiles / $logLines" }
                        ) {
                            "Extra.kt" in reloadedFiles
                        }

                        // 5. A crow.lock change alone (a git pull, `crow update`) restarts the app:
                        //    the runtime classpath changed even though crow.jsonc did not.
                        CrowLock(
                                manifestHash = "sha256:pulled",
                                repositories = listOf("https://repo1.maven.org/maven2"),
                                artifacts =
                                    mapOf(
                                        "build.crow:crow-ui:0.1.1" to
                                            LockedArtifact(
                                                metadata = "pom",
                                                variants =
                                                    mapOf(
                                                        "android-runtime" to
                                                            LockedVariant(
                                                                url =
                                                                    "https://example.test/ui-0.1.1.aar",
                                                                sha256 = "sha-pulled",
                                                                packaging = "aar",
                                                            )
                                                    ),
                                            )
                                    ),
                            )
                            .writeTo(lockFile)
                        awaitCondition(describe = { "lock-only restart: $liveEvents" }) {
                            liveEvents.any {
                                (it.entries["event"] as? ConfigNode.StringNode)?.value ==
                                    "restarted" &&
                                    (it.entries["trigger"] as? ConfigNode.StringNode)?.value ==
                                        CrowLock.FILENAME
                            }
                        }
                        assertEquals(4, runCount.get())

                        dev.close()
                        call.get(10, TimeUnit.SECONDS)
                    }
                }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun failedManifestBuildStaysAliveAndRetriesFullRestartOnNextKotlinSave() {
        val base = Files.createTempDirectory("crow-dev-fail-").toFile()
        try {
            val project = File(base, "app").apply { mkdirs() }
            val srcMain = File(project, "src/main/kotlin").apply { mkdirs() }
            val mainKt = File(srcMain, "Main.kt").apply { writeText("fun main() = 1\n") }
            val manifestFile = File(project, "crow.jsonc").apply { writeText(manifestText()) }

            val runCount = AtomicInteger(0)
            val reloadCount = AtomicInteger(0)
            val liveEvents = CopyOnWriteArrayList<ConfigNode.ObjectNode>()
            val watching = CountDownLatch(1)

            CrowDaemonServer(CrowDaemonConfig(crowHome = File(base, "home"), forceTcp = true))
                .use { srv ->
                    srv.devConfigSettleMs = 100L
                    srv.devRunOnDeviceOverride = { _, _, _, _ ->
                        val n = runCount.incrementAndGet()
                        if (n == 2) {
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "exitCode" to ConfigNode.IntNode(1L),
                                    "ok" to ConfigNode.BoolNode(false),
                                    "output" to ConfigNode.StringNode("compile error in Main.kt"),
                                )
                            )
                        } else {
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "device" to ConfigNode.StringNode("emulator-5554"),
                                    "exitCode" to ConfigNode.IntNode(0L),
                                    "ok" to ConfigNode.BoolNode(true),
                                    "output" to ConfigNode.StringNode("installed"),
                                )
                            )
                        }
                    }
                    srv.devForwardToAgentOverride = { _, _, _ ->
                        AdbCommandResult(ok = true, exitCode = 0, output = "ok")
                    }
                    srv.devWarmUpOverride = { _, _ -> true }
                    srv.devReloadOverride = { _, _ ->
                        reloadCount.incrementAndGet()
                        HotReloadOutcome(
                            ok = true,
                            skippedNoOp = false,
                            incremental = true,
                            compileMs = 1,
                            diffMs = 0,
                            dexMs = 0,
                            pushMs = 0,
                            applyMs = 0,
                            totalMs = 1,
                            changedClassCount = 1,
                            dexBytes = 64,
                            reloadedKeys = emptyList(),
                        )
                    }

                    val info = srv.startAsync()
                    CrowDaemonClient.connect(info).use { dev ->
                        val call = CompletableFuture.runAsync {
                            runCatching {
                                dev.callRpc(
                                    "live/dev",
                                    mapOf(
                                        "projectDir" to ConfigNode.StringNode(project.absolutePath),
                                        "port" to ConfigNode.IntNode(19922),
                                    ),
                                    streamId = 1,
                                ) { method, params ->
                                    if (method == "live/log") {
                                        val line =
                                            (params.entries["line"] as? ConfigNode.StringNode)
                                                ?.value
                                                .orEmpty()
                                        if (line.startsWith("Watching")) watching.countDown()
                                    } else if (method == "live/event") {
                                        liveEvents += params
                                    }
                                }
                            }
                        }

                        assertTrue(watching.await(15, TimeUnit.SECONDS))
                        assertEquals(1, runCount.get())

                        // Trigger manifest rebuild that fails (run #2).
                        manifestFile.writeText(
                            manifestText(
                                extraAndroid = """"permissions": ["android.permission.CAMERA"]"""
                            )
                        )
                        awaitCondition(
                            describe = { "error event after failed build: $liveEvents" }
                        ) {
                            liveEvents.any {
                                (it.entries["event"] as? ConfigNode.StringNode)?.value == "error"
                            }
                        }
                        assertEquals(2, runCount.get())

                        // Saving Main.kt must retry the full restart (run #3), NOT attempt delta
                        // reload!
                        mainKt.writeText("fun main() = 2\n")
                        awaitCondition(describe = { "restarted event after retry: $liveEvents" }) {
                            liveEvents.any {
                                (it.entries["event"] as? ConfigNode.StringNode)?.value ==
                                    "restarted"
                            }
                        }
                        assertEquals(3, runCount.get())
                        assertEquals(
                            0,
                            reloadCount.get(),
                            "After failed manifest build, saving .kt must retry full restart instead of delta reload",
                        )

                        dev.close()
                        call.get(10, TimeUnit.SECONDS)
                    }
                }
        } finally {
            base.deleteRecursively()
        }
    }

    // A build takes seconds. A save during it may come after the compiler read the file, and nobody
    // was watching yet, so it only showed with the next save.
    @Test
    fun filesSavedDuringABuildAreReloadedOnceItsAppRuns() {
        val base = Files.createTempDirectory("crow-dev-saved-").toFile()
        try {
            val project = File(base, "app").apply { mkdirs() }
            fun source(path: String) =
                File(project, path).apply {
                    parentFile.mkdirs()
                    writeText("val a = 1\n")
                }
            val mainKt = source("src/main/kotlin/Main.kt")
            source("src/main/kotlin/Untouched.kt")
            val extraKt = source("src/extra/kotlin/Extra.kt")
            val manifestFile = File(project, "crow.jsonc").apply { writeText(manifestText()) }
            val savedDuringBuild = listOf(mainKt, extraKt)
            val runCount = AtomicInteger(0)
            val reloaded = CopyOnWriteArrayList<String>()

            CrowDaemonServer(CrowDaemonConfig(crowHome = File(base, "home"), forceTcp = true))
                .use { srv ->
                    srv.devConfigSettleMs = 100L
                    srv.devRunOnDeviceOverride = { _, _, _, _ ->
                        savedDuringBuild[runCount.getAndIncrement()].writeText("val a = 22\n")
                        ConfigNode.ObjectNode(
                            linkedMapOf(
                                "device" to ConfigNode.StringNode("emulator-5554"),
                                "ok" to ConfigNode.BoolNode(true),
                            )
                        )
                    }
                    srv.devForwardToAgentOverride = { _, _, _ ->
                        AdbCommandResult(ok = true, exitCode = 0, output = "ok")
                    }
                    srv.devWarmUpOverride = { _, _ -> true }
                    srv.devReloadOverride = { _, options ->
                        reloaded += options.changedFiles.map { it.name }
                        HotReloadOutcome(
                            ok = true,
                            skippedNoOp = false,
                            incremental = true,
                            compileMs = 1,
                            diffMs = 0,
                            dexMs = 0,
                            pushMs = 0,
                            applyMs = 0,
                            totalMs = 1,
                            changedClassCount = 1,
                            dexBytes = 64,
                            reloadedKeys = emptyList(),
                        )
                    }
                    CrowDaemonClient.connect(srv.startAsync()).use { dev ->
                        val call = CompletableFuture.runAsync {
                            runCatching {
                                dev.callRpc(
                                    "live/dev",
                                    mapOf(
                                        "projectDir" to ConfigNode.StringNode(project.absolutePath),
                                        "port" to ConfigNode.IntNode(19923),
                                    ),
                                    streamId = 1,
                                ) { _, _ ->
                                }
                            }
                        }
                        awaitCondition(describe = { "startup: $reloaded" }) {
                            reloaded.toList() == listOf("Main.kt")
                        }
                        // A new source folder needs a rebuild, and then a new watcher.
                        manifestFile.writeText(
                            manifestText(mainRoots = listOf("src/main/kotlin", "src/extra/kotlin"))
                        )
                        awaitCondition(describe = { "rebuild: $reloaded" }) {
                            reloaded.toList() == listOf("Main.kt", "Extra.kt")
                        }
                        assertEquals(2, runCount.get())

                        dev.close()
                        call.get(10, TimeUnit.SECONDS)
                    }
                }
        } finally {
            base.deleteRecursively()
        }
    }
}
