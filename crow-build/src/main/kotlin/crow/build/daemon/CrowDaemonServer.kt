package crow.build.daemon

import crow.build.android.ActiveBuildJob
import crow.build.android.BuildCancellation
import crow.build.android.BuildCancelledException
import crow.build.android.ManifestDiagnostics
import crow.codegen.CrowVersion
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Configuration for [CrowDaemonServer].
 *
 * @property crowHome Directory storing `daemon.json`, `daemon.sock`, and `daemon.lock`.
 * @property idleTimeoutMs Auto-shutdown timeout after zero active requests and zero live sessions
 *   (defaults to 30 minutes or `CROW_DAEMON_IDLE_MINUTES`).
 * @property forceTcp Forces loopback TCP transport even on Unix (defaults to `AF_UNIX` on Unix,
 *   loopback TCP on Windows).
 * @property crowVersion Version reported in `daemon.json` and `daemon/status`.
 * @property projectScaffolder Optional handler for `build/new` RPCs (`null` by default when no
 *   in-daemon scaffolder is registered).
 */
public data class CrowDaemonConfig(
    public val crowHome: File = DaemonDiscovery.defaultCrowHome(),
    public val idleTimeoutMs: Long = defaultIdleTimeoutMs(),
    public val forceTcp: Boolean = DaemonDiscovery.isWindows,
    public val crowVersion: String = defaultCrowVersion(),
    public val projectScaffolder: ((params: ConfigNode.ObjectNode) -> ConfigNode.ObjectNode)? =
        null,
) {
    public companion object {
        internal fun defaultCrowVersion(): String =
            CrowDaemonConfig::class.java.`package`?.implementationVersion?.takeIf {
                it.isNotBlank()
            } ?: CrowVersion.CURRENT

        public fun defaultIdleTimeoutMs(): Long {
            val defaultMins =
                if (MemoryProfile.current().isSmall) {
                    MemoryProfile.SMALL_DEFAULT_IDLE_MINUTES
                } else {
                    MemoryProfile.STANDARD_DEFAULT_IDLE_MINUTES
                }
            val mins = System.getenv("CROW_DAEMON_IDLE_MINUTES")?.toLongOrNull() ?: defaultMins
            return mins.coerceAtLeast(1L) * 60_000L
        }
    }
}

/**
 * Unified single-owner `crow-daemon` server (`BUILD.md §4.2`).
 *
 * Binds `AF_UNIX` (`~/.crow/daemon.sock`, mode `0600`) on macOS/Linux or loopback TCP on Windows,
 * writes `~/.crow/daemon.json` with a 64-hex random token, enforces mandatory `ch=0 HELLO` auth,
 * and serves UTF-8 JSON-RPC 2.0 on `ch=1` with streaming progress notifications for Android builds,
 * device installs, delta-DEX hot reload, and live inspection.
 */
