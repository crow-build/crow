package crow.build.daemon

import crow.build.android.InProcessD8
import crow.build.headless.RobolectricToolchain
import crow.build.templates.ProjectScaffolder
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import java.io.File
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SmallMachineAndAgentSetupTest {
    @Test
    fun memoryProfileDetectsCgroupV2V1MemTotalAndPinsFlags() {
        val dir = Files.createTempDirectory("crow-mem-profile-").toFile()
        try {
            val cg2 = File(dir, "memory.max")
            val cg1 = File(dir, "memory.limit_in_bytes")
            val meminfo = File(dir, "meminfo")

            cg2.writeText("max\n")
            cg1.writeText("${2L * 1024 * 1024 * 1024}\n")
            meminfo.writeText("MemTotal:       16384000 kB\nSwapTotal: 0 kB\n")

            val bytes2g = MemoryProfile.detectHostMemoryBytes(cg2, cg1, meminfo)
            assertEquals(2L * 1024 * 1024 * 1024, bytes2g)
            val p2g = MemoryProfile.resolve(detectedBytes = bytes2g)
            assertEquals(MemoryProfileKind.SMALL, p2g.kind)
            assertEquals(SmallTier.TWO_GIB, p2g.smallTier)

            cg2.writeText("${1024L * 1024 * 1024}\n")
            val bytes1g = MemoryProfile.detectHostMemoryBytes(cg2, cg1, meminfo)
            assertEquals(1024L * 1024 * 1024, bytes1g)
            val p1g = MemoryProfile.resolve(detectedBytes = bytes1g)
            assertEquals(MemoryProfileKind.SMALL, p1g.kind)
            assertEquals(SmallTier.ONE_GIB, p1g.smallTier)

            // > 2.5 GiB -> STANDARD
            val pStd = MemoryProfile.resolve(detectedBytes = 3L * 1024 * 1024 * 1024)
            assertEquals(MemoryProfileKind.STANDARD, pStd.kind)

            // Pin daemon and worker JVM flags
            assertEquals(
                listOf(
                    "-XX:+UseSerialGC",
                    "-Xmx320m",
                    "-XX:MaxMetaspaceSize=128m",
                    "-XX:ReservedCodeCacheSize=64m",
                    "-Xss512k",
                    "-XX:CICompilerCount=2",
                    "-Dcrow.memory.profile=small",
                    "-Dcrow.memory.tier=1g",
                ),
                MemoryProfile.daemonJvmFlags(p1g),
            )
            assertEquals(
                listOf(
                    "-XX:+UseSerialGC",
                    "-Xmx512m",
                    "-XX:MaxMetaspaceSize=160m",
                    "-XX:ReservedCodeCacheSize=96m",
                    "-Xss512k",
                    "-XX:CICompilerCount=2",
                    "-Dcrow.memory.profile=small",
                    "-Dcrow.memory.tier=2g",
                ),
                MemoryProfile.daemonJvmFlags(p2g),
            )
            val shortWorker1g = MemoryProfile.workerJvmFlags(p1g, shortLived = true)
            assertTrue("-XX:TieredStopAtLevel=1" in shortWorker1g)
            assertTrue("-Xmx320m" in shortWorker1g)
            val longWorker2g = MemoryProfile.workerJvmFlags(p2g, shortLived = false)
            assertFalse("-XX:TieredStopAtLevel=1" in longWorker2g)
            assertTrue("-Xmx512m" in longWorker2g)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun robolectricToolchainPinsSdk35AndMovesJava21GuardToSdk36() {
        assertEquals(35, RobolectricToolchain.DEFAULT_SDK)
        assertEquals("15-robolectric-14663667-2-i7", RobolectricToolchain.ARTIFACT_VERSION)

        val dir = Files.createTempDirectory("crow-robo-guard-").toFile()
        try {
            val props = File(dir, "src/test/resources/robolectric.properties").apply {
                parentFile.mkdirs()
                writeText("sdk=35\n")
            }
            // SDK 35 must be accepted on Java 17
            RobolectricToolchain.validateProjectRobolectricProperties(dir, javaFeatureVersion = 17)

            // SDK 36 must still require Java 21
            props.writeText("sdk=36\n")
            val ex =
                assertFailsWith<IllegalStateException> {
                    RobolectricToolchain.validateProjectRobolectricProperties(
                        dir,
                        javaFeatureVersion = 17,
                    )
                }
            assertTrue("Java 21" in ex.message.orEmpty(), ex.message)
            RobolectricToolchain.validateProjectRobolectricProperties(dir, javaFeatureVersion = 21)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun inProcessD8EvictsCachedLoaderCleanly() {
        val dir = Files.createTempDirectory("crow-loader-evict-").toFile()
        try {
            val fakeJar = File(dir, "fake-r8.jar").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x05, 0x06) + ByteArray(18)) }
            val before = InProcessD8.cachedLoaderCount()
            val loader = InProcessD8.cachedLoaderFor(fakeJar)
            assertNotNull(loader)
            assertEquals(before + 1, InProcessD8.cachedLoaderCount())
            InProcessD8.evictCachedLoader(fakeJar)
            assertEquals(before, InProcessD8.cachedLoaderCount())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crowNewWritesAgentConfigFilesAdaptiveIconAndAlwaysOnSecretGitignore() {
        val dir = Files.createTempDirectory("crow-new-agent-").toFile()
        try {
            val res =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "demo-cloud",
                        designSystem = ProjectScaffolder.DesignSystem.Lens,
                        gradle = false,
                        cwd = dir,
                    ),
                    crowVersion = "0.1.3",
                )
            val root = res.projectDir

            // 1. AGENTS.md & CLAUDE.md
            val agentsMd = File(root, "AGENTS.md")
            assertTrue(agentsMd.isFile)
            val agentsText = agentsMd.readText()
            assertTrue("crow dev --headless" in agentsText)
            assertTrue("crow_snapshot" in agentsText)
            assertTrue("crow_act" in agentsText)
            // MCP takes AgentBridge action names, not the CLI's `tap`/`type` words.
            assertTrue(""""action": "press"""" in agentsText)
            assertTrue(""""action": "setText"""" in agentsText)
            assertTrue("crow publish" in agentsText)
            assertTrue("--package" in agentsText)
            assertEquals("@AGENTS.md\n", File(root, "CLAUDE.md").readText())

            // 2. .mcp.json (portable `crow` command, no absolute machine paths)
            val mcpObj =
                JsoncParser.parse(File(root, ".mcp.json").readText(), ".mcp.json") as ConfigNode.ObjectNode
            val servers = mcpObj.entries["mcpServers"] as ConfigNode.ObjectNode
            val crowSrv = servers.entries["crow"] as ConfigNode.ObjectNode
            assertEquals("crow", (crowSrv.entries["command"] as ConfigNode.StringNode).value)
            val args = (crowSrv.entries["args"] as ConfigNode.ArrayNode).elements.map {
                (it as ConfigNode.StringNode).value
            }
            assertEquals(listOf("mcp"), args)

            // 3. .claude/settings.json enabling crow MCP server
            val claudeObj =
                JsoncParser.parse(
                    File(root, ".claude/settings.json").readText(),
                    ".claude/settings.json",
                ) as ConfigNode.ObjectNode
            assertEquals(
                true,
                (claudeObj.entries["enableAllProjectMcpServers"] as ConfigNode.BoolNode).value,
            )
            val enabled =
                (claudeObj.entries["enabledMcpjsonServers"] as ConfigNode.ArrayNode).elements.map {
                    (it as ConfigNode.StringNode).value
                }
            assertTrue("crow" in enabled)

            // 4. .codex/config.toml
            val codexToml = File(root, ".codex/config.toml").readText()
            assertTrue("[mcp_servers.crow]" in codexToml)
            assertTrue("""command = "crow"""" in codexToml)
            assertTrue("""args = ["mcp"]""" in codexToml)

            // 4b. opencode.json (OpenCode ignores .mcp.json)
            val openCode =
                JsoncParser.parse(File(root, "opencode.json").readText(), "opencode.json")
                    as ConfigNode.ObjectNode
            assertEquals(
                "https://opencode.ai/config.json",
                (openCode.entries["\$schema"] as ConfigNode.StringNode).value,
            )
            val ocCrow =
                (openCode.entries["mcp"] as ConfigNode.ObjectNode).entries["crow"]
                    as ConfigNode.ObjectNode
            assertEquals("local", (ocCrow.entries["type"] as ConfigNode.StringNode).value)
            assertEquals(
                listOf("crow", "mcp"),
                (ocCrow.entries["command"] as ConfigNode.ArrayNode).elements.map {
                    (it as ConfigNode.StringNode).value
                },
            )
            assertEquals(true, (ocCrow.entries["enabled"] as ConfigNode.BoolNode).value)

            // 5. Adaptive launcher icon
            assertTrue(File(root, "src/main/res/mipmap-anydpi-v26/ic_launcher.xml").isFile)
            assertTrue(File(root, "src/main/res/drawable/ic_launcher_background.xml").isFile)
            assertTrue(File(root, "src/main/res/drawable/ic_launcher_foreground.xml").isFile)

            // 6. Always-on secret .gitignore (even without --gradle)
            val gi = File(root, ".gitignore").readText()
            assertTrue("keystore.properties" in gi)
            assertTrue("*.jks" in gi)
            assertTrue("*.keystore" in gi)
            assertTrue("*service-account*.json" in gi)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun smallProfileSerializesHeavyJobsAndCheckpointsBeforeFork() {
        val home = Files.createTempDirectory("crow-heavy-lock-").toFile()
        try {
            val server = CrowDaemonServer(CrowDaemonConfig(crowHome = home, idleTimeoutMs = 0L))
            server.memoryProfile = ResolvedMemoryProfile(MemoryProfileKind.SMALL, SmallTier.TWO_GIB)
            val checkpoints = AtomicInteger(0)
            server.onCheckpointHeadlessSessions = { checkpoints.incrementAndGet() }

            val concurrent = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val entered1 = CountDownLatch(1)
            val release1 = CountDownLatch(1)
            val done = CountDownLatch(2)

            val t1 = Thread {
                server.withHeavyJob(forksJvm = true) {
                    val c = concurrent.incrementAndGet()
                    maxConcurrent.accumulateAndGet(c, ::maxOf)
                    entered1.countDown()
                    release1.await(2, TimeUnit.SECONDS)
                    concurrent.decrementAndGet()
                }
                done.countDown()
            }
            val t2 = Thread {
                assertTrue(entered1.await(2, TimeUnit.SECONDS))
                server.withHeavyJob(forksJvm = false) {
                    val c = concurrent.incrementAndGet()
                    maxConcurrent.accumulateAndGet(c, ::maxOf)
                    concurrent.decrementAndGet()
                }
                done.countDown()
            }
            t1.start()
            t2.start()
            Thread.sleep(60)
            release1.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(1, maxConcurrent.get(), "small profile must serialize heavy jobs")
            assertEquals(1, checkpoints.get(), "checkpoint hook must fire only when forksJvm=true")
        } finally {
            home.deleteRecursively()
        }
    }

    @Test
    fun daemonIdleWatchdogUsesMonotonicClockAndNotifiesAttachedMcpProxyInSmallProfile() {
        val home = Files.createTempDirectory("crow-idle-mono-").toFile()
        val fakeClock = AtomicLong(1_000_000_000L)
        val server =
            CrowDaemonServer(CrowDaemonConfig(crowHome = home, idleTimeoutMs = 200L, forceTcp = true))
        server.clockNanos = { fakeClock.get() }
        server.memoryProfile = ResolvedMemoryProfile(MemoryProfileKind.SMALL, SmallTier.ONE_GIB)
        val checkpoints = AtomicInteger(0)
        server.onCheckpointHeadlessSessions = { checkpoints.incrementAndGet() }

        try {
            val info = server.startAsync()
            // Attach an MCP session and keep it open and idle.
            CrowDaemonClient.connect(info).use { client ->
                val attachRes =
                    client.callRpc(
                        "mcp/attach",
                        mapOf("projectDir" to ConfigNode.StringNode(home.absolutePath)),
                    ) as ConfigNode.ObjectNode
                assertEquals(true, (attachRes.entries["ok"] as ConfigNode.BoolNode).value)

                // Monotonic clock hasn't advanced: daemon must stay alive even after 300ms wall time.
                Thread.sleep(300)
                assertTrue(
                    CrowDaemonClient.connect(info).use { ctl ->
                        val st = ctl.callRpc("daemon/status") as ConfigNode.ObjectNode
                        (st.entries["ok"] as ConfigNode.BoolNode).value
                    },
                    "daemon must NOT idle-exit while monotonic clock is frozen",
                )

                // Wait deterministically until the daemon finishes EOF cleanup (including
                // touchActivity()) for the short-lived status client before advancing the fake
                // monotonic clock; otherwise a late touchActivity() would reset lastActivityNanos
                // to the already-advanced fakeClock and prevent the idle watchdog from ever firing.
                val cleanupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (server.activeClientCount() > 1 && System.nanoTime() < cleanupDeadline) {
                    Thread.sleep(10)
                }
                assertEquals(
                    1,
                    server.activeClientCount(),
                    "status client handler did not finish EOF cleanup within 5s",
                )

                // Advance monotonic clock past idleTimeoutMs: daemon must checkpoint, send
                // STREAM_SESSION_IDLE to the attached MCP proxy, and exit.
                fakeClock.addAndGet(500_000_000L) // +500 ms
                val ch = client.rawChannel()
                ch.configureBlocking(false)
                val readable =
                    Selector.open().use { sel ->
                        val key = ch.register(sel, SelectionKey.OP_READ)
                        try {
                            sel.select(5_000L) > 0
                        } finally {
                            key.cancel()
                            sel.selectNow()
                        }
                    }
                ch.configureBlocking(true)
                assertTrue(readable, "timed out waiting 5s for STREAM_SESSION_IDLE from daemon")
                val idleFrame = DaemonFraming.readFrame(ch)
                assertNotNull(idleFrame, "attached MCP proxy must receive STREAM_SESSION_IDLE")
                assertEquals(DaemonFraming.CHANNEL_MCP, idleFrame.channelKind)
                assertEquals(DaemonFraming.STREAM_SESSION_IDLE, idleFrame.streamId)
                assertEquals(1, checkpoints.get(), "idle exit must checkpoint headless sessions")
            }
        } finally {
            server.stop()
            home.deleteRecursively()
        }
    }
}
