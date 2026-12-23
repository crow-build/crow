package crow.live.android

import android.graphics.Rect
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.system.ErrnoException
import android.system.OsConstants
import android.view.Window
import crow.agent.bridge.AgentBridge
import crow.agent.bridge.AgentPolicy
import crow.agent.bridge.AgentResolveResult
import crow.agent.bridge.AgentTool
import crow.agent.bridge.agentBridge
import crow.agent.bridge.createPrivateAgentBridge
import crow.runtime.HotBody
import crow.runtime.HotComponent
import crow.runtime.HotLiteral
import crow.runtime.HotRegistry
import crow.runtime.HotReloadReport
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.runtime.UiScope
import crow.signals.flush
import crow.ui.CrowSemanticsSpi
import crow.ui.SemanticWindow
import crow.ui.node.CrowView
import crow.ui.node.LNode
import crow.ui.semanticWindowOf
import dalvik.system.InMemoryDexClassLoader
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * [ProcessKey] under which [CrowDevAgent] attaches to a debug [ProcessHost] (`TOOLING.md §3.2`).
 *
 * Lives strictly in the debug-only `:crow-live-android` artifact (added only by `crow-build` to
 * hot-reload debug builds for `crow dev` / `crow run`, never by Gradle builds), guaranteeing zero
 * release DEX bytes and zero production socket exposure.
 */
public val CrowDevAgentKey: ProcessKey<CrowDevAgent> = ProcessKey("crow.live.devAgent")

/**
 * `LiveProtocol` v2 command/event IDs spoken by [CrowDevAgent] on `127.0.0.1:19876` alongside `[int
 * dexLen][dex bytes]` delta-DEX hot-reload payloads.
 */
public object DevAgentProtocol {
    public const val CMD_SNAPSHOT_PNG: Int = 7
    public const val CMD_DUMP_TREE: Int = 8
    public const val CMD_QUIT: Int = 9
    public const val CMD_INSPECT_TREE: Int = 10
    public const val CMD_HIT_TEST: Int = 11
    public const val CMD_INSPECT_GRAPH: Int = 12
    public const val CMD_TRACE_CAPTURE: Int = 13
    public const val CMD_ACT: Int = 14
    public const val CMD_SEMANTIC_SNAPSHOT: Int = 15
    public const val CMD_SEMANTIC_QUERY: Int = 16
    public const val CMD_SEMANTIC_ACT: Int = 17
    public const val CMD_RELOAD_CLASSES: Int = 18

    /**
     * New values for literals of running components: `[19][int len][payload]` on a hot reload
     * connection, answered like a delta DEX. The payload is the number of components, then for each
     * its key and number of literals, and for each literal its ordinal, a byte for its kind (the
     * codes of `HotLiteralTable`), the value it was compiled with and the new one.
     */
    public const val CMD_APPLY_LITERALS: Int = 19

    public const val EVT_TREE_DUMP: Int = 103
    public const val EVT_SNAPSHOT_OK: Int = 104
    public const val EVT_INSPECT_TREE: Int = 105
    public const val EVT_HIT_TEST: Int = 106
    public const val EVT_INSPECT_GRAPH: Int = 107
    public const val EVT_TRACE_DATA: Int = 108
    public const val EVT_ACT_RESULT: Int = 109
    public const val EVT_SEMANTIC_SNAPSHOT: Int = 110
    public const val EVT_SEMANTIC_QUERY: Int = 111
    public const val EVT_SEMANTIC_ACT_RESULT: Int = 112
    public const val EVT_RELOAD_CLASSES_RESULT: Int = 113
}

/**
 * One accepted client connection over an [AgentTransport]. Uses only JDK types so `crow-build`'s
 * headless Robolectric worker can implement it across classloaders via `java.lang.reflect.Proxy`.
 */
public interface AgentConnectionHandle : AutoCloseable {
    /** Stream carrying framed LiveProtocol commands and reload payloads from the client. */
    public val input: InputStream
    /** Stream carrying framed LiveProtocol events and reload reports back to the client. */
    public val output: OutputStream
    /** Configures a read timeout in milliseconds (0 = blocking). */
    public fun setSoTimeout(timeoutMs: Int)
    /**
     * Probes whether the peer has closed the connection without blocking indefinitely (for example
     * via NIO `Selector` on Unix domain sockets, where `setSoTimeout` is ignored).
     */
    public fun isPeerDisconnected(): Boolean
}

/**
 * Pluggable transport seam for [CrowDevAgent] (`AGENTIC-CLOUD.md §5.1`).
 *
 * Android builds use abstract Unix sockets (`LocalServerSocket` with peer-UID checks); headless
 * Robolectric sessions supply a daemon-private Unix domain socket with token authentication from
 * `crow-build` without adding JDK 16+ APIs to `crow-live-android`.
 */
public interface AgentTransport : AutoCloseable {
    /** Blocks until the next authenticated client connects, or throws once closed. */
    public fun accept(): AgentConnectionHandle
}

/** Result returned by a [CodeLoader] when defining a hot-reload delta generation. */
public class LoadedCodeResult(
    public val loader: ClassLoader?,
    public val classNames: Set<String>,
)

/**
 * Pluggable code-loading seam for [CrowDevAgent] (`AGENTIC-CLOUD.md §5.1`).
 *
 * Android builds define DEX bytes via `InMemoryDexClassLoader`; headless Robolectric sessions
 * define JVM `.class` JARs (`CMD_RELOAD_CLASSES`) over the same generation-routed parent loader.
 */
public interface CodeLoader {
    /**
     * Defines all classes in [payload] (either DEX bytes when [isClassJar] is `false` or a JAR of
     * JVM `.class` entries when [isClassJar] is `true`) over [parentLoader], returning the new
     * loader and the set of binary class names it defines.
     */
    public fun load(
        payload: ByteArray,
        parentLoader: ClassLoader,
        isClassJar: Boolean,
    ): LoadedCodeResult
}

/** Where a [CrowDevAgent] listens. */
public sealed class DevAgentEndpoint {
    /**
     * An abstract Unix socket named [name] ([devAgentSocketName] for an app), reached from the host
     * with `adb forward tcp:<port> localabstract:<name>`. Any app on the device can open an
     * abstract socket, and the agent runs code it's sent, so it accepts a connection only from adb
     * (the shell user, or root) or the app itself ([isTrustedDevAgentPeer]).
     */
    public class AbstractSocket(public val name: String) : DevAgentEndpoint()

    /**
     * Loopback TCP on [port] (0 picks a free one), for JVM tests. Any process on the machine can
     * connect to it, so it's never used on a device.
     */
    internal class LoopbackTcp(val port: Int) : DevAgentEndpoint()
}

