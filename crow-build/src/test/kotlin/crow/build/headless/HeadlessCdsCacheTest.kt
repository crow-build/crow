package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies [HeadlessCdsCache] archive keying, HotSpot AppCDS reuse across project-dynamic edits,
 * rejection recovery without re-dump loops, and end-to-end headless session archive reuse.
 */
class HeadlessCdsCacheTest {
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
    fun archiveKeyIgnoresProjectDynamicEntriesButChangesOnStableInputs() {
        val root = Files.createTempDirectory("crow-cds-unit-").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val projDir = File(root, "my-app").apply { mkdirs() }
            val headlessDir = File(projDir, ".crow/build/headless").apply { mkdirs() }
            val sessionBuildDir = File(headlessDir, "session-build").apply { mkdirs() }
            val mainClassesDir = File(sessionBuildDir, "main-classes").apply { mkdirs() }
            val configDir = File(headlessDir, "config").apply { mkdirs() }
            val fallbackConfigDir = File(headlessDir, "fallback-config").apply { mkdirs() }
            val resDir = File(headlessDir, "res").apply { mkdirs() }
            val mainResDir = File(projDir, "src/main/resources").apply { mkdirs() }
            val testResDir = File(projDir, "src/test/resources").apply { mkdirs() }

            val javaBin = File(root, "fake-java").apply { writeText("java-bin") }
            val stableA = File(root, "stable-a.jar").apply { writeBytes(ByteArray(256) { 1 }) }
            val stableB = File(root, "stable-b.jar").apply { writeBytes(ByteArray(512) { 2 }) }
            val rClassesJar = File(resDir, "r-classes.jar").apply { writeBytes(ByteArray(128) { 3 }) }
            File(mainClassesDir, "App.class").writeBytes(ByteArray(64) { 4 })
            File(configDir, "test_config.properties").writeText("v=1\n")
            File(fallbackConfigDir, "robolectric.properties").writeText("sdk=35\n")
            File(mainResDir, "asset.txt").writeText("hello")
            File(testResDir, "robolectric.properties").writeText("graphicsMode=NATIVE\n")

            val classpath =
                listOf(
                    mainClassesDir,
                    mainResDir,
                    testResDir,
                    configDir,
                    fallbackConfigDir,
                    rClassesJar,
                    stableA,
                    stableB,
                )
            val baseFlags = listOf("-Xmx512m", "-XX:TieredStopAtLevel=1", "--add-opens=java.base/java.io=ALL-UNNAMED")

            val plan1 =
                HeadlessCdsCache.prepare(
                    cacheDir = cacheDir,
                    sessionBuildDir = sessionBuildDir,
                    classpath = classpath,
                    projectDirsFingerprint = "fp-1",
                    javaBin = javaBin,
                    baseJvmFlags = baseFlags,
                )
            // Stable jars must come before project-dynamic jars on the worker classpath.
            assertEquals(listOf(stableA, stableB), plan1.jarClasspath.take(2))
            assertTrue(plan1.jarClasspath.size > 2, "Expected trailing project jars: ${plan1.jarClasspath}")

            val directKey1 = HeadlessCdsCache.computeArchiveKey(javaBin, 21, baseFlags, plan1.jarClasspath)

            // Mutate every project-dynamic entry (size, content, mtime, fingerprint) while keeping stable jars identical.
            val futureTime = System.currentTimeMillis() + 60_000L
            File(mainClassesDir, "App.class").apply {
                writeBytes(ByteArray(4096) { 9 })
                setLastModified(futureTime)
            }
            File(mainClassesDir, "NewScreen.class").writeBytes(ByteArray(1024) { 10 })
            File(configDir, "test_config.properties").writeText("v=2-longer-content\n")
            File(fallbackConfigDir, "robolectric.properties").writeText("sdk=35\ngraphicsMode=NATIVE\n")
            File(mainResDir, "asset.txt").writeText("hello-world-edited")
            File(testResDir, "robolectric.properties").writeText("graphicsMode=NATIVE\n# edited\n")
            rClassesJar.apply {
                writeBytes(ByteArray(1024) { 7 })
                setLastModified(futureTime)
            }

            val plan2 =
                HeadlessCdsCache.prepare(
                    cacheDir = cacheDir,
                    sessionBuildDir = sessionBuildDir,
                    classpath = classpath,
                    projectDirsFingerprint = "fp-2",
                    javaBin = javaBin,
                    baseJvmFlags = baseFlags,
                )
            assertEquals(
                plan1.archiveFile,
                plan2.archiveFile,
                "Editing only project-dynamic entries must keep the same AppCDS archive file",
            )
            val directKey2 = HeadlessCdsCache.computeArchiveKey(javaBin, 21, baseFlags, plan2.jarClasspath)
            assertEquals(
                directKey1,
                directKey2,
                "computeArchiveKey must ignore project-dynamic jars",
            )

            // Changing a stable jar must change the archive key and file.
            stableB.writeBytes(ByteArray(2048) { 5 })
            stableB.setLastModified(futureTime)
            val planStableEdited =
                HeadlessCdsCache.prepare(
                    cacheDir = cacheDir,
                    sessionBuildDir = sessionBuildDir,
                    classpath = classpath,
                    projectDirsFingerprint = "fp-2",
                    javaBin = javaBin,
                    baseJvmFlags = baseFlags,
                )
            assertNotEquals(
                plan1.archiveFile,
                planStableEdited.archiveFile,
                "Changing a stable jar must change the AppCDS archive file",
            )

            // Changing JDK version must change the key.
            val keyJdk17 = HeadlessCdsCache.computeArchiveKey(javaBin, 17, baseFlags, plan2.jarClasspath)
            val keyJdk21 = HeadlessCdsCache.computeArchiveKey(javaBin, 21, baseFlags, plan2.jarClasspath)
            assertNotEquals(keyJdk17, keyJdk21, "Changing JDK feature version must change archive key")

            // Changing a CDS-relevant JVM flag must change the key.
            val keyDiffHeap =
                HeadlessCdsCache.computeArchiveKey(
                    javaBin,
                    21,
                    listOf("-Xmx320m", "-XX:TieredStopAtLevel=1", "--add-opens=java.base/java.io=ALL-UNNAMED"),
                    plan2.jarClasspath,
                )
            assertNotEquals(keyJdk21, keyDiffHeap, "Changing -Xmx must change archive key")

            val keyNoTiered =
                HeadlessCdsCache.computeArchiveKey(
                    javaBin,
                    21,
                    listOf("-Xmx512m", "--add-opens=java.base/java.io=ALL-UNNAMED"),
                    plan2.jarClasspath,
                )
            assertNotEquals(keyJdk21, keyNoTiered, "Changing -XX: flag must change archive key")

            // Non-CDS-relevant system property flags should not invalidate the key.
            val keyWithProp =
                HeadlessCdsCache.computeArchiveKey(
                    javaBin,
                    21,
                    baseFlags + "-Dcrow.unrelated=1",
                    plan2.jarClasspath,
                )
            assertEquals(keyJdk21, keyWithProp, "Non-CDS -D flags must not change archive key")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun forkedJvmReusesArchiveWhenTrailingProjectJarChanges() {
        val javaBin = resolveCurrentJavaBin()
        val javacBin = resolveCurrentJavacBin()
        val root = Files.createTempDirectory("crow-cds-jvm-").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val cdsDir = HeadlessCdsCache.cdsDir(cacheDir)
            val sessionBuildDir = File(root, "app/.crow/build/headless/session-build").apply { mkdirs() }
            val mainClassesDir = File(sessionBuildDir, "main-classes").apply { mkdirs() }

            // Compile StableMain into a stable jar; it loads ProjPayload via URLClassLoader
            // (mirroring Robolectric's SandboxClassLoader) and reads a resource from AppCL.
            val stableJar = compileToJar(
                javacBin = javacBin,
                workDir = File(root, "stable-build"),
                sourceName = "StableMain.java",
                sourceCode =
                    """
                    import java.io.File;
                    import java.io.InputStream;
                    import java.net.URL;
                    import java.net.URLClassLoader;
                    public class StableMain {
                        public static void main(String[] args) throws Exception {
                            try (InputStream is = StableMain.class.getClassLoader().getResourceAsStream("proj.properties")) {
                                String res = is == null ? "null" : new String(is.readAllBytes()).trim();
                                System.out.println("RES=" + res);
                            }
                            File projJar = new File(args[0]);
                            try (URLClassLoader cl = new URLClassLoader(new URL[]{projJar.toURI().toURL()}, null)) {
                                Class<?> c = cl.loadClass("ProjPayload");
                                System.out.println("PAYLOAD=" + c.getField("VALUE").get(null));
                            }
                        }
                    }
                    """.trimIndent(),
                outJar = File(root, "stable-worker.jar"),
            )

            // v1 of project classes + resource.
            compileJavaToDir(
                javacBin = javacBin,
                workDir = File(root, "proj-v1"),
                sourceName = "ProjPayload.java",
                sourceCode = """public class ProjPayload { public static final String VALUE = "v1"; }""",
                outDir = mainClassesDir,
            )
            File(mainClassesDir, "proj.properties").writeText("version=1\n")

            val classpath = listOf(mainClassesDir, stableJar)
            val baseFlags = listOf("-Xmx256m", "-XX:TieredStopAtLevel=1")

            // 1. First start: no archive yet -> dump to staging path, commit on clean exit.
            val plan1 =
                HeadlessCdsCache.prepare(
                    cacheDir = cacheDir,
                    sessionBuildDir = sessionBuildDir,
                    classpath = classpath,
                    projectDirsFingerprint = "fp-v1",
                    javaBin = javaBin,
                    baseJvmFlags = baseFlags,
                )
            assertFalse(plan1.reusingArchive, "First start must not report reusing archive")
            assertNotNull(plan1.stagingArchiveFile, "First start must schedule staging archive")
            val projJar1 = plan1.jarClasspath.last()
            assertTrue(projJar1.name.startsWith("proj-"), "Expected trailing packed project jar: ${plan1.jarClasspath}")
            val projJar1Size = projJar1.length()
            val projJar1Mtime = projJar1.lastModified()

            val run1 = runForkedJava(javaBin, baseFlags, plan1.jvmFlags, plan1.jarClasspath, listOf("StableMain", projJar1.absolutePath))
            assertEquals(0, run1.exitCode, "Dump run failed:\n${run1.output}")
            assertTrue("PAYLOAD=v1" in run1.output, "Expected v1 payload:\n${run1.output}")
            assertTrue("RES=version=1" in run1.output, "Expected v1 resource:\n${run1.output}")

            HeadlessCdsCache.commitStagingArchive(plan1.stagingArchiveFile, plan1.archiveFile)
            assertTrue(plan1.archiveFile.isFile, "Archive should be committed at ${plan1.archiveFile}")
            assertEquals(1, listJsaFiles(cdsDir).size, "Expected exactly 1 .jsa after initial dump")

            // 2. Edit project classes & resources so trailing project jar changes both size and mtime.
            Thread.sleep(1100L)
            compileJavaToDir(
                javacBin = javacBin,
                workDir = File(root, "proj-v2"),
                sourceName = "ProjPayload.java",
                sourceCode =
                    """
                    public class ProjPayload {
                        public static final String VALUE = "v2_edited_with_extra_bytes_for_size_change";
                        public static final int EXTRA_FIELD = 123456;
                        public static String helper() { return VALUE + EXTRA_FIELD; }
                    }
                    """.trimIndent(),
                outDir = mainClassesDir,
            )
            File(mainClassesDir, "proj.properties").writeText("version=2_edited_longer\n")

            val plan2 =
                HeadlessCdsCache.prepare(
                    cacheDir = cacheDir,
                    sessionBuildDir = sessionBuildDir,
                    classpath = classpath,
                    projectDirsFingerprint = "fp-v2",
                    javaBin = javaBin,
                    baseJvmFlags = baseFlags,
                )
            assertTrue(plan2.reusingArchive, "Start after project edit must reuse existing AppCDS archive")
            assertNull(plan2.stagingArchiveFile, "Reusing start must not stage a new archive")
            assertEquals(plan1.archiveFile, plan2.archiveFile, "Archive path must remain identical after project edit")
            val projJar2 = plan2.jarClasspath.last()
            assertNotEquals(projJar1Size, projJar2.length(), "Expected trailing project jar size to change after edit")
            assertNotEquals(projJar1Mtime, projJar2.lastModified(), "Expected trailing project jar mtime to change after edit")

            // Fork with verbose CDS + class+load logs to prove HotSpot actually maps the archive
            // and loads StableMain from shared objects file with zero warnings/mismatches.
            val verboseFlags =
                plan2.jvmFlags.map { flag ->
                    if (flag == "-Xlog:cds=warning") "-Xlog:cds=info,class+load=info" else flag
                }
            val run2 = runForkedJava(javaBin, baseFlags, verboseFlags, plan2.jarClasspath, listOf("StableMain", projJar2.absolutePath))
            assertEquals(0, run2.exitCode, "Reuse run 2 failed:\n${run2.output}")
            assertTrue("PAYLOAD=v2_edited_with_extra_bytes_for_size_change" in run2.output, "Expected v2 payload:\n${run2.output}")
            assertTrue("RES=version=2_edited_longer" in run2.output, "Expected v2 resource:\n${run2.output}")
            assertTrue(
                "Mapped dynamic region" in run2.output,
                "Expected HotSpot to map dynamic CDS region:\n${run2.output}",
            )
            assertTrue(
                run2.output.lineSequence().any { "StableMain" in it && "shared objects file" in it },
                "Expected StableMain to load from shared objects file:\n${run2.output}",
            )
            assertFalse("Unable to use shared archive" in run2.output, "Unexpected CDS rejection:\n${run2.output}")
            assertFalse("Shared class paths mismatch" in run2.output, "Unexpected path mismatch:\n${run2.output}")
            assertFalse(
                "A jar file is not the one used while building the shared archive file" in run2.output,
                "Unexpected jar mismatch:\n${run2.output}",
            )
            assertFalse(
                HeadlessCdsCache.invalidateIfRejected(plan2.archiveFile, run2.output),
                "Healthy reuse output must not invalidate the archive",
            )
            assertEquals(listOf(plan1.archiveFile), listJsaFiles(cdsDir), "No new .jsa should be created after edit")

            // 3. Edit a second time and start again: still reuses the same single .jsa.
            Thread.sleep(1100L)
            compileJavaToDir(
                javacBin = javacBin,
                workDir = File(root, "proj-v3"),
                sourceName = "ProjPayload.java",
                sourceCode = """public class ProjPayload { public static final String VALUE = "v3_third_edit"; }""",
                outDir = mainClassesDir,
            )
            val plan3 =
                HeadlessCdsCache.prepare(
                    cacheDir = cacheDir,
                    sessionBuildDir = sessionBuildDir,
                    classpath = classpath,
                    projectDirsFingerprint = "fp-v3",
                    javaBin = javaBin,
                    baseJvmFlags = baseFlags,
                )
            assertTrue(plan3.reusingArchive)
            assertNull(plan3.stagingArchiveFile)
            assertEquals(plan1.archiveFile, plan3.archiveFile)
            val run3 = runForkedJava(javaBin, baseFlags, plan3.jvmFlags, plan3.jarClasspath, listOf("StableMain", plan3.jarClasspath.last().absolutePath))
            assertEquals(0, run3.exitCode, "Reuse run 3 failed:\n${run3.output}")
            assertTrue("PAYLOAD=v3_third_edit" in run3.output, run3.output)
            assertFalse(HeadlessCdsCache.invalidateIfRejected(plan3.archiveFile, run3.output))
            assertEquals(listOf(plan1.archiveFile), listJsaFiles(cdsDir), "Second start after edit must create no new .jsa")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectedArchivePrunesCreatesOnceAndReusesWithoutLoop() {
        val javaBin = resolveCurrentJavaBin()
        val javacBin = resolveCurrentJavacBin()
        val root = Files.createTempDirectory("crow-cds-reject-").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val cdsDir = HeadlessCdsCache.cdsDir(cacheDir)
            val sessionBuildDir = File(root, "app/.crow/build/headless/session-build").apply { mkdirs() }

            val stableJar =
                compileToJar(
                    javacBin = javacBin,
                    workDir = File(root, "stable-v1"),
                    sourceName = "StableApp.java",
                    sourceCode = """public class StableApp { public static void main(String[] a) { System.out.println("STABLE=v1"); } }""",
                    outJar = File(root, "stable.jar"),
                )
            val otherJar =
                compileToJar(
                    javacBin = javacBin,
                    workDir = File(root, "other-v1"),
                    sourceName = "StableApp.java",
                    sourceCode = """public class StableApp { public static void main(String[] a) { System.out.println("OTHER=v1"); } }""",
                    outJar = File(root, "other.jar"),
                )
            val baseFlags = listOf("-Xmx256m", "-XX:TieredStopAtLevel=1")

            // Dump a real dynamic archive for `other.jar` and plant it at `stable.jar`'s canonical archive path
            // so it has a valid CDS header but HotSpot rejects it on classpath mismatch.
            val otherPlan =
                HeadlessCdsCache.prepare(
                    cacheDir = cacheDir,
                    sessionBuildDir = sessionBuildDir,
                    classpath = listOf(otherJar),
                    projectDirsFingerprint = "fp",
                    javaBin = javaBin,
                    baseJvmFlags = baseFlags,
                )
            val otherRun = runForkedJava(javaBin, baseFlags, otherPlan.jvmFlags, otherPlan.jarClasspath, listOf("StableApp"))
            assertEquals(0, otherRun.exitCode, otherRun.output)
            val staleArchive = assertNotNull(otherPlan.stagingArchiveFile)
            assertTrue(staleArchive.isFile && staleArchive.length() >= 4096L)

            val initialPlan =
                HeadlessCdsCache.prepare(
                    cacheDir = cacheDir,
                    sessionBuildDir = sessionBuildDir,
                    classpath = listOf(stableJar),
                    projectDirsFingerprint = "fp",
                    javaBin = javaBin,
                    baseJvmFlags = baseFlags,
                )
            HeadlessCdsCache.commitStagingArchive(staleArchive, initialPlan.archiveFile)
            assertTrue(initialPlan.archiveFile.isFile)

            // 1. Start with the mismatched archive: HotSpot falls back (-Xshare:auto) and logs rejection -> invalidated & deleted.
            val rejectedPlan =
                HeadlessCdsCache.prepare(
                    cacheDir = cacheDir,
                    sessionBuildDir = sessionBuildDir,
                    classpath = listOf(stableJar),
                    projectDirsFingerprint = "fp",
                    javaBin = javaBin,
                    baseJvmFlags = baseFlags,
                )
            assertTrue(rejectedPlan.reusingArchive, "Valid-header archive should be attempted first")
            assertNull(rejectedPlan.stagingArchiveFile)
            val rejectedRun = runForkedJava(javaBin, baseFlags, rejectedPlan.jvmFlags, rejectedPlan.jarClasspath, listOf("StableApp"))
            assertEquals(0, rejectedRun.exitCode, "Worker must still succeed via -Xshare:auto fallback:\n${rejectedRun.output}")
            assertTrue("STABLE=v1" in rejectedRun.output, rejectedRun.output)
            assertTrue(
                HeadlessCdsCache.invalidateIfRejected(rejectedPlan.archiveFile, rejectedRun.output),
                "HotSpot rejection warning must trigger invalidation:\n${rejectedRun.output}",
            )
            assertFalse(rejectedPlan.archiveFile.exists(), "Rejected archive must be pruned")

            // 2. Next start creates ONE fresh archive cleanly.
            val recreatePlan =
                HeadlessCdsCache.prepare(
                    cacheDir = cacheDir,
                    sessionBuildDir = sessionBuildDir,
                    classpath = listOf(stableJar),
                    projectDirsFingerprint = "fp",
                    javaBin = javaBin,
                    baseJvmFlags = baseFlags,
                )
            assertFalse(recreatePlan.reusingArchive)
            assertNotNull(recreatePlan.stagingArchiveFile)
            assertEquals(rejectedPlan.archiveFile, recreatePlan.archiveFile)
            val recreateRun = runForkedJava(javaBin, baseFlags, recreatePlan.jvmFlags, recreatePlan.jarClasspath, listOf("StableApp"))
            assertEquals(0, recreateRun.exitCode, recreateRun.output)
            HeadlessCdsCache.commitStagingArchive(recreatePlan.stagingArchiveFile, recreatePlan.archiveFile)
            assertEquals(listOf(recreatePlan.archiveFile), listJsaFiles(cdsDir))

            // 3. Subsequent start reuses the recreated archive cleanly (no re-dump loop).
            val reusePlan =
                HeadlessCdsCache.prepare(
                    cacheDir = cacheDir,
                    sessionBuildDir = sessionBuildDir,
                    classpath = listOf(stableJar),
                    projectDirsFingerprint = "fp",
                    javaBin = javaBin,
                    baseJvmFlags = baseFlags,
                )
            assertTrue(reusePlan.reusingArchive)
            assertNull(reusePlan.stagingArchiveFile)
            val verboseReuseFlags =
                reusePlan.jvmFlags.map { if (it == "-Xlog:cds=warning") "-Xlog:cds=info,class+load=info" else it }
            val reuseRun = runForkedJava(javaBin, baseFlags, verboseReuseFlags, reusePlan.jarClasspath, listOf("StableApp"))
            assertEquals(0, reuseRun.exitCode, reuseRun.output)
            assertTrue(
                reuseRun.output.lineSequence().any { "StableApp" in it && "shared objects file" in it },
                "Recreated archive should load StableApp from shared objects file:\n${reuseRun.output}",
            )
            assertFalse(HeadlessCdsCache.invalidateIfRejected(reusePlan.archiveFile, reuseRun.output))
            assertTrue(reusePlan.archiveFile.isFile, "Healthy recreated archive must not be deleted")
            assertEquals(listOf(reusePlan.archiveFile), listJsaFiles(cdsDir))

            // 4. Verify MAX_ARCHIVES pruning keeps at most 4 archives on commit (and keeps the newly committed one).
            val baseTime = System.currentTimeMillis() - 60_000L
            for (i in 1..6) {
                val staging = File(cdsDir, "staging-$i.tmp").apply { writeBytes(ByteArray(8192) { i.toByte() }) }
                val target = File(cdsDir, "worker-prune-$i.jsa")
                HeadlessCdsCache.commitStagingArchive(staging, target)
                target.setLastModified(baseTime + i * 2_000L)
            }
            val remaining = listJsaFiles(cdsDir)
            assertEquals(4, remaining.size, "Expected pruning to MAX_ARCHIVES=4, found $remaining")
            assertTrue(File(cdsDir, "worker-prune-6.jsa") in remaining, "Newest committed archive must be kept")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun headlessSessionReusesSameCdsArchiveAcrossKotlinEditAndRestore() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-cds-session-reuse-").toFile()
        val sharedCacheDir = MavenResolver.defaultCacheDir()
        val manager = HeadlessSessionManager().apply { hotReloadWarmupEnabled = false }
        try {
            val scaffolded =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "cds-reuse-demo",
                        designSystem = ProjectScaffolder.DesignSystem.None,
                        cwd = root,
                    ),
                    crowVersion = crowVersion,
                )
            val proj = scaffolded.projectDir
            injectLocalRepo(File(proj, "crow.jsonc"))

            val opts =
                HeadlessSessionOptions(
                    profile = HeadlessDeviceProfile.resolve(device = "phone", density = 1.5f),
                    androidSdkDir = sdkTools.sdkDir,
                    cacheDir = sharedCacheDir,
                    crowHome = File(root, "crow-home").apply { mkdirs() },
                    crowCompilerPluginJar = compilerPluginJar,
                )

            // 1. Start + checkpoint ensures the canonical AppCDS archive for this stable classpath exists.
            val start1 = manager.startOrResume(proj, opts)
            assertTrue(start1.ok, "Initial start failed: ${start1.errorMessage}")
            val cp1 = manager.checkpoint(proj)
            assertEquals(HeadlessSessionStatus.CHECKPOINTED, cp1?.status)
            val archive1 = assertNotNull(manager.lastCdsArchiveFile)
            assertTrue(archive1.isFile && archive1.length() >= 4096L, "Expected committed archive at $archive1")

            // 2. Edit a Kotlin source file so main-classes / proj-0-main-classes.jar changes size and mtime.
            Thread.sleep(1100L)
            val homeKt =
                File(proj, "src/main/kotlin").walkTopDown().first { it.isFile && it.name == "HomeScreen.kt" }
            homeKt.writeText(homeKt.readText().replace("Increment", "EditedButtonLabelForCdsReuse"))

            // 3. Restore after the edit: must compile the edit AND reuse the exact same AppCDS archive!
            val treeAfterEdit = manager.inspectTree(proj)
            assertTrue("EditedButtonLabelForCdsReuse" in treeAfterEdit, "Edited label missing:\n$treeAfterEdit")
            assertTrue(manager.lastCdsReused, "Restore after Kotlin edit must reuse the existing AppCDS archive")
            assertEquals(archive1, manager.lastCdsArchiveFile, "Archive file path must stay unchanged after edit")
            assertTrue(archive1.isFile, "Reused AppCDS archive must remain intact after restore")

            // 4. Checkpoint again and restore after a second edit: still reuses the exact same archive.
            val cp2 = manager.checkpoint(proj)
            assertEquals(HeadlessSessionStatus.CHECKPOINTED, cp2?.status)
            Thread.sleep(1100L)
            homeKt.writeText(homeKt.readText().replace("EditedButtonLabelForCdsReuse", "SecondEditLabel"))
            val treeAfterSecondEdit = manager.inspectTree(proj)
            assertTrue("SecondEditLabel" in treeAfterSecondEdit, "Second edit label missing:\n$treeAfterSecondEdit")
            assertTrue(manager.lastCdsReused, "Second restore after Kotlin edit must still reuse AppCDS archive")
            assertEquals(archive1, manager.lastCdsArchiveFile, "Archive file path must stay unchanged after second edit")

            manager.stop(proj)
        } finally {
            manager.close()
            root.deleteRecursively()
        }
    }

