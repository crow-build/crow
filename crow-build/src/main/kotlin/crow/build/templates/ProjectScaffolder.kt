package crow.build.templates

import crow.codegen.CrowVersion
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.CrowToolchainConfig
import java.io.File

/**
 * Generates a complete, valid Crow Android project for `crow new <name>` (`BUILD.md §2`,
 * `BUILD-PATHS.md §3`).
 *
 * A flat Crow Android project: `crow.jsonc` (or `crow.toml` with `toml = true`),
 * `src/main/kotlin/...`, a plain-JVM logic test (`CounterTest.kt`), and a Robolectric headless UI
 * test (`HomeScreenTest.kt`), all runnable directly with `crow test` and `crow preview --out`.
 */
internal object ProjectScaffolder {
    private val VALID_NAME = Regex("""^[A-Za-z][A-Za-z0-9_-]*$""")
    private val VALID_PACKAGE = Regex("""^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$""")

    // Kotlin hard keywords cannot appear unescaped as package segments (`package
    // com.example.object`).
    private val KOTLIN_HARD_KEYWORDS: Set<String> =
        setOf(
            "as",
            "break",
            "class",
            "continue",
            "do",
            "else",
            "false",
            "for",
            "fun",
            "if",
            "in",
            "interface",
            "is",
            "null",
            "object",
            "package",
            "return",
            "super",
            "this",
            "throw",
            "true",
            "try",
            "typealias",
            "typeof",
            "val",
            "var",
            "when",
            "while",
        )

    /**
     * The starter's design system. [None] is the default: Crow's core components need no design
     * system, so a new app starts with only `crow-ui` and adds one when it wants ready-made
     * components.
     */
    internal enum class DesignSystem(
        /**
         * The starter screen's light and dark background, written as `android.background` and
         * `android.backgroundDark` so the launch window and status bar icons match the first frame.
         */
        val windowBackgrounds: Pair<String, String>
    ) {
        /** The core starter's own Paper and Ink. */
        None("#FAF9F7" to "#1C1B1F"),
        /** Material 3's baseline `background`. */
        Material3("#FEF7FF" to "#141218"),
        /** Lens's default background. */
        Lens("#FFFFFF" to "#09090B"),
    }

    /**
     * kotlin-test matches the Kotlin compiler the toolchain pins (crow.kotlinVersion's default).
     */
    private val KOTLIN_TEST_VERSION: String = CrowToolchainConfig().kotlinVersion

    /**
     * Primary Maven repository for all Crow libraries and Gradle plugins (stable releases and
     * release candidates alike). Included by default in `RepositorySpec.DEFAULTS` for `crow-build`
     * and generated in `settings.gradle.kts` for `crow new --gradle`.
     */
    internal const val CROW_MAVEN_REPOSITORY: String = "https://maven.crow.build"

    /**
     * The `settings.gradle.kts` entry for [CROW_MAVEN_REPOSITORY]. Gradle asks repositories in
     * order, so an unfiltered entry listed first would be asked for every dependency (AGP, Kotlin,
     * third-party libraries): slower cold resolution, and whoever controls the repository could
     * serve any artifact. The content filter limits it to Crow's own groups (`build.crow` and the
     * plugin markers `build.crow.app` / `build.crow.routes`).
     */
    internal const val CROW_MAVEN_GRADLE_ENTRY: String =
        """maven("$CROW_MAVEN_REPOSITORY") { content { includeGroupAndSubgroups("build.crow") } }"""

    /**
     * A version with a pre-release suffix (`0.1.0-rc.1`, `0.1.0-dryrun.2`), not a stable `X.Y.Z`.
     */
    internal fun isPreRelease(crowVersion: String): Boolean = '-' in crowVersion

    internal data class Request(
        val name: String,
        val designSystem: DesignSystem = DesignSystem.None,
        val routes: Boolean = false,
        val inject: Boolean = false,
        val toml: Boolean = false,
        val gradle: Boolean = false,
        val dir: String? = null,
        val packageName: String? = null,
        val cwd: File = File("."),
    )

    internal data class Result(
        val projectDir: File,
        val packageName: String,
        val createdFiles: List<File>,
    )