/** The abstract socket name of [packageName]'s dev agent: unique per app on a device. */
public fun devAgentSocketName(packageName: String): String = "crow-dev:$packageName"

/** An app's agent endpoint: its package's abstract socket (a `pkg:service` process uses `pkg`). */
internal fun defaultDevAgentEndpoint(processName: String): DevAgentEndpoint.AbstractSocket =
    DevAgentEndpoint.AbstractSocket(devAgentSocketName(processName.substringBefore(':')))

internal const val ROOT_UID: Int = 0
internal const val SHELL_UID: Int = 2000

/**
 * Whether a peer running as [peerUid] may drive the agent of an app running as [ownUid]: adb's
 * forwarded connections come from adbd (the shell user, or root after `adb root`), and the app may
 * talk to its own agent. Every other app is refused: the agent loads code it's sent.
 */
internal fun isTrustedDevAgentPeer(peerUid: Int, ownUid: Int): Boolean =
    peerUid == ownUid || peerUid == SHELL_UID || peerUid == ROOT_UID

/** One accepted client's streams (wraps either built-in Android/TCP sockets or an [AgentConnectionHandle]). */
private class AgentConnection(
    val input: InputStream,
    val output: OutputStream,
    private val setSoTimeoutFn: (Int) -> Unit,
    private val disconnectProbeFn: ((BufferedInputStream) -> Boolean)? = null,
    private val closeable: AutoCloseable,
) : AutoCloseable {
    fun setSoTimeout(timeoutMs: Int) = setSoTimeoutFn(timeoutMs)

    fun probeDisconnected(bufferedIn: BufferedInputStream): Boolean? =
        disconnectProbeFn?.invoke(bufferedIn)

    override fun close() = closeable.close()
}

/** A bound listener: [accept] blocks for the next trusted client and throws once closed. */
private interface AgentListener : AutoCloseable {
    fun accept(): AgentConnection
}

private class LocalAgentListener(private val name: String) : AgentListener {
    private val server = LocalServerSocket(name) // the abstract namespace
    @Volatile private var closed = false

    override fun accept(): AgentConnection {
        while (true) {
            val s = server.accept()
            if (closed) {
                s.close()
                throw IllegalStateException("closed")
            }
            val uid = runCatching { s.peerCredentials.uid }.getOrDefault(-1)
            if (!isTrustedDevAgentPeer(uid, Process.myUid())) {
                s.close() // another app on the device: refuse before reading a byte
                continue
            }
            return AgentConnection(
                input = s.inputStream,
                output = s.outputStream,
                setSoTimeoutFn = { ms -> s.soTimeout = ms },
                closeable = s,
            )
        }
    }

    override fun close() {
        closed = true
        // LocalServerSocket.close() doesn't wake a blocked accept() on every Android version: a
        // connection of our own (a trusted uid) does, and accept() then sees [closed].
        runCatching { LocalSocket().use { it.connect(LocalSocketAddress(name)) } }
        runCatching { server.close() }
    }
}

private class TransportAgentListener(private val transport: AgentTransport) : AgentListener {
    override fun accept(): AgentConnection {
        val h = transport.accept()
        return AgentConnection(
            input = h.input,
            output = h.output,
            setSoTimeoutFn = { ms -> h.setSoTimeout(ms) },
            disconnectProbeFn = { _ -> h.isPeerDisconnected() },
            closeable = h,
        )
    }

    override fun close() = transport.close()
}

private class TcpAgentListener(port: Int) : AgentListener {
    private val server = ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"))
    val port: Int
        get() = server.localPort

    override fun accept(): AgentConnection {
        val s = server.accept()
        s.tcpNoDelay = true
        return AgentConnection(
            input = s.getInputStream(),
            output = s.getOutputStream(),
            setSoTimeoutFn = { ms -> s.soTimeout = ms },
            closeable = s,
        )
    }

    override fun close() = server.close()
}

/**
 * Debug-only Android dev agent, listening on [endpoint]: by default the app's abstract Unix socket
 * ([devAgentSocketName]), which only adb and the app itself may connect to. The host reaches it
 * with `adb forward tcp:19876 localabstract:crow-dev:<package>`.
 *
 * Supports two wire frames cleanly on the same connection:
 * 1. **Delta-DEX hot reload (`[int len][dex bytes]` where `len >= 112`):** loads the incoming
 *    `classes.dex` in an [InMemoryDexClassLoader] over the loader of the last delta that applied
 *    (at first [parentClassLoader]), so a class edited by an earlier delta stays the version later
 *    ones link to; discovers compiler-emitted `@HotComponent` bodies, invokes [HotRegistry.reload]
 *     + [flush] on the main thread, and returns a JSON [HotReloadReport] framed as `[int
 *       jsonLen][utf8 bytes]`.
 *    A `CMD_APPLY_LITERALS` frame on the same connection changes literals of running components
 *    instead, with no new code ([HotRegistry.applyLiterals]).
 * 2. **`LiveProtocol` v2 inspection & control commands (`1..99`):** serves `CMD_INSPECT_TREE`,
 *    `CMD_HIT_TEST`, `CMD_INSPECT_GRAPH`, `CMD_TRACE_CAPTURE`, `CMD_DUMP_TREE`, `CMD_SNAPSHOT_PNG`,
 *    and `CMD_ACT` (`tap`/`type`/`scroll`/`back`) so `crow inspect`, `crow mcp`, and coding agents
 *    can query and drive the live Android view tree, reactive graph, and screenshots directly over
 *    `adb forward`.
 */
