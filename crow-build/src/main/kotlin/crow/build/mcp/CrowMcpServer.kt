package crow.build.mcp

import crow.build.android.AndroidBuildOptions
import crow.build.android.AndroidBuildPipeline
import crow.build.android.K2BuildCompiler
import crow.build.android.SourceLayout
import crow.build.android.TestRunner
import crow.build.headless.PreviewRunner
import crow.build.live.DevAgentClient
import crow.build.live.LoopbackHostValidator
import crow.build.live.Tier2HotReloadOptions
import crow.build.live.Tier2HotReloadService
import crow.build.resolve.MavenResolver
import crow.codegen.CrowVersion
import crow.codegen.lint.CrowLinter
import crow.codegen.lint.LintOptions
import crow.codegen.lint.LintSeverity
import crow.codegen.lint.LintSource
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.toCanonicalJson
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.Reader
import java.io.Writer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Base64

/**
 * First-class Model Context Protocol (MCP) stdio server (`crow mcp`, `ROADMAP.md` Phase 2).
 *
 * Speaks standard JSON-RPC 2.0 over newline-delimited stdin/stdout with zero external dependencies
 * and exposes 10 native Crow engineering tools to coding agents (Antigravity, Cursor, Claude Code,
 * Codex):
 * - `crow_build`: zero-Gradle Android APK build (debug or release + R8 `--minify`)
 * - `crow_test`: zero-Gradle JVM & headless Robolectric test runner with optional filter
 * - `crow_preview`: zero-Gradle headless `@Preview` PNG renderer
 * - `crow_diagnostics`: fast K2 + `crow-compiler` (`CR1001`–`CR2007`) typecheck
 * - `crow_hot_reload`: Tier-2 single-file incremental delta-DEX hot reload over keep-alive TCP
 * - `crow_snapshot`: live `LNode` tree snapshot from a running Android app via `CrowDevAgent`
 * - `crow_act`: interact with a running Android app (`tap`, `type`, `scroll`, `back`)
 * - `crow_inspect_signals`: live reactive signal graph snapshot
 * - `crow_trace`: `.crow-trace` frame & reactive timing capture
 * - `crow_screenshot`: live PNG screenshot capture (returned as MCP image + optional file path)
 *
 * @param defaultProjectDir Confinement root for every project-scoped tool (`--project`).
 * @param defaultHost Default loopback host (`127.0.0.1`, `::1`, or `localhost`) for DevAgent tools.
 * @param defaultPort Default TCP port (`1..65535`) for DevAgent tools.
 * @param sharedCompiler Shared warm [K2BuildCompiler] used across build, test, and preview tools.
 * @param buildPipeline Android APK build and diagnostics pipeline instance.
 * @param testRunner Zero-Gradle JVM and headless Robolectric test runner instance.
 * @param hotReloadService Tier-2 incremental delta-DEX hot reload service instance.
 */
