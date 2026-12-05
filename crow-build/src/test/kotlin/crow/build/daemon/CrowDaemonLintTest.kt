package crow.build.daemon

import crow.build.android.AdbCommandResult
import crow.build.mcp.CrowMcpServer
import crow.build.resolve.CrowLock
import crow.codegen.CrowVersion
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestLoader
import crow.live.HotReloadOutcome
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CrowDaemonLintTest {

    @Test
    fun projectLintRpcReportsErrorsWarningsAndRespectsStrictMode() {
        val shortBase = File("/tmp/crow-lint-${System.nanoTime() % 1_000_000L}").apply { mkdirs() }
        val projDir = File(shortBase, "app").apply { mkdirs() }
        File(projDir, "crow.jsonc")
            .writeText(
                """
                {
                  "name": "lint-demo",
                  "package": "com.example.lintdemo"
                }
                """
                    .trimIndent()
            )
        val dataDir = File(projDir, "src/main/kotlin/com/example/lintdemo/data").apply { mkdirs() }
        val repoFile = File(dataDir, "BadRepo.kt")
        repoFile.writeText(
            """
            package com.example.lintdemo.data
            import android.content.Context
            class BadRepo
            """
                .trimIndent()
        )

        val server =
            CrowDaemonServer(CrowDaemonConfig(crowHome = shortBase, idleTimeoutMs = 60_000L))
        try {
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                // 1. CL1003 error fails project/lint.
                val badRes =
                    client.callRpc(
                        "project/lint",
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(projDir.absolutePath),
                            "skipCompiler" to ConfigNode.BoolNode(true),
                        ),
                    ) as ConfigNode.ObjectNode
                assertFalse((badRes.entries["ok"] as ConfigNode.BoolNode).value)
                assertEquals(1L, (badRes.entries["errorCount"] as ConfigNode.IntNode).value)
                val findings = (badRes.entries["findings"] as ConfigNode.ArrayNode).elements
                assertEquals(1, findings.size)
                val first = findings.single() as ConfigNode.ObjectNode
                assertEquals("CL1003", (first.entries["rule"] as ConfigNode.StringNode).value)
                assertEquals("error", (first.entries["severity"] as ConfigNode.StringNode).value)

                // 2. Fix CL1003, introduce CL1004 size warning (> maxLines=5).
                repoFile.writeText(
                    buildString {
                        appendLine("package com.example.lintdemo.data")
                        repeat(10) { appendLine("val line$it = $it") }
                    }
                )
                val warnRes =
                    client.callRpc(
                        "project/lint",
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(projDir.absolutePath),
                            "maxLines" to ConfigNode.IntNode(5L),
                            "strict" to ConfigNode.BoolNode(false),
                            "skipCompiler" to ConfigNode.BoolNode(true),
                        ),
                    ) as ConfigNode.ObjectNode
                assertTrue((warnRes.entries["ok"] as ConfigNode.BoolNode).value)
                assertEquals(0L, (warnRes.entries["errorCount"] as ConfigNode.IntNode).value)
                assertEquals(1L, (warnRes.entries["warningCount"] as ConfigNode.IntNode).value)

                // 3. Same warning fails under --strict.
                val strictRes =
                    client.callRpc(
                        "project/lint",
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(projDir.absolutePath),
                            "maxLines" to ConfigNode.IntNode(5L),
                            "strict" to ConfigNode.BoolNode(true),
                            "skipCompiler" to ConfigNode.BoolNode(true),
                        ),
                    ) as ConfigNode.ObjectNode
                assertFalse((strictRes.entries["ok"] as ConfigNode.BoolNode).value)
                assertEquals(1L, (strictRes.entries["warningCount"] as ConfigNode.IntNode).value)
            }
        } finally {
            server.close()
            shortBase.deleteRecursively()
        }
    }

    @Test
    fun mcpDiagnosticsIncludesCrowLinterFindings() {
        val projDir = File("/tmp/crow-mcp-lint-${System.nanoTime() % 1_000_000L}").apply { mkdirs() }
        try {
            File(projDir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "mcp-lint-demo",
                      "package": "com.example.mcplint"
                    }
                    """
                        .trimIndent()
                )
            val uiDir = File(projDir, "src/main/kotlin/com/example/mcplint/home").apply { mkdirs() }
            File(uiDir, "HomeScreen.kt")
                .writeText(
                    """
                    package com.example.mcplint.home
                    import okhttp3.OkHttpClient
                    @Ui fun HomeScreen() {}
                    """
                        .trimIndent()
                )
            CrowMcpServer(defaultProjectDir = projDir).use { mcp ->
                val rawReply =
                    checkNotNull(
                        mcp.handleMessage(
                            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"crow_diagnostics","arguments":{"projectDir":"${projDir.absolutePath.replace("\\", "\\\\")}"}}}"""
                        )
                    )
                val reply = JsoncParser.parseObject(rawReply, "mcp-reply")
                val result = reply.entries["result"] as ConfigNode.ObjectNode
                val content = (result.entries["content"] as ConfigNode.ArrayNode).elements
                val text =
                    ((content.first() as ConfigNode.ObjectNode).entries["text"] as ConfigNode.StringNode)
                        .value
                val payload = JsoncParser.parseObject(text, "diag-payload")
                val lint = (payload.entries["lint"] as ConfigNode.ArrayNode).elements
                assertEquals(1, lint.size, text)
                val finding = lint.single() as ConfigNode.ObjectNode
                assertEquals("CL1002", (finding.entries["rule"] as ConfigNode.StringNode).value)
            }
        } finally {
            projDir.deleteRecursively()
        }
    }

    @Test
    fun projectLintRpcRunsK2CompilerAndSurfacesCr30xxWarningsWithClientEnv() {
        val localRepo = System.getProperty("crow.local.repo")?.let(::File)
        if (localRepo == null || !localRepo.isDirectory) {
            println("Skipping K2 project/lint test: crow.local.repo not set")
            return
        }
        val crowVersion = System.getProperty("crow.version") ?: CrowVersion.CURRENT
        val shortBase = File("/tmp/crow-lint-k2-${System.nanoTime() % 1_000_000L}").apply { mkdirs() }
        val projDir = File(shortBase, "app").apply { mkdirs() }
        File(projDir, "crow.jsonc")
            .writeText(
                """
                {
                  "name": "lint-k2-demo",
                  "package": "com.example.lintk2",
                  "crow": { "version": "$crowVersion", "jvmTarget": 17, "routes": false },
                  "repositories": [
                    { "name": "crowLocal", "url": "${localRepo.toURI()}" },
                    "mavenCentral",
                    "google"
                  ],
                  "config": {
                    "API_TOKEN": "${'$'}{env:CROW_CLIENT_ONLY_TOKEN}"
                  },
                  "dependencies": {
                    "crow-signals": "bom",
                    "crow-runtime": "bom"
                  }
                }
                """
                    .trimIndent()
            )
        val srcDir = File(projDir, "src/main/kotlin/com/example/lintk2").apply { mkdirs() }
        File(srcDir, "Screen.kt")
            .writeText(
                """
                package com.example.lintk2

                import crow.runtime.Ui
                import crow.signals.signal

                @Ui
                fun Screen(items: List<String>) {
                    val token = CrowConfig.API_TOKEN
                    for (item in items) {
                        val s = signal(item + token)
                    }
                }
                """
                    .trimIndent()
            )

        val server =
            CrowDaemonServer(CrowDaemonConfig(crowHome = shortBase, idleTimeoutMs = 60_000L))
        try {
            val info = server.startAsync()
            CrowDaemonClient.connect(info).use { client ->
                val clientEnv =
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "CROW_CLIENT_ONLY_TOKEN" to ConfigNode.StringNode("secret-from-cli")
                        )
                    )
                // 1. skipCompiler=false runs K2 + :crow-compiler; CR3001 warning passes non-strict.
                val nonStrict =
                    client.callRpc(
                        "project/lint",
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(projDir.absolutePath),
                            "strict" to ConfigNode.BoolNode(false),
                            "skipCompiler" to ConfigNode.BoolNode(false),
                            "env" to clientEnv,
                        ),
                    ) as ConfigNode.ObjectNode
                assertTrue((nonStrict.entries["ok"] as ConfigNode.BoolNode).value, nonStrict.toString())
                val findings = (nonStrict.entries["findings"] as ConfigNode.ArrayNode).elements
                val cr3001 =
                    findings
                        .map { it as ConfigNode.ObjectNode }
                        .filter { (it.entries["rule"] as? ConfigNode.StringNode)?.value == "CR3001" }
                assertTrue(cr3001.isNotEmpty(), "Expected CR3001 warning in $nonStrict")

                // 2. Same CR3001 warning fails under strict=true.
                val strictRes =
                    client.callRpc(
                        "project/lint",
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(projDir.absolutePath),
                            "strict" to ConfigNode.BoolNode(true),
                            "skipCompiler" to ConfigNode.BoolNode(false),
                            "env" to clientEnv,
                        ),
                    ) as ConfigNode.ObjectNode
                assertFalse((strictRes.entries["ok"] as ConfigNode.BoolNode).value, strictRes.toString())

                // 4. Unknown --flavor fails loudly even with skipCompiler=true.
                val badFlavor =
                    client.callRpc(
                        "project/lint",
                        mapOf(
                            "projectDir" to ConfigNode.StringNode(projDir.absolutePath),
                            "flavor" to ConfigNode.StringNode("nonexistent"),
                            "skipCompiler" to ConfigNode.BoolNode(true),
                        ),
                    ) as ConfigNode.ObjectNode
                assertFalse((badFlavor.entries["ok"] as ConfigNode.BoolNode).value, badFlavor.toString())
                assertTrue(
                    "nonexistent" in ((badFlavor.entries["output"] as? ConfigNode.StringNode)?.value.orEmpty()),
                    badFlavor.toString(),
                )
            }
        } finally {
            server.close()
            shortBase.deleteRecursively()
        }
    }

    @Test
    fun lockIdentityRemainsStableAcrossFlavorsVersionOverridesAndEnvValues() {
        val dir = File("/tmp/crow-lock-id-${System.nanoTime() % 1_000_000L}").apply { mkdirs() }
        try {
            val manifestFile =
                File(dir, "crow.jsonc").apply {
                    writeText(
                        """
                        {
                          "name": "lock-stable",
                          "package": "com.example.lockstable",
                          "version": "1.0.0",
                          "config": {
                            "API_KEY": "${'$'}{env:API_KEY}"
                          },
                          "flavors": {
                            "free": { "applicationIdSuffix": ".free" },
                            "pro": { "applicationIdSuffix": ".pro" }
                          }
                        }
                        """
                            .trimIndent()
                    )
                }
            val raw = ManifestLoader.loadFile(manifestFile).manifest
            val rawHash = raw.manifestHash()
            val freeV1 =
                raw.resolveFlavor(
                    flavorName = "free",
                    versionCodeOverride = 10,
                    versionNameOverride = "1.0.0-ci",
                    envLookup = { if (it == "API_KEY") "key-A" else null },
                )
            val proV2 =
                raw.resolveFlavor(
                    flavorName = "pro",
                    versionCodeOverride = 99,
                    versionNameOverride = "2.0.0-release",
                    envLookup = { if (it == "API_KEY") "key-B-different" else null },
                )
            assertEquals(rawHash, freeV1.manifest.lockIdentity)
            assertEquals(rawHash, proV2.manifest.lockIdentity)
            val lock =
                CrowLock(
                    manifestHash = rawHash,
                    repositories = listOf("https://repo1.maven.org/maven2"),
                    artifacts = emptyMap(),
                )
            lock.verifyMatches(freeV1.manifest)
            lock.verifyMatches(proV2.manifest)
            assertEquals(rawHash, freeV1.manifest.manifestHash())
            assertEquals(rawHash, proV2.manifest.manifestHash())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun liveDevThreadsFlavorOverridesAndClientEnvIntoAppIdAndWatchedSourceRoots() {
        val base = File("/tmp/crow-dev-flavor-${System.nanoTime() % 1_000_000L}").apply { mkdirs() }
        try {
            val projDir = File(base, "app").apply { mkdirs() }
            File(projDir, "src/main/kotlin").mkdirs()
            val proKt =
                File(projDir, "src/pro/kotlin/FlavorOnly.kt").apply {
                    parentFile.mkdirs()
                    writeText("fun proTag() = \"v1\"\n")
                }
            File(projDir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "dev-flavored",
                      "package": "com.example.devflav",
                      "version": "1.0.0",
                      "defaultFlavor": "free",
                      "config": {
                        "API_KEY": "${'$'}{env:DEV_CLIENT_KEY}"
                      },
                      "flavors": {
                        "free": { "applicationIdSuffix": ".free" },
                        "pro": { "applicationIdSuffix": ".pro" }
                      }
                    }
                    """
                        .trimIndent()
                )

            val forwardedAppIds = CopyOnWriteArrayList<String>()
            val reloadedFiles = CopyOnWriteArrayList<String>()
            val observedFlavors = CopyOnWriteArrayList<String?>()
            val observedVersionCodes = CopyOnWriteArrayList<Int?>()
            val observedVersionNames = CopyOnWriteArrayList<String?>()
            val observedEnvKeys = CopyOnWriteArrayList<String?>()
            val runInvocations = CopyOnWriteArrayList<List<Any?>>()
            val watching = CountDownLatch(1)
            val reloadDone = CountDownLatch(1)
            val restartDone = CountDownLatch(2)

            CrowDaemonServer(CrowDaemonConfig(crowHome = File(base, "home"), forceTcp = true)).use { srv ->
                srv.devRunOnDeviceWithOptionsOverride = { _, _, _, flavor, vc, vn, env, _ ->
                    runInvocations += listOf(flavor, vc, vn, env?.get("DEV_CLIENT_KEY"))
                    restartDone.countDown()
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
                    observedFlavors += options.flavor
                    observedVersionCodes += options.versionCodeOverride
                    observedVersionNames += options.versionNameOverride
                    observedEnvKeys += options.env?.get("DEV_CLIENT_KEY")
                    val firstEdit = reloadDone.count > 0
                    reloadDone.countDown()
                    HotReloadOutcome(
                        ok = firstEdit,
                        skippedNoOp = false,
                        incremental = true,
                        compileMs = 3,
                        diffMs = 1,
                        dexMs = 1,
                        pushMs = 1,
                        applyMs = 0,
                        totalMs = 6,
                        changedClassCount = 1,
                        dexBytes = 128,
                        reloadedKeys = emptyList(),
                        restartReason = if (firstEdit) null else "added a method signature",
                    )
                }
                val info = srv.startAsync()
                val devFuture =
                    CompletableFuture.supplyAsync {
                        CrowDaemonClient.connect(info).use { client ->
                            client.callRpc(
                                method = "live/dev",
                                params =
                                    mapOf(
                                        "projectDir" to ConfigNode.StringNode(projDir.absolutePath),
                                        "device" to ConfigNode.StringNode("emulator-5554"),
                                        "port" to ConfigNode.IntNode(19876),
                                        "flavor" to ConfigNode.StringNode("pro"),
                                        "versionCode" to ConfigNode.IntNode(42),
                                        "versionName" to ConfigNode.StringNode("2.0.0-dev"),
                                        "env" to
                                            ConfigNode.ObjectNode(
                                                linkedMapOf(
                                                    "DEV_CLIENT_KEY" to
                                                        ConfigNode.StringNode("live-secret")
                                                )
                                            ),
                                    ),
                                streamId = 1,
                            ) { method, params ->
                                if (
                                    method == "live/log" &&
                                        (params.entries["line"] as? ConfigNode.StringNode)
                                            ?.value
                                            ?.startsWith("Watching") == true
                                ) {
                                    watching.countDown()
                                }
                            }
                        }
                    }
                assertTrue(watching.await(15, TimeUnit.SECONDS), "Timed out waiting for live/dev ready")
                assertEquals(listOf("com.example.devflav.pro"), forwardedAppIds)

                // Editing a flavor-only Kotlin file under src/pro/kotlin must trigger hot reload!
                Thread.sleep(150)
                proKt.writeText("fun proTag() = \"v2\"\n")
                assertTrue(
                    reloadDone.await(10, TimeUnit.SECONDS),
                    "Editing src/pro/kotlin/FlavorOnly.kt did not trigger hot reload",
                )
                assertTrue("FlavorOnly.kt" in reloadedFiles, reloadedFiles.toString())
                assertEquals(listOf<String?>("pro"), observedFlavors.toList())
                assertEquals(listOf<Int?>(42), observedVersionCodes.toList())
                assertEquals(listOf<String?>("2.0.0-dev"), observedVersionNames.toList())
                assertEquals(listOf<String?>("live-secret"), observedEnvKeys.toList())

                // Second edit triggers a structural restart (`restartForEdit`): must preserve
                // flavor, version overrides, and caller env!
                Thread.sleep(200)
                proKt.writeText("fun proTag() = \"v3\"\nfun extraMethod() = 1\n")
                assertTrue(
                    restartDone.await(10, TimeUnit.SECONDS),
                    "Structural edit did not trigger restartForEdit",
                )
                val expectedRun = listOf<Any?>("pro", 42, "2.0.0-dev", "live-secret")
                assertEquals(
                    listOf(expectedRun, expectedRun),
                    runInvocations.toList(),
                    "Both initial launch and restartForEdit must forward flavor/overrides/env",
                )

                srv.close()
                runCatching { devFuture.get(5, TimeUnit.SECONDS) }
            }
        } finally {
            base.deleteRecursively()
        }
    }
}
