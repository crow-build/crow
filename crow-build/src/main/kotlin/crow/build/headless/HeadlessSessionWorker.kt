package crow.build.headless

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.SocketTimeoutException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Test
import org.junit.runner.JUnitCore
import org.junit.runner.RunWith
import org.junit.runners.model.FrameworkMethod
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.experimental.LazyApplication
import org.robolectric.internal.AndroidSandbox
import org.robolectric.internal.bytecode.InstrumentationConfiguration
import org.robolectric.internal.bytecode.Sandbox
import org.robolectric.util.TempDirectory

/**
 * Runs a persistent `crow dev --headless` Android session inside a forked Robolectric SDK 35 JVM
 * (`AGENTIC-CLOUD.md §5.1`).
 *
 * Uses reflection against the Robolectric sandbox classloader for all `android.*` and
 * `crow.live.android.*` types so `:crow-build` stays pure JVM (`checkCorePurity`).
 */
internal object HeadlessSessionWorker {
    internal const val PROP_SESSION_REQUEST: String = "crow.headless.session.request"
    internal const val PROP_SESSION_READY: String = "crow.headless.session.ready"
    internal const val PHASE_LINE_PREFIX: String = "__CROW_HEADLESS_PHASE__:"
    internal const val PHASE_PROCESS_SPAWNED: String = "process_spawned"
    internal const val PHASE_JVM_STARTED: String = "jvm_started"
    internal const val PHASE_SANDBOX_INIT: String = "robolectric_sandbox_init"
    internal const val PHASE_SANDBOX_READY: String = "robolectric_sandbox_ready"
    internal const val PHASE_APP_CLASSES_LOADED: String = "app_classes_loaded"
    internal const val PHASE_ACTIVITY_CREATED: String = "activity_created"
    internal const val PHASE_FIRST_FRAME: String = "first_frame"
    internal const val PHASE_AGENT_READY: String = "agent_ready"
    internal const val CLIENT_HANDSHAKE_TIMEOUT_MS: Long = 5_000L
    internal const val CLIENT_CTRL_READ_TIMEOUT_MS: Long = 5_000L
    internal const val CLIENT_CTRL_WRITE_TIMEOUT_MS: Long = 5_000L
    internal const val MAX_CONCURRENT_CLIENT_THREADS: Int = 32

    private val rawStderrLock = Any()
    private val rawStderr = FileOutputStream(FileDescriptor.err)

    /**
     * Emits a startup progress phase line directly to fd 2 (`stderr`) so [HeadlessSessionManager]
     * can distinguish slow-but-progressing startups from hung workers even if `System.err` is
     * redirected inside the Robolectric sandbox.
     */
    internal fun emitStartupPhase(phase: String) {
        synchronized(rawStderrLock) {
            runCatching {
                rawStderr.write("$PHASE_LINE_PREFIX$phase\n".encodeToByteArray())
                rawStderr.flush()
            }
        }
    }

    /**
     * Reads one UTF-8 line (terminated by `\n` or EOF) from [channel] using a non-blocking
     * [Selector] bounded by [timeoutMs], restoring blocking mode on exit so `LIVE` channels can
     * transition cleanly to [UnixSocketAgentConnection]. Reads 1 byte at a time so bytes after `\n`
     * are never over-consumed.
     */
    internal fun readLineUtf8(
        channel: SocketChannel,
        maxBytes: Int,
        timeoutMs: Long = CLIENT_HANDSHAKE_TIMEOUT_MS,
    ): String? {
        val effectiveTimeoutMs = timeoutMs.coerceAtLeast(1L)
        val deadlineNanos = System.nanoTime() + effectiveTimeoutMs * 1_000_000L
        val baos = ByteArrayOutputStream(64)
        val one = ByteBuffer.allocate(1)
        channel.configureBlocking(false)
        try {
            Selector.open().use { selector ->
                val key = channel.register(selector, SelectionKey.OP_READ)
                try {
                    while (baos.size() < maxBytes) {
                        one.clear()
                        val n = channel.read(one)
                        if (n < 0) {
                            return if (baos.size() == 0) null else baos.toString(Charsets.UTF_8)
                        }
                        if (n > 0) {
                            val b = one.get(0).toInt()
                            if (b == '\n'.code) return baos.toString(Charsets.UTF_8)
                            if (b != '\r'.code) baos.write(b)
                            continue
                        }
                        val remainingNanos = deadlineNanos - System.nanoTime()
                        if (remainingNanos <= 0L) {
                            throw SocketTimeoutException(
                                "Headless worker timed out after ${effectiveTimeoutMs}ms waiting for client line"
                            )
                        }
                        val waitMs = ((remainingNanos + 999_999L) / 1_000_000L).coerceAtLeast(1L)
                        selector.select(waitMs)
                        selector.selectedKeys().clear()
                    }
                    return baos.toString(Charsets.UTF_8)
                } finally {
                    key.cancel()
                    selector.selectNow()
                }
            }
        } finally {
            if (channel.isOpen) {
                runCatching { channel.configureBlocking(true) }
            }
        }
    }

    /** Writes [bytes] to [channel] using a non-blocking [Selector] bounded by [timeoutMs]. */
    internal fun writeFullyWithTimeout(
        channel: SocketChannel,
        bytes: ByteArray,
        timeoutMs: Long = CLIENT_CTRL_WRITE_TIMEOUT_MS,
    ) {
        val effectiveTimeoutMs = timeoutMs.coerceAtLeast(1L)
        val deadlineNanos = System.nanoTime() + effectiveTimeoutMs * 1_000_000L
        val buf = ByteBuffer.wrap(bytes)
        channel.configureBlocking(false)
        try {
            Selector.open().use { selector ->
                val key = channel.register(selector, SelectionKey.OP_WRITE)
                try {
                    while (buf.hasRemaining()) {
                        val written = channel.write(buf)
                        if (written > 0) continue
                        val remainingNanos = deadlineNanos - System.nanoTime()
                        if (remainingNanos <= 0L) {
                            throw SocketTimeoutException(
                                "Headless worker timed out after ${effectiveTimeoutMs}ms writing control reply"
                            )
                        }
                        val waitMs = ((remainingNanos + 999_999L) / 1_000_000L).coerceAtLeast(1L)
                        selector.select(waitMs)
                        selector.selectedKeys().clear()
                    }
                } finally {
                    key.cancel()
                    selector.selectNow()
                }
            }
        } finally {
            if (channel.isOpen) {
                runCatching { channel.configureBlocking(true) }
            }
        }
    }

    fun runSessionMode(requestFile: File, responseFile: File) {
        emitStartupPhase(PHASE_JVM_STARTED)
        System.setProperty(PROP_SESSION_REQUEST, requestFile.absolutePath)
        System.setProperty(PROP_SESSION_READY, responseFile.absolutePath)
        val req = WorkerJson.parseObject(requestFile.readText())
        val sessionId = (req["sessionId"] as? String).orEmpty().ifBlank { "default" }
        System.setProperty("crow.headless.session", sessionId)

        val junit = JUnitCore()
        val result = junit.run(HeadlessSessionSuite::class.java)
        if (!responseFile.isFile) {
            val failureMsg =
                result.failures.firstOrNull()?.let { f ->
                    f.exception?.let(WorkerMain::formatThrowable) ?: f.message
                } ?: "Headless session worker exited without signaling readiness"
            WorkerMain.writeResponseAtomically(
                responseFile,
                linkedMapOf(
                    "ok" to false,
                    "status" to HeadlessSessionStatus.CRASHED.wireName,
                    "errorMessage" to failureMsg,
                ),
            )
        }
    }
}

