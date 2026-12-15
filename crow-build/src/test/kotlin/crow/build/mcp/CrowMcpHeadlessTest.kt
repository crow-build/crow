package crow.build.mcp

import crow.build.android.AndroidSdkLocator
import crow.build.headless.HeadlessSessionManager
import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies the Step 4D MCP headless surface (`AGENTIC-CLOUD.md §5.2`):
 * - `crow_session` and `crow_logs` tools are exposed alongside `target` on runtime tools.
 * - One-call `crow_act(screenshot=true)` and `crow_hot_reload(screenshot=true)` return settled
 *   snapshots plus inline WebP MCP image blocks.
 * - `crow_screenshot(node="Increment", format="webp")` crops to the resolved node bounds.
 */
class CrowMcpHeadlessTest {
    private val localRepoUrl: String by lazy {
        File(requireNotNull(System.getProperty("crow.local.repo"))).toURI().toString()
    }
    private val crowVersion: String by lazy {
        requireNotNull(System.getProperty("crow.version"))
    }

    @Test
    fun toolsListExposesSessionLogsTargetAndScreenshotOptions() {
        val server = CrowMcpServer()
        try {
            val reply =
                requireNotNull(
                    server.handleMessage("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
                )
            val parsed = JsoncParser.parseObject(reply, "tools-list")
            val result = parsed.entries["result"] as ConfigNode.ObjectNode
            val tools = (result.entries["tools"] as ConfigNode.ArrayNode).elements
            val byName =
                tools.associate { t ->
                    val o = t as ConfigNode.ObjectNode
                    (o.entries["name"] as ConfigNode.StringNode).value to o
                }
            assertTrue("crow_session" in byName)
            assertTrue("crow_logs" in byName)
            for (rt in listOf("crow_hot_reload", "crow_snapshot", "crow_act", "crow_inspect_signals", "crow_trace", "crow_screenshot")) {
                val props =
                    ((byName.getValue(rt).entries["inputSchema"] as ConfigNode.ObjectNode)
                        .entries["properties"] as ConfigNode.ObjectNode)
                        .entries
                assertTrue("target" in props, "Missing 'target' on $rt")
            }
            val actProps =
                ((byName.getValue("crow_act").entries["inputSchema"] as ConfigNode.ObjectNode)
                    .entries["properties"] as ConfigNode.ObjectNode)
                    .entries
            assertTrue("screenshot" in actProps)
            val shotProps =
                ((byName.getValue("crow_screenshot").entries["inputSchema"] as ConfigNode.ObjectNode)
                    .entries["properties"] as ConfigNode.ObjectNode)
                    .entries
            assertTrue("node" in shotProps)
            assertTrue("format" in shotProps)
        } finally {
            server.close()
        }
    }

    @Test
    fun mcpDrivesHeadlessSessionOneCallActNodeCropAndHotReload() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-mcp-headless-").toFile()
        val sessionMgr = HeadlessSessionManager()
        var server: CrowMcpServer? = null
        try {
            val scaffolded =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "mcp-headless",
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

            fun callTool(id: Int, name: String, argsJson: String): ConfigNode.ObjectNode {
                val raw =
                    requireNotNull(
                        mcpServer.handleMessage(
                            """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$name","arguments":$argsJson}}"""
                        )
                    )
                val obj = JsoncParser.parseObject(raw, "mcp-reply-$id")
                return obj.entries["result"] as ConfigNode.ObjectNode
            }

            // 1. Start headless session via crow_session.
            val startRes = callTool(1, "crow_session", """{"action":"start","device":"phone"}""")
            assertEquals(false, (startRes.entries["isError"] as ConfigNode.BoolNode).value, startRes.toString())

            // 2. Auto-routed crow_snapshot hits headless session without passing target.
            val snapRes = callTool(2, "crow_snapshot", """{}""")
            assertEquals(false, (snapRes.entries["isError"] as ConfigNode.BoolNode).value, snapRes.toString())
            val snapBlocks = (snapRes.entries["content"] as ConfigNode.ArrayNode).elements
            val snapText = ((snapBlocks[0] as ConfigNode.ObjectNode).entries["text"] as ConfigNode.StringNode).value
            assertTrue(snapText.contains("Increment"), snapText)

            // 3. One-call crow_act with screenshot=true returns text + image/webp block.
            val actRes =
                callTool(
                    3,
                    "crow_act",
                    """{"steps":[{"action":"press","target":"Increment"}],"screenshot":true}""",
                )
            assertEquals(false, (actRes.entries["isError"] as ConfigNode.BoolNode).value, actRes.toString())
            val actBlocks = (actRes.entries["content"] as ConfigNode.ArrayNode).elements
            assertEquals(2, actBlocks.size, "Expected text + WebP image block: $actRes")
            val imgBlock = actBlocks[1] as ConfigNode.ObjectNode
            assertEquals("image", (imgBlock.entries["type"] as ConfigNode.StringNode).value)
            assertEquals("image/webp", (imgBlock.entries["mimeType"] as ConfigNode.StringNode).value)
            val webpBytes = Base64.getDecoder().decode((imgBlock.entries["data"] as ConfigNode.StringNode).value)
            assertEquals("RIFF", webpBytes.copyOfRange(0, 4).decodeToString())
            assertEquals("WEBP", webpBytes.copyOfRange(8, 12).decodeToString())

            // 4. Node-cropped screenshot via AgentBridge.resolveBounds.
            val cropRes =
                callTool(
                    4,
                    "crow_screenshot",
                    """{"node":"Increment","format":"webp","out":".crow/build/btn.webp"}""",
                )
            assertEquals(false, (cropRes.entries["isError"] as ConfigNode.BoolNode).value, cropRes.toString())
            assertTrue(File(proj, ".crow/build/btn.webp").length() > 32)

            // 5. One-call crow_hot_reload returns settled snapshot + image block.
            val homeKt =
                File(proj, "src/main/kotlin").walkTopDown().first { it.isFile && it.name == "HomeScreen.kt" }
            homeKt.writeText(homeKt.readText().replace("Increment", "Bump"))
            val reloadRes = callTool(5, "crow_hot_reload", """{"screenshot":true}""")
            assertEquals(false, (reloadRes.entries["isError"] as ConfigNode.BoolNode).value, reloadRes.toString())
            val reloadBlocks = (reloadRes.entries["content"] as ConfigNode.ArrayNode).elements
            assertEquals(2, reloadBlocks.size)
            val reloadText =
                ((reloadBlocks[0] as ConfigNode.ObjectNode).entries["text"] as ConfigNode.StringNode).value
            assertTrue(reloadText.contains("Bump"), "Expected settled snapshot in crow_hot_reload: $reloadText")

            // 6. Logs + Stop.
            val logsRes = callTool(6, "crow_logs", """{"cursor":0}""")
            assertEquals(false, (logsRes.entries["isError"] as ConfigNode.BoolNode).value)
            val stopRes = callTool(7, "crow_session", """{"action":"stop"}""")
            assertEquals(false, (stopRes.entries["isError"] as ConfigNode.BoolNode).value)
            assertNotNull(sdkTools.sdkDir)
        } finally {
            server?.close()
            sessionMgr.close()
            root.deleteRecursively()
        }
    }
}
