package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies Gap C — background hot-reload K2 JIT warm-up and incremental Kotlin fast path:
 * - Background warm-up completes off the critical path right after a headless session starts.
 * - Warm-up does not mutate app state, semantic tree, or rendered screenshots (pixel-identical PNG).
 * - The first real Kotlin edit hot-reloads via the incremental fast path, applies the edit, and
 *   preserves live UI state.
 * - Resource edits still bypass the Kotlin fast path and trigger checkpoint-restart cleanly.
 */
class HeadlessHotReloadWarmupTest {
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
    fun backgroundWarmupLeavesStateAndScreenshotUnchangedAndFirstRealReloadAppliesEdit() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-gapc-warmup-").toFile()
        val manager =
            HeadlessSessionManager().apply {
                hotReloadWarmupEnabled = true
                hotReloadWarmupPasses = 2
            }
        try {
            val scaffolded =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "warmup-demo",
                        designSystem = ProjectScaffolder.DesignSystem.None,
                        cwd = root,
                    ),
                    crowVersion = crowVersion,
                )
            val proj = scaffolded.projectDir
            injectLocalRepo(File(proj, "crow.jsonc"))

            val stringsFile = File(proj, "src/main/res/values/strings.xml").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <string name="app_name">Warmup Demo</string>
                        <string name="tag">V1</string>
                    </resources>
                    """.trimIndent()
                )
            }

            val crowHome = File(root, "crow-home").apply { mkdirs() }
            val opts =
                HeadlessSessionOptions(
                    profile = HeadlessDeviceProfile.resolve(device = "phone", density = 1.5f),
                    androidSdkDir = sdkTools.sdkDir,
                    cacheDir = MavenResolver.defaultCacheDir(),
                    crowHome = crowHome,
                    crowCompilerPluginJar = compilerPluginJar,
                )

            // 1. Start session (schedules background K2 warm-up right after worker is ready).
            val started = manager.startOrResume(proj, opts)
            assertTrue(started.ok, "Start failed: ${started.errorMessage}")

            // Mutate live state to counter = 1 and capture baseline tree + lossless PNG.
            val act = manager.semanticAct(proj, """{"steps":[{"action":"press","target":"Increment"}]}""")
            assertTrue("\"ok\":true" in act, "Act failed: $act")
            val treeBeforeWarmupDone = manager.inspectTree(proj)
            val pngBeforeWarmupDone = manager.screenshot(proj, """{"format":"png"}""")
            assertTrue("1" in treeBeforeWarmupDone, treeBeforeWarmupDone)
            assertTrue(pngBeforeWarmupDone.size > 64)

            // 2. Wait for background warm-up to finish and verify ZERO state or screenshot change.
            assertTrue(manager.awaitHotReloadWarmup(30_000L), "Background warm-up did not finish in time")
            assertEquals(2, manager.completedWarmupPasses(), "Expected 2 completed warm-up passes")

            val treeAfterWarmup = manager.inspectTree(proj)
            val pngAfterWarmup = manager.screenshot(proj, """{"format":"png"}""")
            assertEquals(treeBeforeWarmupDone, treeAfterWarmup, "Warm-up must not change UI tree/state")
            assertContentEquals(
                pngBeforeWarmupDone,
                pngAfterWarmup,
                "Warm-up must not alter rendered screenshots",
            )

            // 3. First real Kotlin edit -> incremental fast path applies edit keeping counter state = 1.
            val homeKt =
                File(proj, "src/main/kotlin")
                    .walkTopDown()
                    .first { it.isFile && it.name == "HomeScreen.kt" }
            homeKt.writeText(
                homeKt
                    .readText()
                    .replace("Welcome to Warmup Demo", "Warmed Reload Title")
                    .replace("Increment", "PlusOne")
            )
            val reloadRes = manager.hotReload(proj, opts)
            assertTrue(reloadRes.ok, "First real reload failed: $reloadRes")
            assertEquals("classes", reloadRes.reloadedVia)
            assertTrue(manager.lastHotReloadFastPath, "Expected incremental Kotlin fast path on first edit")

            val snapAfterReload = manager.semanticSnapshot(proj)
            val treeAfterReload = manager.inspectTree(proj)
            val pngAfterReload = manager.screenshot(proj, """{"format":"png"}""")
            assertTrue("PlusOne" in snapAfterReload, "Expected updated button label: $snapAfterReload")
            assertTrue("Warmed Reload Title" in treeAfterReload, "Expected updated title: $treeAfterReload")
            assertTrue("1" in treeAfterReload, "Expected counter state 1 preserved: $treeAfterReload")
            assertFalse(
                pngAfterWarmup.contentEquals(pngAfterReload),
                "Screenshot must reflect the applied Kotlin edit",
            )

            // 4. Resource edit bypasses Kotlin fast path and performs checkpoint-restart.
            stringsFile.writeText(stringsFile.readText().replace("V1", "V2"))
            val resReload = manager.hotReload(proj, opts)
            assertTrue(resReload.ok, "Resource reload failed: $resReload")
            assertEquals("checkpoint-restart", resReload.reloadedVia)
            assertTrue(resReload.resourceChanged)
            assertFalse(manager.lastHotReloadFastPath, "Resource edit must bypass Kotlin fast path")

            manager.stop(proj)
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