/**
 * Robolectric [TempDirectory] subclass that redirects Android's package storage (`*-dataDir`,
 * `userDataDir`, `deviceDataDir`) into the session's persistent `<sessionDir>/app-data/` directory
 * BEFORE `Application.onCreate()`, while keeping Robolectric's disposable temp directory separate
 * so `destroy()` never deletes persisted app data across checkpoints.
 */
internal class PersistentSessionTempDirectory(private val appDataDir: File) :
    TempDirectory("crow-headless-tmp") {
    init {
        appDataDir.mkdirs()
    }

    override fun create(name: String): Path {
        return when {
            name.endsWith("-dataDir") -> appDataDir.apply { mkdirs() }.toPath()
            name == "userDataDir" -> File(appDataDir, "user").apply { mkdirs() }.toPath()
            name == "deviceDataDir" -> File(appDataDir, "device").apply { mkdirs() }.toPath()
            else -> super.create(name)
        }
    }

    override fun createIfNotExists(name: String): Path {
        return when {
            name.endsWith("-dataDir") -> appDataDir.apply { mkdirs() }.toPath()
            name == "userDataDir" -> File(appDataDir, "user").apply { mkdirs() }.toPath()
            name == "deviceDataDir" -> File(appDataDir, "device").apply { mkdirs() }.toPath()
            else -> super.createIfNotExists(name)
        }
    }
}

/**
 * Custom [RobolectricTestRunner] for [HeadlessSessionSuite] that reports Robolectric sandbox
 * initialization phases back to [HeadlessSessionManager] for progress-aware startup timeouts.
 */
internal class HeadlessSessionRunner(testClass: Class<*>) : RobolectricTestRunner(testClass) {
    private val sandboxInitEmitted = AtomicBoolean(false)

    override fun createClassLoaderConfig(method: FrameworkMethod): InstrumentationConfiguration {
        val base = super.createClassLoaderConfig(method)
        if (System.getProperty("crow.headless.fastClassLoader") == "false") {
            return base
        }
        val builder = InstrumentationConfiguration.Builder(base)
        for (pkg in PURE_JVM_PACKAGES) {
            builder.doNotAcquirePackage(pkg)
        }
        return builder.build()
    }

    override fun getSandbox(method: FrameworkMethod): AndroidSandbox {
        if (sandboxInitEmitted.compareAndSet(false, true)) {
            HeadlessSessionWorker.emitStartupPhase(HeadlessSessionWorker.PHASE_SANDBOX_INIT)
        }
        return super.getSandbox(method)
    }

    override fun beforeTest(sandbox: Sandbox, method: FrameworkMethod, bootstrappedMethod: Method) {
        super.beforeTest(sandbox, method, bootstrappedMethod)
        HeadlessSessionWorker.emitStartupPhase(HeadlessSessionWorker.PHASE_SANDBOX_READY)
    }

    companion object {
        // Pure-JVM packages (zero android.* references, enforced by checkCorePurity) that can be
        // loaded directly by the AppClassLoader (and thus served from AppCDS) instead of being
        // re-read, ASM-inspected, and re-defined inside Robolectric's SandboxClassLoader.
        private val PURE_JVM_PACKAGES =
            listOf(
                "crow.signals.",
                "crow.color.",
                "crow.schema.",
                "crow.state.",
                "crow.motion.",
                "crow.inject.",
                "crow.router.",
                "crow.query.",
                "crow.runtime.",
                "com.google.common.",
            )
    }
}

/**
 * Synthetic JUnit/Robolectric entry point executed inside the forked worker JVM for
 * `crow dev --headless`.
 *
 * Uses `@LazyApplication(ON)` so [PersistentSessionTempDirectory] and initial device qualifiers
 * take effect BEFORE `Application.onCreate()` runs.
 */
@RunWith(HeadlessSessionRunner::class)
@LazyApplication(LazyApplication.LazyLoad.ON)
public class HeadlessSessionSuite {

    /** Boots the app, starts `CrowDevAgent` over a private Unix socket, and pumps the main loop. */
    @Test
    // Reflection bridge into SandboxClassLoader and WorkerJson maps require erased Map<String, Any?> casts.
    @Suppress("UNCHECKED_CAST")
    public fun runHeadlessSession() {
        val reqPath =
            System.getProperty(HeadlessSessionWorker.PROP_SESSION_REQUEST)
                ?: throw IllegalStateException("Missing ${HeadlessSessionWorker.PROP_SESSION_REQUEST}")
        val readyPath =
            System.getProperty(HeadlessSessionWorker.PROP_SESSION_READY)
                ?: throw IllegalStateException("Missing ${HeadlessSessionWorker.PROP_SESSION_READY}")

        val req = WorkerJson.parseObject(File(reqPath).readText())
        val sessionId = (req["sessionId"] as? String).orEmpty().ifBlank { "default" }
        val sessionDir = File(req["sessionDir"] as String).apply { mkdirs() }
        val appDataDir = File(sessionDir, "app-data").apply { mkdirs() }
        val checkpointDir = File(sessionDir, "checkpoint")
        val stateParcelFile = File(checkpointDir, "state.parcel")
        val sessionMetaFile = File(sessionDir, "session.json")
        val crashFile = File(sessionDir, "crash.json")
        val socketPath = Path.of(req["socketPath"] as String)
        val authToken = req["authToken"] as String
        val mergedManifestFile = File(req["mergedManifest"] as String)
        val explicitActivity = (req["activityClass"] as? String)?.takeIf { it.isNotBlank() }
        val initialPermissions =
            ((req["permissions"] as? List<*>) ?: emptyList<Any?>()).mapNotNull { it as? String }

        var profile =
            HeadlessDeviceProfile(
                name = (req["device"] as? String).orEmpty().ifBlank { "phone" },
                widthDp = ((req["widthDp"] as? Number)?.toInt()) ?: 411,
                heightDp = ((req["heightDp"] as? Number)?.toInt()) ?: 914,
                density = ((req["density"] as? Number)?.toFloat())
                    ?: HeadlessDeviceProfile.DEFAULT_DENSITY,
                statusBarDp = ((req["statusBarDp"] as? Number)?.toInt())
                    ?: HeadlessDeviceProfile.DEFAULT_STATUS_BAR_DP,
                navBarDp = ((req["navBarDp"] as? Number)?.toInt())
                    ?: HeadlessDeviceProfile.DEFAULT_NAV_BAR_DP,
                darkTheme = (req["darkTheme"] as? Boolean) ?: false,
                locale = (req["locale"] as? String).orEmpty().ifBlank { "en-US" },
                fontScale = ((req["fontScale"] as? Number)?.toFloat()) ?: 1.0f,
            )

        val loader = Thread.currentThread().contextClassLoader
        val runtimeEnvCls = Class.forName("org.robolectric.RuntimeEnvironment", true, loader)
        val robolectricCls = Class.forName("org.robolectric.Robolectric", true, loader)
        val shadowLooperCls = Class.forName("org.robolectric.shadows.ShadowLooper", true, loader)
        val shadowLogCls = Class.forName("org.robolectric.shadows.ShadowLog", true, loader)
        val shadowAppCls = Class.forName("org.robolectric.shadows.ShadowApplication", true, loader)
        val shadowCls = Class.forName("org.robolectric.shadow.api.Shadow", true, loader)

        // 1. Redirect package data dirs and apply initial qualifiers BEFORE Application.onCreate().
        val persistentTemp = PersistentSessionTempDirectory(appDataDir)
        runtimeEnvCls
            .getMethod("setTempDirectory", TempDirectory::class.java)
            .invoke(null, persistentTemp)
        runtimeEnvCls
            .getMethod("setQualifiers", String::class.java)
            .invoke(null, profile.toRobolectricQualifiers())
        runtimeEnvCls
            .getMethod("setFontScale", Float::class.javaPrimitiveType)
            .invoke(null, profile.fontScale)

        // Trigger lazy Application creation with our persistent app-data dirs in place.
        val application = runtimeEnvCls.getMethod("getApplication").invoke(null)
        val appPackageName = application.javaClass.getMethod("getPackageName").invoke(application) as String

        // Apply initial permission grants if requested.
        val shadowApp = shadowCls.getMethod("extract", Any::class.java).invoke(null, application)
        if (initialPermissions.isNotEmpty()) {
            shadowAppCls
                .getMethod("grantPermissions", Array<String>::class.java)
                .invoke(shadowApp, initialPermissions.toTypedArray())
        }

        // Capture uncaught crashes from background threads as well as main-thread failures.
        val logBuffer = SessionLogBuffer()
        val crashInfo = AtomicReference<Map<String, Any?>?>(null)
        val sessionStatus = AtomicReference(HeadlessSessionStatus.STARTING)
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val info =
                linkedMapOf<String, Any?>(
                    "thread" to thread.name,
                    "exception" to throwable.javaClass.name,
                    "message" to (throwable.message ?: ""),
                    "stackTrace" to throwable.stackTraceToString(),
                    "timestampMs" to System.currentTimeMillis(),
                )
            crashInfo.compareAndSet(null, info)
            sessionStatus.set(HeadlessSessionStatus.CRASHED)
            logBuffer.append("E", "UncaughtException", "${thread.name}: ${WorkerMain.formatThrowable(throwable)}")
            runCatching { WorkerMain.writeResponseAtomically(crashFile, info) }
            prevHandler?.uncaughtException(thread, throwable)
        }

