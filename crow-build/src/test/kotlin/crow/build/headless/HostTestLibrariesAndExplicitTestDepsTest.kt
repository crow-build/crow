package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.android.TestRunner
import crow.build.android.hostTestClasspathProvider
import crow.build.android.hostTestLibraries
import crow.build.resolve.MavenResolver
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Guards against the missing-JUnit worker crash (`NoClassDefFoundError: org/junit/runner/Description`)
 * on projects whose explicit `testDependencies` omit `junit` / `kotlin-test-junit` (such as
 * `crow-ui-test` + `crow-runtime-test` only), using `crow-daemon`'s actual production
 * `runtimeClasspath` rather than Gradle's `testRuntimeClasspath`.
 */
class HostTestLibrariesAndExplicitTestDepsTest {
    private val localRepoUrl: String by lazy {
        File(requireNotNull(System.getProperty("crow.local.repo"))).toURI().toString()
    }
    private val crowVersion: String by lazy {
        requireNotNull(System.getProperty("crow.version"))
    }
    private val compilerPluginJar: File by lazy {
        File(requireNotNull(System.getProperty("crow.plugin.jar")))
    }
    private val daemonRuntimeClasspath: List<File> by lazy {
        requireNotNull(System.getProperty("crow.daemon.runtime.cp")) {
            "Missing crow.daemon.runtime.cp system property"
        }
            .split(File.pathSeparator)
            .filter { it.isNotBlank() }
            .map(::File)
    }

    @Test
    fun daemonRuntimeClasspathSuppliesJunitHamcrestAndKotlinTest() {
        val libs =
            hostTestLibraries(
                existingClasspath = emptyList(),
                hostClasspath = daemonRuntimeClasspath,
            )
        assertTrue(
            libs.any { jarContains(it, "org/junit/runner/Description.class") },
            "Daemon runtime classpath must ship junit:junit for forked headless workers: $libs",
        )
        assertTrue(
            libs.any { jarContains(it, "org/hamcrest/Matcher.class") },
            "Daemon runtime classpath must ship hamcrest: $libs",
        )
        assertTrue(
            libs.any { jarContains(it, "kotlin/test/AssertionsKt.class") },
            "Daemon runtime classpath must ship kotlin-test: $libs",
        )
        assertTrue(
            libs.any { jarContains(it, "kotlin/test/junit/JUnitAsserter.class") },
            "Daemon runtime classpath must ship kotlin-test-junit: $libs",
        )
    }

