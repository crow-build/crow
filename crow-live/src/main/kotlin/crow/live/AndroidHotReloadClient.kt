package crow.live

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files

/**
 * Android hot-reload pusher built on [WarmK2Compiler]: compiles edited `.kt` files with
 * `hotReload=true`, runs `d8` into a compact delta `classes.dex`, and streams it over an `adb
 * forward` TCP socket to the on-device `CrowDevAgent`.
 *
 * When [keepAlive] is enabled, consecutive [pushDexBytes] calls reuse a persistent loopback TCP
 * connection to `CrowDevAgent` with automatic single-retry reconnect on broken pipe / EOF,
 * eliminating per-reload TCP setup latency.
 */
public class AndroidHotReloadClient(
    private val compiler: WarmK2Compiler,
    private val androidSdkDir: File = defaultAndroidSdk(),
    private val port: Int = 19876,
    private val host: String = "127.0.0.1",
    private val keepAlive: Boolean = true,
) : AutoCloseable {
    private var customSocketFactory: (() -> Socket)? = null

    /**
     * Secondary constructor accepting a custom [socketFactory] (for example, direct ADB protocol
     * sockets via `host:transport:<serial>` + `localabstract:crow-dev:<appId>` without `adb
     * forward`).
     */
    public constructor(
        compiler: WarmK2Compiler,
        androidSdkDir: File = defaultAndroidSdk(),
        port: Int = 19876,
        host: String = "127.0.0.1",
        keepAlive: Boolean = true,
        socketFactory: (() -> Socket)? = null,
    ) : this(compiler, androidSdkDir, port, host, keepAlive) {
        this.customSocketFactory = socketFactory
    }
    /** Backward-compatible constructor accepting `(compiler, androidSdkDir, port)`. */
    public constructor(
        compiler: WarmK2Compiler,
        androidSdkDir: File = defaultAndroidSdk(),
        port: Int = 19876,
    ) : this(
        compiler = compiler,
        androidSdkDir = androidSdkDir,
        port = port,
        host = "127.0.0.1",
        keepAlive = true,
    )

    /** Timing and status result of pushing a delta DEX to an Android device. */
    public data class PushResult(
        public val ok: Boolean,
        public val compileMs: Long,
        public val dexMs: Long,
        public val pushMs: Long,
        public val dexBytes: Int,
        public val message: String,
    )

    /** Result of pushing a pre-built delta DEX payload over the wire to `CrowDevAgent`. */
    public data class DexPushReply(
        public val ok: Boolean,
        public val pushMs: Long,
        public val replyJson: String,
        public val reusedConnection: Boolean,
    )

    private val socketLock = Any()
    private var cachedSocket: Socket? = null
    private var cachedOut: DataOutputStream? = null
    private var cachedIn: DataInputStream? = null

    /**
     * Compiles [sourceFiles], converts to `classes.dex` via `d8`, and streams to `[host]:[port]`.
     */
    public fun pushDelta(sourceFiles: List<File>, minSdk: Int = 26): PushResult {
        val compiled = compiler.compile("crow_android_delta", sourceFiles, hotReload = true)
        if (compiled is CompileResult.Failure) {
            return PushResult(
                ok = false,
                compileMs = compiled.durationMs,
                dexMs = 0,
                pushMs = 0,
                dexBytes = 0,
                message = errorSummary(compiled.diagnostics),
            )
        }
        val ok = compiled as CompileResult.Success
        val dexStart = System.nanoTime()
        val tmpDir = Files.createTempDirectory("crow-dex-").toFile()
        try {
            val classFiles = ArrayList<File>()
            for ((binName, bytes) in ok.classes) {
                val f = File(tmpDir, binName.replace('.', '/') + ".class")
                f.parentFile.mkdirs()
                f.writeBytes(bytes)
                classFiles.add(f)
            }
            val dexOut = File(tmpDir, "dex").apply { mkdirs() }
            val d8Bin =
                findD8Binary(androidSdkDir)
                    ?: return PushResult(
                        ok = false,
                        compileMs = ok.durationMs,
                        dexMs = 0,
                        pushMs = 0,
                        dexBytes = 0,
                        message =
                            "Android build-tools `d8` not found under ${androidSdkDir.absolutePath}",
                    )
            val proc =
                ProcessBuilder(
                        listOf(
                            d8Bin.absolutePath,
                            "--min-api",
                            minSdk.toString(),
                            "--output",
                            dexOut.absolutePath,
                        ) + classFiles.map { it.absolutePath }
                    )
                    .redirectErrorStream(true)
                    .start()
            val d8Out = proc.inputStream.bufferedReader().readText()
            val rc = proc.waitFor()
            val dexMs = (System.nanoTime() - dexStart) / 1_000_000L
            val dexFile = File(dexOut, "classes.dex")
            if (rc != 0 || !dexFile.isFile) {
                return PushResult(false, ok.durationMs, dexMs, 0, 0, "d8 failed ($rc): $d8Out")
            }
            val dexBytes = dexFile.readBytes()
            val pushed = pushDexBytes(dexBytes)
            return PushResult(
                pushed.ok,
                ok.durationMs,
                dexMs,
                pushed.pushMs,
                dexBytes.size,
                pushed.replyJson,
            )
        } catch (t: Throwable) {
            return PushResult(false, ok.durationMs, 0, 0, 0, "${t::class.simpleName}: ${t.message}")
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    /**
     * Streams a pre-built [dexBytes] payload to `CrowDevAgent` at `[host]:[port]`.
     *
     * Reuses a persistent keep-alive TCP socket when [keepAlive] is `true`, automatically closing
     * and reconnecting once if the cached socket encounters broken pipe / EOF.
     */
    public fun pushDexBytes(dexBytes: ByteArray): DexPushReply =
        synchronized(socketLock) {
            require(dexBytes.size in MIN_DEX_BYTES..MAX_DEX_BYTES) {
                "Delta DEX payload size ${dexBytes.size} out of bounds ($MIN_DEX_BYTES..$MAX_DEX_BYTES)"
            }
            val pushStart = System.nanoTime()
            if (!keepAlive) {
                return@synchronized try {
                    val reply =
                        openSocket().use { sock ->
                            val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                            val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
                            sendAndReadReply(out, inp, dexBytes)
                        }
                    val pushMs = (System.nanoTime() - pushStart) / 1_000_000L
                    DexPushReply(
                        ok = true,
                        pushMs = pushMs,
                        replyJson = reply,
                        reusedConnection = false,
                    )
                } catch (t: Throwable) {
                    val pushMs = (System.nanoTime() - pushStart) / 1_000_000L
                    DexPushReply(
                        ok = false,
                        pushMs = pushMs,
                        replyJson = "${t::class.simpleName}: ${t.message}",
                        reusedConnection = false,
                    )
                }
            }

            // Keep-alive path: attempt existing socket first, reconnect once on IO failure.
            val existingSock = cachedSocket
            val existingOut = cachedOut
            val existingIn = cachedIn
            if (
                existingSock != null &&
                    !existingSock.isClosed &&
                    existingSock.isConnected &&
                    existingOut != null &&
                    existingIn != null
            ) {
                try {
                    val reply = sendAndReadReply(existingOut, existingIn, dexBytes)
                    val pushMs = (System.nanoTime() - pushStart) / 1_000_000L
                    return@synchronized DexPushReply(
                        ok = true,
                        pushMs = pushMs,
                        replyJson = reply,
                        reusedConnection = true,
                    )
                } catch (_: IOException) {
                    closeCachedSocketLocked()
                }
            }

            try {
                val sock = openSocket()
                val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
                cachedSocket = sock
                cachedOut = out
                cachedIn = inp
                val reply = sendAndReadReply(out, inp, dexBytes)
                val pushMs = (System.nanoTime() - pushStart) / 1_000_000L
                DexPushReply(
                    ok = true,
                    pushMs = pushMs,
                    replyJson = reply,
                    reusedConnection = false,
                )
            } catch (t: Throwable) {
                closeCachedSocketLocked()
                val pushMs = (System.nanoTime() - pushStart) / 1_000_000L
                DexPushReply(
                    ok = false,
                    pushMs = pushMs,
                    replyJson = "${t::class.simpleName}: ${t.message}",
                    reusedConnection = false,
                )
            }
        }

    /** Closes any cached keep-alive TCP connection cleanly. Idempotent. */
    override fun close() {
        synchronized(socketLock) {
            closeCachedSocketLocked()
        }
    }

    private fun openSocket(): Socket {
        customSocketFactory?.let { factory ->
            return factory().apply {
                soTimeout = READ_TIMEOUT_MS
                tcpNoDelay = true
                keepAlive = true
            }
        }
        val targetHost = this.host
        val targetPort = this.port
        return Socket().apply {
            connect(InetSocketAddress(targetHost, targetPort), CONNECT_TIMEOUT_MS)
            soTimeout = READ_TIMEOUT_MS
            tcpNoDelay = true
            keepAlive = true
        }
    }

    private fun sendAndReadReply(
        out: DataOutputStream,
        inp: DataInputStream,
        dexBytes: ByteArray,
    ): String {
        out.writeInt(dexBytes.size)
        out.write(dexBytes)
        out.flush()
        val len = inp.readInt()
        if (len !in 0..MAX_REPLY_BYTES) {
            throw IOException(
                "Invalid CrowDevAgent reply frame length: $len (max $MAX_REPLY_BYTES)"
            )
        }
        return ByteArray(len).also { if (len > 0) inp.readFully(it) }.decodeToString()
    }

    private fun closeCachedSocketLocked() {
        cachedOut?.let { out ->
            runCatching {
                out.writeInt(LiveProtocol.CMD_QUIT)
                out.flush()
            }
        }
        runCatching { cachedSocket?.close() }
        cachedSocket = null
        cachedOut = null
        cachedIn = null
    }

    private fun findD8Binary(sdk: File): File? {
        val bt = File(sdk, "build-tools")
        if (!bt.isDirectory) return null
        return bt.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedByDescending { it.name }
            ?.map { File(it, "d8") }
            ?.firstOrNull { it.isFile && it.canExecute() }
    }

    public companion object {
        private const val MIN_DEX_BYTES: Int = 112
        private const val MAX_DEX_BYTES: Int = 64 * 1024 * 1024
        private const val MAX_REPLY_BYTES: Int = 4 * 1024 * 1024
        private const val CONNECT_TIMEOUT_MS: Int = 3_000
        private const val READ_TIMEOUT_MS: Int = 15_000

        private fun defaultAndroidSdk(): File {
            val env = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
            if (env != null) return File(env)
            return File(System.getProperty("user.home"), "Library/Android/sdk")
        }
    }
}