public class CrowMcpServer(
    private val defaultProjectDir: File = File("."),
    private val defaultHost: String = "127.0.0.1",
    private val defaultPort: Int = 19876,
    sharedCompiler: K2BuildCompiler = K2BuildCompiler(),
    private val buildPipeline: AndroidBuildPipeline = AndroidBuildPipeline(sharedCompiler),
    private val testRunner: TestRunner = TestRunner(sharedCompiler),
    private val hotReloadService: Tier2HotReloadService = Tier2HotReloadService(),
) : AutoCloseable {
    private val defaultPreviewRunner: PreviewRunner = PreviewRunner(sharedCompiler)

    /** Optional shared [PreviewRunner] injected when hosted inside `crow-daemon` (`DS-35`). */
    internal var previewRunnerOverride: PreviewRunner? = null

    /** Cache directory passed to build/test/preview/hot-reload options (`DS-35`). */
    internal var cacheDir: File = MavenResolver.defaultCacheDir()

    /**
     * Set to `false` when [hotReloadService] is borrowed from `crow-daemon` so closing one MCP
     * session never tears down other sessions' warm hot-reload state (`DS-35`).
     */
    internal var ownsHotReloadService: Boolean = true

    /**
     * Optional per-project lock wrapper injected by `crow-daemon` so project-mutating MCP tools
     * serialize cleanly with concurrent `crow build` / `crow dev` / `crow test` RPCs (`DS-35`).
     */
    internal var projectLockRunner: ((File, () -> ConfigNode.ObjectNode) -> ConfigNode.ObjectNode)? =
        null

    private val activePreviewRunner: PreviewRunner
        get() = previewRunnerOverride ?: defaultPreviewRunner

    /** Closes any cached Tier-2 hot-reload sessions and keep-alive sockets owned by this server. */
    override fun close() {
        if (ownsHotReloadService) {
            runCatching { hotReloadService.close() }
        }
    }

    /** Runs the blocking stdio JSON-RPC loop until EOF on [input]. */
    public fun serve(input: Reader, output: Writer) {
        val reader = if (input is BufferedReader) input else BufferedReader(input)
        val writer = if (output is PrintWriter) output else PrintWriter(output, false)
        while (true) {
            val lineResult = readBoundedLine(reader, MAX_LINE_CHARS) ?: break
            if (lineResult.oversized) {
                writer.write(
                    rpcError(null, -32600, "MCP message too large (exceeds $MAX_LINE_CHARS chars)")
                )
                writer.write("\n")
                writer.flush()
                continue
            }
            val trimmed = lineResult.line.trim()
            if (trimmed.isEmpty()) continue
            val reply = handleMessage(trimmed)
            if (reply != null) {
                writer.write(reply)
                writer.write("\n")
                writer.flush()
            }
        }
    }

    private data class BoundedLine(val line: String, val oversized: Boolean)

    private fun readBoundedLine(reader: BufferedReader, maxChars: Int): BoundedLine? {
        val sb = StringBuilder()
        var oversized = false
        var sawAny = false
        while (true) {
            val ch = reader.read()
            if (ch < 0) {
                return if (!sawAny) null else BoundedLine(sb.toString(), oversized)
            }
            sawAny = true
            if (ch == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return BoundedLine(sb.toString(), oversized)
            }
            if (!oversized) {
                if (sb.length < maxChars) {
                    sb.append(ch.toChar())
                } else {
                    oversized = true
                    sb.setLength(0)
                }
            }
        }
    }

    /**
     * Serves MCP over standard `System.in` / `System.out`, redirecting `System.out` to `System.err`
     * for the duration of the session so in-process user `@Test` `println`s and compiler logs never
     * corrupt the JSON-RPC protocol stream.
     */
    public fun serveStdio() {
        val protocolOut = System.out
        val protocolWriter = PrintWriter(OutputStreamWriter(protocolOut, Charsets.UTF_8), false)
        System.setOut(System.err)
        try {
            serve(InputStreamReader(System.`in`, Charsets.UTF_8), protocolWriter)
        } finally {
            close()
            protocolWriter.flush()
            System.setOut(protocolOut)
        }
    }

    private class InvalidParamsException(message: String) : RuntimeException(message)

    /**
     * Handles one raw JSON-RPC 2.0 MCP message (a request, a notification, or a batch of them) and
     * returns the JSON reply, or `null` when nothing needs one: a notification (a method without
     * `"id"`, JSON-RPC 2.0 §4.1) or a batch of only notifications.
     */
    public fun handleMessage(rawJson: String): String? {
        val parsed =
            try {
                JsoncParser.parse(rawJson, "<mcp>")
            } catch (e: Exception) {
                return rpcError(null, -32700, "Parse error: ${e.message}")
            }
        return when (parsed) {
            is ConfigNode.ArrayNode -> handleBatch(parsed)
            is ConfigNode.ObjectNode -> handleObject(parsed)
            else -> rpcError(null, -32600, "Invalid Request: expected JSON object")
        }
    }

    private fun handleObject(obj: ConfigNode.ObjectNode): String? {
        val isNotification = "id" !in obj.entries
        val idNode = obj.entries["id"]
        if (!isNotification && !isValidRpcId(idNode)) {
            return rpcError(null, -32600, "Invalid Request: 'id' must be a string, integer, or null")
        }
        // Without a method it's no request and no notification either: an invalid request,
        // answered even when there's no id to answer to (JSON-RPC 2.0 §5).
        val method =
            (obj.entries["method"] as? ConfigNode.StringNode)?.value
                ?: return rpcError(idNode, -32600, "Invalid Request: missing 'method'")
        val rawParams = obj.entries["params"]
        val params =
            when (rawParams) {
                null,
                is ConfigNode.NullNode -> ConfigNode.ObjectNode(emptyMap())
                is ConfigNode.ObjectNode -> rawParams
                else ->
                    return if (isNotification) null
                    else rpcError(idNode, -32602, "Invalid params: expected JSON object")
            }

        // Per JSON-RPC 2.0 §4.1, any message omitting "id" is a notification and gets no reply.
        if (isNotification) {
            return null
        }

        return try {
            val result: ConfigNode =
                when (method) {
                    "initialize" -> handleInitialize(params)
                    "ping" -> ConfigNode.ObjectNode(emptyMap())
                    "tools/list" -> handleToolsList()
                    "tools/call" -> handleToolsCall(params)
                    else -> return rpcError(idNode, -32601, "Method not found: $method")
                }
            rpcSuccess(idNode, result)
        } catch (e: InvalidParamsException) {
            rpcError(idNode, -32602, e.message ?: "Invalid params")
        } catch (e: Exception) {
            rpcError(idNode, -32603, e.message ?: e::class.simpleName ?: "Internal MCP error")
        }
    }

    /**
     * A JSON-RPC batch, which MCP `2025-03-26` (still negotiated here) allows: every request is
     * answered in one array, notifications get no entry, and an all-notification batch no reply.
     */
    private fun handleBatch(batch: ConfigNode.ArrayNode): String? {
        if (batch.elements.isEmpty()) return rpcError(null, -32600, "Invalid Request: empty batch")
        // Each entry's reply can be far larger than the entry: a cap keeps one line from
        // building gigabytes of replies.
        if (batch.elements.size > MAX_BATCH) {
            return rpcError(null, -32600, "Invalid Request: batch over $MAX_BATCH messages")
        }
        val replies =
            batch.elements.mapNotNull { element ->
                if (element is ConfigNode.ObjectNode) handleObject(element)
                else rpcError(null, -32600, "Invalid Request: expected JSON object")
            }
        return if (replies.isEmpty()) null else replies.joinToString(",", "[", "]")
    }

    private fun handleInitialize(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val requestedVersion = str(params, "protocolVersion")
        val negotiated =
            if (requestedVersion != null && requestedVersion in SUPPORTED_PROTOCOL_VERSIONS) {
                requestedVersion
            } else {
                PROTOCOL_VERSION
            }
        return obj(
            "capabilities" to obj("tools" to obj("listChanged" to ConfigNode.BoolNode(false))),
            "protocolVersion" to ConfigNode.StringNode(negotiated),
            "serverInfo" to
                obj(
                    "name" to ConfigNode.StringNode("crow-mcp"),
                    "version" to ConfigNode.StringNode(CrowVersion.CURRENT),
                ),
        )
    }

    private fun handleToolsList(): ConfigNode.ObjectNode {
        val tools =
            listOf(
                toolDef(
                    name = "crow_build",
                    description =
                        "Build a Crow Android APK without Gradle or AGP (debug or release, with optional in-process R8 minification).",
                    properties =
                        linkedMapOf(
                            "projectDir" to
                                prop(
                                    "string",
                                    "Path to the Crow project directory containing crow.jsonc or crow.toml.",
                                ),
                            "release" to
                                prop(
                                    "boolean",
                                    "Build a release APK instead of debug (default: false).",
                                ),
                            "minify" to
                                prop(
                                    "boolean",
                                    "Enable in-process R8 shrinking and optimization on release builds (default: true for release, false for debug).",
                                ),
                            "noMinify" to
                                prop(
                                    "boolean",
                                    "Disable R8 shrinking on a release build (default: false).",
                                ),
                            "locked" to
                                prop(
                                    "boolean",
                                    "Require crow.lock to match manifest without network resolution (default: false).",
                                ),
                        ),
                ),
                toolDef(
                    name = "crow_test",
                    description =
                        "Compile and run plain-JVM and headless Robolectric @Test suites for a Crow project without Gradle.",
                    properties =
                        linkedMapOf(
                            "projectDir" to prop("string", "Path to the Crow project directory."),
                            "filter" to
                                prop(
                                    "string",
                                    "Optional case-insensitive class or method name substring filter.",
                                ),
                            "locked" to
                                prop(
                                    "boolean",
                                    "Require crow.lock to match manifest without network resolution (default: false).",
                                ),
                        ),
                ),
                toolDef(
                    name = "crow_preview",
                    description =
                        "Compile and render @Preview @Ui functions headlessly to PNG snapshots (and optional .tree.txt dumps) without Gradle or an emulator.",
                    properties =
                        linkedMapOf(
                            "projectDir" to prop("string", "Path to the Crow project directory."),
                            "outDir" to
                                prop(
                                    "string",
                                    "Output directory inside the project for rendered PNGs and previews.json (default: .crow/build/previews).",
                                ),
                            "filter" to
                                prop(
                                    "string",
                                    "Optional case-insensitive class, function, or preview name filter.",
                                ),
                            "density" to
                                prop(
                                    "number",
                                    "Display density in px/dp (default: 2.625).",
                                ),
                            "dump" to
                                prop(
                                    "boolean",
                                    "Also write <slug>.tree.txt layout/semantics dumps next to each PNG (default: false).",
                                ),
                        ),
                ),
                toolDef(
                    name = "crow_diagnostics",
                    description =
                        "Run a fast Kotlin K2 + crow-compiler (CR1001-CR3005) typecheck and CrowLinter architecture/size checks (CL1001-CL1004) without packaging an APK.",
                    properties =
                        linkedMapOf(
                            "projectDir" to prop("string", "Path to the Crow project directory.")
                        ),
                ),
                toolDef(
                    name = "crow_hot_reload",
                    description =
                        "Run a Tier-2 single-file incremental K2 + selective ASM diff + in-process D8 delta-DEX hot reload and push to CrowDevAgent.",
                    properties =
                        linkedMapOf(
                            "projectDir" to prop("string", "Path to the Crow project directory."),
                            "file" to
                                prop(
                                    "string",
                                    "Optional single changed .kt file path (relative to projectDir or absolute).",
                                ),
                            "files" to
                                obj(
                                    "description" to
                                        ConfigNode.StringNode(
                                            "Optional list of changed .kt file paths (auto-detected if omitted)."
                                        ),
                                    "items" to obj("type" to ConfigNode.StringNode("string")),
                                    "type" to ConfigNode.StringNode("array"),
                                ),
                            "host" to prop("string", LOOPBACK_HOST_DESCRIPTION),
                            "port" to prop("integer", "CrowDevAgent TCP port (default: 19876)."),
                            "minSdk" to
                                prop("integer", "Optional Android minSdk override for delta D8."),
                        ),
                ),
                toolDef(
                    name = "crow_snapshot",
                    description =
                        "Capture the live semantic AgentBridge snapshot/query (mode='semantic', default) or raw LNode layout tree (mode='raw') from a running Android app via CrowDevAgent.",
                    properties =
                        linkedMapOf(
                            "mode" to
                                prop(
                                    "string",
                                    "Snapshot mode: 'semantic' (default, redacted AgentBridge snapshot/query) or 'raw' (low-level LNode layout tree).",
                                ),
                            "text" to
                                prop(
                                    "string",
                                    "Optional text query in semantic mode (switches snapshot to semantic query).",
                                ),
                            "within" to
                                prop(
                                    "string",
                                    "Optional enclosing container ref, kind, section heading, or row in semantic mode.",
                                ),
                            "kind" to
                                prop(
                                    "string",
                                    "Optional AgentKind filter in semantic mode (e.g. 'button', 'slider', 'textField').",
                                ),
                            "from" to
                                prop(
                                    "integer",
                                    "Optional zero-based pagination offset in semantic mode (default: 0).",
                                ),
                            "filter" to
                                prop(
                                    "string",
                                    "Optional case-insensitive node kind/text/description filter when mode is 'raw'.",
                                ),
                            "host" to prop("string", LOOPBACK_HOST_DESCRIPTION),
                            "port" to prop("integer", "CrowDevAgent TCP port (default: 19876)."),
                        ),
                ),
                toolDef(
                    name = "crow_act",
                    description =
                        "Drive a running Android Crow app semantically via AgentBridge steps (mode='semantic', default) or low-level pointer actions ('tap', 'type', 'scroll', 'back' with mode='pointer').",
                    properties =
                        linkedMapOf(
                            "mode" to
                                prop(
                                    "string",
                                    "Execution mode: 'semantic' (default, AgentBridge steps) or 'pointer' (raw pointer/nodeId layout debugging).",
                                ),
                            "steps" to
                                obj(
                                    "description" to
                                        ConfigNode.StringNode(
                                            "Ordered list of semantic AgentBridge steps ({action, target, ...}) when mode is 'semantic'."
                                        ),
                                    "items" to obj("type" to ConfigNode.StringNode("object")),
                                    "type" to ConfigNode.StringNode("array"),
                                ),
                            "action" to
                                prop(
                                    "string",
                                    "Pointer-mode action: 'tap', 'type', 'scroll', or 'back' (when mode is 'pointer').",
                                ),
                            "nodeId" to
                                prop(
                                    "string",
                                    "Optional nodeId path from raw crow_snapshot (e.g. '0/1/2') for pointer mode.",
                                ),
                            "text" to
                                prop(
                                    "string",
                                    "Optional case-insensitive text/contentDescription query for pointer mode.",
                                ),
                            "value" to prop("string", "Text value to type when pointer action is 'type'."),
                            "append" to
                                prop(
                                    "boolean",
                                    "Append instead of replacing text when pointer action is 'type'.",
                                ),
                            "x" to prop("number", "Explicit X coordinate in px for pointer 'tap'."),
                            "y" to prop("number", "Explicit Y coordinate in px for pointer 'tap'."),
                            "dx" to prop("number", "Horizontal drag delta in px for pointer 'scroll'."),
                            "dy" to
                                prop(
                                    "number",
                                    "Vertical drag delta in px for pointer 'scroll' (negative scrolls down).",
                                ),
                            "host" to prop("string", LOOPBACK_HOST_DESCRIPTION),
                            "port" to prop("integer", "CrowDevAgent TCP port (default: 19876)."),
                        ),
                ),
                toolDef(
                    name = "crow_inspect_signals",
                    description =
                        "Inspect the live reactive signal dependency graph of a running Android Crow app.",
                    properties =
                        linkedMapOf(
                            "host" to prop("string", LOOPBACK_HOST_DESCRIPTION),
                            "port" to prop("integer", "CrowDevAgent TCP port (default: 19876)."),
                            "filter" to
                                prop("string", "Optional case-insensitive signal name filter."),
                        ),
                ),
                toolDef(
                    name = "crow_trace",
                    description =
                        "Capture a .crow-trace reactive and frame timing JSON snapshot from a running Android Crow app.",
                    properties =
                        linkedMapOf(
                            "host" to prop("string", LOOPBACK_HOST_DESCRIPTION),
                            "port" to prop("integer", "CrowDevAgent TCP port (default: 19876)."),
                            "durationMs" to
                                prop(
                                    "integer",
                                    "Optional capture window duration in ms (0..10000).",
                                ),
                        ),
                ),
                toolDef(
                    name = "crow_screenshot",
                    description =
                        "Capture a live PNG screenshot from a running Android Crow app (returns an MCP image block and saves inside the project directory).",
                    properties =
                        linkedMapOf(
                            "host" to prop("string", LOOPBACK_HOST_DESCRIPTION),
                            "port" to prop("integer", "CrowDevAgent TCP port (default: 19876)."),
                            "out" to
                                prop(
                                    "string",
                                    "Optional file path inside the project directory to save the PNG screenshot (default: .crow/build/crow-screenshot.png).",
                                ),
                        ),
                ),
            )
        return obj("tools" to ConfigNode.ArrayNode(tools))
    }

    private fun handleToolsCall(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val name = str(params, "name") ?: throw InvalidParamsException("Missing tool 'name'")
        val rawArgs = params.entries["arguments"]
        val args =
            when (rawArgs) {
                null,
                is ConfigNode.NullNode -> ConfigNode.ObjectNode(emptyMap())
                is ConfigNode.ObjectNode -> rawArgs
                else -> throw InvalidParamsException("Invalid 'arguments': expected JSON object")
            }
        val projectDir = confinedProjectDir(str(args, "projectDir"))
        if (name in PROJECT_TOOLS) requirePathDependenciesInside(projectDir)
        val lockRunner = if (name in PROJECT_TOOLS) projectLockRunner else null
        return if (lockRunner != null) {
            lockRunner(projectDir) { executeToolCall(name, args, projectDir) }
        } else {
            executeToolCall(name, args, projectDir)
        }
    }

    private fun executeToolCall(
        name: String,
        args: ConfigNode.ObjectNode,
        projectDir: File,
    ): ConfigNode.ObjectNode {
        // Only the tools that talk to the running app read `port`: a stray one on crow_build is
        // not an error.
        val port: Int by lazy { requirePort(args, defaultPort) }

        return when (name) {
            "crow_build" -> {
                val release = bool(args, "release") ?: false
                val explicitMinify = bool(args, "minify")
                val noMinify = bool(args, "noMinify") ?: false
                if (explicitMinify == true && noMinify) {
                    return toolResultText(
                        obj(
                                "ok" to ConfigNode.BoolNode(false),
                                "error" to
                                    ConfigNode.StringNode(
                                        "Cannot combine 'minify: true' with 'noMinify: true'"
                                    ),
                            )
                            .toCanonicalJson(),
                        isError = true,
                    )
                }
                val minify = if (noMinify) false else (explicitMinify ?: release)
                val res =
                    buildPipeline.build(
                        projectDir = projectDir,
                        options =
                            AndroidBuildOptions(
                                release = release,
                                minify = minify,
                                locked = bool(args, "locked") ?: false,
                                cacheDir = cacheDir,
                            ),
                    )
                val payload =
                    obj(
                            "apkPath" to
                                (res.apkFile?.absolutePath?.let(ConfigNode::StringNode)
                                    ?: ConfigNode.NullNode()),
                            "applicationId" to ConfigNode.StringNode(res.applicationId),
                            "diagnostics" to encodeDiagnostics(res.diagnostics),
                            "durationMs" to ConfigNode.IntNode(res.durationMs),
                            "error" to
                                (res.errorMessage?.let(ConfigNode::StringNode)
                                    ?: ConfigNode.NullNode()),
                            "mappingPath" to
                                (res.mappingFile?.absolutePath?.let(ConfigNode::StringNode)
                                    ?: ConfigNode.NullNode()),
                            "ok" to ConfigNode.BoolNode(res.ok),
                        )
                        .withPluginWarning()
                toolResultText(payload.toCanonicalJson(), isError = !res.ok)
            }
            "crow_test" -> {
                val res =
                    testRunner.run(
                        projectDir = projectDir,
                        options =
                            TestRunner.Options(
                                filter = str(args, "filter"),
                                locked = bool(args, "locked") ?: false,
                                cacheDir = cacheDir,
                            ),
                    )
                val payload =
                    obj(
                        "cases" to
                            ConfigNode.ArrayNode(
                                res.cases.map { c ->
                                    obj(
                                        "className" to ConfigNode.StringNode(c.className),
                                        "durationMs" to ConfigNode.IntNode(c.durationMs),
                                        "failureMessage" to
                                            (c.failureMessage?.let(ConfigNode::StringNode)
                                                ?: ConfigNode.NullNode()),
                                        "methodName" to ConfigNode.StringNode(c.methodName),
                                        "passed" to ConfigNode.BoolNode(c.passed),
                                        "skipped" to ConfigNode.BoolNode(c.skipped),
                                    )
                                }
                            ),
                        "diagnostics" to encodeDiagnostics(res.diagnostics),
                        "durationMs" to ConfigNode.IntNode(res.durationMs),
                        "error" to
                            (res.errorMessage?.let(ConfigNode::StringNode)
                                ?: ConfigNode.NullNode()),
                        "failed" to ConfigNode.IntNode(res.failed.toLong()),
                        "ok" to ConfigNode.BoolNode(res.ok),
                        "passed" to ConfigNode.IntNode(res.passed.toLong()),
                        "skipped" to ConfigNode.IntNode(res.skipped.toLong()),
                    )
                toolResultText(payload.toCanonicalJson(), isError = !res.ok)
            }
            "crow_preview" -> {
                val outDir = resolveConfinedPreviewDir(projectDir, str(args, "outDir"))
                val density =
                    number(args, "density")?.toFloat() ?: PreviewRunner.DEFAULT_DENSITY
                val dumpTree = bool(args, "dump") ?: false
                val res =
                    activePreviewRunner.run(
                        projectDir = projectDir,
                        options =
                            PreviewRunner.Options(
                                outDir = outDir,
                                filter = str(args, "filter"),
                                density = density,
                                dumpTree = dumpTree,
                                cacheDir = cacheDir,
                            ),
                    )
                val entries =
                    linkedMapOf<String, ConfigNode>().apply {
                        putAll(res.toJsonNode().entries)
                        put("diagnostics", encodeDiagnostics(res.diagnostics))
                        put(
                            "error",
                            res.errorMessage?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode(),
                        )
                    }
                toolResultText(ConfigNode.ObjectNode(entries).toCanonicalJson(), isError = !res.ok)
            }
            "crow_diagnostics" -> {
                val res =
                    buildPipeline.checkDiagnostics(
                        projectDir = projectDir,
                        options = AndroidBuildOptions(cacheDir = cacheDir),
                    )
                val lintFindings =
                    try {
                        val manifest = ManifestLoader.load(projectDir).manifest
                        val canonicalDir = projectDir.canonicalFile
                        val lintSources =
                            SourceLayout(canonicalDir, manifest).mainSources().map { file ->
                                val rel =
                                    runCatching { file.canonicalFile.relativeTo(canonicalDir).path }
                                        .getOrElse { file.path }
                                        .replace(File.separatorChar, '/')
                                LintSource(path = rel, text = file.readText())
                            }
                        CrowLinter.lint(
                                lintSources,
                                LintOptions(rootPackage = manifest.packageName),
                            )
                            .findings
                    } catch (e: Exception) {
                        listOf(
                            crow.codegen.lint.LintFinding(
                                rule = "CL0000",
                                severity = LintSeverity.ERROR,
                                file = ManifestLoader.findManifestFile(projectDir)?.name ?: "crow.jsonc",
                                line = 1,
                                column = 1,
                                message = "Crow linter failed: ${e.message ?: e::class.simpleName}",
                            )
                        )
                    }
                val lintNode =
                    ConfigNode.ArrayNode(
                        lintFindings.map { f ->
                            obj(
                                "column" to ConfigNode.IntNode(f.column.toLong()),
                                "file" to ConfigNode.StringNode(f.file),
                                "line" to ConfigNode.IntNode(f.line.toLong()),
                                "message" to ConfigNode.StringNode(f.message),
                                "rule" to ConfigNode.StringNode(f.rule),
                                "severity" to
                                    ConfigNode.StringNode(
                                        if (f.severity == LintSeverity.ERROR) "error" else "warning"
                                    ),
                            )
                        }
                    )
                val payload =
                    obj(
                            "diagnostics" to encodeDiagnostics(res.diagnostics),
                            "durationMs" to ConfigNode.IntNode(res.durationMs),
                            "error" to
                                (res.errorMessage?.let(ConfigNode::StringNode)
                                    ?: ConfigNode.NullNode()),
                            "lint" to lintNode,
                            "ok" to ConfigNode.BoolNode(res.ok),
                        )
                        .withPluginWarning()
                toolResultText(payload.toCanonicalJson(), isError = !res.ok)
            }
            "crow_hot_reload" -> {
                val host = requireLoopbackHost(args, defaultHost)
                val changedFiles = buildList {
                    str(args, "file")
                        ?.takeIf { it.isNotBlank() }
                        ?.let { raw ->
                            add(confinedSourceFile(projectDir, raw))
                        }
                    typed<ConfigNode.ArrayNode>(args, "files", "an array of paths")
                        ?.elements
                        ?.forEach { elem ->
                            val raw =
                                (elem as? ConfigNode.StringNode)?.value
                                    ?: throw InvalidParamsException(
                                        "Invalid 'files' argument (expected an array of paths)"
                                    )
                            if (raw.isNotBlank()) add(confinedSourceFile(projectDir, raw))
                        }
                }
                val res =
                    hotReloadService.reload(
                        projectDir = projectDir,
                        options =
                            Tier2HotReloadOptions(
                                changedFiles = changedFiles,
                                host = host,
                                port = port,
                                minSdk = int(args, "minSdk"),
                                cacheDir = cacheDir,
                            ),
                    )
                val payload =
                    obj(
                        "applyMs" to ConfigNode.IntNode(res.applyMs),
                        "changedClassCount" to ConfigNode.IntNode(res.changedClassCount.toLong()),
                        "compileMs" to ConfigNode.IntNode(res.compileMs),
                        "dexBytes" to ConfigNode.IntNode(res.dexBytes.toLong()),
                        "dexMs" to ConfigNode.IntNode(res.dexMs),
                        "diagnostics" to encodeDiagnostics(res.diagnostics),
                        "diffMs" to ConfigNode.IntNode(res.diffMs),
                        "incremental" to ConfigNode.BoolNode(res.incremental),
                        "message" to ConfigNode.StringNode(res.message),
                        "ok" to ConfigNode.BoolNode(res.ok),
                        "pushMs" to ConfigNode.IntNode(res.pushMs),
                        "reloadedKeys" to
                            ConfigNode.ArrayNode(res.reloadedKeys.map(ConfigNode::StringNode)),
                        "reusedConnection" to ConfigNode.BoolNode(res.reusedConnection),
                        "skippedNoOp" to ConfigNode.BoolNode(res.skippedNoOp),
                        "totalMs" to ConfigNode.IntNode(res.totalMs),
                    )
                toolResultText(payload.toCanonicalJson(), isError = !res.ok)
            }
            "crow_snapshot" -> {
                val mode = (str(args, "mode")?.trim()?.takeIf { it.isNotEmpty() }) ?: "semantic"
                if (mode != "semantic" && mode != "raw") {
                    throw InvalidParamsException(
                        "Invalid 'mode' argument for crow_snapshot (expected 'semantic' or 'raw')"
                    )
                }
                val host = requireLoopbackHost(args, defaultHost)
                if (mode == "raw") {
                    val filter = str(args, "filter")
                    runDevAgentTool(host, port) {
                        val json = DevAgentClient.inspectTree(host, port, filter)
                        toolResultText(json, isError = !parseTopLevelOkOrDefault(json, default = true))
                    }
                } else {
                    val text = str(args, "text")
                    val within = str(args, "within")
                    val kind = str(args, "kind")
                    val from = int(args, "from")
                    if (from != null && from < 0) {
                        throw InvalidParamsException("Invalid 'from' argument (must be >= 0)")
                    }
                    val payloadEntries = linkedMapOf<String, ConfigNode>()
                    if (text != null) payloadEntries["text"] = ConfigNode.StringNode(text)
                    if (within != null) payloadEntries["within"] = ConfigNode.StringNode(within)
                    if (kind != null) payloadEntries["kind"] = ConfigNode.StringNode(kind)
                    if (from != null) payloadEntries["from"] = ConfigNode.IntNode(from.toLong())
                    val payloadJson = ConfigNode.ObjectNode(payloadEntries).toCanonicalJson()
                    val isQuery = text != null || within != null || kind != null
                    runDevAgentTool(host, port) {
                        val json =
                            if (isQuery) DevAgentClient.semanticQuery(host, port, payloadJson)
                            else DevAgentClient.semanticSnapshot(host, port, payloadJson)
                        toolResultText(json, isError = !parseTopLevelOkOrDefault(json, default = true))
                    }
                }
            }
            "crow_act" -> {
                val modeArg = str(args, "mode")?.trim()?.takeIf { it.isNotEmpty() }
                if (modeArg != null && modeArg != "semantic" && modeArg != "pointer") {
                    throw InvalidParamsException(
                        "Invalid 'mode' argument for crow_act (expected 'semantic' or 'pointer')"
                    )
                }
                val usePointer =
                    modeArg == "pointer" ||
                        (modeArg == null && "action" in args.entries && "steps" !in args.entries)
                if (usePointer) {
                    val action = str(args, "action")?.trim()
                    if (action.isNullOrEmpty()) {
                        throw InvalidParamsException(
                            "Missing required 'action' argument for crow_act in pointer mode"
                        )
                    }
                    // The app reads these leniently (a wrong type falls back to a default), so a
                    // mistyped argument is caught here rather than acted on.
                    for (key in listOf("nodeId", "text", "value")) str(args, key)
                    bool(args, "append")
                    for (key in listOf("x", "y", "dx", "dy")) number(args, key)
                    val host = requireLoopbackHost(args, defaultHost)
                    runDevAgentTool(host, port) {
                        // Strip transport routing keys before sending action payload to CrowDevAgent.
                        val filteredEntries =
                            args.entries.filterKeys {
                                it != "host" && it != "port" && it != "projectDir" && it != "mode"
                            }
                        val actionJson = ConfigNode.ObjectNode(filteredEntries).toCanonicalJson()
                        val json = DevAgentClient.act(host, port, actionJson)
                        val ok = parseTopLevelOkOrDefault(json, default = false)
                        toolResultText(json, isError = !ok)
                    }
                } else {
                    val stepsNode =
                        typed<ConfigNode.ArrayNode>(args, "steps", "an array of step objects")
                            ?: throw InvalidParamsException(
                                "Missing required 'steps' argument for crow_act (pass 'steps' array, or set mode='pointer' with 'action')"
                            )
                    val host = requireLoopbackHost(args, defaultHost)
                    val payloadJson =
                        ConfigNode.ObjectNode(linkedMapOf("steps" to stepsNode)).toCanonicalJson()
                    runDevAgentTool(host, port) {
                        val json = DevAgentClient.semanticAct(host, port, payloadJson)
                        val ok = parseTopLevelOkOrDefault(json, default = false)
                        toolResultText(json, isError = !ok)
                    }
                }
            }
            "crow_inspect_signals" -> {
                val host = requireLoopbackHost(args, defaultHost)
                runDevAgentTool(host, port) {
                    val filter = str(args, "filter")
                    val json = DevAgentClient.inspectGraph(host, port, filter)
                    toolResultText(json, isError = !parseTopLevelOkOrDefault(json, default = true))
                }
            }
            "crow_trace" -> {
                val host = requireLoopbackHost(args, defaultHost)
                runDevAgentTool(host, port) {
                    val durationMs = (int(args, "durationMs") ?: 0).coerceIn(0, 10_000)
                    val json = DevAgentClient.captureTrace(host, port, durationMs)
                    toolResultText(json, isError = !parseTopLevelOkOrDefault(json, default = true))
                }
            }
            "crow_screenshot" -> {
                val host = requireLoopbackHost(args, defaultHost)
                val outPath = str(args, "out")
                val targetFile =
                    try {
                        // Always confine to the MCP server's own project directory (never
                        // caller-supplied projectDir).
                        resolveConfinedScreenshotFile(projectRoot.toFile(), outPath)
                    } catch (e: IllegalArgumentException) {
                        val errPayload =
                            obj(
                                "error" to
                                    ConfigNode.StringNode(
                                        e.message ?: "Invalid screenshot output path"
                                    ),
                                "ok" to ConfigNode.BoolNode(false),
                            )
                        return toolResultText(errPayload.toCanonicalJson(), isError = true)
                    }
                runDevAgentTool(host, port) {
                    val pngBytes = DevAgentClient.snapshotPng(host, port)
                    if (pngBytes.isEmpty()) {
                        return@runDevAgentTool toolResultText(
                            """{"ok":false,"error":"Target returned empty PNG payload"}""",
                            isError = true,
                        )
                    }
                    targetFile.parentFile?.mkdirs()
                    targetFile.writeBytes(pngBytes)
                    val savedPath = targetFile.absolutePath
                    val blocks =
                        listOf(
                            obj(
                                "data" to
                                    ConfigNode.StringNode(
                                        Base64.getEncoder().encodeToString(pngBytes)
                                    ),
                                "mimeType" to ConfigNode.StringNode("image/png"),
                                "type" to ConfigNode.StringNode("image"),
                            ),
                            obj(
                                "text" to
                                    ConfigNode.StringNode(
                                        "Saved screenshot (${pngBytes.size} bytes) to $savedPath"
                                    ),
                                "type" to ConfigNode.StringNode("text"),
                            ),
                        )
                    obj(
                        "content" to ConfigNode.ArrayNode(blocks),
                        "isError" to ConfigNode.BoolNode(false),
                    )
                }
            }
            else -> throw InvalidParamsException("Unknown MCP tool '$name'")
        }
    }

    private fun runDevAgentTool(
        host: String,
        port: Int,
        block: () -> ConfigNode.ObjectNode,
    ): ConfigNode.ObjectNode =
        try {
            block()
        } catch (e: InvalidParamsException) {
            // A malformed argument is the client's mistake, not the agent's: answer -32602.
            throw e
        } catch (e: Exception) {
            val errPayload =
                obj(
                    "error" to
                        ConfigNode.StringNode(
                            "CrowDevAgent at $host:$port failed: ${e.message ?: e::class.simpleName}"
                        ),
                    "ok" to ConfigNode.BoolNode(false),
                )
            toolResultText(errPayload.toCanonicalJson(), isError = true)
        }

    private fun parseTopLevelOkOrDefault(json: String, default: Boolean): Boolean {
        val parsed =
            runCatching { JsoncParser.parse(json, "<dev-agent>") }.getOrNull()
                as? ConfigNode.ObjectNode ?: return default
        return (parsed.entries["ok"] as? ConfigNode.BoolNode)?.value ?: default
    }

    private fun isValidRpcId(node: ConfigNode?): Boolean =
        node is ConfigNode.StringNode || node is ConfigNode.IntNode || node is ConfigNode.NullNode

    private fun encodeDiagnostics(diags: List<crow.live.CompileDiagnostic>): ConfigNode.ArrayNode =
        ConfigNode.ArrayNode(
            diags.map { d ->
                obj(
                    "code" to (d.code?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                    "column" to ConfigNode.IntNode(d.column.toLong()),
                    "file" to (d.file?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                    "line" to ConfigNode.IntNode(d.line.toLong()),
                    "message" to ConfigNode.StringNode(d.message),
                    "severity" to ConfigNode.StringNode(d.severity),
                )
            }
        )

    private fun toolDef(
        name: String,
        description: String,
        properties: LinkedHashMap<String, ConfigNode>,
        required: List<String> = emptyList(),
    ): ConfigNode.ObjectNode {
        val schema = LinkedHashMap<String, ConfigNode>()
        schema["properties"] = ConfigNode.ObjectNode(properties)
        if (required.isNotEmpty()) {
            schema["required"] = ConfigNode.ArrayNode(required.map(ConfigNode::StringNode))
        }
        schema["type"] = ConfigNode.StringNode("object")
        return obj(
            "description" to ConfigNode.StringNode(description),
            "inputSchema" to ConfigNode.ObjectNode(schema),
            "name" to ConfigNode.StringNode(name),
        )
    }

    private fun prop(type: String, description: String): ConfigNode.ObjectNode =
        obj(
            "description" to ConfigNode.StringNode(description),
            "type" to ConfigNode.StringNode(type),
        )

    private fun toolResultText(text: String, isError: Boolean): ConfigNode.ObjectNode =
        obj(
            "content" to
                ConfigNode.ArrayNode(
                    listOf(
                        obj(
                            "text" to ConfigNode.StringNode(text),
                            "type" to ConfigNode.StringNode("text"),
                        )
                    )
                ),
            "isError" to ConfigNode.BoolNode(isError),
        )

    private fun obj(vararg pairs: Pair<String, ConfigNode>): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(linkedMapOf(*pairs))

    /**
     * [key]'s node, or `null` when absent or JSON `null`. A value of another JSON type is an
     * invalid-params error: an agent sending `"release": "true"` must hear about it, not get a
     * debug build reported as success.
     */
    private inline fun <reified T : ConfigNode> typed(
        o: ConfigNode.ObjectNode,
        key: String,
        expected: String,
    ): T? {
        val node = o.entries[key] ?: return null
        if (node is ConfigNode.NullNode) return null
        return node as? T
            ?: throw InvalidParamsException("Invalid '$key' argument (expected $expected)")
    }

    private fun str(o: ConfigNode.ObjectNode, key: String): String? =
        typed<ConfigNode.StringNode>(o, key, "a string")?.value

    private fun bool(o: ConfigNode.ObjectNode, key: String): Boolean? =
        typed<ConfigNode.BoolNode>(o, key, "true or false")?.value

    private fun number(o: ConfigNode.ObjectNode, key: String): Double? =
        when (val node = typed<ConfigNode>(o, key, "a number")) {
            null -> null
            is ConfigNode.IntNode -> node.value.toDouble()
            is ConfigNode.DoubleNode -> node.value
            else -> throw InvalidParamsException("Invalid '$key' argument (expected a number)")
        }

    private fun int(o: ConfigNode.ObjectNode, key: String): Int? {
        val raw = typed<ConfigNode.IntNode>(o, key, "an integer")?.value ?: return null
        if (raw !in Int.MIN_VALUE..Int.MAX_VALUE) {
            throw InvalidParamsException("Invalid '$key' argument $raw (out of range)")
        }
        return raw.toInt()
    }

    private fun requirePort(args: ConfigNode.ObjectNode, fallback: Int): Int {
        val node = args.entries["port"] ?: return fallback
        if (node is ConfigNode.NullNode) return fallback
        val raw =
            (node as? ConfigNode.IntNode)?.value
                ?: throw InvalidParamsException(
                    "Invalid 'port' argument (expected integer 1..65535)"
                )
        if (raw !in 1L..65535L) {
            throw InvalidParamsException("Invalid 'port' argument $raw (expected 1..65535)")
        }
        return raw.toInt()
    }

    private fun requireLoopbackHost(args: ConfigNode.ObjectNode, fallback: String): String {
        val node = args.entries["host"]
        val raw =
            when (node) {
                null,
                is ConfigNode.NullNode -> fallback
                is ConfigNode.StringNode -> node.value
                else ->
                    throw InvalidParamsException(
                        "Invalid 'host' argument (expected loopback host: 127.0.0.1, ::1, or localhost)"
                    )
            }
        return try {
            LoopbackHostValidator.normalizeAndRequireLoopback(raw)
        } catch (e: IllegalArgumentException) {
            throw InvalidParamsException(e.message ?: "Invalid 'host' argument '$raw'")
        }
    }

    /**
     * Adds a `warning` field when Crow's compiler plugin wasn't found: a clean result would
     * otherwise tell the agent its code passed Crow's checks when they never ran (lsp-mcp
     * review #12).
     */
    private val crowPluginFound: Boolean by lazy {
        K2BuildCompiler.findCrowCompilerPluginJar() != null
    }

    private fun ConfigNode.ObjectNode.withPluginWarning(): ConfigNode.ObjectNode =
        if (crowPluginFound) {
            this
        } else {
            ConfigNode.ObjectNode(
                LinkedHashMap(entries).apply {
                    put("warning", ConfigNode.StringNode(K2BuildCompiler.MISSING_PLUGIN_MESSAGE))
                }
            )
        }

    /**
     * The project `crow mcp` was started for (`--project`), canonical. An agent driving this server
     * may be prompt-injected, so nothing a tool reads, compiles, runs or writes may lie outside it.
     */
    private val projectRoot: Path by lazy { defaultProjectDir.canonicalFile.toPath() }

    /**
     * [raw] (relative to [projectRoot]) resolved through symlinks, or an error if it leaves
     * [projectRoot].
     */
    private fun confinedProjectDir(raw: String?): File {
        if (raw.isNullOrBlank()) return projectRoot.toFile()
        val f = File(raw)
        val resolved =
            resolveRealPathIncludingDangling(
                if (f.isAbsolute) f else projectRoot.resolve(raw).toFile()
            )
        if (!resolved.startsWith(projectRoot)) {
            throw InvalidParamsException(
                "projectDir is outside the project crow mcp was started for: $projectRoot"
            )
        }
        return resolved.toFile()
    }

    /** A hot-reload input: an existing `.kt` file inside [projectDir], symlinks resolved. */
    private fun confinedSourceFile(projectDir: File, raw: String): File {
        val f = File(raw)
        val resolved =
            resolveRealPathIncludingDangling(if (f.isAbsolute) f else File(projectDir, raw))
        if (!resolved.startsWith(projectDir.toPath())) {
            throw InvalidParamsException("Hot reload file is outside the project: $raw")
        }
        if (!Files.isRegularFile(resolved) || !resolved.fileName.toString().endsWith(".kt")) {
            throw InvalidParamsException("Hot reload file must be an existing .kt file: $raw")
        }
        return resolved.toFile()
    }

    /**
     * `{ "path": "../shared" }` dependencies are allowed in crow.jsonc (sibling projects in one
     * workspace), but under `crow mcp` they too must stay inside [projectRoot]: otherwise an agent
     * could point a build at code anywhere on disk. An unreadable manifest is left to the tool,
     * which reports the parse error itself.
     */
    private fun requirePathDependenciesInside(projectDir: File) {
        val manifest =
            runCatching {
                ManifestLoader.findManifestFile(projectDir)?.let {
                    ManifestLoader.loadFile(it).manifest
                }
            }
                .getOrNull() ?: return
        for ((name, spec) in manifest.dependencies + manifest.testDependencies) {
            if (spec !is DependencySpec.LocalPath) continue
            val f = File(spec.path)
            val resolved =
                resolveRealPathIncludingDangling(
                    if (f.isAbsolute) f else File(projectDir, spec.path)
                )
            if (!resolved.startsWith(projectRoot)) {
                throw InvalidParamsException(
                    "Dependency '$name' points outside the project crow mcp was started for ($projectRoot): ${spec.path}"
                )
            }
        }
    }

    private fun resolveConfinedPreviewDir(projectDir: File, outDir: String?): File {
        val canonProject = projectDir.canonicalFile.toPath()
        val rawTarget =
            if (outDir.isNullOrBlank()) {
                File(projectDir, ".crow/build/previews")
            } else {
                val f = File(outDir)
                if (f.isAbsolute) f else File(projectDir, outDir)
            }
        val resolved = resolveRealPathIncludingDangling(rawTarget)
        if (!resolved.startsWith(canonProject) || resolved == canonProject) {
            val label = outDir ?: ".crow/build/previews"
            throw IllegalArgumentException(
                "crow_preview 'outDir' path must stay inside project directory ($canonProject); rejected '$label'"
            )
        }
        if (Files.isRegularFile(resolved)) {
            throw IllegalArgumentException(
                "crow_preview 'outDir' path must be a directory, not a regular file: $resolved"
            )
        }
        return resolved.toFile()
    }

    private fun resolveConfinedScreenshotFile(projectDir: File, outPath: String?): File {
        val canonProject = projectDir.canonicalFile.toPath()
        val rawTarget =
            if (outPath.isNullOrBlank()) {
                File(projectDir, ".crow/build/crow-screenshot.png")
            } else {
                val f = File(outPath)
                if (f.isAbsolute) f else File(projectDir, outPath)
            }
        val resolved = resolveRealPathIncludingDangling(rawTarget)
        if (!resolved.startsWith(canonProject) || resolved == canonProject) {
            val label = outPath ?: ".crow/build/crow-screenshot.png"
            throw IllegalArgumentException(
                "crow_screenshot 'out' path must stay inside project directory ($canonProject); rejected '$label'"
            )
        }
        if (Files.isDirectory(resolved)) {
            throw IllegalArgumentException(
                "crow_screenshot 'out' path must be a file path, not a directory: $resolved"
            )
        }
        return resolved.toFile()
    }

    private fun resolveRealPathIncludingDangling(file: File): Path {
        var current = file.toPath().toAbsolutePath()
        var hops = 0
        while (hops < 40) {
            val tail = ArrayDeque<Path>()
            var probe: Path? = current
            while (probe != null && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
                probe.fileName?.let { tail.addFirst(it) }
                probe = probe.parent
            }
            if (probe == null) break
            if (Files.isSymbolicLink(probe)) {
                val linkTarget = Files.readSymbolicLink(probe)
                val base = probe.parent ?: probe
                var next = if (linkTarget.isAbsolute) linkTarget else base.resolve(linkTarget)
                for (seg in tail) next = next.resolve(seg)
                current = next
                hops++
                continue
            }
            var resolved = probe.toRealPath()
            for (seg in tail) {
                resolved = resolved.resolve(seg)
            }
            return resolved.normalize()
        }
        throw IllegalArgumentException("Too many symlink levels resolving path: ${file.path}")
    }

    private fun rpcSuccess(idNode: ConfigNode?, result: ConfigNode): String =
        obj(
                "id" to (idNode ?: ConfigNode.NullNode()),
                "jsonrpc" to ConfigNode.StringNode("2.0"),
                "result" to result,
            )
            .toCanonicalJson()

    private fun rpcError(idNode: ConfigNode?, code: Int, message: String): String =
        obj(
                "error" to
                    obj(
                        "code" to ConfigNode.IntNode(code.toLong()),
                        "message" to ConfigNode.StringNode(message),
                    ),
                "id" to (idNode ?: ConfigNode.NullNode()),
                "jsonrpc" to ConfigNode.StringNode("2.0"),
            )
            .toCanonicalJson()

    public companion object {
        /**
         * The newest MCP specification version this server implements: the answer to a client
         * asking for one it doesn't know (the spec says to offer the latest supported version).
         */
        public const val PROTOCOL_VERSION: String = "2025-06-18"

        /** MCP specification versions accepted during `initialize` negotiation. */
        public val SUPPORTED_PROTOCOL_VERSIONS: Set<String> =
            setOf(
                "2024-11-05",
                "2025-03-26",
                "2025-06-18",
            )

        private const val LOOPBACK_HOST_DESCRIPTION: String =
            "CrowDevAgent loopback host: 127.0.0.1, ::1, or localhost (default: 127.0.0.1)."
        private const val MAX_LINE_CHARS: Int = 16 * 1024 * 1024
        private const val MAX_BATCH: Int = 64

        /**
         * Tools that build, compile or run the project's code, so its path dependencies must stay
         * inside.
         */
        private val PROJECT_TOOLS: Set<String> =
            setOf("crow_build", "crow_test", "crow_preview", "crow_diagnostics", "crow_hot_reload")
    }
}
