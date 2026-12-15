package crow.build.headless

import crow.live.LiveProtocol
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Viewport & system-bar geometry for a `crow dev --headless` session (`AGENTIC-CLOUD.md §5.1`).
 *
 * Defaults to a `phone` profile (`411x914 dp`) at `1.5f` density (`240 dpi`) so screenshots stay
 * crisp for agents while using ~3× less memory and bandwidth than `3.0f`.
 */
public data class HeadlessDeviceProfile(
    public val name: String,
    public val widthDp: Int,
    public val heightDp: Int,
    public val density: Float = DEFAULT_DENSITY,
    public val statusBarDp: Int = DEFAULT_STATUS_BAR_DP,
    public val navBarDp: Int = DEFAULT_NAV_BAR_DP,
    public val darkTheme: Boolean = false,
    public val locale: String = "en-US",
    public val fontScale: Float = 1.0f,
) {
    /** Width in physical pixels at [density]. */
    public val widthPx: Int
        get() = (widthDp * density + 0.5f).toInt().coerceAtLeast(1)

    /** Height in physical pixels at [density]. */
    public val heightPx: Int
        get() = (heightDp * density + 0.5f).toInt().coerceAtLeast(1)

    /** Android DPI bucket closest to [density] (160 dpi = 1.0x). */
    public val densityDpi: Int
        get() = (density * 160f + 0.5f).toInt().coerceIn(120, 640)

    /** Robolectric qualifier string matching this profile's viewport, density, locale, and theme. */
    public fun toRobolectricQualifiers(): String {
        val loc =
            locale.trim().ifBlank { "en-US" }.let { tag ->
                val parts = tag.replace('_', '-').split('-')
                if (parts.size >= 2 && parts[1].length == 2) {
                    "${parts[0].lowercase()}-r${parts[1].uppercase()}"
                } else {
                    parts[0].lowercase()
                }
            }
        val night = if (darkTheme) "night" else "notnight"
        val orient = if (widthDp > heightDp) "land" else "port"
        return "$loc-w${widthDp}dp-h${heightDp}dp-$orient-$night-${densityDpi}dpi"
    }

    public companion object {
        /** Default headless density (`1.5x` = 240 dpi) per `AGENTIC-CLOUD.md §5.0`. */
        public const val DEFAULT_DENSITY: Float = 1.5f
        public const val DEFAULT_STATUS_BAR_DP: Int = 24
        public const val DEFAULT_NAV_BAR_DP: Int = 24

        /** Resolves a named profile (`phone`, `tablet`, `foldable`, `small`) or custom `WxH` size. */
        public fun resolve(
            device: String? = null,
            size: String? = null,
            density: Float? = null,
            darkTheme: Boolean = false,
            locale: String = "en-US",
            fontScale: Float = 1.0f,
        ): HeadlessDeviceProfile {
            val base =
                when (device?.trim()?.lowercase()?.ifEmpty { "phone" } ?: "phone") {
                    "phone" -> HeadlessDeviceProfile("phone", 411, 914)
                    "tablet" -> HeadlessDeviceProfile("tablet", 1024, 768)
                    "foldable" -> HeadlessDeviceProfile("foldable", 673, 841)
                    "small" -> HeadlessDeviceProfile("small", 360, 640)
                    else ->
                        throw IllegalArgumentException(
                            "Unknown headless device profile '$device' (expected phone, tablet, foldable, or small)"
                        )
                }
            val (w, h, finalName) =
                if (!size.isNullOrBlank()) {
                    val m =
                        Regex("""^\s*(\d+)\s*[xX]\s*(\d+)\s*$""").matchEntire(size)
                            ?: throw IllegalArgumentException(
                                "Invalid --size '$size' (expected <width>x<height> dp, e.g. 411x914)"
                            )
                    val parsedW = m.groupValues[1].toInt()
                    val parsedH = m.groupValues[2].toInt()
                    require(parsedW in 160..4096 && parsedH in 160..4096) {
                        "Invalid --size '${parsedW}x${parsedH}': dimensions must be between 160 and 4096 dp"
                    }
                    Triple(parsedW, parsedH, "${parsedW}x${parsedH}")
                } else {
                    Triple(base.widthDp, base.heightDp, base.name)
                }
            val finalDensity = density ?: DEFAULT_DENSITY
            require(finalDensity.isFinite() && finalDensity in 0.5f..5.0f) {
                "Invalid --density '$finalDensity': must be between 0.5 and 5.0"
            }
            require(fontScale.isFinite() && fontScale in 0.5f..3.0f) {
                "Invalid fontScale '$fontScale': must be between 0.5 and 3.0"
            }
            return HeadlessDeviceProfile(
                name = finalName,
                widthDp = w,
                heightDp = h,
                density = finalDensity,
                statusBarDp = base.statusBarDp,
                navBarDp = base.navBarDp,
                darkTheme = darkTheme,
                locale = locale.ifBlank { "en-US" },
                fontScale = fontScale,
            )
        }
    }
}

