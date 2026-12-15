package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Crow's coroutine-facing APIs must work inside a headless session. `crow.signals` and its
 * dependents expose kotlinx-coroutines types, and Robolectric loads kotlinx-coroutines inside its
 * sandbox, so Crow's libraries must load there too: loaded outside, they would see a different
 * `Dispatchers` class than the app and fail to link.
 */
class HeadlessSandboxLoadingTest {
    private val localRepoUrl: String by lazy {
        File(requireNotNull(System.getProperty("crow.local.repo"))).toURI().toString()
    }
    private val crowVersion: String by lazy { requireNotNull(System.getProperty("crow.version")) }
    private val compilerPluginJar: File by lazy {
        File(requireNotNull(System.getProperty("crow.plugin.jar")))
    }

    @Test
    fun appUsingCrowDispatcherRendersInHeadlessSession() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-sandbox-loading-").toFile()
        val manager = HeadlessSessionManager().apply { hotReloadWarmupEnabled = false }
        try {
            val proj =
                ProjectScaffolder.scaffold(
                        ProjectScaffolder.Request(
                            name = "dispatch-demo",
                            designSystem = ProjectScaffolder.DesignSystem.None,
                            cwd = root,
                        ),
                        crowVersion = crowVersion,
                    )
                    .projectDir
            val jsonc = File(proj, "crow.jsonc")
            jsonc.writeText(
                jsonc.readText().replaceFirst(
                    "{",
                    "{\n  \"repositories\": [\"$localRepoUrl\", \"https://repo1.maven.org/maven2\", \"https://dl.google.com/dl/android/maven2\"],",
                )
            )
            val homeKt =
                File(proj, "src/main/kotlin").walkTopDown().first {
                    it.isFile && it.name == "HomeScreen.kt"
                }
            val home = homeKt.readText()
            check("\"Welcome to Dispatch Demo\"" in home) { "scaffold title changed: $home" }
            val withImports =
                home.replaceFirst(
                    Regex("""(package\s+[\w.]+\s*\n)"""),
                    "$1\nimport crow.signals.Crow\nimport kotlinx.coroutines.Dispatchers\n",
                )
            homeKt.writeText(
                withImports.replace(
                    "\"Welcome to Dispatch Demo\"",
                    "\"Dispatcher \" + Dispatchers.Crow.javaClass.simpleName.isNotEmpty()",
                )
            )

            val opts =
                HeadlessSessionOptions(
                    profile = HeadlessDeviceProfile.resolve(device = "phone", density = 1.5f),
                    androidSdkDir = sdkTools.sdkDir,
                    cacheDir = MavenResolver.defaultCacheDir(),
                    crowHome = File(root, "crow-home").apply { mkdirs() },
                    crowCompilerPluginJar = compilerPluginJar,
                )
            val started = manager.startOrResume(proj, opts)
            assertTrue(started.ok, "Start failed: ${started.errorMessage}\n${started.diagnostics}")
            val tree = manager.inspectTree(proj)
            assertTrue("Dispatcher true" in tree, "App didn't render with Dispatchers.Crow: $tree")
            manager.stop(proj)
        } finally {
            manager.close()
            root.deleteRecursively()
        }
    }
}
