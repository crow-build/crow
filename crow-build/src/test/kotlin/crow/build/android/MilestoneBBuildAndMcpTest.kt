package crow.build.android

import crow.build.daemon.CrowDaemonClient
import crow.build.daemon.CrowDaemonConfig
import crow.build.daemon.CrowDaemonServer
import crow.build.mcp.CrowMcpServer
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.live.LiveProtocol
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Base64
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End-to-end tests for Milestone B:
 * - Offline in-process R8 minification, dead-code elimination, mapping generation, and fail-fast
 *   validation
 * - Zero-Gradle headless JVM [TestRunner] (`crow test`) including `@BeforeTest`, `@AfterTest`,
 *   `@Ignore`, JUnit 4 `@Test(expected = ...)`, inherited hooks/tests, and filtering
 * - Fast [AndroidBuildPipeline.checkDiagnostics]
 * - First-class stdio [CrowMcpServer] (`crow mcp`) covering all 10 MCP tools + JSON-RPC
 *   error/notification spec
 * - [CrowDaemonServer] RPC handlers for `build/test`, `build/diagnostics`, and `live/act`
 */
class MilestoneBBuildAndMcpTest {

    private fun createTempProject(name: String): File =
        Files.createTempDirectory("crow-milestone-b-$name-").toFile()

    @Test
    fun releaseBuildWithMinifyRunsInProcessR8StripsDeadCodeProducesMappingAndFailsFastOnMisconfig() {
        val sdkTools = runCatching { AndroidSdkLocator.locate() }.getOrNull() ?: return
        val compileSdk =
            listOf(36, 35, 34).firstOrNull {
                runCatching { sdkTools.androidJar(it).isFile }.getOrDefault(false)
            } ?: return

        val projectDir = createTempProject("r8")
        try {
            File(projectDir, "crow.jsonc")
                .writeText(
                    """
                {
                  "name": "r8-demo",
                  "version": "1.0.0",
                  "package": "com.example.r8demo",
                  "crow": "0.1.0",
                  "targets": ["android"],
                  "android": {
                    "applicationId": "com.example.r8demo",
                    "minSdk": 26,
                    "compileSdk": $compileSdk,
                    "targetSdk": $compileSdk,
                    "hotReload": false
                  }
                }
                """
                        .trimIndent()
                )
            File(projectDir, "src/main/AndroidManifest.xml").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.r8demo">
                        <application android:label="R8Demo">
                            <activity android:name=".MainActivity" android:exported="true">
                                <intent-filter>
                                    <action android:name="android.intent.action.MAIN" />
                                    <category android:name="android.intent.category.LAUNCHER" />
                                </intent-filter>
                            </activity>
                        </application>
                    </manifest>
                    """
                        .trimIndent()
                )
            }
            File(projectDir, "src/main/kotlin/com/example/r8demo/MainActivity.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.r8demo

                    import android.app.Activity
                    import android.os.Bundle

                    class UnusedDeadCodeHelper {
                        fun computeHeavyUnusedTable(): List<String> =
                            (0..200).map { "DEAD_SENTINEL_MARKER_9999_${'$'}it" }
                    }

                    class MainActivity : Activity() {
                        override fun onCreate(savedInstanceState: Bundle?) {
                            super.onCreate(savedInstanceState)
                        }
                    }
                    """
                        .trimIndent()
                )
            }

            val pipeline = AndroidBuildPipeline()

            // --minify without --release must fail fast instead of silently skipping R8.
            val invalidMinify =
                pipeline.build(
                    projectDir = projectDir,
                    options =
                        AndroidBuildOptions(
                            release = false,
                            minify = true,
                            androidSdkDir = sdkTools.sdkDir,
                            crowCompilerPluginJar = null,
                            writeLockfile = false,
                        ),
                )
            assertFalse(invalidMinify.ok)
            assertTrue(invalidMinify.errorMessage.orEmpty().contains("--release"))

            val debugRes =
                pipeline.build(
                    projectDir = projectDir,
                    options =
                        AndroidBuildOptions(
                            release = false,
                            minify = false,
                            androidSdkDir = sdkTools.sdkDir,
                            crowCompilerPluginJar = null,
                            writeLockfile = false,
                        ),
                )
            assertTrue(debugRes.ok, "Debug build failed: ${debugRes.errorMessage}")

