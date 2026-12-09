package crow.build.daemon

import crow.build.android.AndroidSdkLocator
import crow.build.manifest.CrowManifestSchema
import crow.build.mcp.CrowMcpServer
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestLoader
import crow.live.LiveProtocol
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Round 2 developer-surface decision tests (DS-10, DS-11, DS-30, DS-31). */
class DevSurfaceRound2Test {

    private fun shortTempDir(tag: String): File {
        val dir = File("/tmp/crh-r2-$tag-${System.nanoTime() % 1_000_000L}")
        dir.deleteRecursively()
        dir.mkdirs()
        return dir
    }

    @Test
    fun ds10McpScreenshotConfinesOutInsideProjectAndDefaultsToBuildDir() {
        val base = shortTempDir("ds10")
        val projDir = File(base, "proj").apply { mkdirs() }
        val outsideDir = File(base, "outside").apply { mkdirs() }
        val fakePng =
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02)

        val mockSock = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val mockPort = mockSock.localPort
        val mockThread =
            Thread(
                    {
                        while (!mockSock.isClosed) {
                            val sock = runCatching { mockSock.accept() }.getOrNull() ?: break
                            sock.use { s ->
                                val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
                                val out =
                                    DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                                while (true) {
                                    val cmd = runCatching { inp.readInt() }.getOrNull() ?: break
                                    when (cmd) {
                                        LiveProtocol.CMD_SNAPSHOT_PNG -> {
                                            val len = inp.readInt()
                                            if (len > 0) inp.readFully(ByteArray(len))
                                            out.writeInt(LiveProtocol.EVT_SNAPSHOT_OK)
                                            out.writeInt(fakePng.size)
                                            out.write(fakePng)
                                            out.flush()
                                        }
                                        else -> break
                                    }
                                }
                            }
                        }
                    },
                    "ds10-mock-agent",
                )
                .apply {
                    isDaemon = true
                    start()
                }

