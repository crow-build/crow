package crow.build.lsp

import crow.build.android.K2BuildCompiler
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.toCanonicalJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrowLspServerTest {

    @get:Rule val tmp: TemporaryFolder = TemporaryFolder()

    private fun frame(obj: ConfigNode.ObjectNode): ByteArray {
        val body = obj.toCanonicalJson().toByteArray(StandardCharsets.UTF_8)
        val header = "Content-Length: ${body.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        return header + body
    }

    private fun parseFrames(bytes: ByteArray): List<ConfigNode.ObjectNode> {
        val out = ArrayList<ConfigNode.ObjectNode>()
        var pos = 0
        while (pos < bytes.size) {
            val headerEnd = indexOfHeaderEnd(bytes, pos)
            if (headerEnd < 0) break
            val headerStr = String(bytes, pos, headerEnd - pos, StandardCharsets.US_ASCII)
            val lenLine = headerStr.lines().first { it.lowercase().startsWith("content-length:") }
            val contentLen = lenLine.substringAfter(":").trim().toInt()
            val bodyStart = headerEnd + 4
            val bodyStr = String(bytes, bodyStart, contentLen, StandardCharsets.UTF_8)
            out.add(JsoncParser.parseObject(bodyStr, "lsp-response"))
            pos = bodyStart + contentLen
        }
        return out
    }

    private fun indexOfHeaderEnd(bytes: ByteArray, start: Int): Int {
        for (i in start..bytes.size - 4) {
            if (
                bytes[i] == '\r'.code.toByte() &&
                    bytes[i + 1] == '\n'.code.toByte() &&
                    bytes[i + 2] == '\r'.code.toByte() &&
                    bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    private fun obj(vararg pairs: Pair<String, ConfigNode>): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(linkedMapOf(*pairs))

    private fun buildInput(vararg messages: ConfigNode.ObjectNode): ByteArray {
        val baos = ByteArrayOutputStream()
        for (m in messages) baos.write(frame(m))
        return baos.toByteArray()
    }

    @Test
    fun initializeCapabilitiesShutdownAndExitCodes() {
        val projectDir = tmp.newFolder("lsp-lifecycle")
        val input =
            buildInput(
                obj(
                    "id" to ConfigNode.IntNode(1L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("initialize"),
                    "params" to
                        obj("rootUri" to ConfigNode.StringNode(projectDir.toURI().toString())),
                ),
                obj(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("initialized"),
                    "params" to obj(),
                ),
                obj(
                    "id" to ConfigNode.IntNode(2L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("unknown/method"),
                    "params" to obj(),
                ),
                obj(
                    "id" to ConfigNode.IntNode(3L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("shutdown"),
                ),
                obj(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("exit"),
                ),
            )
        val outBytes = ByteArrayOutputStream()
        val exitCode =
            CrowLspServer(defaultWorkspaceDir = projectDir).use { server ->
                server.serve(ByteArrayInputStream(input), outBytes)
            }
        assertEquals(0, exitCode)
        val frames = parseFrames(outBytes.toByteArray())
        assertEquals(3, frames.size, "Notifications must not produce responses; got $frames")

        val initResult = frames[0].entries["result"] as ConfigNode.ObjectNode
        val caps = initResult.entries["capabilities"] as ConfigNode.ObjectNode
        assertTrue((caps.entries["hoverProvider"] as ConfigNode.BoolNode).value)
        assertTrue((caps.entries["definitionProvider"] as ConfigNode.BoolNode).value)
        assertNotNull(caps.entries["completionProvider"])
        assertNotNull(caps.entries["codeActionProvider"])

        val unknownErr = frames[1].entries["error"] as ConfigNode.ObjectNode
        assertEquals(-32601L, (unknownErr.entries["code"] as ConfigNode.IntNode).value)

        assertTrue(frames[2].entries["result"] is ConfigNode.NullNode)

        // Exit without shutdown returns 1.
        val ungracefulInput =
            buildInput(
                obj(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("exit"),
                )
            )
        val ungracefulCode =
            CrowLspServer(defaultWorkspaceDir = projectDir).use {
                it.serve(ByteArrayInputStream(ungracefulInput), ByteArrayOutputStream())
            }
        assertEquals(1, ungracefulCode)
    }

    private data class OpenLogs(val stderr: String, val logMessages: List<String>)

    /**
     * Opens one Kotlin file in [projectDir] and returns both stderr output and any LSP
     * `window/logMessage` notifications sent to the client.
     */
    private fun logsOfOpening(
        projectDir: File,
        configure: (CrowLspServer) -> Unit = {},
    ): OpenLogs {
        val file = File(projectDir, "src/Screen.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\n\nfun screen() = 1\n")
        }
        val input =
            buildInput(
                obj(
                    "id" to ConfigNode.IntNode(1L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("initialize"),
                    "params" to
                        obj("rootUri" to ConfigNode.StringNode(projectDir.toURI().toString())),
                ),
                obj(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("textDocument/didOpen"),
                    "params" to
                        obj(
                            "textDocument" to
                                obj(
                                    "languageId" to ConfigNode.StringNode("kotlin"),
                                    "text" to ConfigNode.StringNode(file.readText()),
                                    "uri" to
                                        ConfigNode.StringNode(
                                            file.canonicalFile.toURI().toString()
                                        ),
                                    "version" to ConfigNode.IntNode(1L),
                                )
                        ),
                ),
                obj(
                    "id" to ConfigNode.IntNode(2L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("shutdown"),
                ),
                obj(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("exit"),
                ),
            )
        val out = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val previousErr = System.err
        System.setErr(java.io.PrintStream(stderr, true, StandardCharsets.UTF_8))
        try {
            CrowLspServer(defaultWorkspaceDir = projectDir, asyncDiagnostics = false).use {
                configure(it)
                it.serve(ByteArrayInputStream(input), out)
            }
        } finally {
            System.setErr(previousErr)
        }
        val logMessages =
            parseFrames(out.toByteArray())
                .filter {
                    (it.entries["method"] as? ConfigNode.StringNode)?.value == "window/logMessage"
                }
                .mapNotNull { frame ->
                    ((frame.entries["params"] as? ConfigNode.ObjectNode)?.entries?.get("message")
                            as? ConfigNode.StringNode)
                        ?.value
                }
        return OpenLogs(stderr.toString(StandardCharsets.UTF_8), logMessages)
    }

    // Without the manifest or its dependencies there is no library classpath, so every library
    // import shows as unresolved: both stderr and the LSP client's log must say why.

    @Test
    fun anInvalidManifestIsReportedOnStderrInsteadOfSilentlyDroppingDependencies() {
        val projectDir = tmp.newFolder("lsp-bad-manifest")
        File(projectDir, "crow.jsonc")
            .writeText("""{ "schemaVersion": 1, "name": "x", "package": "demo", "crow": "0" }""")
        val logs = logsOfOpening(projectDir)
        assertTrue("crow lsp: couldn't load the manifest in" in logs.stderr, logs.stderr)
        assertTrue("Package must be lowercase dot-separated segments" in logs.stderr, logs.stderr)
        assertTrue(
            logs.logMessages.any {
                "crow lsp: couldn't load the manifest in" in it &&
                    "Package must be lowercase dot-separated segments" in it
            },
            "expected window/logMessage for invalid manifest, got: ${logs.logMessages}",
        )
    }

    @Test
    fun aFailedDependencyResolutionIsReportedOnStderr() {
        val projectDir = tmp.newFolder("lsp-offline")
        File(projectDir, "crow.jsonc")
            .writeText(
                """{ "schemaVersion": 1, "name": "x", "package": "com.example.x", "crow": "0.1.0",
                |  "android": { "applicationId": "com.example.x", "minSdk": 26, "compileSdk": 36,
                |    "targetSdk": 36 } }"""
                    .trimMargin()
            )
        val logs =
            logsOfOpening(projectDir) { server ->
                server.dependencyResolver = { _, _, _ -> error("repository unreachable") }
            }
        assertTrue("crow lsp: couldn't resolve the dependencies of" in logs.stderr, logs.stderr)
        assertTrue("repository unreachable" in logs.stderr, logs.stderr)
        assertTrue(
            logs.logMessages.any {
                "crow lsp: couldn't resolve the dependencies of" in it &&
                    "repository unreachable" in it
            },
            "expected window/logMessage for failed dependency resolution, got: ${logs.logMessages}",
        )
    }

    @Test
    fun liveDiagnosticsDetectCR1001AndCodeActionFixesItWithoutMutatingDisk() {
        val projectDir = tmp.newFolder("lsp-diag-project")
        val srcDir = File(projectDir, "src").apply { mkdirs() }
        val screenFile = File(srcDir, "CounterScreen.kt")
        val diskCleanSource =
            """
            package com.example.lsp

            import crow.runtime.Ui
            import crow.signals.getValue
            import crow.signals.provideDelegate
            import crow.signals.signal

            @Ui
            fun CounterScreen() {
                val count = signal(0)
                val doubled by { count.value * 2 }
                println(doubled)
            }
            """
                .trimIndent()
        screenFile.writeText(diskCleanSource)
        val docUri = screenFile.canonicalFile.toURI().toString()

        // Unsaved overlay introduces CR1001 (`val doubled = count.value * 2` on 0-based line 10).
        val unsavedBadSource =
            """
            package com.example.lsp

            import crow.runtime.Ui
            import crow.signals.getValue
            import crow.signals.provideDelegate
            import crow.signals.signal

            @Ui
            fun CounterScreen() {
                val count = signal(0)
                val doubled = count.value * 2
                println(doubled)
            }
            """
                .trimIndent()

        val testClasspath =
            System.getProperty("java.class.path")
                .split(File.pathSeparator)
                .filter { it.isNotBlank() }
                .map(::File)
        val pluginJar = K2BuildCompiler.findCrowCompilerPluginJar()
        assertNotNull(pluginJar, "crow-compiler plugin JAR must be discoverable in tests")

        val input =
            buildInput(
                obj(
                    "id" to ConfigNode.IntNode(1L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("initialize"),
                    "params" to
                        obj("rootUri" to ConfigNode.StringNode(projectDir.toURI().toString())),
                ),
                obj(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("textDocument/didOpen"),
                    "params" to
                        obj(
                            "textDocument" to
                                obj(
                                    "languageId" to ConfigNode.StringNode("kotlin"),
                                    "text" to ConfigNode.StringNode(unsavedBadSource),
                                    "uri" to ConfigNode.StringNode(docUri),
                                    "version" to ConfigNode.IntNode(1L),
                                )
                        ),
                ),
                obj(
                    "id" to ConfigNode.IntNode(2L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("textDocument/codeAction"),
                    "params" to
                        obj(
                            "context" to
                                obj(
                                    "diagnostics" to
                                        ConfigNode.ArrayNode(
                                            listOf(
                                                obj(
                                                    "code" to ConfigNode.StringNode("CR1001"),
                                                    "message" to
                                                        ConfigNode.StringNode(
                                                            "CR1001: stale signal read"
                                                        ),
                                                    "range" to
                                                        obj(
                                                            "end" to
                                                                obj(
                                                                    "character" to
                                                                        ConfigNode.IntNode(20L),
                                                                    "line" to
                                                                        ConfigNode.IntNode(10L),
                                                                ),
                                                            "start" to
                                                                obj(
                                                                    "character" to
                                                                        ConfigNode.IntNode(4L),
                                                                    "line" to
                                                                        ConfigNode.IntNode(10L),
                                                                ),
                                                        ),
                                                )
                                            )
                                        )
                                ),
                            "range" to
                                obj(
                                    "end" to
                                        obj(
                                            "character" to ConfigNode.IntNode(20L),
                                            "line" to ConfigNode.IntNode(10L),
                                        ),
                                    "start" to
                                        obj(
                                            "character" to ConfigNode.IntNode(4L),
                                            "line" to ConfigNode.IntNode(10L),
                                        ),
                                ),
                            "textDocument" to obj("uri" to ConfigNode.StringNode(docUri)),
                        ),
                ),
                obj(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("textDocument/didChange"),
                    "params" to
                        obj(
                            "contentChanges" to
                                ConfigNode.ArrayNode(
                                    listOf(obj("text" to ConfigNode.StringNode(diskCleanSource)))
                                ),
                            "textDocument" to
                                obj(
                                    "uri" to ConfigNode.StringNode(docUri),
                                    "version" to ConfigNode.IntNode(2L),
                                ),
                        ),
                ),
                obj(
                    "id" to ConfigNode.IntNode(3L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("shutdown"),
                ),
                obj(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("exit"),
                ),
            )

        val outBytes = ByteArrayOutputStream()
        val rc =
            CrowLspServer(
                    defaultWorkspaceDir = projectDir,
                    extraClasspath = testClasspath,
                    crowCompilerPluginJar = pluginJar,
                    asyncDiagnostics = false,
                )
                .use { it.serve(ByteArrayInputStream(input), outBytes) }
        assertEquals(0, rc)

        // Disk file must never be mutated by overlay analysis.
        assertEquals(diskCleanSource, screenFile.readText())

        val frames = parseFrames(outBytes.toByteArray())
        val diagNotifications = frames.filter {
            (it.entries["method"] as? ConfigNode.StringNode)?.value ==
                "textDocument/publishDiagnostics"
        }
        assertEquals(2, diagNotifications.size)

        val firstDiags =
            ((diagNotifications[0].entries["params"] as ConfigNode.ObjectNode)
                    .entries["diagnostics"]
                    as ConfigNode.ArrayNode)
                .elements
        val cr1001 = firstDiags.firstOrNull {
            ((it as ConfigNode.ObjectNode).entries["code"] as? ConfigNode.StringNode)?.value ==
                "CR1001"
        }
        assertNotNull(cr1001, "Expected CR1001 diagnostic on unsaved overlay; got: $firstDiags")

        // Verify quick-fix CodeAction rewrites `val doubled = count.value * 2` -> `val doubled by {
        // count.value * 2 }`.
        val codeActionResp = frames.first { (it.entries["id"] as? ConfigNode.IntNode)?.value == 2L }
        val actions = (codeActionResp.entries["result"] as ConfigNode.ArrayNode).elements
        assertTrue(actions.size >= 2, "Expected both 'by { }' and 'untrack { }' quick-fixes")
        val preferred = actions[0] as ConfigNode.ObjectNode
        assertTrue((preferred.entries["isPreferred"] as ConfigNode.BoolNode).value)
        val changes =
            ((preferred.entries["edit"] as ConfigNode.ObjectNode).entries["changes"]
                    as ConfigNode.ObjectNode)
                .entries[docUri]
                as ConfigNode.ArrayNode
        val newText =
            ((changes.elements.first() as ConfigNode.ObjectNode).entries["newText"]
                    as ConfigNode.StringNode)
                .value
        assertEquals("    val doubled by { count.value * 2 }", newText)

        // Second didChange (clean overlay) clears diagnostics.
        val secondDiags =
            ((diagNotifications[1].entries["params"] as ConfigNode.ObjectNode)
                    .entries["diagnostics"]
                    as ConfigNode.ArrayNode)
                .elements
        assertTrue(
            secondDiags.isEmpty(),
            "Clean overlay should clear diagnostics, got: $secondDiags",
        )
    }

    /** The diagnostic messages `crow lsp` publishes for [file] when an editor opens it. */
    private fun diagnosticsOpening(projectDir: File, file: File): List<String> {
        val input =
            buildInput(
                obj(
                    "id" to ConfigNode.IntNode(1L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("initialize"),
                    "params" to
                        obj("rootUri" to ConfigNode.StringNode(projectDir.toURI().toString())),
                ),
                obj(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("textDocument/didOpen"),
                    "params" to
                        obj(
                            "textDocument" to
                                obj(
                                    "languageId" to ConfigNode.StringNode("kotlin"),
                                    "text" to ConfigNode.StringNode(file.readText()),
                                    "uri" to
                                        ConfigNode.StringNode(file.canonicalFile.toURI().toString()),
                                    "version" to ConfigNode.IntNode(1L),
                                )
                        ),
                ),
            )
        val out = ByteArrayOutputStream()
        CrowLspServer(defaultWorkspaceDir = projectDir, asyncDiagnostics = false).use { server ->
            server.dependencyResolver = { _, _, _ -> emptyList() }
            server.serve(ByteArrayInputStream(input), out)
        }
        val published =
            parseFrames(out.toByteArray()).filter {
                (it.entries["method"] as? ConfigNode.StringNode)?.value ==
                    "textDocument/publishDiagnostics"
            }
        assertEquals(1, published.size, "one analysis of the opened file")
        return ((published.single().entries["params"] as ConfigNode.ObjectNode)
                .entries["diagnostics"] as ConfigNode.ArrayNode)
            .elements
            .map { ((it as ConfigNode.ObjectNode).entries["message"] as ConfigNode.StringNode).value }
    }

    private fun writeManifest(projectDir: File, extra: String = "") {
        File(projectDir, "crow.jsonc")
            .writeText(
                """{ "schemaVersion": 1, "name": "acme", "package": "com.acme", "crow": "0.1.0",$extra
                |  "android": { "applicationId": "com.acme", "minSdk": 26, "compileSdk": 36,
                |    "targetSdk": 36 } }"""
                    .trimMargin()
            )
    }

    @Test
    fun customMainSourceRootsAreAnalyzedTogetherLikeTheBuildCompilesThem() {
        val projectDir = tmp.newFolder("lsp-source-roots")
        writeManifest(projectDir, """ "sourceRoots": { "main": ["app/src"] },""")
        File(projectDir, "app/src/com/acme/Prices.kt").apply {
            parentFile.mkdirs()
            writeText("package com.acme\n\nfun price(): Int = 42\n")
        }
        val screen =
            File(projectDir, "app/src/com/acme/Screen.kt").apply {
                writeText("package com.acme\n\nfun label(): String = \"${'$'}{price()} kr\"\n")
            }
        assertEquals(emptyList(), diagnosticsOpening(projectDir, screen))
    }

    @Test
    fun aTestFileSeesMainSourcesOtherTestSourcesAndKotlinTest() {
        val projectDir = tmp.newFolder("lsp-test-file")
        writeManifest(projectDir)
        File(projectDir, "src/main/kotlin/com/acme/Calc.kt").apply {
            parentFile.mkdirs()
            writeText("package com.acme\n\nfun add(a: Int, b: Int): Int = a + b\n")
        }
        File(projectDir, "src/test/kotlin/com/acme/Fixtures.kt").apply {
            parentFile.mkdirs()
            writeText("package com.acme\n\nval three: Int = 3\n")
        }
        val test =
            File(projectDir, "src/test/kotlin/com/acme/CalcTest.kt").apply {
                parentFile.mkdirs()
                writeText(
                    "package com.acme\n\nimport kotlin.test.Test\nimport kotlin.test.assertEquals\n\n" +
                        "class CalcTest {\n    @Test fun adds() = assertEquals(three, add(1, 2))\n}\n"
                )
            }
        assertEquals(emptyList(), diagnosticsOpening(projectDir, test))
    }

    @Test
    fun aBrokenRouteFileIsReportedOnThatFileInsteadOfClearingDiagnostics() {
        val projectDir = tmp.newFolder("lsp-route-error")
        File(projectDir, "crow.jsonc")
            .writeText(
                """{ "schemaVersion": 1, "name": "acme", "package": "com.acme", "crow": "0.1.0",
                |  "routes": { "enabled": true, "dir": "src/routes" },
                |  "android": { "applicationId": "com.acme", "minSdk": 26, "compileSdk": 36,
                |    "targetSdk": 36 } }"""
                    .trimMargin()
            )
        // Mid-edit: a @Page without @Ui makes RoutesGenerator throw.
        val route =
            File(projectDir, "src/routes/settings.kt").apply {
                parentFile.mkdirs()
                writeText(
                    "package com.acme.routes\n\nimport crow.router.Page\n\n" +
                        "@Page\nfun SettingsPage() {}\n"
                )
            }
        val uri = route.canonicalFile.toURI().toString()
        val testClasspath =
            System.getProperty("java.class.path")
                .split(File.pathSeparator)
                .filter { it.isNotBlank() }
                .map(::File)
        val input =
            buildInput(
                obj(
                    "id" to ConfigNode.IntNode(1L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("initialize"),
                    "params" to
                        obj("rootUri" to ConfigNode.StringNode(projectDir.toURI().toString())),
                ),
                obj(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("textDocument/didOpen"),
                    "params" to
                        obj(
                            "textDocument" to
                                obj(
                                    "languageId" to ConfigNode.StringNode("kotlin"),
                                    "text" to ConfigNode.StringNode(route.readText()),
                                    "uri" to ConfigNode.StringNode(uri),
                                    "version" to ConfigNode.IntNode(1L),
                                )
                        ),
                ),
                obj(
                    "id" to ConfigNode.IntNode(2L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("shutdown"),
                ),
                obj(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("exit"),
                ),
            )
        val out = ByteArrayOutputStream()
        CrowLspServer(
                defaultWorkspaceDir = projectDir,
                extraClasspath = testClasspath,
                asyncDiagnostics = false,
            )
            .use { server ->
                server.dependencyResolver = { _, _, _ -> emptyList() }
                server.serve(ByteArrayInputStream(input), out)
            }
        val diagnostics =
            parseFrames(out.toByteArray())
                .filter {
                    (it.entries["method"] as? ConfigNode.StringNode)?.value ==
                        "textDocument/publishDiagnostics"
                }
                .flatMap {
                    ((it.entries["params"] as ConfigNode.ObjectNode).entries["diagnostics"]
                            as ConfigNode.ArrayNode)
                        .elements
                }
                .map { it as ConfigNode.ObjectNode }
        val routeError =
            diagnostics.singleOrNull {
                "is a @Page but not @Ui" in (it.entries["message"] as ConfigNode.StringNode).value
            }
        assertNotNull(routeError, "expected the route error, got $diagnostics")
        val start =
            ((routeError.entries["range"] as ConfigNode.ObjectNode).entries["start"]
                as ConfigNode.ObjectNode)
        assertEquals(5L, (start.entries["line"] as ConfigNode.IntNode).value)
        // The folder-wide error (no index.kt yet) shows on the open route file too.
        val noStartPage =
            diagnostics.singleOrNull {
                "no start page" in (it.entries["message"] as ConfigNode.StringNode).value
            }
        assertNotNull(noStartPage, "expected the folder-wide route error, got $diagnostics")
    }

    @Test
    fun hoverCompletionAndDefinitionResolveCrowPrimitivesComponentsAndRoutes() {
        val projectDir = tmp.newFolder("lsp-nav-project")
        val srcDir = File(projectDir, "src").apply { mkdirs() }
        val routesDir = File(projectDir, "src/routes").apply { mkdirs() }
        val usersDir = File(routesDir, "users").apply { mkdirs() }

        val settingsRoute =
            File(routesDir, "settings.kt").apply {
                writeText(
                    """
                    package com.acme.routes

                    import crow.router.Page
                    import crow.runtime.Ui

                    @Page
                    @Ui
                    fun SettingsPage() {}
                    """
                        .trimIndent()
                )
            }
        val userDetailRoute =
            File(usersDir, "_id.kt").apply {
                writeText(
                    """
                    package com.acme.routes.users

                    @Page
                    @Ui
                    fun UserDetailPage() {}
                    """
                        .trimIndent()
                )
            }
        val badgeFile =
            File(srcDir, "StatusBadge.kt").apply {
                writeText(
                    """
                    package com.acme

                    @Ui
                    fun StatusBadge(label: String) {}
                    """
                        .trimIndent()
                )
            }
        val mainFile =
            File(srcDir, "HomeScreen.kt").apply {
                writeText(
                    """
                    package com.acme

                    @Ui
                    fun HomeScreen() {
                        val count = signal(0)
                        StatusBadge("ok")
                        Link("/settings")
                        Link("/users/42")
                        val m = Modifier.
                        val r = Link("
                    }
                    """
                        .trimIndent()
                )
            }

        val mainUri = mainFile.canonicalFile.toURI().toString()
        val input =
            buildInput(
                obj(
                    "id" to ConfigNode.IntNode(1L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("initialize"),
                    "params" to
                        obj("rootUri" to ConfigNode.StringNode(projectDir.toURI().toString())),
                ),
                // Hover on `signal` (line 4, char 18)
                obj(
                    "id" to ConfigNode.IntNode(2L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("textDocument/hover"),
                    "params" to
                        obj(
                            "position" to
                                obj(
                                    "character" to ConfigNode.IntNode(18L),
                                    "line" to ConfigNode.IntNode(4L),
                                ),
                            "textDocument" to obj("uri" to ConfigNode.StringNode(mainUri)),
                        ),
                ),
                // Definition on `StatusBadge` (line 5, char 8)
                obj(
                    "id" to ConfigNode.IntNode(3L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("textDocument/definition"),
                    "params" to
                        obj(
                            "position" to
                                obj(
                                    "character" to ConfigNode.IntNode(8L),
                                    "line" to ConfigNode.IntNode(5L),
                                ),
                            "textDocument" to obj("uri" to ConfigNode.StringNode(mainUri)),
                        ),
                ),
                // Definition on `"/settings"` (line 6, char 12)
                obj(
                    "id" to ConfigNode.IntNode(4L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("textDocument/definition"),
                    "params" to
                        obj(
                            "position" to
                                obj(
                                    "character" to ConfigNode.IntNode(12L),
                                    "line" to ConfigNode.IntNode(6L),
                                ),
                            "textDocument" to obj("uri" to ConfigNode.StringNode(mainUri)),
                        ),
                ),
                // Definition on dynamic route `"/users/42"` (line 7, char 12)
                obj(
                    "id" to ConfigNode.IntNode(5L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("textDocument/definition"),
                    "params" to
                        obj(
                            "position" to
                                obj(
                                    "character" to ConfigNode.IntNode(12L),
                                    "line" to ConfigNode.IntNode(7L),
                                ),
                            "textDocument" to obj("uri" to ConfigNode.StringNode(mainUri)),
                        ),
                ),
                // Completion after `Modifier.` (line 8, char 21)
                obj(
                    "id" to ConfigNode.IntNode(6L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("textDocument/completion"),
                    "params" to
                        obj(
                            "position" to
                                obj(
                                    "character" to ConfigNode.IntNode(21L),
                                    "line" to ConfigNode.IntNode(8L),
                                ),
                            "textDocument" to obj("uri" to ConfigNode.StringNode(mainUri)),
                        ),
                ),
                // Completion inside `Link("` (line 9, char 18)
                obj(
                    "id" to ConfigNode.IntNode(7L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("textDocument/completion"),
                    "params" to
                        obj(
                            "position" to
                                obj(
                                    "character" to ConfigNode.IntNode(18L),
                                    "line" to ConfigNode.IntNode(9L),
                                ),
                            "textDocument" to obj("uri" to ConfigNode.StringNode(mainUri)),
                        ),
                ),
                obj(
                    "id" to ConfigNode.IntNode(8L),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("shutdown"),
                ),
                obj(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode("exit"),
                ),
            )

        val outBytes = ByteArrayOutputStream()
        val rc =
            CrowLspServer(defaultWorkspaceDir = projectDir).use {
                it.serve(ByteArrayInputStream(input), outBytes)
            }
        assertEquals(0, rc)

        val byId =
            parseFrames(outBytes.toByteArray()).associateBy {
                (it.entries["id"] as? ConfigNode.IntNode)?.value
            }

        val hoverVal =
            ((byId[2L]!!.entries["result"] as ConfigNode.ObjectNode).entries["contents"]
                    as ConfigNode.ObjectNode)
                .entries["value"]
                as ConfigNode.StringNode
        assertTrue("signal(initial)" in hoverVal.value)

        val badgeLoc = byId[3L]!!.entries["result"] as ConfigNode.ObjectNode
        // Locations use `file:///`, the form editors send; `file:/` opens a second buffer.
        assertTrue(
            (badgeLoc.entries["uri"] as ConfigNode.StringNode).value.startsWith("file:///"),
            badgeLoc.toString(),
        )
        assertEquals(
            badgeFile.canonicalFile.toPath().toUri().toString(),
            (badgeLoc.entries["uri"] as ConfigNode.StringNode).value,
        )

        val settingsLoc = byId[4L]!!.entries["result"] as ConfigNode.ObjectNode
        assertEquals(
            settingsRoute.canonicalFile.toPath().toUri().toString(),
            (settingsLoc.entries["uri"] as ConfigNode.StringNode).value,
        )

        val userLoc = byId[5L]!!.entries["result"] as ConfigNode.ObjectNode
        assertEquals(
            userDetailRoute.canonicalFile.toPath().toUri().toString(),
            (userLoc.entries["uri"] as ConfigNode.StringNode).value,
        )

        val modLabels =
            ((byId[6L]!!.entries["result"] as ConfigNode.ObjectNode).entries["items"]
                    as ConfigNode.ArrayNode)
                .elements
                .map {
                    ((it as ConfigNode.ObjectNode).entries["label"] as ConfigNode.StringNode).value
                }
        assertTrue(
            "glass" in modLabels && "animateBounds" in modLabels,
            "Expected Modifier completions, got $modLabels",
        )

        val routeLabels =
            ((byId[7L]!!.entries["result"] as ConfigNode.ObjectNode).entries["items"]
                    as ConfigNode.ArrayNode)
                .elements
                .map {
                    ((it as ConfigNode.ObjectNode).entries["label"] as ConfigNode.StringNode).value
                }
        assertTrue(
            "/settings" in routeLabels && "/users/:id" in routeLabels,
            "Expected route completions, got $routeLabels",
        )
        assertFalse(routeLabels.isEmpty())
    }
}