            // Release build without signing credentials must hard-fail, never fall back to debug key.
            val unsignedRelease =
                pipeline.build(
                    projectDir = projectDir,
                    options =
                        AndroidBuildOptions(
                            release = true,
                            minify = true,
                            androidSdkDir = sdkTools.sdkDir,
                            crowCompilerPluginJar = null,
                            writeLockfile = false,
                            env = emptyMap(),
                        ),
                )
            assertFalse(unsignedRelease.ok)
            assertTrue(
                unsignedRelease.errorMessage.orEmpty().contains("CROW_RELEASE_STORE_FILE"),
                "Expected signing credential hint, got: ${unsignedRelease.errorMessage}",
            )

            val releaseKeystore = ApkSigner.ensureDebugKeystore(File(projectDir, "release.jks"))
            val r8Res =
                pipeline.build(
                    projectDir = projectDir,
                    options =
                        AndroidBuildOptions(
                            release = true,
                            minify = true,
                            androidSdkDir = sdkTools.sdkDir,
                            crowCompilerPluginJar = null,
                            writeLockfile = false,
                            env =
                                mapOf(
                                    "CROW_RELEASE_STORE_FILE" to
                                        releaseKeystore.keystoreFile.absolutePath,
                                    "CROW_RELEASE_STORE_PASSWORD" to releaseKeystore.storePassword,
                                    "CROW_RELEASE_KEY_ALIAS" to releaseKeystore.keyAlias,
                                    "CROW_RELEASE_KEY_PASSWORD" to releaseKeystore.keyPassword,
                                ),
                        ),
                )
            assertTrue(r8Res.ok, "R8 release build failed: ${r8Res.errorMessage}")
            val apk = assertNotNull(r8Res.apkFile)
            assertTrue(apk.isFile && apk.length() > 0L)
            val mapping = assertNotNull(r8Res.mappingFile, "R8 must emit mapping.txt")
            assertTrue(mapping.isFile)
            ZipFile(apk).use { zf ->
                val dexEntry =
                    assertNotNull(zf.getEntry("classes.dex"), "R8 APK must contain classes.dex")
                assertNotNull(
                    zf.getEntry("AndroidManifest.xml"),
                    "R8 APK must contain AndroidManifest.xml",
                )
                val dexBytes = zf.getInputStream(dexEntry).readBytes().decodeToString()
                assertFalse(
                    "UnusedDeadCodeHelper" in dexBytes,
                    "R8 must tree-shake UnusedDeadCodeHelper from classes.dex",
                )
                assertFalse(
                    "DEAD_SENTINEL_MARKER_9999" in dexBytes,
                    "R8 must strip unreachable string payloads from classes.dex",
                )
            }
            val debugApk = assertNotNull(debugRes.apkFile)
            assertTrue(
                apk.length() < debugApk.length(),
                "R8 minified APK (${apk.length()} B) should be smaller than debug APK (${debugApk.length()} B)",
            )
        } finally {
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun zeroGradleTestRunnerSupportsHooksInheritanceIgnoreExpectedExceptionAndFiltering() {
        val projectDir = createTempProject("test-runner")
        try {
            File(projectDir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "calc-app",
                      "version": "0.1.0",
                      "package": "com.example.calc",
                      "crow": "0.1.0",
                      "targets": ["android"]
                    }
                    """
                        .trimIndent()
                )
            File(projectDir, "src/main/kotlin/com/example/calc/Calc.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.calc

                    object Calc {
                        fun add(a: Int, b: Int): Int = a + b
                        fun fail(): Nothing = throw IllegalArgumentException("boom")
                    }
                    """
                        .trimIndent()
                )
            }
            File(projectDir, "src/test/kotlin/com/example/calc/CalcTest.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.calc

                    import kotlin.test.AfterTest
                    import kotlin.test.BeforeTest
                    import kotlin.test.Ignore
                    import kotlin.test.Test
                    import kotlin.test.assertEquals

                    abstract class BaseCalcTest {
                        protected var seed = 0
                        protected var cleaned = false

                        @BeforeTest
                        fun baseSetUp() {
                            seed = 10
                        }

                        @AfterTest
                        fun baseTearDown() {
                            cleaned = true
                        }

                        @Test
                        fun inheritedBaseTest() {
                            assertEquals(12, Calc.add(seed, 2))
                        }
                    }

                    class CalcTest : BaseCalcTest() {
                        @Test
                        fun addsNumbers() {
                            assertEquals(15, Calc.add(seed, 5))
                        }

                        @Ignore
                        @Test
                        fun skippedBrokenTest() {
                            error("Must not run because @Ignore is present")
                        }

                        @org.junit.Test(expected = IllegalArgumentException::class)
                        fun expectedExceptionPasses() {
                            Calc.fail()
                        }

                        @Test
                        fun intentionalFailure() {
                            assertEquals(99, Calc.add(1, 2))
                        }
                    }
                    """
                        .trimIndent()
                )
            }

            val runner = TestRunner()

            // Filtered run selects only addsNumbers.
            val filtered =
                runner.run(
                    projectDir = projectDir,
                    options =
                        TestRunner.Options(filter = "addsNumbers", crowCompilerPluginJar = null),
                )
            assertTrue(filtered.ok, "Filtered test run failed: ${filtered.errorMessage}")
            assertEquals(1, filtered.passed)
            assertEquals(0, filtered.failed)
            assertEquals(0, filtered.skipped)
            assertEquals("addsNumbers", filtered.cases.single().methodName)

            // Full run exercises inherited test + addsNumbers + expectedException (3 pass),
            // skippedBrokenTest (1 skipped), intentionalFailure (1 failed).
            val full =
                runner.run(
                    projectDir = projectDir,
                    options = TestRunner.Options(crowCompilerPluginJar = null),
                )
            assertFalse(full.ok)
            assertEquals(3, full.passed, "Expected 3 passed cases: ${full.cases}")
            assertEquals(1, full.skipped, "Expected 1 skipped (@Ignore) case: ${full.cases}")
            assertEquals(1, full.failed, "Expected 1 failed case: ${full.cases}")
            val failedCase = full.cases.first { !it.passed && !it.skipped }
            assertEquals("intentionalFailure", failedCase.methodName)
            assertNotNull(failedCase.failureMessage)
            assertTrue(full.errorMessage.orEmpty().contains("intentionalFailure"))
        } finally {
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun mcpServerAndDaemonHandleAllToolsDiagnosticsErrorCodesAndLiveDevAgent() {
        val projectDir = createTempProject("mcp")
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val serverSocket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val mockPort = serverSocket.localPort
        val mockThread =
            Thread(
                    {
                        try {
                            while (!serverSocket.isClosed) {
                                val sock =
                                    try {
                                        serverSocket.accept()
                                    } catch (_: Throwable) {
                                        break
                                    }
                                sock.use { s ->
                                    val inp =
                                        DataInputStream(BufferedInputStream(s.getInputStream()))
                                    val out =
                                        DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                                    loop@ while (true) {
                                        val cmd =
                                            try {
                                                inp.readInt()
                                            } catch (_: Throwable) {
                                                break@loop
                                            }
                                        when (cmd) {
                                            LiveProtocol.CMD_INSPECT_TREE -> {
                                                val len = inp.readInt()
                                                if (len > 0) inp.readFully(ByteArray(len))
                                                val body =
                                                    """{"root":{"nodeId":"0","kind":"Box"},"nodeCount":1}"""
                                                        .encodeToByteArray()
                                                out.writeInt(LiveProtocol.EVT_INSPECT_TREE)
                                                out.writeInt(body.size)
                                                out.write(body)
                                                out.flush()
                                            }
                                            LiveProtocol.CMD_SEMANTIC_SNAPSHOT -> {
                                                val len = inp.readInt()
                                                if (len > 0) inp.readFully(ByteArray(len))
                                                val body =
                                                    """{"ok":true,"source":"screen","components":[{"ref":"c1","kind":"button","label":"Save","actions":["press"]}],"total":1}"""
                                                        .encodeToByteArray()
                                                out.writeInt(LiveProtocol.EVT_SEMANTIC_SNAPSHOT)
                                                out.writeInt(body.size)
                                                out.write(body)
                                                out.flush()
                                            }
                                            LiveProtocol.CMD_SEMANTIC_QUERY -> {
                                                val len = inp.readInt()
                                                val req =
                                                    if (len > 0) ByteArray(len).also { inp.readFully(it) }.decodeToString()
                                                    else "{}"
                                                val body =
                                                    """{"ok":true,"source":"screen","components":[{"ref":"c1","kind":"slider","label":"Gain","actions":["setNumber"]}],"total":1,"query":$req}"""
                                                        .encodeToByteArray()
                                                out.writeInt(LiveProtocol.EVT_SEMANTIC_QUERY)
                                                out.writeInt(body.size)
                                                out.write(body)
                                                out.flush()
                                            }
                                            LiveProtocol.CMD_SEMANTIC_ACT -> {
                                                val len = inp.readInt()
                                                val req =
                                                    ByteArray(len)
                                                        .also { inp.readFully(it) }
                                                        .decodeToString()
                                                val body =
                                                    if ("denyme" in req) {
                                                        """{"ok":false,"source":"screen","results":[],"changes":[],"error":{"step":0,"message":"Needs a person","notRun":0}}"""
                                                            .encodeToByteArray()
                                                    } else {
                                                        """{"ok":true,"source":"screen","results":[{"step":0,"target":"Save","ref":"c1","ok":true}],"changes":[],"error":null}"""
                                                            .encodeToByteArray()
                                                    }
                                                out.writeInt(LiveProtocol.EVT_SEMANTIC_ACT_RESULT)
                                                out.writeInt(body.size)
                                                out.write(body)
                                                out.flush()
                                            }
                                            LiveProtocol.CMD_ACT -> {
                                                val len = inp.readInt()
                                                val req =
                                                    ByteArray(len)
                                                        .also { inp.readFully(it) }
                                                        .decodeToString()
                                                val body =
                                                    if ("failme" in req) {
                                                        """{"ok":false,"error":"simulated failure"}"""
                                                            .encodeToByteArray()
                                                    } else {
                                                        """{"ok":true,"echo":$req}"""
                                                            .encodeToByteArray()
                                                    }
                                                out.writeInt(LiveProtocol.EVT_ACT_RESULT)
                                                out.writeInt(body.size)
                                                out.write(body)
                                                out.flush()
                                            }
                                            LiveProtocol.CMD_INSPECT_GRAPH -> {
                                                val len = inp.readInt()
                                                if (len > 0) inp.readFully(ByteArray(len))
                                                val body =
                                                    """{"signals":[{"name":"count","value":"42"}]}"""
                                                        .encodeToByteArray()
                                                out.writeInt(LiveProtocol.EVT_INSPECT_GRAPH)
                                                out.writeInt(body.size)
                                                out.write(body)
                                                out.flush()
                                            }
                                            LiveProtocol.CMD_TRACE_CAPTURE -> {
                                                inp.readInt()
                                                val body =
                                                    """{"format":"crow-trace","events":[]}"""
                                                        .encodeToByteArray()
                                                out.writeInt(LiveProtocol.EVT_TRACE_DATA)
                                                out.writeInt(body.size)
                                                out.write(body)
                                                out.flush()
                                            }
                                            LiveProtocol.CMD_SNAPSHOT_PNG -> {
                                                val len = inp.readInt()
                                                if (len > 0) inp.readFully(ByteArray(len))
                                                out.writeInt(LiveProtocol.EVT_SNAPSHOT_OK)
                                                out.writeInt(fakePng.size)
                                                out.write(fakePng)
                                                out.flush()
                                            }
                                            LiveProtocol.CMD_QUIT -> break@loop
                                            else -> break@loop
                                        }
                                    }
                                }
                            }
                        } catch (_: Throwable) {
                            // Socket closed during teardown.
                        }
                    },
                    "mock-dev-agent",
                )
                .apply {
                    isDaemon = true
                    start()
                }

        val daemonHome = createTempProject("daemon-home")
        try {
            File(projectDir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "mcp-demo",
                      "version": "0.1.0",
                      "package": "com.example.mcp",
                      "crow": "0.1.0",
                      "targets": ["android"]
                    }
                    """
                        .trimIndent()
                )
            File(projectDir, "src/main/kotlin/com/example/mcp/Hello.kt").apply {
                parentFile.mkdirs()
                writeText("package com.example.mcp\nfun greet(): String = \"hi\"\n")
            }
            File(projectDir, "src/test/kotlin/com/example/mcp/HelloTest.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.mcp
                    import kotlin.test.Test
                    import kotlin.test.assertEquals
                    class HelloTest {
                        @Test fun greets() { assertEquals("hi", greet()) }
                    }
                    """
                        .trimIndent()
                )
            }

            CrowMcpServer(
                    defaultProjectDir = projectDir,
                    defaultHost = "127.0.0.1",
                    defaultPort = mockPort,
                )
                .use { mcp ->
                    // Protocol edge cases: any notification without "id" returns null;
                    // parse/method/params error codes match JSON-RPC 2.0.
                    assertNull(
                        mcp.handleMessage(
                            """{"jsonrpc":"2.0","method":"$/cancelRequest","params":{"id":99}}"""
                        )
                    )
                    val parseErr = assertNotNull(mcp.handleMessage("{not valid json"))
                    assertEquals(
                        -32700L,
                        ((JsoncParser.parseObject(parseErr).entries["error"]
                                as ConfigNode.ObjectNode)
                            .entries["code"] as ConfigNode.IntNode)
                            .value,
                    )
                    val unknownMethod =
                        assertNotNull(
                            mcp.handleMessage(
                                """{"jsonrpc":"2.0","id":10,"method":"unknown/foo","params":{}}"""
                            )
                        )
                    assertEquals(
                        -32601L,
                        ((JsoncParser.parseObject(unknownMethod).entries["error"]
                                as ConfigNode.ObjectNode)
                            .entries["code"] as ConfigNode.IntNode)
                            .value,
                    )
                    val unknownTool =
                        assertNotNull(
                            mcp.handleMessage(
                                """{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"does_not_exist","arguments":{}}}"""
                            )
                        )
                    assertEquals(
                        -32602L,
                        ((JsoncParser.parseObject(unknownTool).entries["error"]
                                as ConfigNode.ObjectNode)
                            .entries["code"] as ConfigNode.IntNode)
                            .value,
                    )

                    // Unreachable CrowDevAgent returns an MCP tool result with isError:true (not a
                    // -32603 protocol crash).
                    val unreachable =
                        assertNotNull(
                            mcp.handleMessage(
                                """{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"crow_snapshot","arguments":{"port":1}}}"""
                            )
                        )
                    val unreachableResult =
                        JsoncParser.parseObject(unreachable).entries["result"]
                            as ConfigNode.ObjectNode
                    assertEquals(
                        true,
                        (unreachableResult.entries["isError"] as ConfigNode.BoolNode).value,
                    )

                    val sessionIn =
                        listOf(
                                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"9999-01-01"}}""",
                                """{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}""",
                                """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""",
                                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"crow_diagnostics","arguments":{}}}""",
                                """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"crow_test","arguments":{}}}""",
                                """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"crow_snapshot","arguments":{}}}""",
                                """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"crow_act","arguments":{"action":"tap","nodeId":"0"}}}""",
                                """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"crow_act","arguments":{"action":"failme"}}}""",
                                """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"crow_inspect_signals","arguments":{}}}""",
                                """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"crow_trace","arguments":{"durationMs":0}}}""",
                                """{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"crow_screenshot","arguments":{"out":"shot.png"}}}""",
                                """{"jsonrpc":"2.0","id":13,"method":"tools/call","params":{"name":"crow_snapshot","arguments":{"mode":"raw"}}}""",
                                """{"jsonrpc":"2.0","id":14,"method":"tools/call","params":{"name":"crow_snapshot","arguments":{"kind":"slider"}}}""",
                                """{"jsonrpc":"2.0","id":15,"method":"tools/call","params":{"name":"crow_act","arguments":{"steps":[{"action":"press","target":"Save"}]}}}""",
                                """{"jsonrpc":"2.0","id":16,"method":"tools/call","params":{"name":"crow_act","arguments":{"steps":[{"action":"press","target":"denyme"}]}}}""",
                            )
                            .joinToString("\n") + "\n"

                    val outWriter = StringWriter()
                    mcp.serve(StringReader(sessionIn), outWriter)

                    val lines = outWriter.toString().trim().lines()
                    assertEquals(14, lines.size, "Expected 14 MCP responses, got:\n$outWriter")

                    // Unsupported protocolVersion falls back to CrowMcpServer.PROTOCOL_VERSION.
                    val initObj = JsoncParser.parse(lines[0], "<r1>") as ConfigNode.ObjectNode
                    val initResult = initObj.entries["result"] as ConfigNode.ObjectNode
                    assertEquals(
                        CrowMcpServer.PROTOCOL_VERSION,
                        (initResult.entries["protocolVersion"] as ConfigNode.StringNode).value,
                    )

                    val listObj = JsoncParser.parse(lines[1], "<r2>") as ConfigNode.ObjectNode
                    val tools =
                        ((listObj.entries["result"] as ConfigNode.ObjectNode).entries["tools"]
                                as ConfigNode.ArrayNode)
                            .elements
                    val toolNames =
                        tools
                            .map {
                                ((it as ConfigNode.ObjectNode).entries["name"]
                                        as ConfigNode.StringNode)
                                    .value
                            }
                            .toSet()
                    assertEquals(
                        setOf(
                            "crow_build",
                            "crow_test",
                            "crow_preview",
                            "crow_diagnostics",
                            "crow_hot_reload",
                            "crow_snapshot",
                            "crow_act",
                            "crow_inspect_signals",
                            "crow_trace",
                            "crow_screenshot",
                            "crow_session",
                            "crow_logs",
                        ),
                        toolNames,
                    )

                    // crow_diagnostics and crow_test succeed cleanly.
                    assertTrue("\"isError\":false" in lines[2], lines[2])
                    assertTrue("\"isError\":false" in lines[3], lines[3])
                    // Default crow_snapshot uses semantic mode!
                    assertTrue("\"isError\":false" in lines[4] && "components" in lines[4], lines[4])
                    assertTrue("\"isError\":false" in lines[5] && "tap" in lines[5], lines[5])
                    assertTrue(
                        "\"isError\":true" in lines[6] && "simulated failure" in lines[6],
                        lines[6],
                    )
                    assertTrue("count" in lines[7], lines[7])
                    assertTrue("crow-trace" in lines[8], lines[8])

                    val expectedB64 = Base64.getEncoder().encodeToString(fakePng)
                    assertTrue(expectedB64 in lines[9], lines[9])
                    assertTrue(File(projectDir, "shot.png").readBytes().contentEquals(fakePng))

                    // Explicit raw mode, semantic query, and semantic act (ok + error)
                    assertTrue("\"isError\":false" in lines[10] && "nodeCount" in lines[10], lines[10])
                    assertTrue("\"isError\":false" in lines[11] && "Gain" in lines[11], lines[11])
                    assertTrue("\"isError\":false" in lines[12] && "Save" in lines[12], lines[12])
                    assertTrue("\"isError\":true" in lines[13] && "Needs a person" in lines[13], lines[13])
                }

            // Verify CrowDaemonServer RPCs: build/diagnostics, build/test, live/act.
            CrowDaemonServer(CrowDaemonConfig(crowHome = daemonHome, forceTcp = true)).use { daemon
                ->
                val info = daemon.startAsync()
                CrowDaemonClient.connect(info).use { client ->
                    val diagRpc =
                        client.callRpc(
                            "build/diagnostics",
                            mapOf("projectDir" to ConfigNode.StringNode(projectDir.absolutePath)),
                        ) as ConfigNode.ObjectNode
                    assertEquals(true, (diagRpc.entries["ok"] as? ConfigNode.BoolNode)?.value)

                    val testRpc =
                        client.callRpc(
                            "build/test",
                            mapOf("projectDir" to ConfigNode.StringNode(projectDir.absolutePath)),
                        ) as ConfigNode.ObjectNode
                    assertEquals(true, (testRpc.entries["ok"] as? ConfigNode.BoolNode)?.value)
                    assertEquals(1L, (testRpc.entries["passed"] as? ConfigNode.IntNode)?.value)

                    val actRpc =
                        client.callRpc(
                            "live/act",
                            mapOf(
                                "action" to ConfigNode.StringNode("tap"),
                                "host" to ConfigNode.StringNode("127.0.0.1"),
                                "port" to ConfigNode.IntNode(mockPort.toLong()),
                            ),
                        ) as ConfigNode.ObjectNode
                    assertEquals(true, (actRpc.entries["ok"] as? ConfigNode.BoolNode)?.value)
                }
            }
        } finally {
            serverSocket.close()
            mockThread.interrupt()
            daemonHome.deleteRecursively()
            projectDir.deleteRecursively()
        }
    }
}