    /**
     * Handles a `build/new` JSON-RPC request from `CrowDaemonServer`. [crowVersion] is the daemon's
     * own version, written into the manifest so a new project starts on the toolchain that made it.
     */
    fun handleRpc(params: ConfigNode.ObjectNode, crowVersion: String): ConfigNode.ObjectNode {
        val name =
            (params.entries["name"] as? ConfigNode.StringNode)?.value?.trim()?.takeIf {
                it.isNotEmpty()
            } ?: throw IllegalArgumentException("Missing 'name' parameter for 'crow new'")
        val designSystemRaw =
            (params.entries["designSystem"] as? ConfigNode.StringNode)?.value?.trim()?.lowercase()
                ?: "none"
        val designSystem =
            when (designSystemRaw) {
                "none" -> DesignSystem.None
                "material3" -> DesignSystem.Material3
                "lens" -> DesignSystem.Lens
                else ->
                    throw IllegalArgumentException(
                        "Invalid 'designSystem' '$designSystemRaw' " +
                            "(expected 'none', 'material3', or 'lens')"
                    )
            }
        val routes = (params.entries["routes"] as? ConfigNode.BoolNode)?.value ?: false
        val inject = (params.entries["inject"] as? ConfigNode.BoolNode)?.value ?: false
        val toml = (params.entries["toml"] as? ConfigNode.BoolNode)?.value ?: false
        val gradle = (params.entries["gradle"] as? ConfigNode.BoolNode)?.value ?: false
        val dir =
            (params.entries["dir"] as? ConfigNode.StringNode)?.value?.takeIf { it.isNotBlank() }
        val pkg =
            (params.entries["package"] as? ConfigNode.StringNode)?.value?.takeIf { it.isNotBlank() }
        val cwd =
            (params.entries["cwd"] as? ConfigNode.StringNode)
                ?.value
                ?.takeIf { it.isNotBlank() }
                ?.let(::File) ?: File(".")

        val res =
            scaffold(
                Request(
                    name = name,
                    designSystem = designSystem,
                    routes = routes,
                    inject = inject,
                    toml = toml,
                    gradle = gradle,
                    dir = dir,
                    packageName = pkg,
                    cwd = cwd,
                ),
                crowVersion = crowVersion,
            )
        val output = buildString {
            appendLine("Created Crow project '${name}' in ${res.projectDir.absolutePath}")
            for (f in res.createdFiles) {
                val rel = runCatching { f.relativeTo(res.projectDir).path }.getOrElse { f.name }
                appendLine("  + $rel")
            }
            append("Next: cd ${res.projectDir.absolutePath} && crow build")
        }
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "createdFiles" to
                    ConfigNode.ArrayNode(
                        res.createdFiles.map { ConfigNode.StringNode(it.absolutePath) }
                    ),
                "exitCode" to ConfigNode.IntNode(0L),
                "ok" to ConfigNode.BoolNode(true),
                "output" to ConfigNode.StringNode(output),
                "package" to ConfigNode.StringNode(res.packageName),
                "projectDir" to ConfigNode.StringNode(res.projectDir.absolutePath),
            )
        )
    }

    /**
     * Scaffolds a new Crow project according to [request] and returns the created directory and
     * files.
     */
    fun scaffold(
        request: Request,
        crowVersion: String,
        agpVersion: String = CrowVersion.AGP,
    ): Result {
        require(VALID_NAME.matches(request.name)) {
            "Invalid project name '${request.name}'. Use letters, digits, '-' or '_', starting with a letter."
        }
        val pkgSegment = request.name.lowercase().replace(Regex("[^a-z0-9]"), "")
        val explicitPackage = request.packageName?.takeIf { it.isNotBlank() }
        val packageName = explicitPackage ?: "com.example.$pkgSegment"
        require(VALID_PACKAGE.matches(packageName)) {
            "Invalid package name '$packageName'. Use lowercase dot-separated segments (e.g. com.example.myapp)."
        }
        val keywordSegment = packageName.split('.').firstOrNull { it in KOTLIN_HARD_KEYWORDS }
        if (keywordSegment != null) {
            if (explicitPackage == null) {
                throw IllegalArgumentException(
                    "Derived package '$packageName' contains Kotlin keyword '$keywordSegment'. " +
                        "Pass an explicit package with --package (e.g. --package com.example.${pkgSegment}app)."
                )
            } else {
                throw IllegalArgumentException(
                    "Invalid package name '$packageName': segment '$keywordSegment' is a Kotlin keyword. " +
                        "Pass a different --package without Kotlin keywords."
                )
            }
        }

        val parentDir =
            if (request.dir != null) {
                val d = File(request.dir)
                if (d.isAbsolute) d else File(request.cwd, request.dir)
            } else {
                request.cwd
            }
        val targetDir = File(parentDir, request.name).canonicalFile
        require(!targetDir.exists() || targetDir.list().isNullOrEmpty()) {
            "Target directory already exists and is not empty: ${targetDir.absolutePath}"
        }
        targetDir.mkdirs()

        val displayTitle =
            request.name
                .split('-', '_')
                .filter { it.isNotBlank() }
                .joinToString(" ") { part -> part.replaceFirstChar { it.uppercaseChar() } }
        val classPrefix = displayTitle.replace(" ", "")
        val pkgPath = packageName.replace('.', '/')

        val created = ArrayList<File>()
        fun write(relativePath: String, content: String) {
            val f = File(targetDir, relativePath)
            f.parentFile.mkdirs()
            f.writeText(content)
            created.add(f)
        }

        if (request.toml) {
            write("crow.toml", renderCrowToml(request, packageName, displayTitle, crowVersion))
        } else {
            write("crow.jsonc", renderCrowJsonc(request, packageName, displayTitle, crowVersion))
        }
        // The APP-STRUCTURE.md layout from the first file: the app's entry in App.kt, a feature
        // package (its screen and its plain state class), and a plain JVM test of that class.
        write(
            "src/main/kotlin/$pkgPath/App.kt",
            renderAppSource(request, packageName, displayTitle, classPrefix),
        )
        write(
            "src/main/kotlin/$pkgPath/home/HomeScreen.kt",
            renderHomeScreen(request, packageName, displayTitle),
        )
        write("src/main/kotlin/$pkgPath/home/Counter.kt", renderCounter(request, packageName))
        write(
            "src/test/kotlin/$pkgPath/home/CounterTest.kt",
            renderCounterTest(request, packageName),
        )
        write(
            "src/test/kotlin/$pkgPath/home/HomeScreenTest.kt",
            renderHomeScreenTest(request, packageName, classPrefix),
        )
        if (request.routes) {
            write("src/main/kotlin/$pkgPath/routes/index.kt", renderIndexRoute(packageName))
        }
        // Adaptive launcher icon so Play Store accepts bundles from `crow new` on.
        write(
            "src/main/res/mipmap-anydpi-v26/ic_launcher.xml",
            renderAdaptiveLauncherIcon(),
        )
        write(
            "src/main/res/drawable/ic_launcher_background.xml",
            renderLauncherIconBackground(request.designSystem),
        )
        write(
            "src/main/res/drawable/ic_launcher_foreground.xml",
            renderLauncherIconForeground(request.designSystem),
        )
        // Agent-ready project files: portable `crow` command, zero machine-specific paths.
        write("AGENTS.md", renderAgentsMd(request.name, packageName))
        write("CLAUDE.md", "@AGENTS.md\n")
        write(".mcp.json", renderMcpJson())
        write(".claude/settings.json", renderClaudeSettingsJson())
        write(".codex/config.toml", renderCodexConfigToml())
        write("opencode.json", renderOpenCodeJson())
        if (request.gradle) {
            write("build.gradle.kts", renderBuildGradleKts(crowVersion, agpVersion))
            write("settings.gradle.kts", renderSettingsGradleKts(request.name, crowVersion))
            write("gradle.properties", renderGradleProperties())
            write("src/test/resources/robolectric.properties", renderRobolectricProperties())
        }
        write(".gitignore", renderGitIgnore(request.gradle))

        return Result(
            projectDir = targetDir,
            packageName = packageName,
            createdFiles = created,
        )
    }

    private fun renderCrowJsonc(
        req: Request,
        packageName: String,
        displayTitle: String,
        crowVersion: String,
    ): String = buildString {
        appendLine("{")
        appendLine("""  "${'$'}schema": "https://crow.build/schemas/crow.v1.schema.json",""")
        appendLine("""  "schemaVersion": 1,""")
        appendLine("""  "name": "${req.name}",""")
        appendLine("""  "version": "1.0.0",""")
        appendLine("""  "package": "$packageName",""")
        appendLine()
        appendLine("""  // Crow toolchain & BOM alignment""")
        appendLine("""  "crow": "$crowVersion",""")
        appendLine("""  "targets": ["android"],""")
        appendLine()
        appendLine("""  "android": {""")
        appendLine("""    "applicationId": "$packageName",""")
        appendLine("""    "minSdk": 26,""")
        appendLine("""    "compileSdk": 36,""")
        appendLine("""    "targetSdk": 36,""")
        appendLine("""    "versionCode": 1,""")
        appendLine("""    "label": "$displayTitle",""")
        val (light, dark) = req.designSystem.windowBackgrounds
        appendLine(
            """    // Window color before the first frame; it also sets the status bar icon color."""
        )
        appendLine("""    "background": "$light",""")
        appendLine("""    "backgroundDark": "$dark",""")
        appendLine("""  },""")
        if (req.routes) {
            appendLine()
            appendLine("""  "routes": {""")
            appendLine("""    "enabled": true,""")
            appendLine("""  },""")
        }
        appendLine()
        appendLine("""  "dependencies": {""")
        appendLine("""    "build.crow:crow-ui": "bom",""")
        when (req.designSystem) {
            DesignSystem.Material3 -> appendLine("""    "build.crow:crow-material3": "bom",""")
            DesignSystem.Lens -> appendLine("""    "build.crow:crow-lens": "bom",""")
            DesignSystem.None -> Unit
        }
        if (req.routes) appendLine("""    "build.crow:crow-router": "bom",""")
        if (req.inject) appendLine("""    "build.crow:crow-inject": "bom",""")
        appendLine("""  },""")
        appendLine()
        appendLine(
            """  // For `crow test`: plain JVM unit tests and headless Robolectric UI tests (src/test/kotlin)."""
        )
        appendLine("""  "testDependencies": {""")
        appendLine("""    "build.crow:crow-runtime-test": "bom",""")
        appendLine("""    "build.crow:crow-ui-test": "bom",""")
        appendLine("""    "org.jetbrains.kotlin:kotlin-test-junit": "$KOTLIN_TEST_VERSION",""")
        appendLine("""  },""")
        appendLine("}")
    }

    private fun renderCrowToml(
        req: Request,
        packageName: String,
        displayTitle: String,
        crowVersion: String,
    ): String = buildString {
        appendLine("schemaVersion = 1")
        appendLine("""name = "${req.name}"""")
        appendLine("""version = "1.0.0"""")
        appendLine("""package = "$packageName"""")
        appendLine("""crow = "$crowVersion"""")
        appendLine("""targets = ["android"]""")
        appendLine()
        appendLine("[android]")
        appendLine("""applicationId = "$packageName"""")
        appendLine("minSdk = 26")
        appendLine("compileSdk = 36")
        appendLine("targetSdk = 36")
        appendLine("versionCode = 1")
        appendLine("""label = "$displayTitle"""")
        val (light, dark) = req.designSystem.windowBackgrounds
        appendLine("# Window color before the first frame; it also sets the status bar icon color.")
        appendLine("""background = "$light"""")
        appendLine("""backgroundDark = "$dark"""")
        if (req.routes) {
            appendLine()
            appendLine("[routes]")
            appendLine("enabled = true")
        }
        appendLine()
        appendLine("[dependencies]")
        appendLine(""""build.crow:crow-ui" = "bom"""")
        when (req.designSystem) {
            DesignSystem.Material3 -> appendLine(""""build.crow:crow-material3" = "bom"""")
            DesignSystem.Lens -> appendLine(""""build.crow:crow-lens" = "bom"""")
            DesignSystem.None -> Unit
        }
        if (req.routes) appendLine(""""build.crow:crow-router" = "bom"""")
        if (req.inject) appendLine(""""build.crow:crow-inject" = "bom"""")
        appendLine()
        appendLine("[testDependencies]")
        appendLine(""""build.crow:crow-runtime-test" = "bom"""")
        appendLine(""""build.crow:crow-ui-test" = "bom"""")
        appendLine(""""org.jetbrains.kotlin:kotlin-test-junit" = "$KOTLIN_TEST_VERSION"""")
    }

    /**
     * The app's entry: `@CrowApp`, the theme and navigation, and with `--inject` the process graph.
     */
    private fun renderAppSource(
        req: Request,
        packageName: String,
        displayTitle: String,
        classPrefix: String,
    ): String = buildString {
        val theme =
            when (req.designSystem) {
                DesignSystem.None -> null
                DesignSystem.Material3 -> "MaterialTheme"
                DesignSystem.Lens -> "LensTheme"
            }
        appendLine("package $packageName")
        appendLine()
        val imports = sortedSetOf("crow.runtime.CrowApp", "crow.runtime.Preview", "crow.runtime.Ui")
        when (req.designSystem) {
            DesignSystem.None -> Unit
            DesignSystem.Material3 -> imports += "crow.material3.MaterialTheme"
            DesignSystem.Lens -> imports += "crow.lens.LensTheme"
        }
        if (req.routes) {
            imports += "crow.router.Router"
            imports += "crow.router.RouterHost"
            imports += "$packageName.routes.Routes"
        } else {
            imports += "$packageName.home.HomeScreen"
        }
        if (req.inject) {
            imports +=
                listOf(
                    "crow.inject.AppGraph",
                    "crow.inject.InjectHost",
                    "crow.inject.createGraph",
                    "crow.runtime.CrowApplication",
                    "crow.runtime.Once",
                    "crow.signals.onCleanup",
                )
        }
        for (i in imports) appendLine("import $i")
        appendLine()
        if (req.inject) {
            appendLine(
                "/** The app's dependencies. `@Inject` classes, like `Counter`, join it on their own. */"
            )
            val appGraphLine = "@AppGraph interface ${classPrefix}Graph"
            if (appGraphLine.length <= 100) {
                appendLine(appGraphLine)
            } else {
                appendLine("@AppGraph")
                appendLine("interface ${classPrefix}Graph")
            }
            appendLine()
            // The graph belongs to the process, not to a window: built in @Ui fun App() it would be
            // rebuilt, and its App-scoped state lost, every time the activity is recreated.
            appendLine("/** Created once per process, so App-scoped state outlives any window. */")
            val factorySig = "fun createAppGraph(): ${classPrefix}Graph"
            val factoryExpr = "createGraph<${classPrefix}Graph>()"
            val singleLineFactory = "@CrowApplication $factorySig = $factoryExpr"
            val twoLineFactory = "$factorySig = $factoryExpr"
            when {
                singleLineFactory.length <= 100 -> appendLine(singleLineFactory)
                twoLineFactory.length <= 100 -> {
                    appendLine("@CrowApplication")
                    appendLine(twoLineFactory)
                }
                else -> {
                    appendLine("@CrowApplication")
                    appendLine("$factorySig =")
                    appendLine("    $factoryExpr")
                }
            }
            appendLine()
        }
        appendLine("""@CrowApp(label = "$displayTitle")""")
        appendLine("@Ui")
        appendLine(if (req.inject) "fun App(@Once graph: ${classPrefix}Graph) {" else "fun App() {")
        var indent = "    "
        val closers = ArrayDeque<String>()
        if (req.inject) {
            appendLine("${indent}InjectHost(graph) {")
            closers.addFirst("$indent}")
            indent += "    "
        }
        if (theme != null) {
            appendLine("$indent$theme {")
            closers.addFirst("$indent}")
            indent += "    "
        }
        if (req.routes) {
            appendLine("${indent}val router = Router(Routes.table)")
            appendLine("${indent}RouterHost(router)")
        } else {
            appendLine("${indent}HomeScreen()")
        }
        for (closer in closers) appendLine(closer)
        appendLine("}")
        appendLine()
        appendLine("""@Preview(name = "Light · Phone", widthDp = 390, heightDp = 844)""")
        appendLine(
            """@Preview(name = "Dark · Phone", widthDp = 390, heightDp = 844, darkTheme = true)"""
        )
        appendLine("@Ui")
        appendLine("fun AppPreview() {")
        if (req.inject) {
            appendLine(
                "    // A preview owns its graph; swap fakes with createGraph<G> { replace<T>(fake) }."
            )
            appendLine("    val graph = createGraph<${classPrefix}Graph>()")
            appendLine("    onCleanup { graph.close() }")
            appendLine("    App(graph)")
        } else {
            appendLine("    App()")
        }
        appendLine("}")
    }

    /** The home feature's screen, drawing the count. */
    private fun renderHomeScreen(req: Request, packageName: String, displayTitle: String): String =
        if (req.designSystem == DesignSystem.None) {
            renderCoreHomeScreen(req, packageName, displayTitle)
        } else {
            renderDesignSystemHomeScreen(req, packageName, displayTitle)
        }

    /** The home screen on Material 3 or Lens components. */
    private fun renderDesignSystemHomeScreen(
        req: Request,
        packageName: String,
        displayTitle: String,
    ): String = buildString {
        appendLine("package $packageName.home")
        appendLine()
        val imports = sortedSetOf("crow.runtime.Ui", "crow.ui.*")
        imports +=
            if (req.designSystem == DesignSystem.Lens) "crow.lens.Button"
            else "crow.material3.Button"
        if (req.designSystem == DesignSystem.Material3) imports += "crow.material3.Surface"
        imports += counterImports(req)
        for (i in imports) appendLine("import $i")
        appendLine()
        appendLine(homeScreenDoc(req))
        appendLine("@Ui")
        appendLine("fun HomeScreen() {")
        appendCounter(req)
        val body =
            listOf(
                "Column(",
                "    modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),",
                "    verticalArrangement = Arrangement.spacedBy(16.dp),",
                ") {",
                "    Text(\"Welcome to $displayTitle\", style = TextStyle(fontSizeSp = 24f))",
                "    Text(\"Count: ${countRead(req)}\")",
                "    Button(onClick = ${increment(req)}) { Text(\"Increment\") }",
                "}",
            )
        if (req.designSystem == DesignSystem.Material3) {
            appendLine("    Surface(Modifier.fillMaxSize()) {")
            for (l in body) appendLine("        $l")
            appendLine("    }")
        } else {
            for (l in body) appendLine("    $l")
        }
        appendLine("}")
    }

    /**
     * The home screen with no design system: core `crow-ui` components, colors the screen owns that
     * follow dark mode, and a `crow.ui.ButtonBase` styled in place, so the starter shows how to
     * draw without a design system rather than an unstyled one.
     */
    private fun renderCoreHomeScreen(
        req: Request,
        packageName: String,
        displayTitle: String,
    ): String = buildString {
        appendLine("package $packageName.home")
        appendLine()
        val imports =
            sortedSetOf(
                "crow.runtime.Ui",
                "crow.signals.getValue",
                "crow.signals.provideDelegate",
                "crow.style.style",
                "crow.ui.*",
            )
        imports += counterImports(req)
        for (i in imports) appendLine("import $i")
        appendLine()
        appendLine(
            "// No design system: the screen owns its colors. Add crow-material3 or crow-lens to"
        )
        appendLine("// crow.jsonc when you want ready-made components.")
        appendLine("private const val Ink = 0xFF1C1B1F.toInt()")
        appendLine("private const val Paper = 0xFFFAF9F7.toInt()")
        appendLine()
        appendLine(homeScreenDoc(req))
        appendLine("@Ui")
        appendLine("fun HomeScreen() {")
        appendCounter(req)
        val body =
            listOf(
                "val dark = systemDarkTheme()",
                "val ink by { if (dark.value) Paper else Ink }",
                "val paper by { if (dark.value) Ink else Paper }",
                "val buttonStyle = style {",
                "    shape(RoundedCornerShape(12.dp))",
                "    padding(horizontal = 20.dp, vertical = 12.dp)",
                "    background { ink }",
                "    contentColor { paper }",
                "    pressed { alpha(0.8f) }",
                "}",
                "Column(",
                "    modifier = Modifier.fillMaxSize().background(paper).safeDrawingPadding().padding(24.dp),",
                "    verticalArrangement = Arrangement.spacedBy(16.dp),",
                ") {",
                "    Text(\"Welcome to $displayTitle\", style = TextStyle(fontSizeSp = 24f), color = ink)",
                "    Text(\"Count: ${countRead(req)}\", color = ink)",
            ) +
                // ktfmt's own break: the no-DI handler doesn't fit on one line.
                if (req.inject) {
                    listOf(
                        "    ButtonBase(onClick = ${increment(req)}, style = buttonStyle) { Text(\"Increment\") }"
                    )
                } else {
                    listOf(
                        "    ButtonBase(onClick = ${increment(req)}, style = buttonStyle) {",
                        "        Text(\"Increment\")",
                        "    }",
                    )
                } +
                "}"
        for (l in body) appendLine("    $l")
        appendLine("}")
    }

    /**
     * The screen's count. With `--inject` it's an App-scoped `Counter` from the graph. Otherwise
     * it's the lowest rung of the lifetime ladder (APP-STRUCTURE.md §3), a signal in the `@Ui`
     * function, which hot reload keeps; an object built in the body would be rebuilt by every
     * reload.
     */
    private fun StringBuilder.appendCounter(req: Request) {
        if (req.inject) {
            appendLine(
                "    // App-scoped: the count survives leaving the screen and recreating the window."
            )
            appendLine("    val counter = inject<Counter>()")
        } else {
            appendLine(
                "    // Lives as long as the screen, and through hot reloads. To outlive the screen,"
            )
            appendLine("    // move it up the lifetime ladder (APP-STRUCTURE.md §3).")
            appendLine("    var count by signal(0)")
        }
    }

    private fun counterImports(req: Request): List<String> =
        if (req.inject) listOf("crow.inject.inject")
        else listOf("crow.signals.getValue", "crow.signals.setValue", "crow.signals.signal")

    private fun homeScreenDoc(req: Request): String =
        if (req.inject) {
            "/** The home screen. Its state and logic live in [Counter]: this file only draws them. */"
        } else {
            "/** The home screen: it holds the count and draws it; the rules live in [Counter]. */"
        }

    private fun countRead(req: Request): String =
        if (req.inject) "${'$'}{counter.count}" else "${'$'}count"

    private fun increment(req: Request): String =
        if (req.inject) "counter::increment" else "{ count = Counter.next(count) }"

    /** The home feature's state or rules: no UI or Android, so plain JVM tests run it. */
    private fun renderCounter(req: Request, packageName: String): String =
        if (req.inject) renderCounterHolder(packageName) else renderCounterRules(packageName)

    /** Without DI: the rules only. The count itself is a signal in [renderHomeScreen]. */
    private fun renderCounterRules(packageName: String): String = buildString {
        appendLine("package $packageName.home")
        appendLine()
        appendLine(
            "/** The home feature's rules: plain Kotlin, no UI or Android, so JVM tests run them. */"
        )
        appendLine("object Counter {")
        appendLine("    /** The count after one more tap. */")
        appendLine("    fun next(count: Int): Int = count + 1")
        appendLine("}")
    }

    /** With `--inject`: an App-scoped state holder the graph builds once. */
    private fun renderCounterHolder(packageName: String): String = buildString {
        appendLine("package $packageName.home")
        appendLine()
        val imports =
            sortedSetOf(
                "crow.inject.App",
                "crow.inject.Inject",
                "crow.inject.Scoped",
                "crow.signals.getValue",
                "crow.signals.setValue",
                "crow.signals.signal",
            )
        for (i in imports) appendLine("import $i")
        appendLine()
        appendLine(
            "/** How many times the button was tapped. A signal per field: readers update on their own. */"
        )
        appendLine("@Inject")
        appendLine("@Scoped(App::class)")
        appendLine("class Counter {")
        appendLine("    var count by signal(0)")
        appendLine("        private set")
        appendLine()
        appendLine("    fun increment() {")
        appendLine("        count += 1")
        appendLine("    }")
        appendLine("}")
    }

    private fun renderCounterTest(req: Request, packageName: String): String = buildString {
        appendLine("package $packageName.home")
        appendLine()
        appendLine("import kotlin.test.Test")
        appendLine("import kotlin.test.assertEquals")
        appendLine()
        appendLine(
            "/** Run with `crow test`: state and logic are plain classes, so no device or emulator. */"
        )
        appendLine("class CounterTest {")
        appendLine("    @Test")
        appendLine("    fun eachTapCountsOnce() {")
        if (req.inject) {
            appendLine("        val counter = Counter()")
            appendLine("        counter.increment()")
            appendLine("        counter.increment()")
            appendLine("        assertEquals(2, counter.count)")
        } else {
            appendLine("        assertEquals(1, Counter.next(0))")
            appendLine("        assertEquals(2, Counter.next(Counter.next(0)))")
        }
        appendLine("    }")
        appendLine("}")
    }

    private fun renderHomeScreenTest(
        req: Request,
        packageName: String,
        classPrefix: String,
    ): String = buildString {
        appendLine("package $packageName.home")
        appendLine()
        val imports =
            sortedSetOf(
                "crow.ui.test.headless",
                "kotlin.test.Test",
                "kotlin.test.assertNotNull",
                "org.junit.runner.RunWith",
                "org.robolectric.RobolectricTestRunner",
            )
        when (req.designSystem) {
            DesignSystem.None -> Unit
            DesignSystem.Material3 -> imports += "crow.material3.MaterialTheme"
            DesignSystem.Lens -> imports += "crow.lens.LensTheme"
        }
        if (req.inject) {
            imports += "$packageName.${classPrefix}Graph"
            imports += "crow.inject.InjectHost"
            imports += "crow.inject.createGraph"
            imports += "crow.signals.onCleanup"
        }
        for (i in imports) appendLine("import $i")
        appendLine()
        appendLine(
            "/** Run with `crow test`: renders the real Crow UI tree headlessly with no emulator. */"
        )
        appendLine("@RunWith(RobolectricTestRunner::class)")
        appendLine("class HomeScreenTest {")
        appendLine("    @Test")
        appendLine("    fun tappingIncrementUpdatesCount() {")
        val screenCall =
            when (req.designSystem) {
                DesignSystem.None -> "HomeScreen()"
                DesignSystem.Material3 -> "MaterialTheme { HomeScreen() }"
                DesignSystem.Lens -> "LensTheme { HomeScreen() }"
            }
        if (req.inject) {
            appendLine("        headless {")
            appendLine("            val graph = createGraph<${classPrefix}Graph>()")
            appendLine("            onCleanup { graph.close() }")
            appendLine("            InjectHost(graph) { $screenCall }")
            appendLine("        }")
            appendLine("            .use { app ->")
            appendLine("                app.settle()")
            appendLine("                assertNotNull(app.findOrNull(\"Count: 0\"))")
            appendLine("                app.tap(\"Increment\")")
            appendLine("                app.settle()")
            appendLine("                assertNotNull(app.findOrNull(\"Count: 1\"))")
            appendLine("            }")
        } else {
            appendLine("        headless { $screenCall }")
            appendLine("            .use { app ->")
            appendLine("                app.settle()")
            appendLine("                assertNotNull(app.findOrNull(\"Count: 0\"))")
            appendLine("                app.tap(\"Increment\")")
            appendLine("                app.settle()")
            appendLine("                assertNotNull(app.findOrNull(\"Count: 1\"))")
            appendLine("            }")
        }
        appendLine("    }")
        appendLine("}")
    }

    /** The `/` page: routes stay thin, the screen lives in its feature package. */
    private fun renderIndexRoute(packageName: String): String = buildString {
        appendLine("package $packageName.routes")
        appendLine()
        val imports =
            sortedSetOf("$packageName.home.HomeScreen", "crow.router.Page", "crow.runtime.Ui")
        for (i in imports) appendLine("import $i")
        appendLine()
        appendLine("@Page")
        appendLine("@Ui")
        appendLine("fun IndexPage() {")
        appendLine("    HomeScreen()")
        appendLine("}")
    }

    /**
     * Minimal Gradle build file (`BUILD-PATHS.md §3`): `build.crow.app` reads `crow.jsonc` (or
     * `crow.toml`) as the single source of truth — including `routes.enabled`, dependencies,
     * `crow-compiler`, and release R8/signing. `com.android.application` is declared alongside it
     * because `build.crow.app` compiles against AGP without bundling its own copy.
     */
    private fun renderBuildGradleKts(crowVersion: String, agpVersion: String): String =
        buildString {
            appendLine("plugins {")
            appendLine("""    id("com.android.application") version "$agpVersion"""")
            appendLine("""    id("build.crow.app") version "$crowVersion"""")
            appendLine("}")
        }

    /**
     * Gradle settings pointing at `https://maven.crow.build` (Crow's primary repository for both
     * stable releases and pre-releases), Google Maven, Maven Central, and Gradle Plugin Portal.
     */
    private fun renderSettingsGradleKts(name: String, crowVersion: String): String = buildString {
        appendLine("pluginManagement {")
        appendLine("    repositories {")
        appendLine("        // Crow plugins and libraries (all releases and pre-releases), and nothing else.")
        appendLine("        $CROW_MAVEN_GRADLE_ENTRY")
        appendLine("        google()")
        appendLine("        mavenCentral()")
        appendLine("        gradlePluginPortal()")
        appendLine("    }")
        appendLine("}")
        appendLine()
        appendLine("dependencyResolutionManagement {")
        appendLine("    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS")
        appendLine("    repositories {")
        appendLine("        $CROW_MAVEN_GRADLE_ENTRY")
        appendLine("        google()")
        appendLine("        mavenCentral()")
        appendLine("    }")
        appendLine("}")
        appendLine()
        appendLine("""rootProject.name = "$name"""")
    }

    private fun renderGradleProperties(): String = buildString {
        appendLine("org.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8")
        appendLine("org.gradle.caching=true")
        appendLine("org.gradle.configuration-cache=true")
        appendLine("kotlin.code.style=official")
    }

    private fun renderRobolectricProperties(): String = buildString {
        appendLine("sdk=35")
        appendLine("graphicsMode=NATIVE")
    }

    private fun renderAdaptiveLauncherIcon(): String =
        """
        <?xml version="1.0" encoding="utf-8"?>
        <adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
            <background android:drawable="@drawable/ic_launcher_background" />
            <foreground android:drawable="@drawable/ic_launcher_foreground" />
        </adaptive-icon>
        """
            .trimIndent() + "\n"

    private fun renderLauncherIconBackground(designSystem: DesignSystem): String {
        val fill =
            when (designSystem) {
                DesignSystem.None -> "#1C1B1F"
                DesignSystem.Material3 -> "#6750A4"
                DesignSystem.Lens -> "#09090B"
            }
        return """
            <?xml version="1.0" encoding="utf-8"?>
            <vector xmlns:android="http://schemas.android.com/apk/res/android"
                android:width="108dp"
                android:height="108dp"
                android:viewportWidth="108"
                android:viewportHeight="108">
                <path
                    android:fillColor="$fill"
                    android:pathData="M0,0h108v108h-108z" />
            </vector>
            """
            .trimIndent() + "\n"
    }

    private fun renderLauncherIconForeground(designSystem: DesignSystem): String {
        val stroke =
            when (designSystem) {
                DesignSystem.None -> "#FAF9F7"
                DesignSystem.Material3 -> "#FFFFFF"
                DesignSystem.Lens -> "#FAFAFA"
            }
        return """
            <?xml version="1.0" encoding="utf-8"?>
            <vector xmlns:android="http://schemas.android.com/apk/res/android"
                android:width="108dp"
                android:height="108dp"
                android:viewportWidth="108"
                android:viewportHeight="108">
                <path
                    android:fillColor="$stroke"
                    android:pathData="M54,30 C67.25,30 78,40.75 78,54 C78,67.25 67.25,78 54,78 C40.75,78 30,67.25 30,54 C30,40.75 40.75,30 54,30 Z M54,42 C47.37,42 42,47.37 42,54 C42,60.63 47.37,66 54,66 C60.63,66 66,60.63 66,54 C66,47.37 60.63,42 54,42 Z" />
            </vector>
            """
            .trimIndent() + "\n"
    }

    private fun renderAgentsMd(name: String, packageName: String): String =
        """
        # $name — Agent Guide

        This is a Crow Android app (`$packageName`). Use the `crow` MCP server (preconfigured in `.mcp.json`, `.codex/config.toml` and `opencode.json`) or the `crow` CLI to develop, inspect, test, and ship it.

        ## Development loop

        1. **Start the headless device:** run `crow dev --headless` (or call `crow_session` with `action: "start"`).
        2. **See the screen:** call `crow_snapshot` (or `crow inspect snapshot`) to read the semantic tree, and `crow_screenshot` (or `crow inspect screenshot --out shot.png`) to inspect pixels.
        3. **Drive the app:** call `crow_act` with steps such as `{"action": "press", "target": "c4"}` or `{"action": "setText", "target": "c3", "text": "84.50"}`, using refs or labels from `crow_snapshot` (the CLI spells these `crow act tap|type|scroll|back|wait`). Each call returns the settled diff, and the screen too with `screenshot: true`.
        4. **Edit and reload:** edit Kotlin or resource files, then call `crow_hot_reload` (with `screenshot: true` to reload and verify in one call).
        5. **Verify:** run `crow test` for plain-JVM logic tests and headless UI tests (`HomeScreenTest.kt`).
        6. **Ship:** before your first release, set a real `package` / `applicationId` (Google Play rejects `com.example.*`, so pass `--package com.yourorg.app` or update `crow.jsonc`), generate an upload key with `crow keys new`, build with `crow build --release --bundle`, and publish with `crow publish`.

        ## Rules

        - Never commit `keystore.properties`, `*.jks`, `*.keystore`, or `*service-account*.json`.
        - Prefer semantic targets (labels, refs, `kind:...`) over raw coordinates.
        """
            .trimIndent() + "\n"

    private fun renderMcpJson(): String =
        """
        {
          "mcpServers": {
            "crow": {
              "command": "crow",
              "args": ["mcp"]
            }
          }
        }
        """
            .trimIndent() + "\n"

    private fun renderClaudeSettingsJson(): String =
        """
        {
          "enableAllProjectMcpServers": true,
          "enabledMcpjsonServers": ["crow"]
        }
        """
            .trimIndent() + "\n"

    private fun renderCodexConfigToml(): String =
        """
        [mcp_servers.crow]
        command = "crow"
        args = ["mcp"]
        """
            .trimIndent() + "\n"

    // OpenCode reads neither `.mcp.json` nor Codex's file: its project config is `opencode.json`,
    // where a stdio server is `type: "local"` with the whole command line in one array.
    private fun renderOpenCodeJson(): String =
        """
        {
          "${'$'}schema": "https://opencode.ai/config.json",
          "mcp": {
            "crow": {
              "type": "local",
              "command": ["crow", "mcp"],
              "enabled": true
            }
          }
        }
        """
            .trimIndent() + "\n"

    private fun renderGitIgnore(gradle: Boolean): String = buildString {
        appendLine(".crow/")
        appendLine(".idea/")
        appendLine("build/")
        appendLine("local.properties")
        appendLine("*.iml")
        appendLine("keystore.properties")
        appendLine("*.keystore")
        appendLine("*.jks")
        appendLine("*service-account*.json")
        if (gradle) {
            appendLine(".gradle/")
        }
    }
}
