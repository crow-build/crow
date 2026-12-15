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
 * Verifies the background hot-reload K2 JIT warm-up:
 * - Background warm-up completes off the critical path right after a headless session starts.
 * - Warm-up does not mutate app state, semantic tree, or rendered screenshots (pixel-identical PNG).
 * - The first real Kotlin edit applies and preserves live UI state.
 * - Resource edits trigger checkpoint-restart cleanly.
 * - An edit to one file updates other files that inlined its constants.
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

            // 3. First real Kotlin edit applies keeping counter state = 1.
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

            // 4. A resource edit performs checkpoint-restart.
            stringsFile.writeText(stringsFile.readText().replace("V1", "V2"))
            val resReload = manager.hotReload(proj, opts)
            assertTrue(resReload.ok, "Resource reload failed: $resReload")
            assertEquals("checkpoint-restart", resReload.reloadedVia)
            assertTrue(resReload.resourceChanged)

            manager.stop(proj)
        } finally {
            manager.close()
            root.deleteRecursively()
        }
    }

    /**
     * A hot reload that edits only one file must still update every file that inlined something
     * from it: Kotlin copies `const val` values (and `inline` function bodies) into their callers,
     * so recompiling just the edited file would leave the screen showing the old value.
     */
    @Test
    fun editingAConstInAnotherFileUpdatesTheScreenThatInlinesIt() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-reload-const-").toFile()
        val manager = HeadlessSessionManager().apply { hotReloadWarmupEnabled = false }
        try {
            val proj =
                ProjectScaffolder.scaffold(
                        ProjectScaffolder.Request(
                            name = "const-demo",
                            designSystem = ProjectScaffolder.DesignSystem.None,
                            cwd = root,
                        ),
                        crowVersion = crowVersion,
                    )
                    .projectDir
            injectLocalRepo(File(proj, "crow.jsonc"))
            val homeKt =
                File(proj, "src/main/kotlin").walkTopDown().first {
                    it.isFile && it.name == "HomeScreen.kt"
                }
            val pkg = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE).find(homeKt.readText())!!.groupValues[1]
            val greetingKt = File(homeKt.parentFile, "Greeting.kt")
            greetingKt.writeText("package $pkg\n\nconst val GREETING: String = \"Greeting Version One\"\n")
            val home = homeKt.readText()
            check("\"Welcome to Const Demo\"" in home) { "scaffold title changed: $home" }
            homeKt.writeText(home.replace("\"Welcome to Const Demo\"", "GREETING"))

            val opts =
                HeadlessSessionOptions(
                    profile = HeadlessDeviceProfile.resolve(device = "phone", density = 1.5f),
                    androidSdkDir = sdkTools.sdkDir,
                    cacheDir = MavenResolver.defaultCacheDir(),
                    crowHome = File(root, "crow-home").apply { mkdirs() },
                    crowCompilerPluginJar = compilerPluginJar,
                )
            val started = manager.startOrResume(proj, opts)
            assertTrue(started.ok, "Start failed: ${started.errorMessage}")
            assertTrue("Greeting Version One" in manager.inspectTree(proj))

            greetingKt.writeText(greetingKt.readText().replace("Version One", "Version Two"))
            val reload = manager.hotReload(proj, opts)
            assertTrue(reload.ok, "Reload failed: $reload")
            val tree = manager.inspectTree(proj)
            assertTrue("Greeting Version Two" in tree, "Screen still shows the old inlined const: $tree")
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
