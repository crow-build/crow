package crow.build.templates

import crow.build.daemon.CrowDaemonClient
import crow.build.daemon.CrowDaemonConfig
import crow.build.daemon.CrowDaemonServer
import crow.build.format.KotlinFormatter
import crow.build.manifest.CrowManifestSchema
import crow.codegen.app.CrowThemeResources
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.CrowToolchainConfig
import crow.codegen.manifest.ManifestLoader
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for `crow new` (`ProjectScaffolder`): the injected graph is really used, versions come from
 * the daemon (Kotlin from the manifest default), and Kotlin keywords never become a package.
 */
class ProjectScaffolderTest {
    /** Literal on purpose: maven.crow.build must serve Crow's own groups only (not a copy of the constant). */
    private val CROW_MAVEN_FILTERED =
        """maven("https://maven.crow.build") { content { includeGroupAndSubgroups("build.crow") } }"""

    private companion object {
        const val TEST_CROW_VERSION = "0.1.0"
    }

    private fun tempDir(tag: String): File =
        Files.createTempDirectory("crow-scaffold-$tag-").toFile()

    @Test
    fun finding2InjectScaffoldCreatesGraphProvidesInjectHostAndReadsInjectedState() {
        val work = tempDir("f2")
        try {
            // 1. --inject without routes: the process creates the graph, App wraps it in
            // InjectHost,
            //    HomeScreen reads injected state.
            val basic =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "di-demo",
                        inject = true,
                        routes = false,
                        cwd = work,
                    ),
                    TEST_CROW_VERSION,
                )
            val appKt =
                File(basic.projectDir, "src/main/kotlin/com/example/didemo/App.kt").readText()
            assertTrue(
                "@CrowApplication fun createAppGraph(): DiDemoGraph = createGraph<DiDemoGraph>()" in
                    appKt,
                "The graph must be created once per process by a @CrowApplication factory:\n$appKt",
            )
            assertTrue(
                "fun App(@Once graph: DiDemoGraph) {" in appKt,
                "App must receive the process graph:\n$appKt",
            )
            assertGraphNotCreatedInApp(appKt)
            assertTrue(
                "InjectHost(graph)" in appKt,
                "App.kt must provide the graph via InjectHost(graph)",
            )
            val home = File(basic.projectDir, "src/main/kotlin/com/example/didemo/home")
            val screen = File(home, "HomeScreen.kt").readText()
            val counter = File(home, "Counter.kt").readText()
            assertTrue(
                "val counter = inject<Counter>()" in screen,
                "HomeScreen resolves the injected state:\n$screen",
            )
            assertTrue(
                "@Inject\n@Scoped(App::class)\nclass Counter {" in counter,
                "Counter is App-scoped:\n$counter",
            )