        // Enable Crow signal graph tracking before launching the Activity so crow_inspect_signals works.
        runCatching {
            val graphInspector =
                Class.forName("crow.live.android.AndroidSignalGraphInspector", true, loader)
            val instField = graphInspector.getDeclaredField("INSTANCE")
            val inst = instField.get(null)
            graphInspector.getMethod("enable").invoke(inst)
        }

        // 2. Discover launcher Activity from merged AndroidManifest.xml and launch (restoring
        // checkpoint state if present, falling back to clean launch if restore throws).
        val activityClassName =
            explicitActivity
                ?: parseLauncherActivity(mergedManifestFile, appPackageName)
                ?: throw IllegalStateException(
                    "No LAUNCHER activity found in ${mergedManifestFile.absolutePath}"
                )
        val activityClass = Class.forName(activityClassName, true, loader)
        val intentCls = Class.forName("android.content.Intent", true, loader)
        val bundleCls = Class.forName("android.os.Bundle", true, loader)
        HeadlessSessionWorker.emitStartupPhase(HeadlessSessionWorker.PHASE_APP_CLASSES_LOADED)

        var restoredFromCheckpoint = false
        var restoreWarning: String? = null
        val savedBundle: Any? =
            if (stateParcelFile.isFile && stateParcelFile.length() > 0L) {
                try {
                    unmarshallBundle(stateParcelFile.readBytes(), loader)
                } catch (t: Throwable) {
                    restoreWarning = "Corrupt checkpoint parcel; fell back to clean launch: ${WorkerMain.formatThrowable(t)}"
                    runCatching { stateParcelFile.delete() }
                    null
                }
            } else {
                null
            }

        var controller: Any
        var activity: Any
        val launchIntent =
            intentCls.getDeclaredConstructor(String::class.java).newInstance("android.intent.action.MAIN").apply {
                intentCls
                    .getMethod("addCategory", String::class.java)
                    .invoke(this, "android.intent.category.LAUNCHER")
            }

        if (savedBundle != null) {
            val pair =
                try {
                    val c =
                        robolectricCls
                            .getMethod("buildActivity", Class::class.java, intentCls)
                            .invoke(null, activityClass, launchIntent)
                    c.javaClass.getMethod("setup", bundleCls).invoke(c, savedBundle)
                    val a = c.javaClass.getMethod("get").invoke(c)
                    restoredFromCheckpoint = true
                    c to a
                } catch (t: Throwable) {
                    restoreWarning =
                        "Checkpoint restore threw (${WorkerMain.formatThrowable(t)}); fell back to clean launch"
                    runCatching { stateParcelFile.delete() }
                    val c =
                        robolectricCls
                            .getMethod("buildActivity", Class::class.java, intentCls)
                            .invoke(null, activityClass, launchIntent)
                    c.javaClass.getMethod("setup").invoke(c)
                    val a = c.javaClass.getMethod("get").invoke(c)
                    c to a
                }
            controller = pair.first
            activity = pair.second
        } else {
            controller =
                robolectricCls
                    .getMethod("buildActivity", Class::class.java, intentCls)
                    .invoke(null, activityClass, launchIntent)
            controller.javaClass.getMethod("setup").invoke(controller)
            activity = controller.javaClass.getMethod("get").invoke(controller)
        }
        if (restoreWarning != null) {
            logBuffer.append("W", "CrowHeadless", restoreWarning)
        }
        HeadlessSessionWorker.emitStartupPhase(HeadlessSessionWorker.PHASE_ACTIVITY_CREATED)

        // Apply synthetic WindowInsets and settle initial frames.
        applyWindowInsets(activity, profile, loader)
        val shadowMain = shadowLooperCls.getMethod("shadowMainLooper").invoke(null)
        val idleMethod = shadowMain.javaClass.getMethod("idle")
        val idleForMethod = shadowMain.javaClass.getMethod("idleFor", Duration::class.java)
        idleMethod.invoke(shadowMain)
        repeat(4) { idleForMethod.invoke(shadowMain, Duration.ofMillis(16)) }
        HeadlessSessionWorker.emitStartupPhase(HeadlessSessionWorker.PHASE_FIRST_FRAME)

        // 3. Start daemon-private Unix domain socket server multiplexing CTRL and LIVE channels.
        HeadlessSessionSocket.ensurePrivateSocketDir(socketPath.parent)
        Files.deleteIfExists(socketPath)
        val serverChannel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        serverChannel.bind(UnixDomainSocketAddress.of(socketPath))
        // Restrict socket file itself to 0600 on POSIX.
        runCatching {
            Files.setPosixFilePermissions(
                socketPath,
                setOf(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                ),
            )
        }

        val stopping = AtomicBoolean(false)
        val clockFrozen = AtomicBoolean(false)
        val virtualClockMs = AtomicLong(64L)
        val mainQueue = LinkedBlockingQueue<Runnable>()
        val activeMainWork = AtomicInteger(0)
        val liveConnections = LinkedBlockingQueue<UnixSocketAgentConnection>()