/** Lifecycle states for a managed `crow dev --headless` session (`AGENTIC-CLOUD.md §5.1`). */
public enum class HeadlessSessionStatus(public val wireName: String) {
    STARTING("starting"),
    RUNNING("running"),
    CHECKPOINTED("checkpointed"),
    CRASHED("crashed"),
    STOPPED("stopped"),
}

/**
 * Daemon-private Unix domain socket paths, `0700` ownership verification, and per-session token
 * authentication for headless sessions (`AGENTIC-CLOUD.md §5.1`).
 */
public object HeadlessSessionSocket {
    /**
     * Conservative `sun_path` limit (macOS `sockaddr_un.sun_path` is 104 bytes including NUL; Linux
     * is 108 bytes). Any path >= 100 UTF-8 bytes falls back to `/tmp/crow-<uid>/`.
     */
    internal const val MAX_SUN_PATH_BYTES: Int = 100
    internal const val CHANNEL_LIVE: String = "LIVE"
    internal const val CHANNEL_CTRL: String = "CTRL"
    internal const val GRACE_TIMEOUT_MS: Long = 15_000L
    internal const val CONTROL_FAST_TIMEOUT_MS: Long = 15_000L
    internal const val CONTROL_STOP_TIMEOUT_MS: Long = 10_000L
    internal const val CONTROL_DEFAULT_TIMEOUT_MS: Long = 30_000L
    internal const val CONTROL_CHECKPOINT_TIMEOUT_MS: Long = 35_000L
    internal const val LIVE_DEFAULT_TIMEOUT_MS: Long = 30_000L
    internal const val LIVE_SCREENSHOT_TIMEOUT_MS: Long = 45_000L
    internal const val LIVE_RELOAD_TIMEOUT_MS: Long = 45_000L
    internal const val LIVE_ACT_DEFAULT_TIMEOUT_MS: Long = 35_000L
    internal const val LIVE_ACT_WAIT_DEFAULT_TIMEOUT_MS: Long = 5 * 60_000L + GRACE_TIMEOUT_MS
    internal const val LIVE_ACT_MAX_TIMEOUT_MS: Long = 10 * 60_000L + GRACE_TIMEOUT_MS
    private const val MAX_FRAME_BYTES: Int = 32 * 1024 * 1024
    private val rng = SecureRandom()
    private val deadlineScheduler: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "crow-headless-deadline").apply { isDaemon = true }
        }
    }

    /** Generates a 32-byte (64 hex char) random session authentication token. */
    public fun generateToken(): String {
        val bytes = ByteArray(32)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Resolves a safe socket path under `<crowHome>/sessions/<sessionId>.sock`, falling back to
     * `/tmp/crow-<uid>/<sessionId>.sock` whenever the preferred path would exceed `sun_path`.
     */
    public fun resolveSocketPath(
        crowHome: File,
        sessionId: String,
        uid: String = currentPosixUid(),
    ): Path {
        val safeId = sessionId.replace(Regex("""[^A-Za-z0-9._-]"""), "_").take(32)
        val primaryDir = File(crowHome, "sessions").toPath().toAbsolutePath().normalize()
        val primary = primaryDir.resolve("$safeId.sock")
        if (primary.toString().encodeToByteArray().size <= MAX_SUN_PATH_BYTES) {
            return primary
        }
        val fallbackDir = Path.of("/tmp", "crow-$uid")
        return fallbackDir.resolve("$safeId.sock")
    }

    /**
     * Ensures [dir] exists, is NOT a symlink, is a real directory owned by the current user, and
     * has strict `0700` POSIX permissions (`rwx------`).
     */
    public fun ensurePrivateSocketDir(dir: Path) {
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(dir)) {
                throw SecurityException("Refusing symlinked headless socket directory: $dir")
            }
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                throw SecurityException("Headless socket directory path is not a directory: $dir")
            }
        } else {
            Files.createDirectories(dir)
        }
        val isPosix =
            try {
                dir.fileSystem.supportedFileAttributeViews().contains("posix")
            } catch (_: Throwable) {
                false
            }
        if (isPosix) {
            val perms =
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                )
            Files.setPosixFilePermissions(dir, perms)
            val actualPerms = Files.getPosixFilePermissions(dir, LinkOption.NOFOLLOW_LINKS)
            if (actualPerms != perms) {
                throw SecurityException(
                    "Headless socket directory $dir must be 0700 (actual: $actualPerms)"
                )
            }
            val expectedUid = currentPosixUid().toIntOrNull()
            if (expectedUid != null) {
                val actualUid =
                    runCatching { Files.getAttribute(dir, "unix:uid", LinkOption.NOFOLLOW_LINKS) as? Int }
                        .getOrNull()
                if (actualUid != null && actualUid != expectedUid) {
                    throw SecurityException(
                        "Headless socket directory $dir is owned by uid $actualUid (expected $expectedUid)"
                    )
                }
            }
        }
    }

    internal fun currentPosixUid(): String {
        val envUid = System.getenv("UID")?.trim()?.takeIf { it.all(Char::isDigit) }
        if (envUid != null) return envUid
        return runCatching {
            val proc = ProcessBuilder("id", "-u").redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            out.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        }
            .getOrNull() ?: System.getProperty("user.name", "user").replace(Regex("""[^A-Za-z0-9_-]"""), "_")
    }

    /** Sends one JSON control command over the `"CTRL"` sub-channel and parses the JSON reply. */
    public fun sendControl(
        socketPath: Path,
        token: String,
        command: Map<String, Any?>,
    ): Map<String, Any?> =
        sendControl(
            socketPath = socketPath,
            token = token,
            command = command,
            timeoutMs = controlDeadlineMs(command),
        )

    internal fun sendControl(
        socketPath: Path,
        token: String,
        command: Map<String, Any?>,
        timeoutMs: Long,
    ): Map<String, Any?> {
        val cmdName =
            (command["cmd"] as? String)?.takeIf { it.isNotBlank() }?.let { "control '$it'" }
                ?: "control command"
        return withAuthenticatedChannelDeadline(
            socketPath = socketPath,
            token = token,
            channelType = CHANNEL_CTRL,
            commandName = cmdName,
            timeoutMs = timeoutMs,
        ) { ch, timedOut ->
            val payload = (WorkerJson.encode(command) + "\n").encodeToByteArray()
            writeFully(ch, payload)
            val reader = Channels.newInputStream(ch).bufferedReader(Charsets.UTF_8)
            val line = reader.readLine()
            if (line == null) {
                if (timedOut.get()) throw timeoutException(cmdName, timeoutMs)
                throw IOException("Headless session closed control connection before replying to $cmdName")
            }
            WorkerJson.parseObject(line)
        }
    }

    /** Executes one binary `LiveProtocol` command over the `"LIVE"` sub-channel. */
    public fun <T> exchangeLive(
        socketPath: Path,
        token: String,
        block: (DataOutputStream, DataInputStream) -> T,
    ): T =
        exchangeLive(
            socketPath = socketPath,
            token = token,
            commandName = "live command",
            timeoutMs = LIVE_DEFAULT_TIMEOUT_MS,
            block = block,
        )

    internal fun <T> exchangeLive(
        socketPath: Path,
        token: String,
        commandName: String,
        timeoutMs: Long,
        block: (DataOutputStream, DataInputStream) -> T,
    ): T =
        withAuthenticatedChannelDeadline(
            socketPath = socketPath,
            token = token,
            channelType = CHANNEL_LIVE,
            commandName = commandName,
            timeoutMs = timeoutMs,
        ) { ch, timedOut ->
            val out = DataOutputStream(BufferedOutputStream(Channels.newOutputStream(ch)))
            val inp = DataInputStream(BufferedInputStream(Channels.newInputStream(ch)))
            try {
                block(out, inp)
            } finally {
                if (!timedOut.get()) {
                    try {
                        out.writeInt(LiveProtocol.CMD_QUIT)
                        out.flush()
                    } catch (_: Throwable) {}
                }
            }
        }

    /** Sends `CMD_RELOAD_CLASSES` with a `.class` JAR and returns the raw JSON report. */
    public fun reloadClasses(socketPath: Path, token: String, jarBytes: ByteArray): String =
        exchangeLive(socketPath, token, "reloadClasses", LIVE_RELOAD_TIMEOUT_MS) { out, inp ->
            out.writeInt(LiveProtocol.CMD_RELOAD_CLASSES)
            out.writeInt(jarBytes.size)
            out.write(jarBytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_RELOAD_CLASSES_RESULT).decodeToString()
        }

    /** Sends `CMD_SEMANTIC_SNAPSHOT` over the headless Unix socket. */
    public fun semanticSnapshot(socketPath: Path, token: String, argsJson: String = "{}"): String =
        exchangeLive(socketPath, token, "semanticSnapshot", LIVE_DEFAULT_TIMEOUT_MS) { out, inp ->
            out.writeInt(LiveProtocol.CMD_SEMANTIC_SNAPSHOT)
            val bytes = argsJson.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_SEMANTIC_SNAPSHOT).decodeToString()
        }

    /** Sends `CMD_SEMANTIC_QUERY` over the headless Unix socket. */
    public fun semanticQuery(socketPath: Path, token: String, argsJson: String = "{}"): String =
        exchangeLive(socketPath, token, "semanticQuery", LIVE_DEFAULT_TIMEOUT_MS) { out, inp ->
            out.writeInt(LiveProtocol.CMD_SEMANTIC_QUERY)
            val bytes = argsJson.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_SEMANTIC_QUERY).decodeToString()
        }

    /** Sends `CMD_SEMANTIC_ACT` over the headless Unix socket. */
    public fun semanticAct(socketPath: Path, token: String, argsJson: String): String =
        exchangeLive(socketPath, token, "semanticAct", semanticActDeadlineMs(argsJson)) { out, inp ->
            out.writeInt(LiveProtocol.CMD_SEMANTIC_ACT)
            val bytes = argsJson.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_SEMANTIC_ACT_RESULT).decodeToString()
        }

    /** Sends `CMD_SNAPSHOT_PNG` with optional JSON options (`format`, `quality`, `node`). */
    public fun screenshot(socketPath: Path, token: String, optionsJson: String = ""): ByteArray =
        exchangeLive(socketPath, token, "screenshot", LIVE_SCREENSHOT_TIMEOUT_MS) { out, inp ->
            out.writeInt(LiveProtocol.CMD_SNAPSHOT_PNG)
            val bytes = optionsJson.encodeToByteArray()
            out.writeInt(bytes.size)
            if (bytes.isNotEmpty()) out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_SNAPSHOT_OK)
        }

    /** Sends `CMD_INSPECT_TREE` over the headless Unix socket. */
    public fun inspectTree(socketPath: Path, token: String, filter: String? = null): String =
        exchangeLive(socketPath, token, "inspectTree", LIVE_DEFAULT_TIMEOUT_MS) { out, inp ->
            out.writeInt(LiveProtocol.CMD_INSPECT_TREE)
            val bytes = filter?.encodeToByteArray() ?: ByteArray(0)
            out.writeInt(bytes.size)
            if (bytes.isNotEmpty()) out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_INSPECT_TREE).decodeToString()
        }

    /** Sends `CMD_INSPECT_GRAPH` over the headless Unix socket. */
    public fun inspectGraph(socketPath: Path, token: String, filter: String? = null): String =
        exchangeLive(socketPath, token, "inspectGraph", LIVE_DEFAULT_TIMEOUT_MS) { out, inp ->
            out.writeInt(LiveProtocol.CMD_INSPECT_GRAPH)
            val bytes = filter?.encodeToByteArray() ?: ByteArray(0)
            out.writeInt(bytes.size)
            if (bytes.isNotEmpty()) out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_INSPECT_GRAPH).decodeToString()
        }

    /** Sends `CMD_HIT_TEST` over the headless Unix socket. */
    public fun hitTest(socketPath: Path, token: String, x: Float, y: Float): String =
        exchangeLive(socketPath, token, "hitTest", LIVE_DEFAULT_TIMEOUT_MS) { out, inp ->
            out.writeInt(LiveProtocol.CMD_HIT_TEST)
            out.writeFloat(x)
            out.writeFloat(y)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_HIT_TEST).decodeToString()
        }

    /** Sends `CMD_TRACE_CAPTURE` over the headless Unix socket (durations stripped in headless mode). */
    public fun captureTrace(socketPath: Path, token: String, durationMs: Int): String =
        exchangeLive(socketPath, token, "captureTrace", traceDeadlineMs(durationMs)) { out, inp ->
            out.writeInt(LiveProtocol.CMD_TRACE_CAPTURE)
            out.writeInt(durationMs)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_TRACE_DATA).decodeToString()
        }

    /** Sends legacy `CMD_ACT` over the headless Unix socket. */
    public fun act(socketPath: Path, token: String, actionJson: String): String =
        exchangeLive(socketPath, token, "act", LIVE_DEFAULT_TIMEOUT_MS) { out, inp ->
            out.writeInt(LiveProtocol.CMD_ACT)
            val bytes = actionJson.encodeToByteArray()
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
            readExpectedBytes(inp, LiveProtocol.EVT_ACT_RESULT).decodeToString()
        }

    internal fun controlDeadlineMs(command: Map<String, Any?>): Long =
        when (command["cmd"] as? String) {
            "status",
            "logs" -> CONTROL_FAST_TIMEOUT_MS
            "stop" -> CONTROL_STOP_TIMEOUT_MS
            "checkpoint" -> CONTROL_CHECKPOINT_TIMEOUT_MS
            "clock" ->
                when (command["action"] as? String) {
                    "freeze",
                    "unfreeze" -> CONTROL_FAST_TIMEOUT_MS
                    "advance" -> {
                        val advanceMs =
                            ((command["ms"] as? Number)?.toLong() ?: 0L).coerceIn(0L, 60_000L)
                        maxOf(CONTROL_DEFAULT_TIMEOUT_MS, advanceMs + GRACE_TIMEOUT_MS)
                    }
                    else -> CONTROL_DEFAULT_TIMEOUT_MS
                }
            "config",
            "permissions" -> CONTROL_DEFAULT_TIMEOUT_MS
            else -> CONTROL_DEFAULT_TIMEOUT_MS
        }

    internal fun semanticActDeadlineMs(argsJson: String): Long {
        val parsed = runCatching { WorkerJson.parseObject(argsJson) }.getOrNull()
        val topTimeout =
            ((parsed?.get("timeoutMs") ?: parsed?.get("timeoutMillis")) as? Number)
                ?.toLong()
                ?.coerceAtLeast(0L)
                ?: 0L
        val steps = parsed?.get("steps") as? List<*>
        var hasWait = false
        var stepTimeoutSum = 0L
        if (steps != null) {
            for (rawStep in steps) {
                val step = rawStep as? Map<*, *> ?: continue
                val action = (step["action"] as? String)?.lowercase(Locale.ROOT)
                if (action == "waitfor" || action == "waituntil") {
                    hasWait = true
                }
                val stepTimeout =
                    ((step["timeoutMs"] ?: step["timeoutMillis"]) as? Number)
                        ?.toLong()
                        ?.coerceAtLeast(0L)
                        ?: 0L
                stepTimeoutSum = (stepTimeoutSum + stepTimeout).coerceAtMost(LIVE_ACT_MAX_TIMEOUT_MS)
            }
        }
        val explicitBudget = maxOf(topTimeout, stepTimeoutSum)
        return when {
            explicitBudget > 0L ->
                (explicitBudget + GRACE_TIMEOUT_MS).coerceIn(GRACE_TIMEOUT_MS, LIVE_ACT_MAX_TIMEOUT_MS)
            hasWait -> LIVE_ACT_WAIT_DEFAULT_TIMEOUT_MS
            else -> LIVE_ACT_DEFAULT_TIMEOUT_MS
        }
    }

    internal fun traceDeadlineMs(durationMs: Int): Long =
        durationMs.coerceAtLeast(0).toLong() + LIVE_DEFAULT_TIMEOUT_MS

    private inline fun <T> withAuthenticatedChannelDeadline(
        socketPath: Path,
        token: String,
        channelType: String,
        commandName: String,
        timeoutMs: Long,
        block: (SocketChannel, AtomicBoolean) -> T,
    ): T {
        val effectiveTimeoutMs = timeoutMs.coerceAtLeast(1L)
        val ch = SocketChannel.open(StandardProtocolFamily.UNIX)
        val timedOut = AtomicBoolean(false)
        val deadlineTask =
            deadlineScheduler.schedule(
                {
                    timedOut.set(true)
                    try {
                        ch.close()
                    } catch (_: Throwable) {}
                },
                effectiveTimeoutMs,
                TimeUnit.MILLISECONDS,
            )
        try {
            ch.connect(UnixDomainSocketAddress.of(socketPath))
            writeFully(ch, "$token\n$channelType\n".encodeToByteArray())
            return block(ch, timedOut)
        } catch (t: Throwable) {
            if (timedOut.get()) {
                throw timeoutException(commandName, effectiveTimeoutMs, t)
            }
            throw t
        } finally {
            deadlineTask.cancel(false)
            try {
                ch.close()
            } catch (_: Throwable) {}
        }
    }

    private fun timeoutException(
        commandName: String,
        timeoutMs: Long,
        cause: Throwable? = null,
    ): SocketTimeoutException {
        val msg =
            "Headless session did not reply to $commandName within ${formatDeadline(timeoutMs)} (worker may be stuck; `crow_session restart`)"
        return SocketTimeoutException(msg).apply { if (cause != null) initCause(cause) }
    }

    private fun formatDeadline(timeoutMs: Long): String =
        when {
            timeoutMs >= 1_000L && timeoutMs % 1_000L == 0L -> "${timeoutMs / 1_000L}s"
            timeoutMs >= 1_000L -> "%.1fs".format(Locale.US, timeoutMs / 1_000.0)
            else -> "${timeoutMs}ms"
        }

    private fun writeFully(ch: SocketChannel, bytes: ByteArray) {
        val buf = ByteBuffer.wrap(bytes)
        while (buf.hasRemaining()) {
            ch.write(buf)
        }
    }

    private fun readExpectedBytes(inp: DataInputStream, expectedEvent: Int): ByteArray {
        val evt = inp.readInt()
        require(evt == expectedEvent) {
            "Unexpected LiveProtocol event $evt (expected $expectedEvent)"
        }
        val len = inp.readInt()
        require(len in 0..MAX_FRAME_BYTES) {
            "Invalid LiveProtocol frame size: $len (max $MAX_FRAME_BYTES)"
        }
        val payload = ByteArray(len)
        if (len > 0) inp.readFully(payload)
        return payload
    }
}
