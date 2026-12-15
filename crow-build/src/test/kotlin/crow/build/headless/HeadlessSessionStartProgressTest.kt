package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.mcp.CrowMcpServer
import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies Gap A — progress-aware startup timeouts for `crow dev --headless`:
 * - A slow worker that keeps reporting phases past the no-progress window is NOT killed and succeeds.
 * - A worker that stops progressing fails within the no-progress window, naming the last phase and
 *   including recent stderr.
 * - A worker that reports phases indefinitely is still bounded by the overall cap.
 * - MCP `crow_session` callers see the last phase and stderr in the returned error payload.
 */
class HeadlessSessionStartProgressTest {
    private val localRepoUrl: String by lazy {
        File(requireNotNull(System.getProperty("crow.local.repo"))).toURI().toString()
    }
    private val crowVersion: String by lazy {
        requireNotNull(System.getProperty("crow.version"))
    }
    private val compilerPluginJar: File by lazy {
        File(requireNotNull(System.getProperty("crow.plugin.jar")))
    }

    @Test
    fun slowWorkerReportingProgressPastNoProgressWindowIsNotKilledAndSucceeds() {
        val dir = Files.createTempDirectory("crow-phase-slow-ok-").toFile()
        val readyFile = File(dir, "ready.json")
        val prefix = HeadlessSessionWorker.PHASE_LINE_PREFIX
        // Total runtime ~750ms (> 2.5x the 280ms no-progress window), reporting a phase every ~140ms.
        val script =
            """
            sleep 0.14
            printf '%s\n' '${prefix}jvm_started' >&2
            sleep 0.14
            printf '%s\n' '${prefix}robolectric_sandbox_ready' >&2
            sleep 0.14
            printf '%s\n' '${prefix}app_classes_loaded' >&2
            sleep 0.14
            printf '%s\n' '${prefix}activity_created' >&2
            sleep 0.14
            printf '%s\n' '${prefix}first_frame' >&2
            printf '%s' '{"ok":true,"status":"running"}' > "${readyFile.absolutePath}"
            sleep 5
            """.trimIndent()
        val proc = ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start()
        try {
            val phases = CopyOnWriteArrayList<String>()
            val startNs = System.nanoTime()
            val res =
                HeadlessSessionManager.awaitWorkerStartup(
                    proc = proc,
                    readyFile = readyFile,
                    sessionId = "slow-ok",
                    noProgressTimeoutMs = 280L,
                    maxTimeoutMs = 5_000L,
                    pollIntervalMs = 15L,
                    onPhase = { phases += it },
                )
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertNotNull(res.readyPayload, "Slow progressing worker must succeed; err=${res.errorMessage}")
            assertEquals(true, res.readyPayload["ok"])
            assertNull(res.errorMessage)
            assertTrue(elapsedMs >= 600L, "Expected worker to run past the 280ms window (took ${elapsedMs}ms)")
            assertEquals(
                listOf(
                    "jvm_started",
                    "robolectric_sandbox_ready",
                    "app_classes_loaded",
                    "activity_created",
                    "first_frame",
                ),
                phases.toList(),
            )
            assertEquals("first_frame", res.lastPhase)
        } finally {
            proc.destroyForcibly()
            dir.deleteRecursively()
        }
    }

    @Test
    fun stalledWorkerFailsWithinNoProgressWindowNamingLastPhaseAndStderr() {
        val dir = Files.createTempDirectory("crow-phase-stall-").toFile()
        val readyFile = File(dir, "ready.json")
        val prefix = HeadlessSessionWorker.PHASE_LINE_PREFIX
        val script =
            """
            printf '%s\n' '${prefix}jvm_started' >&2
            printf '%s\n' 'worker-stderr: loading sandbox jars' >&2
            sleep 0.05
            printf '%s\n' '${prefix}robolectric_sandbox_ready' >&2
            printf '%s\n' 'worker-stderr: stalled right after sandbox' >&2
            sleep 30
            """.trimIndent()
        val proc = ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start()
        try {
            val startNs = System.nanoTime()
            val res =
                HeadlessSessionManager.awaitWorkerStartup(
                    proc = proc,
                    readyFile = readyFile,
                    sessionId = "stalled",
                    noProgressTimeoutMs = 250L,
                    maxTimeoutMs = 10_000L,
                    pollIntervalMs = 15L,
                )
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertNull(res.readyPayload)
            assertFalse(proc.isAlive, "Stalled worker process must be terminated")
            assertTrue(
                elapsedMs in 200L..3_000L,
                "Expected failure near 250ms no-progress window, took ${elapsedMs}ms",
            )
            val err = res.errorMessage.orEmpty()
            assertTrue("no progress" in err, "Expected no-progress reason in error: $err")
            assertTrue(
                "robolectric_sandbox_ready" in err,
                "Expected last phase in error: $err",
            )
            assertTrue(
                "stalled right after sandbox" in err,
                "Expected recent stderr in error: $err",
            )
            assertFalse(
                prefix in err,
                "Internal phase marker prefix must not leak into stderr tail: $err",
            )
        } finally {
            proc.destroyForcibly()
            dir.deleteRecursively()
        }
    }

