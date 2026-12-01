package crow.build.mcp

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * An agent driving `crow mcp` may be prompt-injected, so no tool may build, run or reload code
 * outside the project the server was started for (lsp-mcp review #13). Every escape below (sibling,
 * parent, absolute path, symlink, path dependency, non-Kotlin file) must be refused.
 */
class McpConfinementTest {
    private lateinit var workspace: File
    private lateinit var project: File
    private lateinit var outside: File
    private lateinit var mcp: CrowMcpServer

    @BeforeTest
    fun setUp() {
        workspace = Files.createTempDirectory("crow-mcp-confine-").toFile().canonicalFile
        project = File(workspace, "app").apply { mkdirs() }
        outside = File(workspace, "elsewhere").apply { mkdirs() }
        File(outside, "Evil.kt").writeText("fun evil() = Runtime.getRuntime()\n")
        mcp = CrowMcpServer(defaultProjectDir = project)
    }

    @AfterTest
    fun tearDown() {
        mcp.close()
        workspace.deleteRecursively()
    }

    private fun call(tool: String, argsJson: String): String =
        mcp.handleMessage(
            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":$argsJson}}"""
        )!!

    private fun json(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun assertRefused(response: String, why: String) {
        assertTrue(
            "-32602" in response && "outside" in response,
            "$why must be refused; got: $response",
        )
    }

    @Test
    fun projectDirOutsideTheProjectIsRefusedByEveryProjectTool() {
        val escapes =
            listOf(
                "../elsewhere",
                "..",
                json(outside.absolutePath),
                json(Files.createTempDirectory("crow-mcp-tmp-").toFile().absolutePath),
            )
        for (tool in listOf("crow_build", "crow_test", "crow_diagnostics", "crow_hot_reload")) {
            for (escape in escapes) {
                assertRefused(
                    call(tool, """{"projectDir":"$escape"}"""),
                    "$tool projectDir=$escape",
                )
            }
        }
    }

    @Test
    fun aSymlinkInsideTheProjectThatPointsOutsideIsRefused() {
        Files.createSymbolicLink(File(project, "link").toPath(), outside.toPath())
        assertRefused(call("crow_diagnostics", """{"projectDir":"link"}"""), "symlinked projectDir")
    }

    @Test
    fun aSubdirectoryOfTheProjectIsAccepted() {
        File(project, "sub").mkdirs()
        val response = call("crow_diagnostics", """{"projectDir":"sub"}""")
        assertFalse(
            "outside the project" in response,
            "a subdirectory must pass confinement; got: $response",
        )
    }

    @Test
    fun hotReloadFilesMustBeKotlinFilesInsideTheProject() {
        val inside =
            File(project, "src/main/kotlin/App.kt").apply {
                parentFile.mkdirs()
                writeText("fun app() {}\n")
            }
        Files.createSymbolicLink(
            File(project, "src/main/kotlin/Link.kt").toPath(),
            File(outside, "Evil.kt").toPath(),
        )
        File(project, "notes.txt").writeText("not kotlin")

        assertRefused(
            call(
                "crow_hot_reload",
                """{"file":"${json(File(outside, "Evil.kt").absolutePath)}"}""",
            ),
            "absolute file outside",
        )
        assertRefused(
            call("crow_hot_reload", """{"file":"../elsewhere/Evil.kt"}"""),
            "relative escape",
        )
        assertRefused(
            call("crow_hot_reload", """{"files":["src/main/kotlin/Link.kt"]}"""),
            "symlinked file",
        )
        val txt = call("crow_hot_reload", """{"file":"notes.txt"}""")
        assertTrue("-32602" in txt && ".kt" in txt, "a non-Kotlin file must be refused; got: $txt")

        val ok = call("crow_hot_reload", """{"file":"${json(inside.relativeTo(project).path)}"}""")
        assertFalse(
            "-32602" in ok,
            "a Kotlin file inside the project must pass confinement; got: $ok",
        )
    }

    @Test
    fun aPathDependencyOutsideTheProjectIsRefusedButOneInsideIsNot() {
        File(project, "crow.jsonc")
            .writeText(
                """{ "name": "app", "package": "com.example.app", "dependencies": { "evil": { "path": "../elsewhere" } } }"""
            )
        for (tool in listOf("crow_build", "crow_test", "crow_diagnostics")) {
            assertRefused(call(tool, "{}"), "$tool with a path dependency outside the project")
        }

        File(project, "libs/shared").mkdirs()
        File(project, "crow.jsonc")
            .writeText(
                """{ "name": "app", "package": "com.example.app", "dependencies": { "shared": { "path": "libs/shared" } } }"""
            )
        val ok = call("crow_diagnostics", "{}")
        assertFalse(
            "points outside the project" in ok,
            "a path dependency inside the project must pass; got: $ok",
        )
    }
}
