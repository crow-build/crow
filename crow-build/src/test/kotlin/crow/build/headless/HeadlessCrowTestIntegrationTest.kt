package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.android.TestRunner
import crow.build.resolve.CrowLock
import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end integration tests for Robolectric headless UI testing under `crow test`
 * (`DX-TESTING-0.1.1.md §2.5`).
 */
class HeadlessCrowTestIntegrationTest {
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
    fun robolectricHeadlessUiTestRendersValidPngViaCrowTest() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-hl-test-png-").toFile()
        try {
            val outPng = File(root, "rendered.png")
            val proj = File(root, "app").apply { mkdirs() }
            File(proj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "schemaVersion": 1,
                      "name": "hl-ui-test",
                      "package": "com.example.hlui",
                      "crow": "$crowVersion",
                      "repositories": ["$localRepoUrl", "mavenCentral", "google"],
                      "android": {
                        "applicationId": "com.example.hlui",
                        "minSdk": 26,
                        "compileSdk": 36,
                        "targetSdk": 36
                      },
                      "dependencies": {
                        "build.crow:crow-ui": "bom"
                      },
                      "testDependencies": {
                        "build.crow:crow-ui-test": "bom"
                      }
                    }
                    """
                        .trimIndent()
                )
            File(proj, "src/test/kotlin/com/example/hlui/UiSmokeTest.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.hlui

                    import crow.ui.Box
                    import crow.ui.Column
                    import crow.ui.Modifier
                    import crow.ui.Text
                    import crow.ui.background
                    import crow.ui.dp
                    import crow.ui.fillMaxSize
                    import crow.ui.padding
                    import crow.ui.size
                    import crow.ui.test.headless
                    import java.io.File
                    import org.junit.Assert.assertNotNull
                    import org.junit.Assert.assertTrue
                    import org.junit.Test
                    import org.junit.runner.RunWith
                    import org.robolectric.RobolectricTestRunner

                    @RunWith(RobolectricTestRunner::class)
                    class UiSmokeTest {
                        @Test
                        fun rendersTextAndColorBoxToPng() {
                            val out = File(${quoteKt(outPng.absolutePath)})
                            headless(widthDp = 120, heightDp = 80, density = 2f) {
                                Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(8.dp)) {
                                    Box(Modifier.size(24.dp).background(0xFFD53A47.toInt()))
                                    Text("Hi")
                                }
                            }.use { app ->
                                app.settle()
                                assertNotNull(app.findOrNull("Hi"))
                                app.png(out)
                                assertTrue(out.isFile && out.length() > 100)
                            }
                        }
                    }
                    """
                        .trimIndent()
                )
            }

            val runner = TestRunner()
            val result =
                runner.run(
                    proj,
                    TestRunner.Options(
                        androidSdkDir = sdkTools.sdkDir,
                        cacheDir = MavenResolver.defaultCacheDir(),
                        crowCompilerPluginJar = compilerPluginJar,
                    ),
                )

            assertTrue(
                result.ok,
                "Expected Robolectric test under crow test to pass: ${result.errorMessage}\n${result.cases}\n${result.diagnostics}",
            )
            assertEquals(1, result.passed)
            assertEquals(0, result.failed)
            assertTrue(outPng.isFile, "Expected PNG file to exist: $outPng")
            val img = ImageIO.read(outPng)
            assertNotNull(img, "PNG must decode cleanly")
            assertEquals(240, img.width)
            assertEquals(160, img.height)
            // Pixel inside the red box (at 8dp..32dp -> 16px..64px) should be red.
            val redPixel = img.getRGB(30, 30) and 0x00FFFFFF
            assertEquals(0xD53A47, redPixel, "Expected rendered red box pixel, got 0x${redPixel.toString(16)}")

            // Verify crow.lock locked test dependencies and --locked passes without network.
            val lockFile = File(proj, CrowLock.FILENAME)
            assertTrue(lockFile.isFile, "Expected crow.lock to be written")
            val lockedResult =
                runner.run(
                    proj,
                    TestRunner.Options(
                        locked = true,
                        androidSdkDir = sdkTools.sdkDir,
                        cacheDir = MavenResolver.defaultCacheDir(),
                        crowCompilerPluginJar = compilerPluginJar,
                    ),
                )
            assertTrue(
                lockedResult.ok,
                "Expected --locked repeat run to succeed: ${lockedResult.errorMessage}",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun mixedSuiteRunsBothPlainAndRobolectricWhilePlainOnlyNeverSpawnsWorker() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-hl-mixed-").toFile()
        try {
            // 1. Plain-JVM-only project must NEVER spawn HeadlessWorker.
            val plainProj = File(root, "plain").apply { mkdirs() }
            File(plainProj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "schemaVersion": 1,
                      "name": "plain-only",
                      "package": "com.example.plain",
                      "crow": "$crowVersion",
                      "repositories": ["$localRepoUrl", "mavenCentral", "google"],
                      "dependencies": {}
                    }
                    """
                        .trimIndent()
                )
            File(plainProj, "src/test/kotlin/com/example/plain/MathTest.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.plain

                    import kotlin.test.Test
                    import kotlin.test.assertEquals

                    class MathTest {
                        @Test
                        fun adds() {
                            assertEquals(4, 2 + 2)
                        }
                    }
                    """
                        .trimIndent()
                )
            }

            val plainRunner = TestRunner()
            val plainRes =
                plainRunner.run(
                    plainProj,
                    TestRunner.Options(
                        androidSdkDir = sdkTools.sdkDir,
                        cacheDir = MavenResolver.defaultCacheDir(),
                        crowCompilerPluginJar = compilerPluginJar,
                    ),
                )
            assertTrue(plainRes.ok, "Plain test should pass: ${plainRes.errorMessage}")
            assertEquals(1, plainRes.passed)
            assertEquals(
                0,
                plainRunner.headlessWorkerSpawns,
                "Plain-JVM-only suite must NEVER spawn HeadlessWorker",
            )

            // 2. Mixed project (1 plain JVM + 1 Robolectric + 1 ignored Robolectric) reports all.
            val mixedProj = File(root, "mixed").apply { mkdirs() }
            File(mixedProj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "schemaVersion": 1,
                      "name": "mixed-suite",
                      "package": "com.example.mixed",
                      "crow": "$crowVersion",
                      "repositories": ["$localRepoUrl", "mavenCentral", "google"],
                      "android": {
                        "applicationId": "com.example.mixed",
                        "minSdk": 26,
                        "compileSdk": 36,
                        "targetSdk": 36
                      },
                      "dependencies": {
                        "build.crow:crow-ui": "bom"
                      },
                      "testDependencies": {
                        "build.crow:crow-ui-test": "bom"
                      }
                    }
                    """
                        .trimIndent()
                )
            File(mixedProj, "src/test/kotlin/com/example/mixed/PlainLogicTest.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.mixed

                    import kotlin.test.Test
                    import kotlin.test.assertEquals

                    class PlainLogicTest {
                        @Test
                        fun plainUnitPasses() {
                            assertEquals(10, 5 * 2)
                        }
                    }
                    """
                        .trimIndent()
                )
            }
            File(mixedProj, "src/test/kotlin/com/example/mixed/HeadlessUiTest.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.mixed

                    import crow.ui.Text
                    import crow.ui.test.headless
                    import org.junit.Assert.assertNotNull
                    import org.junit.Ignore
                    import org.junit.Test
                    import org.junit.runner.RunWith
                    import org.robolectric.RobolectricTestRunner

                    @RunWith(RobolectricTestRunner::class)
                    class HeadlessUiTest {
                        @Test
                        fun rendersGreeting() {
                            headless(widthDp = 200, heightDp = 100) {
                                Text("Mixed OK")
                            }.use { app ->
                                app.settle()
                                assertNotNull(app.findOrNull("Mixed OK"))
                            }
                        }

                        @Ignore("pending")
                        @Test
                        fun skippedUiCase() {
                            throw AssertionError("must be skipped")
                        }
                    }
                    """
                        .trimIndent()
                )
            }

            val mixedRunner = TestRunner()
            val mixedRes =
                mixedRunner.run(
                    mixedProj,
                    TestRunner.Options(
                        androidSdkDir = sdkTools.sdkDir,
                        cacheDir = MavenResolver.defaultCacheDir(),
                        crowCompilerPluginJar = compilerPluginJar,
                    ),
                )
            assertTrue(
                mixedRes.ok,
                "Mixed suite should pass: ${mixedRes.errorMessage}\n${mixedRes.cases}",
            )
            assertEquals(2, mixedRes.passed, "Expected 1 plain + 1 Robolectric passed")
            assertEquals(1, mixedRes.skipped, "Expected 1 ignored Robolectric case")
            assertEquals(0, mixedRes.failed)
            assertEquals(1, mixedRunner.headlessWorkerSpawns, "Expected 1 worker spawn for mixed suite")
            assertTrue(mixedRes.cases.any { it.methodName == "plainUnitPasses" && it.passed })
            assertTrue(mixedRes.cases.any { it.methodName == "rendersGreeting" && it.passed })
            assertTrue(mixedRes.cases.any { it.methodName == "skippedUiCase" && it.skipped })

            // Filtering to only the plain test must NOT spawn the worker!
            val filteredPlain =
                mixedRunner.run(
                    mixedProj,
                    TestRunner.Options(
                        filter = "plainUnitPasses",
                        androidSdkDir = sdkTools.sdkDir,
                        cacheDir = MavenResolver.defaultCacheDir(),
                        crowCompilerPluginJar = compilerPluginJar,
                    ),
                )
            assertTrue(filteredPlain.ok)
            assertEquals(1, filteredPlain.passed)
            assertEquals(
                1,
                mixedRunner.headlessWorkerSpawns,
                "Filtering strictly to plain JVM tests must not spawn HeadlessWorker",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun crowNewScaffoldRunsBothUnitAndHeadlessUiTestsGreen() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-new-ui-test-").toFile()
        try {
            val cases =
                listOf(
                    Triple("starter-core", ProjectScaffolder.DesignSystem.None, false),
                    Triple("starter-m3-di", ProjectScaffolder.DesignSystem.Material3, true),
                )
            for ((name, ds, inject) in cases) {
                val scaffolded =
                    ProjectScaffolder.scaffold(
                        ProjectScaffolder.Request(
                            name = name,
                            designSystem = ds,
                            inject = inject,
                            cwd = root,
                        ),
                        crowVersion = crowVersion,
                    )
                val manifestFile = File(scaffolded.projectDir, "crow.jsonc")
                manifestFile.writeText(
                    manifestFile
                        .readText()
                        .replace(
                            "\"targets\": [\"android\"],",
                            "\"targets\": [\"android\"],\n  \"repositories\": [\"$localRepoUrl\", \"mavenCentral\", \"google\"],",
                        )
                )
                val res =
                    TestRunner()
                        .run(
                            scaffolded.projectDir,
                            TestRunner.Options(
                                androidSdkDir = sdkTools.sdkDir,
                                cacheDir = MavenResolver.defaultCacheDir(),
                                crowCompilerPluginJar = compilerPluginJar,
                            ),
                        )
                assertTrue(
                    res.ok,
                    "Expected crow test on scaffold '$name' to pass: ${res.errorMessage}\n${res.cases}\n${res.diagnostics}",
                )
                assertEquals(2, res.passed, "Expected CounterTest + HomeScreenTest to pass for $name: ${res.cases}")
                assertEquals(0, res.failed)
                assertTrue(res.cases.any { it.className.endsWith("CounterTest") && it.passed })
                assertTrue(res.cases.any { it.className.endsWith("HomeScreenTest") && it.passed })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun quoteKt(raw: String): String =
        "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
