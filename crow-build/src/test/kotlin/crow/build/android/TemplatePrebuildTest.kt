package crow.build.android

import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `crow setup --headless` pre-builds each template ([prebuildTemplate]) so the first `crow build`
 * of a new app finds its library DEX cached. Proves it with a fresh DEX cache: after the template
 * is pre-built, a different app from the same template, built with `crow build`'s options, dexes no
 * library jar.
 */
class TemplatePrebuildTest {
    private val localRepoUrl: String by lazy {
        File(requireNotNull(System.getProperty("crow.local.repo"))).toURI().toString()
    }
    private val crowVersion: String by lazy { requireNotNull(System.getProperty("crow.version")) }
    private val compilerPluginJar: File by lazy {
        File(requireNotNull(System.getProperty("crow.plugin.jar")))
    }

    @Test
    fun firstBuildOfANewAppAfterPrebuildDexesNoLibraryJar() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-prebuild-").toFile()
        try {
            val cacheDir = isolatedDexCache(File(root, "cache"))
            val template = scaffold(root, "warm-lens")
            val app = scaffold(root, "tips")

            val pre =
                prebuildTemplate(
                    pipeline = AndroidBuildPipeline(),
                    projectDir = template,
                    cacheDir = cacheDir,
                    androidSdkDir = sdkTools.sdkDir,
                    crowCompilerPluginJar = compilerPluginJar,
                )
            assertTrue(pre.ok, "template pre-build failed: ${pre.errorMessage}")

            val events = ArrayList<BuildProgressEvent>()
            // The daemon's `crow build` (build/android) options, apart from the test's SDK and plugin.
            val first =
                AndroidBuildPipeline()
                    .build(
                        projectDir = app,
                        options =
                            AndroidBuildOptions(
                                cacheDir = cacheDir,
                                androidSdkDir = sdkTools.sdkDir,
                                crowCompilerPluginJar = compilerPluginJar,
                            ),
                        onProgress = { events += it },
                    )
            assertTrue(first.ok, "first build failed: ${first.errorMessage}")
            val dexCache = events.lastOrNull { it.phase == "dex-cache" }
            assertNotNull(dexCache, "no D8 library cache report: ${events.map { it.message }}")
            val (cached, dexed) =
                requireNotNull(DEX_CACHE.find(dexCache.message)) { dexCache.message }
                    .destructured
            assertEquals(0, dexed.toInt(), dexCache.message)
            assertTrue(cached.toInt() > 0, dexCache.message)
        } finally {
            // Unlink first: deleteRecursively follows directory links into the shared cache.
            File(root, "cache").listFiles().orEmpty().forEach { f ->
                if (Files.isSymbolicLink(f.toPath())) Files.delete(f.toPath())
            }
            root.deleteRecursively()
        }
    }

    private fun scaffold(root: File, name: String): File {
        val dir =
            ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = name,
                        designSystem = ProjectScaffolder.DesignSystem.Lens,
                        cwd = root,
                    ),
                    crowVersion = crowVersion,
                )
                .projectDir
        val manifest = File(dir, "crow.jsonc")
        manifest.writeText(
            manifest
                .readText()
                .replaceFirst(
                    "{",
                    "{\n  \"repositories\": [\"$localRepoUrl\", \"https://repo1.maven.org/maven2\", \"https://dl.google.com/dl/android/maven2\"],",
                )
        )
        return dir
    }

    /**
     * A cache directory that shares the default cache's downloads (links to its subdirectories)
     * but starts with no DEX, so the test neither downloads nor sees DEX from earlier builds.
     */
    private fun isolatedDexCache(dir: File): File {
        dir.mkdirs()
        val shared = MavenResolver.defaultCacheDir().apply { mkdirs() }
        for (child in shared.listFiles().orEmpty()) {
            if (child.name in NOT_SHARED || !child.isDirectory) continue
            Files.createSymbolicLink(File(dir, child.name).toPath(), child.toPath())
        }
        return dir
    }

    private companion object {
        val NOT_SHARED = setOf("dex", "ic-classpath-snapshots", "headless-cds", "tmp")
        val DEX_CACHE = Regex("""D8 library cache: (\d+) cached, (\d+) dexed""")
    }
}
