package crow.build.headless

import crow.build.android.AndroidSdkLocator
import crow.build.daemon.CrowDaemonClient
import crow.build.daemon.CrowDaemonConfig
import crow.build.daemon.CrowDaemonServer
import crow.build.mcp.CrowMcpServer
import crow.build.resolve.MavenResolver
import crow.build.templates.ProjectScaffolder
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end integration tests for `crow preview --out`, `build/preview` daemon RPC, and
 * `crow_preview` MCP tool (`DX-TESTING-0.1.1.md §2.5`).
 */
class PreviewRunnerIntegrationTest {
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
    fun previewsScaffoldedProjectWithDistinctLightAndDarkHistogramsAndTreeDump() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-preview-scaffold-").toFile()
        try {
            val scaffolded =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "preview-demo",
                        designSystem = ProjectScaffolder.DesignSystem.None,
                        cwd = root,
                    ),
                    crowVersion = crowVersion,
                )
            val proj = scaffolded.projectDir
            injectLocalRepo(File(proj, "crow.jsonc"))

            val outDir = File(proj, "build/previews")
            val result =
                PreviewRunner()
                    .run(
                        projectDir = proj,
                        options =
                            PreviewRunner.Options(
                                outDir = outDir,
                                density = 1f,
                                dumpTree = true,
                                androidSdkDir = sdkTools.sdkDir,
                                cacheDir = MavenResolver.defaultCacheDir(),
                                crowCompilerPluginJar = compilerPluginJar,
                            ),
                    )

            assertTrue(
                result.ok,
                "Expected crow preview on scaffolded app to pass: ${result.errorMessage}\n${result.diagnostics}",
            )
            assertEquals(2, result.previews.size, "Expected light and dark AppPreview variants")

            val lightPng = File(outDir, "AppPreview__light-phone.png")
            val darkPng = File(outDir, "AppPreview__dark-phone.png")
            val lightTree = File(outDir, "AppPreview__light-phone.tree.txt")
            val darkTree = File(outDir, "AppPreview__dark-phone.tree.txt")
            val indexJson = File(outDir, "previews.json")

            assertTrue(lightPng.isFile, "Missing $lightPng")
            assertTrue(darkPng.isFile, "Missing $darkPng")
            assertTrue(lightTree.isFile && lightTree.readText().contains("Welcome to Preview Demo"))
            assertTrue(darkTree.isFile && darkTree.readText().contains("Welcome to Preview Demo"))
            assertTrue(indexJson.isFile, "Missing previews.json")

            val lightAvgLuma = averageLuminance(lightPng)
            val darkAvgLuma = averageLuminance(darkPng)
            assertTrue(
                lightAvgLuma > darkAvgLuma + 80.0,
                "Expected distinct light vs dark pixel histograms (light=$lightAvgLuma, dark=$darkAvgLuma)",
            )

            // Verify previews.json schema matches §2.4.
            val parsed = JsoncParser.parseObject(indexJson.readText(), "previews.json")
            assertEquals(true, (parsed.entries["ok"] as? ConfigNode.BoolNode)?.value)
            val arr = (parsed.entries["previews"] as? ConfigNode.ArrayNode)?.elements
            assertNotNull(arr)
            assertEquals(2, arr.size)

            // Verify --filter matches a single variant and non-matching filter exits ok=false.
            val filteredOut = File(proj, "build/previews-dark-only")
            val darkOnly =
                PreviewRunner()
                    .run(
                        projectDir = proj,
                        options =
                            PreviewRunner.Options(
                                outDir = filteredOut,
                                filter = "Dark",
                                density = 1f,
                                androidSdkDir = sdkTools.sdkDir,
                                cacheDir = MavenResolver.defaultCacheDir(),
                                crowCompilerPluginJar = compilerPluginJar,
                            ),
                    )
            assertTrue(darkOnly.ok, "Dark filter should pass: ${darkOnly.errorMessage}")
            assertEquals(1, darkOnly.previews.size)
            assertTrue(darkOnly.previews[0].darkTheme)

            val noMatch =
                PreviewRunner()
                    .run(
                        projectDir = proj,
                        options =
                            PreviewRunner.Options(
                                outDir = File(proj, "build/previews-none"),
                                filter = "DoesNotExist",
                                androidSdkDir = sdkTools.sdkDir,
                                cacheDir = MavenResolver.defaultCacheDir(),
                                crowCompilerPluginJar = compilerPluginJar,
                            ),
                    )
            assertFalse(noMatch.ok, "Non-matching --filter must fail")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun previewRendersCrowSymbolsGlyphAndPreviewGraphBinding() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-preview-symbols-graph-").toFile()
        try {
            val proj = File(root, "app").apply { mkdirs() }
            File(proj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "schemaVersion": 1,
                      "name": "symbols-preview",
                      "package": "com.example.symprev",
                      "crow": "$crowVersion",
                      "repositories": ["$localRepoUrl", "mavenCentral", "google"],
                      "android": {
                        "applicationId": "com.example.symprev",
                        "minSdk": 26,
                        "compileSdk": 36,
                        "targetSdk": 36
                      },
                      "dependencies": {
                        "build.crow:crow-ui": "bom",
                        "build.crow:crow-symbols": "bom",
                        "build.crow:crow-inject": "bom"
                      }
                    }
                    """
                        .trimIndent()
                )
            File(proj, "src/main/assets/preview-asset.txt").apply {
                parentFile.mkdirs()
                writeText("AssetFromApkAssets")
            }
            File(proj, "src/main/kotlin/com/example/symprev/Previews.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.symprev

                    import android.content.Context
                    import crow.inject.AppGraph
                    import crow.inject.Inject
                    import crow.inject.inject
                    import crow.runtime.Preview
                    import crow.runtime.PreviewGraph
                    import crow.runtime.Ui
                    import crow.symbols.Symbols
                    import crow.symbols.rounded.Home
                    import crow.ui.Box
                    import crow.ui.Column
                    import crow.ui.Icon
                    import crow.ui.Modifier
                    import crow.ui.Text
                    import crow.ui.background
                    import crow.ui.dp
                    import crow.ui.fillMaxSize
                    import crow.ui.padding

                    @Inject
                    class GreetingRepo(private val context: Context) {
                        fun message(): String =
                            "Injected:" + context.assets.open("preview-asset.txt").bufferedReader().use { it.readText().trim() }
                    }

                    @AppGraph(inputs = [Context::class])
                    interface FakePreviewGraph

                    @Preview(widthDp = 80, heightDp = 80)
                    @Ui
                    fun HomeIconPreview() {
                        Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(12.dp)) {
                            Icon(Symbols.Rounded.Home, size = 48.dp, tint = 0xFF000000.toInt())
                        }
                    }

                    @Preview(name = "With DI", widthDp = 240, heightDp = 120)
                    @PreviewGraph(FakePreviewGraph::class)
                    @Ui
                    fun GraphBoundPreview() {
                        val repo = inject<GreetingRepo>()
                        Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(12.dp)) {
                            Text(repo.message())
                        }
                    }
                    """
                        .trimIndent()
                )
            }

            val outDir = File(proj, "build/previews")
            val result =
                PreviewRunner()
                    .run(
                        projectDir = proj,
                        options =
                            PreviewRunner.Options(
                                outDir = outDir,
                                density = 2f,
                                dumpTree = true,
                                androidSdkDir = sdkTools.sdkDir,
                                cacheDir = MavenResolver.defaultCacheDir(),
                                crowCompilerPluginJar = compilerPluginJar,
                            ),
                    )
            assertTrue(
                result.ok,
                "Expected crow-symbols + @PreviewGraph preview to pass: ${result.errorMessage}\n${result.diagnostics}",
            )

            // Single unnamed @Preview omits __<slug>.
            val iconPng = File(outDir, "HomeIconPreview.png")
            assertTrue(iconPng.isFile, "Expected $iconPng")
            val darkPixels = countNonWhitePixels(iconPng)
            assertTrue(
                darkPixels > 50,
                "Expected rendered Material Symbol glyph pixels (>50 non-white px), got $darkPixels",
            )

            val graphTree = File(outDir, "GraphBoundPreview__with-di.tree.txt")
            assertTrue(graphTree.isFile, "Expected $graphTree")
            assertTrue(
                graphTree.readText().contains("Injected:AssetFromApkAssets"),
                "Expected @PreviewGraph + AssetManager text in tree dump:\n${graphTree.readText()}",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun invalidPreviewProducesLocatedDiagnosticAndWorkerCrashKeepsDaemonAlive() {
        val sdkTools = runCatching { AndroidSdkLocator.locate(File(".")) }.getOrNull() ?: return
        val root = Files.createTempDirectory("crow-preview-errors-").toFile()
        try {
            // 1. Invalid @Preview targets -> located diagnostics.
            val badProj = File(root, "bad").apply { mkdirs() }
            File(badProj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "schemaVersion": 1,
                      "name": "bad-preview",
                      "package": "com.example.badprev",
                      "crow": "$crowVersion",
                      "repositories": ["$localRepoUrl", "mavenCentral", "google"],
                      "dependencies": {
                        "build.crow:crow-ui": "bom"
                      }
                    }
                    """
                        .trimIndent()
                )
            val badFile =
                File(badProj, "src/main/kotlin/com/example/badprev/BadPreviews.kt").apply {
                    parentFile.mkdirs()
                    writeText(
                        """
                        package com.example.badprev

                        import crow.runtime.Preview
                        import crow.runtime.Ui
                        import crow.ui.Text

                        @Preview
                        fun MissingUiAnnotation() {
                        }

                        @Preview
                        @Ui
                        fun HasParameter(label: String) {
                            Text(label)
                        }
                        """
                            .trimIndent()
                    )
                }

            val badRes =
                PreviewRunner()
                    .run(
                        projectDir = badProj,
                        options =
                            PreviewRunner.Options(
                                outDir = File(badProj, "out"),
                                androidSdkDir = sdkTools.sdkDir,
                                cacheDir = MavenResolver.defaultCacheDir(),
                                crowCompilerPluginJar = compilerPluginJar,
                            ),
                    )
            assertFalse(badRes.ok, "Invalid @Preview targets must fail")
            assertEquals(2, badRes.diagnostics.size, "Expected 2 diagnostics: ${badRes.diagnostics}")
            assertTrue(
                badRes.diagnostics.all { d ->
                    d.file != null && d.file!!.endsWith("BadPreviews.kt") && d.line > 0
                },
                "Expected located diagnostics pointing to BadPreviews.kt, got: ${badRes.diagnostics}",
            )
            assertTrue(badRes.diagnostics.any { "@Ui" in it.message })
            assertTrue(badRes.diagnostics.any { "parameter" in it.message.lowercase() })

            // 2. Worker halt(1) over CrowDaemonServer build/preview returns ok=false and keeps daemon alive.
            val crashProj = File(root, "crash").apply { mkdirs() }
            File(crashProj, "crow.jsonc")
                .writeText(
                    """
                    {
                      "schemaVersion": 1,
                      "name": "crash-preview",
                      "package": "com.example.crashprev",
                      "crow": "$crowVersion",
                      "repositories": ["$localRepoUrl", "mavenCentral", "google"],
                      "android": {
                        "applicationId": "com.example.crashprev",
                        "minSdk": 26,
                        "compileSdk": 36,
                        "targetSdk": 36
                      },
                      "dependencies": {
                        "build.crow:crow-ui": "bom"
                      }
                    }
                    """
                        .trimIndent()
                )
            File(crashProj, "src/main/kotlin/com/example/crashprev/CrashPreview.kt").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package com.example.crashprev

                    import crow.runtime.Preview
                    import crow.runtime.Ui

                    @Preview
                    @Ui
                    fun CrashyPreview() {
                        System.err.println("simulated skia abort")
                        Runtime.getRuntime().halt(1)
                    }
                    """
                        .trimIndent()
                )
            }

            val daemonHome =
                File("/tmp/crow-hl-d-${System.nanoTime() % 1_000_000L}").apply { mkdirs() }
            val cacheLink = File(daemonHome, "cache").toPath()
            Files.createSymbolicLink(
                cacheLink,
                MavenResolver.defaultCacheDir().toPath(),
            )
            val daemon =
                CrowDaemonServer(
                    CrowDaemonConfig(
                        crowHome = daemonHome,
                        idleTimeoutMs = 60_000L,
                    )
                )
            try {
                val info = daemon.startAsync()
                CrowDaemonClient.connect(info).use { c ->
                    val crashReply =
                        c.callRpc(
                            "build/preview",
                            linkedMapOf(
                                "androidSdkDir" to
                                    ConfigNode.StringNode(sdkTools.sdkDir.absolutePath),
                                "outDir" to
                                    ConfigNode.StringNode(File(crashProj, "out").absolutePath),
                                "projectDir" to ConfigNode.StringNode(crashProj.absolutePath),
                            ),
                        ) as ConfigNode.ObjectNode
                    assertEquals(false, (crashReply.entries["ok"] as? ConfigNode.BoolNode)?.value)
                    assertNotNull(crashReply.entries["error"], "Expected error envelope on crash")

                    // Daemon must still be alive and responsive!
                    val ping = c.callRpc("daemon/ping") as ConfigNode.ObjectNode
                    assertEquals(true, (ping.entries["pong"] as? ConfigNode.BoolNode)?.value)
                }
            } finally {
                daemon.stop()
                // Unlink symlink BEFORE deleteRecursively() so Kotlin's walkBottomUp never
                // follows it into ~/.crow/cache!
                Files.deleteIfExists(cacheLink)
                daemonHome.deleteRecursively()
            }

            // 3. Verify crow_preview MCP tool is registered and returns structured result.
            val mcpInput =
                """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""" + "\n"
            val mcpOut = StringWriter()
            CrowMcpServer(defaultProjectDir = badProj)
                .serve(StringReader(mcpInput), mcpOut)
            assertTrue(
                mcpOut.toString().contains("crow_preview"),
                "Expected crow_preview tool in MCP tools/list: $mcpOut",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    private fun injectLocalRepo(manifestFile: File) {
        val text = manifestFile.readText()
        val updated =
            text.replace(
                "\"targets\": [\"android\"],",
                "\"targets\": [\"android\"],\n  \"repositories\": [\"$localRepoUrl\", \"mavenCentral\", \"google\"],",
            )
        manifestFile.writeText(updated)
    }

    private fun averageLuminance(png: File): Double {
        val img = requireNotNull(ImageIO.read(png)) { "Failed to decode $png" }
        var sum = 0.0
        var count = 0L
        val step = maxOf(1, minOf(img.width, img.height) / 40)
        var y = 0
        while (y < img.height) {
            var x = 0
            while (x < img.width) {
                val rgb = img.getRGB(x, y)
                val r = (rgb shr 16) and 0xFF
                val g = (rgb shr 8) and 0xFF
                val b = rgb and 0xFF
                sum += 0.299 * r + 0.587 * g + 0.114 * b
                count++
                x += step
            }
            y += step
        }
        return sum / count.coerceAtLeast(1L)
    }

    private fun countNonWhitePixels(png: File): Int {
        val img = requireNotNull(ImageIO.read(png)) { "Failed to decode $png" }
        var nonWhite = 0
        for (y in 0 until img.height) {
            for (x in 0 until img.width) {
                val rgb = img.getRGB(x, y) and 0x00FFFFFF
                if (rgb != 0xFFFFFF) nonWhite++
            }
        }
        return nonWhite
    }
}
