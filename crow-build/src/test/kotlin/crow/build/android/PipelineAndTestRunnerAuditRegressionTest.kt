package crow.build.android

import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.RepositorySpec
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Regression tests for STEP 2 fixes in [AndroidBuildPipeline] and [TestRunner] (B11, B12, B13). */
class PipelineAndTestRunnerAuditRegressionTest {

    @Test
    fun b11_sourceDiscoveryIncludesRoutesDirAndExcludesSrcTestInFlatLayout() {
        val root = Files.createTempDirectory("crow-audit-b11-").toFile()
        try {
            // 1. Standard layout with src/main/kotlin AND src/main/routes (BUILD.md §2).
            val routedProj = File(root, "routed").apply { mkdirs() }
            val appKt =
                File(routedProj, "src/main/kotlin/com/example/routed/App.kt").apply {
                    parentFile.mkdirs()
                    writeText("package com.example.routed\nfun app() {}\n")
                }
            val indexRouteKt =
                File(routedProj, "src/main/routes/index.kt").apply {
                    parentFile.mkdirs()
                    writeText("package com.example.routed.routes\nfun HomePage() {}\n")
                }
            val routedManifest =
                ManifestLoader.parseString(
                    """
                    {
                      "name": "routed",
                      "package": "com.example.routed",
                      "routes": { "enabled": true }
                    }
                    """
                        .trimIndent(),
                    ManifestFormat.Jsonc,
                )
            val discovered =
                AndroidBuildPipeline().discoverAndroidKotlinSources(routedProj, routedManifest)
            val paths = discovered.map { it.canonicalPath }.toSet()
            assertTrue(appKt.canonicalPath in paths, "Expected App.kt in $paths")
            assertTrue(
                indexRouteKt.canonicalPath in paths,
                "Expected src/main/routes/index.kt in $paths",
            )

            // 2. Flat src/ layout with src/App.kt and src/test/AppTest.kt must NOT include src/test
            // in main sources.
            val flatProj = File(root, "flat").apply { mkdirs() }
            val flatApp =
                File(flatProj, "src/App.kt").apply {
                    parentFile.mkdirs()
                    writeText("package com.example.flat\nfun value(): Int = 7\n")
                }
            val flatTest =
                File(flatProj, "src/test/AppTest.kt").apply {
                    parentFile.mkdirs()
                    writeText(
                        """
                        package com.example.flat
                        import kotlin.test.Test
                        import kotlin.test.assertEquals
                        class AppTest { @Test fun checks() { assertEquals(7, value()) } }
                        """
                            .trimIndent()
                    )
                }
            val flatManifest =
                ManifestLoader.parseString(
                    """{ "name": "flat", "package": "com.example.flat" }""",
                    ManifestFormat.Jsonc,
                )
            val flatDiscovered =
                AndroidBuildPipeline().discoverAndroidKotlinSources(flatProj, flatManifest)
            val flatPaths = flatDiscovered.map { it.canonicalPath }.toSet()
            assertTrue(flatApp.canonicalPath in flatPaths, "Expected src/App.kt in $flatPaths")
            assertFalse(
                flatTest.canonicalPath in flatPaths,
                "src/test/AppTest.kt must be excluded from main sources: $flatPaths",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun b12_checkDiagnosticsHonorsExtraRepositoriesSurfacesCrowAppErrorsAndPicksLauncherActivity() {
        val root = Files.createTempDirectory("crow-audit-b12-").toFile()
        try {
            // 1. checkDiagnostics honors options.extraRepositories.
            val repo = File(root, "extra-repo").apply { mkdirs() }
            val libClasses = File(root, "lib-classes")
            val libSrc =
                File(root, "Lib.kt").apply {
                    writeText(
                        "package com.extra.lib\nobject ExtraGreeting { fun msg(): String = \"ok\" }\n"
                    )
                }
            assertTrue(
                K2BuildCompiler()
                    .compile(
                        "extra_lib",
                        listOf(libSrc),
                        emptyList(),
                        libClasses,
                        crowCompilerPluginJar = null,
                    )
                    .ok
            )
            val pomDir = File(repo, "com/extra/lib/1.0.0").apply { mkdirs() }
            File(pomDir, "lib-1.0.0.pom")
                .writeText(
                    "<project><groupId>com.extra</groupId><artifactId>lib</artifactId><version>1.0.0</version></project>"
                )
            ZipOutputStream(FileOutputStream(File(pomDir, "lib-1.0.0.jar"))).use { zos ->
                libClasses
                    .walkTopDown()
                    .filter { it.isFile }
                    .forEach { f ->
                        zos.putNextEntry(
                            ZipEntry(f.relativeTo(libClasses).path.replace(File.separatorChar, '/'))
                        )
                        zos.write(f.readBytes())
                        zos.closeEntry()
                    }
            }

            val proj = File(root, "app").apply { mkdirs() }
            val emptyRepo = File(root, "empty-repo").apply { mkdirs() }
            File(proj, "crow.jsonc")
                .writeText(
                    """
                {
                  "name": "diag-extra",
                  "package": "com.example.diagextra",
                  "repositories": ["${emptyRepo.absolutePath.replace("\\", "/")}"],
                  "dependencies": { "com.extra:lib": "1.0.0" }
                }
                """
                        .trimIndent()
                )
            File(proj, "src/main/kotlin/com/example/diagextra/UseExtra.kt").apply {
                parentFile.mkdirs()
                writeText(
                    "package com.example.diagextra\nimport com.extra.lib.ExtraGreeting\nfun run(): String = ExtraGreeting.msg()\n"
                )
            }

            val pipeline = AndroidBuildPipeline()
            val diagRes =
                pipeline.checkDiagnostics(
                    proj,
                    AndroidBuildOptions(
                        cacheDir = File(root, "cache"),
                        crowCompilerPluginJar = null,
                        extraRepositories =
                            listOf(RepositorySpec("extra", repo.toURI().toString())),
                    ),
                )
            assertTrue(
                diagRes.ok,
                "checkDiagnostics must honor options.extraRepositories: ${diagRes.errorMessage}",
            )

            // 2. checkDiagnostics must NOT silently swallow CrowAppException (e.g. duplicate
            // @CrowApp).
            val dupProj = File(root, "dup-crow-app").apply { mkdirs() }
            File(dupProj, "crow.jsonc")
                .writeText(
                    """{ "name": "dup", "package": "com.example.dup", "repositories": ["${emptyRepo.absolutePath.replace("\\", "/")}"] }"""
                )
            File(dupProj, "src/main/kotlin/com/example/dup/TwoApps.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.dup
                    annotation class CrowApp
                    @CrowApp fun FirstApp() {}
                    @CrowApp fun SecondApp() {}
                    """
                        .trimIndent()
                )
            }
            val dupDiag =
                pipeline.checkDiagnostics(
                    dupProj,
                    AndroidBuildOptions(
                        cacheDir = File(root, "cache"),
                        crowCompilerPluginJar = null,
                    ),
                )
            assertFalse(
                dupDiag.ok,
                "Duplicate @CrowApp must fail checkDiagnostics instead of being swallowed",
            )

            // 3. Launch activity extraction prefers MAIN+LAUNCHER over earlier helper/commented
            // activities,
            //    and release signing with null storePasswordEnv or unset keyPasswordEnv fails
            // cleanly (no literal 'null').
            val sdkDir = AndroidSdkLocator.findSdkDir()
            if (sdkDir != null) {
                val multiProj = File(root, "multi-act").apply { mkdirs() }
                File(multiProj, "crow.jsonc")
                    .writeText(
                        """
                    {
                      "name": "multi-act",
                      "package": "com.example.fallback",
                      "repositories": ["${emptyRepo.absolutePath.replace("\\", "/")}"],
                      "android": {
                        "applicationId": "com.example.actual",
                        "minSdk": 26,
                        "compileSdk": 36,
                        "targetSdk": 36,
                        "hotReload": false,
                        "signing": {
                          "storeFile": "release.jks",
                          "keyAlias": "rel"
                        }
                      }
                    }
                    """
                            .trimIndent()
                    )
                File(multiProj, "src/main/AndroidManifest.xml").apply {
                    parentFile.mkdirs()
                    writeText(
                        """
                        <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.actual">
                            <application android:label="Multi">
                                <!-- <activity android:name=".CommentedActivity" /> -->
                                <activity android:name=".SettingsActivity" android:exported="false" />
                                <activity android:name=".HomeActivity" android:exported="true">
                                    <intent-filter>
                                        <action android:name="android.intent.action.MAIN" />
                                        <category android:name="android.intent.category.LAUNCHER" />
                                    </intent-filter>
                                </activity>
                            </application>
                        </manifest>
                        """
                            .trimIndent()
                    )
                }
                File(multiProj, "src/main/kotlin/com/example/actual/HomeActivity.kt").apply {
                    parentFile.mkdirs()
                    writeText(
                        "package com.example.actual\nimport android.app.Activity\nclass HomeActivity : Activity()\n"
                    )
                }

                val debugRes =
                    pipeline.build(
                        multiProj,
                        AndroidBuildOptions(
                            release = false,
                            androidSdkDir = sdkDir,
                            cacheDir = File(root, "cache"),
                            crowCompilerPluginJar = null,
                            keystoreFile = File(root, "debug.keystore"),
                            writeLockfile = false,
                        ),
                    )
                assertTrue(debugRes.ok, "Debug build failed: ${debugRes.errorMessage}")
                assertEquals(
                    "com.example.actual.HomeActivity",
                    debugRes.launchActivity,
                    "Expected MAIN+LAUNCHER HomeActivity, not earlier SettingsActivity or commented activity",
                )

                val relRes =
                    pipeline.build(
                        multiProj,
                        AndroidBuildOptions(
                            release = true,
                            androidSdkDir = sdkDir,
                            cacheDir = File(root, "cache"),
                            crowCompilerPluginJar = null,
                            writeLockfile = false,
                        ),
                    )
                assertFalse(relRes.ok)
                assertFalse(
                    "'null'" in relRes.errorMessage.orEmpty(),
                    "Release signing error must not format literal 'null' env var: ${relRes.errorMessage}",
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun b13_testRunnerFailsWhenBeforeThrowsExpectedRunsPrivateHooksAndHonorsOverrideIgnore() {
        val root = Files.createTempDirectory("crow-audit-b13-").toFile()
        try {
            val proj = File(root, "runner-edge").apply { mkdirs() }
            File(proj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "runner-edge",
                      "package": "com.example.edge"
                    }
                    """
                        .trimIndent()
                )
            File(proj, "src/test/kotlin/com/example/edge/EdgeTests.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.edge

                    import kotlin.test.BeforeTest
                    import kotlin.test.Ignore
                    import kotlin.test.Test
                    import kotlin.test.assertEquals

                    open class BaseHookTest {
                        protected val order = ArrayList<String>()

                        @BeforeTest
                        private fun setUp() {
                            order += "base"
                        }

                        @Test
                        open fun ignoredInSubclass() {
                            error("Must be skipped because subclass annotated override with @Ignore")
                        }
                    }

                    class SubHookTest : BaseHookTest() {
                        @BeforeTest
                        private fun setUp() {
                            order += "sub"
                        }

                        @Test
                        fun privateBeforeHooksInBothClassesRun() {
                            assertEquals(listOf("base", "sub"), order)
                        }

                        @Ignore
                        override fun ignoredInSubclass() {
                            error("Must be skipped")
                        }
                    }

                    class BeforeThrowsExpectedTest {
                        @BeforeTest
                        fun brokenBefore() {
                            throw IllegalArgumentException("setup exploded")
                        }

                        @org.junit.Test(expected = IllegalArgumentException::class)
                        fun testBodyNeverRunsSoMustFail() {
                            // Never reached
                        }
                    }
                    """
                        .trimIndent()
                )
            }

            val res = TestRunner().run(proj, TestRunner.Options(crowCompilerPluginJar = null))
            val byName =
                res.cases.associateBy { "${it.className.substringAfterLast('.')}.${it.methodName}" }

            val hooksCase = byName["SubHookTest.privateBeforeHooksInBothClassesRun"]
            assertTrue(
                hooksCase?.passed == true,
                "Both private @BeforeTest hooks must run: $hooksCase",
            )

            val ignoredCase = byName["SubHookTest.ignoredInSubclass"]
            assertTrue(
                ignoredCase?.skipped == true,
                "Subclass @Ignore override must skip inherited @Test: $ignoredCase",
            )

            val beforeThrowsCase = byName["BeforeThrowsExpectedTest.testBodyNeverRunsSoMustFail"]
            assertFalse(
                beforeThrowsCase?.passed == true,
                "@Before throwing expected exception must FAIL the test, not pass it: $beforeThrowsCase",
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
