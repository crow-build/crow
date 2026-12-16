package crow.build.daemon

import crow.build.android.ActiveBuildJob
import crow.build.android.AdbCommandResult
import crow.build.android.AdbRunner
import crow.build.android.AndroidBuildOptions
import crow.build.android.AndroidBuildPipeline
import crow.build.android.AndroidSdkLocator
import crow.build.android.AndroidSdkTools
import crow.build.android.BuildCancellation
import crow.build.android.BuildCancelledException
import crow.build.android.BuildProgressEvent
import crow.build.android.BundletoolToolchain
import crow.build.android.K2BuildCompiler
import crow.build.android.KeystoreManager
import crow.build.android.ManifestDiagnostics
import crow.build.android.PlayBuildArtifact
import crow.build.android.PlayPublishOptions
import crow.build.android.PlayPublisher
import crow.build.android.PlayReleaseNote
import crow.build.android.PlayServiceAccount
import crow.build.android.R8Toolchain
import crow.build.android.ReleasePreflight
import crow.build.android.ReleaseSigningResolver
import crow.build.android.SourceLayout
import crow.build.android.TestRunner
import crow.build.android.clientEnvLookup
import crow.build.android.installFailureHint
import crow.build.android.plural
import crow.build.android.prebuildTemplate
import crow.build.format.KotlinFormatter
import crow.build.headless.HeadlessDeviceProfile
import crow.build.headless.HeadlessSessionManager
import crow.build.headless.HeadlessSessionOptions
import crow.build.headless.HeadlessSessionStatus
import crow.build.headless.HeadlessSessionSummary
import crow.build.headless.PreviewRunner
import crow.build.headless.WorkerJson
import crow.build.headless.RobolectricToolchain
import crow.build.templates.ProjectScaffolder
import crow.build.live.DevAgentClient
import crow.build.live.LoopbackHostValidator
import crow.build.live.Tier2HotReloadOptions
import crow.build.live.Tier2HotReloadService
import crow.build.lsp.CrowLspServer
import crow.build.manifest.CrowManifestEditor
import crow.build.manifest.CrowManifestSchema
import crow.build.manifest.ProjectVersion
import crow.build.mcp.CrowMcpServer
import crow.build.resolve.CrowLock
import crow.build.resolve.MavenResolver
import crow.build.resolve.ResolutionQuery
import crow.build.resolve.ResolvedGraphCache
import crow.codegen.CrowVersion
import crow.codegen.lint.CrowLinter
import crow.codegen.lint.LintFinding
import crow.codegen.lint.LintOptions
import crow.codegen.lint.LintSeverity
import crow.codegen.lint.LintSource
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.DependencySpec
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.toCanonicalJson
import crow.codegen.manifest.toPrettyJson
import crow.live.CompileDiagnostic
import crow.live.HotReloadOutcome
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
    private val cleanedUp = AtomicBoolean(false)
    private val shutdownRemovedInfo = AtomicBoolean(false)
    private val activeRequests = AtomicInteger(0)
    private val inFlightProtocolCalls = AtomicInteger(0)
    private val clientIdCounter = AtomicInteger(0)
    /** Monotonic clock source (injectable for deterministic idle-exit tests). */
    internal var clockNanos: () -> Long = System::nanoTime
    /** Active memory profile (injectable for deterministic small-machine tests). */
    internal var memoryProfile: ResolvedMemoryProfile = MemoryProfile.current()
    /**
     * Hook invoked before forking a heavy JVM (test/preview/R8/bundletool) or exiting on idle so
     * running headless sessions are checkpointed and stopped first.
     */
    internal var onCheckpointHeadlessSessions: () -> Unit = {}
    /** Hook reporting whether any headless session is actively executing a command right now. */
    internal var hasActiveHeadlessWork: () -> Boolean = { false }
    /** Number of currently open client sockets (used by tests to wait for EOF cleanup deterministically). */
    internal fun activeClientCount(): Int = activeClients.size
    private val lastActivityNanos = AtomicLong(System.nanoTime())
    private val startedAtMs = System.currentTimeMillis()
    private val startedAtIso = Instant.ofEpochMilli(startedAtMs).toString()
    private val heavyJobLock = ReentrantLock()

    private fun touchActivity() {
        lastActivityNanos.set(clockNanos())
    }

    internal fun <T> withHeavyJob(forksJvm: Boolean, block: () -> T): T {
        if (!memoryProfile.isSmall) {
            return block()
        }
        heavyJobLock.lock()
        try {
            if (forksJvm) {
                try {
                    onCheckpointHeadlessSessions()
                } catch (_: Throwable) {
                    // Best-effort checkpoint before forking a heavy JVM.
                }
            }
            return block()
        } finally {
            heavyJobLock.unlock()
            System.gc()
        }
    }

    private class DevSessionEntry(
        val port: Int,
        val host: String,
        val projectDir: File,
        val device: String?,
        val startedAt: String,
        val startedAtMs: Long,
        val closeable: AutoCloseable,
    ) : AutoCloseable by closeable

    private class ProtocolSessionEntry(
        val id: String,
        val kind: String,
        val projectDir: File,
        val startedAt: String,
        val startedAtMs: Long,
        val closeable: AutoCloseable,
        @Volatile var notifyIdle: (() -> Unit)? = null,
    ) : AutoCloseable by closeable

    private sealed class PendingProtocolSession(val entry: ProtocolSessionEntry) {
        class Lsp(entry: ProtocolSessionEntry, val server: CrowLspServer) :
            PendingProtocolSession(entry)

        class Mcp(entry: ProtocolSessionEntry, val server: CrowMcpServer) :
            PendingProtocolSession(entry)
    }

    private class RefCountedLock {
        val lock = ReentrantLock()
        var refs: Int = 0
    }

    private val devSessions = ConcurrentHashMap<Int, DevSessionEntry>()
    private val protocolSessions = ConcurrentHashMap<String, ProtocolSessionEntry>()
    private val protocolSessionSeq = AtomicLong(0L)
    private val activeClients = ConcurrentHashMap.newKeySet<SocketChannel>()
    private val activeJobs = ConcurrentHashMap<String, ActiveBuildJob>()
    private val autoJobSeq = AtomicLong(0L)
    private val projectLocks = ConcurrentHashMap<String, RefCountedLock>()
    private val k2Compiler = K2BuildCompiler()
    private val resolvedGraphCache = ResolvedGraphCache()
    private val androidPipeline =
        AndroidBuildPipeline(k2Compiler).apply { graphCache = resolvedGraphCache }
    private val testRunner = TestRunner(k2Compiler).apply { graphCache = resolvedGraphCache }
    private val previewRunner = PreviewRunner(k2Compiler).apply { graphCache = resolvedGraphCache }
    internal val headlessSessionManager =
        HeadlessSessionManager(k2Compiler).apply { graphCache = resolvedGraphCache }
    private val hotReloadService =
        Tier2HotReloadService().apply { graphCache = resolvedGraphCache }

    init {
        onCheckpointHeadlessSessions = { headlessSessionManager.checkpointAll() }
    }

    /**
     * Upper bound on concurrent client handler threads (`DS-36`). Excess connections are rejected
     * cleanly by closing the socket so a flood of clients cannot exhaust JVM threads.
     */
    internal var maxConcurrentClients: Int = DEFAULT_MAX_CONCURRENT_CLIENTS

    /** Current number of live per-project locks (exposed for DS-36 eviction tests). */
    internal fun activeProjectLockCount(): Int = projectLocks.size

    /** Current number of attached LSP/MCP protocol sessions (exposed for DS-35 tests). */
    internal fun activeProtocolSessionCount(): Int = protocolSessions.size

    /** Internal test seams for `live/dev` session tests (null in production). */
    internal var devRunOnDeviceWithOptionsOverride:
        ((
            projectDir: File,
            release: Boolean,
            device: String?,
            flavor: String?,
            versionCodeOverride: Int?,
            versionNameOverride: String?,
            env: Map<String, String>?,
            emitProgress: (BuildProgressEvent) -> Unit,
        ) -> ConfigNode.ObjectNode)? =
        null
    internal var devRunOnDeviceOverride:
        ((
            projectDir: File,
            release: Boolean,
            device: String?,
            emitProgress: (BuildProgressEvent) -> Unit,
        ) -> ConfigNode.ObjectNode)? =
        null

    internal var devForwardToAgentOverride:
        ((port: Int, applicationId: String, serial: String?) -> AdbCommandResult)? =
        null

    internal var devWarmUpOverride:
        ((projectDir: File, options: Tier2HotReloadOptions) -> Boolean)? =
        null

    internal var devReloadOverride:
        ((projectDir: File, options: Tier2HotReloadOptions) -> HotReloadOutcome)? =
        null

    internal var devConfigSettleMs: Long = SourceWatcher.DEFAULT_CONFIG_SETTLE_MS

    @Volatile private var serverChannel: ServerSocketChannel? = null

    @Volatile private var idleScheduler: ScheduledExecutorService? = null

    @Volatile private var handshakeScheduler: ScheduledExecutorService? = null

    @Volatile private var clientExecutor: ThreadPoolExecutor? = null

    private class InvalidParamsException(message: String) : RuntimeException(message)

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
        cleanedUp.set(false)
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
                            inFlightProtocolCalls.get() == 0 &&
                            devSessions.isEmpty() &&
                            !hasActiveHeadlessWork() &&
                            idleMs >= config.idleTimeoutMs
                    } else {
                        activeRequests.get() == 0 &&
                            inFlightProtocolCalls.get() == 0 &&
                            devSessions.isEmpty() &&
                            protocolSessions.isEmpty() &&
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
        for (entry in protocolSessions.values) {
            try {
                entry.notifyIdle?.invoke()
            } catch (_: Throwable) {
                // Best-effort idle notification so proxies park cleanly.
            }
        }
        if (protocolSessions.isNotEmpty()) {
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
                            pendingSession?.let { cleanupProtocolSession(it.entry) }
                            pendingSession = null
                            throw t
                        } finally {
                            activeRequests.decrementAndGet()
                            touchActivity()
                        }
                        val attached = pendingSession
                        if (attached != null) {
                            serveProtocolSession(channel, ::send, attached)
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

        fun emitProgress(ev: BuildProgressEvent) {
            if (streamId == 0 || BuildCancellation.isCancelled()) return
            val paramsMap =
                linkedMapOf<String, ConfigNode>(
                    "message" to ConfigNode.StringNode(ev.message),
                    "percent" to ConfigNode.IntNode(ev.percent.toLong()),
                    "phase" to ConfigNode.StringNode(ev.phase),
                    "status" to ConfigNode.StringNode(ev.status),
                )
            ev.durationMs?.let { paramsMap["durationMs"] = ConfigNode.IntNode(it) }
            ev.count?.let { paramsMap["count"] = ConfigNode.IntNode(it.toLong()) }
            if (ev.subStep) {
                paramsMap["subStep"] = ConfigNode.BoolNode(true)
            }
            ev.done?.let { paramsMap["done"] = ConfigNode.IntNode(it) }
            ev.total?.let { paramsMap["total"] = ConfigNode.IntNode(it) }
            ev.bytesDone?.let { paramsMap["bytesDone"] = ConfigNode.IntNode(it) }
            ev.bytesTotal?.let { paramsMap["bytesTotal"] = ConfigNode.IntNode(it) }
            ev.item?.let { paramsMap["item"] = ConfigNode.StringNode(it) }
            ev.unit?.let { paramsMap["unit"] = ConfigNode.StringNode(it) }
            ev.label?.let { paramsMap["label"] = ConfigNode.StringNode(it) }
            sendNotification(sendFrame, streamId, "build/progress", paramsMap)
        }

        val verboseClient = boolParam(params, "verbose") == true

        /**
         * Verbose-only daemon log line (`daemon/log`), shown by `crow` when `-v/--verbose` is set.
         */
        fun emitDaemonLog(line: String) {
            if (streamId == 0 || !verboseClient || BuildCancellation.isCancelled()) return
            sendNotification(
                sendFrame,
                streamId,
                "daemon/log",
                linkedMapOf(
                    "line" to ConfigNode.StringNode(line),
                    "stream" to ConfigNode.StringNode("stderr"),
                    "verbose" to ConfigNode.BoolNode(true),
                ),
            )
        }

        /**
         * A line for the client's terminal (stderr when [stderr]), as a `live/log` notification.
         */
        fun emitLog(line: String, stderr: Boolean) {
            if (streamId == 0 || BuildCancellation.isCancelled()) return
            sendNotification(
                sendFrame,
                streamId,
                "live/log",
                linkedMapOf(
                    "line" to ConfigNode.StringNode(line),
                    "stream" to ConfigNode.StringNode(if (stderr) "stderr" else "stdout"),
                ),
            )
        }

        /**
         * A structured dev-session event (`live/event`) rendered directly as NDJSON when `crow dev
         * --json` is active.
         */
        fun emitEvent(payload: LinkedHashMap<String, ConfigNode>) {
            if (streamId == 0 || BuildCancellation.isCancelled()) return
            sendNotification(sendFrame, streamId, "live/event", payload)
        }

        /**
         * Proves the client is still there: throws once it has gone (a `crow dev` stopped with
         * Ctrl-C).
         */
        fun heartbeat() {
            if (streamId == 0) throw java.io.IOException("no stream to the client")
            sendNotification(sendFrame, streamId, "live/heartbeat", linkedMapOf())
        }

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
                            val lspCount = protocolSessions.values.count { it.kind == "lsp" }
                            val mcpCount = protocolSessions.values.count { it.kind == "mcp" }
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "activeJobs" to ConfigNode.IntNode(activeJobs.size.toLong()),
                                    "activeLspSessions" to ConfigNode.IntNode(lspCount.toLong()),
                                    "activeMcpSessions" to ConfigNode.IntNode(mcpCount.toLong()),
                                    "activeRequests" to
                                        ConfigNode.IntNode(activeRequests.get().toLong()),
                                    "activeSessions" to
                                        ConfigNode.IntNode(devSessions.size.toLong()),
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
                            // command
                            // never races into a dying daemon socket during the 40ms flush window.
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
                        "build/schema" -> {
                            // People read it, so pretty-print; with --json the schema goes in once,
                            // as an object (not also as an escaped string).
                            val schemaNode =
                                JsoncParser.parseObject(
                                    CrowManifestSchema.exportJsonSchema(),
                                    "crow.v1.schema.json",
                                )
                            val pretty = schemaNode.toPrettyJson() + "\n"
                            val json = boolParam(params, "json") ?: false
                            val cwd =
                                strParam(params, "cwd")?.let(::File)
                                    ?: strParam(params, "projectDir")?.let(::File)
                                    ?: File(".")
                            val outPath = strParam(params, "out")
                            val entries =
                                linkedMapOf<String, ConfigNode>(
                                    "exitCode" to ConfigNode.IntNode(0L),
                                    "ok" to ConfigNode.BoolNode(true),
                                )
                            if (!outPath.isNullOrBlank()) {
                                val outFile = resolvePath(cwd, outPath)
                                outFile.parentFile?.mkdirs()
                                outFile.writeText(pretty)
                                entries["out"] = ConfigNode.StringNode(outFile.absolutePath)
                                entries["output"] =
                                    ConfigNode.StringNode(
                                        "Wrote the crow.jsonc JSON Schema to ${outFile.absolutePath}"
                                    )
                            } else if (json) {
                                entries["schema"] = schemaNode
                            } else {
                                entries["output"] = ConfigNode.StringNode(pretty.trimEnd())
                            }
                            ConfigNode.ObjectNode(entries)
                        }
                        "project/version" -> {
                            val projectDir = File(strParam(params, "projectDir") ?: ".")
                            projectVersionNode(ProjectVersion.status(projectDir))
                        }
                        "project/update-version" -> {
                            val projectDir = File(strParam(params, "projectDir") ?: ".")
                            val status =
                                withProjectLock(projectDir) { ProjectVersion.update(projectDir) }
                            emitDaemonLog(
                                "daemon pid=${ProcessHandle.current().pid()} project/update-version " +
                                    "project=${projectDir.absolutePath} changes=${status.changes.size}"
                            )
                            projectVersionNode(status)
                        }
                        "project/model" -> {
                            val projectDir = File(strParam(params, "projectDir") ?: ".")
                            val loaded = ManifestLoader.load(projectDir)
                            val m = loaded.manifest
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "applicationId" to
                                        ConfigNode.StringNode(m.resolvedApplicationId),
                                    "crowVersion" to ConfigNode.StringNode(m.crow.version),
                                    "kotlinVersion" to ConfigNode.StringNode(m.crow.kotlinVersion),
                                    "manifestFile" to
                                        ConfigNode.StringNode(loaded.file.absolutePath),
                                    "manifestHash" to ConfigNode.StringNode(m.manifestHash()),
                                    "name" to ConfigNode.StringNode(m.name),
                                    "ok" to ConfigNode.BoolNode(true),
                                    "package" to ConfigNode.StringNode(m.packageName),
                                    "routesEnabled" to
                                        ConfigNode.BoolNode(m.routes.enabled || m.crow.routes),
                                    "targets" to
                                        ConfigNode.ArrayNode(
                                            m.targets.map { ConfigNode.StringNode(it.id) }
                                        ),
                                    "version" to ConfigNode.StringNode(m.version),
                                )
                            )
                        }
                        "build/android",
                        "build/apk" -> {
                            val projectDir = File(strParam(params, "projectDir") ?: ".")
                            val release = boolParam(params, "release") ?: false
                            val explicitMinify = boolParam(params, "minify")
                            val noMinify = boolParam(params, "noMinify") ?: false
                            if (explicitMinify == true && noMinify) {
                                throw InvalidParamsException(
                                    "Cannot combine 'minify: true' with 'noMinify: true'"
                                )
                            }
                            val minify = if (noMinify) false else (explicitMinify ?: release)
                            val bundle = boolParam(params, "bundle") ?: false
                            val apks = boolParam(params, "apks") ?: false
                            val locked = boolParam(params, "locked") ?: false
                            val flavor = strParam(params, "flavor")?.takeIf { it.isNotBlank() }
                            val versionCodeOverride =
                                optionalPositiveIntParam(params, "versionCode")
                            val versionNameOverride =
                                strParam(params, "versionName")?.takeIf { it.isNotBlank() }
                            val clientEnv = envParam(params)
                            val sdkDir = strParam(params, "androidSdkDir")?.let(::File)
                            val outPath = strParam(params, "out")?.takeIf { it.isNotBlank() }
                            val cwd = strParam(params, "cwd")?.let(::File) ?: projectDir
                            val outDest: File? = outPath?.let { raw ->
                                val dest = resolvePath(cwd, raw).normalize()
                                if (dest.isDirectory) {
                                    throw InvalidParamsException(
                                        "Output path '--out' is a directory, expected a file path: ${dest.absolutePath}"
                                    )
                                }
                                dest
                            }
                            emitDaemonLog(
                                "daemon pid=${ProcessHandle.current().pid()} build/android project=${projectDir.absolutePath} variant=${if (release) "release" else "debug"}"
                            )
                            val res =
                                withHeavyJob(forksJvm = release || bundle || apks) {
                                    withProjectLock(projectDir) {
                                        androidPipeline.build(
                                            projectDir = projectDir,
                                            options =
                                                AndroidBuildOptions(
                                                    release = release,
                                                    minify = minify,
                                                    locked = locked,
                                                    androidSdkDir = sdkDir,
                                                    cacheDir = File(config.crowHome, "cache"),
                                                    flavor = flavor,
                                                    versionCodeOverride = versionCodeOverride,
                                                    versionNameOverride = versionNameOverride,
                                                    env = clientEnv,
                                                    bundle = bundle,
                                                    apks = apks,
                                                ),
                                            onProgress = ::emitProgress,
                                        )
                                    }
                                }
                            writeProjectDaemonLog(
                                resolveProjectLogName(projectDir),
                                "build/android (${if (release) "release" else "debug"}${if (bundle) " bundle" else ""}): ${if (res.ok) if (res.upToDate) "up-to-date" else "ok" else "failed"} (${res.durationMs} ms)",
                            )
                            val primaryArtifact: File? = res.aabFile ?: res.apkFile
                            val finalArtifact: File? =
                                if (res.ok && primaryArtifact != null && outDest != null) {
                                    outDest.parentFile?.mkdirs()
                                    if (outDest.canonicalFile != primaryArtifact.canonicalFile) {
                                        Files.copy(
                                            primaryArtifact.toPath(),
                                            outDest.toPath(),
                                            StandardCopyOption.REPLACE_EXISTING,
                                        )
                                    }
                                    outDest
                                } else {
                                    primaryArtifact
                                }
                            val finalApk: File? = if (res.aabFile == null) finalArtifact else null
                            val finalAab: File? = if (res.aabFile != null) finalArtifact else null
                            val apkSizeBytes = finalArtifact?.takeIf { it.isFile }?.length()
                            val buildEntries =
                                linkedMapOf<String, ConfigNode>(
                                    "aabPath" to
                                        (finalAab?.absolutePath?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "apksPath" to
                                        (res.apksFile?.absolutePath?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "apkName" to
                                        (finalArtifact?.name?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "apkPath" to
                                        (finalApk?.absolutePath?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "apkSizeBytes" to
                                        (apkSizeBytes?.let(ConfigNode::IntNode)
                                            ?: ConfigNode.NullNode()),
                                    "applicationId" to ConfigNode.StringNode(res.applicationId),
                                    "diagnostics" to diagnosticsArrayNode(res.diagnostics),
                                    "durationMs" to ConfigNode.IntNode(res.durationMs),
                                    "exitCode" to ConfigNode.IntNode(if (res.ok) 0L else 1L),
                                    "launchActivity" to
                                        (res.launchActivity?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "mappingPath" to
                                        (res.mappingFile?.absolutePath?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "ok" to ConfigNode.BoolNode(res.ok),
                                    "output" to
                                        ConfigNode.StringNode(
                                            if (res.ok) {
                                                if (finalAab != null) {
                                                    val apksNote =
                                                        res.apksFile?.let { "\nBuilt universal APKS: ${it.absolutePath}" }.orEmpty()
                                                    if (res.upToDate) {
                                                        "Android App Bundle is up to date: ${finalAab.absolutePath} (${res.durationMs} ms)$apksNote"
                                                    } else {
                                                        "Built Android App Bundle: ${finalAab.absolutePath} (${res.durationMs} ms)$apksNote"
                                                    }
                                                } else if (res.upToDate) {
                                                    "Android APK is up to date: ${finalApk?.absolutePath} (${res.durationMs} ms)"
                                                } else {
                                                    "Built Android APK: ${finalApk?.absolutePath} (${res.durationMs} ms)"
                                                }
                                            } else {
                                                res.errorMessage ?: "Android build failed"
                                            }
                                        ),
                                    "upToDate" to ConfigNode.BoolNode(res.upToDate),
                                )
                            if (!res.ok) {
                                val err =
                                    DaemonErrorEnvelope.classifyBuildFailure(
                                        res.errorMessage ?: "Android build failed",
                                        res.diagnostics.isNotEmpty(),
                                        fallbackKind = "build_failed",
                                        diagnostics = res.diagnostics,
                                    )
                                buildEntries["error"] =
                                    DaemonErrorEnvelope.errorNode(
                                        err.kind,
                                        err.message,
                                        err.help,
                                        err.docs,
                                    )
                            }
                            ConfigNode.ObjectNode(buildEntries)
                        }
                        "build/test" -> {
                            val projectDir = File(strParam(params, "projectDir") ?: ".")
                            val filter = strParam(params, "filter")
                            val locked = boolParam(params, "locked") ?: false
                            val sdkDir = strParam(params, "androidSdkDir")?.let(::File)
                            val clientEnv = envParam(params)
                            emitDaemonLog(
                                "daemon pid=${ProcessHandle.current().pid()} build/test project=${projectDir.absolutePath}" +
                                    (filter?.let { " filter=$it" }.orEmpty())
                            )
                            val res =
                                withHeavyJob(forksJvm = true) {
                                    withProjectLock(projectDir) {
                                        testRunner.run(
                                            projectDir = projectDir,
                                            options =
                                                TestRunner.Options(
                                                    filter = filter,
                                                    locked = locked,
                                                    androidSdkDir = sdkDir,
                                                    cacheDir = File(config.crowHome, "cache"),
                                                    env = clientEnv,
                                                ),
                                            onProgress = ::emitProgress,
                                        )
                                    }
                                }
                            writeProjectDaemonLog(
                                resolveProjectLogName(projectDir),
                                "build/test: ${if (res.ok) "ok" else "failed"} (${res.passed}/${res.passed + res.failed}, ${res.durationMs} ms)",
                            )
                            val testOutput =
                                if (res.ok) {
                                    "Tests passed: ${res.passed}/${res.passed + res.failed}" +
                                        (if (res.skipped > 0) " (${res.skipped} skipped)" else "") +
                                        " (${res.durationMs} ms)"
                                } else {
                                    res.errorMessage
                                        ?: "Tests failed: ${res.failed} failed, ${res.passed} passed"
                                }
                            val testEntries =
                                linkedMapOf<String, ConfigNode>(
                                    "cases" to
                                        ConfigNode.ArrayNode(
                                            res.cases.map { c ->
                                                ConfigNode.ObjectNode(
                                                    linkedMapOf(
                                                        "className" to
                                                            ConfigNode.StringNode(c.className),
                                                        "durationMs" to
                                                            ConfigNode.IntNode(c.durationMs),
                                                        "failureLocation" to
                                                            (c.failureLocation?.let(
                                                                ConfigNode::StringNode
                                                            ) ?: ConfigNode.NullNode()),
                                                        "failureMessage" to
                                                            (c.failureMessage?.let(
                                                                ConfigNode::StringNode
                                                            ) ?: ConfigNode.NullNode()),
                                                        "methodName" to
                                                            ConfigNode.StringNode(c.methodName),
                                                        "passed" to ConfigNode.BoolNode(c.passed),
                                                        "skipped" to ConfigNode.BoolNode(c.skipped),
                                                    )
                                                )
                                            }
                                        ),
                                    "diagnostics" to diagnosticsArrayNode(res.diagnostics),
                                    "durationMs" to ConfigNode.IntNode(res.durationMs),
                                    "exitCode" to ConfigNode.IntNode(if (res.ok) 0L else 1L),
                                    "failed" to ConfigNode.IntNode(res.failed.toLong()),
                                    "ok" to ConfigNode.BoolNode(res.ok),
                                    "output" to ConfigNode.StringNode(testOutput),
                                    "passed" to ConfigNode.IntNode(res.passed.toLong()),
                                    "skipped" to ConfigNode.IntNode(res.skipped.toLong()),
                                )
                            if (!res.ok) {
                                val err =
                                    DaemonErrorEnvelope.classifyBuildFailure(
                                        testOutput,
                                        res.diagnostics.isNotEmpty(),
                                        fallbackKind = "test_failed",
                                        diagnostics = res.diagnostics,
                                    )
                                testEntries["error"] =
                                    DaemonErrorEnvelope.errorNode(
                                        err.kind,
                                        err.message,
                                        err.help,
                                        err.docs,
                                    )
                            }
                            ConfigNode.ObjectNode(testEntries)
                        }
                        "build/preview" -> {
                            val projectDir = File(strParam(params, "projectDir") ?: ".")
                            val cwd = strParam(params, "cwd")?.let(::File) ?: projectDir
                            val rawOutDir =
                                strParam(params, "outDir")?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: throw InvalidParamsException(
                                        "Missing required 'outDir' parameter for 'build/preview'"
                                    )
                            val outDir = resolvePath(cwd, rawOutDir).normalize()
                            if (outDir.isFile) {
                                throw InvalidParamsException(
                                    "Output path '--out' is a regular file, expected a directory: ${outDir.absolutePath}"
                                )
                            }
                            val filter = strParam(params, "filter")
                            val density =
                                doubleParam(params, "density")?.toFloat()
                                    ?: PreviewRunner.DEFAULT_DENSITY
                            if (!density.isFinite() || density <= 0f) {
                                throw InvalidParamsException(
                                    "Invalid 'density' parameter '$density' (expected a positive number)"
                                )
                            }
                            val dumpTree = boolParam(params, "dump") ?: false
                            val locked = boolParam(params, "locked") ?: false
                            val sdkDir = strParam(params, "androidSdkDir")?.let(::File)
                            val clientEnv = envParam(params)
                            emitDaemonLog(
                                "daemon pid=${ProcessHandle.current().pid()} build/preview project=${projectDir.absolutePath} outDir=${outDir.absolutePath}" +
                                    (filter?.let { " filter=$it" }.orEmpty())
                            )
                            val res =
                                withHeavyJob(forksJvm = true) {
                                    withProjectLock(projectDir) {
                                        previewRunner.run(
                                            projectDir = projectDir,
                                            options =
                                                PreviewRunner.Options(
                                                    outDir = outDir,
                                                    filter = filter,
                                                    density = density,
                                                    dumpTree = dumpTree,
                                                    locked = locked,
                                                    androidSdkDir = sdkDir,
                                                    cacheDir = File(config.crowHome, "cache"),
                                                    env = clientEnv,
                                                ),
                                            onProgress = ::emitProgress,
                                        )
                                    }
                                }
                            writeProjectDaemonLog(
                                resolveProjectLogName(projectDir),
                                "build/preview: ${if (res.ok) "ok" else "failed"} (${res.previews.size} preview(s), ${res.durationMs} ms)",
                            )
                            val previewOutput =
                                if (res.ok) {
                                    "Rendered ${res.previews.size} ${plural(res.previews.size, "preview", "previews")} to ${res.outDir} (${res.durationMs} ms)"
                                } else {
                                    res.errorMessage ?: "Preview rendering failed"
                                }
                            val base = res.toJsonNode().entries
                            val previewEntries =
                                linkedMapOf<String, ConfigNode>().apply {
                                    putAll(base)
                                    put("diagnostics", diagnosticsArrayNode(res.diagnostics))
                                    put("exitCode", ConfigNode.IntNode(if (res.ok) 0L else 1L))
                                    put("output", ConfigNode.StringNode(previewOutput))
                                }
                            if (!res.ok) {
                                val err =
                                    DaemonErrorEnvelope.classifyBuildFailure(
                                        previewOutput,
                                        res.diagnostics.isNotEmpty(),
                                        fallbackKind = "preview_failed",
                                        diagnostics = res.diagnostics,
                                    )
                                previewEntries["error"] =
                                    DaemonErrorEnvelope.errorNode(
                                        err.kind,
                                        err.message,
                                        err.help,
                                        err.docs,
                                    )
                            }
                            ConfigNode.ObjectNode(previewEntries)
                        }
                        "build/diagnostics" -> {
                            val projectDir = File(strParam(params, "projectDir") ?: ".")
                            val res =
                                withProjectLock(projectDir) {
                                    androidPipeline.checkDiagnostics(
                                        projectDir = projectDir,
                                        options =
                                            AndroidBuildOptions(
                                                cacheDir = File(config.crowHome, "cache")
                                            ),
                                    )
                                }
                            val diagEntries =
                                linkedMapOf<String, ConfigNode>(
                                    "diagnostics" to diagnosticsArrayNode(res.diagnostics),
                                    "durationMs" to ConfigNode.IntNode(res.durationMs),
                                    "exitCode" to ConfigNode.IntNode(if (res.ok) 0L else 1L),
                                    "ok" to ConfigNode.BoolNode(res.ok),
                                )
                            if (!res.ok) {
                                val err =
                                    DaemonErrorEnvelope.classifyBuildFailure(
                                        res.errorMessage ?: "Diagnostics reported errors",
                                        res.diagnostics.isNotEmpty(),
                                        fallbackKind = "diagnostics_failed",
                                        diagnostics = res.diagnostics,
                                    )
                                diagEntries["error"] =
                                    DaemonErrorEnvelope.errorNode(
                                        err.kind,
                                        err.message,
                                        err.help,
                                        err.docs,
                                    )
                            }
                            ConfigNode.ObjectNode(diagEntries)
                        }
                        "build/run" -> {
                            val projectDir = File(strParam(params, "projectDir") ?: ".")
                            val release = boolParam(params, "release") ?: false
                            val device = requireValidDeviceSerial(params)
                            val flavor = strParam(params, "flavor")?.takeIf { it.isNotBlank() }
                            val versionCodeOverride =
                                optionalPositiveIntParam(params, "versionCode")
                            val versionNameOverride =
                                strParam(params, "versionName")?.takeIf { it.isNotBlank() }
                            val clientEnv = envParam(params)
                            emitDaemonLog(
                                "daemon pid=${ProcessHandle.current().pid()} build/run project=${projectDir.absolutePath} device=${device ?: "auto"} flavor=${flavor ?: "default"}"
                            )
                            runOnDevice(
                                projectDir = projectDir,
                                release = release,
                                device = device,
                                emitProgress = ::emitProgress,
                                flavor = flavor,
                                versionCodeOverride = versionCodeOverride,
                                versionNameOverride = versionNameOverride,
                                env = clientEnv,
                            )
                        }
                        "build/add" -> {
                            val projectDir = File(strParam(params, "projectDir") ?: ".")
                            val dep =
                                strParam(params, "dependency")
                                    ?: strParam(params, "coordinate")
                                    ?: return rpcError(
                                        idNode,
                                        -32602,
                                        "Missing 'dependency' parameter",
                                    )
                            val ver = strParam(params, "version")
                            val test = boolParam(params, "test") ?: false
                            emitDaemonLog(
                                "daemon pid=${ProcessHandle.current().pid()} build/add project=${projectDir.absolutePath} dep=$dep"
                            )
                            val addStartNs = System.nanoTime()
                            var lockNote: String? = null
                            val (manifestFile, added) =
                                try {
                                    withProjectLock(projectDir) {
                                        val mf =
                                            ManifestLoader.findManifestFile(projectDir)
                                                ?: throw IllegalStateException(
                                                    "No crow.jsonc or crow.toml in ${projectDir.canonicalPath}"
                                                )
                                        emitProgress(
                                            BuildProgressEvent(
                                                phase = "add",
                                                message = "Adding $dep",
                                                percent = 50,
                                                status = BuildProgressEvent.STATUS_RUNNING,
                                            )
                                        )
                                        val spec =
                                            if (
                                                ver.isNullOrBlank() ||
                                                    ver.equals("bom", ignoreCase = true)
                                            ) {
                                                DependencySpec.Bom()
                                            } else {
                                                DependencySpec.Version(ver)
                                            }
                                        val before = mf.readText()
                                        val added =
                                            CrowManifestEditor.addDependency(
                                                mf,
                                                dep,
                                                spec,
                                                test = test,
                                            )
                                        // 1. The new dependency alone (with what it pulls in): if
                                        // it
                                        //    can't be found, nothing changes. This needs only the
                                        // new
                                        //    artifact's repositories, not the whole app graph.
                                        val canonicalDir = projectDir.canonicalFile
                                        val resolver =
                                            MavenResolver(cacheDir = File(config.crowHome, "cache"))
                                        val manifest =
                                            try {
                                                val m = ManifestLoader.loadFile(mf).manifest
                                                val addedSpec =
                                                    (if (test) m.testDependencies
                                                        else m.dependencies)
                                                        .getValue(added)
                                                val checkStartNs = System.nanoTime()
                                                emitProgress(
                                                    BuildProgressEvent(
                                                        phase = "resolve",
                                                        message = "Resolving $added",
                                                        percent = 70,
                                                        status = BuildProgressEvent.STATUS_RUNNING,
                                                    )
                                                )
                                                val alone =
                                                    resolver.resolve(
                                                        projectDir = canonicalDir,
                                                        manifest =
                                                            m.copy(
                                                                dependencies = emptyMap(),
                                                                testDependencies = emptyMap(),
                                                            ),
                                                        query = ResolutionQuery.AndroidRuntime,
                                                        extraDependencies =
                                                            mapOf(added to addedSpec),
                                                        onResolveProgress = { prog ->
                                                            emitProgress(
                                                                prog.toBuildProgressEvent(
                                                                    "resolve",
                                                                    75,
                                                                )
                                                            )
                                                        },
                                                    )
                                                val n = alone.artifacts.size
                                                emitProgress(
                                                    BuildProgressEvent(
                                                        phase = "resolve",
                                                        message =
                                                            "Resolved $added ($n ${if (n == 1) "artifact" else "artifacts"})",
                                                        percent = 85,
                                                        status = BuildProgressEvent.STATUS_DONE,
                                                        durationMs =
                                                            (System.nanoTime() - checkStartNs) /
                                                                1_000_000L,
                                                        count = n,
                                                    )
                                                )
                                                m
                                            } catch (t: Throwable) {
                                                CrowManifestEditor.writeTextAtomically(mf, before)
                                                if (t is BuildCancelledException) throw t
                                                throw IllegalStateException(
                                                    "Could not add $added: ${t.message ?: t::class.simpleName}. " +
                                                        "${mf.name} is unchanged.",
                                                    t,
                                                )
                                            }
                                        // 2. crow.lock pins both runtime and test graphs, so
                                        //    refresh the affected variant from the whole graph. If
                                        //    that can't resolve right now (offline, a repository
                                        //    down), the add stands and the next build or test
                                        //    updates the lock.
                                        run {
                                            val lockFile = File(canonicalDir, CrowLock.FILENAME)
                                            val query =
                                                if (test) ResolutionQuery.AndroidTest
                                                else ResolutionQuery.AndroidRuntime
                                            val extra =
                                                if (test) manifest.testDependencies else emptyMap()
                                            lockNote =
                                                try {
                                                    resolver
                                                        .resolve(
                                                            projectDir = canonicalDir,
                                                            manifest = manifest,
                                                            query = query,
                                                            extraDependencies = extra,
                                                            existingLock =
                                                                CrowLock.readOrNull(lockFile),
                                                        )
                                                        .lock
                                                        .writeTo(lockFile)
                                                    "updated ${CrowLock.FILENAME}"
                                                } catch (e: BuildCancelledException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    "${CrowLock.FILENAME} updates on the next ${if (test) "test" else "build"} " +
                                                        "(couldn't resolve the whole graph now: ${e.message})"
                                                }
                                        }
                                        mf to added
                                    }
                                } catch (t: Throwable) {
                                    val elapsedMs = (System.nanoTime() - addStartNs) / 1_000_000L
                                    val manifestDiags =
                                        ManifestDiagnostics.fromThrowable(t, projectDir)
                                    if (manifestDiags.isNotEmpty()) {
                                        emitProgress(
                                            BuildProgressEvent(
                                                phase = "add",
                                                message = "Adding $dep",
                                                percent = 50,
                                                status = BuildProgressEvent.STATUS_FAILED,
                                                durationMs = elapsedMs,
                                            )
                                        )
                                        return rpcSuccess(
                                            idNode,
                                            manifestFailureResult(t, manifestDiags, elapsedMs),
                                        )
                                    }
                                    throw t
                                }
                            val addMs = (System.nanoTime() - addStartNs) / 1_000_000L
                            emitProgress(
                                BuildProgressEvent(
                                    phase = "add",
                                    message = "Updated ${manifestFile.name}",
                                    percent = 100,
                                    status = BuildProgressEvent.STATUS_DONE,
                                    durationMs = addMs,
                                    count = 1,
                                )
                            )
                            val targetDesc =
                                if (test) "testDependencies in ${manifestFile.name}"
                                else manifestFile.name
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "coordinate" to ConfigNode.StringNode(added),
                                    "durationMs" to ConfigNode.IntNode(addMs),
                                    "exitCode" to ConfigNode.IntNode(0L),
                                    "manifestFile" to
                                        ConfigNode.StringNode(manifestFile.absolutePath),
                                    "ok" to ConfigNode.BoolNode(true),
                                    "lock" to
                                        (lockNote?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "output" to
                                        ConfigNode.StringNode(
                                            "Added $added to $targetDesc" +
                                                (lockNote?.let { "; $it" } ?: "")
                                        ),
                                    "test" to ConfigNode.BoolNode(test),
                                )
                            )
                        }
                        "build/new" -> {
                            val scaffolder =
                                config.projectScaffolder
                                    ?: return rpcError(
                                        idNode,
                                        -32601,
                                        "Project scaffolder not registered in this daemon instance",
                                    )
                            val projName = strParam(params, "name")?.trim().orEmpty()
                            emitDaemonLog(
                                "daemon pid=${ProcessHandle.current().pid()} build/new name=$projName"
                            )
                            val newStartNs = System.nanoTime()
                            emitProgress(
                                BuildProgressEvent(
                                    phase = "scaffold",
                                    message =
                                        if (projName.isNotEmpty()) "Creating project '$projName'"
                                        else "Creating project",
                                    percent = 50,
                                    status = BuildProgressEvent.STATUS_RUNNING,
                                )
                            )
                            val scaffoldResult =
                                try {
                                    scaffolder(params)
                                } catch (e: IllegalArgumentException) {
                                    val elapsedMs = (System.nanoTime() - newStartNs) / 1_000_000L
                                    emitProgress(
                                        BuildProgressEvent(
                                            phase = "scaffold",
                                            message = "Creating project",
                                            percent = 50,
                                            status = BuildProgressEvent.STATUS_FAILED,
                                            durationMs = elapsedMs,
                                        )
                                    )
                                    throw InvalidParamsException(
                                        e.message ?: "Invalid 'build/new' parameters"
                                    )
                                }
                            val newMs = (System.nanoTime() - newStartNs) / 1_000_000L
                            val fileCount =
                                (scaffoldResult.entries["createdFiles"] as? ConfigNode.ArrayNode)
                                    ?.elements
                                    ?.size
                            val settledMsg =
                                if (fileCount != null) {
                                    "Created $fileCount ${plural(fileCount, "file", "files")}"
                                } else {
                                    "Created project"
                                }
                            emitProgress(
                                BuildProgressEvent(
                                    phase = "scaffold",
                                    message = settledMsg,
                                    percent = 100,
                                    status = BuildProgressEvent.STATUS_DONE,
                                    durationMs = newMs,
                                    count = fileCount,
                                )
                            )
                            scaffoldResult
                        }
                        "build/format" -> {
                            val fmtStartNs = System.nanoTime()
                            val projectDir =
                                File(strParam(params, "projectDir") ?: ".").canonicalFile
                            val cwd = strParam(params, "cwd")?.let(::File) ?: projectDir
                            val check = boolParam(params, "check") ?: false
                            val paths =
                                (params.entries["paths"] as? ConfigNode.ArrayNode)
                                    ?.elements
                                    ?.mapNotNull { (it as? ConfigNode.StringNode)?.value }
                                    .orEmpty()
                            emitDaemonLog(
                                "daemon pid=${ProcessHandle.current().pid()} build/format project=${projectDir.absolutePath} check=$check"
                            )
                            val manifest =
                                try {
                                    ManifestLoader.findManifestFile(projectDir)?.let {
                                        ManifestLoader.load(projectDir).manifest
                                    }
                                } catch (t: Throwable) {
                                    val elapsedMs = (System.nanoTime() - fmtStartNs) / 1_000_000L
                                    val manifestDiags =
                                        ManifestDiagnostics.fromThrowable(t, projectDir)
                                    if (manifestDiags.isNotEmpty()) {
                                        return rpcSuccess(
                                            idNode,
                                            manifestFailureResult(t, manifestDiags, elapsedMs),
                                        )
                                    }
                                    throw t
                                }
                            // With no paths, `crow format` formats the project, so it needs one.
                            if (paths.isEmpty() && manifest == null) {
                                throw IllegalStateException(
                                    "No crow.jsonc or crow.toml in ${projectDir.path}: crow format formats a Crow project"
                                )
                            }
                            val discoverStartNs = System.nanoTime()
                            val files =
                                try {
                                    KotlinFormatter.targets(projectDir, cwd, paths, manifest)
                                } catch (e: IllegalArgumentException) {
                                    throw InvalidParamsException(e.message ?: "Invalid paths")
                                }
                            if (files.isEmpty()) {
                                throw IllegalStateException(
                                    if (paths.isEmpty())
                                        "No Kotlin files to format in ${projectDir.path}"
                                    else "No Kotlin files in ${paths.joinToString(", ")}"
                                )
                            }
                            val discoverMs = (System.nanoTime() - discoverStartNs) / 1_000_000L
                            emitProgress(
                                BuildProgressEvent(
                                    phase = "discover",
                                    message =
                                        "Found ${files.size} Kotlin ${plural(files.size, "file", "files")}",
                                    percent = 20,
                                    status = BuildProgressEvent.STATUS_DONE,
                                    durationMs = discoverMs,
                                    count = files.size,
                                    subStep = true,
                                )
                            )
                            val stepStartNs = System.nanoTime()
                            val fileNoun = plural(files.size, "file", "files")
                            emitProgress(
                                BuildProgressEvent(
                                    phase = "format",
                                    message =
                                        if (check) "Checking ${files.size} Kotlin $fileNoun"
                                        else "Formatting ${files.size} Kotlin $fileNoun",
                                    percent = 50,
                                    status = BuildProgressEvent.STATUS_RUNNING,
                                    count = files.size,
                                )
                            )
                            val res = KotlinFormatter().format(files, check)
                            val stepMs = (System.nanoTime() - stepStartNs) / 1_000_000L
                            val failed =
                                res.failures.isNotEmpty() || (check && res.changed.isNotEmpty())
                            emitProgress(
                                BuildProgressEvent(
                                    phase = "format",
                                    message =
                                        if (check) "Checked ${files.size} Kotlin $fileNoun"
                                        else "Formatted ${files.size} Kotlin $fileNoun",
                                    percent = 100,
                                    status =
                                        if (failed) BuildProgressEvent.STATUS_FAILED
                                        else BuildProgressEvent.STATUS_DONE,
                                    durationMs = stepMs,
                                    count = files.size,
                                )
                            )
                            fun shown(f: File): String =
                                f.relativeToOrNull(projectDir)?.path ?: f.path
                            val output = buildString {
                                when {
                                    res.changed.isEmpty() ->
                                        append("All ${files.size} file(s) are formatted.")
                                    check ->
                                        append(
                                            "Would reformat ${res.changed.size} of ${files.size} file(s):"
                                        )
                                    else ->
                                        append(
                                            "Reformatted ${res.changed.size} of ${files.size} file(s):"
                                        )
                                }
                                for (f in res.changed) append("\n  ").append(shown(f))
                                if (res.failures.isNotEmpty()) {
                                    append("\nktfmt couldn't read:")
                                    for (line in res.failures) append("\n  ").append(line)
                                }
                            }
                            val totalFmtMs = (System.nanoTime() - fmtStartNs) / 1_000_000L
                            val formatEntries =
                                linkedMapOf<String, ConfigNode>(
                                    "changedFiles" to
                                        ConfigNode.ArrayNode(
                                            res.changed.map { ConfigNode.StringNode(shown(it)) }
                                        ),
                                    "check" to ConfigNode.BoolNode(check),
                                    "durationMs" to ConfigNode.IntNode(totalFmtMs),
                                    "exitCode" to ConfigNode.IntNode(if (failed) 1L else 0L),
                                    "failures" to
                                        ConfigNode.ArrayNode(
                                            res.failures.map(ConfigNode::StringNode)
                                        ),
                                    "files" to ConfigNode.IntNode(files.size.toLong()),
                                    "ok" to ConfigNode.BoolNode(!failed),
                                    "output" to ConfigNode.StringNode(output),
                                )
                            if (failed) {
                                val kind =
                                    if (res.failures.isNotEmpty()) "format_error"
                                    else "format_check_failed"
                                val help =
                                    if (check && res.changed.isNotEmpty()) {
                                        "Run 'crow format' to reformat these files."
                                    } else {
                                        null
                                    }
                                formatEntries["error"] =
                                    DaemonErrorEnvelope.errorNode(kind, output, help)
                            }
                            ConfigNode.ObjectNode(formatEntries)
                        }
                        "project/lint" -> {
                            val lintStartNs = System.nanoTime()
                            val projectDir =
                                File(strParam(params, "projectDir") ?: ".").canonicalFile
                            val strict = boolParam(params, "strict") ?: false
                            val maxLines =
                                optionalPositiveIntParam(params, "maxLines")
                                    ?: LintOptions.DEFAULT_MAX_LINES
                            val flavor = strParam(params, "flavor")?.takeIf { it.isNotBlank() }
                            val clientEnv = envParam(params)
                            val skipCompiler = boolParam(params, "skipCompiler") ?: false
                            emitDaemonLog(
                                "daemon pid=${ProcessHandle.current().pid()} project/lint project=${projectDir.absolutePath} strict=$strict"
                            )
                            val manifest =
                                try {
                                    ManifestLoader.findManifestFile(projectDir)?.let {
                                        ManifestLoader.load(projectDir).manifest
                                    }
                                } catch (t: Throwable) {
                                    val elapsedMs = (System.nanoTime() - lintStartNs) / 1_000_000L
                                    val manifestDiags =
                                        ManifestDiagnostics.fromThrowable(t, projectDir)
                                    if (manifestDiags.isNotEmpty()) {
                                        return rpcSuccess(
                                            idNode,
                                            manifestFailureResult(t, manifestDiags, elapsedMs),
                                        )
                                    }
                                    throw t
                                }
                                    ?: throw IllegalStateException(
                                        "No crow.jsonc or crow.toml in ${projectDir.path}: crow lint requires a Crow project"
                                    )

                            emitProgress(
                                BuildProgressEvent(
                                    phase = "lint",
                                    message = "Checking architecture & code health rules",
                                    percent = 25,
                                    status = BuildProgressEvent.STATUS_RUNNING,
                                )
                            )
                            val archResult =
                                try {
                                    CrowLinter.lintProject(
                                        projectDir = projectDir,
                                        manifest = manifest,
                                        flavor = flavor,
                                        options =
                                            LintOptions(
                                                maxLines = maxLines,
                                                rootPackage = manifest.packageName,
                                            ),
                                    )
                                } catch (t: Throwable) {
                                    val elapsedMs = (System.nanoTime() - lintStartNs) / 1_000_000L
                                    val manifestDiags =
                                        ManifestDiagnostics.fromThrowable(t, projectDir)
                                    if (manifestDiags.isNotEmpty()) {
                                        return rpcSuccess(
                                            idNode,
                                            manifestFailureResult(t, manifestDiags, elapsedMs),
                                        )
                                    }
                                    throw t
                                }
                            emitProgress(
                                BuildProgressEvent(
                                    phase = "lint",
                                    message =
                                        "Scanned ${archResult.filesScanned} Kotlin ${plural(archResult.filesScanned, "file", "files")}",
                                    percent = 55,
                                    status = BuildProgressEvent.STATUS_DONE,
                                    count = archResult.filesScanned,
                                    subStep = true,
                                )
                            )

                            val compilerDiags = ArrayList<CompileDiagnostic>()
                            val compilerFindings = ArrayList<LintFinding>()
                            var compilerError: String? = null
                            if (!skipCompiler) {
                                emitProgress(
                                    BuildProgressEvent(
                                        phase = "compiler",
                                        message = "Running K2 + Crow correctness checks (CR30xx)",
                                        percent = 70,
                                        status = BuildProgressEvent.STATUS_RUNNING,
                                    )
                                )
                                val diagRes =
                                    withProjectLock(projectDir) {
                                        androidPipeline.checkDiagnostics(
                                            projectDir = projectDir,
                                            options =
                                                AndroidBuildOptions(
                                                    cacheDir = File(config.crowHome, "cache"),
                                                    flavor = flavor,
                                                    env = clientEnv,
                                                ),
                                        )
                                    }
                                compilerDiags += diagRes.diagnostics
                                if (!diagRes.ok && diagRes.errorMessage != null) {
                                    compilerError = diagRes.errorMessage
                                }
                                for (d in diagRes.diagnostics) {
                                    val code = d.code
                                    val isError =
                                        d.severity.equals("error", ignoreCase = true) ||
                                            d.severity.equals("exception", ignoreCase = true)
                                    if (isError || (code != null && code.startsWith("CR"))) {
                                        val relFile =
                                            d.file?.let { raw ->
                                                runCatching {
                                                    File(raw).canonicalFile.relativeTo(projectDir).path
                                                }
                                                    .getOrElse { raw }
                                                    .replace(File.separatorChar, '/')
                                            } ?: ""
                                        compilerFindings +=
                                            LintFinding(
                                                rule = code ?: if (isError) "KOTLIN_ERROR" else "KOTLIN_WARNING",
                                                severity =
                                                    if (isError) LintSeverity.ERROR
                                                    else LintSeverity.WARNING,
                                                file = relFile,
                                                line = d.line.coerceAtLeast(1),
                                                column = d.column.coerceAtLeast(1),
                                                message = d.message,
                                            )
                                    }
                                }
                                emitProgress(
                                    BuildProgressEvent(
                                        phase = "compiler",
                                        message = "Finished K2 correctness checks",
                                        percent = 95,
                                        status = BuildProgressEvent.STATUS_DONE,
                                        subStep = true,
                                    )
                                )
                            }

                            val allFindings = archResult.findings + compilerFindings
                            val errorCount = allFindings.count { it.severity == LintSeverity.ERROR }
                            val warningCount = allFindings.count { it.severity == LintSeverity.WARNING }
                            val failed =
                                errorCount > 0 ||
                                    compilerError != null ||
                                    (strict && warningCount > 0)
                            val elapsedMs = (System.nanoTime() - lintStartNs) / 1_000_000L
                            emitProgress(
                                BuildProgressEvent(
                                    phase = "lint",
                                    message =
                                        if (failed) {
                                            "Lint failed ($errorCount ${plural(errorCount, "error", "errors")}, $warningCount ${plural(warningCount, "warning", "warnings")})"
                                        } else {
                                            "Lint passed ($warningCount ${plural(warningCount, "warning", "warnings")})"
                                        },
                                    percent = 100,
                                    status =
                                        if (failed) BuildProgressEvent.STATUS_FAILED
                                        else BuildProgressEvent.STATUS_DONE,
                                    durationMs = elapsedMs,
                                )
                            )

                            val output = buildString {
                                if (allFindings.isEmpty() && compilerError == null) {
                                    append(
                                        "No lint issues in ${archResult.filesScanned} ${plural(archResult.filesScanned, "file", "files")}."
                                    )
                                } else {
                                    for (f in allFindings) {
                                        appendLine(f.format())
                                    }
                                    if (compilerError != null && errorCount == 0) {
                                        appendLine(compilerError)
                                    }
                                    append(
                                        "Found $errorCount ${plural(errorCount, "error", "errors")} and $warningCount ${plural(warningCount, "warning", "warnings")} across ${archResult.filesScanned} ${plural(archResult.filesScanned, "file", "files")}."
                                    )
                                }
                            }
                            val findingsNode =
                                ConfigNode.ArrayNode(
                                    allFindings.map { f ->
                                        ConfigNode.ObjectNode(
                                            linkedMapOf(
                                                "column" to ConfigNode.IntNode(f.column.toLong()),
                                                "file" to ConfigNode.StringNode(f.file),
                                                "line" to ConfigNode.IntNode(f.line.toLong()),
                                                "message" to ConfigNode.StringNode(f.message),
                                                "rule" to ConfigNode.StringNode(f.rule),
                                                "severity" to
                                                    ConfigNode.StringNode(
                                                        if (f.severity == LintSeverity.ERROR) "error"
                                                        else "warning"
                                                    ),
                                            )
                                        )
                                    }
                                )
                            val lintEntries =
                                linkedMapOf<String, ConfigNode>(
                                    "diagnostics" to diagnosticsArrayNode(compilerDiags),
                                    "durationMs" to ConfigNode.IntNode(elapsedMs),
                                    "errorCount" to ConfigNode.IntNode(errorCount.toLong()),
                                    "exitCode" to ConfigNode.IntNode(if (failed) 1L else 0L),
                                    "filesScanned" to
                                        ConfigNode.IntNode(archResult.filesScanned.toLong()),
                                    "findings" to findingsNode,
                                    "ok" to ConfigNode.BoolNode(!failed),
                                    "output" to ConfigNode.StringNode(output),
                                    "strict" to ConfigNode.BoolNode(strict),
                                    "warningCount" to ConfigNode.IntNode(warningCount.toLong()),
                                )
                            if (failed) {
                                val help =
                                    if (strict && errorCount == 0 && warningCount > 0) {
                                        "Re-run without --strict, fix the warnings, or suppress with @Suppress(\"CR30xx\") / // crow-lint:disable CL1004."
                                    } else {
                                        "Fix the reported architecture/correctness violations (see docs/APP-STRUCTURE.md)."
                                    }
                                lintEntries["error"] =
                                    DaemonErrorEnvelope.errorNode("lint_failed", output, help)
                            }
                            ConfigNode.ObjectNode(lintEntries)
                        }
                        "live/dev" ->
                            handleLiveDev(
                                params,
                                ::emitProgress,
                                ::emitLog,
                                ::emitEvent,
                                ::emitDaemonLog,
                                ::heartbeat,
                            )
                        "live/sessions" -> handleLiveSessions()
                        "live/stop" -> handleLiveStop(params)
                        "live/reload" -> handleLiveReload(params)
                        "live/inspect" -> handleLiveInspect(params)
                        "live/act" -> handleLiveAct(params)
                        "live/session" -> handleLiveSession(params, ::emitProgress)
                        "live/logs" -> handleLiveLogs(params)
                        "keys/new" -> handleKeysNew(params)
                        "keys/exportCert" -> handleKeysExportCert(params)
                        "publish/play" -> handlePublishPlay(params, ::emitProgress)
                        "setup/warmHeadless" -> handleWarmHeadless(params, ::emitProgress)
                        "lsp/attach" -> handleLspAttach(params, onAttachSession)
                        "mcp/attach" -> handleMcpAttach(params, onAttachSession)
                        else -> return rpcError(idNode, -32601, "Unknown method '$method'")
                    }
                }
            rpcSuccess(idNode, result)
        } catch (_: BuildCancelledException) {
            rpcSuccess(idNode, cancelledResult())
        } catch (e: InvalidParamsException) {
            rpcError(
                idNode,
                -32602,
                e.message ?: "Invalid params",
                kind = "invalid_params",
            )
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

    private fun diagnosticsArrayNode(diagnostics: List<CompileDiagnostic>): ConfigNode.ArrayNode =
        ConfigNode.ArrayNode(
            diagnostics.map { d ->
                ConfigNode.ObjectNode(
                    linkedMapOf(
                        "code" to (d.code?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                        "column" to ConfigNode.IntNode(d.column.toLong()),
                        "file" to (d.file?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                        "line" to ConfigNode.IntNode(d.line.toLong()),
                        "message" to ConfigNode.StringNode(d.message),
                        "severity" to ConfigNode.StringNode(d.severity),
                    )
                )
            }
        )

    private fun manifestFailureResult(
        t: Throwable,
        diagnostics: List<CompileDiagnostic>,
        durationMs: Long,
    ): ConfigNode.ObjectNode {
        val msg = t.message?.takeIf { it.isNotBlank() } ?: "Invalid manifest"
        val err =
            DaemonErrorEnvelope.classifyBuildFailure(
                msg,
                hasDiagnostics = diagnostics.isNotEmpty(),
                fallbackKind = "invalid_manifest",
                diagnostics = diagnostics,
            )
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "diagnostics" to diagnosticsArrayNode(diagnostics),
                "durationMs" to ConfigNode.IntNode(durationMs),
                "error" to DaemonErrorEnvelope.errorNode(err.kind, err.message, err.help, err.docs),
                "exitCode" to ConfigNode.IntNode(1L),
                "ok" to ConfigNode.BoolNode(false),
                "output" to ConfigNode.StringNode(msg),
            )
        )
    }

    /**
     * Builds [projectDir], installs it on [device] and starts it: `crow run` and the first step of
     * `crow dev`. Install and launch report progress too, so the terminal never sits silent.
     */
    private fun runOnDevice(
        projectDir: File,
        release: Boolean,
        device: String?,
        emitProgress: (BuildProgressEvent) -> Unit,
        flavor: String? = null,
        versionCodeOverride: Int? = null,
        versionNameOverride: String? = null,
        env: Map<String, String>? = null,
    ): ConfigNode.ObjectNode {
        val runStartNs = System.nanoTime()
        fun failed(
            exitCode: Int,
            message: String,
            kind: String,
            help: String? = null,
            docs: String? = null,
            diagnostics: List<CompileDiagnostic> = emptyList(),
        ): ConfigNode.ObjectNode {
            val entries =
                linkedMapOf<String, ConfigNode>(
                    "diagnostics" to diagnosticsArrayNode(diagnostics),
                    "durationMs" to
                        ConfigNode.IntNode((System.nanoTime() - runStartNs) / 1_000_000L),
                    "error" to DaemonErrorEnvelope.errorNode(kind, message, help, docs),
                    "exitCode" to ConfigNode.IntNode(exitCode.toLong()),
                    "ok" to ConfigNode.BoolNode(false),
                    "output" to ConfigNode.StringNode(message),
                )
            return ConfigNode.ObjectNode(entries)
        }
        // Preflight manifest + adb device availability BEFORE spending time compiling the APK.
        val sdk =
            try {
                AndroidSdkLocator.locate(projectDir)
            } catch (t: Throwable) {
                val err =
                    DaemonErrorEnvelope.classifyBuildFailure(
                        t.message,
                        hasDiagnostics = false,
                        fallbackKind = "missing_sdk",
                    )
                return failed(1, err.message, err.kind, err.help, err.docs)
            }
        val adbBin =
            sdk.adb
                ?: return failed(
                    1,
                    "adb not found under ${sdk.sdkDir.absolutePath}",
                    "missing_adb",
                    "Install Android SDK Platform-Tools via sdkmanager.",
                )
        val runner = AdbRunner(adbBin, env)
        val devices = runner.listDetailedDevices()
        val resolvedDevice: String =
            if (!device.isNullOrBlank()) {
                val matched = devices.firstOrNull { it.serial == device }
                when {
                    matched == null -> {
                        val help =
                            if (devices.isEmpty()) {
                                "Start an emulator (emulator -avd <name>) or connect a phone with USB debugging enabled, then run 'adb devices'."
                            } else {
                                "Connected devices: ${devices.joinToString { it.formatSummary() }}. Pass one with --device <serial> (or -s <serial>)."
                            }
                        return failed(1, "Device '$device' not found", "device_not_found", help)
                    }
                    matched.state == "unauthorized" ->
                        return failed(
                            1,
                            "Device '$device' is unauthorized",
                            "device_unauthorized",
                            "Unlock the device and accept the 'Allow USB debugging' prompt, then retry.",
                        )
                    matched.state == "offline" ->
                        return failed(
                            1,
                            "Device '$device' is offline",
                            "device_offline",
                            "Reconnect the device or restart the emulator (or run 'adb kill-server && adb start-server').",
                        )
                    !matched.isOnline ->
                        return failed(
                            1,
                            "Device '$device' is not ready (${matched.state})",
                            "device_unavailable",
                            "Wait for the device to finish booting or reconnect it, then retry.",
                        )
                    else -> matched.serial
                }
            } else {
                val online = devices.filter { it.isOnline }
                when {
                    devices.isEmpty() ->
                        return failed(
                            1,
                            "No Android devices or emulators connected",
                            "no_device",
                            "Start an emulator (e.g. 'emulator -avd <name>') or connect a phone via USB with USB debugging enabled, then check 'adb devices'.",
                        )
                    online.isEmpty() ->
                        return failed(
                            1,
                            "No ready Android devices connected (${devices.joinToString { it.formatSummary() }})",
                            "no_ready_device",
                            "Unlock any unauthorized device and accept 'Allow USB debugging', or restart offline emulators, then retry.",
                        )
                    online.size == 1 -> online.first().serial
                    else ->
                        return failed(
                            2,
                            "Multiple Android devices connected; pass --device <serial> to choose one",
                            "usage",
                            "Connected devices: ${devices.joinToString { it.formatSummary() }}. Re-run with --device <serial> (or -s <serial>).",
                        )
                }
            }

        val res =
            withProjectLock(projectDir) {
                androidPipeline.build(
                    projectDir = projectDir,
                    options =
                        AndroidBuildOptions(
                            release = release,
                            cacheDir = File(config.crowHome, "cache"),
                            flavor = flavor,
                            versionCodeOverride = versionCodeOverride,
                            versionNameOverride = versionNameOverride,
                            env = env,
                        ),
                    onProgress = emitProgress,
                )
            }
        if (!res.ok || res.apkFile == null) {
            val err =
                DaemonErrorEnvelope.classifyBuildFailure(
                    res.errorMessage ?: "Android build failed",
                    res.diagnostics.isNotEmpty(),
                    fallbackKind = "build_failed",
                    diagnostics = res.diagnostics,
                )
            return failed(1, err.message, err.kind, err.help, err.docs, res.diagnostics)
        }
        BuildCancellation.checkCancelled()
        val installStartNs = System.nanoTime()
        emitProgress(
            BuildProgressEvent(
                phase = "install",
                message = "Installing ${res.applicationId} on $resolvedDevice",
                percent = 96,
                status = BuildProgressEvent.STATUS_RUNNING,
            )
        )
        val install = runner.installApk(res.apkFile, serial = resolvedDevice)
        val installMs = (System.nanoTime() - installStartNs) / 1_000_000L
        emitProgress(
            BuildProgressEvent(
                phase = "install",
                message = "Installed ${res.applicationId}",
                percent = 98,
                status =
                    if (install.ok) BuildProgressEvent.STATUS_DONE
                    else BuildProgressEvent.STATUS_FAILED,
                durationMs = installMs,
            )
        )
        if (!install.ok) {
            return failed(
                install.exitCode,
                install.output.ifBlank { "adb install failed" },
                "install_failed",
                help = installFailureHint(install.output, res.applicationId),
            )
        }
        val activity = res.launchActivity
        if (activity.isNullOrBlank()) {
            return ConfigNode.ObjectNode(
                linkedMapOf(
                    "applicationId" to ConfigNode.StringNode(res.applicationId),
                    "device" to ConfigNode.StringNode(resolvedDevice),
                    "durationMs" to
                        ConfigNode.IntNode((System.nanoTime() - runStartNs) / 1_000_000L),
                    "exitCode" to ConfigNode.IntNode(0L),
                    "ok" to ConfigNode.BoolNode(true),
                    "output" to ConfigNode.StringNode("Installed ${res.applicationId}"),
                )
            )
        }
        val launchStartNs = System.nanoTime()
        emitProgress(
            BuildProgressEvent(
                phase = "launch",
                message = "Starting ${res.applicationId}",
                percent = 99,
                status = BuildProgressEvent.STATUS_RUNNING,
            )
        )
        val launch = runner.launchActivity(res.applicationId, activity, serial = resolvedDevice)
        val launchMs = (System.nanoTime() - launchStartNs) / 1_000_000L
        emitProgress(
            BuildProgressEvent(
                phase = "launch",
                message = "Started ${res.applicationId}",
                percent = 100,
                status =
                    if (launch.ok) BuildProgressEvent.STATUS_DONE
                    else BuildProgressEvent.STATUS_FAILED,
                durationMs = launchMs,
            )
        )
        val launchOutput =
            if (launch.ok) "Installed and launched ${res.applicationId}"
            else launch.output.ifBlank { "adb launch failed" }
        val launchEntries =
            linkedMapOf<String, ConfigNode>(
                "applicationId" to ConfigNode.StringNode(res.applicationId),
                "device" to ConfigNode.StringNode(resolvedDevice),
                "durationMs" to ConfigNode.IntNode((System.nanoTime() - runStartNs) / 1_000_000L),
                "exitCode" to ConfigNode.IntNode(launch.exitCode.toLong()),
                "ok" to ConfigNode.BoolNode(launch.ok),
                "output" to ConfigNode.StringNode(launchOutput),
            )
        if (!launch.ok) {
            launchEntries["error"] = DaemonErrorEnvelope.errorNode("launch_failed", launchOutput)
        }
        return ConfigNode.ObjectNode(launchEntries)
    }

    /** What a running `crow dev` last built from, to tell runtime config changes apart. */
    private data class DevBaseline(
        val manifest: CrowManifest,
        val devFingerprint: String,
        val runtimeLockFingerprint: String,
        val applicationId: String?,
        val watchedRoots: List<File>,
        val manifestFileName: String,
        val flavor: String? = null,
        val versionCodeOverride: Int? = null,
        val versionNameOverride: String? = null,
        val env: Map<String, String>? = null,
        val manifestBroken: Boolean = false,
        val pendingManifestRetry: Boolean = false,
    )

    private fun invokeDevRunOnDevice(
        projectDir: File,
        release: Boolean,
        device: String?,
        emitProgress: (BuildProgressEvent) -> Unit,
        flavor: String? = null,
        versionCodeOverride: Int? = null,
        versionNameOverride: String? = null,
        env: Map<String, String>? = null,
    ): ConfigNode.ObjectNode =
        devRunOnDeviceWithOptionsOverride?.invoke(
            projectDir,
            release,
            device,
            flavor,
            versionCodeOverride,
            versionNameOverride,
            env,
            emitProgress,
        )
            ?: devRunOnDeviceOverride?.invoke(projectDir, release, device, emitProgress)
            ?: runOnDevice(
                projectDir = projectDir,
                release = release,
                device = device,
                emitProgress = emitProgress,
                flavor = flavor,
                versionCodeOverride = versionCodeOverride,
                versionNameOverride = versionNameOverride,
                env = env,
            )

    private fun forwardToDevAgent(
        sdk: AndroidSdkTools?,
        port: Int,
        appId: String,
        serial: String?,
        emitLog: (line: String, stderr: Boolean) -> Unit,
    ) {
        val fwd =
            devForwardToAgentOverride?.invoke(port, appId, serial)
                ?: sdk?.adb?.let { adbBin ->
                    AdbRunner(adbBin).forwardToDevAgent(port, appId, serial = serial)
                }
                ?: return
        if (!fwd.ok) {
            emitLog(
                "warning: adb forward failed (${fwd.output.ifBlank { "exit ${fwd.exitCode}" }})",
                true,
            )
        }
    }

    private fun invokeDevWarmUp(projectDir: File, options: Tier2HotReloadOptions): Boolean =
        devWarmUpOverride?.invoke(projectDir, options)
            ?: hotReloadService.warmUp(projectDir, options)

    private fun invokeDevReload(
        projectDir: File,
        options: Tier2HotReloadOptions,
    ): HotReloadOutcome =
        devReloadOverride?.invoke(projectDir, options)
            ?: hotReloadService.reload(projectDir = projectDir, options = options)

    private fun formatLocatedDiagnostics(
        projectDir: File,
        diagnostics: List<CompileDiagnostic>,
    ): String =
        diagnostics.joinToString("\n") { d ->
            val relFile =
                d.file?.let { raw ->
                    val f = File(raw)
                    runCatching { f.canonicalFile.relativeTo(projectDir.canonicalFile).path }
                        .getOrDefault(f.name)
                }
            val loc =
                if (relFile != null) {
                    val pos = buildString {
                        if (d.line > 0) {
                            append(":${d.line}")
                            if (d.column > 0) append(":${d.column}")
                        }
                    }
                    "\n  --> $relFile$pos"
                } else {
                    ""
                }
            "${d.severity}: ${d.message}$loc"
        }

    /**
     * `crow dev`: runs the app on the device (like `crow run`, so a fresh project works without a
     * `crow run` first and the hot-reload baseline is exactly what's installed), then watches the
     * sources and reports every reload to the terminal; a runtime change to `crow.jsonc`,
     * `crow.toml` or `crow.lock` rebuilds and restarts the app. It stays in the foreground until
     * the client goes away (Ctrl-C) or another `crow dev` takes the port.
     */
    private fun handleLiveDev(
        params: ConfigNode.ObjectNode,
        emitProgress: (BuildProgressEvent) -> Unit,
        emitLog: (line: String, stderr: Boolean) -> Unit,
        emitEvent: (payload: LinkedHashMap<String, ConfigNode>) -> Unit,
        emitDaemonLog: (line: String) -> Unit,
        heartbeat: () -> Unit,
    ): ConfigNode.ObjectNode {
        val devStartNs = System.nanoTime()
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        if (!projectDir.isDirectory) {
            val msg = "Project directory does not exist: ${projectDir.absolutePath}"
            return ConfigNode.ObjectNode(
                linkedMapOf(
                    "error" to
                        DaemonErrorEnvelope.errorNode(
                            kind = "invalid_project",
                            message = msg,
                            help = "Check the path passed to -C/--project.",
                        ),
                    "exitCode" to ConfigNode.IntNode(1L),
                    "ok" to ConfigNode.BoolNode(false),
                    "output" to ConfigNode.StringNode(msg),
                )
            )
        }
        if (boolParam(params, "headless") == true) {
            return handleLiveDevHeadless(
                projectDir = projectDir,
                params = params,
                emitProgress = emitProgress,
                emitLog = emitLog,
                emitEvent = emitEvent,
                heartbeat = heartbeat,
            )
        }
        val host = requireLoopbackHostParam(params)
        val port = requirePortParam(params, 19876)
        val device = requireValidDeviceSerial(params)
        val flavor = strParam(params, "flavor")?.takeIf { it.isNotBlank() }
        val versionCodeOverride = optionalPositiveIntParam(params, "versionCode")
        val versionNameOverride = strParam(params, "versionName")?.takeIf { it.isNotBlank() }
        val clientEnv = envParam(params)
        val envLookup = clientEnvLookup(clientEnv)
        val jsonClient = boolParam(params, "json") == true
        emitDaemonLog(
            "daemon pid=${ProcessHandle.current().pid()} live/dev project=${projectDir.absolutePath} port=$port flavor=${flavor ?: "default"}"
        )

        val lockFile = File(projectDir, CrowLock.FILENAME)
        var effectiveRoots = ArrayList<File>()
        var applicationId: String? = null
        var resolvedDevice: String? = device
        var baseline: DevBaseline? = null
        val manifestFile = ManifestLoader.findManifestFile(projectDir)
        if (manifestFile != null) {
            val loaded =
                try {
                    ManifestLoader.load(projectDir)
                } catch (t: Throwable) {
                    val manifestDiags = ManifestDiagnostics.fromThrowable(t, projectDir)
                    if (manifestDiags.isNotEmpty()) {
                        return manifestFailureResult(
                            t,
                            manifestDiags,
                            (System.nanoTime() - devStartNs) / 1_000_000L,
                        )
                    }
                    throw t
                }
            val resolvedFlavor =
                try {
                    loaded.manifest.resolveFlavor(
                        flavorName = flavor,
                        versionCodeOverride = versionCodeOverride,
                        versionNameOverride = versionNameOverride,
                        envLookup = envLookup,
                        includeReleaseSigning = false,
                    )
                } catch (t: Throwable) {
                    val manifestDiags = ManifestDiagnostics.fromThrowable(t, projectDir)
                    if (manifestDiags.isNotEmpty()) {
                        return manifestFailureResult(
                            t,
                            manifestDiags,
                            (System.nanoTime() - devStartNs) / 1_000_000L,
                        )
                    }
                    throw t
                }
            val manifest = resolvedFlavor.manifest
            applicationId = resolvedFlavor.applicationId.ifBlank { null }
            effectiveRoots.addAll(
                discoverAndroidDevSourceRoots(projectDir, loaded.manifest, flavor = resolvedFlavor.flavorName.ifEmpty { flavor })
            )
            val run =
                invokeDevRunOnDevice(
                    projectDir,
                    release = false,
                    device = device,
                    emitProgress = emitProgress,
                    flavor = flavor,
                    versionCodeOverride = versionCodeOverride,
                    versionNameOverride = versionNameOverride,
                    env = clientEnv,
                )
            if ((run.entries["ok"] as? ConfigNode.BoolNode)?.value != true) return run
            resolvedDevice = (run.entries["device"] as? ConfigNode.StringNode)?.value ?: device
            val initialLock = runCatching { CrowLock.readOrNull(lockFile) }.getOrNull()
            baseline =
                DevBaseline(
                    manifest = manifest,
                    devFingerprint = DevConfigFingerprint.devApkFingerprint(manifest),
                    runtimeLockFingerprint =
                        DevConfigFingerprint.runtimeLockFingerprint(initialLock),
                    applicationId = applicationId,
                    watchedRoots = effectiveRoots.toList(),
                    manifestFileName = loaded.file.name,
                    flavor = flavor,
                    versionCodeOverride = versionCodeOverride,
                    versionNameOverride = versionNameOverride,
                    env = clientEnv,
                )
        } else {
            val fallback =
                listOf("src/main/kotlin", "src")
                    .map { File(projectDir, it) }
                    .firstOrNull { it.isDirectory } ?: projectDir
            effectiveRoots.add(fallback)
        }

        // Connect directly through adb's own protocol (host:transport:<serial> ->
        // localabstract:crow-dev:<appId>) without `adb forward` (AGENTIC-CLOUD.md §5.3).
        // Preserve the legacy forward seam only when tests inject devForwardToAgentOverride.
        val sdk = runCatching { AndroidSdkLocator.locate(projectDir) }.getOrNull()
        val appId = applicationId
        val useDirectAdb = appId != null && devForwardToAgentOverride == null
        if (appId != null && !useDirectAdb) {
            forwardToDevAgent(sdk, port, appId, resolvedDevice, emitLog)
        }
        val reloadOptions =
            Tier2HotReloadOptions(
                host = host,
                port = port,
                androidSdkDir = sdk?.sdkDir,
                cacheDir = File(config.crowHome, "cache"),
                flavor = flavor,
                versionCodeOverride = versionCodeOverride,
                versionNameOverride = versionNameOverride,
                env = clientEnv,
                adbApplicationId = if (useDirectAdb) appId else null,
                adbSerial = if (useDirectAdb) resolvedDevice else null,
            )
        val warmStartNs = System.nanoTime()
        emitProgress(
            BuildProgressEvent(
                phase = "dev",
                message = "Preparing hot reload",
                percent = 99,
                status = BuildProgressEvent.STATUS_RUNNING,
            )
        )
        // A session from an earlier `crow dev` holds the old build's classes: start from the one
        // just installed.
        hotReloadService.closeSession(projectDir, host, port)
        val warm = runCatching {
            withProjectLock(projectDir) { invokeDevWarmUp(projectDir, reloadOptions) }
        }
        (warm.exceptionOrNull() as? BuildCancelledException)?.let { throw it }
        BuildCancellation.checkCancelled()
        val warmMs = (System.nanoTime() - warmStartNs) / 1_000_000L
        val warmProblem =
            warm.exceptionOrNull()?.let { it.message ?: it.toString() }
                ?: if (warm.getOrNull() == false)
                    "the sources didn't compile; fix them and save to reload"
                else null
        emitProgress(
            BuildProgressEvent(
                phase = "dev",
                message = if (warmProblem == null) "Hot reload ready" else "Preparing hot reload",
                percent = 100,
                status =
                    if (warmProblem == null) BuildProgressEvent.STATUS_DONE
                    else BuildProgressEvent.STATUS_FAILED,
                durationMs = warmMs,
            )
        )
        if (warmProblem != null) emitLog("crow dev: hot reload isn't ready: $warmProblem", true)

        val devProjectName = resolveProjectLogName(projectDir)
        val stopped = java.util.concurrent.CountDownLatch(1)
        val watcherReady = java.util.concurrent.CountDownLatch(1)
        val stopFlag = AtomicBoolean(false)
        val reloadWatcher = AtomicBoolean(false)

        fun emitHumanLog(line: String, stderr: Boolean) {
            writeProjectDaemonLog(devProjectName, "crow dev: $line")
            if (!jsonClient) {
                runCatching { emitLog(line, stderr) }
            }
        }

        fun handleConfigChange(changedFiles: List<File>) {
            val prev = baseline ?: return
            val triggerName =
                changedFiles.firstOrNull { it.name == "crow.jsonc" || it.name == "crow.toml" }?.name
                    ?: changedFiles.firstOrNull()?.name
                    ?: prev.manifestFileName

            val loaded =
                try {
                    ManifestLoader.load(projectDir)
                } catch (t: Throwable) {
                    val diags = ManifestDiagnostics.fromThrowable(t, projectDir)
                    val msg = t.message?.takeIf { it.isNotBlank() } ?: "Invalid manifest"
                    baseline = prev.copy(manifestBroken = true)
                    runCatching {
                        emitEvent(
                            linkedMapOf(
                                "event" to ConfigNode.StringNode("error"),
                                "trigger" to ConfigNode.StringNode(triggerName),
                                "ok" to ConfigNode.BoolNode(false),
                                "diagnostics" to diagnosticsArrayNode(diags),
                                "message" to ConfigNode.StringNode(msg),
                            )
                        )
                    }
                    emitHumanLog(
                        "✗ $triggerName: invalid manifest — rebuilding skipped until fixed",
                        true,
                    )
                    if (diags.isNotEmpty()) {
                        emitHumanLog(formatLocatedDiagnostics(projectDir, diags), true)
                    } else {
                        emitHumanLog("error: $msg", true)
                    }
                    return
                }

            val nextResolved =
                try {
                    loaded.manifest.resolveFlavor(
                        flavorName = prev.flavor,
                        versionCodeOverride = prev.versionCodeOverride,
                        versionNameOverride = prev.versionNameOverride,
                        envLookup = clientEnvLookup(prev.env),
                        includeReleaseSigning = false,
                    )
                } catch (t: Throwable) {
                    val diags = ManifestDiagnostics.fromThrowable(t, projectDir)
                    val msg = t.message?.takeIf { it.isNotBlank() } ?: "Invalid manifest"
                    baseline = prev.copy(manifestBroken = true)
                    runCatching {
                        emitEvent(
                            linkedMapOf(
                                "event" to ConfigNode.StringNode("error"),
                                "trigger" to ConfigNode.StringNode(triggerName),
                                "ok" to ConfigNode.BoolNode(false),
                                "diagnostics" to diagnosticsArrayNode(diags),
                                "message" to ConfigNode.StringNode(msg),
                            )
                        )
                    }
                    emitHumanLog(
                        "✗ $triggerName: invalid manifest — rebuilding skipped until fixed",
                        true,
                    )
                    if (diags.isNotEmpty()) {
                        emitHumanLog(formatLocatedDiagnostics(projectDir, diags), true)
                    } else {
                        emitHumanLog("error: $msg", true)
                    }
                    return
                }
            val nextManifest = nextResolved.manifest
            val nextDevFp = DevConfigFingerprint.devApkFingerprint(nextManifest)
            val nextLock = runCatching { CrowLock.readOrNull(lockFile) }.getOrNull()
            val nextLockFp = DevConfigFingerprint.runtimeLockFingerprint(nextLock)

            val manifestChanged = nextDevFp != prev.devFingerprint
            val lockChanged = nextLockFp != prev.runtimeLockFingerprint

            if (!manifestChanged && !lockChanged && !prev.pendingManifestRetry) {
                if (prev.manifestBroken) {
                    baseline =
                        prev.copy(manifestBroken = false, manifestFileName = loaded.file.name)
                }
                emitDaemonLog("${loaded.file.name}: no runtime changes, keeping running app")
                return
            }

            val reason =
                DevConfigFingerprint.summarizeChanges(
                    previous = prev.manifest,
                    current = nextManifest,
                    lockChanged = lockChanged,
                )
            val actualTrigger =
                if (!manifestChanged && lockChanged) CrowLock.FILENAME else loaded.file.name

            runCatching {
                emitEvent(
                    linkedMapOf(
                        "event" to ConfigNode.StringNode("rebuilding"),
                        "trigger" to ConfigNode.StringNode(actualTrigger),
                        "reason" to ConfigNode.StringNode(reason),
                    )
                )
            }
            emitHumanLog("↻ $actualTrigger changed ($reason) — rebuilding…", false)

            val startNs = System.nanoTime()
            var postBuildLockFp = nextLockFp
            val run =
                withProjectLock(projectDir) {
                    val result =
                        invokeDevRunOnDevice(
                            projectDir = projectDir,
                            release = false,
                            device = resolvedDevice,
                            emitProgress = emitProgress,
                            flavor = prev.flavor,
                            versionCodeOverride = prev.versionCodeOverride,
                            versionNameOverride = prev.versionNameOverride,
                            env = prev.env,
                        )
                    if ((result.entries["ok"] as? ConfigNode.BoolNode)?.value == true) {
                        val afterLock = runCatching { CrowLock.readOrNull(lockFile) }.getOrNull()
                        postBuildLockFp = DevConfigFingerprint.runtimeLockFingerprint(afterLock)
                    }
                    result
                }

            val durationMs = (System.nanoTime() - startNs) / 1_000_000L
            if ((run.entries["ok"] as? ConfigNode.BoolNode)?.value != true) {
                baseline = prev.copy(manifestBroken = false, pendingManifestRetry = true)
                val why =
                    (run.entries["output"] as? ConfigNode.StringNode)?.value.orEmpty().ifBlank {
                        "the build failed"
                    }
                val diagNode =
                    (run.entries["diagnostics"] as? ConfigNode.ArrayNode)
                        ?: ConfigNode.ArrayNode(emptyList())
                runCatching {
                    emitEvent(
                        linkedMapOf(
                            "event" to ConfigNode.StringNode("error"),
                            "trigger" to ConfigNode.StringNode(actualTrigger),
                            "ok" to ConfigNode.BoolNode(false),
                            "diagnostics" to diagNode,
                            "message" to ConfigNode.StringNode(why),
                        )
                    )
                }
                emitHumanLog(
                    "✗ $actualTrigger: rebuild failed ($reason) — keeping crow dev running: $why",
                    true,
                )
                return
            }

            resolvedDevice =
                (run.entries["device"] as? ConfigNode.StringNode)?.value ?: resolvedDevice

            val nextAppId = nextResolved.applicationId.ifBlank { null }
            if (nextAppId != null && nextAppId != prev.applicationId) {
                forwardToDevAgent(sdk, port, nextAppId, resolvedDevice, emitLog)
            }

            hotReloadService.closeSession(projectDir, host, port)
            runCatching {
                withProjectLock(projectDir) { invokeDevWarmUp(projectDir, reloadOptions) }
            }

            val nextRoots =
                discoverAndroidDevSourceRoots(
                    projectDir,
                    loaded.manifest,
                    flavor = nextResolved.flavorName.ifEmpty { prev.flavor },
                )
            val rootsChanged =
                nextRoots.map { it.canonicalPath } != prev.watchedRoots.map { it.canonicalPath }
            if (rootsChanged) {
                effectiveRoots = ArrayList(nextRoots)
                reloadWatcher.set(true)
            }

            baseline =
                DevBaseline(
                    manifest = nextManifest,
                    devFingerprint = nextDevFp,
                    runtimeLockFingerprint = postBuildLockFp,
                    applicationId = nextAppId,
                    watchedRoots = nextRoots,
                    manifestFileName = loaded.file.name,
                    flavor = prev.flavor,
                    versionCodeOverride = prev.versionCodeOverride,
                    versionNameOverride = prev.versionNameOverride,
                    env = prev.env,
                    manifestBroken = false,
                    pendingManifestRetry = false,
                )

            if (!nextManifest.android.hotReload) {
                emitHumanLog(
                    "warning: android.hotReload is false; live hot reload is disabled until re-enabled",
                    true,
                )
            }
            if (nextManifest.crow.version != config.crowVersion) {
                emitHumanLog(
                    "warning: ${loaded.file.name} specifies crow ${nextManifest.crow.version}, but this CLI is ${config.crowVersion}",
                    true,
                )
            }

            val seconds = durationMs / 1000.0
            runCatching {
                emitEvent(
                    linkedMapOf(
                        "event" to ConfigNode.StringNode("restarted"),
                        "trigger" to ConfigNode.StringNode(actualTrigger),
                        "reason" to ConfigNode.StringNode(reason),
                        "durationMs" to ConfigNode.IntNode(durationMs),
                        "ok" to ConfigNode.BoolNode(true),
                    )
                )
            }
            emitHumanLog(
                "✓ $actualTrigger: restarted the app in ${"%.1f".format(seconds)} s ($reason)",
                false,
            )
        }

        val watchThread =
            Thread(
                    {
                        while (!stopFlag.get() && running.get()) {
                            reloadWatcher.set(false)
                            val watchedConfigDir = if (baseline != null) projectDir else null
                            SourceWatcher(
                                    roots = effectiveRoots.toList(),
                                    configDir = watchedConfigDir,
                                    configSettleMs = devConfigSettleMs,
                                )
                                .run(
                                    stopped = {
                                        stopFlag.get() || !running.get() || reloadWatcher.get()
                                    },
                                    onReady = { watcherReady.countDown() },
                                    onChange = { changedKt ->
                                        if (changedKt.isEmpty()) return@run
                                        val curBase = baseline
                                        if (curBase != null && curBase.manifestBroken) {
                                            // Re-check manifest first; if still broken, skip
                                            // reload.
                                            val validNow = runCatching {
                                                ManifestLoader.load(projectDir)
                                            }
                                                .isSuccess
                                            if (!validNow) {
                                                val names = changedKt.joinToString { it.name }
                                                val skipLine =
                                                    "$names: skipped reload while ${curBase.manifestFileName} has errors"
                                                writeProjectDaemonLog(
                                                    devProjectName,
                                                    "crow dev: $skipLine",
                                                )
                                                runCatching { emitLog(skipLine, true) }
                                                return@run
                                            }
                                            handleConfigChange(
                                                listOf(File(projectDir, curBase.manifestFileName))
                                            )
                                            return@run
                                        }
                                        if (curBase != null && curBase.pendingManifestRetry) {
                                            handleConfigChange(
                                                listOf(File(projectDir, curBase.manifestFileName))
                                            )
                                            return@run
                                        }
                                        val names = changedKt.joinToString { it.name }
                                        val outcome = runCatching {
                                            withProjectLock(projectDir) {
                                                invokeDevReload(
                                                    projectDir = projectDir,
                                                    options =
                                                        reloadOptions.copy(
                                                            changedFiles = changedKt
                                                        ),
                                                )
                                            }
                                        }
                                        val restartReason = outcome.getOrNull()?.restartReason
                                        val restart = restartReason?.let { reason ->
                                            val res =
                                                restartForEdit(
                                                    projectDir,
                                                    resolvedDevice,
                                                    reloadOptions,
                                                    reason,
                                                    emitProgress,
                                                )
                                            // Snapshot post-build lock fingerprint so a
                                            // .kt-triggered restart doesn't self-trigger
                                            // config watching.
                                            if (res.first) {
                                                baseline?.let { b ->
                                                    val afterLock = runCatching {
                                                        CrowLock.readOrNull(lockFile)
                                                    }
                                                        .getOrNull()
                                                    baseline =
                                                        b.copy(
                                                            runtimeLockFingerprint =
                                                                DevConfigFingerprint
                                                                    .runtimeLockFingerprint(
                                                                        afterLock
                                                                    )
                                                        )
                                                }
                                            }
                                            res
                                        }
                                        val line =
                                            if (restart != null) {
                                                "$names: ${restart.second}"
                                            } else {
                                                outcome.fold(
                                                    onSuccess = { res ->
                                                        "$names: ${reloadSummary(res)}"
                                                    },
                                                    onFailure = { e ->
                                                        "$names: reload failed: ${e.message ?: e}"
                                                    },
                                                )
                                            }
                                        val failed =
                                            restart?.first?.not()
                                                ?: (outcome.getOrNull()?.ok != true)
                                        // The terminal shows it; the daemon log keeps it tagged by
                                        // project for `crow daemon logs`.
                                        writeProjectDaemonLog(devProjectName, "crow dev: $line")
                                        runCatching { emitLog(line, failed) }
                                    },
                                    onConfigChange = { changedCfg ->
                                        if (changedCfg.isNotEmpty()) {
                                            handleConfigChange(changedCfg)
                                        }
                                    },
                                )
                        }
                    },
                    "crow-daemon-dev-android-$port",
                )
                .apply { isDaemon = true }
        val sessionStartedMs = System.currentTimeMillis()
        val session =
            DevSessionEntry(
                port = port,
                host = host,
                projectDir = projectDir,
                device = resolvedDevice,
                startedAt = Instant.ofEpochMilli(sessionStartedMs).toString(),
                startedAtMs = sessionStartedMs,
                closeable =
                    AutoCloseable {
                        stopFlag.set(true)
                        watchThread.interrupt()
                        hotReloadService.closeSession(projectDir, host, port)
                        stopped.countDown()
                    },
            )
        devSessions.put(port, session)?.let { prev -> runCatching { prev.close() } }
        val activeJob = BuildCancellation.currentJob()
        val cancelHook = Runnable { runCatching { session.close() } }
        activeJob?.registerCancelHook(cancelHook)
        try {
            watchThread.start()
            watcherReady.await(5, TimeUnit.SECONDS)
            emitLog(
                "Watching ${effectiveRoots.joinToString { it.absolutePath }}: save a file to reload. Ctrl-C stops.",
                false,
            )

            // In the foreground until the client leaves, is cancelled, or another session replaces
            // this one.
            while (running.get() && !BuildCancellation.isCancelled()) {
                val done =
                    try {
                        stopped.await(DEV_HEARTBEAT_MS, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        if (BuildCancellation.isCancelled()) throw BuildCancelledException()
                        break
                    }
                if (done) break
                try {
                    heartbeat()
                } catch (_: Exception) {
                    break
                }
            }
            if (BuildCancellation.isCancelled()) throw BuildCancelledException()
        } finally {
            activeJob?.unregisterCancelHook(cancelHook)
            if (devSessions.remove(port, session)) runCatching { session.close() }
        }
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "exitCode" to ConfigNode.IntNode(0L),
                "ok" to ConfigNode.BoolNode(true),
                "output" to ConfigNode.StringNode("crow dev stopped"),
                "port" to ConfigNode.IntNode(port.toLong()),
                "projectDir" to ConfigNode.StringNode(projectDir.absolutePath),
                "target" to ConfigNode.StringNode("android"),
            )
        )
    }

    /** Lists all active `crow dev` watcher sessions (`DS-33`). */
    private fun handleLiveSessions(): ConfigNode.ObjectNode {
        val now = System.currentTimeMillis()
        val entries = devSessions.values.sortedBy { it.port }
        val sessionNodes =
            entries.map { s ->
                ConfigNode.ObjectNode(
                    linkedMapOf(
                        "device" to
                            (s.device?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                        "host" to ConfigNode.StringNode(s.host),
                        "port" to ConfigNode.IntNode(s.port.toLong()),
                        "projectDir" to ConfigNode.StringNode(s.projectDir.absolutePath),
                        "startedAt" to ConfigNode.StringNode(s.startedAt),
                        "uptimeMs" to ConfigNode.IntNode((now - s.startedAtMs).coerceAtLeast(0L)),
                    )
                )
            }
        val output =
            if (entries.isEmpty()) {
                "No active dev sessions"
            } else {
                entries.joinToString("\n") { s ->
                    val devPart = s.device?.let { " device=$it" }.orEmpty()
                    "port=${s.port} (${s.host})$devPart project=${s.projectDir.absolutePath}"
                }
            }
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "count" to ConfigNode.IntNode(entries.size.toLong()),
                "exitCode" to ConfigNode.IntNode(0L),
                "ok" to ConfigNode.BoolNode(true),
                "output" to ConfigNode.StringNode(output),
                "sessions" to ConfigNode.ArrayNode(sessionNodes),
            )
        )
    }

    /**
     * Explicitly stops one (by `port`) or all active `crow dev` watcher sessions so watchers tear
     * down cleanly and no longer hold the daemon open against idle shutdown (`DS-33`).
     */
    private fun handleLiveStop(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val hasPort =
            params.entries["port"] != null && params.entries["port"] !is ConfigNode.NullNode
        val stoppedPorts = ArrayList<Int>()
        if (hasPort) {
            val port = requirePortParam(params, 19876)
            val removed = devSessions.remove(port)
            if (removed != null) {
                runCatching { removed.close() }
                stoppedPorts.add(port)
            }
        } else {
            val snapshot = devSessions.entries.toList().sortedBy { it.key }
            for ((port, session) in snapshot) {
                if (devSessions.remove(port, session)) {
                    runCatching { session.close() }
                    stoppedPorts.add(port)
                }
            }
        }
        val output =
            when {
                stoppedPorts.isEmpty() && hasPort ->
                    "No active dev session on port ${requirePortParam(params, 19876)}"
                stoppedPorts.isEmpty() -> "No active dev sessions to stop"
                else ->
                    "Stopped ${stoppedPorts.size} dev ${plural(stoppedPorts.size, "session", "sessions")} (port ${stoppedPorts.joinToString(", ")})"
            }
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "exitCode" to ConfigNode.IntNode(0L),
                "ok" to ConfigNode.BoolNode(true),
                "output" to ConfigNode.StringNode(output),
                "ports" to ConfigNode.ArrayNode(stoppedPorts.map { ConfigNode.IntNode(it.toLong()) }),
                "stopped" to ConfigNode.IntNode(stoppedPorts.size.toLong()),
            )
        )
    }

    /**
     * Applies an edit hot reload can't apply in place ([restartReason]): rebuilds, reinstalls and
     * restarts the app, then starts a fresh reload session from what it installed. Returns whether
     * it worked, and the line `crow dev` prints.
     */
    private fun restartForEdit(
        projectDir: File,
        device: String?,
        reloadOptions: Tier2HotReloadOptions,
        restartReason: String,
        emitProgress: (BuildProgressEvent) -> Unit = {},
    ): Pair<Boolean, String> {
        val startNs = System.nanoTime()
        val run =
            withProjectLock(projectDir) {
                invokeDevRunOnDevice(
                    projectDir,
                    release = false,
                    device = device,
                    emitProgress = emitProgress,
                    flavor = reloadOptions.flavor,
                    versionCodeOverride = reloadOptions.versionCodeOverride,
                    versionNameOverride = reloadOptions.versionNameOverride,
                    env = reloadOptions.env,
                )
            }
        if ((run.entries["ok"] as? ConfigNode.BoolNode)?.value != true) {
            val why =
                (run.entries["output"] as? ConfigNode.StringNode)?.value.orEmpty().ifBlank {
                    "the build failed"
                }
            return false to "couldn't restart the app to apply it ($restartReason): $why"
        }
        hotReloadService.closeSession(projectDir, reloadOptions.host, reloadOptions.port)
        runCatching {
            withProjectLock(projectDir) { invokeDevWarmUp(projectDir, reloadOptions) }
        }
        val seconds = (System.nanoTime() - startNs) / 1_000_000_000.0
        return true to "restarted the app in ${"%.1f".format(seconds)} s ($restartReason)"
    }

    /** One line describing a reload's outcome (the `live/reload` result and the `crow dev` log). */
    private fun reloadSummary(res: HotReloadOutcome): String =
        when {
            !res.ok -> res.message.ifBlank { "Tier-2 hot reload failed" }
            res.skippedNoOp -> "Hot reload skipped (0 changed classes, ${res.totalMs} ms)"
            else ->
                "Reloaded ${res.changedClassCount} class(es) (${res.dexBytes} B delta DEX) in ${res.totalMs} ms " +
                    "(compile=${res.compileMs}ms, diff=${res.diffMs}ms, dex=${res.dexMs}ms, push=${res.pushMs}ms, apply=${res.applyMs}ms)"
        }

    private fun handleLiveReload(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val useHeadless = resolveUseHeadlessRuntime(params, projectDir)
        if (useHeadless) {
            val outcome =
                withProjectLock(projectDir) {
                    headlessSessionManager.hotReload(
                        projectDir = projectDir,
                        options =
                            HeadlessSessionOptions(
                                cacheDir = File(config.crowHome, "cache"),
                                crowHome = config.crowHome,
                            ),
                    )
                }
            val summaryText =
                if (outcome.ok) "Headless reload succeeded (${outcome.reloadedVia})"
                else (outcome.errorMessage ?: "Headless reload failed")
            return ConfigNode.ObjectNode(
                linkedMapOf(
                    "exitCode" to ConfigNode.IntNode(if (outcome.ok) 0L else 1L),
                    "ok" to ConfigNode.BoolNode(outcome.ok),
                    "output" to ConfigNode.StringNode(summaryText),
                    "reloadedVia" to ConfigNode.StringNode(outcome.reloadedVia),
                    "resourceChanged" to ConfigNode.BoolNode(outcome.resourceChanged),
                    "target" to ConfigNode.StringNode("headless"),
                )
            )
        }
        val host = requireLoopbackHostParam(params)
        val port = requirePortParam(params, 19876)
        val minSdk = intParam(params, "minSdk")
        val sdkDir = strParam(params, "androidSdkDir")?.let(::File)
        val changedFiles = buildList {
            strParam(params, "file")
                ?.takeIf { it.isNotBlank() }
                ?.let { add(resolvePath(projectDir, it)) }
            (params.entries["files"] as? ConfigNode.ArrayNode)?.elements?.forEach { elem ->
                (elem as? ConfigNode.StringNode)
                    ?.value
                    ?.takeIf { it.isNotBlank() }
                    ?.let {
                        add(resolvePath(projectDir, it))
                    }
            }
        }
        val res =
            withProjectLock(projectDir) {
                hotReloadService.reload(
                    projectDir = projectDir,
                    options =
                        Tier2HotReloadOptions(
                            changedFiles = changedFiles,
                            host = host,
                            port = port,
                            minSdk = minSdk,
                            androidSdkDir = sdkDir,
                            cacheDir = File(config.crowHome, "cache"),
                        ),
                )
            }
        val summary = reloadSummary(res)
        val reloadEntries =
            linkedMapOf<String, ConfigNode>(
                "applyMs" to ConfigNode.IntNode(res.applyMs),
                "changedClassCount" to ConfigNode.IntNode(res.changedClassCount.toLong()),
                "compileMs" to ConfigNode.IntNode(res.compileMs),
                "dexBytes" to ConfigNode.IntNode(res.dexBytes.toLong()),
                "dexMs" to ConfigNode.IntNode(res.dexMs),
                "diagnostics" to
                    ConfigNode.ArrayNode(
                        res.diagnostics.map { d ->
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "code" to
                                        (d.code?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "column" to ConfigNode.IntNode(d.column.toLong()),
                                    "file" to
                                        (d.file?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "line" to ConfigNode.IntNode(d.line.toLong()),
                                    "message" to ConfigNode.StringNode(d.message),
                                    "severity" to ConfigNode.StringNode(d.severity),
                                )
                            )
                        }
                    ),
                "diffMs" to ConfigNode.IntNode(res.diffMs),
                "exitCode" to ConfigNode.IntNode(if (res.ok) 0L else 1L),
                "incremental" to ConfigNode.BoolNode(res.incremental),
                "message" to ConfigNode.StringNode(res.message),
                "ok" to ConfigNode.BoolNode(res.ok),
                "output" to ConfigNode.StringNode(summary),
                "pushMs" to ConfigNode.IntNode(res.pushMs),
                "reloadedKeys" to
                    ConfigNode.ArrayNode(res.reloadedKeys.map(ConfigNode::StringNode)),
                "reusedConnection" to ConfigNode.BoolNode(res.reusedConnection),
                "skippedNoOp" to ConfigNode.BoolNode(res.skippedNoOp),
                "totalMs" to ConfigNode.IntNode(res.totalMs),
            )
        if (!res.ok) {
            reloadEntries["error"] = DaemonErrorEnvelope.errorNode("reload_failed", summary)
        }
        return ConfigNode.ObjectNode(reloadEntries)
    }

    private fun parseDevAgentJson(raw: String): ConfigNode =
        runCatching { JsoncParser.parse(raw, "<dev-agent>") }.getOrElse {
            ConfigNode.StringNode(raw)
        }

    private fun handleLiveInspect(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val target = (strParam(params, "target") ?: "tree").lowercase()
        val cwd =
            strParam(params, "cwd")?.let(::File)
                ?: strParam(params, "projectDir")?.let(::File)
                ?: File(".")
        val projectDir = (strParam(params, "projectDir")?.let(::File) ?: cwd).canonicalFile
        val useHeadless = resolveUseHeadlessRuntime(params, projectDir)
        val adbTarget = if (useHeadless) null else resolveDaemonAdbTargetOrNull(params, projectDir)
        val host = if (useHeadless) "headless" else requireLoopbackHostParam(params)
        val port = requirePortParam(params, 19876)
        val filter = strParam(params, "filter")
        val outPath = strParam(params, "out")
        val jsonClient = boolParam(params, "json") == true
        val durationMs = (intParam(params, "durationMs") ?: 0).coerceIn(0, 10_000)
        val x = doubleParam(params, "x")?.toFloat() ?: 0f
        val y = doubleParam(params, "y")?.toFloat() ?: 0f

        fun jsonInspectResult(targetName: String, rawJson: String): ConfigNode.ObjectNode {
            val entries =
                linkedMapOf<String, ConfigNode>(
                    "data" to parseDevAgentJson(rawJson),
                    "exitCode" to ConfigNode.IntNode(0L),
                    "ok" to ConfigNode.BoolNode(true),
                    "target" to ConfigNode.StringNode(targetName),
                )
            if (!jsonClient) {
                entries["output"] = ConfigNode.StringNode(rawJson)
            }
            return ConfigNode.ObjectNode(entries)
        }

        return when (target) {
            "snapshot" -> {
                val rawMode = boolParam(params, "raw") == true || strParam(params, "mode") == "raw"
                if (rawMode) {
                    val json =
                        when {
                            useHeadless -> headlessSessionManager.inspectTree(projectDir, filter)
                            adbTarget != null -> DevAgentClient.inspectTree(adbTarget, filter)
                            else -> DevAgentClient.inspectTree(host, port, filter)
                        }
                    jsonInspectResult("snapshot", json)
                } else {
                    val text = strParam(params, "text")
                    val kind = strParam(params, "kind")
                    val within = strParam(params, "within")
                    val from = intParam(params, "from")
                    val qEntries = linkedMapOf<String, ConfigNode>()
                    if (text != null) qEntries["text"] = ConfigNode.StringNode(text)
                    if (kind != null) qEntries["kind"] = ConfigNode.StringNode(kind)
                    if (within != null) qEntries["within"] = ConfigNode.StringNode(within)
                    if (from != null) qEntries["from"] = ConfigNode.IntNode(from.toLong())
                    val qJson = ConfigNode.ObjectNode(qEntries).toCanonicalJson()
                    val isQuery = text != null || kind != null || within != null
                    val json =
                        when {
                            useHeadless ->
                                if (isQuery) headlessSessionManager.semanticQuery(projectDir, qJson)
                                else headlessSessionManager.semanticSnapshot(projectDir, qJson)
                            adbTarget != null ->
                                if (isQuery) DevAgentClient.semanticQuery(adbTarget, qJson)
                                else DevAgentClient.semanticSnapshot(adbTarget, qJson)
                            else ->
                                if (isQuery) DevAgentClient.semanticQuery(host, port, qJson)
                                else DevAgentClient.semanticSnapshot(host, port, qJson)
                        }
                    jsonInspectResult("snapshot", json)
                }
            }
            "tree" -> {
                val json =
                    when {
                        useHeadless -> headlessSessionManager.inspectTree(projectDir, filter)
                        adbTarget != null -> DevAgentClient.inspectTree(adbTarget, filter)
                        else -> DevAgentClient.inspectTree(host, port, filter)
                    }
                jsonInspectResult("tree", json)
            }
            "signals",
            "graph" -> {
                val json =
                    when {
                        useHeadless -> headlessSessionManager.inspectGraph(projectDir, filter)
                        adbTarget != null -> DevAgentClient.inspectGraph(adbTarget, filter)
                        else -> DevAgentClient.inspectGraph(host, port, filter)
                    }
                jsonInspectResult("signals", json)
            }
            "hit-test",
            "hittest" -> {
                val json =
                    when {
                        useHeadless -> headlessSessionManager.hitTest(projectDir, x, y)
                        adbTarget != null -> DevAgentClient.hitTest(adbTarget, x, y)
                        else -> DevAgentClient.hitTest(host, port, x, y)
                    }
                jsonInspectResult("hit-test", json)
            }
            "screenshot",
            "png" -> {
                val format =
                    strParam(params, "format")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                        ?: if (outPath?.endsWith(".webp", ignoreCase = true) == true) "webp" else "png"
                val quality = (intParam(params, "quality") ?: 85).coerceIn(1, 100)
                val nodeTarget = strParam(params, "node")?.takeIf { it.isNotBlank() }
                val optsEntries =
                    linkedMapOf<String, ConfigNode>(
                        "format" to ConfigNode.StringNode(format),
                        "quality" to ConfigNode.IntNode(quality.toLong()),
                    )
                if (nodeTarget != null) optsEntries["node"] = ConfigNode.StringNode(nodeTarget)
                val optsJson = ConfigNode.ObjectNode(optsEntries).toCanonicalJson()
                val imgBytes =
                    when {
                        useHeadless -> headlessSessionManager.screenshot(projectDir, optsJson)
                        adbTarget != null -> DevAgentClient.screenshot(adbTarget, optsJson)
                        else -> DevAgentClient.screenshot(host, port, optsJson)
                    }
                if (imgBytes.isEmpty() || imgBytes[0] == '{'.code.toByte()) {
                    val msg =
                        if (imgBytes.isEmpty()) "Target returned empty screenshot payload"
                        else imgBytes.decodeToString()
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "error" to DaemonErrorEnvelope.errorNode("screenshot_failed", msg),
                            "exitCode" to ConfigNode.IntNode(1L),
                            "ok" to ConfigNode.BoolNode(false),
                            "output" to ConfigNode.StringNode(msg),
                            "target" to ConfigNode.StringNode("screenshot"),
                        )
                    )
                } else {
                    val defaultFile = if (format == "webp") "crow-screenshot.webp" else "crow-screenshot.png"
                    val outFile = resolvePath(cwd, outPath ?: defaultFile)
                    outFile.parentFile?.mkdirs()
                    outFile.writeBytes(imgBytes)
                    ConfigNode.ObjectNode(
                        linkedMapOf(
                            "bytes" to ConfigNode.IntNode(imgBytes.size.toLong()),
                            "exitCode" to ConfigNode.IntNode(0L),
                            "format" to ConfigNode.StringNode(format),
                            "ok" to ConfigNode.BoolNode(true),
                            "out" to ConfigNode.StringNode(outFile.absolutePath),
                            "output" to
                                ConfigNode.StringNode(
                                    "Saved $format screenshot (${imgBytes.size} bytes) to ${outFile.absolutePath}"
                                ),
                            "target" to ConfigNode.StringNode("screenshot"),
                        )
                    )
                }
            }
            "trace" -> {
                val json =
                    when {
                        useHeadless -> headlessSessionManager.captureTrace(projectDir, durationMs)
                        adbTarget != null -> DevAgentClient.captureTrace(adbTarget, durationMs)
                        else -> DevAgentClient.captureTrace(host, port, durationMs)
                    }
                if (!outPath.isNullOrBlank()) {
                    val outFile = resolvePath(cwd, outPath)
                    outFile.parentFile?.mkdirs()
                    outFile.writeText(json)
                    val entries =
                        linkedMapOf<String, ConfigNode>(
                            "data" to parseDevAgentJson(json),
                            "exitCode" to ConfigNode.IntNode(0L),
                            "ok" to ConfigNode.BoolNode(true),
                            "out" to ConfigNode.StringNode(outFile.absolutePath),
                            "output" to
                                ConfigNode.StringNode("Saved trace to ${outFile.absolutePath}"),
                            "target" to ConfigNode.StringNode("trace"),
                        )
                    ConfigNode.ObjectNode(entries)
                } else {
                    jsonInspectResult("trace", json)
                }
            }
            else ->
                throw IllegalArgumentException(
                    "Unknown inspect target '$target'. Expected: snapshot, tree, signals, screenshot, trace, hit-test"
                )
        }
    }

    private fun handleLiveAct(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val useHeadless = resolveUseHeadlessRuntime(params, projectDir)
        val adbTarget = if (useHeadless) null else resolveDaemonAdbTargetOrNull(params, projectDir)
        val host = if (useHeadless) "headless" else requireLoopbackHostParam(params)
        val port = requirePortParam(params, 19876)
        val jsonClient = boolParam(params, "json") == true
        val mode = strParam(params, "mode")?.trim()?.lowercase()
        val stepsNode = params.entries["steps"]
        val stepsRaw = strParam(params, "stepsJson")

        val replyJson =
            if (mode != "pointer" && (stepsNode is ConfigNode.ArrayNode || !stepsRaw.isNullOrBlank())) {
                val payloadJson =
                    if (stepsNode is ConfigNode.ArrayNode) {
                        ConfigNode.ObjectNode(linkedMapOf("steps" to stepsNode)).toCanonicalJson()
                    } else {
                        val trimmed = stepsRaw.orEmpty().trim()
                        if (trimmed.startsWith("[")) """{"steps":$trimmed}""" else trimmed
                    }
                when {
                    useHeadless -> headlessSessionManager.semanticAct(projectDir, payloadJson)
                    adbTarget != null -> DevAgentClient.semanticAct(adbTarget, payloadJson)
                    else -> DevAgentClient.semanticAct(host, port, payloadJson)
                }
            } else {
                val filtered =
                    params.entries.filterKeys {
                        it != "host" &&
                            it != "port" &&
                            it != "projectDir" &&
                            it != "json" &&
                            it != "deviceTarget" &&
                            it != "mode" &&
                            it != "env"
                    }
                val payloadJson = ConfigNode.ObjectNode(filtered).toCanonicalJson()
                when {
                    useHeadless -> headlessSessionManager.act(projectDir, payloadJson)
                    adbTarget != null -> DevAgentClient.act(adbTarget, payloadJson)
                    else -> DevAgentClient.act(host, port, payloadJson)
                }
            }
        val parsedNode = parseDevAgentJson(replyJson)
        val parsedReply = parsedNode as? ConfigNode.ObjectNode
        val ok = (parsedReply?.entries?.get("ok") as? ConfigNode.BoolNode)?.value ?: false
        val actEntries =
            linkedMapOf<String, ConfigNode>(
                "data" to parsedNode,
                "exitCode" to ConfigNode.IntNode(if (ok) 0L else 1L),
                "ok" to ConfigNode.BoolNode(ok),
            )
        if (!jsonClient) {
            actEntries["output"] = ConfigNode.StringNode(replyJson)
        }
        if (!ok) {
            actEntries["error"] = DaemonErrorEnvelope.errorNode("act_failed", replyJson)
        }
        return ConfigNode.ObjectNode(actEntries)
    }

    private fun resolveUseHeadlessRuntime(params: ConfigNode.ObjectNode, projectDir: File): Boolean {
        val raw =
            (strParam(params, "deviceTarget") ?: strParam(params, "runtimeTarget"))
                ?.trim()
                ?.lowercase()
        return when {
            raw == "headless" -> true
            raw == "device" -> false
            !raw.isNullOrEmpty() -> false
            "host" in params.entries || "port" in params.entries -> false
            else -> headlessSessionManager.hasSessionFor(projectDir)
        }
    }

    private fun resolveDaemonAdbTargetOrNull(
        params: ConfigNode.ObjectNode,
        projectDir: File,
    ): DevAgentClient.AdbTarget? {
        if ("host" in params.entries || "port" in params.entries) return null
        val env = envParam(params)
        val rawTarget =
            (strParam(params, "deviceTarget") ?: strParam(params, "runtimeTarget"))
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        val hasRemoteAdbEnv =
            env?.keys?.any { it in crow.build.android.AdbDirectSocket.ADB_ENV_KEYS } == true ||
                System.getenv("ADB_SERVER_SOCKET")?.isNotBlank() == true
        if (rawTarget == null && !hasRemoteAdbEnv) return null
        if (rawTarget.equals("headless", ignoreCase = true)) return null
        val appId =
            runCatching { ManifestLoader.load(projectDir).manifest.resolvedApplicationId }.getOrNull()
                ?: return null
        val serial = if (rawTarget.equals("device", ignoreCase = true)) null else rawTarget
        return DevAgentClient.AdbTarget(applicationId = appId, serial = serial, env = env)
    }

    private fun handleLiveDevHeadless(
        projectDir: File,
        params: ConfigNode.ObjectNode,
        emitProgress: (BuildProgressEvent) -> Unit,
        emitLog: (line: String, stderr: Boolean) -> Unit,
        emitEvent: (payload: LinkedHashMap<String, ConfigNode>) -> Unit,
        heartbeat: () -> Unit,
    ): ConfigNode.ObjectNode {
        val profile =
            HeadlessDeviceProfile.resolve(
                device = strParam(params, "device"),
                size = strParam(params, "size"),
                density = doubleParam(params, "density")?.toFloat(),
                darkTheme = boolParam(params, "dark") == true || boolParam(params, "darkTheme") == true,
                locale = strParam(params, "locale") ?: "en-US",
                fontScale = doubleParam(params, "fontScale")?.toFloat() ?: 1.0f,
            )
        val detach = boolParam(params, "detach") == true
        val opts =
            HeadlessSessionOptions(
                profile = profile,
                androidSdkDir = strParam(params, "androidSdkDir")?.let(::File),
                cacheDir = File(config.crowHome, "cache"),
                crowHome = config.crowHome,
                env = envParam(params) ?: emptyMap(),
            )
        val summary =
            withProjectLock(projectDir) {
                headlessSessionManager.startOrResume(
                    projectDir = projectDir,
                    options = opts,
                    restart = boolParam(params, "restart") == true,
                    wipeData = boolParam(params, "wipeData") == true,
                    onProgress = emitProgress,
                )
            }
        if (!summary.ok) {
            val msg = summary.errorMessage ?: "Failed to start headless session"
            return ConfigNode.ObjectNode(
                linkedMapOf(
                    "error" to DaemonErrorEnvelope.errorNode("headless_start_failed", msg),
                    "exitCode" to ConfigNode.IntNode(1L),
                    "ok" to ConfigNode.BoolNode(false),
                    "output" to ConfigNode.StringNode(msg),
                )
            )
        }
        emitLog(summary.fidelityNotice, false)
        emitLog(
            "Headless session ready (${summary.device} ${summary.widthDp}x${summary.heightDp}dp @ ${summary.density}x, activity ${summary.activity})",
            false,
        )
        emitEvent(
            linkedMapOf(
                "activity" to ConfigNode.StringNode(summary.activity.orEmpty()),
                "density" to ConfigNode.DoubleNode((summary.density ?: 1.5f).toDouble()),
                "device" to ConfigNode.StringNode(summary.device.orEmpty()),
                "event" to ConfigNode.StringNode("headless_ready"),
                "fidelityNotice" to ConfigNode.StringNode(summary.fidelityNotice),
                "heightDp" to ConfigNode.IntNode((summary.heightDp ?: 914).toLong()),
                "status" to ConfigNode.StringNode(summary.status.wireName),
                "widthDp" to ConfigNode.IntNode((summary.widthDp ?: 411).toLong()),
            )
        )

        if (!detach) {
            // Watch src/ for edits and hot-reload (Kotlin via CMD_RELOAD_CLASSES, res via checkpoint-restart).
            var lastMtimes = snapshotProjectSourceMtimes(projectDir)
            var lastHeartbeatNs = System.nanoTime()
            try {
                while (running.get()) {
                    BuildCancellation.checkCancelled()
                    Thread.sleep(300L)
                    val nowNs = System.nanoTime()
                    if (nowNs - lastHeartbeatNs >= 15_000_000_000L) {
                        heartbeat()
                        lastHeartbeatNs = nowNs
                    }
                    val curMtimes = snapshotProjectSourceMtimes(projectDir)
                    if (curMtimes != lastMtimes) {
                        lastMtimes = curMtimes
                        val reload =
                            withProjectLock(projectDir) {
                                headlessSessionManager.hotReload(projectDir, opts, emitProgress)
                            }
                        if (reload.ok) {
                            emitLog("Reloaded headless session (${reload.reloadedVia})", false)
                        } else {
                            emitLog("Reload failed: ${reload.errorMessage ?: "unknown error"}", true)
                        }
                    }
                }
            } catch (_: BuildCancelledException) {
                // Leave headless session checkpointed cleanly on Ctrl-C so subsequent commands can resume.
                runCatching { headlessSessionManager.checkpoint(projectDir) }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        return ConfigNode.ObjectNode(
            linkedMapOf(
                "activity" to ConfigNode.StringNode(summary.activity.orEmpty()),
                "density" to ConfigNode.DoubleNode((summary.density ?: 1.5f).toDouble()),
                "device" to ConfigNode.StringNode(summary.device.orEmpty()),
                "exitCode" to ConfigNode.IntNode(0L),
                "fidelityNotice" to ConfigNode.StringNode(summary.fidelityNotice),
                "headless" to ConfigNode.BoolNode(true),
                "heightDp" to ConfigNode.IntNode((summary.heightDp ?: 914).toLong()),
                "ok" to ConfigNode.BoolNode(true),
                "output" to
                    ConfigNode.StringNode(
                        // The fidelity notice was already logged above: say it once.
                        "Headless session '${summary.sessionId}' running (${summary.device} ${summary.widthDp}x${summary.heightDp}dp @ ${summary.density}x)."
                    ),
                "sessionId" to ConfigNode.StringNode(summary.sessionId),
                "status" to ConfigNode.StringNode(summary.status.wireName),
                "widthDp" to ConfigNode.IntNode((summary.widthDp ?: 411).toLong()),
            )
        )
    }

    private fun snapshotProjectSourceMtimes(projectDir: File): Map<String, Long> {
        val out = LinkedHashMap<String, Long>()
        val srcDir = File(projectDir, "src")
        if (srcDir.isDirectory) {
            srcDir
                .walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }
                .forEach { f -> out[f.canonicalPath] = f.lastModified() }
        }
        val manifest = File(projectDir, "crow.jsonc")
        if (manifest.isFile) out[manifest.canonicalPath] = manifest.lastModified()
        return out
    }

    private fun handleLiveSession(
        params: ConfigNode.ObjectNode,
        emitProgress: (BuildProgressEvent) -> Unit,
    ): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val action = (strParam(params, "action") ?: "status").lowercase()
        val resultMap: Map<String, Any?> =
            when (action) {
                "start",
                "restart" -> {
                    val profile =
                        HeadlessDeviceProfile.resolve(
                            device = strParam(params, "device"),
                            size = strParam(params, "size"),
                            density = doubleParam(params, "density")?.toFloat(),
                            darkTheme = boolParam(params, "darkTheme") == true,
                            locale = strParam(params, "locale") ?: "en-US",
                            fontScale = doubleParam(params, "fontScale")?.toFloat() ?: 1.0f,
                        )
                    val s =
                        withProjectLock(projectDir) {
                            headlessSessionManager.startOrResume(
                                projectDir = projectDir,
                                options =
                                    HeadlessSessionOptions(
                                        profile = profile,
                                        cacheDir = File(config.crowHome, "cache"),
                                        crowHome = config.crowHome,
                                    ),
                                restart = action == "restart",
                                wipeData = boolParam(params, "wipeData") == true,
                                onProgress = emitProgress,
                            )
                        }
                    mapOf(
                        "ok" to s.ok,
                        "status" to s.status.wireName,
                        "sessionId" to s.sessionId,
                        "activity" to s.activity,
                        "device" to s.device,
                        "widthDp" to s.widthDp,
                        "heightDp" to s.heightDp,
                        "density" to s.density?.toDouble(),
                        "fidelityNotice" to s.fidelityNotice,
                        "error" to s.errorMessage,
                    )
                }
                "status" -> {
                    val s = headlessSessionManager.status(projectDir)
                    mapOf(
                        "ok" to s.ok,
                        "status" to s.status.wireName,
                        "sessionId" to s.sessionId,
                        "activity" to s.activity,
                        "device" to s.device,
                        "widthDp" to s.widthDp,
                        "heightDp" to s.heightDp,
                        "density" to s.density?.toDouble(),
                        "restoredFromCheckpoint" to s.restoredFromCheckpoint,
                        "error" to s.errorMessage,
                    )
                }
                "checkpoint" -> {
                    val s = headlessSessionManager.checkpoint(projectDir)
                    mapOf("ok" to (s != null), "status" to (s?.status?.wireName ?: "stopped"))
                }
                "stop" -> {
                    val s = headlessSessionManager.stop(projectDir, boolParam(params, "wipeData") == true)
                    mapOf("ok" to true, "status" to (s?.status?.wireName ?: "stopped"))
                }
                else -> throw IllegalArgumentException("Unknown session action '$action'")
            }
        val raw = WorkerJson.encode(resultMap)
        val ok = resultMap["ok"] == true
        val resObj =
            linkedMapOf<String, ConfigNode>(
                "data" to parseDevAgentJson(raw),
                "exitCode" to ConfigNode.IntNode(if (ok) 0L else 1L),
                "ok" to ConfigNode.BoolNode(ok),
                "output" to ConfigNode.StringNode(raw),
            )
        if (!ok) {
            val errMsg = (resultMap["error"] as? String)?.takeIf { it.isNotBlank() }
            if (errMsg != null) {
                resObj["error"] = DaemonErrorEnvelope.errorNode("headless_start_failed", errMsg)
            }
        }
        return ConfigNode.ObjectNode(resObj)
    }

    private fun handleLiveLogs(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val cursor = intParam(params, "cursor")?.toLong() ?: 0L
        val level = strParam(params, "level")
        val limit = (intParam(params, "limit") ?: 200).coerceIn(1, 2000)
        val res = headlessSessionManager.logs(projectDir, cursor, level, limit)
        val raw = WorkerJson.encode(res)
        val ok = res["ok"] == true
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "data" to parseDevAgentJson(raw),
                "exitCode" to ConfigNode.IntNode(if (ok) 0L else 1L),
                "ok" to ConfigNode.BoolNode(ok),
                "output" to ConfigNode.StringNode(raw),
            )
        )
    }

    /** Attaches an editor LSP session to this daemon's warm compiler & dependency cache (`DS-35`). */
    private fun handleLspAttach(
        params: ConfigNode.ObjectNode,
        onAttachSession: (PendingProtocolSession) -> Unit,
    ): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val cacheDir = File(config.crowHome, "cache")
        val lspServer =
            CrowLspServer(
                    defaultWorkspaceDir = projectDir,
                    compiler = k2Compiler,
                    asyncDiagnostics = true,
                )
                .apply {
                    dependencyResolver = { root, manifest, existingLock ->
                        val lockFile = File(root, CrowLock.FILENAME)
                        val locked = existingLock != null
                        val cached =
                            resolvedGraphCache.get(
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
                            resolvedGraphCache.put(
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

    /** Attaches an AI agent MCP session to this daemon's warm build/test/hot-reload services (`DS-35`). */
    private fun handleMcpAttach(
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
                    sharedCompiler = k2Compiler,
                    buildPipeline = androidPipeline,
                    testRunner = testRunner,
                    hotReloadService = hotReloadService,
                )
                .apply {
                    previewRunnerOverride = previewRunner
                    headlessSessionManagerOverride = headlessSessionManager
                    cacheDir = File(config.crowHome, "cache")
                    crowHome = config.crowHome
                    clientEnv = envParam(params)
                    ownsHotReloadService = false
                    projectLockRunner = { dir, block -> withProjectLock(dir, block) }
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

    private fun cleanupProtocolSession(entry: ProtocolSessionEntry) {
        if (protocolSessions.remove(entry.id, entry)) {
            runCatching { entry.close() }
        }
        touchActivity()
    }

    private fun handleKeysNew(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val appId =
            strParam(params, "applicationId")?.takeIf { it.isNotBlank() }
                ?: ManifestLoader.load(projectDir).manifest.resolvedApplicationId
        val alias = strParam(params, "alias")?.takeIf { it.isNotBlank() } ?: KeystoreManager.DEFAULT_ALIAS
        val dname = strParam(params, "dname")?.takeIf { it.isNotBlank() } ?: "CN=$appId, O=Crow App"
        val outFile = strParam(params, "out")?.takeIf { it.isNotBlank() }?.let { resolvePath(projectDir, it) }
        val overwrite = boolParam(params, "overwrite") == true
        val generated =
            KeystoreManager.createUploadKeystore(
                applicationId = appId,
                crowHome = config.crowHome,
                alias = alias,
                dname = dname,
                outputFile = outFile,
                overwrite = overwrite,
            )
        // Point the project's gitignored keystore.properties at the new key, unless it already
        // configures signing (never silently repoint a release lane at a different key).
        val projectProps = File(projectDir, "keystore.properties")
        val configuredProject =
            if (projectProps.exists()) {
                false
            } else {
                KeystoreManager.writeSigningProperties(
                    target = projectProps,
                    keystoreFile = generated.keystoreFile,
                    alias = generated.alias,
                    password = generated.password,
                )
                true
            }
        // Paths only: on an agent's machine stdout is the model transcript, so neither the
        // password nor the keystore bytes are ever printed or returned.
        val outputText = buildString {
            appendLine("Generated upload keystore: ${generated.keystoreFile.absolutePath}")
            appendLine("Key alias: ${generated.alias}")
            appendLine("Credentials (0600, password inside): ${generated.credentialsFile.absolutePath}")
            if (configuredProject) {
                appendLine("Release signing configured: ${projectProps.absolutePath} (gitignored)")
            } else {
                appendLine(
                    "${projectProps.absolutePath} already exists and was left unchanged; point it at the new keystore to use it."
                )
            }
            appendLine()
            appendLine(
                "IMPORTANT: back up both files off this machine (a password manager) before the first Play upload. Cloud machines are disposable, and a lost upload key means a Play upload-key reset."
            )
            appendLine()
            appendLine("To set CI / Fly secrets (reads the files; nothing secret is printed):")
            appendLine("  ${generated.flySecretsCommand}")
        }
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "alias" to ConfigNode.StringNode(generated.alias),
                "applicationId" to ConfigNode.StringNode(appId),
                "certPem" to ConfigNode.StringNode(generated.certPem),
                "credentialsPath" to ConfigNode.StringNode(generated.credentialsFile.absolutePath),
                "exitCode" to ConfigNode.IntNode(0L),
                "flySecretsCommand" to ConfigNode.StringNode(generated.flySecretsCommand),
                "projectSigningConfigured" to ConfigNode.BoolNode(configuredProject),
                "keystorePath" to ConfigNode.StringNode(generated.keystoreFile.absolutePath),
                "ok" to ConfigNode.BoolNode(true),
                "output" to ConfigNode.StringNode(outputText.trimEnd()),
            )
        )
    }

    private fun handleKeysExportCert(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val clientEnv = envParam(params)
        val loaded = ManifestLoader.load(projectDir)
        val resolvedFlavor =
            loaded.manifest.resolveFlavor(
                flavorName = strParam(params, "flavor"),
                envLookup = clientEnvLookup(clientEnv),
                includeReleaseSigning = true,
            )
        val outFile =
            strParam(params, "out")?.takeIf { it.isNotBlank() }?.let { resolvePath(projectDir, it) }
        val pem =
            ReleaseSigningResolver.resolve(
                    projectDir = projectDir,
                    manifest = resolvedFlavor.manifest,
                    options = AndroidBuildOptions(release = true, env = clientEnv),
                    signingEnvPrefix = resolvedFlavor.signingEnvPrefix,
                    flavorName = resolvedFlavor.flavorName,
                    materializeBase64 = true,
                )
                .use { resolved ->
                    KeystoreManager.exportUploadCertificate(
                        keystoreFile = resolved.credentials.keystoreFile,
                        alias = resolved.credentials.keyAlias,
                        storePassword = resolved.credentials.storePassword,
                        outFile = outFile,
                    )
                }
        val msg =
            if (outFile != null) "Exported upload certificate PEM to ${outFile.absolutePath}"
            else pem.trimEnd()
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "certPem" to ConfigNode.StringNode(pem),
                "exitCode" to ConfigNode.IntNode(0L),
                "ok" to ConfigNode.BoolNode(true),
                "out" to (outFile?.absolutePath?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "output" to ConfigNode.StringNode(msg),
            )
        )
    }

    private fun handlePublishPlay(
        params: ConfigNode.ObjectNode,
        emitProgress: (BuildProgressEvent) -> Unit,
    ): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val clientEnv = envParam(params)
        val track = strParam(params, "track")?.takeIf { it.isNotBlank() } ?: "internal"
        val draft = boolParam(params, "draft") == true
        val rollout = doubleParam(params, "rollout")
        val dryRun = boolParam(params, "dryRun") == true
        val confirmProduction = boolParam(params, "confirmProduction") == true
        val changesNotSentForReview = boolParam(params, "changesNotSentForReview") == true
        val noMinify = boolParam(params, "noMinify") == true
        val flavor = strParam(params, "flavor")?.takeIf { it.isNotBlank() }
        val versionCodeRaw = strParam(params, "versionCode")?.trim()
        val autoVersionCode = versionCodeRaw.equals("auto", ignoreCase = true)
        val explicitVersionCode =
            if (autoVersionCode) null else optionalPositiveIntParam(params, "versionCode")
        val versionNameOverride = strParam(params, "versionName")?.takeIf { it.isNotBlank() }
        val allowExampleAppId = boolParam(params, "allowExampleAppId") == true
        val existingAab = strParam(params, "aab")?.takeIf { it.isNotBlank() }?.let { resolvePath(projectDir, it) }

        val notes = buildList {
            val rawNotes = params.entries["notes"] as? ConfigNode.ArrayNode
            rawNotes?.elements?.forEach { elem ->
                val obj = elem as? ConfigNode.ObjectNode ?: return@forEach
                val lang = (obj.entries["language"] as? ConfigNode.StringNode)?.value.orEmpty()
                val text = (obj.entries["text"] as? ConfigNode.StringNode)?.value.orEmpty()
                if (lang.isNotBlank()) add(PlayReleaseNote(lang, text))
            }
        }

        val loaded = ManifestLoader.load(projectDir)
        val appId = loaded.manifest.resolvedApplicationId
        val cacheDir = File(config.crowHome, "cache")
        val publisher = PlayPublisher()
        val publishOptions =
            PlayPublishOptions(
                applicationId = appId,
                track = track,
                draft = draft,
                rollout = rollout,
                notes = notes,
                changesNotSentForReview = changesNotSentForReview,
                confirmProduction = confirmProduction,
                dryRun = dryRun,
                autoVersionCode = autoVersionCode,
                noMinify = noMinify,
                apiBaseUrl =
                    strParam(params, "apiBaseUrl")?.takeIf { it.isNotBlank() }
                        ?: PlayPublishOptions.DEFAULT_API_BASE_URL,
                uploadBaseUrl =
                    strParam(params, "uploadBaseUrl")?.takeIf { it.isNotBlank() }
                        ?: PlayPublishOptions.DEFAULT_UPLOAD_BASE_URL,
                tokenUriOverride = strParam(params, "tokenUri")?.takeIf { it.isNotBlank() },
            )
        // Validate local options BEFORE building or hitting Google Play.
        publisher.validateOptions(publishOptions)
        val serviceAccount = PlayServiceAccount.resolveFromEnv(clientEnv)

        val result =
            publisher.publish(serviceAccount, publishOptions) { resolvedVc ->
                val artifact =
                    if (existingAab != null && resolvedVc == null) {
                        PlayBuildArtifact(aabFile = existingAab, mappingFile = null)
                    } else {
                        val buildRes =
                            withHeavyJob(forksJvm = true) {
                                withProjectLock(projectDir) {
                                    androidPipeline.build(
                                        projectDir = projectDir,
                                        options =
                                            AndroidBuildOptions(
                                                release = true,
                                                minify = !noMinify,
                                                cacheDir = cacheDir,
                                                flavor = flavor,
                                                versionCodeOverride = resolvedVc ?: explicitVersionCode,
                                                versionNameOverride = versionNameOverride,
                                                env = clientEnv,
                                                bundle = true,
                                            ),
                                        onProgress = emitProgress,
                                    )
                                }
                            }
                        if (!buildRes.ok || buildRes.aabFile == null) {
                            throw IllegalStateException(
                                buildRes.errorMessage ?: "Release bundle build failed before publish"
                            )
                        }
                        PlayBuildArtifact(
                            aabFile = buildRes.aabFile,
                            mappingFile = buildRes.mappingFile,
                            versionCode = resolvedVc ?: explicitVersionCode,
                        )
                    }
                val preflight =
                    ReleasePreflight.checkBundle(
                        aabFile = artifact.aabFile,
                        cacheDir = cacheDir,
                        allowExampleAppId = allowExampleAppId,
                    )
                if (!preflight.ok) {
                    throw IllegalStateException(
                        "Offline release preflight failed:\n${preflight.summary()}"
                    )
                }
                artifact
            }

        return ConfigNode.ObjectNode(
            linkedMapOf(
                "applicationId" to ConfigNode.StringNode(result.applicationId),
                "committed" to ConfigNode.BoolNode(result.committed),
                "dryRun" to ConfigNode.BoolNode(result.dryRun),
                "editId" to ConfigNode.StringNode(result.editId),
                "exitCode" to ConfigNode.IntNode(0L),
                "mappingUploaded" to ConfigNode.BoolNode(result.mappingUploaded),
                "ok" to ConfigNode.BoolNode(result.ok),
                "output" to ConfigNode.StringNode(result.message),
                "status" to ConfigNode.StringNode(result.status),
                "track" to ConfigNode.StringNode(result.track),
                "versionCode" to ConfigNode.IntNode(result.versionCode.toLong()),
            )
        )
    }

    private fun handleWarmHeadless(
        params: ConfigNode.ObjectNode,
        emitProgress: (BuildProgressEvent) -> Unit,
    ): ConfigNode.ObjectNode {
        val cacheDir = File(config.crowHome, "cache")
        val warmed = ArrayList<String>()
        val warnings = ArrayList<String>()
        val warmScaffolds = boolParam(params, "warmScaffolds") ?: true
        val locked = boolParam(params, "locked") ?: false
        val startNs = System.nanoTime()

        emitProgress(
            BuildProgressEvent(
                phase = "setup",
                message = "Pre-fetching Android 15 headless runtime (SDK ${RobolectricToolchain.DEFAULT_SDK})",
                percent = 15,
                status = BuildProgressEvent.STATUS_RUNNING,
            )
        )
        RobolectricToolchain.ensureOfflineSdkDir(
            cacheDir = cacheDir,
            locked = locked,
            onProgress = { msg ->
                emitProgress(
                    BuildProgressEvent(
                        phase = "setup",
                        message = msg,
                        percent = 30,
                        status = BuildProgressEvent.STATUS_RUNNING,
                    )
                )
            },
        )
        warmed += "robolectric-sdk-${RobolectricToolchain.DEFAULT_SDK}"

        emitProgress(
            BuildProgressEvent(
                phase = "setup",
                message = "Pre-fetching R8 ${R8Toolchain.VERSION}",
                percent = 45,
                status = BuildProgressEvent.STATUS_RUNNING,
            )
        )
        if (!locked || R8Toolchain.isCached(cacheDir)) {
            R8Toolchain.jar(
                cacheDir = cacheDir,
                fallback = File(cacheDir, "r8-missing.jar"),
                onFallback = { msg -> warnings += msg },
            )
            warmed += "r8-${R8Toolchain.VERSION}"
        }

        emitProgress(
            BuildProgressEvent(
                phase = "setup",
                message = "Pre-fetching bundletool ${BundletoolToolchain.VERSION}",
                percent = 60,
                status = BuildProgressEvent.STATUS_RUNNING,
            )
        )
        BundletoolToolchain.ensureJar(cacheDir = cacheDir, locked = locked)
        warmed += "bundletool-${BundletoolToolchain.VERSION}"

        if (warmScaffolds) {
            val resolver = MavenResolver(cacheDir = cacheDir)
            val tmpRoot = Files.createTempDirectory("crow-warm-scaffolds-").toFile()
            try {
                val systems =
                    listOf(
                        ProjectScaffolder.DesignSystem.None,
                        ProjectScaffolder.DesignSystem.Material3,
                        ProjectScaffolder.DesignSystem.Lens,
                    )
                systems.forEachIndexed { idx, ds ->
                    BuildCancellation.checkCancelled()
                    val dsName = ds.name.lowercase()
                    emitProgress(
                        BuildProgressEvent(
                            phase = "setup",
                            message = "Warming dependency cache for '$dsName' template",
                            percent = 65 + (idx * 10),
                            status = BuildProgressEvent.STATUS_RUNNING,
                        )
                    )
                    val res =
                        ProjectScaffolder.scaffold(
                            ProjectScaffolder.Request(
                                name = "warm-$dsName",
                                designSystem = ds,
                                cwd = tmpRoot,
                            ),
                            crowVersion = config.crowVersion,
                        )
                    val loaded = ManifestLoader.load(res.projectDir)
                    val resolved =
                        runCatching {
                                resolver.resolve(
                                    projectDir = res.projectDir,
                                    manifest = loaded.manifest,
                                    query = ResolutionQuery.AndroidTest,
                                    locked = locked,
                                )
                                warmed += "scaffold-$dsName"
                            }
                            .onFailure { err ->
                                warnings += "Could not warm '$dsName' scaffold deps: ${err.message}"
                            }
                    // A template whose libraries didn't resolve can't build either: one warning.
                    if (resolved.isFailure) return@forEachIndexed
                    BuildCancellation.checkCancelled()
                    emitProgress(
                        BuildProgressEvent(
                            phase = "setup",
                            message = "Pre-building '$dsName' template (library DEX cache)",
                            percent = 70 + (idx * 10),
                            status = BuildProgressEvent.STATUS_RUNNING,
                        )
                    )
                    val built = runCatching {
                        withHeavyJob(forksJvm = false) {
                            withProjectLock(res.projectDir) {
                                prebuildTemplate(
                                    pipeline = androidPipeline,
                                    projectDir = res.projectDir,
                                    cacheDir = cacheDir,
                                    locked = locked,
                                )
                            }
                        }
                    }
                    (built.exceptionOrNull() as? BuildCancelledException)?.let { throw it }
                    val result = built.getOrNull()
                    if (result?.ok == true) {
                        warmed += "build-$dsName"
                    } else {
                        val why =
                            result?.errorMessage
                                ?: built.exceptionOrNull()?.message
                                ?: "build failed"
                        warnings += "Could not pre-build '$dsName' template: $why"
                    }
                }
            } finally {
                try {
                    tmpRoot.deleteRecursively()
                } catch (_: Throwable) {}
            }
        }

        emitProgress(
            BuildProgressEvent(
                phase = "setup",
                message = "Headless runtimes ready",
                percent = 100,
                status = BuildProgressEvent.STATUS_DONE,
            )
        )
        val durationMs = (System.nanoTime() - startNs) / 1_000_000L
        return ConfigNode.ObjectNode(
            linkedMapOf(
                "durationMs" to ConfigNode.IntNode(durationMs),
                "ok" to ConfigNode.BoolNode(true),
                "warmed" to ConfigNode.ArrayNode(warmed.map(ConfigNode::StringNode)),
                "warnings" to ConfigNode.ArrayNode(warnings.map(ConfigNode::StringNode)),
            )
        )
    }

    private fun serveProtocolSession(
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
                                if (!running.get()) return@serveMessages null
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
                    if (running.get()) {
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
                    while (running.get()) {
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
                    if (running.get()) {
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
            cleanupProtocolSession(session.entry)
        }
    }

    internal fun discoverAndroidDevSourceRoots(
        projectDir: File,
        manifest: CrowManifest,
        flavor: String? = null,
    ): List<File> {
        val canonProject = projectDir.canonicalFile.toPath()
        return SourceLayout(projectDir, manifest, flavor = flavor)
            .mainRoots
            .filter { candidate ->
                candidate.exists() &&
                    runCatching { candidate.canonicalFile.toPath().startsWith(canonProject) }
                        .getOrDefault(false)
            }
            .distinctBy { it.canonicalPath }
    }

    private fun cleanupResources() {
        if (!cleanedUp.compareAndSet(false, true)) return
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
        for ((_, devSession) in devSessions) {
            runCatching { devSession.close() }
        }
        runCatching { headlessSessionManager.close() }
        devSessions.clear()
        for ((_, protoSession) in protocolSessions) {
            runCatching { protoSession.close() }
        }
        protocolSessions.clear()
        runCatching { hotReloadService.close() }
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

    private fun cancelledResult(): ConfigNode.ObjectNode =
        ConfigNode.ObjectNode(
            linkedMapOf(
                "cancelled" to ConfigNode.BoolNode(true),
                "error" to DaemonErrorEnvelope.errorNode("interrupted", "Cancelled"),
                "exitCode" to ConfigNode.IntNode(130L),
                "ok" to ConfigNode.BoolNode(false),
                "output" to ConfigNode.StringNode("Cancelled"),
            )
        )

    private fun <T> withProjectLock(projectDir: File, block: () -> T): T {
        val key = runCatching { projectDir.canonicalPath }.getOrElse { projectDir.absolutePath }
        var holder: RefCountedLock? = null
        projectLocks.compute(key) { _, existing ->
            val e = existing ?: RefCountedLock()
            e.refs++
            holder = e
            e
        }
        val refLock = checkNotNull(holder)
        var locked = false
        return try {
            BuildCancellation.checkCancelled()
            try {
                refLock.lock.lockInterruptibly()
                locked = true
            } catch (e: InterruptedException) {
                if (BuildCancellation.isCancelled()) {
                    throw BuildCancelledException()
                }
                Thread.currentThread().interrupt()
                throw e
            }
            BuildCancellation.checkCancelled()
            block()
        } finally {
            if (locked) refLock.lock.unlock()
            projectLocks.compute(key) { _, existing ->
                if (existing === refLock) {
                    existing.refs--
                    if (existing.refs <= 0) null else existing
                } else {
                    existing
                }
            }
        }
    }

    private fun resolvePath(base: File, raw: String): File =
        if (File(raw).isAbsolute) File(raw) else File(base, raw)

    /** `project/version` and `project/update-version` replies (see [ProjectVersion]). */
    private fun projectVersionNode(status: ProjectVersion.Status): ConfigNode =
        ConfigNode.ObjectNode(
            linkedMapOf(
                "ok" to ConfigNode.BoolNode(true),
                "manifestFile" to ConfigNode.StringNode(status.manifestFile.absolutePath),
                "projectVersion" to ConfigNode.StringNode(status.projectVersion),
                "toolchainVersion" to ConfigNode.StringNode(status.toolchainVersion),
                "relation" to ConfigNode.StringNode(status.relation.name.lowercase()),
                "changes" to
                    ConfigNode.ArrayNode(
                        status.changes.map { c ->
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "key" to ConfigNode.StringNode(c.key),
                                    "from" to ConfigNode.StringNode(c.from),
                                    "to" to ConfigNode.StringNode(c.to),
                                )
                            )
                        }
                    ),
            )
        )

    private fun strParam(params: ConfigNode.ObjectNode, key: String): String? =
        (params.entries[key] as? ConfigNode.StringNode)?.value

    private fun boolParam(params: ConfigNode.ObjectNode, key: String): Boolean? =
        (params.entries[key] as? ConfigNode.BoolNode)?.value

    private fun intParam(params: ConfigNode.ObjectNode, key: String): Int? {
        val raw = (params.entries[key] as? ConfigNode.IntNode)?.value ?: return null
        return raw.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
    }

    private fun optionalPositiveIntParam(params: ConfigNode.ObjectNode, key: String): Int? {
        val node = params.entries[key] ?: return null
        if (node is ConfigNode.NullNode) return null
        val raw =
            (node as? ConfigNode.IntNode)?.value
                ?: throw InvalidParamsException(
                    "Invalid '$key' parameter (expected positive 32-bit integer)"
                )
        if (raw !in 1L..Int.MAX_VALUE.toLong()) {
            throw InvalidParamsException(
                "Invalid '$key' parameter $raw (expected 1..${Int.MAX_VALUE})"
            )
        }
        return raw.toInt()
    }

    private fun envParam(params: ConfigNode.ObjectNode): Map<String, String>? {
        val node = params.entries["env"] ?: return null
        if (node is ConfigNode.NullNode) return null
        val obj =
            node as? ConfigNode.ObjectNode
                ?: throw InvalidParamsException("Invalid 'env' parameter (expected JSON object)")
        val out = LinkedHashMap<String, String>(obj.entries.size)
        for ((k, v) in obj.entries) {
            val s =
                (v as? ConfigNode.StringNode)?.value
                    ?: throw InvalidParamsException("Invalid 'env.$k' value (expected string)")
            out[k] = s
        }
        return out
    }

    private fun requirePortParam(params: ConfigNode.ObjectNode, defaultPort: Int): Int {
        val node = params.entries["port"] ?: return defaultPort
        if (node is ConfigNode.NullNode) return defaultPort
        val raw =
            (node as? ConfigNode.IntNode)?.value
                ?: throw InvalidParamsException(
                    "Invalid 'port' parameter (expected integer 1..65535)"
                )
        if (raw !in 1L..65535L) {
            throw InvalidParamsException("Invalid 'port' parameter $raw (expected 1..65535)")
        }
        return raw.toInt()
    }

    private fun requireLoopbackHostParam(params: ConfigNode.ObjectNode): String {
        val node = params.entries["host"] ?: return "127.0.0.1"
        if (node is ConfigNode.NullNode) return "127.0.0.1"
        val raw =
            (node as? ConfigNode.StringNode)?.value
                ?: throw InvalidParamsException(
                    "Invalid 'host' parameter (expected loopback host: 127.0.0.1, ::1, or localhost)"
                )
        return try {
            LoopbackHostValidator.normalizeAndRequireLoopback(raw)
        } catch (e: IllegalArgumentException) {
            throw InvalidParamsException(e.message ?: "Invalid 'host' parameter '$raw'")
        }
    }

    private fun requireValidDeviceSerial(params: ConfigNode.ObjectNode): String? {
        val node = params.entries["device"] ?: return null
        if (node is ConfigNode.NullNode) return null
        val serial =
            (node as? ConfigNode.StringNode)?.value
                ?: throw InvalidParamsException("Invalid 'device' parameter (expected string)")
        if (serial.isBlank()) return null
        if (serial.startsWith("-") || !VALID_ADB_SERIAL.matches(serial)) {
            throw InvalidParamsException("Invalid ADB device serial '$serial'")
        }
        return serial
    }

    private fun doubleParam(params: ConfigNode.ObjectNode, key: String): Double? =
        when (val n = params.entries[key]) {
            is ConfigNode.DoubleNode -> n.value
            is ConfigNode.IntNode -> n.value.toDouble()
            else -> null
        }

    private fun rpcSuccess(idNode: ConfigNode?, result: ConfigNode): String =
        ConfigNode.ObjectNode(
                linkedMapOf(
                    "id" to (idNode ?: ConfigNode.NullNode()),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "result" to result,
                )
            )
            .toCanonicalJson()

    private fun rpcError(
        idNode: ConfigNode?,
        code: Int,
        message: String,
        kind: String? = null,
        help: String? = null,
        docs: String? = null,
        diagnostics: List<CompileDiagnostic> = emptyList(),
    ): String {
        val resolvedKind = kind ?: DaemonErrorEnvelope.defaultKindForRpcCode(code)
        val baseData =
            DaemonErrorEnvelope.errorNode(
                kind = resolvedKind,
                message = message,
                help = help,
                docs = docs,
            )
        val dataNode =
            if (diagnostics.isEmpty()) {
                baseData
            } else {
                val merged = LinkedHashMap(baseData.entries)
                merged["diagnostics"] = diagnosticsArrayNode(diagnostics)
                ConfigNode.ObjectNode(merged)
            }
        return ConfigNode.ObjectNode(
                linkedMapOf(
                    "error" to
                        ConfigNode.ObjectNode(
                            linkedMapOf(
                                "code" to ConfigNode.IntNode(code.toLong()),
                                "data" to dataNode,
                                "message" to ConfigNode.StringNode(message),
                            )
                        ),
                    "id" to (idNode ?: ConfigNode.NullNode()),
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                )
            )
            .toCanonicalJson()
    }

    /** Sends a JSON-RPC notification [method] with [params] on [streamId]. */
    private fun sendNotification(
        sendFrame: (DaemonFrame) -> Unit,
        streamId: Int,
        method: String,
        params: LinkedHashMap<String, ConfigNode>,
    ) {
        val note =
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "jsonrpc" to ConfigNode.StringNode("2.0"),
                    "method" to ConfigNode.StringNode(method),
                    "params" to ConfigNode.ObjectNode(params),
                )
            )
        sendFrame(
            DaemonFrame(
                DaemonFraming.CHANNEL_RPC,
                streamId,
                note.toCanonicalJson().encodeToByteArray(),
            )
        )
    }

    internal companion object {
        /**
         * Resolves the project name used to tag lines in `daemon.log`, preferring `name` from
         * `crow.jsonc` / `crow.toml` and falling back to the directory basename.
         */
        internal fun resolveProjectLogName(projectDir: File): String =
            runCatching { ManifestLoader.load(projectDir).manifest.name }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: runCatching { projectDir.canonicalFile.name }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                ?: projectDir.name.ifBlank { "project" }

        /** Prefixes every line of [message] with `"[<projectName>] "` for `crow daemon logs`. */
        internal fun formatProjectLog(projectName: String, message: String): String {
            val tag = "[$projectName] "
            return message.lineSequence().joinToString("\n") { line -> "$tag$line" }
        }

        private fun writeProjectDaemonLog(projectName: String, message: String) {
            System.err.println(formatProjectLog(projectName, message))
        }

        /** How often a `crow dev` session checks its client is still there. */
        private const val DEV_HEARTBEAT_MS: Long = 1_000L
        /**
         * Grace window for `build/cancel` to wait for the cancelled job to unwind and release
         * locks.
         */
        private const val CANCEL_GRACE_MS: Long = 500L
        private const val DEFAULT_MAX_CONCURRENT_CLIENTS: Int = 64
        private const val MAX_HELLO_PAYLOAD_BYTES: Int = 4096
        private const val MAX_PROTOCOL_MESSAGE_BYTES: Int = 16 * 1024 * 1024
        private const val HANDSHAKE_TIMEOUT_MS: Long = 5_000L
        private val VALID_ADB_SERIAL: Regex = Regex("""^[A-Za-z0-9._:@/\-]+$""")
    }
}