        fun runOnMainFromWorkerThread(action: () -> Unit) {
            activeMainWork.incrementAndGet()
            mainQueue.offer(
                Runnable {
                    try {
                        action()
                    } finally {
                        activeMainWork.decrementAndGet()
                    }
                }
            )
        }

        fun <T> runOnMainBlocking(timeoutMs: Long = 15_000L, block: () -> T): T {
            val resultRef = AtomicReference<T>()
            val errRef = AtomicReference<Throwable?>()
            val latch = CountDownLatch(1)
            runOnMainFromWorkerThread {
                try {
                    resultRef.set(block())
                } catch (t: Throwable) {
                    errRef.set(t)
                } finally {
                    latch.countDown()
                }
            }
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException("Timed out waiting for headless main thread")
            }
            errRef.get()?.let { throw it }
            return resultRef.get()
        }

        fun drainShadowLogs() {
            runCatching {
                val logs = shadowLogCls.getMethod("getLogs").invoke(null) as? List<*> ?: return@runCatching
                logBuffer.ingestShadowLogs(logs)
            }
        }

        // Handle CTRL commands sent by HeadlessSessionManager.
        fun handleControlCommand(cmdMap: Map<String, Any?>): Map<String, Any?> {
            val cmd = (cmdMap["cmd"] as? String).orEmpty()
            return when (cmd) {
                "status" -> {
                    drainShadowLogs()
                    linkedMapOf(
                        "ok" to true,
                        "sessionId" to sessionId,
                        "status" to sessionStatus.get().wireName,
                        "activity" to activityClassName,
                        "applicationId" to appPackageName,
                        "device" to profile.name,
                        "widthDp" to profile.widthDp,
                        "heightDp" to profile.heightDp,
                        "density" to profile.density.toDouble(),
                        "darkTheme" to profile.darkTheme,
                        "locale" to profile.locale,
                        "fontScale" to profile.fontScale.toDouble(),
                        "clockFrozen" to clockFrozen.get(),
                        "virtualClockMs" to virtualClockMs.get(),
                        "restoredFromCheckpoint" to restoredFromCheckpoint,
                        "logCursor" to logBuffer.latestCursor(),
                        "crash" to crashInfo.get(),
                    )
                }
                "logs" -> {
                    drainShadowLogs()
                    val cursor = (cmdMap["cursor"] as? Number)?.toLong() ?: 0L
                    val level = (cmdMap["level"] as? String)?.trim()?.uppercase()
                    val limit = ((cmdMap["limit"] as? Number)?.toInt() ?: 200).coerceIn(1, 2000)
                    val (entries, nextCursor) = logBuffer.readSince(cursor, level, limit)
                    linkedMapOf(
                        "ok" to true,
                        "cursor" to nextCursor,
                        "entries" to entries,
                        "crash" to crashInfo.get(),
                    )
                }
                "config" -> {
                    runOnMainBlocking {
                        val newDark = (cmdMap["darkTheme"] as? Boolean) ?: profile.darkTheme
                        val newLocale = (cmdMap["locale"] as? String)?.takeIf { it.isNotBlank() } ?: profile.locale
                        val newFontScale = ((cmdMap["fontScale"] as? Number)?.toFloat()) ?: profile.fontScale
                        val newWidth = ((cmdMap["widthDp"] as? Number)?.toInt()) ?: profile.widthDp
                        val newHeight = ((cmdMap["heightDp"] as? Number)?.toInt()) ?: profile.heightDp
                        val newDensity = ((cmdMap["density"] as? Number)?.toFloat()) ?: profile.density
                        profile =
                            profile.copy(
                                widthDp = newWidth,
                                heightDp = newHeight,
                                density = newDensity,
                                darkTheme = newDark,
                                locale = newLocale,
                                fontScale = newFontScale,
                            )
                        runtimeEnvCls
                            .getMethod("setQualifiers", String::class.java)
                            .invoke(null, profile.toRobolectricQualifiers())
                        runtimeEnvCls
                            .getMethod("setFontScale", Float::class.javaPrimitiveType)
                            .invoke(null, profile.fontScale)
                        applyConfigurationChange(controller, activity, profile, loader)
                        applyWindowInsets(activity, profile, loader)
                        idleMethod.invoke(shadowMain)
                        repeat(4) { idleForMethod.invoke(shadowMain, Duration.ofMillis(16)) }
                    }
                    linkedMapOf(
                        "ok" to true,
                        "widthDp" to profile.widthDp,
                        "heightDp" to profile.heightDp,
                        "density" to profile.density.toDouble(),
                        "darkTheme" to profile.darkTheme,
                        "locale" to profile.locale,
                        "fontScale" to profile.fontScale.toDouble(),
                    )
                }
                "permissions" -> {
                    val grant = ((cmdMap["grant"] as? List<*>) ?: emptyList<Any?>()).mapNotNull { it as? String }
                    val deny = ((cmdMap["deny"] as? List<*>) ?: emptyList<Any?>()).mapNotNull { it as? String }
                    runOnMainBlocking {
                        if (grant.isNotEmpty()) {
                            shadowAppCls
                                .getMethod("grantPermissions", Array<String>::class.java)
                                .invoke(shadowApp, grant.toTypedArray())
                        }
                        if (deny.isNotEmpty()) {
                            shadowAppCls
                                .getMethod("denyPermissions", Array<String>::class.java)
                                .invoke(shadowApp, deny.toTypedArray())
                        }
                    }
                    linkedMapOf("ok" to true, "granted" to grant, "denied" to deny)
                }
                "clock" -> {
                    when (val action = (cmdMap["action"] as? String).orEmpty()) {
                        "freeze" -> {
                            clockFrozen.set(true)
                            linkedMapOf("ok" to true, "clockFrozen" to true, "virtualClockMs" to virtualClockMs.get())
                        }
                        "unfreeze" -> {
                            clockFrozen.set(false)
                            linkedMapOf("ok" to true, "clockFrozen" to false, "virtualClockMs" to virtualClockMs.get())
                        }
                        "advance" -> {
                            val advanceMs = ((cmdMap["ms"] as? Number)?.toLong() ?: 0L).coerceIn(0L, 60_000L)
                            runOnMainBlocking {
                                var rem = advanceMs
                                while (rem > 0L) {
                                    val step = minOf(16L, rem)
                                    idleForMethod.invoke(shadowMain, Duration.ofMillis(step))
                                    virtualClockMs.addAndGet(step)
                                    rem -= step
                                }
                            }
                            linkedMapOf(
                                "ok" to true,
                                "clockFrozen" to clockFrozen.get(),
                                "virtualClockMs" to virtualClockMs.get(),
                            )
                        }
                        else -> linkedMapOf("ok" to false, "error" to "Unknown clock action '$action'")
                    }
                }
                "checkpoint" -> {
                    runOnMainBlocking(timeoutMs = 20_000L) {
                        performCheckpoint(
                            controller = controller,
                            application = application,
                            loader = loader,
                            checkpointDir = checkpointDir,
                            stateParcelFile = stateParcelFile,
                            sessionMetaFile = sessionMetaFile,
                            sessionId = sessionId,
                            profile = profile,
                            activityClassName = activityClassName,
                            appPackageName = appPackageName,
                        )
                        sessionStatus.set(HeadlessSessionStatus.CHECKPOINTED)
                    }
                    linkedMapOf(
                        "ok" to true,
                        "status" to HeadlessSessionStatus.CHECKPOINTED.wireName,
                        "stateParcel" to stateParcelFile.absolutePath,
                    )
                }
                "stop" -> {
                    runOnMainBlocking {
                        runCatching { controller.javaClass.getMethod("pause").invoke(controller) }
                        runCatching { controller.javaClass.getMethod("stop").invoke(controller) }
                        runCatching { controller.javaClass.getMethod("destroy").invoke(controller) }
                        sessionStatus.set(HeadlessSessionStatus.STOPPED)
                    }
                    linkedMapOf("ok" to true, "status" to HeadlessSessionStatus.STOPPED.wireName)
                }
                else -> linkedMapOf("ok" to false, "error" to "Unknown control command '$cmd'")
            }
        }

        // Accept thread validating token and dispatching CTRL vs LIVE channels.
        val activeClientThreads = AtomicInteger(0)
        val expectedTokenBytes = authToken.encodeToByteArray()
        val acceptThread =
            Thread(
                    {
                        while (!stopping.get()) {
                            val client =
                                try {
                                    serverChannel.accept()
                                } catch (_: Throwable) {
                                    break
                                }
                            if (activeClientThreads.incrementAndGet() > HeadlessSessionWorker.MAX_CONCURRENT_CLIENT_THREADS) {
                                activeClientThreads.decrementAndGet()
                                runCatching { client.close() }
                                continue
                            }
                            Thread(
                                    {
                                        try {
                                            val tokenLine =
                                                HeadlessSessionWorker.readLineUtf8(
                                                    client,
                                                    256,
                                                    HeadlessSessionWorker.CLIENT_HANDSHAKE_TIMEOUT_MS,
                                                )
                                            val tokenValid =
                                                tokenLine != null &&
                                                    MessageDigest.isEqual(
                                                        tokenLine.encodeToByteArray(),
                                                        expectedTokenBytes,
                                                    )
                                            if (!tokenValid) {
                                                runCatching { client.close() }
                                                return@Thread
                                            }
                                            val channelKind =
                                                HeadlessSessionWorker.readLineUtf8(
                                                    client,
                                                    32,
                                                    HeadlessSessionWorker.CLIENT_HANDSHAKE_TIMEOUT_MS,
                                                )
                                            when (channelKind) {
                                                HeadlessSessionSocket.CHANNEL_LIVE -> {
                                                    if (stopping.get()) {
                                                        runCatching { client.close() }
                                                    } else {
                                                        liveConnections.offer(UnixSocketAgentConnection(client))
                                                    }
                                                }
                                                HeadlessSessionSocket.CHANNEL_CTRL -> {
                                                    var shouldStopAfterReply = false
                                                    try {
                                                        val cmdLine =
                                                            HeadlessSessionWorker.readLineUtf8(
                                                                client,
                                                                1_048_576,
                                                                HeadlessSessionWorker.CLIENT_CTRL_READ_TIMEOUT_MS,
                                                            )
                                                        val reply =
                                                            if (cmdLine.isNullOrBlank()) {
                                                                linkedMapOf("ok" to false, "error" to "Empty control command")
                                                            } else {
                                                                try {
                                                                    val parsedCmd = WorkerJson.parseObject(cmdLine)
                                                                    val cmdName = parsedCmd["cmd"] as? String
                                                                    val res = handleControlCommand(parsedCmd)
                                                                    if (cmdName == "checkpoint" || cmdName == "stop") {
                                                                        shouldStopAfterReply = true
                                                                    }
                                                                    res
                                                                } catch (t: Throwable) {
                                                                    linkedMapOf(
                                                                        "ok" to false,
                                                                        "error" to WorkerMain.formatThrowable(t),
                                                                    )
                                                                }
                                                            }
                                                        val bytes = (WorkerJson.encode(reply) + "\n").encodeToByteArray()
                                                        HeadlessSessionWorker.writeFullyWithTimeout(
                                                            client,
                                                            bytes,
                                                            HeadlessSessionWorker.CLIENT_CTRL_WRITE_TIMEOUT_MS,
                                                        )
                                                    } finally {
                                                        runCatching { client.close() }
                                                        if (shouldStopAfterReply) {
                                                            stopping.set(true)
                                                        }
                                                    }
                                                }
                                                else -> runCatching { client.close() }
                                            }
                                        } catch (_: Throwable) {
                                            runCatching { client.close() }
                                        } finally {
                                            activeClientThreads.decrementAndGet()
                                        }
                                    },
                                    "crow-headless-conn",
                                )
                                .apply {
                                    isDaemon = true
                                    start()
                                }
                        }
                    },
                    "crow-headless-accept",
                )
                .apply {
                    isDaemon = true
                    start()
                }

        // 4. Start CrowDevAgent inside the sandbox via reflection + Proxy for AgentTransport & CodeLoader.
        val devAgent =
            startCrowDevAgentInSandbox(
                loader = loader,
                activity = activity,
                liveConnections = liveConnections,
                stopping = stopping,
                mainThreadRunner = { runnable -> runOnMainFromWorkerThread(runnable) },
            )

        sessionStatus.set(HeadlessSessionStatus.RUNNING)
        writeSessionMeta(
            sessionMetaFile = sessionMetaFile,
            sessionId = sessionId,
            status = HeadlessSessionStatus.RUNNING,
            profile = profile,
            activityClassName = activityClassName,
            appPackageName = appPackageName,
        )

        // Signal readiness to HeadlessSessionManager.
        HeadlessSessionWorker.emitStartupPhase(HeadlessSessionWorker.PHASE_AGENT_READY)
        WorkerMain.writeResponseAtomically(
            File(readyPath),
            linkedMapOf(
                "ok" to true,
                "sessionId" to sessionId,
                "status" to HeadlessSessionStatus.RUNNING.wireName,
                "pid" to ProcessHandle.current().pid(),
                "socketPath" to socketPath.toString(),
                "activity" to activityClassName,
                "applicationId" to appPackageName,
                "device" to profile.name,
                "widthDp" to profile.widthDp,
                "heightDp" to profile.heightDp,
                "density" to profile.density.toDouble(),
                "restoredFromCheckpoint" to restoredFromCheckpoint,
                "restoreWarning" to restoreWarning,
            ),
        )

        // 5. Main-thread pump loop: execute posted commands, fast-forward settle when active,
        // and sleep briefly advancing virtual clock by elapsed wall time when idle.
        var lastTickNanos = System.nanoTime()
        try {
            while (!stopping.get()) {
                val nextTask =
                    if (activeMainWork.get() > 0) {
                        mainQueue.poll(1, TimeUnit.MILLISECONDS)
                    } else {
                        mainQueue.poll(25, TimeUnit.MILLISECONDS)
                    }
                if (nextTask != null) {
                    try {
                        nextTask.run()
                        // Drain any follow-up runnables already queued.
                        while (true) {
                            val more = mainQueue.poll() ?: break
                            more.run()
                        }
                        idleMethod.invoke(shadowMain)
                    } catch (t: Throwable) {
                        val info =
                            linkedMapOf<String, Any?>(
                                "thread" to Thread.currentThread().name,
                                "exception" to t.javaClass.name,
                                "message" to (t.message ?: ""),
                                "stackTrace" to t.stackTraceToString(),
                                "timestampMs" to System.currentTimeMillis(),
                            )
                        crashInfo.compareAndSet(null, info)
                        sessionStatus.set(HeadlessSessionStatus.CRASHED)
                        logBuffer.append("E", "MainThread", WorkerMain.formatThrowable(t))
                        runCatching { WorkerMain.writeResponseAtomically(crashFile, info) }
                    }
                }

                val nowNanos = System.nanoTime()
                val elapsedMs = ((nowNanos - lastTickNanos) / 1_000_000L).coerceIn(0L, 250L)
                lastTickNanos = nowNanos

                if (!clockFrozen.get()) {
                    if (activeMainWork.get() > 0) {
                        // Fast-forward frame tick while semantic act / animations are active.
                        runCatching {
                            idleForMethod.invoke(shadowMain, Duration.ofMillis(16))
                            virtualClockMs.addAndGet(16L)
                        }
                    } else if (elapsedMs > 0L) {
                        runCatching {
                            idleForMethod.invoke(shadowMain, Duration.ofMillis(elapsedMs))
                            virtualClockMs.addAndGet(elapsedMs)
                        }
                    }
                } else {
                    // Clock frozen: run zero-delay messages only, never advance virtual clock.
                    runCatching { idleMethod.invoke(shadowMain) }
                }
            }
        } finally {
            stopping.set(true)
            runCatching { devAgent.javaClass.getMethod("close").invoke(devAgent) }
            runCatching { serverChannel.close() }
            while (true) {
                val leftover = liveConnections.poll() ?: break
                runCatching { leftover.close() }
            }
            runCatching { Files.deleteIfExists(socketPath) }
            runCatching { acceptThread.interrupt() }
        }
    }

    private fun startCrowDevAgentInSandbox(
        loader: ClassLoader,
        activity: Any,
        liveConnections: LinkedBlockingQueue<UnixSocketAgentConnection>,
        stopping: AtomicBoolean,
        mainThreadRunner: (() -> Unit) -> Unit,
    ): Any {
        val devAgentCls = Class.forName("crow.live.android.CrowDevAgent", true, loader)
        val endpointCls = Class.forName("crow.live.android.DevAgentEndpoint", true, loader)
        val loopbackCls = Class.forName("crow.live.android.DevAgentEndpoint\$LoopbackTcp", true, loader)
        val transportIface = Class.forName("crow.live.android.AgentTransport", true, loader)
        val connHandleIface = Class.forName("crow.live.android.AgentConnectionHandle", true, loader)
        val codeLoaderIface = Class.forName("crow.live.android.CodeLoader", true, loader)
        val loadedResultCls = Class.forName("crow.live.android.LoadedCodeResult", true, loader)
        val crowViewCls = Class.forName("crow.ui.node.CrowView", true, loader)

        val endpoint =
            loopbackCls.getDeclaredConstructor(Int::class.javaPrimitiveType).apply {
                isAccessible = true
            }.newInstance(0)

        val transportProxy =
            Proxy.newProxyInstance(
                loader,
                arrayOf(transportIface),
                InvocationHandler { _, method, _ ->
                    when (method.name) {
                        "accept" -> {
                            while (!stopping.get()) {
                                val next = liveConnections.poll(250, TimeUnit.MILLISECONDS) ?: continue
                                return@InvocationHandler createConnectionHandleProxy(
                                    loader,
                                    connHandleIface,
                                    next,
                                )
                            }
                            throw IOException("Headless session transport closed")
                        }
                        "close" -> {
                            stopping.set(true)
                            null
                        }
                        "toString" -> "HeadlessUnixAgentTransport"
                        "hashCode" -> System.identityHashCode(liveConnections)
                        "equals" -> false
                        else -> null
                    }
                },
            )

        val codeLoaderProxy =
            Proxy.newProxyInstance(
                loader,
                arrayOf(codeLoaderIface),
                InvocationHandler { _, method, args ->
                    when (method.name) {
                        "load" -> {
                            val payload = args[0] as ByteArray
                            val parent = args[1] as ClassLoader
                            val entries = readClassJarEntries(payload)
                            val deltaLoader =
                                object : ClassLoader(parent) {
                                    override fun findClass(name: String): Class<*> {
                                        val bytes =
                                            entries[name] ?: throw ClassNotFoundException(name)
                                        return defineClass(name, bytes, 0, bytes.size)
                                    }
                                }
                            loadedResultCls
                                .getDeclaredConstructor(ClassLoader::class.java, Set::class.java)
                                .newInstance(deltaLoader, entries.keys)
                        }
                        "toString" -> "HeadlessClassJarCodeLoader"
                        "hashCode" -> 42
                        "equals" -> false
                        else -> null
                    }
                },
            )

        fun findCrowView(): Any? {
            val window = activity.javaClass.getMethod("getWindow").invoke(activity) ?: return null
            val decor = window.javaClass.getMethod("peekDecorView").invoke(window) ?: return null
            return findViewOfType(decor, crowViewCls)
        }

        val rootProvider: () -> Any? = {
            val host = findCrowView()
            host?.javaClass?.getMethod("getRoot")?.invoke(host)
        }
        val hostProvider: () -> Any? = { findCrowView() }
        val windowProvider: () -> Any? = {
            activity.javaClass.getMethod("getWindow").invoke(activity)
        }
        val screenshotProvider: () -> ByteArray? = { null }
        val mainRunnerBridge: (Function0<Unit>) -> Unit = { fn ->
            mainThreadRunner { fn.invoke() }
        }

        val ctor =
            devAgentCls.getDeclaredConstructor(
                endpointCls,
                ClassLoader::class.java,
                Function0::class.java,
                Function0::class.java,
                Function1::class.java,
                Function1::class.java,
                Function1::class.java,
                Function0::class.java,
                Function0::class.java,
                transportIface,
                codeLoaderIface,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
        val agent =
            ctor.newInstance(
                endpoint,
                loader,
                rootProvider,
                screenshotProvider,
                mainRunnerBridge,
                null,
                null,
                hostProvider,
                windowProvider,
                transportProxy,
                codeLoaderProxy,
                true, // headless = true
                true, // captureOnMainThread = true
            )
        devAgentCls.getMethod("start").invoke(agent)
        return agent
    }

    private fun createConnectionHandleProxy(
        loader: ClassLoader,
        iface: Class<*>,
        conn: UnixSocketAgentConnection,
    ): Any =
        Proxy.newProxyInstance(
            loader,
            arrayOf(iface),
            InvocationHandler { _, method, args ->
                when (method.name) {
                    "getInput" -> conn.input
                    "getOutput" -> conn.output
                    "setSoTimeout" -> null
                    "isPeerDisconnected" -> conn.isPeerDisconnected()
                    "close" -> {
                        conn.close()
                        null
                    }
                    "toString" -> "UnixSocketAgentConnection"
                    "hashCode" -> System.identityHashCode(conn)
                    "equals" -> false
                    else -> null
                }
            },
        )

    private fun findViewOfType(view: Any, targetClass: Class<*>): Any? {
        if (targetClass.isInstance(view)) return view
        val vgCls = view.javaClass.classLoader?.loadClass("android.view.ViewGroup") ?: return null
        if (vgCls.isInstance(view)) {
            val count = vgCls.getMethod("getChildCount").invoke(view) as Int
            val getChild = vgCls.getMethod("getChildAt", Int::class.javaPrimitiveType)
            for (i in 0 until count) {
                val child = getChild.invoke(view, i) ?: continue
                findViewOfType(child, targetClass)?.let { return it }
            }
        }
        return null
    }

    private fun applyWindowInsets(activity: Any, profile: HeadlessDeviceProfile, loader: ClassLoader) {
        runCatching {
            val window = activity.javaClass.getMethod("getWindow").invoke(activity) ?: return
            val decor = window.javaClass.getMethod("peekDecorView").invoke(window) ?: return
            val insetsCls = Class.forName("android.graphics.Insets", true, loader)
            val wiCls = Class.forName("android.view.WindowInsets", true, loader)
            val wiBuilderCls = Class.forName("android.view.WindowInsets\$Builder", true, loader)
            val wiTypeCls = Class.forName("android.view.WindowInsets\$Type", true, loader)

            val statusPx = (profile.statusBarDp * profile.density + 0.5f).toInt()
            val navPx = (profile.navBarDp * profile.density + 0.5f).toInt()

            val ofMethod =
                insetsCls.getMethod(
                    "of",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
            val statusInsets = ofMethod.invoke(null, 0, statusPx, 0, 0)
            val navInsets = ofMethod.invoke(null, 0, 0, 0, navPx)

            val builder = wiBuilderCls.getDeclaredConstructor().newInstance()
            val setInsets =
                wiBuilderCls.getMethod("setInsets", Int::class.javaPrimitiveType, insetsCls)
            val statusType = wiTypeCls.getMethod("statusBars").invoke(null) as Int
            val navType = wiTypeCls.getMethod("navigationBars").invoke(null) as Int
            setInsets.invoke(builder, statusType, statusInsets)
            setInsets.invoke(builder, navType, navInsets)
            val windowInsets = wiBuilderCls.getMethod("build").invoke(builder)

            decor.javaClass.getMethod("dispatchApplyWindowInsets", wiCls).invoke(decor, windowInsets)
        }
    }

    private fun applyConfigurationChange(
        controller: Any,
        activity: Any,
        profile: HeadlessDeviceProfile,
        loader: ClassLoader,
    ) {
        val configCls = Class.forName("android.content.res.Configuration", true, loader)
        val resources = activity.javaClass.getMethod("getResources").invoke(activity)
        val currentCfg = resources.javaClass.getMethod("getConfiguration").invoke(resources)
        val newCfg = configCls.getDeclaredConstructor(configCls).newInstance(currentCfg)

        configCls.getField("screenWidthDp").setInt(newCfg, profile.widthDp)
        configCls.getField("screenHeightDp").setInt(newCfg, profile.heightDp)
        configCls.getField("smallestScreenWidthDp").setInt(newCfg, minOf(profile.widthDp, profile.heightDp))
        configCls.getField("densityDpi").setInt(newCfg, profile.densityDpi)
        configCls.getField("fontScale").setFloat(newCfg, profile.fontScale)

        val uiModeField = configCls.getField("uiMode")
        val nightMask = configCls.getField("UI_MODE_NIGHT_MASK").getInt(null)
        val nightYes = configCls.getField("UI_MODE_NIGHT_YES").getInt(null)
        val nightNo = configCls.getField("UI_MODE_NIGHT_NO").getInt(null)
        val prevUiMode = uiModeField.getInt(newCfg)
        uiModeField.setInt(newCfg, (prevUiMode and nightMask.inv()) or (if (profile.darkTheme) nightYes else nightNo))

        val loc = Locale.forLanguageTag(profile.locale)
        runCatching { configCls.getMethod("setLocale", Locale::class.java).invoke(newCfg, loc) }

        controller.javaClass.getMethod("configurationChange", configCls).invoke(controller, newCfg)
    }

    private fun performCheckpoint(
        controller: Any,
        application: Any,
        loader: ClassLoader,
        checkpointDir: File,
        stateParcelFile: File,
        sessionMetaFile: File,
        sessionId: String,
        profile: HeadlessDeviceProfile,
        activityClassName: String,
        appPackageName: String,
    ) {
        val bundleCls = Class.forName("android.os.Bundle", true, loader)
        val outBundle = bundleCls.getDeclaredConstructor().newInstance()

        runCatching { controller.javaClass.getMethod("pause").invoke(controller) }
        runCatching { controller.javaClass.getMethod("saveInstanceState", bundleCls).invoke(controller, outBundle) }
        runCatching { controller.javaClass.getMethod("stop").invoke(controller) }

        // Drain Android SharedPreferences QueuedWork if present.
        runCatching {
            val qwCls = Class.forName("android.app.QueuedWork", true, loader)
            qwCls.getMethod("waitToFinish").invoke(null)
        }

        // Flush all open crow-store FileStoreBackend WALs before exiting.
        runCatching {
            val fsbCls = Class.forName("crow.store.FileStoreBackend", true, loader)
            fsbCls.getMethod("flushAll").invoke(null)
        }

        runCatching { application.javaClass.getMethod("onTerminate").invoke(application) }

        checkpointDir.mkdirs()
        val parcelBytes = marshallBundle(outBundle, loader)
        writeBytesAtomically(stateParcelFile, parcelBytes)
        writeSessionMeta(
            sessionMetaFile = sessionMetaFile,
            sessionId = sessionId,
            status = HeadlessSessionStatus.CHECKPOINTED,
            profile = profile,
            activityClassName = activityClassName,
            appPackageName = appPackageName,
        )
    }

    private fun marshallBundle(bundle: Any, loader: ClassLoader): ByteArray {
        val parcelCls = Class.forName("android.os.Parcel", true, loader)
        val bundleCls = Class.forName("android.os.Bundle", true, loader)
        val parcel = parcelCls.getMethod("obtain").invoke(null)
        return try {
            parcelCls.getMethod("writeBundle", bundleCls).invoke(parcel, bundle)
            parcelCls.getMethod("marshall").invoke(parcel) as ByteArray
        } finally {
            runCatching { parcelCls.getMethod("recycle").invoke(parcel) }
        }
    }

    private fun unmarshallBundle(bytes: ByteArray, loader: ClassLoader): Any? {
        val parcelCls = Class.forName("android.os.Parcel", true, loader)
        val parcel = parcelCls.getMethod("obtain").invoke(null)
        return try {
            parcelCls
                .getMethod(
                    "unmarshall",
                    ByteArray::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
                .invoke(parcel, bytes, 0, bytes.size)
            parcelCls.getMethod("setDataPosition", Int::class.javaPrimitiveType).invoke(parcel, 0)
            parcelCls.getMethod("readBundle", ClassLoader::class.java).invoke(parcel, loader)
        } finally {
            runCatching { parcelCls.getMethod("recycle").invoke(parcel) }
        }
    }

    private fun writeSessionMeta(
        sessionMetaFile: File,
        sessionId: String,
        status: HeadlessSessionStatus,
        profile: HeadlessDeviceProfile,
        activityClassName: String,
        appPackageName: String,
    ) {
        WorkerMain.writeResponseAtomically(
            sessionMetaFile,
            linkedMapOf(
                "sessionId" to sessionId,
                "status" to status.wireName,
                "activity" to activityClassName,
                "applicationId" to appPackageName,
                "device" to profile.name,
                "widthDp" to profile.widthDp,
                "heightDp" to profile.heightDp,
                "density" to profile.density.toDouble(),
                "darkTheme" to profile.darkTheme,
                "locale" to profile.locale,
                "fontScale" to profile.fontScale.toDouble(),
                "updatedAtEpochMs" to System.currentTimeMillis(),
            ),
        )
    }

    private fun writeBytesAtomically(dest: File, bytes: ByteArray) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        tmp.writeBytes(bytes)
        try {
            Files.move(
                tmp.toPath(),
                dest.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun parseLauncherActivity(manifestFile: File, packageName: String): String? {
        if (!manifestFile.isFile) return null
        val dbf =
            DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val activities = doc.getElementsByTagName("activity")
        var firstActivity: String? = null
        for (i in 0 until activities.length) {
            val el = activities.item(i) as? org.w3c.dom.Element ?: continue
            val rawName =
                el.getAttributeNS(androidNs, "name").ifBlank { el.getAttribute("android:name") }
            if (rawName.isBlank()) continue
            val resolved =
                when {
                    rawName.startsWith(".") -> "$packageName$rawName"
                    '.' !in rawName -> "$packageName.$rawName"
                    else -> rawName
                }
            if (firstActivity == null) firstActivity = resolved
            val filters = el.getElementsByTagName("intent-filter")
            for (f in 0 until filters.length) {
                val filterEl = filters.item(f) as? org.w3c.dom.Element ?: continue
                var hasMain = false
                var hasLauncher = false
                val actions = filterEl.getElementsByTagName("action")
                for (a in 0 until actions.length) {
                    val aEl = actions.item(a) as? org.w3c.dom.Element ?: continue
                    val n = aEl.getAttributeNS(androidNs, "name").ifBlank { aEl.getAttribute("android:name") }
                    if (n == "android.intent.action.MAIN") hasMain = true
                }
                val cats = filterEl.getElementsByTagName("category")
                for (c in 0 until cats.length) {
                    val cEl = cats.item(c) as? org.w3c.dom.Element ?: continue
                    val n = cEl.getAttributeNS(androidNs, "name").ifBlank { cEl.getAttribute("android:name") }
                    if (n == "android.intent.category.LAUNCHER") hasLauncher = true
                }
                if (hasMain && hasLauncher) return resolved
            }
        }
        return firstActivity
    }

    private fun readClassJarEntries(jarBytes: ByteArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(jarBytes.inputStream()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory && entry.name.endsWith(".class")) {
                    out[entry.name.removeSuffix(".class").replace('/', '.')] = zis.readBytes()
                }
                zis.closeEntry()
            }
        }
        return out
    }
}

/**
 * Unix-domain [SocketChannel] connection with non-blocking NIO [Selector] peer-disconnect probing
 * (since JDK Unix domain sockets do not support `SO_RCVTIMEO`).
 */
internal class UnixSocketAgentConnection(private val channel: SocketChannel) : AutoCloseable {
    private val lock = Any()
    private val selector: Selector = Selector.open()
    private var pushedByte: Int = -1
    private var eofSeen: Boolean = false

    val input: InputStream =
        object : InputStream() {
            override fun read(): Int {
                val buf = ByteArray(1)
                val n = read(buf, 0, 1)
                return if (n <= 0) -1 else (buf[0].toInt() and 0xFF)
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len <= 0) return 0
                synchronized(lock) {
                    if (pushedByte >= 0) {
                        b[off] = pushedByte.toByte()
                        pushedByte = -1
                        return 1
                    }
                    if (eofSeen) return -1
                    val bb = ByteBuffer.wrap(b, off, len)
                    val n = channel.read(bb)
                    if (n < 0) {
                        eofSeen = true
                        return -1
                    }
                    return n
                }
            }
        }

    val output: OutputStream =
        object : OutputStream() {
            override fun write(b: Int) {
                write(byteArrayOf(b.toByte()), 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                val bb = ByteBuffer.wrap(b, off, len)
                while (bb.hasRemaining()) {
                    channel.write(bb)
                }
            }
        }

    /** Probes whether the peer has closed the Unix socket without blocking. */
    fun isPeerDisconnected(): Boolean {
        synchronized(lock) {
            if (eofSeen) return true
            if (!channel.isOpen) return true
            if (pushedByte >= 0) return false
            return try {
                channel.configureBlocking(false)
                val key = channel.register(selector, SelectionKey.OP_READ)
                try {
                    if (selector.selectNow() > 0) {
                        val one = ByteBuffer.allocate(1)
                        val n = channel.read(one)
                        when {
                            n < 0 -> {
                                eofSeen = true
                                true
                            }
                            n == 1 -> {
                                pushedByte = one.get(0).toInt() and 0xFF
                                false
                            }
                            else -> false
                        }
                    } else {
                        false
                    }
                } finally {
                    key.cancel()
                    selector.selectNow()
                }
            } catch (_: Throwable) {
                true
            } finally {
                runCatching { channel.configureBlocking(true) }
            }
        }
    }

    override fun close() {
        runCatching { selector.close() }
        runCatching { channel.close() }
    }
}

/** Bounded cursor-indexed ring buffer capturing `ShadowLog` and worker logs for `crow_logs`. */
internal class SessionLogBuffer(private val maxEntries: Int = 2000) {
    private val seq = AtomicLong(0L)
    private var ingestedShadowCount: Int = 0
    private val entries = ArrayDeque<Map<String, Any?>>(256)

    @Synchronized
    fun append(level: String, tag: String, message: String) {
        val id = seq.incrementAndGet()
        if (entries.size >= maxEntries) entries.removeFirst()
        entries.addLast(
            linkedMapOf(
                "seq" to id,
                "level" to level,
                "tag" to tag,
                "message" to message,
                "timestampMs" to System.currentTimeMillis(),
            )
        )
    }

    @Synchronized
    fun ingestShadowLogs(shadowItems: List<*>) {
        if (shadowItems.size <= ingestedShadowCount) return
        for (i in ingestedShadowCount until shadowItems.size) {
            val item = shadowItems[i] ?: continue
            val cls = item.javaClass
            val typeInt = runCatching { cls.getField("type").getInt(item) }.getOrDefault(4)
            val tag = runCatching { cls.getField("tag").get(item) as? String }.getOrNull().orEmpty()
            val msg = runCatching { cls.getField("msg").get(item) as? String }.getOrNull().orEmpty()
            val throwable = runCatching { cls.getField("throwable").get(item) as? Throwable }.getOrNull()
            val level =
                when (typeInt) {
                    2 -> "V"
                    3 -> "D"
                    4 -> "I"
                    5 -> "W"
                    6 -> "E"
                    7 -> "A"
                    else -> "I"
                }
            val fullMsg = if (throwable != null) "$msg\n${throwable.stackTraceToString()}" else msg
            append(level, tag, fullMsg)
        }
        ingestedShadowCount = shadowItems.size
    }

    @Synchronized
    fun latestCursor(): Long = seq.get()

    @Synchronized
    fun readSince(cursor: Long, levelFilter: String?, limit: Int): Pair<List<Map<String, Any?>>, Long> {
        val out = ArrayList<Map<String, Any?>>()
        var lastSeq = cursor
        for (entry in entries) {
            val s = (entry["seq"] as? Long) ?: continue
            if (s <= cursor) continue
            if (!levelFilter.isNullOrBlank() && entry["level"] != levelFilter) continue
            out += entry
            lastSeq = s
            if (out.size >= limit) break
        }
        return out to maxOf(lastSeq, seq.get())
    }
}
