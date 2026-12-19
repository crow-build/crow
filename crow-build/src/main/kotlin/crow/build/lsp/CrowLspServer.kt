package crow.build.lsp

import crow.build.android.AndroidSdkLocator
import crow.build.android.K2BuildCompiler
import crow.build.android.SourceLayout
import crow.build.android.androidBuildRoot
import crow.build.android.defaultFlavorOf
import crow.build.resolve.CrowLock
import crow.build.resolve.MavenResolver
import crow.build.resolve.ResolutionQuery
import crow.codegen.CrowVersion
import crow.codegen.app.AppSource
import crow.codegen.app.CrowConfigGenerator
import crow.codegen.app.findCrowAppPlan
import crow.codegen.app.generateCrowActivityKotlin
import crow.codegen.app.generateCrowApplicationKotlin
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestFormat
import crow.codegen.manifest.ManifestIssueSeverity
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.ManifestParseException
import crow.codegen.manifest.ManifestValidationException
import crow.codegen.manifest.ManifestValidator
import crow.codegen.manifest.TomlParser
import crow.codegen.manifest.toCanonicalJson
import crow.codegen.routes.RouteSource
import crow.codegen.routes.RoutesException
import crow.codegen.routes.generateRoutes
import crow.live.CompileDiagnostic
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * First-class Crow Language Server Protocol (LSP 3.17) server backed by Crow's warm
 * [K2BuildCompiler], `:crow-compiler` (`CR1001`–`CR2007`), and `crow-codegen` (`crow.routes` /
 * `@CrowApp`).
 *
 * Speaks standard `Content-Length`-framed JSON-RPC 2.0 over stdio (`crow lsp` / `CrowDaemonMain
 * --lsp`). Supports:
 * - Lifecycle (`initialize`, `initialized`, `shutdown`, `exit`)
 * - Full document sync (`didOpen`, `didChange`, `didSave`, `didClose`)
 * - Live K2 + Crow `CR1001`–`CR2007` diagnostics (`textDocument/publishDiagnostics`) on unsaved
 *   overlay buffers
 * - Quick-fix code actions (`textDocument/codeAction`) for `CR1001` (`by { }` / `untrack { }`) &
 *   `CR1002`
 * - Crow-aware `textDocument/hover`, `textDocument/completion`, and `textDocument/definition`
 *   (including `@Ui` components, `@Page` file-based routes, and `@Inject`/`@Provides` bindings).
 *
 * @param defaultWorkspaceDir Fallback workspace root used before `initialize` supplies `rootUri` or
 *   `workspaceFolders` (and the confinement boundary for manifest/file reads).
 * @param compiler Warm [K2BuildCompiler] instance reused across diagnostics analyses.
 * @param extraClasspath Additional classpath entries appended to the project analysis classpath
 *   (primarily for tests or custom toolchains).
 * @param crowCompilerPluginJar Explicit path to `crow-compiler*.jar`; auto-discovered when `null`.
 * @param asyncDiagnostics When `true`, runs K2 diagnostics on a dedicated background thread so
 *   hover/completion stay responsive during compiles.
 */