    private data class ProcessOutcome(val exitCode: Int, val output: String)

    private fun runForkedJava(
        javaBin: File,
        baseFlags: List<String>,
        cdsFlags: List<String>,
        classpath: List<File>,
        mainArgs: List<String>,
    ): ProcessOutcome {
        val cmd =
            buildList {
                add(javaBin.absolutePath)
                addAll(baseFlags)
                addAll(cdsFlags)
                add("-cp")
                add(classpath.joinToString(File.pathSeparator) { it.absolutePath })
                addAll(mainArgs)
            }
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        val rc = proc.waitFor()
        return ProcessOutcome(rc, out)
    }

    private fun compileJavaToDir(
        javacBin: File,
        workDir: File,
        sourceName: String,
        sourceCode: String,
        outDir: File,
    ) {
        workDir.mkdirs()
        outDir.mkdirs()
        val srcFile = File(workDir, sourceName).apply { writeText(sourceCode) }
        val proc =
            ProcessBuilder(javacBin.absolutePath, "-d", outDir.absolutePath, srcFile.absolutePath)
                .redirectErrorStream(true)
                .start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), "javac failed for $sourceName:\n$out")
    }

    private fun compileToJar(
        javacBin: File,
        workDir: File,
        sourceName: String,
        sourceCode: String,
        outJar: File,
    ): File {
        val classesDir = File(workDir, "classes").apply { mkdirs() }
        compileJavaToDir(javacBin, workDir, sourceName, sourceCode, classesDir)
        ZipOutputStream(outJar.outputStream().buffered()).use { zos ->
            zos.setMethod(ZipOutputStream.STORED)
            classesDir.walkTopDown().filter { it.isFile }.sortedBy { it.canonicalPath }.forEach { f ->
                val rel = f.relativeTo(classesDir).path.replace(File.separatorChar, '/')
                val bytes = f.readBytes()
                val crc = CRC32().apply { update(bytes) }.value
                zos.putNextEntry(
                    ZipEntry(rel).apply {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        compressedSize = bytes.size.toLong()
                        this.crc = crc
                        time = 0L
                    }
                )
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return outJar
    }

    private fun resolveCurrentJavaBin(): File {
        val home = System.getProperty("java.home")
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val bin = File(home, if (isWin) "bin/java.exe" else "bin/java")
        assertTrue(bin.isFile, "Expected java executable at $bin")
        return bin
    }

    private fun resolveCurrentJavacBin(): File {
        val home = System.getProperty("java.home")
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val bin = File(home, if (isWin) "bin/javac.exe" else "bin/javac")
        assertTrue(bin.isFile, "Expected javac executable at $bin")
        return bin
    }

    private fun listJsaFiles(dir: File): List<File> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".jsa") }?.sortedBy { it.name }.orEmpty()

    private fun injectLocalRepo(crowJsonc: File) {
        val text = crowJsonc.readText()
        if ("repositories" in text) return
        crowJsonc.writeText(
            text.replaceFirst(
                "{",
                "{\n  \"repositories\": [\"$localRepoUrl\", \"https://repo1.maven.org/maven2\", \"https://dl.google.com/dl/android/maven2\"],",
            )
        )
    }
}
