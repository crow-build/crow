package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end and unit tests for `crow dev --headless` (`AGENTIC-CLOUD.md §5.1–§5.2`):
 * - Device profile resolution & `sun_path` fallback & `0700` symlink rejection.
 * - NIO `Selector` disconnect detection on Unix domain sockets.
 * - Full headless Android 15 session lifecycle on a real scaffolded Crow app:
 *   start -> snapshot -> act + waitFor -> WebP & PNG screenshot -> Kotlin code hot reload
 *   preserving UI state -> resource edit via checkpoint-restart preserving app-data ->
 *   explicit checkpoint & transparent auto-resume -> config change -> clock freeze refusal -> logs.
 */
class HeadlessSessionIntegrationTest {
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
    fun deviceProfilesAndSocketPathFallbackAndPermissionsWork() {
        val phone = HeadlessDeviceProfile.resolve()
        assertEquals("phone", phone.name)
        assertEquals(411, phone.widthDp)
        assertEquals(914, phone.heightDp)
        assertEquals(1.5f, phone.density)
        assertEquals(240, phone.densityDpi)

        val tablet = HeadlessDeviceProfile.resolve(device = "tablet", darkTheme = true)
        assertEquals(1024, tablet.widthDp)
        assertEquals(768, tablet.heightDp)
        assertTrue(tablet.toRobolectricQualifiers().contains("night"))
        assertTrue(tablet.toRobolectricQualifiers().contains("land"))

        val custom = HeadlessDeviceProfile.resolve(size = "390x844", density = 2.0f)
        assertEquals("390x844", custom.name)
        assertEquals(390, custom.widthDp)
        assertEquals(844, custom.heightDp)
        assertEquals(2.0f, custom.density)

        assertFailsWith<IllegalArgumentException> { HeadlessDeviceProfile.resolve(device = "watch") }
        assertFailsWith<IllegalArgumentException> { HeadlessDeviceProfile.resolve(size = "bad") }

        // Long CROW_HOME triggers sun_path fallback to /tmp/crow-<uid>/.
        val longHome = File("/tmp/" + "a".repeat(95))
        val fallbackSock = HeadlessSessionSocket.resolveSocketPath(longHome, "default", uid = "1234")
        assertTrue(
            fallbackSock.toString().startsWith("/tmp/crow-1234/"),
            "Expected /tmp/crow-<uid>/ fallback, got $fallbackSock",
        )
        assertTrue(
            fallbackSock.toString().encodeToByteArray().size <= HeadlessSessionSocket.MAX_SUN_PATH_BYTES
        )

        // ensurePrivateSocketDir enforces 0700 and rejects symlinks.
        val tmp = Files.createTempDirectory("crow-sock-perm-")
        try {
            val realDir = tmp.resolve("private")
            HeadlessSessionSocket.ensurePrivateSocketDir(realDir)
            assertTrue(Files.isDirectory(realDir))

            val symlinkDir = tmp.resolve("sym")
            Files.createSymbolicLink(symlinkDir, realDir)
            assertFailsWith<SecurityException> {
                HeadlessSessionSocket.ensurePrivateSocketDir(symlinkDir)
            }
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun unixSocketSelectorDetectsPeerDisconnectWithoutBlocking() {
        val dir = Files.createTempDirectory("crow-uds-sel-")
        val sockPath: Path = dir.resolve("test.sock")
        try {
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
                server.bind(UnixDomainSocketAddress.of(sockPath))
                SocketChannel.open(StandardProtocolFamily.UNIX).use { client ->
                    client.connect(UnixDomainSocketAddress.of(sockPath))
                    val accepted = server.accept()
                    UnixSocketAgentConnection(accepted).use { conn ->
                        assertFalse(conn.isPeerDisconnected(), "Open peer must not report disconnected")
                        client.close()
                        // Allow kernel EOF propagation.
                        var detected = false
                        repeat(20) {
                            if (conn.isPeerDisconnected()) {
                                detected = true
                                return@repeat
                            }
                            Thread.sleep(10)
                        }
                        assertTrue(detected, "Closed peer must be detected via NIO Selector")
                    }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun fullHeadlessSessionLifecycleActScreenshotHotReloadAndCheckpointRestore() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-headless-e2e-").toFile()
        val manager = HeadlessSessionManager()
        try {
            val scaffolded =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "headless-demo",
                        designSystem = ProjectScaffolder.DesignSystem.None,
                        cwd = root,
                    ),
                    crowVersion = crowVersion,
                )
            val proj = scaffolded.projectDir
            injectLocalRepo(File(proj, "crow.jsonc"))

            // Add a strings.xml so we can test a real resource edit via checkpoint-restart.
            val stringsFile = File(proj, "src/main/res/values/strings.xml")
            stringsFile.parentFile.mkdirs()
            stringsFile.writeText(
                """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="app_name">Headless Demo</string>
                    <string name="banner_text">Banner V1</string>
                </resources>
                """.trimIndent()
            )

            // Locate HomeScreen.kt and verify it compiles/runs in headless mode.
            val appKt =
                File(proj, "src/main/kotlin")
                    .walkTopDown()
                    .first { it.isFile && it.name == "HomeScreen.kt" }
            val originalAppKt = appKt.readText()
            assertTrue(originalAppKt.contains("Welcome to Headless Demo"), originalAppKt)

            val crowHome = File(root, "crow-home").apply { mkdirs() }
            val opts =
                HeadlessSessionOptions(
                    profile = HeadlessDeviceProfile.resolve(device = "phone", density = 1.5f),
                    androidSdkDir = sdkTools.sdkDir,
                    cacheDir = MavenResolver.defaultCacheDir(),
                    crowHome = crowHome,
                    crowCompilerPluginJar = compilerPluginJar,
                )

            // 1. Start headless session and verify progress phases are reported.
            val startupPhases = mutableListOf<String>()
            val started =
                manager.startOrResume(proj, opts) { ev ->
                    if (ev.phase == "headless") {
                        startupPhases += ev.message
                    }
                }
            assertTrue(
                started.ok,
                "Headless session failed to start: ${started.errorMessage}\n${started.diagnostics}",
            )
            for (expected in listOf("jvm_started", "robolectric_sandbox_ready", "app_classes_loaded", "activity_created", "first_frame")) {
                assertTrue(
                    startupPhases.any { expected in it },
                    "Expected startup phase '$expected' in $startupPhases",
                )
            }
            assertEquals(HeadlessSessionStatus.RUNNING, started.status)
            assertEquals(411, started.widthDp)
            assertEquals(914, started.heightDp)
            assertEquals(1.5f, started.density)
            assertNotNull(started.activity)

            // 2. Semantic snapshot sees the interactive button; raw tree sees the title text.
            val snap1 = manager.semanticSnapshot(proj)
            assertTrue(snap1.contains("Increment"), "Snapshot missing Increment button: $snap1")
            val tree1 = manager.inspectTree(proj)
            assertTrue(tree1.contains("Welcome to Headless Demo"), "Tree missing title: $tree1")

            // 3. Act: press the scaffolded Increment button, then waitFor updated count text.
            val actJson =
                manager.semanticAct(
                    proj,
                    """{"steps":[{"action":"press","target":"Increment"}]}""",
                )
            assertTrue(actJson.contains("\"ok\":true"), "Semantic act failed: $actJson")
            val waitJson =
                manager.semanticAct(
                    proj,
                    """{"steps":[{"action":"waitFor","text":"1"}]}""",
                )
            assertTrue(waitJson.contains("\"ok\":true"), "Semantic waitFor failed: $waitJson")

            // 4. Capture WebP (1.5x default) and PNG screenshots.
            val webpBytes =
                manager.screenshot(proj, """{"format":"webp","quality":85}""")
            assertTrue(webpBytes.size > 64, "WebP screenshot unexpectedly small: ${webpBytes.size}")
            assertEquals("RIFF", webpBytes.copyOfRange(0, 4).decodeToString())
            assertEquals("WEBP", webpBytes.copyOfRange(8, 12).decodeToString())

            val pngBytes = manager.screenshot(proj, """{"format":"png"}""")
            assertTrue(pngBytes.size > 64, "PNG screenshot unexpectedly small: ${pngBytes.size}")
            val img = ImageIO.read(pngBytes.inputStream())
            assertNotNull(img)
            assertTrue(img.width > 0 && img.height > 0)

            // 5. Trace capture drops timings and sets headless=true.
            val trace = manager.captureTrace(proj, 20)
            assertTrue(trace.contains("\"headless\":true"), "Expected headless:true in trace: $trace")
            assertFalse(trace.contains("\"durationUs\""), "Expected durationUs stripped: $trace")

            // 6. Kotlin-only edit -> CMD_RELOAD_CLASSES preserves counter state (still 1!).
            val editedAppKt =
                originalAppKt
                    .replace("Welcome to Headless Demo", "Hot Reloaded Demo")
                    .replace("Increment", "Add One")
            appKt.writeText(editedAppKt)
            val reloadRes = manager.hotReload(proj, opts)
            assertTrue(reloadRes.ok, "Kotlin hot reload failed: $reloadRes")
            assertEquals("classes", reloadRes.reloadedVia)
            assertFalse(reloadRes.resourceChanged)

            val snapAfterCodeReload = manager.semanticSnapshot(proj)
            assertTrue(
                snapAfterCodeReload.contains("Add One"),
                "Expected updated button label after hot reload: $snapAfterCodeReload",
            )
            val treeAfterCodeReload = manager.inspectTree(proj)
            assertTrue(
                treeAfterCodeReload.contains("Hot Reloaded Demo"),
                "Expected updated title after hot reload: $treeAfterCodeReload",
            )
            assertTrue(
                treeAfterCodeReload.contains("1"),
                "Expected counter state preserved after hot reload: $treeAfterCodeReload",
            )

            // 7. Resource edit -> triggers checkpoint-restart automatically.
            stringsFile.writeText(stringsFile.readText().replace("Banner V1", "Banner V2"))
            val resReload = manager.hotReload(proj, opts)
            assertTrue(resReload.ok, "Resource reload failed: $resReload")
            assertEquals("checkpoint-restart", resReload.reloadedVia)
            assertTrue(resReload.resourceChanged)

            val snapAfterResReload = manager.semanticSnapshot(proj)
            assertTrue(
                snapAfterResReload.contains("Add One"),
                "Expected restored app after resource checkpoint-restart: $snapAfterResReload",
            )

            // 8. Explicit checkpoint -> worker exits -> next snapshot auto-resumes transparently.
            val cp = manager.checkpoint(proj)
            assertNotNull(cp)
            assertEquals(HeadlessSessionStatus.CHECKPOINTED, cp.status)
            assertFalse(manager.hasRunningSession())

            val snapAfterResume = manager.semanticSnapshot(proj)
            assertTrue(snapAfterResume.contains("Add One"), snapAfterResume)
            assertTrue(manager.hasRunningSession())
            assertTrue(manager.status(proj).restoredFromCheckpoint)

            // 9. Config change + clock freeze refusal + logs.
            val cfgReply = manager.updateConfig(proj, mapOf("darkTheme" to true, "fontScale" to 1.25))
            assertEquals(true, cfgReply["ok"])
            assertEquals(true, cfgReply["darkTheme"])

            val freezeReply = manager.controlClock(proj, "freeze")
            assertEquals(true, freezeReply["clockFrozen"])
            val frozenAct =
                manager.semanticAct(
                    proj,
                    """{"steps":[{"action":"waitFor","text":"anything"}]}""",
                )
            assertTrue(frozenAct.contains("\"ok\":false"), "Expected waitFor refused while clock frozen: $frozenAct")
            manager.controlClock(proj, "unfreeze")

            val logsReply = manager.logs(proj)
            assertEquals(true, logsReply["ok"])

            // 10. Clean stop.
            val stopped = manager.stop(proj)
            assertNotNull(stopped)
            assertEquals(HeadlessSessionStatus.STOPPED, stopped.status)
        } finally {
            manager.close()
            root.deleteRecursively()
        }
    }

    private fun injectLocalRepo(crowJsonc: File) {
        val text = crowJsonc.readText()
        if ("repositories" in text) return
        val injected =
            text.replaceFirst(
                "{",
                "{\n  \"repositories\": [\"$localRepoUrl\", \"https://repo1.maven.org/maven2\", \"https://dl.google.com/dl/android/maven2\"],",
            )
        crowJsonc.writeText(injected)
    }
}