public class CrowLspServer(
    private val defaultWorkspaceDir: File = File("."),
    private val compiler: K2BuildCompiler = K2BuildCompiler(),
    private val extraClasspath: List<File> = emptyList(),
    private val crowCompilerPluginJar: File? = null,
    private val asyncDiagnostics: Boolean = false,
) : AutoCloseable {

    private data class OpenDocument(
        val uri: String,
        val file: File?,
        val version: Int,
        val text: String,
        /** The editor's language for the buffer; it decides whether a non-file buffer is Kotlin. */
        val languageId: String? = null,
    )

    private data class FileFingerprint(
        val exists: Boolean,
        val sha256: String?,
    )

    private data class ClasspathCacheKey(
        val projectRootPath: String,
        val jsonc: FileFingerprint,
        val toml: FileFingerprint,
        val lock: FileFingerprint,
    )

    private data class CachedClasspath(
        val key: ClasspathCacheKey,
        val androidJar: File?,
        val resolvedJars: List<File>,
    )

    private val openDocuments = ConcurrentHashMap<String, OpenDocument>()
    private val latestDiagnostics = ConcurrentHashMap<String, List<CompileDiagnostic>>()
    private val classpathCache = ConcurrentHashMap<String, CachedClasspath>()
    private val classpathCacheLocks = ConcurrentHashMap<String, Any>()
    private val writeLock = Any()
    private val diagExecutor =
        if (asyncDiagnostics) {
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "crow-lsp-diagnostics").apply { isDaemon = true }
            }
        } else {
            null
        }

    @Volatile private var workspaceDir: File = defaultWorkspaceDir.canonicalFile

    @Volatile private var initialized: Boolean = false

    @Volatile private var shutdownRequested: Boolean = false

    /**
     * Held while checking that an analysis is still current and publishing it, and while closing a
     * document, so a slow analysis can't land its diagnostics after the close cleared them.
     */
    private val publishLock = Any()

    /** Testable dependency resolution hook (defaults to [MavenResolver.resolve]). */
    internal var dependencyResolver:
        (
            projectRoot: File,
            manifest: crow.codegen.manifest.CrowManifest,
            existingLock: CrowLock?,
        ) -> List<File> =
        { projectRoot, manifest, existingLock ->
            MavenResolver()
                .resolve(
                    projectDir = projectRoot,
                    manifest = manifest,
                    query = ResolutionQuery.AndroidRuntime,
                    existingLock = existingLock,
                    locked = existingLock != null,
                )
                .classpathJars
        }

    /**
     * Runs the blocking LSP loop on process stdin/stdout with stdout isolation: `System.out` is
     * redirected to `System.err` while serving so compiler/daemon logs never corrupt
     * `Content-Length` JSON-RPC frames. Returns `0` on clean `shutdown` + `exit`, or `1` if `exit`
     * arrived without `shutdown`.
     */
    public fun serveStdio(): Int {
        val rawOut: PrintStream = System.out
        System.setOut(System.err)
        return try {
            serve(BufferedInputStream(System.`in`), rawOut)
        } finally {
            // Stop the analysis thread first: a compile still running would otherwise log onto
            // the restored stdout.
            close()
            rawOut.flush()
            System.setOut(rawOut)
        }
    }

    /**
     * Runs the blocking `Content-Length`-framed LSP loop reading from [input] and writing responses
     * and server notifications to [output]. Returns `0` when cleanly shut down, `1` on ungraceful
     * `exit` before `shutdown`.
     */
    public fun serve(input: InputStream, output: OutputStream): Int {
        val bufferedIn = if (input is BufferedInputStream) input else BufferedInputStream(input)
        return serveMessages(
            readMessage = {
                try {
                    readFramedMessage(bufferedIn)
                } catch (e: IllegalArgumentException) {
                    System.err.println("crow-lsp framing error: ${e.message}")
                    null
                }
            },
            writeMessage = { json -> writeFramedBytes(output, json.toByteArray(StandardCharsets.UTF_8)) },
        )
    }

    /**
     * Runs the blocking message-oriented LSP loop used by both stdio `Content-Length` framing and
     * daemon `CHANNEL_LSP` framing (`DS-35`). [writeMessage] is always invoked under [writeLock].
     */
    internal fun serveMessages(
        readMessage: () -> String?,
        writeMessage: (String) -> Unit,
        onBusyChanged: (Boolean) -> Unit = {},
    ): Int {
        fun emit(payload: ConfigNode.ObjectNode) {
            val json = payload.toCanonicalJson()
            synchronized(writeLock) {
                writeMessage(json)
            }
        }
        while (true) {
            val rawMessage = readMessage() ?: break
            onBusyChanged(true)
            try {
                val exit = processSingleMessage(rawMessage, ::emit)
                if (exit != null) return exit
            } finally {
                onBusyChanged(false)
            }
        }
        return if (shutdownRequested) 0 else 1
    }

    private fun processSingleMessage(
        rawMessage: String,
        emit: (ConfigNode.ObjectNode) -> Unit,
    ): Int? {
            val parsedAny = runCatching {
                JsoncParser.parse(rawMessage, "lsp-request")
            }
                .getOrElse { err ->
                    emit(rpcError(ConfigNode.NullNode(), -32700, "Parse error: ${err.message}"))
                    return null
                }
            val parsed =
                parsedAny as? ConfigNode.ObjectNode
                    ?: run {
                        emit(
                            rpcError(
                                ConfigNode.NullNode(),
                                -32600,
                                "Invalid Request: expected JSON object",
                            )
                        )
                        return null
                    }

            val method = (parsed.entries["method"] as? ConfigNode.StringNode)?.value
            val hasId = "id" in parsed.entries
            val rawId = parsed.entries["id"]
            if (hasId && !isValidRpcId(rawId)) {
                emit(
                    rpcError(
                        ConfigNode.NullNode(),
                        -32600,
                        "Invalid Request: 'id' must be a string, integer, or null",
                    )
                )
                return null
            }
            val idNode = rawId ?: ConfigNode.NullNode()

            if (method == null) {
                if (hasId) {
                    emit(rpcError(idNode, -32600, "Invalid Request: missing 'method'"))
                }
                return null
            }

            val rawParams = parsed.entries["params"]
            val params =
                when (rawParams) {
                    null,
                    is ConfigNode.NullNode -> ConfigNode.ObjectNode(emptyMap())
                    is ConfigNode.ObjectNode -> rawParams
                    else -> {
                        if (hasId) {
                            emit(
                                rpcError(
                                    idNode,
                                    -32602,
                                    "Invalid params: expected JSON object or null",
                                )
                            )
                        }
                        return null
                    }
                }

            if (method == "exit") {
                return if (shutdownRequested) 0 else 1
            }

            if (!hasId) {
                if (initialized && !shutdownRequested) {
                    try {
                        handleNotification(method, params, emit)
                    } catch (e: Exception) {
                        System.err.println(
                            "crow-lsp notification error ($method): ${e.message ?: e::class.simpleName}"
                        )
                    }
                }
                return null
            }

            val response =
                try {
                    if (shutdownRequested) {
                        rpcError(idNode, -32600, "Server is shutting down")
                    } else if (!initialized && method != "initialize") {
                        rpcError(idNode, -32002, "Server not initialized")
                    } else {
                        handleRequest(idNode, method, params)
                    }
                } catch (e: Exception) {
                    rpcError(
                        idNode,
                        -32603,
                        e.message ?: e::class.simpleName ?: "Internal LSP error",
                    )
                }
            emit(response)
            return null
    }

    /** Stops the background diagnostics executor (when `asyncDiagnostics = true`). */
    override fun close() {
        diagExecutor?.shutdownNow()
        diagExecutor?.awaitTermination(2, TimeUnit.SECONDS)
    }

    private fun handleRequest(
        idNode: ConfigNode,
        method: String,
        params: ConfigNode.ObjectNode,
    ): ConfigNode.ObjectNode {
        val result: ConfigNode =
            when (method) {
                "initialize" -> {
                    if (initialized) {
                        return rpcError(idNode, -32600, "Server already initialized")
                    }
                    handleInitialize(params)
                }
                "shutdown" -> {
                    shutdownRequested = true
                    ConfigNode.NullNode()
                }
                "textDocument/hover" -> handleHover(params)
                "textDocument/completion" -> handleCompletion(params)
                "textDocument/definition" -> handleDefinition(params)
                "textDocument/codeAction" -> handleCodeAction(params)
                else -> return rpcError(idNode, -32601, "Method not found: '$method'")
            }
        return obj(
            "id" to idNode,
            "jsonrpc" to ConfigNode.StringNode("2.0"),
            "result" to result,
        )
    }

    private fun handleNotification(
        method: String,
        params: ConfigNode.ObjectNode,
        emitMessage: (ConfigNode.ObjectNode) -> Unit,
    ) {
        when (method) {
            "initialized",
            "$/cancelRequest",
            "$/setTrace" -> Unit
            "textDocument/didOpen" -> {
                val td = params.entries["textDocument"] as? ConfigNode.ObjectNode ?: return
                val uri = str(td, "uri") ?: return
                val text = str(td, "text") ?: return
                val version = int(td, "version") ?: 0
                val file = uriToFile(uri)
                val doc =
                    OpenDocument(
                        uri = uri,
                        file = file,
                        version = version,
                        text = text,
                        languageId = str(td, "languageId"),
                    )
                openDocuments[uri] = doc
                scheduleDiagnostics(doc, emitMessage)
            }
            "textDocument/didChange" -> {
                val td = params.entries["textDocument"] as? ConfigNode.ObjectNode ?: return
                val uri = str(td, "uri") ?: return
                val prev = openDocuments[uri]
                val version = int(td, "version") ?: ((prev?.version ?: 0) + 1)
                val changes =
                    (params.entries["contentChanges"] as? ConfigNode.ArrayNode)?.elements.orEmpty()
                if (changes.isEmpty()) return
                var updatedText = prev?.text.orEmpty()
                var appliedAny = false
                for (el in changes) {
                    val changeObj = el as? ConfigNode.ObjectNode ?: continue
                    val changeText = str(changeObj, "text") ?: continue
                    val rangeObj = changeObj.entries["range"] as? ConfigNode.ObjectNode
                    updatedText =
                        if (rangeObj != null) {
                            applyIncrementalChangeSafely(updatedText, rangeObj, changeText)
                        } else {
                            changeText
                        }
                    appliedAny = true
                }
                if (!appliedAny) return
                val doc =
                    OpenDocument(
                        uri = uri,
                        file = prev?.file ?: uriToFile(uri),
                        version = version,
                        text = updatedText,
                        languageId = prev?.languageId,
                    )
                openDocuments[uri] = doc
                scheduleDiagnostics(doc, emitMessage)
            }
            "textDocument/didSave" -> {
                val td = params.entries["textDocument"] as? ConfigNode.ObjectNode ?: return
                val uri = str(td, "uri") ?: return
                val existing = openDocuments[uri]
                val savedText =
                    str(params, "text")
                        ?: existing?.text
                        ?: readWorkspaceFile(uriToFile(uri))
                        ?: return
                val doc =
                    OpenDocument(
                        uri = uri,
                        file = existing?.file ?: uriToFile(uri),
                        version = existing?.version ?: 0,
                        text = savedText,
                        languageId = existing?.languageId,
                    )
                openDocuments[uri] = doc
                scheduleDiagnostics(doc, emitMessage)
            }
            "textDocument/didClose" -> {
                val td = params.entries["textDocument"] as? ConfigNode.ObjectNode ?: return
                val uri = str(td, "uri") ?: return
                synchronized(publishLock) {
                    openDocuments.remove(uri)
                    latestDiagnostics.remove(uri)
                    publishDiagnostics(emitMessage, uri, version = null, diagnostics = emptyList())
                }
            }
        }
    }

    private fun handleInitialize(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val rootUri = str(params, "rootUri")
        val rootPath = str(params, "rootPath")
        val wsFolderUri =
            (params.entries["workspaceFolders"] as? ConfigNode.ArrayNode)
                ?.elements
                ?.firstOrNull()
                ?.let { (it as? ConfigNode.ObjectNode)?.let { f -> str(f, "uri") } }

        val resolvedRoot =
            (wsFolderUri ?: rootUri)?.let(::uriToFile)
                ?: rootPath?.takeIf { it.isNotBlank() }?.let(::File)
        if (resolvedRoot != null) {
            workspaceDir = resolvedRoot.canonicalFile
        }
        initialized = true

        return obj(
            "capabilities" to
                obj(
                    "codeActionProvider" to
                        obj(
                            "codeActionKinds" to
                                ConfigNode.ArrayNode(listOf(ConfigNode.StringNode("quickfix")))
                        ),
                    "completionProvider" to
                        obj(
                            "resolveProvider" to ConfigNode.BoolNode(false),
                            "triggerCharacters" to
                                ConfigNode.ArrayNode(
                                    listOf(".", "@", "\"", "/").map(ConfigNode::StringNode)
                                ),
                        ),
                    "definitionProvider" to ConfigNode.BoolNode(true),
                    "hoverProvider" to ConfigNode.BoolNode(true),
                    "textDocumentSync" to
                        obj(
                            "change" to ConfigNode.IntNode(1L), // Full text sync
                            "openClose" to ConfigNode.BoolNode(true),
                            "save" to obj("includeText" to ConfigNode.BoolNode(true)),
                        ),
                ),
            "serverInfo" to
                obj(
                    "name" to ConfigNode.StringNode("crow-lsp"),
                    "version" to ConfigNode.StringNode(CrowVersion.CURRENT),
                ),
        )
    }

    // --- Real-Time K2 + Crow Diagnostics ----------------------------------------------------

    /**
     * Analyzes [doc] and publishes its diagnostics unless the document changed meanwhile. Every
     * change, save, or reopen stores a new [OpenDocument] and schedules its own analysis, so the
     * check is identity, not version: a save keeps the version, and a reopen may reuse it.
     */
    private fun scheduleDiagnostics(
        doc: OpenDocument,
        emitMessage: (ConfigNode.ObjectNode) -> Unit,
    ) {
        val task = Runnable {
            if (shutdownRequested || openDocuments[doc.uri] !== doc) return@Runnable
            val diags = analyzeDocumentDiagnostics(doc) { msg -> reportWarning(emitMessage, msg) }
            synchronized(publishLock) {
                if (shutdownRequested || openDocuments[doc.uri] !== doc) return@Runnable
                latestDiagnostics[doc.uri] = diags
                runCatching { publishDiagnostics(emitMessage, doc.uri, doc.version, diags, doc.text) }
            }
        }
        val exec = diagExecutor
        if (exec != null) {
            try {
                exec.submit(task)
            } catch (_: RejectedExecutionException) {
                // Server is shutting down; ignore late diagnostics tasks cleanly.
            }
        } else {
            task.run()
        }
    }

    private fun isManifestDocument(targetFile: File?): Boolean =
        targetFile != null &&
            (targetFile.name == ManifestLoader.JSONC_FILENAME ||
                targetFile.name == ManifestLoader.TOML_FILENAME)

    /**
     * Parses and validates an open `crow.jsonc` or `crow.toml` buffer in memory using
     * [JsoncParser]/[TomlParser] + [ManifestLoader.decode] + [ManifestValidator.validate],
     * publishing located diagnostics as the user types (`docs/proposal/FLAVORS.md` §1).
     */
    private fun analyzeManifestDiagnostics(
        doc: OpenDocument,
        targetFile: File,
    ): List<CompileDiagnostic> =
        try {
            analyzeManifestDiagnosticsInner(doc, targetFile)
        } catch (e: Exception) {
            listOf(
                CompileDiagnostic(
                    severity = "error",
                    file = targetFile.canonicalPath,
                    line = 1,
                    column = 1,
                    message = e.message ?: "Internal manifest analysis error",
                    code = "manifest_internal",
                )
            )
        }

    private fun analyzeManifestDiagnosticsInner(
        doc: OpenDocument,
        targetFile: File,
    ): List<CompileDiagnostic> {
        val format =
            if (targetFile.name == ManifestLoader.TOML_FILENAME) ManifestFormat.Toml
            else ManifestFormat.Jsonc
        val ast =
            try {
                when (format) {
                    ManifestFormat.Jsonc -> JsoncParser.parseObject(doc.text, targetFile.name)
                    ManifestFormat.Toml -> TomlParser.parse(doc.text, targetFile.name)
                }
            } catch (e: ManifestParseException) {
                return listOf(
                    CompileDiagnostic(
                        severity = "error",
                        file = targetFile.canonicalPath,
                        line = e.span?.line ?: 1,
                        column = e.span?.column ?: 1,
                        message = e.message ?: "Manifest syntax error",
                        code = "manifest_syntax",
                    )
                )
            }
        val manifest =
            try {
                ManifestLoader.decode(ast)
            } catch (e: ManifestValidationException) {
                return if (e.issues.isNotEmpty()) {
                    e.issues.map { issue ->
                        CompileDiagnostic(
                            severity = "error",
                            file = targetFile.canonicalPath,
                            line = issue.span?.line ?: 1,
                            column = issue.span?.column ?: 1,
                            message =
                                if (issue.pathString.isEmpty()) issue.message
                                else "${issue.pathString}: ${issue.message}",
                            code = issue.code,
                        )
                    }
                } else {
                    e.errors.map { msg ->
                        CompileDiagnostic(
                            severity = "error",
                            file = targetFile.canonicalPath,
                            line = 1,
                            column = 1,
                            message = msg,
                            code = "manifest_invalid",
                        )
                    }
                }
            }
        val issues =
            ManifestValidator.validate(
                manifest = manifest,
                rawAst = ast,
                projectDir = targetFile.parentFile,
            )
        return issues.map { issue ->
            CompileDiagnostic(
                severity =
                    if (issue.severity == ManifestIssueSeverity.WARNING) "warning" else "error",
                file = targetFile.canonicalPath,
                line = issue.span?.line ?: 1,
                column = issue.span?.column ?: 1,
                message =
                    if (issue.pathString.isEmpty()) issue.message
                    else "${issue.pathString}: ${issue.message}",
                code = issue.code,
            )
        }
    }

    private fun analyzeDocumentDiagnostics(
        doc: OpenDocument,
        onWarning: (String) -> Unit = { System.err.println(it) },
    ): List<CompileDiagnostic> {
        val targetFile = doc.file?.canonicalFile
        // A file outside the workspace has no project: no manifest, no dependency resolution, no
        // compile.
        if (targetFile != null && !isInWorkspace(targetFile)) return emptyList()
        if (targetFile != null && isManifestDocument(targetFile)) {
            return analyzeManifestDiagnostics(doc, targetFile)
        }
        if (targetFile != null && targetFile.extension != "kt") return emptyList()
        // An untitled buffer has no extension to go by: only one the editor calls Kotlin is.
        if (targetFile == null && doc.languageId?.equals("kotlin", ignoreCase = true) == false) {
            return emptyList()
        }
        val projectRoot = findProjectRoot(doc.file) ?: workspaceDir

        val tempRoot = Files.createTempDirectory("crow-lsp-overlay-").toFile()
        return try {
            val overlayDir = File(tempRoot, "src").apply { mkdirs() }
            val genDir = File(tempRoot, "gen").apply { mkdirs() }
            val outClassesDir = File(tempRoot, "classes").apply { mkdirs() }

            val manifest = runCatching {
                if (ManifestLoader.findManifestFile(projectRoot) != null) {
                    ManifestLoader.load(projectRoot).manifest
                } else {
                    null
                }
            }
                .onFailure { e ->
                    // Without the manifest there is no dependency classpath, so every library
                    // import would show as unresolved: log why to stderr and to the LSP client.
                    onWarning(
                        "crow lsp: couldn't load the manifest in $projectRoot: " +
                            (e.message ?: e.toString())
                    )
                }
                .getOrNull()

            // Collect project Kotlin sources, replacing any currently open document with its
            // in-memory overlay file (zero writes to the user's workspace).
            val overlayPathMap =
                LinkedHashMap<String, String>() // overlayCanonical -> originalCanonical
            val analyzingTest =
                targetFile != null && isTestSource(projectRoot, manifest, targetFile)
            val diskSources = discoverProjectSources(projectRoot, manifest, analyzingTest)
            val openByCanonical =
                openDocuments.values
                    .mapNotNull { od -> od.file?.canonicalPath?.let { it to od } }
                    .toMap()

            val compileSources = ArrayList<File>()
            val seenCanonicals = HashSet<String>()

            for (src in diskSources) {
                val canon = src.canonicalPath
                seenCanonicals.add(canon)
                val openOverlay = openByCanonical[canon]
                if (openOverlay != null) {
                    val mirrored = writeOverlayFile(overlayDir, projectRoot, src, openOverlay.text)
                    overlayPathMap[mirrored.canonicalPath] = canon
                    compileSources.add(mirrored)
                } else {
                    compileSources.add(src)
                }
            }

            // Include the active document even if it isn't saved on disk yet or lives outside src/.
            // The path the active document's diagnostics carry: its own, or its overlay's when the
            // buffer is untitled.
            var activePath = targetFile?.canonicalPath
            if (activePath == null || activePath !in seenCanonicals) {
                val fallbackFile = targetFile ?: File(projectRoot, "Untitled.kt")
                val mirrored = writeOverlayFile(overlayDir, projectRoot, fallbackFile, doc.text)
                if (activePath == null) activePath = mirrored.canonicalPath
                overlayPathMap[mirrored.canonicalPath] = activePath
                compileSources.add(mirrored)
            }

            // Lightweight codegen (RoutesGenerator + CrowAppGenerator) using overlay text.
            val generated = ArrayList<File>()
            val routeErrors = ArrayList<CompileDiagnostic>()
            if (manifest != null && (manifest.routes.enabled || manifest.crow.routes)) {
                val routesDir = resolveConfinedRoutesDir(projectRoot, manifest)
                if (routesDir != null) {
                    val routeSources =
                        walkKotlinFilesNoFollow(routesDir)
                            .sortedBy { it.canonicalPath }
                            .map { f ->
                                val text = openByCanonical[f.canonicalPath]?.text ?: f.readText()
                                RouteSource(
                                    f.relativeTo(routesDir).path.replace(File.separatorChar, '/'),
                                    text,
                                )
                            }
                            .toList()
                    if (routeSources.isNotEmpty()) {
                        val routesPkg =
                            manifest.routes.packageName ?: "${manifest.packageName}.routes"
                        val outFile =
                            File(genDir, "routes/${routesPkg.replace('.', '/')}/Routes.kt")
                        outFile.parentFile.mkdirs()
                        try {
                            outFile.writeText(generateRoutes(routeSources, routesPkg))
                            generated.add(outFile)
                        } catch (e: RoutesException) {
                            // A route file mid-edit (no @Page yet, a duplicate path): report it on
                            // that file and still analyze the rest, instead of clearing everything.
                            e.errors.mapNotNullTo(routeErrors) {
                                routeDiagnostic(routesDir, it, targetFile)
                            }
                        }
                    }
                }
            }
            if (manifest != null) {
                try {
                    val resolvedFlavor = manifest.resolveFlavor(includeReleaseSigning = false)
                    val cfgPkg =
                        resolvedFlavor.manifest.packageName.ifBlank { resolvedFlavor.applicationId }
                    val cfgOut =
                        File(genDir, "config/${cfgPkg.replace('.', '/')}/CrowConfig.kt")
                    cfgOut.parentFile.mkdirs()
                    cfgOut.writeText(CrowConfigGenerator.generate(resolvedFlavor, isDebug = true))
                    generated.add(cfgOut)
                } catch (e: ManifestValidationException) {
                    val mFile = ManifestLoader.findManifestFile(projectRoot)
                    if (mFile != null) {
                        val issues =
                            if (e.issues.isNotEmpty()) e.issues
                            else
                                e.errors.map {
                                    crow.codegen.manifest.ManifestValidationIssue(
                                        path = emptyList(),
                                        code = "manifest_invalid",
                                        message = it,
                                    )
                                }
                        for (issue in issues) {
                            routeErrors +=
                                CompileDiagnostic(
                                    severity = "error",
                                    file = targetFile?.canonicalPath ?: mFile.canonicalPath,
                                    line = 1,
                                    column = 1,
                                    message =
                                        if (issue.pathString.isEmpty()) issue.message
                                        else "${issue.pathString}: ${issue.message}",
                                    code = issue.code,
                                )
                        }
                    }
                } catch (_: Exception) {
                    // Best-effort CrowConfig generation; fall through to K2 analysis.
                }
                val appSources = compileSources.map { f ->
                    val origPath = overlayPathMap[f.canonicalPath] ?: f.canonicalPath
                    val rel = runCatching {
                        File(origPath).relativeTo(projectRoot).path
                    }
                        .getOrElse { f.name }
                    AppSource(rel.replace(File.separatorChar, '/'), f.readText())
                }
                val plan = runCatching { findCrowAppPlan(appSources) }.getOrNull()
                if (plan != null) {
                    val targetPkg = manifest.packageName.ifBlank { plan.defaultPackageName }
                    plan.process?.let { proc ->
                        val out =
                            File(genDir, "app/${targetPkg.replace('.', '/')}/${proc.className}.kt")
                        out.parentFile.mkdirs()
                        out.writeText(generateCrowApplicationKotlin(proc, targetPkg))
                        generated.add(out)
                    }
                    plan.app?.let { entry ->
                        val out =
                            File(
                                genDir,
                                "app/${targetPkg.replace('.', '/')}/${entry.activityName}.kt",
                            )
                        out.parentFile.mkdirs()
                        out.writeText(generateCrowActivityKotlin(entry, targetPkg, plan.process))
                        generated.add(out)
                    }
                }
            }

            val classpath =
                resolveAnalysisClasspath(projectRoot, manifest, analyzingTest, onWarning)
            val moduleName =
                manifest?.kotlinModuleName
                    ?: projectRoot.name.replace(Regex("[^A-Za-z0-9_]"), "_").ifBlank { "crow_lsp" }
            val outcome =
                compiler.compile(
                    moduleName = moduleName,
                    sources = compileSources + generated,
                    classpath = classpath,
                    outputDir = outClassesDir,
                    jvmTarget = manifest?.crow?.jvmTarget ?: 17,
                    crowCompilerPluginJar =
                        crowCompilerPluginJar ?: K2BuildCompiler.findCrowCompilerPluginJar(),
                    hotReload = false,
                )

            // Map mirrored overlay paths back to the real file path and filter to the active doc.
            (outcome.diagnostics + routeErrors).mapNotNull { diag ->
                val diagCanon =
                    diag.file?.let { runCatching { File(it).canonicalPath }.getOrNull() }
                val mappedPath =
                    if (diagCanon != null) overlayPathMap[diagCanon] ?: diagCanon else null
                if (mappedPath != null && mappedPath != activePath) {
                    null
                } else {
                    diag.copy(file = mappedPath ?: doc.file?.absolutePath)
                }
            }
        } catch (e: Exception) {
            System.err.println("crow-lsp diagnostics error: ${e.message ?: e::class.simpleName}")
            emptyList()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    private fun fingerprintFile(file: File): FileFingerprint {
        if (!file.isFile) return FileFingerprint(exists = false, sha256 = null)
        val sha256 = runCatching { CrowLock.sha256Hex(file) }.getOrNull()
        return FileFingerprint(exists = true, sha256 = sha256)
    }

    /**
     * The compile classpath for analyzing a file in [projectRoot]. A test file ([forTests]) also
     * gets `testDependencies` and the test libraries `crow test` adds, so `@Test` resolves.
     */
    private fun resolveAnalysisClasspath(
        projectRoot: File,
        manifest: crow.codegen.manifest.CrowManifest?,
        forTests: Boolean,
        onWarning: (String) -> Unit = { System.err.println(it) },
    ): List<File> {
        val cp = ArrayList<File>()
        if (manifest != null) {
            val canonicalRoot = runCatching {
                projectRoot.canonicalPath
            }
                .getOrElse { projectRoot.absolutePath }
            val cacheKey =
                ClasspathCacheKey(
                    projectRootPath = canonicalRoot,
                    jsonc = fingerprintFile(File(projectRoot, ManifestLoader.JSONC_FILENAME)),
                    toml = fingerprintFile(File(projectRoot, ManifestLoader.TOML_FILENAME)),
                    lock = fingerprintFile(File(projectRoot, CrowLock.FILENAME)),
                )
            val cacheSlot = if (forTests) "$canonicalRoot#test" else canonicalRoot
            val lockObj = classpathCacheLocks.computeIfAbsent(cacheSlot) { Any() }
            val cached =
                synchronized(lockObj) {
                    val existing = classpathCache[cacheSlot]
                    if (existing != null && existing.key == cacheKey) {
                        existing
                    } else {
                        val androidJar = runCatching {
                            AndroidSdkLocator.locate(projectDir = projectRoot)
                                .androidJar(
                                    manifest.android.compileSdk,
                                    manifest.android.compileSdkMinor,
                                )
                        }
                            .getOrNull()
                            ?.takeIf { it.isFile }
                        val lockFile = File(projectRoot, CrowLock.FILENAME)
                        val existingLock = CrowLock.readOrNull(lockFile)
                        val resolved = runCatching {
                            val resolving =
                                if (forTests) {
                                    manifest.copy(
                                        dependencies =
                                            manifest.dependencies + manifest.testDependencies
                                    )
                                } else {
                                    manifest
                                }
                            dependencyResolver(projectRoot, resolving, existingLock)
                        }
                        // Only a successful resolution is cached: a failure (offline, a repository
                        // hiccup) must be retried on the next edit, not pinned until the manifest
                        // changes.
                        resolved.exceptionOrNull()?.let { e ->
                            onWarning(
                                "crow lsp: couldn't resolve the dependencies of $canonicalRoot: " +
                                    (e.message ?: e.toString())
                            )
                        }
                        CachedClasspath(cacheKey, androidJar, resolved.getOrDefault(emptyList()))
                            .also {
                                if (resolved.isSuccess) classpathCache[cacheSlot] = it
                                else classpathCache.remove(cacheSlot)
                            }
                    }
                }
            cached.androidJar?.takeIf { it.isFile }?.let { cp.add(it) }

            val defaultFlavor = defaultFlavorOf(manifest)
            listOf(
                    File(androidBuildRoot(projectRoot, defaultFlavor, "debug"), "r-classes.jar"),
                    File(androidBuildRoot(projectRoot, defaultFlavor, "release"), "r-classes.jar"),
                )
                .firstOrNull { it.isFile }
                ?.let { cp.add(it) }

            val resolvedAndExtra = cached.resolvedJars + extraClasspath.filter { it.exists() }
            cp.addAll(cached.resolvedJars)
            if (forTests) {
                cp.addAll(crow.build.android.hostTestLibraries(existingClasspath = resolvedAndExtra))
            }
        }
        cp.addAll(extraClasspath.filter { it.exists() })
        return K2BuildCompiler.ensureKotlinStdlibOnClasspath(cp)
    }

    /**
     * A `RoutesGenerator` error as a diagnostic. `relative/path.kt:line: message` lands on that
     * file; a folder-wide one (`routes:1: no start page ...`) lands on [activeFile] when it is a
     * route file, and is left out otherwise.
     */
    private fun routeDiagnostic(
        routesDir: File,
        error: String,
        activeFile: File?,
    ): CompileDiagnostic? {
        val match = ROUTE_ERROR.matchEntire(error)
        val path = match?.groupValues?.get(1)
        val onFile = path != null && path.endsWith(".kt")
        val file =
            when {
                onFile -> File(routesDir, path).canonicalPath
                activeFile != null &&
                    activeFile.toPath().startsWith(routesDir.canonicalFile.toPath()) ->
                    activeFile.canonicalPath
                else -> return null
            }
        return CompileDiagnostic(
            severity = "error",
            file = file,
            line = if (onFile) match.groupValues[2].toIntOrNull() ?: 1 else 1,
            column = 1,
            message = match?.groupValues?.get(3) ?: error,
        )
    }

    /**
     * Reports a server-side warning both to stderr (for `--standalone` and `daemon.log`) and as an
     * LSP `window/logMessage` notification so editors proxying `crow lsp` through `crow-daemon`
     * still show the reason in their language-server output channel.
     */
    private fun reportWarning(
        emitMessage: (ConfigNode.ObjectNode) -> Unit,
        message: String,
    ) {
        System.err.println(message)
        if (!shutdownRequested) {
            try {
                emitMessage(
                    obj(
                        "jsonrpc" to ConfigNode.StringNode("2.0"),
                        "method" to ConfigNode.StringNode("window/logMessage"),
                        "params" to
                            obj(
                                "message" to ConfigNode.StringNode(message),
                                "type" to ConfigNode.IntNode(2L),
                            ),
                    )
                )
            } catch (_: Exception) {
                // Output stream already closed; stderr still captured the warning.
            }
        }
    }

    private fun publishDiagnostics(
        emitMessage: (ConfigNode.ObjectNode) -> Unit,
        uri: String,
        version: Int?,
        diagnostics: List<CompileDiagnostic>,
        docText: String? = null,
    ) {
        val docLines = (docText ?: openDocuments[uri]?.text)?.lines().orEmpty()
        val items = diagnostics.map { d ->
            val zeroLine = (d.line - 1).coerceAtLeast(0)
            val zeroCol = (d.column - 1).coerceAtLeast(0)
            val lineText = docLines.getOrNull(zeroLine).orEmpty()
            val endCol =
                if (lineText.isNotEmpty() && zeroCol < lineText.length) {
                    var end = zeroCol
                    while (
                        end < lineText.length &&
                            (lineText[end].isLetterOrDigit() ||
                                lineText[end] == '_' ||
                                lineText[end] == '.')
                    ) {
                        end++
                    }
                    if (end == zeroCol) (zeroCol + 1).coerceAtMost(lineText.length) else end
                } else {
                    zeroCol + 1
                }
            val severity =
                when (d.severity.uppercase()) {
                    "ERROR",
                    "EXCEPTION" -> 1L
                    "WARNING",
                    "STRONG_WARNING" -> 2L
                    else -> 3L
                }
            val map =
                linkedMapOf<String, ConfigNode>(
                    "message" to ConfigNode.StringNode(d.message),
                    "range" to lspRange(zeroLine, zeroCol, zeroLine, endCol),
                    "severity" to ConfigNode.IntNode(severity),
                    "source" to ConfigNode.StringNode("crow"),
                )
            d.code?.let { map["code"] = ConfigNode.StringNode(it) }
            ConfigNode.ObjectNode(map)
        }
        val params =
            linkedMapOf<String, ConfigNode>(
                "diagnostics" to ConfigNode.ArrayNode(items),
                "uri" to ConfigNode.StringNode(uri),
            )
        if (version != null) {
            params["version"] = ConfigNode.IntNode(version.toLong())
        }
        val notification =
            obj(
                "jsonrpc" to ConfigNode.StringNode("2.0"),
                "method" to ConfigNode.StringNode("textDocument/publishDiagnostics"),
                "params" to ConfigNode.ObjectNode(params),
            )
        emitMessage(notification)
    }

    // --- Quick-Fix Code Actions -------------------------------------------------------------

    private fun handleCodeAction(params: ConfigNode.ObjectNode): ConfigNode.ArrayNode {
        val td =
            params.entries["textDocument"] as? ConfigNode.ObjectNode
                ?: return ConfigNode.ArrayNode(emptyList())
        val uri = str(td, "uri") ?: return ConfigNode.ArrayNode(emptyList())
        val text = loadDocumentText(uri) ?: return ConfigNode.ArrayNode(emptyList())
        val lines = text.lines()

        val context = params.entries["context"] as? ConfigNode.ObjectNode
        val onlyKinds =
            (context?.entries?.get("only") as? ConfigNode.ArrayNode)
                ?.elements
                ?.mapNotNull { (it as? ConfigNode.StringNode)?.value }
                .orEmpty()
        if (
            onlyKinds.isNotEmpty() &&
                onlyKinds.none { k -> k.isEmpty() || k == "quickfix" || k.startsWith("quickfix.") }
        ) {
            return ConfigNode.ArrayNode(emptyList())
        }
        val contextDiags =
            (context?.entries?.get("diagnostics") as? ConfigNode.ArrayNode)?.elements.orEmpty()
        val reqRange = params.entries["range"] as? ConfigNode.ObjectNode
        val reqStartLine =
            ((reqRange?.entries?.get("start") as? ConfigNode.ObjectNode)?.let { int(it, "line") })
                ?: 0
        val reqEndLine =
            ((reqRange?.entries?.get("end") as? ConfigNode.ObjectNode)?.let { int(it, "line") })
                ?.coerceAtLeast(reqStartLine) ?: reqStartLine

        val actions = ArrayList<ConfigNode>()

        // Collect (code, zeroBasedLine, rawDiagnosticObj) from client context diagnostics or cached
        // compiler diags.
        data class DiagRef(val code: String, val line: Int, val rawObj: ConfigNode.ObjectNode?)

        val refs = ArrayList<DiagRef>()
        for (el in contextDiags) {
            val dObj = el as? ConfigNode.ObjectNode ?: continue
            val code =
                (dObj.entries["code"] as? ConfigNode.StringNode)?.value
                    ?: extractCrowCode(str(dObj, "message").orEmpty())
                    ?: continue
            val dLine =
                ((dObj.entries["range"] as? ConfigNode.ObjectNode)?.entries?.get("start")
                        as? ConfigNode.ObjectNode)
                    ?.let { int(it, "line") } ?: reqStartLine
            refs.add(DiagRef(code, dLine, dObj))
        }
        if (refs.isEmpty()) {
            for (d in latestDiagnostics[uri].orEmpty()) {
                val code = d.code ?: continue
                val zeroLine = (d.line - 1).coerceAtLeast(0)
                if (zeroLine in reqStartLine..reqEndLine) {
                    refs.add(DiagRef(code, zeroLine, null))
                }
            }
        }

        for (ref in refs) {
            val lineText = lines.getOrNull(ref.line) ?: continue
            when (ref.code) {
                "CR1001" -> {
                    val m = VAL_ASSIGN_REGEX.matchEntire(lineText)
                    if (m != null) {
                        val indent = m.groupValues[1]
                        val name = m.groupValues[2]
                        val typePart = m.groupValues[3].trimEnd()
                        val (expr, commentSuffix) = splitTrailingLineComment(m.groupValues[4])
                        val fullLineRange = lspRange(ref.line, 0, ref.line, lineText.length)

                        // Preferred quick-fix: `val x[: Type] by { expr }`
                        val reactiveEdit = "${indent}val $name$typePart by { $expr }$commentSuffix"
                        actions.add(
                            buildCodeAction(
                                title =
                                    "Convert '$name' to reactive derived property (`val $name by { ... }`)",
                                uri = uri,
                                range = fullLineRange,
                                newText = reactiveEdit,
                                isPreferred = true,
                                diagnostic = ref.rawObj,
                            )
                        )

                        // Alternative quick-fix: `val x[: Type] = untrack { expr }`
                        val untrackEdit =
                            "${indent}val $name$typePart = untrack { $expr }$commentSuffix"
                        actions.add(
                            buildCodeAction(
                                title =
                                    "Wrap '$name' initializer in `untrack { ... }` (mount-time snapshot)",
                                uri = uri,
                                range = fullLineRange,
                                newText = untrackEdit,
                                isPreferred = false,
                                diagnostic = ref.rawObj,
                            )
                        )
                    }
                }
                "CR1002" -> {
                    val trimmed = lineText.trim()
                    if (trimmed.isNotEmpty()) {
                        val indent = lineText.takeWhile { it == ' ' || it == '\t' }
                        val (stmt, commentSuffix) = splitTrailingLineComment(trimmed)
                        val fullLineRange = lspRange(ref.line, 0, ref.line, lineText.length)
                        val wrapped = "${indent}effect({ Unit }) { _, _ -> $stmt }$commentSuffix"
                        actions.add(
                            buildCodeAction(
                                title = "Move signal write into `effect` (fix CR1002)",
                                uri = uri,
                                range = fullLineRange,
                                newText = wrapped,
                                isPreferred = true,
                                diagnostic = ref.rawObj,
                            )
                        )
                    }
                }
            }
        }

        return ConfigNode.ArrayNode(actions)
    }

    private fun buildCodeAction(
        title: String,
        uri: String,
        range: ConfigNode.ObjectNode,
        newText: String,
        isPreferred: Boolean,
        diagnostic: ConfigNode.ObjectNode?,
    ): ConfigNode.ObjectNode {
        val textEdit =
            obj(
                "newText" to ConfigNode.StringNode(newText),
                "range" to range,
            )
        val map =
            linkedMapOf<String, ConfigNode>(
                "edit" to obj("changes" to obj(uri to ConfigNode.ArrayNode(listOf(textEdit)))),
                "isPreferred" to ConfigNode.BoolNode(isPreferred),
                "kind" to ConfigNode.StringNode("quickfix"),
                "title" to ConfigNode.StringNode(title),
            )
        if (diagnostic != null) {
            map["diagnostics"] = ConfigNode.ArrayNode(listOf(diagnostic))
        }
        return ConfigNode.ObjectNode(map)
    }

    // --- Hover ------------------------------------------------------------------------------

    private fun handleHover(params: ConfigNode.ObjectNode): ConfigNode {
        val (uri, line, col) = extractTextDocPosition(params) ?: return ConfigNode.NullNode()
        val text = loadDocumentText(uri) ?: return ConfigNode.NullNode()
        val lineText = text.lines().getOrNull(line) ?: return ConfigNode.NullNode()

        val token = extractTokenAt(lineText, col) ?: return ConfigNode.NullNode()
        val docMarkdown =
            CROW_HOVER_DOCS[token]
                ?: CROW_HOVER_DOCS[token.removePrefix("@")]
                ?: lookupWorkspaceSymbolHover(uri, token)
                ?: return ConfigNode.NullNode()

        return obj(
            "contents" to
                obj(
                    "kind" to ConfigNode.StringNode("markdown"),
                    "value" to ConfigNode.StringNode(docMarkdown),
                )
        )
    }

    // --- Completion -------------------------------------------------------------------------

    private fun handleCompletion(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val (uri, line, col) =
            extractTextDocPosition(params)
                ?: return obj(
                    "isIncomplete" to ConfigNode.BoolNode(false),
                    "items" to ConfigNode.ArrayNode(emptyList()),
                )
        val text = loadDocumentText(uri).orEmpty()
        val lineText = text.lines().getOrNull(line).orEmpty()
        val prefix = lineText.substring(0, col.coerceIn(0, lineText.length))

        val items = ArrayList<ConfigNode>()

        when {
            ROUTE_STRING_COMPLETION_REGEX.containsMatchIn(prefix) -> {
                val routes =
                    discoverRouteDefinitions(findProjectRoot(uriToFile(uri)) ?: workspaceDir)
                for ((routePath, loc) in routes) {
                    items.add(
                        completionItem(
                            label = routePath,
                            kind = 17L, // File
                            detail = "Crow @Page route (${loc.file.name})",
                            documentation = "Navigates to `${loc.file.name}`",
                        )
                    )
                }
            }
            prefix.endsWith("Modifier.") || MODIFIER_CHAIN_REGEX.containsMatchIn(prefix) -> {
                for ((name, detail) in MODIFIER_COMPLETIONS) {
                    items.add(completionItem(label = name, kind = 2L, detail = detail))
                }
            }
            prefix.trimEnd().endsWith("@") || ANNOTATION_PREFIX_REGEX.containsMatchIn(prefix) -> {
                for ((name, detail) in ANNOTATION_COMPLETIONS) {
                    items.add(completionItem(label = name, kind = 7L, detail = detail))
                }
            }
            else -> {
                for ((name, detail) in CORE_DSL_COMPLETIONS) {
                    items.add(completionItem(label = name, kind = 3L, detail = detail))
                }
                val root = findProjectRoot(uriToFile(uri)) ?: workspaceDir
                for ((symName, def) in discoverWorkspaceSymbols(root)) {
                    items.add(
                        completionItem(
                            label = symName,
                            kind = 3L,
                            detail = "${def.kind} (${def.file.name})",
                            documentation = "```kotlin\n${def.signature}\n```",
                        )
                    )
                }
            }
        }

        return obj(
            "isIncomplete" to ConfigNode.BoolNode(false),
            "items" to ConfigNode.ArrayNode(items),
        )
    }

    private fun completionItem(
        label: String,
        kind: Long,
        detail: String,
        documentation: String? = null,
    ): ConfigNode.ObjectNode {
        val map =
            linkedMapOf<String, ConfigNode>(
                "detail" to ConfigNode.StringNode(detail),
                "kind" to ConfigNode.IntNode(kind),
                "label" to ConfigNode.StringNode(label),
            )
        if (documentation != null) {
            map["documentation"] =
                obj(
                    "kind" to ConfigNode.StringNode("markdown"),
                    "value" to ConfigNode.StringNode(documentation),
                )
        }
        return ConfigNode.ObjectNode(map)
    }

    // --- Go to Definition -------------------------------------------------------------------

    private fun handleDefinition(params: ConfigNode.ObjectNode): ConfigNode {
        val (uri, line, col) = extractTextDocPosition(params) ?: return ConfigNode.NullNode()
        val text = loadDocumentText(uri) ?: return ConfigNode.NullNode()
        val lineText = text.lines().getOrNull(line) ?: return ConfigNode.NullNode()
        val projectRoot = findProjectRoot(uriToFile(uri)) ?: workspaceDir

        // 1. Check if cursor is inside a quoted route path (e.g. `Link("/settings")` or
        // `push("/users/42")`).
        val quoted = extractQuotedStringAt(lineText, col)
        if (quoted != null && quoted.startsWith("/")) {
            val routes = discoverRouteDefinitions(projectRoot)
            val matched = matchRoutePath(quoted, routes)
            if (matched != null) {
                return lspLocation(matched.file, matched.line, matched.col, matched.nameLength)
            }
        }

        // 2. Resolve workspace `@Ui` functions, `@Provides`/`@ContributesBinding` symbols, or
        // classes.
        val token = extractTokenAt(lineText, col)?.removePrefix("@") ?: return ConfigNode.NullNode()
        val symbols = discoverWorkspaceSymbols(projectRoot)
        val def = symbols[token] ?: return ConfigNode.NullNode()
        return lspLocation(def.file, def.line, def.col, token.length)
    }

    // --- Workspace Indexing Helpers ---------------------------------------------------------

    private data class SymbolDef(
        val name: String,
        val kind: String,
        val signature: String,
        val file: File,
        val line: Int,
        val col: Int,
    )

    private data class RouteDef(
        val routePath: String,
        val file: File,
        val line: Int,
        val col: Int,
        val nameLength: Int,
    )

    private fun lookupWorkspaceSymbolHover(uri: String, token: String): String? {
        val root = findProjectRoot(uriToFile(uri)) ?: workspaceDir
        val def = discoverWorkspaceSymbols(root)[token] ?: return null
        return "**${def.kind}** `${def.name}` (`${def.file.name}:${def.line + 1}`)\n\n```kotlin\n${def.signature}\n```"
    }

    private fun discoverWorkspaceSymbols(projectRoot: File): Map<String, SymbolDef> {
        val result = LinkedHashMap<String, SymbolDef>()
        val manifest = runCatching {
            if (ManifestLoader.findManifestFile(projectRoot) != null)
                ManifestLoader.load(projectRoot).manifest
            else null
        }
            .getOrNull()
        val sources = discoverProjectSources(projectRoot, manifest)
        val openByCanon =
            openDocuments.values
                .mapNotNull { od -> od.file?.canonicalPath?.let { it to od.text } }
                .toMap()

        for (src in sources) {
            val text =
                openByCanon[src.canonicalPath]
                    ?: runCatching { src.readText() }.getOrNull()
                    ?: continue
            val lines = text.lines()
            var prevAnn: String? = null
            for (idx in lines.indices) {
                val l = lines[idx]
                val trimmed = l.trim()
                if (
                    trimmed.startsWith("@Ui") ||
                        trimmed.startsWith("@Page") ||
                        trimmed.startsWith("@Provides") ||
                        trimmed.startsWith("@ContributesBinding") ||
                        trimmed.startsWith("@AppGraph") ||
                        trimmed.startsWith("@Inject")
                ) {
                    prevAnn = trimmed
                }
                val funMatch = FUN_DECL_REGEX.find(l)
                if (funMatch != null) {
                    val nameGroup = funMatch.groups[1]
                    val name = funMatch.groupValues[1]
                    val col = nameGroup?.range?.first ?: 0
                    val kind =
                        when {
                            l.contains("@Ui") || prevAnn?.startsWith("@Ui") == true ->
                                "@Ui component"
                            l.contains("@Page") || prevAnn?.startsWith("@Page") == true ->
                                "@Page route"
                            l.contains("@Provides") || prevAnn?.startsWith("@Provides") == true ->
                                "@Provides binding"
                            else -> "fun"
                        }
                    result.putIfAbsent(name, SymbolDef(name, kind, trimmed, src, idx, col))
                    prevAnn = null
                    continue
                }
                val clsMatch = CLASS_DECL_REGEX.find(l)
                if (clsMatch != null) {
                    val nameGroup = clsMatch.groups[2]
                    val name = clsMatch.groupValues[2]
                    val col = nameGroup?.range?.first ?: 0
                    val kind =
                        when {
                            l.contains("@ContributesBinding") ||
                                prevAnn?.startsWith("@ContributesBinding") == true ->
                                "@ContributesBinding"
                            l.contains("@AppGraph") || prevAnn?.startsWith("@AppGraph") == true ->
                                "@AppGraph"
                            l.contains("@Inject") || prevAnn?.startsWith("@Inject") == true ->
                                "@Inject class"
                            else -> clsMatch.groupValues[1]
                        }
                    result.putIfAbsent(name, SymbolDef(name, kind, trimmed, src, idx, col))
                    prevAnn = null
                    continue
                }
                if (
                    trimmed.isNotEmpty() &&
                        !trimmed.startsWith("@") &&
                        !trimmed.startsWith("//") &&
                        !trimmed.startsWith("*")
                ) {
                    prevAnn = null
                }
            }
        }
        return result
    }

    private fun discoverRouteDefinitions(projectRoot: File): Map<String, RouteDef> {
        val result = LinkedHashMap<String, RouteDef>()
        val manifest = runCatching {
            if (ManifestLoader.findManifestFile(projectRoot) != null)
                ManifestLoader.load(projectRoot).manifest
            else null
        }
            .getOrNull()
        val routesDir = resolveConfinedRoutesDir(projectRoot, manifest) ?: return result

        val openByCanon =
            openDocuments.values
                .mapNotNull { od -> od.file?.canonicalPath?.let { it to od.text } }
                .toMap()

        walkKotlinFilesNoFollow(routesDir)
            .sortedBy { it.canonicalPath }
            .forEach { file ->
                val rel =
                    file
                        .relativeTo(routesDir)
                        .path
                        .replace(File.separatorChar, '/')
                        .removeSuffix(".kt")
                val baseName = rel.substringAfterLast('/')
                if (
                    baseName.startsWith("_layout") ||
                        baseName.startsWith("_error") ||
                        baseName.startsWith("_not_found")
                ) {
                    return@forEach
                }
                val segments =
                    rel.split('/').filter { it.isNotEmpty() && !it.startsWith("_group_") }
                val routePath = buildString {
                    append('/')
                    val mapped = segments.mapNotNull { seg ->
                        when {
                            seg == "index" -> null
                            seg.startsWith("__") -> "*${seg.removePrefix("__")}"
                            seg.startsWith("_") -> ":${seg.removePrefix("_")}"
                            else -> seg.replace('_', '-')
                        }
                    }
                    append(mapped.joinToString("/"))
                }
                val text =
                    openByCanon[file.canonicalPath]
                        ?: runCatching { file.readText() }.getOrNull().orEmpty()
                val lines = text.lines()
                var pageLine = 0
                var pageCol = 0
                var nameLen = file.nameWithoutExtension.length
                for (i in lines.indices) {
                    val m = FUN_DECL_REGEX.find(lines[i])
                    if (m != null) {
                        pageLine = i
                        pageCol = m.groups[1]?.range?.first ?: 0
                        nameLen = m.groupValues[1].length
                        break
                    }
                }
                result[routePath] = RouteDef(routePath, file, pageLine, pageCol, nameLen)
            }
        return result
    }

    private fun matchRoutePath(requested: String, routes: Map<String, RouteDef>): RouteDef? {
        val clean = requested.substringBefore('?').substringBefore('#').trimEnd('/').ifEmpty { "/" }
        routes[clean]?.let {
            return it
        }
        val reqSegs = clean.split('/').filter { it.isNotEmpty() }
        // 1. Exact-length parameterized routes (`:id`) win over catch-all (`*rest`), with more
        // static segments ranked first.
        var bestParam: RouteDef? = null
        var bestParamStatic = -1
        for ((pattern, def) in routes) {
            val patSegs = pattern.split('/').filter { it.isNotEmpty() }
            if (patSegs.lastOrNull()?.startsWith("*") == true) continue
            if (patSegs.size == reqSegs.size) {
                val ok = patSegs.zip(reqSegs).all { (p, r) -> p.startsWith(":") || p == r }
                if (ok) {
                    val staticCount = patSegs.count { !it.startsWith(":") }
                    if (staticCount > bestParamStatic) {
                        bestParamStatic = staticCount
                        bestParam = def
                    }
                }
            }
        }
        if (bestParam != null) return bestParam

        // 2. Catch-all routes (`*rest`) last, preferring longest prefix then most static segments.
        var bestCatchAll: RouteDef? = null
        var bestPrefixLen = -1
        var bestCatchAllStatic = -1
        for ((pattern, def) in routes) {
            val patSegs = pattern.split('/').filter { it.isNotEmpty() }
            if (patSegs.lastOrNull()?.startsWith("*") == true && reqSegs.size >= patSegs.size - 1) {
                val prefix = patSegs.dropLast(1)
                val prefixMatch =
                    prefix.zip(reqSegs).all { (p, r) -> p.startsWith(":") || p == r }
                if (prefixMatch) {
                    val staticCount = prefix.count { !it.startsWith(":") }
                    if (
                        prefix.size > bestPrefixLen ||
                            (prefix.size == bestPrefixLen && staticCount > bestCatchAllStatic)
                    ) {
                        bestPrefixLen = prefix.size
                        bestCatchAllStatic = staticCount
                        bestCatchAll = def
                    }
                }
            }
        }
        return bestCatchAll
    }

    private fun resolveConfinedRoutesDir(
        projectRoot: File,
        manifest: crow.codegen.manifest.CrowManifest?,
    ): File? {
        val canonRoot = projectRoot.canonicalFile.toPath()
        // The build's own places, so editor and build agree; never outside the project.
        return crow.build.android.routesDirCandidates(projectRoot, manifest).firstOrNull { dir ->
            dir.isDirectory &&
                runCatching {
                        dir.canonicalFile.toPath().startsWith(canonRoot)
                    }
                    .getOrDefault(false)
        }
    }

    private fun walkKotlinFilesNoFollow(root: File): List<File> {
        val out = ArrayList<File>()
        runCatching {
            Files.walkFileTree(
                root.toPath(),
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(
                        path: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (attrs.isRegularFile) {
                            val f = path.toFile()
                            if (f.extension == "kt") out.add(f)
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(
                        path: Path,
                        exc: java.io.IOException,
                    ): FileVisitResult = FileVisitResult.CONTINUE
                },
            )
        }
        return out
    }

    /**
     * The project's Kotlin sources as the build sees them ([SourceLayout]), plus its test sources
     * when [includeTests]. Roots outside the project are skipped and symlinks aren't followed, so a
     * cloned repository can't point the editor at files elsewhere on disk.
     */
    private fun discoverProjectSources(
        projectRoot: File,
        manifest: crow.codegen.manifest.CrowManifest?,
        includeTests: Boolean = false,
    ): List<File> {
        val canonRoot = projectRoot.canonicalFile.toPath()
        val sources =
            if (manifest != null) {
                val layout = SourceLayout(projectRoot, manifest)
                fun walk(roots: List<File>) =
                    roots
                        .filter { root ->
                            root.isDirectory &&
                                runCatching { root.canonicalFile.toPath().startsWith(canonRoot) }
                                    .getOrDefault(false)
                        }
                        .flatMap(::walkKotlinFilesNoFollow)
                val main =
                    walk(layout.mainRoots).filter { f ->
                        val canon = f.canonicalPath
                        layout.excludedDirs.none { canon.startsWith(it + File.separator) }
                    }
                if (includeTests) main + walk(layout.testRoots) else main
            } else {
                listOf(File(projectRoot, "src/main/kotlin"), File(projectRoot, "src"))
                    .filter { it.isDirectory }
                    .flatMap(::walkKotlinFilesNoFollow)
                    .filter { !isTestSource(projectRoot, null, it) }
            }
        return sources.distinctBy { it.canonicalPath }.sortedBy { it.canonicalPath }
    }

    /**
     * Whether [file] is a test source: under the layout's test roots, or `src/test` without one.
     */
    private fun isTestSource(
        projectRoot: File,
        manifest: crow.codegen.manifest.CrowManifest?,
        file: File,
    ): Boolean {
        val path = runCatching {
            file.canonicalFile.toPath()
        }
            .getOrElse {
                return false
            }
        if (manifest != null) {
            return SourceLayout(projectRoot, manifest).testRoots.any { root ->
                runCatching { path.startsWith(root.canonicalFile.toPath()) }.getOrDefault(false)
            }
        }
        val rel = runCatching {
            path.toFile().relativeTo(projectRoot.canonicalFile).path
        }
            .getOrElse {
                return false
            }
            .replace(File.separatorChar, '/')
        return rel.startsWith("src/test/") ||
            rel.startsWith("src/androidTest/") ||
            rel.startsWith("test/") ||
            rel.startsWith(".crow/")
    }

    private fun writeOverlayFile(
        overlayDir: File,
        projectRoot: File,
        original: File,
        text: String,
    ): File {
        // Segment-level `..` sanitization (`DS-42`): prevents path traversal without mangling
        // filenames like `foo..bar.kt`.
        val rel =
            runCatching { original.canonicalFile.relativeTo(projectRoot.canonicalFile).path }
                .getOrElse { original.name }
                .split('/', '\\')
                .joinToString(File.separator) { seg -> if (seg == "..") "_up_" else seg }
        val dest = File(overlayDir, rel)
        dest.parentFile?.mkdirs()
        dest.writeText(text)
        return dest
    }

    /**
     * The nearest directory with a crow.jsonc between [file] and the workspace root, never above
     * the root: a manifest outside the workspace the editor opened is not trusted (it could name
     * repositories to fetch from or code to compile), so a file outside the workspace has no
     * project.
     */
    private fun findProjectRoot(file: File?): File? {
        val start = file?.canonicalFile?.parentFile
        if (start != null && !isInWorkspace(start)) return null
        var cur: File? = start
        while (cur != null) {
            if (ManifestLoader.findManifestFile(cur) != null) return cur
            if (cur == workspaceDir) return workspaceDir
            cur = cur.parentFile
        }
        return workspaceDir
    }

    private fun loadDocumentText(uri: String): String? =
        openDocuments[uri]?.text ?: readWorkspaceFile(uriToFile(uri))

    private fun isInWorkspace(file: File): Boolean =
        file.canonicalFile.toPath().startsWith(workspaceDir.toPath())

    /**
     * [file]'s text if it is a regular file inside the workspace and at most [MAX_DOCUMENT_BYTES]:
     * a request naming a huge file (or one outside the workspace) gets no content instead of an
     * OOM.
     */
    private fun readWorkspaceFile(file: File?): String? {
        val f = file?.canonicalFile ?: return null
        if (!isInWorkspace(f) || !f.isFile || f.length() > MAX_DOCUMENT_BYTES) return null
        return runCatching { f.readText() }.getOrNull()
    }

    private fun extractTextDocPosition(params: ConfigNode.ObjectNode): Triple<String, Int, Int>? {
        val td = params.entries["textDocument"] as? ConfigNode.ObjectNode ?: return null
        val uri = str(td, "uri") ?: return null
        val pos = params.entries["position"] as? ConfigNode.ObjectNode ?: return null
        val line = int(pos, "line") ?: return null
        val col = int(pos, "character") ?: return null
        return Triple(uri, line, col)
    }

    private fun splitTrailingLineComment(raw: String): Pair<String, String> {
        var inString = false
        var inRawString = false
        var inChar = false
        var escaped = false
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                inRawString -> {
                    if (c == '"' && i + 2 < raw.length && raw[i + 1] == '"' && raw[i + 2] == '"') {
                        while (i + 3 < raw.length && raw[i + 3] == '"') i++
                        inRawString = false
                        i += 3
                        continue
                    }
                }
                inString -> {
                    if (escaped) {
                        escaped = false
                    } else if (c == '\\') {
                        escaped = true
                    } else if (c == '"') {
                        inString = false
                    }
                }
                inChar -> {
                    if (escaped) {
                        escaped = false
                    } else if (c == '\\') {
                        escaped = true
                    } else if (c == '\'') {
                        inChar = false
                    }
                }
                else -> {
                    if (c == '"' && i + 2 < raw.length && raw[i + 1] == '"' && raw[i + 2] == '"') {
                        inRawString = true
                        i += 3
                        continue
                    } else if (c == '"') {
                        inString = true
                    } else if (c == '\'') {
                        inChar = true
                    } else if (c == '/' && i + 1 < raw.length && raw[i + 1] == '/') {
                        val code = raw.substring(0, i).trim()
                        val comment = " " + raw.substring(i).trim()
                        return code to comment
                    }
                }
            }
            i++
        }
        return raw.trim() to ""
    }

    private fun extractTokenAt(line: String, col: Int): String? {
        if (line.isEmpty()) return null
        val idx = col.coerceIn(0, line.length - 1)
        val isIdent: (Char) -> Boolean = { it.isLetterOrDigit() || it == '_' || it == '@' }
        var start = idx
        if (!isIdent(line[start]) && start > 0 && isIdent(line[start - 1])) {
            start--
        }
        if (!isIdent(line[start])) return null
        var end = start
        while (start > 0 && isIdent(line[start - 1])) start--
        if (end < line.length && line[end] == '@') end++
        while (end < line.length && (line[end].isLetterOrDigit() || line[end] == '_')) end++
        return line.substring(start, end).takeIf { it.isNotEmpty() }
    }

    private fun extractQuotedStringAt(line: String, col: Int): String? {
        if (line.isEmpty() || col < 0 || col > line.length) return null
        var inString = false
        var escaped = false
        var openIdx = -1
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    // Cursor inside `"..."` (between opening quote and closing quote inclusive).
                    if (col in (openIdx + 1)..i) {
                        return line.substring(openIdx + 1, i)
                    }
                    inString = false
                    openIdx = -1
                }
            } else if (c == '"') {
                inString = true
                openIdx = i
            }
            i++
        }
        return null
    }

    /**
     * Safely applies an incremental `didChange` edit from a client that ignores full-sync
     * capability (`DS-43`). Rejects negative or inverted ranges without throwing, and clamps
     * out-of-bounds lines/characters to valid buffer offsets.
     */
    private fun applyIncrementalChangeSafely(
        current: String,
        rangeObj: ConfigNode.ObjectNode,
        replacement: String,
    ): String {
        val startObj = rangeObj.entries["start"] as? ConfigNode.ObjectNode ?: return current
        val endObj = rangeObj.entries["end"] as? ConfigNode.ObjectNode ?: return current
        val startLine = int(startObj, "line") ?: return current
        val startChar = int(startObj, "character") ?: return current
        val endLine = int(endObj, "line") ?: return current
        val endChar = int(endObj, "character") ?: return current
        if (startLine < 0 || startChar < 0 || endLine < 0 || endChar < 0) return current
        if (endLine < startLine || (endLine == startLine && endChar < startChar)) return current

        val startOffset = lspPositionToOffset(current, startLine, startChar)
        val endOffset = lspPositionToOffset(current, endLine, endChar)
        if (endOffset < startOffset) return current
        return buildString(current.length - (endOffset - startOffset) + replacement.length) {
            append(current, 0, startOffset)
            append(replacement)
            append(current, endOffset, current.length)
        }
    }

    private fun lspPositionToOffset(text: String, targetLine: Int, targetChar: Int): Int {
        var line = 0
        var idx = 0
        while (idx < text.length && line < targetLine) {
            if (text[idx] == '\n') line++
            idx++
        }
        if (line < targetLine) return text.length
        var lineEnd = idx
        while (lineEnd < text.length && text[lineEnd] != '\n' && text[lineEnd] != '\r') {
            lineEnd++
        }
        return idx + targetChar.coerceAtMost(lineEnd - idx)
    }

    private fun isValidRpcId(node: ConfigNode?): Boolean =
        node is ConfigNode.StringNode || node is ConfigNode.IntNode || node is ConfigNode.NullNode

    private fun extractCrowCode(msg: String): String? = CROW_CODE_REGEX.find(msg)?.value

    /**
     * The local file behind a `file:` URI (`file:///p`, `file:/p`, `file://localhost/p`), or `null`
     * for any other scheme (`untitled:`, `vscode-notebook-cell:`): those have no file on disk.
     */
    private fun uriToFile(uri: String): File? = runCatching {
        val parsed = URI(uri)
        if (!parsed.scheme.equals("file", ignoreCase = true)) return@runCatching null
        val local =
            if (parsed.authority.equals("localhost", ignoreCase = true)) {
                URI("file", null, parsed.path, null)
            } else {
                parsed
            }
        File(local)
    }
        .getOrNull()

    private fun lspLocation(file: File, line: Int, col: Int, length: Int): ConfigNode.ObjectNode =
        obj(
            "range" to lspRange(line, col, line, col + length.coerceAtLeast(1)),
            // `file:///p`, as editors send it; `File.toURI()` gives `file:/p`, which some clients
            // open as a second buffer for the same file.
            "uri" to ConfigNode.StringNode(file.canonicalFile.toPath().toUri().toString()),
        )

    private fun lspRange(
        startLine: Int,
        startChar: Int,
        endLine: Int,
        endChar: Int,
    ): ConfigNode.ObjectNode =
        obj(
            "end" to
                obj(
                    "character" to ConfigNode.IntNode(endChar.toLong()),
                    "line" to ConfigNode.IntNode(endLine.toLong()),
                ),
            "start" to
                obj(
                    "character" to ConfigNode.IntNode(startChar.toLong()),
                    "line" to ConfigNode.IntNode(startLine.toLong()),
                ),
        )

    // --- Content-Length Framing -------------------------------------------------------------

    private fun writeFramedBytes(output: OutputStream, bytes: ByteArray) {
        val header = "Content-Length: ${bytes.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        output.write(header)
        output.write(bytes)
        output.flush()
    }

    private fun readFramedMessage(input: InputStream): String? {
        var contentLength = -1
        var headerLines = 0
        var sawHeader = false
        while (true) {
            val line = readHeaderLine(input) ?: return null
            require(++headerLines <= MAX_HEADER_LINES) {
                "More than $MAX_HEADER_LINES header lines without a message"
            }
            if (line.isEmpty()) {
                if (contentLength >= 0) break
                // Headers ended without a length: reading on would take the body for headers.
                require(!sawHeader) { "Missing Content-Length header" }
                continue
            }
            sawHeader = true
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                if (key == "content-length") {
                    val parsedLen =
                        value.toIntOrNull()?.takeIf { it in 0..MAX_MESSAGE_BYTES }
                            ?: throw IllegalArgumentException(
                                "Invalid Content-Length header: '$value'"
                            )
                    if (contentLength >= 0 && parsedLen != contentLength) {
                        throw IllegalArgumentException(
                            "Conflicting Content-Length headers: $contentLength vs $parsedLen"
                        )
                    }
                    contentLength = parsedLen
                }
            }
        }
        require(contentLength in 0..MAX_MESSAGE_BYTES) {
            "LSP Content-Length out of bounds: $contentLength (max $MAX_MESSAGE_BYTES)"
        }
        val body = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val n = input.read(body, offset, contentLength - offset)
            if (n < 0) return null
            offset += n
        }
        return String(body, StandardCharsets.UTF_8)
    }

    private fun readHeaderLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (buf.size() == 0) null
                else buf.toString(StandardCharsets.US_ASCII.name()).trimEnd('\r')
            }
            if (b == '\n'.code) {
                return buf.toString(StandardCharsets.US_ASCII.name()).trimEnd('\r')
            }
            if (buf.size() >= MAX_HEADER_LINE_BYTES) {
                throw IllegalArgumentException(
                    "LSP header line exceeds $MAX_HEADER_LINE_BYTES bytes"
                )
            }
            buf.write(b)
        }
    }

    private fun rpcError(id: ConfigNode, code: Int, message: String): ConfigNode.ObjectNode =
        obj(
            "error" to
                obj(
                    "code" to ConfigNode.IntNode(code.toLong()),
                    "message" to ConfigNode.StringNode(message),
                ),
            "id" to id,
            "jsonrpc" to ConfigNode.StringNode("2.0"),
        )

    private fun obj(vararg pairs: Pair<String, ConfigNode>): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(linkedMapOf(*pairs))

    private fun str(node: ConfigNode.ObjectNode, key: String): String? =
        (node.entries[key] as? ConfigNode.StringNode)?.value

    private fun int(node: ConfigNode.ObjectNode, key: String): Int? {
        val raw = (node.entries[key] as? ConfigNode.IntNode)?.value ?: return null
        return raw.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
    }

    private companion object {
        private const val MAX_MESSAGE_BYTES: Int = 16 * 1024 * 1024

        private val ROUTE_ERROR = Regex("""(.+?):(\d+): (.*)""", RegexOption.DOT_MATCHES_ALL)

        /** Header lines one frame may have; LSP defines two (Content-Length, Content-Type). */
        private const val MAX_HEADER_LINES: Int = 64

        /**
         * The largest file the server reads from disk for a document (hover, definition, didSave).
         */
        private const val MAX_DOCUMENT_BYTES: Long = 16L * 1024 * 1024
        private const val MAX_HEADER_LINE_BYTES: Int = 8192

        private val CROW_CODE_REGEX: Regex = Regex("""CR\d{4}""")
        private val VAL_ASSIGN_REGEX: Regex =
            Regex("""^(\s*)val\s+([A-Za-z_][A-Za-z0-9_]*)(\s*:\s*[^=]+)?\s*=\s*(.+)$""")
        private val FUN_DECL_REGEX: Regex =
            Regex("""\bfun\s+(?:<[^>]+>\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""")
        private val CLASS_DECL_REGEX: Regex =
            Regex("""\b(class|interface|object)\s+([A-Za-z_][A-Za-z0-9_]*)""")
        private val ROUTE_STRING_COMPLETION_REGEX: Regex =
            Regex("""(?:Link|push|replace|navigate)\s*\(\s*"[^"]*$""")
        private val MODIFIER_CHAIN_REGEX: Regex =
            Regex("""Modifier(?:\.[A-Za-z0-9_]+\([^)]*\))*\.[A-Za-z0-9_]*$""")
        private val ANNOTATION_PREFIX_REGEX: Regex = Regex("""@[A-Za-z0-9_]*$""")

        private val ANNOTATION_COMPLETIONS: List<Pair<String, String>> =
            listOf(
                "Ui" to "Marks a Crow zero-recomposition UI component function",
                "Once" to "Marks a @Ui parameter as mount-time static (no reactive prop wrapper)",
                "CrowApp" to "Declares the Android Activity entry point (crow.app codegen)",
                "CrowApplication" to "Declares the process-scoped Application class",
                "Page" to "Marks a file-based route screen (crow.routes)",
                "Layout" to "Marks a shared route layout wrapper (_layout.kt)",
                "TabsLayout" to "Marks a persistent tab-bar layout (_layout.kt)",
                "AppGraph" to "Declares a compile-time crow-inject root dependency graph",
                "Inject" to "Marks a constructor-injected class for crow-inject",
                "Scoped" to "Scopes a binding to the enclosing crow-inject scope",
                "Provides" to "Provides a dependency instance inside a bindings module",
                "ContributesBinding" to "Contributes an implementation binding into a scope",
                "KeyedScope" to "Declares a parameterized DI scope (e.g. per-user/per-chat)",
                "Preview" to "Marks a @Ui function for headless preview discovery",
            )

        private val MODIFIER_COMPLETIONS: List<Pair<String, String>> =
            listOf(
                "padding" to "Adds inner padding around content (dp)",
                "fillMaxSize" to "Fills available width and height",
                "fillMaxWidth" to "Fills available width",
                "fillMaxHeight" to "Fills available height",
                "size" to "Sets fixed width and height",
                "width" to "Sets fixed or reactive width",
                "height" to "Sets fixed or reactive height",
                "weight" to "Distributes remaining Row/Column space proportionally",
                "background" to "Fills background color and optional shape",
                "border" to "Draws hairline or styled border stroke",
                "clip" to "Clips content to a Shape",
                "clickable" to "Handles tap gestures with TalkBack click semantics",
                "glass" to "Applies zero-wiring AGSL Liquid Glass refraction & blur",
                "blur" to "Applies hardware RenderEffect Gaussian blur (API 31+)",
                "contentShader" to "Applies custom AGSL RenderEffect shader to subtree (API 33+)",
                "animateBounds" to "Spring-animates layout bounds changes in layer phase",
                "transformable" to "Multi-touch pinch-zoom, rotation, and pan gestures",
                "graphicsLayer" to "Layer-phase alpha, scale, rotation, and translation",
                "offset" to "Layer-phase pixel offset without re-layout",
                "semantics" to "TalkBack roles, labels, state descriptions, and custom actions",
                "verticalScroll" to "Scrolls content vertically without an extra wrapper node",
                "horizontalScroll" to "Scrolls content horizontally without an extra wrapper node",
                "safeDrawingPadding" to "Applies system bar + display cutout + IME safe insets",
                "imePadding" to "Applies 1:1 animated keyboard (IME) bottom inset padding",
                "drawBehind" to "Custom Canvas drawing behind the node's content",
                "onPlaced" to "Receives measured coordinates after layout placement",
            )

        private val CORE_DSL_COMPLETIONS: List<Pair<String, String>> =
            listOf(
                "Box" to "Stacked container layout (crow.ui)",
                "Row" to "Horizontal flex layout (crow.ui)",
                "Column" to "Vertical flex layout (crow.ui)",
                "Spacer" to "Empty spacing element (crow.ui)",
                "Text" to "Text leaf supporting String and AnnotatedText (crow.ui)",
                "SelectableText" to "Rich text with drag selection handles (crow.ui)",
                "TextField" to "Direct InputConnection text input (crow.ui)",
                "LazyColumn" to "Virtualized vertical list with reverseLayout & scrollToEnd",
                "LazyRow" to "Virtualized horizontal list",
                "LazyVerticalGrid" to "Virtualized multi-column grid",
                "HorizontalPager" to "Paged horizontal swipe container",
                "For" to "Keyed reactive list renderer",
                "ButtonBase" to "Headless accessible pressable control",
                "SwitchBase" to "Headless accessible toggle switch",
                "DisclosureBase" to "Headless collapsible section with TalkBack state",
                "PullToRefreshBase" to "Headless pull-to-refresh gesture container",
                "SwipeToDismissBase" to "Headless swipe-to-dismiss gesture container",
                "signal" to "Creates a fine-grained reactive Signal<T> (crow.signals)",
                "derived" to "Creates a lazy memoized Derived<T> (crow.signals)",
                "effect" to "Registers a split owner-scoped reactive side effect",
                "saved" to "Compiler-keyed process-death-safe reactive state",
                "untrack" to "Reads signals without subscribing (mount-time snapshot)",
                "resource" to "Async reactive resource with Loading/Errored boundaries",
                "query" to "Cached server-state query (crow.query)",
                "windowInsets" to "Reactive system bar & 1:1 IME animation insets",
                "hapticFeedback" to "Captures Android HapticFeedback handle for event handlers",
            )

        private val CROW_HOVER_DOCS: Map<String, String> =
            mapOf(
                "Ui" to
                    "**`@Ui`** — Marks a Crow component function. Components run **once at mount** and compile reactive reads into direct leaf property updates with zero recomposition.",
                "Once" to
                    "**`@Once`** — Marks a `@Ui` parameter as static at mount time (recommended for callbacks, `Modifier`, `Style`, and state holders).",
                "CrowApp" to
                    "**`@CrowApp`** — Declares the Android Activity entry point generated by `crow-codegen` / `build.crow.app` with zero manifest/Activity boilerplate.",
                "Page" to
                    "**`@Page`** — Marks a file-based route screen under `src/routes/` compiled into typed `Routes` by `crow-codegen`.",
                "signal" to
                    "**`signal(initial)`** — Creates a Solid 2.0–style fine-grained reactive signal. Use `var x by signal(...)` and derive with `val y by { ... }`.",
                "effect" to
                    "**`effect({ tracked }) { value, prev -> ... }`** — Owner-scoped split side effect; automatically disposes cleanups on re-run and unmount.",
                "saved" to
                    "**`saved(initial)`** — Compiler-keyed process-death-safe signal persisted into `SavedStateRegistry`.",
                "untrack" to
                    "**`untrack { ... }`** — Evaluates a block without subscribing to signals read inside it (suppresses `CR1001` for intentional mount-time snapshots).",
                "glass" to
                    "**`Modifier.glass(...)`** — Zero-wiring AGSL Liquid Glass refraction & blur (API 33+ HWUI, API 31–32 blur/rim, software fallback).",
                "CR1001" to
                    "**`CR1001` (Stale Signal Read):** A plain `val` read a reactive signal inside a `@Ui` body. Change it to `val x by { ... }` (reactive) or `untrack { ... }` (one-time snapshot).",
                "CR1002" to
                    "**`CR1002` (Signal Write in `@Ui` Body):** Writing a signal during mount causes unpredictable state. Move the write into an event handler or `effect`.",
                "CR1003" to
                    "**`CR1003` (`@Ui` Lambda Stored in Field):** Storing `@Ui () -> Unit` in a class property breaks Crow's static IR lowering. Pass `@Ui` lambdas as parameters of `@Ui` functions.",
                "CR1004" to
                    "**`CR1004` (`return` Inside a Reactive Branch):** A reactive branch is compiled into a lambda, so a `return` in its middle (inside a loop, say) can't leave the component. Guards (`if (c) { ...; return }`) are fine; otherwise move the rest into `else` or compute what to show first.",
            )
    }
}