        val daemonHome = File(base, "dh").apply { mkdirs() }
        try {
            val mcp =
                CrowMcpServer(
                    defaultProjectDir = projDir,
                    defaultHost = "127.0.0.1",
                    defaultPort = mockPort,
                )

            // 1. Relative traversal `../outside/escape.png` must fail with tool error and not
            // write.
            val escapeTarget = File(outsideDir, "escape.png")
            val r1 =
                mcp.handleMessage(
                    """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"crow_screenshot","arguments":{"out":"../outside/escape.png"}}}"""
                )!!
            assertTrue(
                "\"isError\":true" in r1,
                "Relative traversal must return MCP tool error: $r1",
            )
            assertFalse(escapeTarget.exists(), "Traversal path must not be created")

            // 2. Absolute path outside projectDir must fail with tool error and not write.
            val absTarget = File(outsideDir, "abs.png")
            val absJson = absTarget.absolutePath.replace("\\", "\\\\")
            val r2 =
                mcp.handleMessage(
                    """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"crow_screenshot","arguments":{"out":"$absJson"}}}"""
                )!!
            assertTrue(
                "\"isError\":true" in r2,
                "Absolute outside path must return MCP tool error: $r2",
            )
            assertFalse(absTarget.exists(), "Absolute outside path must not be created")

            // 2b. Attacker-supplied `projectDir` pointing outside must NOT bypass confinement.
            val bypassTarget = File(outsideDir, "bypass.png")
            val outsideDirJson = outsideDir.absolutePath.replace("\\", "\\\\")
            val bypassJson = bypassTarget.absolutePath.replace("\\", "\\\\")
            val r2b =
                mcp.handleMessage(
                    """{"jsonrpc":"2.0","id":21,"method":"tools/call","params":{"name":"crow_screenshot","arguments":{"projectDir":"$outsideDirJson","out":"$bypassJson"}}}"""
                )!!
            // Refused even earlier now: every tool confines projectDir to the project crow mcp
            // serves (#13).
            assertTrue(
                "projectDir is outside the project" in r2b,
                "Caller-supplied projectDir must not bypass screenshot confinement: $r2b",
            )
            assertFalse(
                bypassTarget.exists(),
                "Bypass target outside projectDir must not be created",
            )

            if (!DaemonDiscovery.isWindows) {
                // 3. Symlink directory inside project pointing outside must be rejected.
                Files.createSymbolicLink(File(projDir, "link").toPath(), outsideDir.toPath())
                val symTarget = File(outsideDir, "nested/via-sym.png")
                val r3 =
                    mcp.handleMessage(
                        """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"crow_screenshot","arguments":{"out":"link/nested/via-sym.png"}}}"""
                    )!!
                assertTrue(
                    "\"isError\":true" in r3,
                    "Symlink directory escape must return MCP tool error: $r3",
                )
                assertFalse(symTarget.exists(), "Symlink directory escape must not write outside")

                // 4. Dangling symlink file inside project pointing outside must be rejected.
                val danglingTarget = File(outsideDir, "dangling-pwn.png")
                Files.createSymbolicLink(
                    File(projDir, "dangling.png").toPath(),
                    danglingTarget.toPath(),
                )
                val r4 =
                    mcp.handleMessage(
                        """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"crow_screenshot","arguments":{"out":"dangling.png"}}}"""
                    )!!
                assertTrue(
                    "\"isError\":true" in r4,
                    "Dangling symlink escape must return MCP tool error: $r4",
                )
                assertFalse(
                    danglingTarget.exists(),
                    "Dangling symlink target outside project must not be created",
                )
            }

            // 5. Omitting `out` writes to a default location inside the project's build dir.
            val r5 =
                mcp.handleMessage(
                    """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"crow_screenshot","arguments":{}}}"""
                )!!
            assertTrue("\"isError\":false" in r5, "Omitted out must succeed: $r5")
            val r5Obj = JsoncParser.parseObject(r5, "r5")
            val content5 =
                ((r5Obj.entries["result"] as ConfigNode.ObjectNode).entries["content"]
                        as ConfigNode.ArrayNode)
                    .elements
            val textBlock5 =
                content5
                    .map { it as ConfigNode.ObjectNode }
                    .firstOrNull { (it.entries["type"] as? ConfigNode.StringNode)?.value == "text" }
            assertTrue(
                textBlock5 != null,
                "Omitted out must save to default build dir and report path: $r5",
            )
            val textMsg5 = (textBlock5.entries["text"] as ConfigNode.StringNode).value
            val savedDefault = File(textMsg5.substringAfter(" to ").trim())
            assertTrue(savedDefault.isFile, "Default screenshot file must exist: $savedDefault")
            assertTrue(savedDefault.readBytes().contentEquals(fakePng))
            val buildDirCanon = File(projDir, ".crow/build").canonicalFile.toPath()
            assertTrue(
                savedDefault.canonicalFile.toPath().startsWith(buildDirCanon),
                "Default screenshot path must be inside project build dir ($buildDirCanon), got: ${savedDefault.canonicalPath}",
            )

            // 6. Valid path inside projectDir succeeds.
            val insideOut = File(projDir, "shots/ok.png")
            val r6 =
                mcp.handleMessage(
                    """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"crow_screenshot","arguments":{"out":"shots/ok.png"}}}"""
                )!!
            assertTrue("\"isError\":false" in r6, "In-project out must succeed: $r6")
            assertTrue(insideOut.isFile && insideOut.readBytes().contentEquals(fakePng))

            // 7. Human CLI RPC `live/inspect` screenshot still writes anywhere (outside
            // projectDir).
            val cliOut = File(outsideDir, "cli-shot.png")
            CrowDaemonServer(CrowDaemonConfig(crowHome = daemonHome, forceTcp = true)).use { srv ->
                val info = srv.startAsync()
                CrowDaemonClient.connect(info).use { client ->
                    val cliRes =
                        client.callRpc(
                            "live/inspect",
                            mapOf(
                                "target" to ConfigNode.StringNode("screenshot"),
                                "host" to ConfigNode.StringNode("127.0.0.1"),
                                "port" to ConfigNode.IntNode(mockPort.toLong()),
                                "cwd" to ConfigNode.StringNode(projDir.absolutePath),
                                "out" to ConfigNode.StringNode(cliOut.absolutePath),
                            ),
                        ) as ConfigNode.ObjectNode
                    assertEquals(true, (cliRes.entries["ok"] as ConfigNode.BoolNode).value)
                    assertTrue(cliOut.isFile && cliOut.readBytes().contentEquals(fakePng))
                }
            }
        } finally {
            runCatching { mockSock.close() }
            mockThread.join(2_000)
            base.deleteRecursively()
        }
    }

    @Test
    fun ds11DevAgentToolsAndLiveRpcsAcceptOnlyLoopbackHosts() {
        val base = shortTempDir("ds11")
        val projDir = File(base, "proj").apply { mkdirs() }
        val daemonHome = File(base, "dh").apply { mkdirs() }
        val mockSock = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val mockPort = mockSock.localPort
        val mockThread =
            Thread(
                    {
                        while (!mockSock.isClosed) {
                            val sock = runCatching { mockSock.accept() }.getOrNull() ?: break
                            sock.use { s ->
                                val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
                                val out =
                                    DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                                val cmd = runCatching { inp.readInt() }.getOrNull() ?: return@use
                                when (cmd) {
                                    LiveProtocol.CMD_INSPECT_TREE -> {
                                        val len = inp.readInt()
                                        if (len > 0) inp.readFully(ByteArray(len))
                                        val body =
                                            """{"root":{"nodeId":"0"},"nodeCount":1}"""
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
                                            """{"ok":true,"source":"screen","components":[],"total":0}"""
                                                .encodeToByteArray()
                                        out.writeInt(LiveProtocol.EVT_SEMANTIC_SNAPSHOT)
                                        out.writeInt(body.size)
                                        out.write(body)
                                        out.flush()
                                    }
                                }
                            }
                        }
                    },
                    "ds11-mock-agent",
                )
                .apply {
                    isDaemon = true
                    start()
                }

        try {
            val mcp =
                CrowMcpServer(
                    defaultProjectDir = projDir,
                    defaultHost = "127.0.0.1",
                    defaultPort = mockPort,
                )
            val badHosts = listOf("192.0.2.1", "10.0.0.1", "example.com", "0.0.0.0")
            val mcpDevTools =
                listOf(
                    "crow_snapshot" to """{"host":"HOST"}""",
                    "crow_act" to """{"action":"back","host":"HOST"}""",
                    "crow_inspect_signals" to """{"host":"HOST"}""",
                    "crow_trace" to """{"host":"HOST"}""",
                    "crow_screenshot" to """{"host":"HOST"}""",
                    "crow_hot_reload" to """{"host":"HOST"}""",
                )

            // Every MCP dev-agent tool must reject every non-loopback host fast with a clear error.
            var id = 1
            for ((tool, tmpl) in mcpDevTools) {
                for (badHost in badHosts) {
                    val t0 = System.nanoTime()
                    val argsJson = tmpl.replace("HOST", badHost)
                    val resp =
                        mcp.handleMessage(
                            """{"jsonrpc":"2.0","id":${id++},"method":"tools/call","params":{"name":"$tool","arguments":$argsJson}}"""
                        )!!
                    val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                    assertTrue(
                        elapsedMs < 1_000L,
                        "MCP $tool took ${elapsedMs}ms for $badHost (must reject before network)",
                    )
                    assertTrue(
                        "loopback" in resp.lowercase() &&
                            ("-32602" in resp || "\"isError\":true" in resp),
                        "MCP $tool must reject non-loopback host '$badHost' with clear loopback error; got: $resp",
                    )
                }
            }

            // Loopback hosts 127.0.0.1 and localhost succeed on MCP.
            for (okHost in listOf("127.0.0.1", "localhost")) {
                val resp =
                    mcp.handleMessage(
                        """{"jsonrpc":"2.0","id":${id++},"method":"tools/call","params":{"name":"crow_snapshot","arguments":{"host":"$okHost"}}}"""
                    )!!
                assertTrue(
                    "\"isError\":false" in resp,
                    "Loopback host '$okHost' must be accepted: $resp",
                )
            }
            // ::1 must pass host validation (not rejected with loopback error; may fail connection
            // refused if IPv4-only mock).
            val v6Resp =
                mcp.handleMessage(
                    """{"jsonrpc":"2.0","id":${id++},"method":"tools/call","params":{"name":"crow_snapshot","arguments":{"host":"::1"}}}"""
                )!!
            assertFalse(
                "loopback" in v6Resp.lowercase(),
                "IPv6 loopback '::1' must pass host validation; got: $v6Resp",
            )

            // Every daemon live/* RPC must reject non-loopback hosts with -32602.
            CrowDaemonServer(CrowDaemonConfig(crowHome = daemonHome, forceTcp = true)).use { srv ->
                val info = srv.startAsync()
                CrowDaemonClient.connect(info).use { client ->
                    val liveRpcs =
                        listOf(
                            "live/dev" to
                                mapOf("projectDir" to ConfigNode.StringNode(projDir.absolutePath)),
                            "live/reload" to
                                mapOf("projectDir" to ConfigNode.StringNode(projDir.absolutePath)),
                            "live/inspect" to mapOf("target" to ConfigNode.StringNode("tree")),
                            "live/act" to mapOf("action" to ConfigNode.StringNode("back")),
                        )
                    for ((method, baseParams) in liveRpcs) {
                        for (badHost in badHosts) {
                            val t0 = System.nanoTime()
                            val ex =
                                assertFailsWith<DaemonRpcException>(
                                    "Daemon $method must reject non-loopback host '$badHost'"
                                ) {
                                    client.callRpc(
                                        method,
                                        baseParams + ("host" to ConfigNode.StringNode(badHost)),
                                    )
                                }
                            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                            assertTrue(
                                elapsedMs < 1_000L,
                                "Daemon $method took ${elapsedMs}ms on $badHost",
                            )
                            assertEquals(
                                -32602,
                                ex.code,
                                "Daemon $method expected -32602 for $badHost, got: $ex",
                            )
                            assertTrue(
                                "loopback" in ex.message.orEmpty().lowercase(),
                                "Daemon $method error must mention loopback, got: ${ex.message}",
                            )
                        }
                    }

                    // Loopback host succeeds on daemon live/inspect.
                    val okRes =
                        client.callRpc(
                            "live/inspect",
                            mapOf(
                                "target" to ConfigNode.StringNode("tree"),
                                "host" to ConfigNode.StringNode("localhost"),
                                "port" to ConfigNode.IntNode(mockPort.toLong()),
                            ),
                        ) as ConfigNode.ObjectNode
                    assertEquals(true, (okRes.entries["ok"] as ConfigNode.BoolNode).value)
                }
            }
        } finally {
            runCatching { mockSock.close() }
            mockThread.join(2_000)
            base.deleteRecursively()
        }
    }

    @Test
    fun ds30RealDaemonMainWiresProjectScaffolderForBuildNew() {
        val base = shortTempDir("ds30")
        val crowHome = File(base, "ch").apply { mkdirs() }
        val workDir = File(base, "work").apply { mkdirs() }
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val cp = System.getProperty("java.class.path")
        val proc =
            ProcessBuilder(
                    javaBin,
                    "-cp",
                    cp,
                    "crow.daemon.CrowDaemonMain",
                    "--crow-home",
                    crowHome.absolutePath,
                    "--tcp",
                )
                .redirectErrorStream(true)
                .start()

        try {
            // Wait for daemon.json to appear from the real CrowDaemonMain process.
            val deadline = System.currentTimeMillis() + 15_000L
            var info: DaemonInfo? = null
            while (System.currentTimeMillis() < deadline && proc.isAlive) {
                info = DaemonDiscovery.readInfoOrNull(crowHome)
                if (info != null) break
                Thread.sleep(50)
            }
            val daemonInfo = assertNotNull(info, "Real CrowDaemonMain did not publish daemon.json")

            CrowDaemonClient.connect(daemonInfo).use { client ->
                // 1. Default crow.jsonc project with lens + routes + inject.
                val res1 =
                    client.callRpc(
                        "build/new",
                        mapOf(
                            "name" to ConfigNode.StringNode("coffee-journal"),
                            "designSystem" to ConfigNode.StringNode("lens"),
                            "routes" to ConfigNode.BoolNode(true),
                            "inject" to ConfigNode.BoolNode(true),
                            "cwd" to ConfigNode.StringNode(workDir.absolutePath),
                        ),
                    ) as ConfigNode.ObjectNode
                assertEquals(
                    true,
                    (res1.entries["ok"] as? ConfigNode.BoolNode)?.value,
                    "build/new failed: $res1",
                )
                val projDir = File(workDir, "coffee-journal")
                assertTrue(File(projDir, "crow.jsonc").isFile, "crow.jsonc must be generated")
                assertTrue(File(projDir, "src/main/kotlin/com/example/coffeejournal/App.kt").isFile)
                assertTrue(
                    File(projDir, "src/main/kotlin/com/example/coffeejournal/routes/index.kt")
                        .isFile
                )
                val loaded = ManifestLoader.load(projDir).manifest
                CrowManifestSchema.validateOrThrow(loaded)
                assertEquals("coffee-journal", loaded.name)
                assertEquals("com.example.coffeejournal", loaded.packageName)
                assertTrue(loaded.routes.enabled)
                assertTrue("build.crow:crow-lens" in loaded.dependencies)
                assertTrue("build.crow:crow-router" in loaded.dependencies)
                assertTrue("build.crow:crow-inject" in loaded.dependencies)

                // 2. TOML manifest + explicit --dir and --package.
                val customParent = File(workDir, "sub")
                val res2 =
                    client.callRpc(
                        "build/new",
                        mapOf(
                            "name" to ConfigNode.StringNode("toml-demo"),
                            "toml" to ConfigNode.BoolNode(true),
                            "dir" to ConfigNode.StringNode("sub"),
                            "package" to ConfigNode.StringNode("org.acme.tomldemo"),
                            "cwd" to ConfigNode.StringNode(workDir.absolutePath),
                        ),
                    ) as ConfigNode.ObjectNode
                assertEquals(
                    true,
                    (res2.entries["ok"] as? ConfigNode.BoolNode)?.value,
                    "build/new --toml failed: $res2",
                )
                val tomlProj = File(customParent, "toml-demo")
                assertTrue(File(tomlProj, "crow.toml").isFile, "crow.toml must be generated")
                val loadedToml = ManifestLoader.load(tomlProj).manifest
                CrowManifestSchema.validateOrThrow(loadedToml)
                assertEquals("org.acme.tomldemo", loadedToml.packageName)

                // 3. Invalid project name rejected with -32602.
                val bad =
                    assertFailsWith<DaemonRpcException> {
                        client.callRpc(
                            "build/new",
                            mapOf(
                                "name" to ConfigNode.StringNode("../escape"),
                                "cwd" to ConfigNode.StringNode(workDir.absolutePath),
                            ),
                        )
                    }
                assertEquals(-32602, bad.code)

                // Clean shutdown of our isolated daemon.
                runCatching { client.callRpc("daemon/shutdown") }
            }
            proc.waitFor(5, TimeUnit.SECONDS)
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
            base.deleteRecursively()
        }
    }

    @Test
    fun ds31BuildAddTestWritesTestDependenciesInJsoncAndToml() {
        val base = shortTempDir("ds31-add")
        val daemonHome = File(base, "dh").apply { mkdirs() }
        val jsoncProj = File(base, "jsonc-proj").apply { mkdirs() }
        val tomlProj = File(base, "toml-proj").apply { mkdirs() }
        // crow add resolves what it adds, so the test serves its artifacts from disk.
        val repo = File(base, "repo")
        fun publish(group: String, artifact: String, version: String) {
            val dir = File(repo, "${group.replace('.', '/')}/$artifact/$version").apply { mkdirs() }
            File(dir, "$artifact-$version.pom")
                .writeText(
                    "<project><modelVersion>4.0.0</modelVersion><groupId>$group</groupId>" +
                        "<artifactId>$artifact</artifactId><version>$version</version></project>"
                )
            java.util.zip.ZipOutputStream(File(dir, "$artifact-$version.jar").outputStream()).use {
                it.putNextEntry(java.util.zip.ZipEntry("META-INF/MANIFEST.MF"))
                it.write("Manifest-Version: 1.0\n".toByteArray())
                it.closeEntry()
            }
        }
        publish("org.example", "fake-ui-test", "1.0.0")
        publish("org.example", "fake-assert", "1.2.3")
        publish("org.example", "fake-mock", "2.0.0")
        val repoUrl = repo.toURI().toString()
        try {
            File(jsoncProj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "add-jsonc",
                      "package": "com.example.addjsonc",
                      "repositories": ["$repoUrl"],
                      "dependencies": {
                        "org.example:fake-ui-test": "1.0.0",
                      },
                    }
                    """
                        .trimIndent()
                )
            File(tomlProj, "crow.toml")
                .writeText(
                    """
                    name = "add-toml"
                    package = "com.example.addtoml"
                    repositories = ["$repoUrl"]

                    [dependencies]
                    "org.example:fake-ui-test" = "1.0.0"
                    """
                        .trimIndent() + "\n"
                )

            CrowDaemonServer(CrowDaemonConfig(crowHome = daemonHome, forceTcp = true)).use { srv ->
                val info = srv.startAsync()
                CrowDaemonClient.connect(info).use { client ->
                    fun add(dir: File, coord: String, version: String) =
                        client.callRpc(
                            "build/add",
                            mapOf(
                                "projectDir" to ConfigNode.StringNode(dir.absolutePath),
                                "coordinate" to ConfigNode.StringNode(coord),
                                "version" to ConfigNode.StringNode(version),
                                "test" to ConfigNode.BoolNode(true),
                            ),
                        ) as ConfigNode.ObjectNode

                    // Add --test dependency to crow.jsonc (creating testDependencies block).
                    val r1 = add(jsoncProj, "org.example:fake-assert", "1.2.3")
                    assertEquals(true, (r1.entries["ok"] as ConfigNode.BoolNode).value)
                    val m1 = ManifestLoader.load(jsoncProj).manifest
                    assertEquals(
                        DependencySpec.Version("1.2.3"),
                        m1.testDependencies["org.example:fake-assert"],
                        "crow add --test must add to testDependencies in crow.jsonc",
                    )
                    assertNull(
                        m1.dependencies["org.example:fake-assert"],
                        "crow add --test must NOT add to main dependencies in crow.jsonc",
                    )

                    // A second --test dependency goes into the existing testDependencies block.
                    add(jsoncProj, "org.example:fake-mock", "2.0.0")
                    val m1b = ManifestLoader.load(jsoncProj).manifest
                    assertEquals(
                        setOf("org.example:fake-assert", "org.example:fake-mock"),
                        m1b.testDependencies.keys,
                    )
                    assertNull(m1b.dependencies["org.example:fake-mock"])

                    // Add --test dependency to crow.toml (creating [testDependencies]).
                    val r2 = add(tomlProj, "org.example:fake-assert", "1.2.3")
                    assertEquals(true, (r2.entries["ok"] as ConfigNode.BoolNode).value)
                    val m2 = ManifestLoader.load(tomlProj).manifest
                    assertEquals(
                        DependencySpec.Version("1.2.3"),
                        m2.testDependencies["org.example:fake-assert"],
                        "crow add --test must add to [testDependencies] in crow.toml",
                    )
                    assertNull(
                        m2.dependencies["org.example:fake-assert"],
                        "crow add --test must NOT add to [dependencies] in crow.toml",
                    )
                }
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun ds31BuildAndroidCopiesApkToOutPath() {
        val sdkTools = runCatching { AndroidSdkLocator.locate() }.getOrNull() ?: return
        val compileSdk =
            listOf(36, 35, 34).firstOrNull {
                runCatching { sdkTools.androidJar(it).isFile }.getOrDefault(false)
            } ?: return

        val base = shortTempDir("ds31-out")
        val daemonHome = File(base, "dh").apply { mkdirs() }
        val projDir = File(base, "proj").apply { mkdirs() }
        val callerCwd = File(base, "caller").apply { mkdirs() }
        try {
            File(projDir, "crow.jsonc")
                .writeText(
                    """
                {
                  "name": "out-demo",
                  "version": "1.0.0",
                  "package": "com.example.outdemo",
                  "crow": "0.1.0",
                  "targets": ["android"],
                  "android": {
                    "applicationId": "com.example.outdemo",
                    "minSdk": 26,
                    "compileSdk": $compileSdk,
                    "targetSdk": $compileSdk,
                    "hotReload": false
                  }
                }
                """
                        .trimIndent()
                )
            File(projDir, "src/main/AndroidManifest.xml").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.outdemo">
                        <application android:label="OutDemo">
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
            File(projDir, "src/main/kotlin/com/example/outdemo/MainActivity.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.outdemo
                    import android.app.Activity
                    import android.os.Bundle
                    class MainActivity : Activity() {
                        override fun onCreate(savedInstanceState: Bundle?) {
                            super.onCreate(savedInstanceState)
                        }
                    }
                    """
                        .trimIndent()
                )
            }

            CrowDaemonServer(CrowDaemonConfig(crowHome = daemonHome, forceTcp = true)).use { srv ->
                val info = srv.startAsync()
                CrowDaemonClient.connect(info).use { client ->
                    val res =
                        client.callRpc(
                            "build/android",
                            mapOf(
                                "projectDir" to ConfigNode.StringNode(projDir.absolutePath),
                                "cwd" to ConfigNode.StringNode(callerCwd.absolutePath),
                                "out" to ConfigNode.StringNode("dist/custom-out.apk"),
                                "androidSdkDir" to
                                    ConfigNode.StringNode(sdkTools.sdkDir.absolutePath),
                            ),
                        ) as ConfigNode.ObjectNode
                    assertEquals(
                        true,
                        (res.entries["ok"] as ConfigNode.BoolNode).value,
                        "build/android failed: $res",
                    )
                    val copiedApk = File(callerCwd, "dist/custom-out.apk")
                    assertTrue(
                        copiedApk.isFile && copiedApk.length() > 0L,
                        "APK must be copied to --out path: $copiedApk",
                    )
                    assertEquals(
                        copiedApk.canonicalPath,
                        File((res.entries["apkPath"] as ConfigNode.StringNode).value).canonicalPath,
                        "Returned apkPath must report the --out destination",
                    )
                    ZipFile(copiedApk).use { zf ->
                        assertNotNull(
                            zf.getEntry("classes.dex"),
                            "Copied APK must contain classes.dex",
                        )
                        assertNotNull(
                            zf.getEntry("AndroidManifest.xml"),
                            "Copied APK must contain AndroidManifest.xml",
                        )
                    }
                }
            }
        } finally {
            base.deleteRecursively()
        }
    }
}