    @Test
    fun endlesslyProgressingWorkerHitsOverallCapNamingLastPhase() {
        val dir = Files.createTempDirectory("crow-phase-cap-").toFile()
        val readyFile = File(dir, "ready.json")
        val prefix = HeadlessSessionWorker.PHASE_LINE_PREFIX
        val script =
            """
            i=0
            while [ ${'$'}i -lt 50 ]; do
              i=${'$'}((i + 1))
              printf '%s\n' "${prefix}tick_${'$'}i" >&2
              sleep 0.08
            done
            """.trimIndent()
        val proc = ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start()
        try {
            val startNs = System.nanoTime()
            val res =
                HeadlessSessionManager.awaitWorkerStartup(
                    proc = proc,
                    readyFile = readyFile,
                    sessionId = "cap",
                    noProgressTimeoutMs = 400L,
                    maxTimeoutMs = 550L,
                    pollIntervalMs = 15L,
                )
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertNull(res.readyPayload)
            assertFalse(proc.isAlive)
            assertTrue(elapsedMs < 3_000L, "Expected overall cap around 550ms, took ${elapsedMs}ms")
            val err = res.errorMessage.orEmpty()
            assertTrue("overall cap" in err, "Expected overall cap message: $err")
            assertTrue("tick_" in err, "Expected last phase in error: $err")
        } finally {
            proc.destroyForcibly()
            dir.deleteRecursively()
        }
    }

    @Test
    fun mcpSessionStartSurfacesLastPhaseAndStderrWhenWorkerStalls() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-mcp-phase-err-").toFile()
        val prefix = HeadlessSessionWorker.PHASE_LINE_PREFIX
        val sessionMgr =
            HeadlessSessionManager().apply {
                startNoProgressTimeoutMs = 250L
                startMaxTimeoutMs = 5_000L
                workerProcessLauncher = { _, workDir ->
                    val script =
                        """
                        printf '%s\n' '${prefix}jvm_started' >&2
                        printf '%s\n' '${prefix}app_classes_loaded' >&2
                        printf '%s\n' 'fake-worker-stderr: hung loading activity' >&2
                        sleep 30
                        """.trimIndent()
                    ProcessBuilder("/bin/sh", "-c", script)
                        .directory(workDir)
                        .redirectErrorStream(true)
                        .start()
                }
            }
        var server: CrowMcpServer? = null
        try {
            val scaffolded =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "phase-err-demo",
                        designSystem = ProjectScaffolder.DesignSystem.None,
                        cwd = root,
                    ),
                    crowVersion = crowVersion,
                )
            val proj = scaffolded.projectDir
            val crowJsonc = File(proj, "crow.jsonc")
            crowJsonc.writeText(
                crowJsonc
                    .readText()
                    .replaceFirst(
                        "{",
                        "{\n  \"repositories\": [\"$localRepoUrl\", \"https://repo1.maven.org/maven2\", \"https://dl.google.com/dl/android/maven2\"],",
                    )
            )
            val mcpServer =
                CrowMcpServer(defaultProjectDir = proj).apply {
                    headlessSessionManagerOverride = sessionMgr
                    cacheDir = MavenResolver.defaultCacheDir()
                    crowHome = File(root, "crow-home").apply { mkdirs() }
                }
            server = mcpServer

            val raw =
                requireNotNull(
                    mcpServer.handleMessage(
                        """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"crow_session","arguments":{"action":"start"}}}"""
                    )
                )
            val result =
                JsoncParser.parseObject(raw, "mcp-reply").entries["result"] as ConfigNode.ObjectNode
            assertEquals(true, (result.entries["isError"] as ConfigNode.BoolNode).value, result.toString())
            val text =
                (((result.entries["content"] as ConfigNode.ArrayNode).elements[0] as ConfigNode.ObjectNode)
                    .entries["text"] as ConfigNode.StringNode)
                    .value
            assertTrue("app_classes_loaded" in text, "MCP error must include last phase: $text")
            assertTrue("hung loading activity" in text, "MCP error must include worker stderr: $text")
            assertNotNull(sdkTools.sdkDir)
            assertNotNull(compilerPluginJar)
        } finally {
            server?.close()
            sessionMgr.close()
            root.deleteRecursively()
        }
    }
}