            // 2. --inject with --routes: same process graph + InjectHost, IndexPage reads injected
            // state.
            val routed =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "di-routed",
                        designSystem = ProjectScaffolder.DesignSystem.Lens,
                        inject = true,
                        routes = true,
                        cwd = work,
                    ),
                    TEST_CROW_VERSION,
                )
            val routedAppKt =
                File(routed.projectDir, "src/main/kotlin/com/example/dirouted/App.kt").readText()
            val indexKt =
                File(routed.projectDir, "src/main/kotlin/com/example/dirouted/routes/index.kt")
                    .readText()
            assertTrue(
                "fun createAppGraph(): DiRoutedGraph = createGraph<DiRoutedGraph>()" in routedAppKt,
                "Routed App.kt must create the graph in the @CrowApplication factory:\n$routedAppKt",
            )
            assertGraphNotCreatedInApp(routedAppKt)
            assertTrue(
                "InjectHost(graph)" in routedAppKt,
                "Routed App.kt must wrap RouterHost in InjectHost(graph)",
            )
            assertTrue(
                "    HomeScreen()" in indexKt,
                "the page only shows the feature's screen:\n$indexKt",
            )
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun aNewAppIsLaidOutByFeatureWithRulesApartFromUiAndATest() {
        val work = tempDir("layout")
        try {
            val res =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(name = "hello", cwd = work),
                    TEST_CROW_VERSION,
                )
            val src = File(res.projectDir, "src")
            fun rel(f: File) = f.relativeTo(res.projectDir).path
            assertEquals(
                listOf(
                    "src/main/kotlin/com/example/hello/App.kt",
                    "src/main/kotlin/com/example/hello/home/Counter.kt",
                    "src/main/kotlin/com/example/hello/home/HomeScreen.kt",
                    "src/main/res/drawable/ic_launcher_background.xml",
                    "src/main/res/drawable/ic_launcher_foreground.xml",
                    "src/main/res/mipmap-anydpi-v26/ic_launcher.xml",
                    "src/test/kotlin/com/example/hello/home/CounterTest.kt",
                    "src/test/kotlin/com/example/hello/home/HomeScreenTest.kt",
                ),
                src.walkTopDown().filter { it.isFile }.map(::rel).sorted().toList(),
            )
            // APP-STRUCTURE.md §2 and §6: logic imports no UI, no Android, no design system, and
            // holds no signals.
            val counter = File(src, "main/kotlin/com/example/hello/home/Counter.kt").readText()
            for (forbidden in
                listOf("crow.ui", "android.", "crow.material3", "crow.lens", "@Ui", "signal")) {
                assertFalse(
                    forbidden in counter,
                    "Counter.kt must not mention $forbidden:\n$counter",
                )
            }
            // The count is a signal in the @Ui function (APP-STRUCTURE.md §3), which hot reload
            // keeps; an object built in the body would be rebuilt by every reload.
            val home = File(src, "main/kotlin/com/example/hello/home/HomeScreen.kt").readText()
            assertTrue("object Counter {" in counter, counter)
            assertTrue("    var count by signal(0)" in home, home)
            assertFalse("Counter()" in home, home)
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun aNewAppStartsWithNoDesignSystemAndDrawsWithCoreComponents() {
        val work = tempDir("no-ds")
        try {
            val res =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(name = "plain", cwd = work),
                    TEST_CROW_VERSION,
                )
            val manifest = File(res.projectDir, "crow.jsonc").readText()
            assertTrue(""""build.crow:crow-ui": "bom"""" in manifest, manifest)
            val src = File(res.projectDir, "src/main/kotlin/com/example/plain")
            val app = File(src, "App.kt").readText()
            val home = File(src, "home/HomeScreen.kt").readText()
            for ((file, text) in listOf("crow.jsonc" to manifest, "App.kt" to app)) {
                for (ds in
                    listOf("material3", "crow.lens", "crow-lens", "MaterialTheme", "LensTheme")) {
                    assertFalse(ds in text, "$file must not mention $ds:\n$text")
                }
            }
            assertFalse("crow.material3" in home || "crow.lens" in home, home)
            assertTrue("ButtonBase(onClick = { count = Counter.next(count) }" in home, home)
            assertTrue("systemDarkTheme()" in home, "The starter must follow dark mode:\n$home")
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun everyStarterDeclaresLightAndDarkWindowBackgroundsSoBarIconsMatch() {
        // Without them the window defaults to black in light mode too, so the status bar keeps
        // light icons over the starter's light screen.
        val work = tempDir("bars")
        try {
            for (ds in ProjectScaffolder.DesignSystem.entries) {
                for (toml in listOf(false, true)) {
                    val name = "bars-${ds.name.lowercase()}-$toml"
                    ProjectScaffolder.scaffold(
                        ProjectScaffolder.Request(
                            name = name,
                            cwd = work,
                            designSystem = ds,
                            toml = toml,
                        ),
                        TEST_CROW_VERSION,
                    )
                    val android = ManifestLoader.load(File(work, name)).manifest.android
                    assertEquals(ds.windowBackgrounds.first, android.background, name)
                    assertEquals(ds.windowBackgrounds.second, android.backgroundDark, name)
                    assertTrue(CrowThemeResources.isLightBackground(android.background), name)
                    assertFalse(
                        CrowThemeResources.isLightBackground(checkNotNull(android.backgroundDark)),
                        name,
                    )
                }
            }
        } finally {
            work.deleteRecursively()
        }
    }

    /** `@Ui fun App()` must not build the graph: it would be rebuilt whenever the activity is. */
    private fun assertGraphNotCreatedInApp(appKt: String) {
        val appBody = appKt.substringAfter("fun App(").substringBefore("\n}\n")
        assertFalse("createGraph" in appBody, "App must not create the graph:\n$appBody")
    }

    @Test
    fun newProjectsResolveFromCrowMavenByDefaultForBothStableAndPreRelease() {
        val work = tempDir("prerelease")
        try {
            fun repos(name: String, version: String, toml: Boolean): List<String> {
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(name = name, cwd = work, toml = toml),
                    version,
                )
                return ManifestLoader.load(File(work, name)).manifest.repositories.map { it.url }
            }
            val defaults =
                listOf(
                    "https://maven.crow.build",
                    "https://repo1.maven.org/maven2",
                    "https://dl.google.com/dl/android/maven2",
                )
            assertEquals(defaults, repos("stable-jsonc", "0.1.0", toml = false))
            assertEquals(defaults, repos("stable-toml", "0.1.0", toml = true))
            assertEquals(defaults, repos("rc-jsonc", "0.1.0-rc.1", toml = false))
            assertEquals(defaults, repos("rc-toml", "0.1.0-rc.1", toml = true))
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun finding3ManifestOmitsKotlinDefaultAndUsesDaemonCrowVersion() {
        val work = tempDir("f3")
        val daemonHome =
            File("/tmp/crh-f3-${System.nanoTime() % 1_000_000L}").apply {
                deleteRecursively()
                mkdirs()
            }
        try {
            val customVersion = "9.8.7"
            CrowDaemonServer(
                    CrowDaemonConfig(
                        crowHome = daemonHome,
                        forceTcp = true,
                        crowVersion = customVersion,
                        projectScaffolder = { params ->
                            ProjectScaffolder.handleRpc(params, crowVersion = customVersion)
                        },
                    )
                )
                .use { srv ->
                    val info = srv.startAsync()
                    CrowDaemonClient.connect(info).use { client ->
                        // 1. JSONC
                        val resJsonc =
                            client.callRpc(
                                "build/new",
                                mapOf(
                                    "name" to ConfigNode.StringNode("ver-jsonc"),
                                    "cwd" to ConfigNode.StringNode(work.absolutePath),
                                ),
                            ) as ConfigNode.ObjectNode
                        assertEquals(true, (resJsonc.entries["ok"] as ConfigNode.BoolNode).value)

                        val jsoncDir = File(work, "ver-jsonc")
                        val rawJsonc = File(jsoncDir, "crow.jsonc").readText()
                        assertFalse(
                            "\"kotlin\"" in rawJsonc,
                            "crow.jsonc must omit redundant 'kotlin' field so manifest default applies",
                        )
                        val loadedJsonc = ManifestLoader.load(jsoncDir).manifest
                        CrowManifestSchema.validateOrThrow(loadedJsonc)
                        assertEquals(
                            CrowToolchainConfig().kotlinVersion,
                            loadedJsonc.crow.kotlinVersion,
                        )
                        assertEquals(
                            customVersion,
                            loadedJsonc.crow.version,
                            "crow.jsonc 'crow' version must come from CrowDaemonConfig.crowVersion",
                        )

                        // 2. TOML
                        val resToml =
                            client.callRpc(
                                "build/new",
                                mapOf(
                                    "name" to ConfigNode.StringNode("ver-toml"),
                                    "toml" to ConfigNode.BoolNode(true),
                                    "cwd" to ConfigNode.StringNode(work.absolutePath),
                                ),
                            ) as ConfigNode.ObjectNode
                        assertEquals(true, (resToml.entries["ok"] as ConfigNode.BoolNode).value)

                        val tomlDir = File(work, "ver-toml")
                        val rawToml = File(tomlDir, "crow.toml").readText()
                        assertFalse(
                            Regex("""(?m)^\s*kotlin\s*=""").containsMatchIn(rawToml),
                            "crow.toml must omit redundant 'kotlin' field",
                        )
                        val loadedToml = ManifestLoader.load(tomlDir).manifest
                        CrowManifestSchema.validateOrThrow(loadedToml)
                        assertEquals(
                            CrowToolchainConfig().kotlinVersion,
                            loadedToml.crow.kotlinVersion,
                        )
                        assertEquals(
                            customVersion,
                            loadedToml.crow.version,
                            "crow.toml 'crow' version must come from CrowDaemonConfig.crowVersion",
                        )
                    }
                }
        } finally {
            work.deleteRecursively()
            daemonHome.deleteRecursively()
        }
    }

    @Test
    fun finding5RejectsKotlinHardKeywordsInDerivedOrExplicitPackageAndSuggestsFlag() {
        val work = tempDir("f5")
        try {
            val keywords =
                listOf("object", "class", "fun", "in", "package", "val", "when", "typeof")
            for (kw in keywords) {
                val ex =
                    assertFailsWith<IllegalArgumentException>(
                        "Project name '$kw' derives Kotlin hard keyword package 'com.example.$kw' and must be rejected"
                    ) {
                        ProjectScaffolder.scaffold(
                            ProjectScaffolder.Request(name = kw, cwd = work),
                            TEST_CROW_VERSION,
                        )
                    }
                val msg = ex.message.orEmpty()
                assertTrue(kw in msg, "Error for '$kw' must name the offending keyword; got: $msg")
                assertTrue("--package" in msg, "Error for '$kw' must suggest --package; got: $msg")
            }

            // Explicit --package containing a Kotlin hard keyword must also be rejected.
            val badExplicit =
                assertFailsWith<IllegalArgumentException> {
                    ProjectScaffolder.scaffold(
                        ProjectScaffolder.Request(
                            name = "demo",
                            packageName = "com.example.class",
                            cwd = work,
                        ),
                        TEST_CROW_VERSION,
                    )
                }
            assertTrue("class" in badExplicit.message.orEmpty())

            // Passing a valid --package override for a keyword-named project must succeed.
            val ok =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "object",
                        packageName = "com.example.objectapp",
                        cwd = work,
                    ),
                    TEST_CROW_VERSION,
                )
            assertEquals("com.example.objectapp", ok.packageName)
            assertTrue(File(ok.projectDir, "src/main/kotlin/com/example/objectapp/App.kt").isFile)
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun everyScaffoldCombinationPassesCrowFormatCheckAsGenerated() {
        val work = tempDir("format-clean")
        try {
            val allKotlinFiles = ArrayList<File>()
            var comboCount = 0
            for (designSystem in ProjectScaffolder.DesignSystem.entries) {
                for (routes in listOf(false, true)) {
                    for (inject in listOf(false, true)) {
                        for (toml in listOf(false, true)) {
                            comboCount += 1
                            val dsTag = designSystem.name.lowercase()
                            val name =
                                "app-$dsTag-${if (routes) "r" else "nr"}-${if (inject) "i" else "ni"}-${if (toml) "toml" else "jsonc"}"
                            val res =
                                ProjectScaffolder.scaffold(
                                    ProjectScaffolder.Request(
                                        name = name,
                                        designSystem = designSystem,
                                        routes = routes,
                                        inject = inject,
                                        toml = toml,
                                        cwd = work,
                                    ),
                                    TEST_CROW_VERSION,
                                )
                            val loaded = ManifestLoader.load(res.projectDir).manifest
                            CrowManifestSchema.validateOrThrow(loaded)
                            val files =
                                KotlinFormatter.targets(
                                    projectDir = res.projectDir,
                                    cwd = res.projectDir,
                                    paths = emptyList(),
                                    manifest = loaded,
                                )
                            assertTrue(
                                files.isNotEmpty(),
                                "Combination $name must generate Kotlin sources",
                            )
                            allKotlinFiles += files
                        }
                    }
                }
            }
            assertEquals(24, comboCount)

            // Also cover a non-com.* explicit package (import order differs relative to crow.*)
            // and a multi-word project name.
            val customPkg =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "coffee-journal",
                        designSystem = ProjectScaffolder.DesignSystem.Lens,
                        routes = true,
                        inject = true,
                        packageName = "org.acme.coffee",
                        cwd = work,
                    ),
                    TEST_CROW_VERSION,
                )
            val customManifest = ManifestLoader.load(customPkg.projectDir).manifest
            CrowManifestSchema.validateOrThrow(customManifest)
            allKotlinFiles +=
                KotlinFormatter.targets(
                    projectDir = customPkg.projectDir,
                    cwd = customPkg.projectDir,
                    paths = emptyList(),
                    manifest = customManifest,
                )

            val result = KotlinFormatter().format(allKotlinFiles, check = true)
            assertEquals(
                emptyList(),
                result.failures,
                "ktfmt failed to parse scaffolded files: ${result.failures}",
            )
            val canonicalWork = work.canonicalFile
            assertEquals(
                emptyList(),
                result.changed.map { it.relativeTo(canonicalWork).path },
                "Every scaffold combination must pass `crow format --check` as generated",
            )
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun crowNewAddsCrowRuntimeTestToTestDependenciesInJsoncAndToml() {
        val work = tempDir("runtime-test-dep")
        try {
            for (toml in listOf(false, true)) {
                val res =
                    ProjectScaffolder.scaffold(
                        ProjectScaffolder.Request(
                            name = if (toml) "app-toml" else "app-jsonc",
                            cwd = work,
                            toml = toml,
                        ),
                        TEST_CROW_VERSION,
                    )
                val manifest = ManifestLoader.load(res.projectDir).manifest
                assertEquals(
                    crow.codegen.manifest.DependencySpec.Bom(),
                    manifest.testDependencies["build.crow:crow-runtime-test"],
                    "Expected build.crow:crow-runtime-test in testDependencies (toml=$toml): ${manifest.testDependencies}",
                )
                assertEquals(
                    crow.codegen.manifest.DependencySpec.Bom(),
                    manifest.testDependencies["build.crow:crow-ui-test"],
                    "Expected build.crow:crow-ui-test in testDependencies (toml=$toml): ${manifest.testDependencies}",
                )
            }
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun gradleFlagGeneratesMinimalGradleFilesWithCrowJsoncAsSingleSourceOfTruth() {
        val work = tempDir("gradle-stable")
        try {
            // 1. Default (gradle=false) must NOT create any Gradle files.
            val plain =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(name = "no-gradle", cwd = work),
                    "0.1.1",
                )
            assertFalse(File(plain.projectDir, "build.gradle.kts").exists())
            assertFalse(File(plain.projectDir, "settings.gradle.kts").exists())
            assertFalse(File(plain.projectDir, "gradle.properties").exists())
            assertFalse(File(plain.projectDir, "src/test/resources/robolectric.properties").exists())

            // 2. Stable --gradle (alone and combined with --routes --inject --design-system lens).
            val res =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "gradle-app",
                        designSystem = ProjectScaffolder.DesignSystem.Lens,
                        routes = true,
                        inject = true,
                        gradle = true,
                        cwd = work,
                    ),
                    crowVersion = "0.1.1",
                    agpVersion = "9.5.3",
                )
            val buildGradle = File(res.projectDir, "build.gradle.kts").readText()
            assertEquals(
                """
                plugins {
                    id("com.android.application") version "9.5.3"
                    id("build.crow.app") version "0.1.1"
                }
                """
                    .trimIndent() + "\n",
                buildGradle,
            )
            // build.crow.app applies build.crow.routes from crow.jsonc; duplicating it is a build error.
            assertFalse("build.crow.routes" in buildGradle, buildGradle)

            val settings = File(res.projectDir, "settings.gradle.kts").readText()
            assertTrue("google()" in settings, settings)
            assertTrue("mavenCentral()" in settings, settings)
            assertTrue("gradlePluginPortal()" in settings, settings)
            assertTrue("""rootProject.name = "gradle-app"""" in settings, settings)
            assertEquals(
                2,
                Regex(Regex.escape(CROW_MAVEN_FILTERED)).findAll(settings).count(),
                "Stable Gradle projects must include maven.crow.build in both pluginManagement and dependencyResolutionManagement:\n$settings",
            )

            val props = File(res.projectDir, "gradle.properties").readText()
            assertTrue("org.gradle.jvmargs=" in props, props)
            assertTrue("org.gradle.caching=true" in props, props)
            assertTrue("org.gradle.configuration-cache=true" in props, props)

            val robo = File(res.projectDir, "src/test/resources/robolectric.properties").readText()
            assertEquals("sdk=35\ngraphicsMode=NATIVE\n", robo)

            val gitignore = File(res.projectDir, ".gitignore").readText()
            assertTrue(".gradle/" in gitignore, gitignore)
            assertTrue("keystore.properties" in gitignore, gitignore)
            assertTrue("*.jks" in gitignore, gitignore)

            // crow.jsonc remains the single source of truth.
            val manifest = ManifestLoader.load(res.projectDir).manifest
            CrowManifestSchema.validateOrThrow(manifest)
            assertTrue(manifest.routes.enabled)
            assertEquals("0.1.1", manifest.crow.version)
        } finally {
            work.deleteRecursively()
        }
    }

    @Test
    fun gradlePreReleaseAddsMavenCrowBuildToSettingsAndRpcForwardsGradleFlag() {
        val work = tempDir("gradle-rc")
        try {
            val res =
                ProjectScaffolder.scaffold(
                    ProjectScaffolder.Request(
                        name = "rc-gradle",
                        gradle = true,
                        toml = true,
                        cwd = work,
                    ),
                    crowVersion = "0.2.0-rc.1",
                    agpVersion = "9.5.3",
                )
            val buildGradle = File(res.projectDir, "build.gradle.kts").readText()
            assertTrue("""id("build.crow.app") version "0.2.0-rc.1"""" in buildGradle, buildGradle)

            val settings = File(res.projectDir, "settings.gradle.kts").readText()
            val repoCount = Regex(Regex.escape(CROW_MAVEN_FILTERED)).findAll(settings).count()
            assertEquals(
                2,
                repoCount,
                "RC settings.gradle.kts must list maven.crow.build in both pluginManagement and dependencyResolutionManagement:\n$settings",
            )
            assertTrue(File(res.projectDir, "crow.toml").isFile)

            // Verify handleRpc forwards gradle = true and includes Gradle files in createdFiles.
            val rpcReply =
                ProjectScaffolder.handleRpc(
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "name" to ConfigNode.StringNode("rpc-gradle"),
                            "gradle" to ConfigNode.BoolNode(true),
                            "routes" to ConfigNode.BoolNode(true),
                            "cwd" to ConfigNode.StringNode(work.absolutePath),
                        )
                    ),
                    crowVersion = "0.2.0-rc.1",
                )
            assertEquals(true, (rpcReply.entries["ok"] as ConfigNode.BoolNode).value)
            val created =
                (rpcReply.entries["createdFiles"] as ConfigNode.ArrayNode).elements.map {
                    (it as ConfigNode.StringNode).value
                }
            assertTrue(created.any { it.endsWith("/build.gradle.kts") }, created.toString())
            assertTrue(created.any { it.endsWith("/settings.gradle.kts") }, created.toString())
            assertTrue(created.any { it.endsWith("/gradle.properties") }, created.toString())
            assertTrue(
                created.any { it.endsWith("/src/test/resources/robolectric.properties") },
                created.toString(),
            )
        } finally {
            work.deleteRecursively()
        }
    }
}
