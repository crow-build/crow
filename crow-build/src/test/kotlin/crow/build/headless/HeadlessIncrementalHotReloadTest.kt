package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.android.K2BuildCompiler
import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end tests verifying real incremental Kotlin compilation in the headless hot-reload path
 * ([HeadlessSessionManager]) and `@Preview` renderer ([PreviewRunner]).
 */
class HeadlessIncrementalHotReloadTest {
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
    fun headlessHotReloadRecompilesOnlyAffectedFilesHandlesInlineDeletesAndErrors() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-headless-ic-").toFile()
        val compiler = K2BuildCompiler()
        val manager = HeadlessSessionManager(compiler).apply { hotReloadWarmupEnabled = false }
        try {
            val proj =
                ProjectScaffolder.scaffold(
                        ProjectScaffolder.Request(
                            name = "ic-headless",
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
            val pkg =
                Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
                    .find(homeKt.readText())!!
                    .groupValues[1]

            // Add an inline helper file + an unreferenced deletable file.
            val inlineKt =
                File(homeKt.parentFile, "BannerFormat.kt").apply {
                    writeText(
                        """
                        package $pkg

                        inline fun formatBanner(base: String): String = "BannerV1:" + base
                        """.trimIndent()
                    )
                }
            val unusedKt =
                File(homeKt.parentFile, "UnusedExtra.kt").apply {
                    writeText(
                        """
                        package $pkg

                        class UnusedExtra {
                            fun tag(): String = "unused-extra"
                        }
                        """.trimIndent()
                    )
                }
            val origHome = homeKt.readText()
            check("\"Welcome to Ic Headless\"" in origHome) { "Unexpected HomeScreen.kt: $origHome" }
            homeKt.writeText(origHome.replace("\"Welcome to Ic Headless\"", "formatBanner(\"Ready\")"))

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
            assertTrue("BannerV1:Ready" in manager.inspectTree(proj))
            val mainClassesDir = File(proj, ".crow/build/headless/session-build/main-classes")
            val unusedClassFile =
                File(mainClassesDir, "${pkg.replace('.', '/')}/UnusedExtra.class")
            assertTrue(unusedClassFile.isFile, "Expected UnusedExtra.class after initial start")

            // Mutate counter state to verify state preservation across incremental hot reloads.
            val act = manager.semanticAct(proj, """{"steps":[{"action":"press","target":"Increment"}]}""")
            assertTrue("\"ok\":true" in act, "Act failed: $act")

            // 1. Edit ONLY HomeScreen.kt -> MUST compile ONLY HomeScreen.kt incrementally!
            homeKt.writeText(homeKt.readText().replace("formatBanner(\"Ready\")", "formatBanner(\"Step1\")"))
            val reload1 = manager.hotReload(proj, opts)
            assertTrue(reload1.ok, "Reload 1 failed: $reload1")
            assertEquals("classes", reload1.reloadedVia)
            val ic1 = assertNotNull(compiler.lastIncrementalOutcomeForTests)
            assertTrue(ic1.incremental, "Expected incremental hot reload: ${ic1.fallbackReason}")
            assertEquals(
                listOf("HomeScreen.kt"),
                ic1.compiledFiles.map { it.name },
                "One-file edit must only recompile HomeScreen.kt (got ${ic1.compiledFiles})",
            )
            val tree1 = manager.inspectTree(proj)
            assertTrue("BannerV1:Step1" in tree1, tree1)
            assertTrue("1" in tree1, "Counter state 1 must be preserved: $tree1")

            // 2. Edit inline fun body in BannerFormat.kt -> HomeScreen.kt must recompile and show BannerV2!
            inlineKt.writeText(inlineKt.readText().replace("BannerV1:", "BannerV2:"))
            val reload2 = manager.hotReload(proj, opts)
            assertTrue(reload2.ok, "Reload 2 failed: $reload2")
            assertEquals("classes", reload2.reloadedVia)
            val ic2 = assertNotNull(compiler.lastIncrementalOutcomeForTests)
            assertTrue(ic2.incremental, "Expected incremental inline reload: ${ic2.fallbackReason}")
            val compiled2 = ic2.compiledFiles.map { it.name }.toSet()
            assertTrue("BannerFormat.kt" in compiled2 && "HomeScreen.kt" in compiled2, "$compiled2")
            assertFalse("UnusedExtra.kt" in compiled2, "UnusedExtra.kt must not recompile: $compiled2")
            assertTrue("BannerV2:Step1" in manager.inspectTree(proj))

            // 3. Delete UnusedExtra.kt -> its .class file must disappear from main-classes/!
            assertTrue(unusedKt.delete())
            val reload3 = manager.hotReload(proj, opts)
            assertTrue(reload3.ok, "Reload 3 after delete failed: $reload3")
            assertFalse(
                unusedClassFile.exists(),
                "Deleted file's .class must be removed from headless main-classes/",
            )

            // 4. Introduce a compile error in HomeScreen.kt -> reports error cleanly; fixing it reloads!
            val validHome = homeKt.readText()
            homeKt.writeText(validHome.replace("formatBanner(\"Step1\")", "nonExistentSymbol()"))
            val brokenReload = manager.hotReload(proj, opts)
            assertFalse(brokenReload.ok, "Expected compile error on broken edit")
            assertEquals("compile-error", brokenReload.reloadedVia)
            assertTrue(brokenReload.diagnostics.any { it.severity == "error" })

            homeKt.writeText(validHome.replace("formatBanner(\"Step1\")", "formatBanner(\"Recovered\")"))
            val recoveredReload = manager.hotReload(proj, opts)
            assertTrue(recoveredReload.ok, "Reload after fix failed: $recoveredReload")
            assertEquals("classes", recoveredReload.reloadedVia)
            val icRec = assertNotNull(compiler.lastIncrementalOutcomeForTests)
            assertTrue(icRec.incremental, "Recovery reload should stay incremental: ${icRec.fallbackReason}")
            assertTrue("BannerV2:Recovered" in manager.inspectTree(proj))

            manager.stop(proj)
        } finally {
            manager.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun previewRunnerUsesIncrementalCompilationOnSingleFileEdit() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-preview-ic-").toFile()
        try {
            val proj =
                ProjectScaffolder.scaffold(
                        ProjectScaffolder.Request(
                            name = "preview-ic",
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
            val pkg =
                Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
                    .find(homeKt.readText())!!
                    .groupValues[1]
            val previewKt =
                File(homeKt.parentFile, "CardPreview.kt").apply {
                    writeText(
                        """
                        package $pkg

                        import crow.runtime.Preview
                        import crow.runtime.Ui
                        import crow.ui.Text

                        @Preview(name = "Card")
                        @Ui
                        fun CardPreview() {
                            Text("Preview V1")
                        }
                        """.trimIndent()
                    )
                }

            val compiler = K2BuildCompiler()
            val runner = PreviewRunner(compiler)
            val outDir = File(root, "previews")
            val opts =
                PreviewRunner.Options(
                    outDir = outDir,
                    filter = "Card",
                    density = 1.5f,
                    androidSdkDir = sdkTools.sdkDir,
                    cacheDir = MavenResolver.defaultCacheDir(),
                    crowCompilerPluginJar = compilerPluginJar,
                )

            val r1 = runner.run(proj, opts)
            assertTrue(r1.ok, "Preview run 1 failed: ${r1.errorMessage}")
            assertEquals(1, r1.previews.size)

            previewKt.writeText(previewKt.readText().replace("Preview V1", "Preview V2"))
            val r2 = runner.run(proj, opts)
            assertTrue(r2.ok, "Preview run 2 failed: ${r2.errorMessage}")
            val ic2 = assertNotNull(compiler.lastIncrementalOutcomeForTests)
            assertTrue(ic2.incremental, "Expected incremental preview compile: ${ic2.fallbackReason}")
            assertEquals(
                listOf("CardPreview.kt"),
                ic2.compiledFiles.map { it.name },
                "Preview edit must only recompile CardPreview.kt",
            )
        } finally {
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