public class CrowDaemonServer(private val config: CrowDaemonConfig = CrowDaemonConfig()) :
    AutoCloseable {
    private val running = AtomicBoolean(false)
    private val cleanupLock = ReentrantLock()
    private var cleanedUp = false
    /** Runs first when the daemon cleans up (lets tests hold a cleanup in progress). */
    internal var onCleanup: () -> Unit = {}
    private val shutdownRemovedInfo = AtomicBoolean(false)
    private val activeRequests = AtomicInteger(0)
    private val clientIdCounter = AtomicInteger(0)
    /** Monotonic clock source (injectable for deterministic idle-exit tests). */
    internal var clockNanos: () -> Long = System::nanoTime
    /** Hook reporting whether any headless session is actively executing a command right now. */
    internal var hasActiveHeadlessWork: () -> Boolean = { false }

    /**
     * Number of currently open client sockets (used by tests to wait for EOF cleanup
     * deterministically).
     */
    internal fun activeClientCount(): Int = activeClients.size

    private val lastActivityNanos = AtomicLong(System.nanoTime())
    private val startedAtMs = System.currentTimeMillis()
    private val startedAtIso = Instant.ofEpochMilli(startedAtMs).toString()

    private val services = DaemonServices(config, isRunning = { running.get() })
    private val buildHandlers = BuildHandlers(services)
    private val projectHandlers = ProjectHandlers(services)
    private val devHandlers = DevHandlers(services, buildHandlers)
    private val inspectHandlers = InspectHandlers(services)
    private val releaseHandlers = ReleaseHandlers(services)
    private val setupHandlers = SetupHandlers(services)
    private val protocolSessions = ProtocolSessions(services, ::touchActivity)

    private fun touchActivity() {
        lastActivityNanos.set(clockNanos())
    }

    // What tests reach into, wherever it lives now.
    internal var memoryProfile by services::memoryProfile
    internal var onCheckpointHeadlessSessions by services::onCheckpointHeadlessSessions
    internal var devRunOnDeviceWithOptionsOverride by devHandlers::devRunOnDeviceWithOptionsOverride
    internal var devRunOnDeviceOverride by devHandlers::devRunOnDeviceOverride
    internal var devForwardToAgentOverride by devHandlers::devForwardToAgentOverride
    internal var devWarmUpOverride by devHandlers::devWarmUpOverride
    internal var devReloadOverride by devHandlers::devReloadOverride
    internal var devConfigSettleMs by devHandlers::devConfigSettleMs

    internal fun <T> withHeavyJob(forksJvm: Boolean, block: () -> T): T =
        services.withHeavyJob(forksJvm, block)

    internal fun activeProjectLockCount(): Int = services.projectLockCount

    internal fun activeProtocolSessionCount(): Int = protocolSessions.sessionCount

    private val activeClients = ConcurrentHashMap.newKeySet<SocketChannel>()
    private val activeJobs = ConcurrentHashMap<String, ActiveBuildJob>()
    private val autoJobSeq = AtomicLong(0L)

    /**
     * Upper bound on concurrent client handler threads (`DS-36`). Excess connections are rejected
     * cleanly by closing the socket so a flood of clients cannot exhaust JVM threads.
     */
    internal var maxConcurrentClients: Int = DEFAULT_MAX_CONCURRENT_CLIENTS

    @Volatile private var serverChannel: ServerSocketChannel? = null

    @Volatile private var idleScheduler: ScheduledExecutorService? = null

    @Volatile private var handshakeScheduler: ScheduledExecutorService? = null

    @Volatile private var clientExecutor: ThreadPoolExecutor? = null

    private inline fun <T> runWithOptionalJob(job: ActiveBuildJob?, block: () -> T): T {
        if (job == null) return block()
        return try {
            BuildCancellation.withJob(job, block)
        } finally {
            activeJobs.remove(job.jobId, job)
        }
    }

    @Volatile private var info: DaemonInfo? = null

    /**
     * The published [DaemonInfo] once [startBlocking] or [startAsync] has bound the server socket.
     */
    public val daemonInfo: DaemonInfo?
        get() = info

    /** `true` while the daemon accept loop is running. */
    public val isRunning: Boolean
        get() = running.get()

    /** Starts the daemon on a background thread and waits until `daemon.json` is ready. */
    public fun startAsync(): DaemonInfo {
        val ready = java.util.concurrent.CountDownLatch(1)
        var bound: DaemonInfo? = null
        var failure: Throwable? = null
        Thread(
                {
                    try {
                        startBlocking { di ->
                            bound = di
                            ready.countDown()
                        }
                    } catch (t: Throwable) {
                        failure = t
                        ready.countDown()
                    }
                },
                "crow-daemon-accept",
            )
            .apply {
                isDaemon = true
                start()
            }
        ready.await(15, TimeUnit.SECONDS)
        failure?.let { throw it }
        return bound ?: error("crow-daemon failed to bind within timeout")
    }

    /** Binds the daemon listener and serves concurrent clients until [stop] or idle shutdown. */
    public fun startBlocking(onReady: (DaemonInfo) -> Unit = {}) {
        check(running.compareAndSet(false, true)) { "CrowDaemonServer is already running" }
        cleanupLock.withLock { cleanedUp = false }
        shutdownRemovedInfo.set(false)
        DaemonDiscovery.ensureOwnerOnlyDir(config.crowHome)

        val (server, published) =
            try {
                DaemonDiscovery.withAdvisoryLock(config.crowHome) {
                    val token = DaemonDiscovery.generateToken()
                    val transport: String
                    val endpoint: String
                    val boundServer: ServerSocketChannel

                    val sockFile = DaemonDiscovery.socketFile(config.crowHome)
                    if (!config.forceTcp && DaemonDiscovery.fitsUnixSocketPath(sockFile)) {
                        Files.deleteIfExists(sockFile.toPath())
                        val addr = UnixDomainSocketAddress.of(sockFile.toPath())
                        boundServer = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                        boundServer.bind(addr)
                        DaemonDiscovery.applyOwnerOnlyPermissions(sockFile)
                        transport = "unix"
                        endpoint = sockFile.absolutePath
                    } else {
                        boundServer = ServerSocketChannel.open()
                        boundServer.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                        val port = (boundServer.localAddress as InetSocketAddress).port
                        transport = "tcp"
                        endpoint = "127.0.0.1:$port"
                    }

                    val di =
                        DaemonInfo(
                            protocolVersion = DaemonFraming.PROTOCOL_VERSION,
                            transport = transport,
                            endpoint = endpoint,
                            token = token,
                            pid = ProcessHandle.current().pid(),
                            crowVersion = config.crowVersion,
                            javaHome = System.getProperty("java.home").orEmpty(),
                            startedAt = startedAtIso,
                        )
                    serverChannel = boundServer
                    info = di
                    DaemonDiscovery.writeInfo(di, config.crowHome)
                    boundServer to di
                }
            } catch (t: Throwable) {
                running.set(false)
                cleanupResources()
                throw t
            }

        val pool =
            ThreadPoolExecutor(
                0,
                maxConcurrentClients.coerceAtLeast(1),
                60L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                { r ->
                    val cid = clientIdCounter.incrementAndGet()
                    Thread(r, "crow-daemon-client-$cid").apply { isDaemon = true }
                },
            )
        clientExecutor = pool
        handshakeScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "crow-daemon-handshake-timeout").apply { isDaemon = true }
        }
        startIdleWatchdog()
        onReady(published)

        try {
            while (running.get()) {
                val client =
                    try {
                        server.accept()
                    } catch (_: Throwable) {
                        break
                    }
                activeClients.add(client)
                if (!running.get()) {
                    activeClients.remove(client)
                    runCatching { client.close() }
                    break
                }
                try {
                    pool.execute { handleClient(client, published.token) }
                } catch (_: RejectedExecutionException) {
                    activeClients.remove(client)
                    runCatching { client.close() }
                }
            }
        } finally {
            running.set(false)
            cleanupResources()
        }
    }

    /**
     * Stops the server gracefully, closing the socket, active live sessions, and removing
     * `daemon.json`.
     */
    public fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverChannel?.close() }
        cleanupResources()
    }

    override fun close() {
        stop()
    }

    private fun startIdleWatchdog() {
        if (config.idleTimeoutMs <= 0L) return
        touchActivity()
        val checkIntervalMs = (config.idleTimeoutMs / 4L).coerceIn(50L, 15_000L)
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "crow-daemon-idle").apply { isDaemon = true }
        }
        idleScheduler = exec
        exec.scheduleAtFixedRate(
            {
                if (!running.get()) return@scheduleAtFixedRate
                val idleMs = (clockNanos() - lastActivityNanos.get()).coerceAtLeast(0L) / 1_000_000L
                val canIdleExit =
                    if (memoryProfile.isSmall) {
                        // In `small`, attached-but-idle MCP/LSP proxies and quiet headless
                        // sessions do not keep the daemon resident; only in-flight requests/calls
                        // or active headless commands hold it awake.
                        activeRequests.get() == 0 &&
                            protocolSessions.inFlightCallCount == 0 &&
                            devHandlers.sessionCount == 0 &&
                            !hasActiveHeadlessWork() &&
                            idleMs >= config.idleTimeoutMs
                    } else {
                        activeRequests.get() == 0 &&
                            protocolSessions.inFlightCallCount == 0 &&
                            devHandlers.sessionCount == 0 &&
                            protocolSessions.sessionCount == 0 &&
                            !hasActiveHeadlessWork() &&
                            idleMs >= config.idleTimeoutMs
                    }
                if (canIdleExit) {
                    performIdleShutdown()
                }
            },
            checkIntervalMs,
            checkIntervalMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun performIdleShutdown() {
        try {
            onCheckpointHeadlessSessions()
        } catch (_: Throwable) {
            // Best-effort checkpoint before idle exit.
        }
        protocolSessions.notifyIdle()
        if (protocolSessions.sessionCount > 0) {
            try {
                Thread.sleep(25L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        stop()
    }

    private fun handleClient(channel: SocketChannel, expectedToken: String) {
        val writeLock = Any()
        fun send(frame: DaemonFrame) {
            synchronized(writeLock) {
                DaemonFraming.writeFrame(channel, frame)
            }
        }

        val handshakeDone = AtomicBoolean(false)
        val timeoutFuture = runCatching {
            handshakeScheduler?.schedule(
                {
                    if (!handshakeDone.get()) {
                        runCatching { channel.close() }
                    }
                },
                HANDSHAKE_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            )
        }
            .getOrNull()

        try {
            // 1. Mandatory HELLO authentication handshake (ch = 0), capped to 4 KiB before auth.
            val hello = DaemonFraming.readFrame(channel, MAX_HELLO_PAYLOAD_BYTES) ?: return
            if (hello.channelKind != DaemonFraming.CHANNEL_HELLO) return
            val (ver, tok) =
                runCatching { DaemonFraming.decodeHelloPayload(hello.payload) }.getOrNull()
                    ?: return
            val tokenValid =
                ver == DaemonFraming.PROTOCOL_VERSION &&
                    MessageDigest.isEqual(
                        tok.encodeToByteArray(),
                        expectedToken.encodeToByteArray(),
                    )
            if (!tokenValid) {
                // Reject silently and close immediately on bad token or protocol version.
                return
            }
            handshakeDone.set(true)
            timeoutFuture?.cancel(false)
            send(
                DaemonFrame(
                    channelKind = DaemonFraming.CHANNEL_HELLO,
                    streamId = 0,
                    payload = DaemonFraming.encodeHelloOkPayload(DaemonFraming.PROTOCOL_VERSION),
                )
            )

            // 2. Channel 1 (JSON-RPC 2.0) loop; `lsp/attach` / `mcp/attach` upgrade the socket to
            //    full-duplex `CHANNEL_LSP` / `CHANNEL_MCP` session framing (`DS-35`).
            while (running.get()) {
                val frame =
                    try {
                        DaemonFraming.readFrame(channel) ?: break
                    } catch (_: Throwable) {
                        break
                    }
                touchActivity()
                when (frame.channelKind) {
                    DaemonFraming.CHANNEL_RPC -> {
                        activeRequests.incrementAndGet()
                        var pendingSession: PendingProtocolSession? = null
                        try {
                            val responseJson =
                                handleRpc(
                                    rawJson = frame.payload.decodeToString(),
                                    streamId = frame.streamId,
                                    sendFrame = ::send,
                                    onAttachSession = { pendingSession = it },
                                )
                            if (responseJson != null) {
                                send(
                                    DaemonFrame(
                                        channelKind = DaemonFraming.CHANNEL_RPC,
                                        streamId = frame.streamId,
                                        payload = responseJson.encodeToByteArray(),
                                    )
                                )
                            }
                            // Set before `activeRequests` drops so an idle shutdown that runs
                            // before `serveProtocolSession` still parks this proxy.
                            pendingSession?.let { pending ->
                                val chKind =
                                    when (pending) {
                                        is PendingProtocolSession.Lsp -> DaemonFraming.CHANNEL_LSP
                                        is PendingProtocolSession.Mcp -> DaemonFraming.CHANNEL_MCP
                                    }
                                pending.entry.notifyIdle = {
                                    send(
                                        DaemonFrame(
                                            channelKind = chKind,
                                            streamId = DaemonFraming.STREAM_SESSION_IDLE,
                                            payload = ByteArray(0),
                                        )
                                    )
                                }
                            }
                        } catch (t: Throwable) {
                            pendingSession?.let { protocolSessions.cleanup(it.entry) }
                            pendingSession = null
                            throw t
                        } finally {
                            activeRequests.decrementAndGet()
                            touchActivity()
                        }
                        val attached = pendingSession
                        if (attached != null) {
                            protocolSessions.serve(channel, ::send, attached)
                            break
                        }
                    }
                    else -> {
                        // Unknown channel -> drop connection safely.
                        break
                    }
                }
            }
        } catch (_: Throwable) {
            // Client disconnected or protocol error.
        } finally {
            timeoutFuture?.cancel(false)
            touchActivity()
            activeClients.remove(channel)
            runCatching { channel.close() }
        }
    }

    private fun handleRpc(
        rawJson: String,
        streamId: Int,
        sendFrame: (DaemonFrame) -> Unit,
        onAttachSession: (PendingProtocolSession) -> Unit = {},
    ): String? {
        val parsed =
            try {
                JsoncParser.parse(rawJson, "rpc")
            } catch (t: Throwable) {
                return rpcError(null, -32700, "Parse error: ${t.message}")
            }
        val reqObj =
            parsed as? ConfigNode.ObjectNode
                ?: return rpcError(null, -32600, "Invalid Request: expected JSON object")
        val isNotification = "id" !in reqObj.entries
        val idNode = reqObj.entries["id"]
        val method =
            (reqObj.entries["method"] as? ConfigNode.StringNode)?.value
                ?: return if (isNotification) null
                else rpcError(idNode, -32600, "Missing JSON-RPC 'method'")
        val rawParams = reqObj.entries["params"]
        val params =
            when (rawParams) {
                null,
                is ConfigNode.NullNode -> ConfigNode.ObjectNode(emptyMap())
                is ConfigNode.ObjectNode -> rawParams
                else ->
                    return if (isNotification) null
                    else rpcError(idNode, -32602, "Invalid params: expected JSON object")
            }
        if (isNotification) {
            return null
        }

        val client =
            ClientStream(streamId, verbose = boolParam(params, "verbose") == true, sendFrame)

        val isControlMethod =
            method == "daemon/ping" ||
                method == "daemon/status" ||
                method == "daemon/shutdown" ||
                method == "build/cancel" ||
                method == "live/sessions" ||
                method == "live/stop" ||
                method == "lsp/attach" ||
                method == "mcp/attach"
        val activeJob =
            if (isControlMethod) {
                null
            } else {
                val jobId =
                    strParam(params, "jobId")?.takeIf { it.isNotBlank() }
                        ?: "auto-${autoJobSeq.incrementAndGet()}"
                ActiveBuildJob(jobId, Thread.currentThread()).also { activeJobs[jobId] = it }
            }

        return try {
            val result: ConfigNode =
                runWithOptionalJob(activeJob) {
                    when (method) {
                        "daemon/ping" ->
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "ok" to ConfigNode.BoolNode(true),
                                    "pid" to ConfigNode.IntNode(ProcessHandle.current().pid()),
                                    "pong" to ConfigNode.BoolNode(true),
                                    "protocolVersion" to
                                        ConfigNode.IntNode(DaemonFraming.PROTOCOL_VERSION.toLong()),
                                )
                            )
                        "daemon/status" -> {
                            val di = info
                            val lspCount = protocolSessions.countOf("lsp")
                            val mcpCount = protocolSessions.countOf("mcp")
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "activeJobs" to ConfigNode.IntNode(activeJobs.size.toLong()),
                                    "activeLspSessions" to ConfigNode.IntNode(lspCount.toLong()),
                                    "activeMcpSessions" to ConfigNode.IntNode(mcpCount.toLong()),
                                    "activeRequests" to
                                        ConfigNode.IntNode(activeRequests.get().toLong()),
                                    "activeSessions" to
                                        ConfigNode.IntNode(devHandlers.sessionCount.toLong()),
                                    "crowVersion" to ConfigNode.StringNode(config.crowVersion),
                                    "endpoint" to ConfigNode.StringNode(di?.endpoint.orEmpty()),
                                    "memoryProfile" to ConfigNode.StringNode(memoryProfile.label),
                                    "ok" to ConfigNode.BoolNode(true),
                                    "pid" to ConfigNode.IntNode(ProcessHandle.current().pid()),
                                    "protocolVersion" to
                                        ConfigNode.IntNode(DaemonFraming.PROTOCOL_VERSION.toLong()),
                                    "startedAt" to ConfigNode.StringNode(startedAtIso),
                                    "transport" to ConfigNode.StringNode(di?.transport.orEmpty()),
                                    "uptimeMs" to
                                        ConfigNode.IntNode(
                                            System.currentTimeMillis() - startedAtMs
                                        ),
                                )
                            )
                        }
                        "daemon/shutdown" -> {
                            // Remove discovery file immediately before replying so a subsequent CLI
                            // command never races into a dying daemon socket during the 40ms
                            // flush window.
                            info?.let { published ->
                                val cur = DaemonDiscovery.readInfoOrNull(config.crowHome)
                                if (
                                    cur != null &&
                                        cur.pid == published.pid &&
                                        MessageDigest.isEqual(
                                            cur.token.encodeToByteArray(),
                                            published.token.encodeToByteArray(),
                                        )
                                ) {
                                    DaemonDiscovery.removeInfo(
                                        config.crowHome,
                                        expectedPid = published.pid,
                                    )
                                    shutdownRemovedInfo.set(true)
                                }
                            }
                            Thread(
                                    {
                                        Thread.sleep(40)
                                        stop()
                                    },
                                    "crow-daemon-shutdown",
                                )
                                .apply {
                                    isDaemon = true
                                    start()
                                }
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "ok" to ConfigNode.BoolNode(true),
                                    "shuttingDown" to ConfigNode.BoolNode(true),
                                )
                            )
                        }
                        "build/cancel" -> {
                            val jobId =
                                strParam(params, "jobId")?.takeIf { it.isNotBlank() }
                                    ?: throw InvalidParamsException(
                                        "Missing non-empty 'jobId' parameter"
                                    )
                            val job = activeJobs[jobId]
                            val cancelled = job != null
                            val released =
                                if (job != null) {
                                    job.cancel()
                                    job.awaitFinished(CANCEL_GRACE_MS)
                                } else {
                                    true
                                }
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "cancelled" to ConfigNode.BoolNode(cancelled),
                                    "exitCode" to ConfigNode.IntNode(0L),
                                    "jobId" to ConfigNode.StringNode(jobId),
                                    "ok" to ConfigNode.BoolNode(true),
                                    "released" to ConfigNode.BoolNode(released),
                                )
                            )
                        }
                        "build/schema" -> projectHandlers.schema(params)
                        "project/version" -> projectHandlers.version(params)
                        "project/update-version" -> projectHandlers.updateVersion(params, client)
                        "project/model" -> projectHandlers.model(params)
                        "build/android",
                        "build/apk" -> buildHandlers.android(params, client)
                        "build/test" -> buildHandlers.test(params, client)
                        "build/preview" -> buildHandlers.preview(params, client)
                        "build/diagnostics" -> buildHandlers.diagnostics(params)
                        "build/run" -> buildHandlers.run(params, client)
                        "build/add" -> projectHandlers.add(params, client)
                        "build/new" -> projectHandlers.new(params, client)
                        "build/format" -> projectHandlers.format(params, client)
                        "project/lint" -> projectHandlers.lint(params, client)
                        "live/dev" -> devHandlers.dev(params, client)
                        "live/sessions" -> devHandlers.sessions()
                        "live/stop" -> devHandlers.stop(params)
                        "live/reload" -> devHandlers.reload(params)
                        "live/inspect" -> inspectHandlers.inspect(params)
                        "live/act" -> inspectHandlers.act(params)
                        "live/session" -> inspectHandlers.session(params, client)
                        "live/logs" -> inspectHandlers.logs(params)
                        "keys/new" -> releaseHandlers.newKey(params)
                        "keys/exportCert" -> releaseHandlers.exportCert(params)
                        "publish/play" -> releaseHandlers.publishPlay(params, client)
                        "setup/warmHeadless" -> setupHandlers.warmHeadless(params, client)
                        "lsp/attach" -> protocolSessions.attachLsp(params, onAttachSession)
                        "mcp/attach" -> protocolSessions.attachMcp(params, onAttachSession)
                        else -> throw RpcException(-32601, "Unknown method '$method'")
                    }
                }
            rpcSuccess(idNode, result)
        } catch (_: BuildCancelledException) {
            rpcSuccess(idNode, cancelledResult())
        } catch (e: RpcException) {
            rpcError(idNode, e.code, e.message ?: "Invalid params")
        } catch (t: Throwable) {
            val classified = DaemonErrorEnvelope.classifyThrowable(t, -32000)
            val projectDir =
                (params.entries["projectDir"] as? ConfigNode.StringNode)
                    ?.value
                    ?.takeIf { it.isNotBlank() }
                    ?.let { File(it).canonicalFile }
            val manifestDiags =
                if (projectDir != null) ManifestDiagnostics.fromThrowable(t, projectDir)
                else emptyList()
            rpcError(
                idNode,
                -32000,
                classified.message,
                kind = classified.kind,
                help = classified.help,
                docs = classified.docs,
                diagnostics = manifestDiags,
            )
        }
    }

    /**
     * Releases everything once. A second caller waits for the first: [stop] runs on its own thread,
     * and the JVM exits as soon as the accept loop's thread returns, so returning early there would
     * cut the cleanup short and leave headless workers and the socket behind.
     */
    private fun cleanupResources() = cleanupLock.withLock {
        if (!cleanedUp) {
            cleanedUp = true
            releaseResources()
        }
    }

    private fun releaseResources() {
        onCleanup()
        idleScheduler?.shutdownNow()
        idleScheduler = null
        handshakeScheduler?.shutdownNow()
        handshakeScheduler = null
        clientExecutor?.shutdownNow()
        clientExecutor = null
        for (job in activeJobs.values) {
            runCatching { job.cancel() }
        }
        activeJobs.clear()
        for (client in activeClients) {
            runCatching { client.close() }
        }
        activeClients.clear()
        devHandlers.closeAll()
        runCatching { services.headlessSessionManager.close() }
        protocolSessions.closeAll()
        runCatching { services.hotReloadService.close() }
        runCatching { serverChannel?.close() }
        serverChannel = null
        val published = info
        if (published != null) {
            runCatching {
                DaemonDiscovery.withAdvisoryLock(config.crowHome) {
                    val currentInfo = DaemonDiscovery.readInfoOrNull(config.crowHome)
                    val stillOwnedByUs =
                        currentInfo != null &&
                            currentInfo.pid == published.pid &&
                            MessageDigest.isEqual(
                                currentInfo.token.encodeToByteArray(),
                                published.token.encodeToByteArray(),
                            )
                    if (stillOwnedByUs) {
                        DaemonDiscovery.removeInfo(config.crowHome, expectedPid = published.pid)
                    }
                    if (
                        published.transport == "unix" &&
                            (stillOwnedByUs || (currentInfo == null && shutdownRemovedInfo.get()))
                    ) {
                        runCatching { Files.deleteIfExists(File(published.endpoint).toPath()) }
                    }
                }
            }
        }
    }

    private companion object {
        /**
         * Grace window for `build/cancel` to wait for the cancelled job to unwind and release
         * locks.
         */
        private const val CANCEL_GRACE_MS: Long = 500L
        private const val DEFAULT_MAX_CONCURRENT_CLIENTS: Int = 64
        private const val MAX_HELLO_PAYLOAD_BYTES: Int = 4096
        private const val HANDSHAKE_TIMEOUT_MS: Long = 5_000L
    }
}