public class CrowDevAgent(
    private val endpoint: DevAgentEndpoint,
    private val parentClassLoader: ClassLoader =
        CrowDevAgent::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
    private val rootProvider: () -> LNode? = { null },
    private val screenshotProvider: () -> ByteArray? = { null },
    private val mainThreadRunner: (() -> Unit) -> Unit = defaultMainThreadRunner(),
    private val dexBodyLoader: ((ByteArray) -> Map<String, HotBody>)? = null,
    private val actionHandler: ((String) -> String)? = null,
    private val hostProvider: () -> CrowView? = { null },
) : AutoCloseable {
    private var customTransport: AgentTransport? = null
    private var customCodeLoader: CodeLoader? = null
    private var windowProvider: () -> Window? = { null }
    private var headlessMode: Boolean = false
    private var captureOnMainThread: Boolean = false

    /**
     * Secondary constructor allowing [CrowDevAgentStarter] and headless workers to wire [windowProvider],
     * pluggable [transport] / [codeLoader], and [headless] runtime policy (`AGENTIC-CLOUD.md §5.1`).
     */
    public constructor(
        endpoint: DevAgentEndpoint,
        parentClassLoader: ClassLoader =
            CrowDevAgent::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
        rootProvider: () -> LNode? = { null },
        screenshotProvider: () -> ByteArray? = { null },
        mainThreadRunner: (() -> Unit) -> Unit = defaultMainThreadRunner(),
        dexBodyLoader: ((ByteArray) -> Map<String, HotBody>)? = null,
        actionHandler: ((String) -> String)? = null,
        hostProvider: () -> CrowView? = { null },
        windowProvider: () -> Window? = { null },
        transport: AgentTransport? = null,
        codeLoader: CodeLoader? = null,
        headless: Boolean = false,
        captureOnMainThread: Boolean = headless,
    ) : this(
        endpoint = endpoint,
        parentClassLoader = parentClassLoader,
        rootProvider = rootProvider,
        screenshotProvider = screenshotProvider,
        mainThreadRunner = mainThreadRunner,
        dexBodyLoader = dexBodyLoader,
        actionHandler = actionHandler,
        hostProvider = hostProvider,
    ) {
        this.windowProvider = windowProvider
        this.customTransport = transport
        this.customCodeLoader = codeLoader
        this.headlessMode = headless
        this.captureOnMainThread = captureOnMainThread
    }
    private val running = AtomicBoolean(false)

    /**
     * Where the newest version of each reloaded class lives: its name, to the generation and loader
     * of the last applied delta that defined it. Every delta resolves through it, so an edit made
     * by an earlier delta stays what later ones link to. A delta that rolled back never enters it,
     * and a loader nothing routes to any more can be collected.
     */
    private val routes = ConcurrentHashMap<String, Route>()
    private val generations = AtomicInteger(0)
    private val applyLock = Any()
    private var listener: AgentListener? = null
    private var acceptThread: Thread? = null
    private var privateBridgeWindow: WeakReference<SemanticWindow>? = null
    private var privateBridge: AgentBridge? = null

    private val mainCoroutineDispatcher: CoroutineDispatcher =
        object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                mainThreadRunner { block.run() }
            }
        }

    /** The bound loopback TCP port of a test agent ([DevAgentEndpoint.LoopbackTcp]), else -1. */
    @Volatile
    internal var boundPort: Int = -1
        private set

    /** `true` while the listener is open and accepting connections. */
    public val isRunning: Boolean
        get() = running.get()

    /**
     * Binds [endpoint] and begins serving hot-reload and inspection connections on a daemon thread.
     */
    public fun start(): CrowDevAgent {
        if (!running.compareAndSet(false, true)) return this
        val server: AgentListener =
            customTransport?.let { TransportAgentListener(it) }
                ?: when (endpoint) {
                    is DevAgentEndpoint.AbstractSocket -> LocalAgentListener(endpoint.name)
                    is DevAgentEndpoint.LoopbackTcp ->
                        TcpAgentListener(endpoint.port).also { boundPort = it.port }
                }
        listener = server
        val t =
            Thread(
                    {
                        try {
                            while (running.get()) {
                                val client =
                                    try {
                                        server.accept()
                                    } catch (_: Throwable) {
                                        break
                                    }
                                Thread({ handleClient(client) }, "crow-dev-agent-client").apply {
                                    isDaemon = true
                                    start()
                                }
                            }
                        } finally {
                            running.set(false)
                            runCatching { server.close() }
                        }
                    },
                    "crow-dev-agent-accept",
                )
                .apply {
                    isDaemon = true
                    start()
                }
        acceptThread = t
        return this
    }

    /** Stops the listener and closes its socket. Idempotent. */
    override fun close() {
        running.set(false)
        runCatching { listener?.close() }
        listener = null
        acceptThread = null
    }

    private fun handleClient(connection: AgentConnection) {
        try {
            connection.use { conn ->
                val bufferedIn = BufferedInputStream(conn.input)
                val input = DataInputStream(bufferedIn)
                val output = DataOutputStream(BufferedOutputStream(conn.output))

                while (running.get()) {
                    val word =
                        try {
                            input.readInt()
                        } catch (_: Throwable) {
                            return
                        }

                    if (word == DevAgentProtocol.CMD_APPLY_LITERALS) {
                        val payload = readLengthPrefixedBytes(input, MAX_CMD_BYTES)
                        val replyBytes = applyLiterals(payload).encodeToByteArray()
                        output.writeInt(replyBytes.size)
                        output.write(replyBytes)
                        output.flush()
                    } else if (word in 1..99) {
                        handleInspectionLoop(word, conn, bufferedIn, input, output)
                        return
                    } else if (word in MIN_DEX_BYTES..MAX_DEX_BYTES) {
                        val dexBytes = ByteArray(word)
                        input.readFully(dexBytes)
                        val replyJson = applyDeltaDex(dexBytes)
                        val replyBytes = replyJson.encodeToByteArray()
                        output.writeInt(replyBytes.size)
                        output.write(replyBytes)
                        output.flush()
                    } else {
                        val err =
                            """{"ok":false,"error":"Unsupported frame header: $word"}"""
                                .encodeToByteArray()
                        output.writeInt(err.size)
                        output.write(err)
                        output.flush()
                        return
                    }
                }
            }
        } catch (_: Throwable) {
            // Client disconnected or invalid frame; keep accept loop healthy.
        }
    }

    private fun handleInspectionLoop(
        firstCmd: Int,
        conn: AgentConnection,
        bufferedIn: BufferedInputStream,
        input: DataInputStream,
        output: DataOutputStream,
    ) {
        var cmd = firstCmd
        while (true) {
            when (cmd) {
                DevAgentProtocol.CMD_DUMP_TREE -> {
                    val dump = runOnMainSync { AndroidTreeInspector.dumpTree(rootProvider()) }
                    writeFrame(output, DevAgentProtocol.EVT_TREE_DUMP, dump.encodeToByteArray())
                }
                DevAgentProtocol.CMD_SNAPSHOT_PNG -> {
                    val reqBytes = readLengthPrefixedBytes(input, MAX_CMD_BYTES)
                    val payload = handleScreenshotCommand(reqBytes)
                    writeFrame(output, DevAgentProtocol.EVT_SNAPSHOT_OK, payload)
                }
                DevAgentProtocol.CMD_INSPECT_TREE -> {
                    val filterBytes = readLengthPrefixedBytes(input, MAX_CMD_BYTES)
                    val filter =
                        if (filterBytes.isNotEmpty()) filterBytes.decodeToString() else null
                    val json = runOnMainSync {
                        AndroidTreeInspector.inspectTreeJson(rootProvider(), filter)
                    }
                    writeFrame(output, DevAgentProtocol.EVT_INSPECT_TREE, json.encodeToByteArray())
                }
                DevAgentProtocol.CMD_HIT_TEST -> {
                    val x = input.readFloat()
                    val y = input.readFloat()
                    val json = runOnMainSync {
                        AndroidTreeInspector.hitTestJson(rootProvider(), x, y)
                    }
                    writeFrame(output, DevAgentProtocol.EVT_HIT_TEST, json.encodeToByteArray())
                }
                DevAgentProtocol.CMD_INSPECT_GRAPH -> {
                    val filterBytes = readLengthPrefixedBytes(input, MAX_CMD_BYTES)
                    val filter =
                        if (filterBytes.isNotEmpty()) filterBytes.decodeToString() else null
                    val json = runOnMainSync { AndroidTreeInspector.inspectGraphJson(filter) }
                    writeFrame(output, DevAgentProtocol.EVT_INSPECT_GRAPH, json.encodeToByteArray())
                }
                DevAgentProtocol.CMD_TRACE_CAPTURE -> {
                    val durationMs = input.readInt().toLong()
                    val rawJson = AndroidTreeInspector.captureTraceJson(durationMs)
                    val json = if (headlessMode) stripHeadlessTraceDurations(rawJson) else rawJson
                    writeFrame(output, DevAgentProtocol.EVT_TRACE_DATA, json.encodeToByteArray())
                }
                DevAgentProtocol.CMD_ACT -> {
                    val reqBytes = readLengthPrefixedBytes(input, MAX_CMD_BYTES)
                    val reqJson = if (reqBytes.isNotEmpty()) reqBytes.decodeToString() else "{}"
                    val json = runOnMainSync {
                        val res =
                            actionHandler?.invoke(reqJson)
                                ?: AndroidTreeInspector.performActionJson(
                                    rootProvider(),
                                    reqJson,
                                    hostProvider(),
                                )
                        flush()
                        res
                    }
                    writeFrame(output, DevAgentProtocol.EVT_ACT_RESULT, json.encodeToByteArray())
                }
                DevAgentProtocol.CMD_SEMANTIC_SNAPSHOT -> {
                    val reqBytes = readLengthPrefixedBytes(input, MAX_CMD_BYTES)
                    val reqJson = if (reqBytes.isNotEmpty()) reqBytes.decodeToString() else "{}"
                    val json = runOnMainSync { runSemanticRead(AgentTool.SNAPSHOT, reqJson) }
                    writeFrame(
                        output,
                        DevAgentProtocol.EVT_SEMANTIC_SNAPSHOT,
                        json.encodeToByteArray(),
                    )
                }
                DevAgentProtocol.CMD_SEMANTIC_QUERY -> {
                    val reqBytes = readLengthPrefixedBytes(input, MAX_CMD_BYTES)
                    val reqJson = if (reqBytes.isNotEmpty()) reqBytes.decodeToString() else "{}"
                    val json = runOnMainSync { runSemanticRead(AgentTool.QUERY, reqJson) }
                    writeFrame(
                        output,
                        DevAgentProtocol.EVT_SEMANTIC_QUERY,
                        json.encodeToByteArray(),
                    )
                }
                DevAgentProtocol.CMD_SEMANTIC_ACT -> {
                    val reqBytes = readLengthPrefixedBytes(input, MAX_CMD_BYTES)
                    val reqJson = if (reqBytes.isNotEmpty()) reqBytes.decodeToString() else "{}"
                    val json = runSemanticActOffMain(reqJson, conn, bufferedIn) ?: return
                    writeFrame(
                        output,
                        DevAgentProtocol.EVT_SEMANTIC_ACT_RESULT,
                        json.encodeToByteArray(),
                    )
                }
                DevAgentProtocol.CMD_RELOAD_CLASSES -> {
                    val jarBytes = readLengthPrefixedBytes(input, MAX_DEX_BYTES)
                    val replyJson = applyDeltaClasses(jarBytes)
                    writeFrame(
                        output,
                        DevAgentProtocol.EVT_RELOAD_CLASSES_RESULT,
                        replyJson.encodeToByteArray(),
                    )
                }
                DevAgentProtocol.CMD_QUIT -> return
                else -> return
            }
            cmd =
                try {
                    input.readInt()
                } catch (_: Throwable) {
                    return
                }
        }
    }

    private fun readLengthPrefixedBytes(input: DataInputStream, maxBytes: Int): ByteArray {
        val len = input.readInt()
        require(len in 0..maxBytes) { "Invalid command payload length: $len (max $maxBytes)" }
        if (len == 0) return ByteArray(0)
        return ByteArray(len).also { input.readFully(it) }
    }

    private fun writeFrame(output: DataOutputStream, eventId: Int, payload: ByteArray) {
        output.writeInt(eventId)
        output.writeInt(payload.size)
        output.write(payload)
        output.flush()
    }

    /**
     * Loads [dexBytes] into a flat barrier classloader, discovers `@HotComponent` bodies, invokes
     * [HotRegistry.reload] on the main thread, and returns a JSON [HotReloadReport].
     */
    public fun applyDeltaDex(dexBytes: ByteArray): String =
        synchronized(applyLock) {
            val startNanos = System.nanoTime()
            var deltaClasses: Set<String> = emptySet()
            try {
                val loaded =
                    dexBodyLoader?.let { LoadedDelta(it(dexBytes), null, emptySet(), 0) }
                        ?: loadDeltaGeneration(
                            dexBytes,
                            parentClassLoader,
                            routes,
                            generations.incrementAndGet(),
                        )
                deltaClasses = loaded.classNames
                val report = runOnMainSync {
                    val r = HotRegistry.reload(loaded.bodies)
                    flush()
                    r
                }
                if (report.succeeded) {
                    loaded.loader?.let { loader ->
                        for (name in loaded.classNames) routes[name] =
                            Route(loaded.generation, loader)
                    }
                }
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                formatHotReloadReportJson(
                    report,
                    elapsedMs,
                    needsRestart = report.error?.let { needsRestart(it, deltaClasses) } == true,
                )
            } catch (t: Throwable) {
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                val msg = "${t::class.simpleName}: ${t.message ?: "reload failed"}"
                val restart = needsRestart(t, deltaClasses)
                """{"ok":false,"reloadedKeys":[],"remountedSlots":0,"preservedStates":0,"retainedInstances":0,"rolledBackKeys":[],"elapsedMs":$elapsedMs,"error":${quoteJson(msg)},"needsRestart":$restart}"""
            }
        }

    /**
     * Loads a JAR of JVM `.class` files (`CMD_RELOAD_CLASSES`) over the generation-routed
     * [HidingParentClassLoader], discovers `@HotComponent` bodies, invokes [HotRegistry.reload] +
     * [flush] on the main thread, and returns a JSON [HotReloadReport]. Used by headless sessions.
     */
    public fun applyDeltaClasses(jarBytes: ByteArray): String =
        synchronized(applyLock) {
            val startNanos = System.nanoTime()
            var deltaClasses: Set<String> = emptySet()
            try {
                val gen = generations.incrementAndGet()
                val loaded =
                    loadDeltaClassesGeneration(
                        jarBytes = jarBytes,
                        parentClassLoader = parentClassLoader,
                        routes = routes,
                        generation = gen,
                        customLoader = customCodeLoader,
                    )
                deltaClasses = loaded.classNames
                val report = runOnMainSync {
                    val r = HotRegistry.reload(loaded.bodies)
                    flush()
                    r
                }
                if (report.succeeded) {
                    loaded.loader?.let { loader ->
                        for (name in loaded.classNames) routes[name] =
                            Route(loaded.generation, loader)
                    }
                }
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                formatHotReloadReportJson(
                    report,
                    elapsedMs,
                    needsRestart = report.error?.let { needsRestart(it, deltaClasses) } == true,
                )
            } catch (t: Throwable) {
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                val msg = "${t::class.simpleName}: ${t.message ?: "class reload failed"}"
                val restart = needsRestart(t, deltaClasses)
                """{"ok":false,"reloadedKeys":[],"remountedSlots":0,"preservedStates":0,"retainedInstances":0,"rolledBackKeys":[],"elapsedMs":$elapsedMs,"error":${quoteJson(msg)},"needsRestart":$restart}"""
            }
        }

    /**
     * Applies a [DevAgentProtocol.CMD_APPLY_LITERALS] [payload] on the main thread
     * ([HotRegistry.applyLiterals]) and returns a JSON [HotReloadReport].
     */
    public fun applyLiterals(payload: ByteArray): String =
        synchronized(applyLock) {
            val startNanos = System.nanoTime()
            val report =
                try {
                    val literals = readLiterals(payload)
                    runOnMainSync {
                        val r = HotRegistry.applyLiterals(literals)
                        flush()
                        r
                    }
                } catch (t: Throwable) {
                    HotReloadReport(emptyList(), 0, 0, 0, error = t)
                }
            formatHotReloadReportJson(report, (System.nanoTime() - startNanos) / 1_000_000L)
        }

    private fun handleScreenshotCommand(reqBytes: ByteArray): ByteArray {
        val optsText = if (reqBytes.isNotEmpty()) reqBytes.decodeToString().trim() else ""
        val format = extractJsonString(optsText, "format") ?: "png"
        val quality = extractJsonInt(optsText, "quality") ?: WindowCapture.DEFAULT_WEBP_QUALITY
        val nodeTarget = extractJsonString(optsText, "node")?.takeIf { it.isNotBlank() }

        val win = windowProvider()
        if (win == null) {
            if (nodeTarget != null) {
                return """{"ok":false,"error":"No active window available to capture node '$nodeTarget'"}"""
                    .encodeToByteArray()
            }
            return screenshotProvider() ?: ByteArray(0)
        }

        // Collect secret/hidden rects and optional resolved node crop rect on the main thread.
        data class CapturePrep(
            val maskRects: List<Rect>,
            val cropRect: Rect?,
            val errorJson: String?,
        )
        val prep = runOnMainSync {
            val decor = win.peekDecorView()
            val masks =
                if (decor != null) WindowCapture.collectSecretAndHiddenWindowRects(decor)
                else emptyList()
            if (nodeTarget == null) {
                CapturePrep(masks, null, null)
            } else {
                val bridge = resolveSemanticBridgeOnMain()
                val host = hostProvider()
                if (bridge == null || host == null) {
                    CapturePrep(
                        masks,
                        null,
                        """{"ok":false,"error":"No active CrowView window attached"}""",
                    )
                } else {
                    when (val res = bridge.resolveBounds(nodeTarget)) {
                        is AgentResolveResult.Failed ->
                            CapturePrep(
                                masks,
                                null,
                                """{"ok":false,"error":${quoteJson(res.message)}}""",
                            )
                        is AgentResolveResult.Found -> {
                            val loc = IntArray(2)
                            host.getLocationInWindow(loc)
                            val rect =
                                Rect(
                                    loc[0] + res.boundsLeft,
                                    loc[1] + res.boundsTop,
                                    loc[0] + res.boundsRight,
                                    loc[1] + res.boundsBottom,
                                )
                            CapturePrep(masks, rect, null)
                        }
                    }
                }
            }
        }
        if (prep.errorJson != null) {
            return prep.errorJson.encodeToByteArray()
        }

        val captured =
            if (captureOnMainThread) {
                runOnMainSync {
                    WindowCapture.captureWindowImage(
                        window = win,
                        maskRects = prep.maskRects,
                        captureOnMainThread = true,
                        format = format,
                        quality = quality,
                        cropRectInWindow = prep.cropRect,
                    )
                }
            } else {
                WindowCapture.captureWindowImage(
                    window = win,
                    maskRects = prep.maskRects,
                    captureOnMainThread = false,
                    format = format,
                    quality = quality,
                    cropRectInWindow = prep.cropRect,
                )
            }
        return captured ?: ByteArray(0)
    }

    @OptIn(CrowSemanticsSpi::class)
    private fun resolveSemanticBridgeOnMain(): AgentBridge? {
        val host = hostProvider() ?: return null
        val window = semanticWindowOf(host)
        window.agentBridge?.let { return it }
        val existing = privateBridge
        if (existing != null && privateBridgeWindow?.get() === window) {
            return existing
        }
        val created =
            if (headlessMode) {
                createPrivateAgentBridge(
                    window = window,
                    policy = AgentPolicy(timeoutMillis = HEADLESS_AGENT_TIMEOUT_MS),
                    maxSettleFrames = HEADLESS_SETTLE_MAX_FRAMES,
                    useWallClockDeadlines = true,
                )
            } else {
                createPrivateAgentBridge(window)
            }
        privateBridgeWindow = WeakReference(window)
        privateBridge = created
        return created
    }

    private fun runSemanticRead(tool: String, argsJson: String): String {
        val bridge =
            resolveSemanticBridgeOnMain()
                ?: return """{"ok":false,"error":{"message":"No active CrowView window attached"}}"""
        return runBlocking { bridge.call(tool, argsJson) }
    }

    /**
     * Runs `agent_act` from the socket thread by launching a main-thread coroutine (never inside
     * [runOnMainSync]), keeping the main looper free to draw frames and serve approval sheets
     * (AGENT-BRIDGE.md §10). Waits up to the bridge's configured timeout and cancels the coroutine
     * promptly if the client closes the socket. Returns `null` when cancelled by client disconnect.
     */
    private fun runSemanticActOffMain(
        argsJson: String,
        conn: AgentConnection,
        bufferedIn: BufferedInputStream,
    ): String? {
        val bridge =
            runOnMainSync { resolveSemanticBridgeOnMain() }
                ?: return """{"ok":false,"error":{"message":"No active CrowView window attached"}}"""
        val timeoutMs = bridge.timeoutMillis.coerceAtLeast(1_000L)
        val job = Job()
        val resultRef = AtomicReference<String?>(null)
        val errorRef = AtomicReference<Throwable?>(null)
        val doneLatch = CountDownLatch(1)

        CoroutineScope(job + mainCoroutineDispatcher).launch {
            try {
                // No coroutine timeout here: the bridge enforces its own wait deadlines and answers
                // with an actionable message ("waiting for \"Saved\" to appear"). A guard with the
                // same budget raced it and replaced that message with a generic one. The wall-clock
                // backstop below still ends an act the bridge never answers (a hung approval).
                val reply = bridge.call(AgentTool.ACT, argsJson)
                resultRef.set(reply)
            } catch (ce: CancellationException) {
                errorRef.set(ce)
            } catch (t: Throwable) {
                errorRef.set(t)
            } finally {
                doneLatch.countDown()
            }
        }

        // Wall-clock backstop only for a bridge that never answers: well past its own deadline.
        val deadlineNanos = System.nanoTime() + (timeoutMs + ACT_BACKSTOP_GRACE_MS) * 1_000_000L
        while (doneLatch.count > 0L) {
            if (!running.get()) {
                job.cancel()
                doneLatch.await(2_000L, TimeUnit.MILLISECONDS)
                return null
            }
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) {
                job.cancel()
                doneLatch.await(2_000L, TimeUnit.MILLISECONDS)
                return """{"ok":false,"error":{"message":"Timed out after ${timeoutMs}ms waiting for semantic act"}}"""
            }
            if (doneLatch.await(minOf(100L, remainingMs), TimeUnit.MILLISECONDS)) {
                break
            }
            if (isClientDisconnected(conn, bufferedIn)) {
                job.cancel()
                doneLatch.await(2_000L, TimeUnit.MILLISECONDS)
                return null
            }
        }

        val err = errorRef.get()
        if (err is CancellationException) {
            return """{"ok":false,"error":{"message":"Semantic act was cancelled"}}"""
        }
        if (err != null) {
            val msg = "${err::class.simpleName}: ${err.message ?: "semantic act failed"}"
            return """{"ok":false,"error":{"message":${quoteJson(msg)}}}"""
        }
        return resultRef.get()
            ?: """{"ok":false,"error":{"message":"Semantic act returned no result"}}"""
    }

    private fun isClientDisconnected(conn: AgentConnection, input: BufferedInputStream): Boolean {
        conn.probeDisconnected(input)?.let { return it }
        return try {
            conn.setSoTimeout(50)
            input.mark(1)
            val b = input.read()
            if (b == -1) {
                true
            } else {
                input.reset()
                false
            }
        } catch (_: SocketTimeoutException) {
            false
        } catch (e: IOException) {
            // Android LocalSocket surfaces SO_RCVTIMEO expiry as IOException("Try again") / EAGAIN.
            val cause = e.cause
            val isTimeout =
                (cause is ErrnoException && cause.errno == OsConstants.EAGAIN) ||
                    e.message?.contains("Try again", ignoreCase = true) == true
            !isTimeout
        } finally {
            runCatching { conn.setSoTimeout(0) }
        }
    }

    private fun <T> runOnMainSync(block: () -> T): T {
        val resultRef = AtomicReference<T>()
        val errorRef = AtomicReference<Throwable?>()
        val latch = CountDownLatch(1)
        mainThreadRunner {
            try {
                resultRef.set(block())
            } catch (t: Throwable) {
                errorRef.set(t)
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(15, TimeUnit.SECONDS)) {
            throw java.util.concurrent.TimeoutException(
                "Timed out waiting for main-thread dev-agent command"
            )
        }
        errorRef.get()?.let { throw it }
        // resultRef is populated on the main thread before latch.countDown() whenever errorRef is
        // null.
        @Suppress("UNCHECKED_CAST")
        return resultRef.get() as T
    }

    public companion object {
        /** Default host port `adb forward` maps to the agent, matching `AndroidHotReloadClient`. */
        public const val DEFAULT_PORT: Int = 19876

        private const val MIN_DEX_BYTES: Int = 112
        private const val MAX_DEX_BYTES: Int = 64 * 1024 * 1024
        private const val MAX_CMD_BYTES: Int = 4 * 1024 * 1024
        private const val HEADLESS_AGENT_TIMEOUT_MS: Long = 15_000L

        /** How long past the bridge's own act deadline the socket thread waits before giving up. */
        private const val ACT_BACKSTOP_GRACE_MS: Long = 2_000L
        private const val HEADLESS_SETTLE_MAX_FRAMES: Int = 125

        /**
         * Strips wall/GPU timing fields (`tsUs`, `durationUs`) from a trace capture JSON and marks
         * `"headless":true` so headless sessions never emit misleading performance numbers
         * (`AGENTIC-CLOUD.md §5.1`).
         */
        internal fun stripHeadlessTraceDurations(traceJson: String): String {
            var s =
                traceJson
                    .replace(Regex(""",\s*"(?:tsUs|durationUs)"\s*:\s*-?\d+(?:\.\d+)?"""), "")
                    .replace(Regex(""""(?:tsUs|durationUs)"\s*:\s*-?\d+(?:\.\d+)?\s*,\s*"""), "")
            if (s.startsWith("{") && !s.contains("\"headless\"")) {
                s = """{"headless":true,""" + s.substring(1)
            }
            return s
        }

        private fun extractJsonString(json: String, key: String): String? {
            if (json.isEmpty()) return null
            val m = Regex(""""$key"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(json) ?: return null
            return m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")
        }

        private fun extractJsonInt(json: String, key: String): Int? {
            if (json.isEmpty()) return null
            val m = Regex(""""$key"\s*:\s*(-?\d+)""").find(json) ?: return null
            return m.groupValues[1].toIntOrNull()
        }

        /** Reads a [DevAgentProtocol.CMD_APPLY_LITERALS] payload. */
        internal fun readLiterals(payload: ByteArray): Map<String, List<HotLiteral>> {
            val input = DataInputStream(payload.inputStream())
            fun text(): String {
                val size = input.readInt()
                require(size in 0..input.available()) { "Invalid text length: $size" }
                return ByteArray(size).also(input::readFully).decodeToString()
            }
            fun value(kind: Char): Any =
                when (kind) {
                    'i' -> input.readInt()
                    'l' -> input.readLong()
                    'f' -> input.readFloat()
                    'd' -> input.readDouble()
                    'b' -> input.readBoolean()
                    'c' -> input.readChar()
                    's' -> text()
                    else -> throw IOException("Unknown literal kind '$kind'")
                }
            val out = LinkedHashMap<String, List<HotLiteral>>()
            repeat(input.readInt()) {
                val key = text()
                out[key] =
                    List(input.readInt()) {
                        val ordinal = input.readInt()
                        val kind = input.readByte().toInt().toChar()
                        HotLiteral(ordinal, value(kind), value(kind))
                    }
            }
            return out
        }

        internal fun loadDeltaClassesGeneration(
            jarBytes: ByteArray,
            parentClassLoader: ClassLoader,
            routes: Map<String, Route>,
            generation: Int,
            customLoader: CodeLoader? = null,
        ): LoadedDelta {
            val entries = readClassJarEntries(jarBytes)
            val classNames = entries.keys.toSet()
            if (classNames.isEmpty()) {
                return LoadedDelta(emptyMap(), null, classNames, generation)
            }
            val hidingParent =
                HidingParentClassLoader(parentClassLoader, classNames, routes, generation)
            val loader: ClassLoader? =
                if (customLoader != null) {
                    val res = customLoader.load(jarBytes, hidingParent, true)
                    res.loader
                } else {
                    ByteArrayClassLoader(entries, hidingParent)
                }
            if (loader == null) {
                return LoadedDelta(emptyMap(), null, classNames, generation)
            }
            return LoadedDelta(
                discoverHotBodies(loader, classNames),
                loader,
                classNames,
                generation,
            )
        }

        private fun readClassJarEntries(jarBytes: ByteArray): Map<String, ByteArray> {
            val out = LinkedHashMap<String, ByteArray>()
            ZipInputStream(jarBytes.inputStream()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory && entry.name.endsWith(".class")) {
                        val binaryName =
                            entry.name.removeSuffix(".class").replace('/', '.')
                        out[binaryName] = zis.readBytes()
                    }
                    zis.closeEntry()
                }
            }
            return out
        }

        /** Formats a [HotReloadReport] and elapsed duration into the canonical agent JSON reply. */
        public fun formatHotReloadReportJson(
            report: HotReloadReport,
            elapsedMs: Long,
            needsRestart: Boolean = false,
        ): String = buildString {
            append('{')
            append("\"ok\":").append(report.succeeded).append(',')
            append("\"reloadedKeys\":[")
            report.reloadedKeys.forEachIndexed { idx, k ->
                if (idx > 0) append(',')
                append(quoteJson(k))
            }
            append("],\"remountedSlots\":").append(report.remountedSlots).append(',')
            append("\"preservedStates\":").append(report.preservedStates).append(',')
            append("\"retainedInstances\":").append(report.retainedInstances).append(',')
            append("\"rolledBackKeys\":[")
            report.rolledBackKeys.forEachIndexed { idx, k ->
                if (idx > 0) append(',')
                append(quoteJson(k))
            }
            append("],\"elapsedMs\":").append(elapsedMs)
            val err = report.error
            if (err != null) {
                append(",\"error\":").append(quoteJson("${err::class.simpleName}: ${err.message}"))
            } else {
                append(",\"error\":null")
            }
            append(",\"needsRestart\":").append(needsRestart)
            append('}')
        }

        /**
         * Parses all defined class binary names (`pkg.FooKt`) directly from a standard DEX binary's
         * `class_defs`, `type_ids`, and `string_ids` tables without relying on deprecated `DexFile`
         * APIs or hidden reflection.
         */
        public fun parseDexClassNames(dexBytes: ByteArray): List<String> {
            if (dexBytes.size < MIN_DEX_BYTES) return emptyList()
            if (
                dexBytes[0] != 'd'.code.toByte() ||
                    dexBytes[1] != 'e'.code.toByte() ||
                    dexBytes[2] != 'x'.code.toByte() ||
                    dexBytes[3] != '\n'.code.toByte()
            ) {
                return emptyList()
            }
            val buf = ByteBuffer.wrap(dexBytes).order(ByteOrder.LITTLE_ENDIAN)
            val stringIdsSize = buf.getInt(56)
            val stringIdsOff = buf.getInt(60)
            val typeIdsSize = buf.getInt(64)
            val typeIdsOff = buf.getInt(68)
            val classDefsSize = buf.getInt(96)
            val classDefsOff = buf.getInt(100)
            if (classDefsSize <= 0 || classDefsOff <= 0 || typeIdsOff <= 0 || stringIdsOff <= 0) {
                return emptyList()
            }

            val names = ArrayList<String>(classDefsSize)
            for (i in 0 until classDefsSize) {
                val classDefPos = classDefsOff + i * 32
                if (classDefPos + 4 > dexBytes.size) break
                val classIdx = buf.getInt(classDefPos)
                if (classIdx < 0 || classIdx >= typeIdsSize) continue
                val typeIdPos = typeIdsOff + classIdx * 4
                if (typeIdPos + 4 > dexBytes.size) continue
                val descIdx = buf.getInt(typeIdPos)
                if (descIdx < 0 || descIdx >= stringIdsSize) continue
                val stringIdPos = stringIdsOff + descIdx * 4
                if (stringIdPos + 4 > dexBytes.size) continue
                val stringDataOff = buf.getInt(stringIdPos)
                val descriptor = readDexMutf8String(dexBytes, stringDataOff) ?: continue
                if (descriptor.startsWith('L') && descriptor.endsWith(';')) {
                    names.add(descriptor.substring(1, descriptor.length - 1).replace('/', '.'))
                }
            }
            return names
        }

        private fun readDexMutf8String(bytes: ByteArray, offset: Int): String? {
            if (offset < 0 || offset >= bytes.size) return null
            var pos = offset
            // Skip ULEB128 utf16_size prefix.
            var shift = 0
            while (pos < bytes.size && shift < 35) {
                val b = bytes[pos++].toInt() and 0xFF
                if (b and 0x80 == 0) break
                shift += 7
            }
            val start = pos
            while (pos < bytes.size && bytes[pos].toInt() != 0) pos++
            return bytes.copyOfRange(start, pos).decodeToString()
        }

        /**
         * Loads [dexBytes] over [parentClassLoader] (the delta's classes from the delta, everything
         * else from the app: [HidingParentClassLoader]) and discovers all compiler-emitted
         * `@HotComponent` static bodies.
         */
        public fun loadDeltaDexBodies(
            dexBytes: ByteArray,
            parentClassLoader: ClassLoader,
        ): Map<String, HotBody> =
            loadDeltaGeneration(dexBytes, parentClassLoader, emptyMap(), 0).bodies

        /**
         * [loadDeltaDexBodies] as generation [generation], resolving other reloaded classes through
         * [routes], and keeping the delta's loader so later deltas can route to it.
         */
        internal fun loadDeltaGeneration(
            dexBytes: ByteArray,
            parentClassLoader: ClassLoader,
            routes: Map<String, Route>,
            generation: Int,
        ): LoadedDelta {
            val classNames = parseDexClassNames(dexBytes).toSet()
            if (classNames.isEmpty()) return LoadedDelta(emptyMap(), null, classNames, generation)
            val loader =
                InMemoryDexClassLoader(
                    ByteBuffer.wrap(dexBytes),
                    HidingParentClassLoader(parentClassLoader, classNames, routes, generation),
                )
            return LoadedDelta(
                discoverHotBodies(loader, classNames),
                loader,
                classNames,
                generation,
            )
        }

        /**
         * Whether [error] from loading or remounting a delta means the app has to restart: it, or a
         * cause, is a linkage failure (a class that no longer fits the classes around it), an
         * `ArrayStoreException`, or a `ClassCastException` naming one of [deltaClasses] (an object
         * of an old version reaching code that expects the new one). An exception in a static
         * initializer is the app's own error, so its cause decides.
         */
        internal fun needsRestart(error: Throwable, deltaClasses: Set<String>): Boolean {
            var t: Throwable? = error
            var depth = 0
            while (t != null && depth++ < 16) {
                when {
                    t is ExceptionInInitializerError -> {}
                    t is LinkageError || t is ArrayStoreException -> return true
                    t is ClassCastException -> {
                        val message = t.message.orEmpty()
                        if (deltaClasses.any { it in message }) return true
                    }
                }
                t = t.cause
            }
            return false
        }

        /**
         * Discovers `@HotComponent` `<Name>$hotBody(Array<Any?>, UiScope)` static methods in
         * [classNames].
         */
        public fun discoverHotBodies(
            loader: ClassLoader,
            classNames: Collection<String>,
        ): Map<String, HotBody> {
            val result = LinkedHashMap<String, HotBody>()
            for (binaryName in classNames) {
                if ('$' in binaryName) continue
                // A class of the delta that doesn't load or link is a failed reload, not one with
                // fewer components: it propagates, and the delta never becomes a route.
                val cls = loader.loadClass(binaryName)
                val methods = cls.declaredMethods
                for (m in methods) {
                    if (!Modifier.isStatic(m.modifiers)) continue
                    val ann = m.getAnnotation(HotComponent::class.java) ?: continue
                    val params = m.parameterTypes
                    if (
                        params.size != 2 ||
                            params[0] != Array<Any?>::class.java ||
                            params[1] != UiScope::class.java
                    ) {
                        continue
                    }
                    m.isAccessible = true
                    result[ann.key] = HotBody { args, scope ->
                        try {
                            m.invoke(null, args, scope)
                        } catch (e: InvocationTargetException) {
                            throw e.targetException ?: e
                        }
                    }
                }
            }
            return result
        }

        private fun defaultMainThreadRunner(): (() -> Unit) -> Unit = { action ->
            val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
            if (mainLooper == null || Looper.myLooper() == mainLooper) {
                action()
            } else {
                Handler(mainLooper).post(action)
            }
        }
    }
}

/**
 * A loaded delta: its `@HotComponent` bodies, its loader (`null` when it had no classes), the
 * classes it defines, and its generation.
 */
internal class LoadedDelta(
    val bodies: Map<String, HotBody>,
    val loader: ClassLoader?,
    val classNames: Set<String>,
    val generation: Int,
)

/** Where the newest version of a reloaded class lives: the delta generation and its loader. */
internal class Route(val generation: Int, val loader: ClassLoader)

/** ClassLoader backed by in-memory `.class` byte arrays for headless JVM hot reload. */
internal class ByteArrayClassLoader(
    private val classes: Map<String, ByteArray>,
    parent: ClassLoader,
) : ClassLoader(parent) {
    override fun findClass(name: String): Class<*> {
        val bytes = classes[name] ?: throw ClassNotFoundException(name)
        return defineClass(name, bytes, 0, bytes.size)
    }
}

/**
 * The parent of a hot-reload delta's loader (generation [generation]). A class
 * loader asks its parent first, and the app's loader has older versions of the delta's classes
 * ([deltaClasses]), so those are hidden here and load from the delta itself, unless a newer
 * generation has replaced one since ([routes]). Every other class comes from the delta that last
 * defined it, else from [app], so new code shares the latest version of each edited class and the
 * app's types and state. Resources always come from the app.
 */
internal class HidingParentClassLoader(
    private val app: ClassLoader,
    private val deltaClasses: Set<String>,
    private val routes: Map<String, Route> = emptyMap(),
    private val generation: Int = 0,
) : ClassLoader(null) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        val route = routes[name]
        if (name in deltaClasses) {
            if (route != null && route.generation > generation) return route.loader.loadClass(name)
            throw ClassNotFoundException("$name is in the hot-reload delta")
        }
        return route?.loader?.loadClass(name) ?: app.loadClass(name)
    }

    override fun getResource(name: String): java.net.URL? = app.getResource(name)

    override fun getResources(name: String): java.util.Enumeration<java.net.URL> =
        app.getResources(name)
}

/**
 * Attaches and starts a process-scoped [CrowDevAgent] on this [ProcessHost] under
 * [CrowDevAgentKey], listening on the app's abstract socket ([devAgentSocketName] of its package)
 * unless [endpoint] says otherwise.
 *
 * The agent is automatically closed when [ProcessHost.owner] is disposed. Intended for debug builds
 * only. [screenshotProvider] runs on the agent's socket thread, not the main thread, so it can wait
 * for a frame copy (as `crow dev` builds do with `PixelCopy`).
 */
public fun ProcessHost.attachDevAgent(
    endpoint: DevAgentEndpoint = defaultDevAgentEndpoint(processName),
    rootProvider: () -> LNode? = { null },
    screenshotProvider: () -> ByteArray? = { null },
    hostProvider: () -> CrowView? = { null },
    actionHandler: ((String) -> String)? = null,
): CrowDevAgent =
    getOrPut(CrowDevAgentKey) {
        CrowDevAgent(
                endpoint = endpoint,
                rootProvider = rootProvider,
                screenshotProvider = screenshotProvider,
                actionHandler = actionHandler,
                hostProvider = hostProvider,
            )
            .start()
    }
