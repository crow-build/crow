package crow.build.daemon

import crow.build.lsp.CrowLspServer
import crow.build.mcp.CrowMcpServer
import crow.build.resolve.CrowLock
import crow.build.resolve.MavenResolver
import crow.build.resolve.ResolutionQuery
import crow.codegen.manifest.ConfigNode
import java.io.File
import java.nio.channels.SocketChannel
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val MAX_PROTOCOL_MESSAGE_BYTES: Int = 16 * 1024 * 1024

internal class ProtocolSessionEntry(
    val id: String,
    val kind: String,
    val projectDir: File,
    val startedAt: String,
    val startedAtMs: Long,
    val closeable: AutoCloseable,
    @Volatile var notifyIdle: (() -> Unit)? = null,
) : AutoCloseable by closeable

/** A session its RPC reply has announced, before its client's socket switches to it. */
internal sealed class PendingProtocolSession(val entry: ProtocolSessionEntry) {
    class Lsp(entry: ProtocolSessionEntry, val server: CrowLspServer) :
        PendingProtocolSession(entry)

    class Mcp(entry: ProtocolSessionEntry, val server: CrowMcpServer) :
        PendingProtocolSession(entry)
}

/** Editors (LSP) and agents (MCP) attached to this daemon's warm compiler and caches (`DS-35`). */
internal class ProtocolSessions(
    private val services: DaemonServices,
    private val touchActivity: () -> Unit,
) {
    private val protocolSessions = ConcurrentHashMap<String, ProtocolSessionEntry>()
    private val protocolSessionSeq = AtomicLong(0L)
    private val inFlightProtocolCalls = AtomicInteger(0)

    /** Attached sessions. */
    val sessionCount: Int
        get() = protocolSessions.size

    /** Calls a session is answering right now. */
    val inFlightCallCount: Int
        get() = inFlightProtocolCalls.get()

    /** Attached sessions of [kind] (`lsp` or `mcp`). */
    fun countOf(kind: String): Int = protocolSessions.values.count { it.kind == kind }

    /**
     * Attaches an editor LSP session to this daemon's warm compiler & dependency cache (`DS-35`).
     */
    fun attachLsp(
        params: ConfigNode.ObjectNode,
        onAttachSession: (PendingProtocolSession) -> Unit,
    ): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val cacheDir = File(services.config.crowHome, "cache")
        val lspServer =
            CrowLspServer(
                    defaultWorkspaceDir = projectDir,
                    compiler = services.k2Compiler,
                    asyncDiagnostics = true,
                )
                .apply {
                    dependencyResolver = { root, manifest, existingLock ->
                        val lockFile = File(root, CrowLock.FILENAME)
                        val locked = existingLock != null
                        val cached =
                            services.resolvedGraphCache.get(
                                projectDir = root,
                                manifest = manifest,
                                query = ResolutionQuery.AndroidRuntime,
                                extraDependencies = emptyMap(),
                                cacheDir = cacheDir,
                                lockFile = lockFile,
                                locked = locked,
                            )
                        if (cached != null) {
                            cached.classpathJars
                        } else {
                            val fresh =
                                MavenResolver(cacheDir = cacheDir)
                                    .resolve(
                                        projectDir = root,
                                        manifest = manifest,
                                        query = ResolutionQuery.AndroidRuntime,
                                        existingLock = existingLock,
                                        locked = locked,
                                    )
                            services.resolvedGraphCache.put(
                                projectDir = root,
                                manifest = manifest,
                                query = ResolutionQuery.AndroidRuntime,
                                extraDependencies = emptyMap(),
                                cacheDir = cacheDir,
                                lockFile = lockFile,
                                locked = locked,
                                graph = fresh,
                            )
                            fresh.classpathJars
                        }
                    }
                }
        val sessionId = "lsp-${protocolSessionSeq.incrementAndGet()}"
        val nowMs = System.currentTimeMillis()
        val entry =
            ProtocolSessionEntry(
                id = sessionId,
                kind = "lsp",
                projectDir = projectDir,
                startedAt = Instant.ofEpochMilli(nowMs).toString(),
                startedAtMs = nowMs,
                closeable = lspServer,
            )
        protocolSessions[sessionId] = entry
        onAttachSession(PendingProtocolSession.Lsp(entry, lspServer))
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "channel" to ConfigNode.IntNode(DaemonFraming.CHANNEL_LSP.toLong()),
                "ok" to ConfigNode.BoolNode(true),
                "pid" to ConfigNode.IntNode(ProcessHandle.current().pid()),
                "projectDir" to ConfigNode.StringNode(projectDir.absolutePath),
                "sessionId" to ConfigNode.StringNode(sessionId),
            )
        )
    }

    /**
     * Attaches an AI agent MCP session to this daemon's warm build/test/hot-reload services
     * (`DS-35`).
     */
    fun attachMcp(
        params: ConfigNode.ObjectNode,
        onAttachSession: (PendingProtocolSession) -> Unit,
    ): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val host = requireLoopbackHostParam(params)
        val port = requirePortParam(params, 19876)
        val mcpServer =
            CrowMcpServer(
                    defaultProjectDir = projectDir,
                    defaultHost = host,
                    defaultPort = port,
                    sharedCompiler = services.k2Compiler,
                    buildPipeline = services.androidPipeline,
                    testRunner = services.testRunner,
                    hotReloadService = services.hotReloadService,
                )
                .apply {
                    previewRunnerOverride = services.previewRunner
                    headlessSessionManagerOverride = services.headlessSessionManager
                    cacheDir = File(services.config.crowHome, "cache")
                    crowHome = services.config.crowHome
                    clientEnv = envParam(params)
                    ownsHotReloadService = false
                    projectLockRunner = { dir, block -> services.withProjectLock(dir, block) }
                }
        val sessionId = "mcp-${protocolSessionSeq.incrementAndGet()}"
        val nowMs = System.currentTimeMillis()
        val entry =
            ProtocolSessionEntry(
                id = sessionId,
                kind = "mcp",
                projectDir = projectDir,
                startedAt = Instant.ofEpochMilli(nowMs).toString(),
                startedAtMs = nowMs,
                closeable = mcpServer,
            )
        protocolSessions[sessionId] = entry
        onAttachSession(PendingProtocolSession.Mcp(entry, mcpServer))
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "channel" to ConfigNode.IntNode(DaemonFraming.CHANNEL_MCP.toLong()),
                "host" to ConfigNode.StringNode(host),
                "ok" to ConfigNode.BoolNode(true),
                "pid" to ConfigNode.IntNode(ProcessHandle.current().pid()),
                "port" to ConfigNode.IntNode(port.toLong()),
                "projectDir" to ConfigNode.StringNode(projectDir.absolutePath),
                "sessionId" to ConfigNode.StringNode(sessionId),
            )
        )
    }

    fun serve(
        channel: SocketChannel,
        send: (DaemonFrame) -> Unit,
        session: PendingProtocolSession,
    ) {
        // `notifyIdle` was set by the RPC loop before it released `activeRequests`, so an idle
        // shutdown can't run between the attach and this point without notifying the proxy.
        try {
            when (session) {
                is PendingProtocolSession.Lsp -> {
                    val exitCode =
                        session.server.serveMessages(
                            readMessage = {
                                if (!services.isRunning()) return@serveMessages null
                                val frame =
                                    try {
                                        DaemonFraming.readFrame(channel, MAX_PROTOCOL_MESSAGE_BYTES)
                                    } catch (_: Throwable) {
                                        null
                                    } ?: return@serveMessages null
                                if (
                                    frame.channelKind != DaemonFraming.CHANNEL_LSP ||
                                        frame.streamId != DaemonFraming.STREAM_SESSION_DATA
                                ) {
                                    return@serveMessages null
                                }
                                touchActivity()
                                frame.payload.decodeToString()
                            },
                            writeMessage = { json ->
                                touchActivity()
                                send(
                                    DaemonFrame(
                                        channelKind = DaemonFraming.CHANNEL_LSP,
                                        streamId = DaemonFraming.STREAM_SESSION_DATA,
                                        payload = json.encodeToByteArray(),
                                    )
                                )
                            },
                            onBusyChanged = { busy ->
                                if (busy) {
                                    inFlightProtocolCalls.incrementAndGet()
                                } else {
                                    inFlightProtocolCalls.decrementAndGet()
                                }
                                touchActivity()
                            },
                        )
                    if (services.isRunning()) {
                        runCatching {
                            send(
                                DaemonFrame(
                                    channelKind = DaemonFraming.CHANNEL_LSP,
                                    streamId = DaemonFraming.STREAM_SESSION_EXIT,
                                    payload = DaemonFraming.encodeSessionExitPayload(exitCode),
                                )
                            )
                        }
                    }
                }
                is PendingProtocolSession.Mcp -> {
                    while (services.isRunning()) {
                        val frame =
                            try {
                                DaemonFraming.readFrame(channel, MAX_PROTOCOL_MESSAGE_BYTES)
                            } catch (_: Throwable) {
                                break
                            } ?: break
                        if (
                            frame.channelKind != DaemonFraming.CHANNEL_MCP ||
                                frame.streamId != DaemonFraming.STREAM_SESSION_DATA
                        ) {
                            break
                        }
                        touchActivity()
                        val raw = frame.payload.decodeToString().trim()
                        if (raw.isEmpty()) continue
                        inFlightProtocolCalls.incrementAndGet()
                        val reply =
                            try {
                                session.server.handleMessage(raw)
                            } finally {
                                inFlightProtocolCalls.decrementAndGet()
                                touchActivity()
                            }
                        if (reply != null) {
                            send(
                                DaemonFrame(
                                    channelKind = DaemonFraming.CHANNEL_MCP,
                                    streamId = DaemonFraming.STREAM_SESSION_DATA,
                                    payload = reply.encodeToByteArray(),
                                )
                            )
                        }
                    }
                    if (services.isRunning()) {
                        runCatching {
                            send(
                                DaemonFrame(
                                    channelKind = DaemonFraming.CHANNEL_MCP,
                                    streamId = DaemonFraming.STREAM_SESSION_EXIT,
                                    payload = DaemonFraming.encodeSessionExitPayload(0),
                                )
                            )
                        }
                    }
                }
            }
        } finally {
            session.entry.notifyIdle = null
            cleanup(session.entry)
        }
    }

    fun cleanup(entry: ProtocolSessionEntry) {
        if (protocolSessions.remove(entry.id, entry)) {
            runCatching { entry.close() }
        }
        touchActivity()
    }

    /** Tells every proxy the daemon is about to exit, so it parks instead of failing. */
    fun notifyIdle() {
        for (entry in protocolSessions.values) {
            try {
                entry.notifyIdle?.invoke()
            } catch (_: Throwable) {
                // Best-effort idle notification so proxies park cleanly.
            }
        }
    }

    /** Closes every session (the daemon is exiting). */
    fun closeAll() {
        for ((_, session) in protocolSessions) {
            runCatching { session.close() }
        }
        protocolSessions.clear()
    }
}