    @Test
    fun robolectricJunitJarDoesNotMaskRealJunitAndExplicitJunitIsNotDuplicated() {
        val root = Files.createTempDirectory("crow-host-test-libs-").toFile()
        try {
            val robolectricJunit =
                writeStubJar(
                    File(root, "junit-4.18.1.jar"),
                    "org/robolectric/internal/SandboxTestRunner.class",
                )
            val withRobolectricOnly =
                hostTestLibraries(
                    existingClasspath = listOf(robolectricJunit),
                    hostClasspath = daemonRuntimeClasspath,
                )
            assertTrue(
                withRobolectricOnly.any { jarContains(it, "org/junit/runner/Description.class") },
                "org.robolectric:junit must not suppress host junit:junit: $withRobolectricOnly",
            )

            val appJunit =
                writeStubJar(
                    File(root, "junit-4.12.jar"),
                    "org/junit/runner/Description.class",
                )
            val appHamcrest =
                writeStubJar(
                    File(root, "hamcrest-core-1.3.jar"),
                    "org/hamcrest/Matcher.class",
                )
            val existingWithAppJunit = listOf(robolectricJunit, appJunit, appHamcrest)
            val withExplicitJunit =
                hostTestLibraries(
                    existingClasspath = existingWithAppJunit,
                    hostClasspath = daemonRuntimeClasspath,
                )
            val combined = existingWithAppJunit + withExplicitJunit
            val junitJars = combined.filter { jarContains(it, "org/junit/runner/Description.class") }
            assertEquals(
                listOf(appJunit),
                junitJars,
                "An app declaring its own JUnit version must not receive a second JUnit JAR: $junitJars",
            )
            assertFalse(
                withExplicitJunit.any { jarContains(it, "org/hamcrest/Matcher.class") },
                "Host hamcrest must be omitted when existingClasspath already provides it: $withExplicitJunit",
            )
            assertTrue(
                withExplicitJunit.any { jarContains(it, "kotlin/test/AssertionsKt.class") },
                "Host kotlin-test should still be supplied when app only declared junit: $withExplicitJunit",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun explicitTestDependenciesWithoutJunitWorkInSessionPreviewAndCrowTestUsingDaemonRuntimeCp() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-explicit-testdeps-").toFile()
        val proj = File(root, "fixture").apply { mkdirs() }
        val prevProvider = hostTestClasspathProvider
        hostTestClasspathProvider = { daemonRuntimeClasspath }
        val manager = HeadlessSessionManager().apply { hotReloadWarmupEnabled = false }
        try {
            File(proj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "schemaVersion": 1,
                      "name": "explicit-testdeps-fixture",
                      "package": "com.example.explicitdeps",
                      "crow": "$crowVersion",
                      "repositories": ["$localRepoUrl", "mavenCentral", "google"],
                      "android": {
                        "applicationId": "com.example.explicitdeps",
                        "minSdk": 26,
                        "compileSdk": 36,
                        "targetSdk": 36
                      },
                      "dependencies": {
                        "build.crow:crow-ui": "bom"
                      },
                      "testDependencies": {
                        "build.crow:crow-ui-test": "bom",
                        "build.crow:crow-runtime-test": "bom"
                      }
                    }
                    """.trimIndent()
                )
            File(proj, "src/main/kotlin/com/example/explicitdeps/App.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.explicitdeps

                    import crow.runtime.CrowApp
                    import crow.runtime.Preview
                    import crow.runtime.Ui
                    import crow.ui.Text

                    @CrowApp
                    @Ui
                    fun FixtureApp() {
                        Text("Fixture Headless OK")
                    }

                    @Preview
                    @Ui
                    fun FixturePreview() {
                        Text("Fixture Preview OK")
                    }
                    """.trimIndent()
                )
            }
            // Match projects like Raven whose unit-test robolectric.properties pins an older SDK;
            // headless sessions and previews must still use Crow's offline SDK 35 jar.
            File(proj, "src/test/resources/robolectric.properties").apply {
                parentFile.mkdirs()
                writeText("sdk=34\ngraphicsMode=NATIVE\n")
            }
            File(proj, "src/test/kotlin/com/example/explicitdeps/FixtureTests.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.explicitdeps

                    import crow.ui.Text
                    import crow.ui.test.headless
                    import kotlin.test.Test
                    import kotlin.test.assertEquals
                    import kotlin.test.assertNotNull
                    import org.junit.runner.RunWith
                    import org.robolectric.RobolectricTestRunner
                    import org.robolectric.annotation.Config

                    class PlainFixtureTest {
                        @Test
                        fun arithmetic() {
                            assertEquals(4, 2 + 2)
                        }
                    }

                    @RunWith(RobolectricTestRunner::class)
                    @Config(sdk = [35])
                    class HeadlessFixtureTest {
                        @Test
                        fun mountsText() {
                            headless(widthDp = 120, heightDp = 80, density = 1.5f) {
                                Text("Robolectric OK")
                            }.use { app ->
                                app.settle()
                                assertNotNull(app.findOrNull("Robolectric OK"))
                            }
                        }
                    }
                    """.trimIndent()
                )
            }

            val cacheDir = MavenResolver.defaultCacheDir()
            val crowHome = File(root, "crow-home").apply { mkdirs() }

            // 1. Headless session start + snapshot succeeds (previously NoClassDefFoundError: Description).
            val sessionOpts =
                HeadlessSessionOptions(
                    profile = HeadlessDeviceProfile.resolve(device = "phone", density = 1.5f),
                    androidSdkDir = sdkTools.sdkDir,
                    cacheDir = cacheDir,
                    crowHome = crowHome,
                    crowCompilerPluginJar = compilerPluginJar,
                )
            val started = manager.startOrResume(proj, sessionOpts)
            assertTrue(started.ok, "Headless session failed to start: ${started.errorMessage}")
            val snap = manager.semanticSnapshot(proj)
            assertTrue("\"ok\":true" in snap, "Expected ok snapshot: $snap")
            val tree = manager.inspectTree(proj)
            assertTrue("Fixture Headless OK" in tree, "Expected fixture text in tree: $tree")
            manager.stop(proj)

            // 2. crow preview succeeds (previously NoClassDefFoundError: Description).
            val previewOut = File(root, "previews")
            val previewRes =
                PreviewRunner()
                    .run(
                        proj,
                        PreviewRunner.Options(
                            outDir = previewOut,
                            androidSdkDir = sdkTools.sdkDir,
                            cacheDir = cacheDir,
                            crowCompilerPluginJar = compilerPluginJar,
                        ),
                    )
            assertTrue(
                previewRes.ok,
                "PreviewRunner failed: ${previewRes.errorMessage}\n${previewRes.diagnostics}",
            )
            assertEquals(1, previewRes.previews.size)

            // 3. crow test compiles and runs both plain kotlin.test and Robolectric tests.
            val testRes =
                TestRunner()
                    .run(
                        proj,
                        TestRunner.Options(
                            androidSdkDir = sdkTools.sdkDir,
                            cacheDir = cacheDir,
                            crowCompilerPluginJar = compilerPluginJar,
                        ),
                    )
            assertTrue(
                testRes.ok,
                "TestRunner failed: ${testRes.errorMessage}\n${testRes.cases}\n${testRes.diagnostics}",
            )
            assertEquals(2, testRes.passed)
            assertEquals(0, testRes.failed)
        } finally {
            hostTestClasspathProvider = prevProvider
            manager.close()
            root.deleteRecursively()
        }
    }

    private fun jarContains(jar: File, entryPath: String): Boolean {
        if (!jar.isFile || !jar.extension.equals("jar", ignoreCase = true)) return false
        return runCatching { ZipFile(jar).use { it.getEntry(entryPath) != null } }.getOrDefault(false)
    }

    private fun writeStubJar(dest: File, vararg entries: String): File {
        ZipOutputStream(FileOutputStream(dest)).use { zos ->
            for (e in entries) {
                zos.putNextEntry(ZipEntry(e))
                zos.write(byteArrayOf(0))
                zos.closeEntry()
            }
        }
        return dest
    }
}
