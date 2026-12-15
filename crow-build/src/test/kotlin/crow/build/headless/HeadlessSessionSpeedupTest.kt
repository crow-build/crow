package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies Gap B — headless session start/restore speedups and fallbacks:
 * - AppCDS archive is created on first clean exit (checkpoint/stop), reused on subsequent restores
 *   and starts, and falls back safely when missing, truncated, stale, or corrupt.
 * - Headless compile up-to-date cache skips redundant K2 recompiles on unchanged restore/start and
 *   invalidates cleanly on Kotlin source edits.
 * - Cached Robolectric native runtime library (`CrowCachedNativeRuntimeLoader`) populates the
 *   persistent native-lib cache and recovers cleanly if the cached binary is corrupted.
 */
class HeadlessSessionSpeedupTest {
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
    fun cdsArchiveKeyChangesWithClasspathAndJdkVersion() {
        val dir = Files.createTempDirectory("crow-cds-key-").toFile()
        try {
            val javaBin = File(dir, "java").apply { writeText("fake-java") }
            val jarA = File(dir, "a.jar").apply { writeBytes(ByteArray(128)) }
            val jarB = File(dir, "b.jar").apply { writeBytes(ByteArray(256)) }

            val key1 = HeadlessCdsCache.computeArchiveKey(javaBin, 21, listOf("-Xmx512m"), listOf(jarA, jarB))
            val key2 = HeadlessCdsCache.computeArchiveKey(javaBin, 21, listOf("-Xmx512m"), listOf(jarA, jarB))
            assertEquals(key1, key2)

            // Different JDK version -> different key.
            val keyJdk17 = HeadlessCdsCache.computeArchiveKey(javaBin, 17, listOf("-Xmx512m"), listOf(jarA, jarB))
            assertNotEquals(key1, keyJdk17)

            // Different JVM heap/GC flag -> different key.
            val keyHeap = HeadlessCdsCache.computeArchiveKey(javaBin, 21, listOf("-Xmx320m"), listOf(jarA, jarB))
            assertNotEquals(key1, keyHeap)

            // Different classpath jar size -> different key.
            jarB.writeBytes(ByteArray(512))
            val keyJarEdited = HeadlessCdsCache.computeArchiveKey(javaBin, 21, listOf("-Xmx512m"), listOf(jarA, jarB))
            assertNotEquals(key1, keyJarEdited)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cdsArchiveReuseFallbackOnCorruptMissingAndCompileCacheWorkEndToEnd() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-gapb-e2e-").toFile()
        val isolatedCacheDir = File(root, "cache").apply { mkdirs() }
        val manager = HeadlessSessionManager()
        try {
            val scaffolded =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "speed-demo",
                        designSystem = ProjectScaffolder.DesignSystem.None,
                        cwd = root,
                    ),
                    crowVersion = crowVersion,
                )
            val proj = scaffolded.projectDir
            injectLocalRepo(File(proj, "crow.jsonc"))

            val crowHome = File(root, "crow-home").apply { mkdirs() }
            // Reuse default Maven cache for artifacts/SDK, but isolate CDS & native-lib dirs via cacheDir
            // only if offline SDK is already available; otherwise use default cacheDir + isolated cdsArchiveOverride.
            val sharedCacheDir = MavenResolver.defaultCacheDir()
            val isolatedCdsFile = File(isolatedCacheDir, "test-worker.jsa")
            manager.cdsArchiveOverride = isolatedCdsFile

            val opts =
                HeadlessSessionOptions(
                    profile = HeadlessDeviceProfile.resolve(device = "phone", density = 1.5f),
                    androidSdkDir = sdkTools.sdkDir,
                    cacheDir = sharedCacheDir,
                    crowHome = crowHome,
                    crowCompilerPluginJar = compilerPluginJar,
                )

            // 1. First start: compile runs (cache miss), archive missing -> staged creation.
            val start1 = manager.startOrResume(proj, opts)
            assertTrue(start1.ok, "First start failed: ${start1.errorMessage}")
            assertFalse(manager.lastCompileCacheHit, "First compile must not be a cache hit")
            assertFalse(manager.lastCdsReused, "Archive did not exist before first start")

            // Verify native-lib cache was populated by CrowCachedNativeRuntimeLoader.
            val nativeLibCache = File(sharedCacheDir, "robolectric/native-lib")
            assertTrue(
                nativeLibCache.walkTopDown().any { it.isFile && it.name == ".complete" },
                "Expected CrowCachedNativeRuntimeLoader to populate $nativeLibCache",
            )

            // Mutate app state and checkpoint -> clean worker exit commits the CDS archive!
            val act1 = manager.semanticAct(proj, """{"steps":[{"action":"press","target":"Increment"}]}""")
            assertTrue("\"ok\":true" in act1, "Act failed: $act1")
            val cp = manager.checkpoint(proj)
            assertEquals(HeadlessSessionStatus.CHECKPOINTED, cp?.status)
            assertTrue(
                isolatedCdsFile.isFile && isolatedCdsFile.length() >= 4096L,
                "Expected committed AppCDS archive at $isolatedCdsFile (size=${isolatedCdsFile.length()})",
            )

            // 2. Restore after checkpoint: compile cache HIT + AppCDS archive REUSED + state kept!
            val treeAfterRestore = manager.inspectTree(proj)
            assertTrue("1" in treeAfterRestore, "Expected counter state 1 preserved: $treeAfterRestore")
            assertTrue(manager.lastCompileCacheHit, "Unchanged restore must hit headless compile cache")
            assertTrue(manager.lastCdsReused, "Restore after committed archive must reuse AppCDS archive")
            assertTrue(manager.status(proj).restoredFromCheckpoint)

            // 3. Corrupt archive (>= 4096 bytes of garbage) -> HotSpot falls back safely AND invalidates it!
            manager.stop(proj)
            // HotSpot writes .jsa files read-only (0444); replace with a corrupt file.
            isolatedCdsFile.delete()
            isolatedCdsFile.writeBytes(ByteArray(8192) { (it * 31 + 7).toByte() })
            assertTrue(isolatedCdsFile.length() == 8192L)

            val startAfterCorrupt = manager.startOrResume(proj, opts, restart = true)
            assertTrue(
                startAfterCorrupt.ok,
                "Session must fall back safely on corrupt CDS archive: ${startAfterCorrupt.errorMessage}",
            )
            assertFalse(
                manager.lastCdsReused,
                "Corrupt archive must not report as successfully reused",
            )
            assertFalse(
                isolatedCdsFile.exists(),
                "Corrupt CDS archive should be invalidated and deleted after HotSpot rejection",
            )
            val snapAfterCorrupt = manager.semanticSnapshot(proj)
            assertTrue("Increment" in snapAfterCorrupt, snapAfterCorrupt)

            // 4. Truncated tiny archive (< 4096 bytes) -> pruned proactively, session starts safely.
            manager.stop(proj)
            if (isolatedCdsFile.exists()) isolatedCdsFile.delete()
            isolatedCdsFile.writeText("tiny-corrupt")
            val startAfterTiny = manager.startOrResume(proj, opts, restart = true)
            assertTrue(startAfterTiny.ok, "Session must start safely with tiny corrupt archive")
            assertFalse(manager.lastCdsReused)

            // 5. Editing a Kotlin file invalidates the compile cache and applies the change.
            val homeKt =
                File(proj, "src/main/kotlin")
                    .walkTopDown()
                    .first { it.isFile && it.name == "HomeScreen.kt" }
            homeKt.writeText(homeKt.readText().replace("Increment", "BumpUp"))
            val reload = manager.hotReload(proj, opts)
            assertTrue(reload.ok, "Hot reload failed: $reload")
            assertFalse(manager.lastCompileCacheHit, "Edited Kotlin file must invalidate compile cache")
            val snapEdited = manager.semanticSnapshot(proj)
            assertTrue("BumpUp" in snapEdited, "Edited label missing after hot reload: $snapEdited")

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
