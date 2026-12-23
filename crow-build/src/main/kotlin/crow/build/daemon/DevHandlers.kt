package crow.build.daemon

import crow.build.android.AdbCommandResult
import crow.build.android.AdbRunner
import crow.build.android.AndroidSdkLocator
import crow.build.android.AndroidSdkTools
import crow.build.android.BuildCancellation
import crow.build.android.BuildCancelledException
import crow.build.android.BuildProgressEvent
import crow.build.android.ManifestDiagnostics
import crow.build.android.SourceLayout
import crow.build.android.clientEnvLookup
import crow.build.android.plural
import crow.build.headless.HeadlessDeviceProfile
import crow.build.headless.HeadlessSessionOptions
import crow.build.live.Tier2HotReloadOptions
import crow.build.resolve.CrowLock
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.CrowManifest
import crow.codegen.manifest.ManifestLoader
import crow.live.CompileDiagnostic
import crow.live.HotReloadOutcome
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** How often a `crow dev` session checks its client is still there. */
private const val DEV_HEARTBEAT_MS: Long = 1_000L

private class DevSessionEntry(
    val port: Int,
    val host: String,
    val projectDir: File,
    val device: String?,
    val startedAt: String,
    val startedAtMs: Long,
    val closeable: AutoCloseable,
) : AutoCloseable by closeable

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

/** `crow dev`: watches a project and hot-reloads or restarts its app until the client leaves. */
internal class DevHandlers(
    private val services: DaemonServices,
    private val buildHandlers: BuildHandlers,
) {
    private val devSessions = ConcurrentHashMap<Int, DevSessionEntry>()

    /** Running `crow dev` sessions; the daemon doesn't exit on idle while there is one. */
    val sessionCount: Int
        get() = devSessions.size

    /** Internal test seams for `live/dev` session tests (null in production). */
    var devRunOnDeviceWithOptionsOverride:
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
    var devRunOnDeviceOverride:
        ((
            projectDir: File,
            release: Boolean,
            device: String?,
            emitProgress: (BuildProgressEvent) -> Unit,
        ) -> ConfigNode.ObjectNode)? =
        null

    var devForwardToAgentOverride:
        ((port: Int, applicationId: String, serial: String?) -> AdbCommandResult)? =
        null

    var devWarmUpOverride: ((projectDir: File, options: Tier2HotReloadOptions) -> Boolean)? = null

    var devReloadOverride:
        ((projectDir: File, options: Tier2HotReloadOptions) -> HotReloadOutcome)? =
        null

    var devConfigSettleMs: Long = SourceWatcher.DEFAULT_CONFIG_SETTLE_MS

    /**
     * `crow dev`: runs the app on the device (like `crow run`, so a fresh project works without a
     * `crow run` first and the hot-reload baseline is exactly what's installed), then watches the
     * sources and reports every reload to the terminal; a runtime change to `crow.jsonc`,
     * `crow.toml` or `crow.lock` rebuilds and restarts the app. It stays in the foreground until
     * the client goes away (Ctrl-C) or another `crow dev` takes the port.
     */
    fun dev(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode.ObjectNode {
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
            return devHeadless(projectDir, params, client)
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
        client.emitDaemonLog(
            "daemon pid=${ProcessHandle.current().pid()} live/dev project=${projectDir.absolutePath} port=$port flavor=${flavor ?: "default"}"
        )

        val lockFile = File(projectDir, CrowLock.FILENAME)
        var effectiveRoots = ArrayList<File>()
        var applicationId: String? = null
        var resolvedDevice: String? = device
        var baseline: DevBaseline? = null

        fun watcherOf(roots: List<File>, withConfig: Boolean): SourceWatcher =
            SourceWatcher(
                roots = roots,
                configDir = if (withConfig) projectDir else null,
                configSettleMs = devConfigSettleMs,
            )

        // Taken before each build whose app a new watcher then watches for: a save during the build
        // may have come too late to be in the app.
        var beforeBuild: SourceWatcher.Snapshot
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
                discoverAndroidDevSourceRoots(
                    projectDir,
                    loaded.manifest,
                    flavor = resolvedFlavor.flavorName.ifEmpty { flavor },
                )
            )
            beforeBuild = watcherOf(effectiveRoots, withConfig = true).snapshot()
            val run =
                invokeDevRunOnDevice(
                    projectDir,
                    release = false,
                    device = device,
                    emitProgress = client::emitProgress,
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
            beforeBuild = watcherOf(effectiveRoots, withConfig = false).snapshot()
        }

        // Connect directly through adb's own protocol (host:transport:<serial> ->
        // localabstract:crow-dev:<appId>) without `adb forward` (AGENTIC-CLOUD.md §5.3).
        // Preserve the legacy forward seam only when tests inject devForwardToAgentOverride.
        val sdk = runCatching { AndroidSdkLocator.locate(projectDir) }.getOrNull()
        val appId = applicationId
        val useDirectAdb = appId != null && devForwardToAgentOverride == null
        if (appId != null && !useDirectAdb) {
            forwardToDevAgent(sdk, port, appId, resolvedDevice, client::emitLog)
        }
        val reloadOptions =
            Tier2HotReloadOptions(
                host = host,
                port = port,
                androidSdkDir = sdk?.sdkDir,
                cacheDir = File(services.config.crowHome, "cache"),
                flavor = flavor,
                versionCodeOverride = versionCodeOverride,
                versionNameOverride = versionNameOverride,
                env = clientEnv,
                adbApplicationId = if (useDirectAdb) appId else null,
                adbSerial = if (useDirectAdb) resolvedDevice else null,
            )
        val warmStartNs = System.nanoTime()
        client.emitProgress(
            BuildProgressEvent(
                phase = "dev",
                message = "Preparing hot reload",
                percent = 99,
                status = BuildProgressEvent.STATUS_RUNNING,
            )
        )
        // A session from an earlier `crow dev` holds the old build's classes: start from the one
        // just installed.
        services.hotReloadService.closeSession(projectDir, host, port)
        val warm = runCatching {
            services.withProjectLock(projectDir) { invokeDevWarmUp(projectDir, reloadOptions) }
        }
        (warm.exceptionOrNull() as? BuildCancelledException)?.let { throw it }
        BuildCancellation.checkCancelled()
        val warmMs = (System.nanoTime() - warmStartNs) / 1_000_000L
        val warmProblem =
            warm.exceptionOrNull()?.let { it.message ?: it.toString() }
                ?: if (warm.getOrNull() == false)
                    "the sources didn't compile; fix them and save to reload"
                else null
        client.emitProgress(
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
        if (warmProblem != null)
            client.emitLog("crow dev: hot reload isn't ready: $warmProblem", true)

        val devProjectName = resolveProjectLogName(projectDir)
        val stopped = java.util.concurrent.CountDownLatch(1)
        val watcherReady = java.util.concurrent.CountDownLatch(1)
        val stopFlag = AtomicBoolean(false)
        val reloadWatcher = AtomicBoolean(false)

        fun emitHumanLog(line: String, stderr: Boolean) {
            writeProjectDaemonLog(devProjectName, "crow dev: $line")
            if (!jsonClient) {
                runCatching { client.emitLog(line, stderr) }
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
                        client.emitEvent(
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
                        client.emitEvent(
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
                client.emitDaemonLog("${loaded.file.name}: no runtime changes, keeping running app")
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
                client.emitEvent(
                    linkedMapOf(
                        "event" to ConfigNode.StringNode("rebuilding"),
                        "trigger" to ConfigNode.StringNode(actualTrigger),
                        "reason" to ConfigNode.StringNode(reason),
                    )
                )
            }
            emitHumanLog("↻ $actualTrigger changed ($reason) — rebuilding…", false)

            val nextRoots =
                discoverAndroidDevSourceRoots(
                    projectDir,
                    loaded.manifest,
                    flavor = nextResolved.flavorName.ifEmpty { prev.flavor },
                )
            val rootsChanged =
                nextRoots.map { it.canonicalPath } != prev.watchedRoots.map { it.canonicalPath }
            val beforeRebuild = watcherOf(nextRoots, withConfig = true).snapshot()

            val startNs = System.nanoTime()
            var postBuildLockFp = nextLockFp
            val run =
                services.withProjectLock(projectDir) {
                    val result =
                        invokeDevRunOnDevice(
                            projectDir = projectDir,
                            release = false,
                            device = resolvedDevice,
                            emitProgress = client::emitProgress,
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
                    client.emitEvent(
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
                forwardToDevAgent(sdk, port, nextAppId, resolvedDevice, client::emitLog)
            }

            services.hotReloadService.closeSession(projectDir, host, port)
            runCatching {
                services.withProjectLock(projectDir) { invokeDevWarmUp(projectDir, reloadOptions) }
            }

            if (rootsChanged) {
                beforeBuild = beforeRebuild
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
            if (nextManifest.crow.version != services.config.crowVersion) {
                emitHumanLog(
                    "warning: ${loaded.file.name} specifies crow ${nextManifest.crow.version}, but this CLI is ${services.config.crowVersion}",
                    true,
                )
            }

            val seconds = durationMs / 1000.0
            runCatching {
                client.emitEvent(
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
                        while (!stopFlag.get() && services.isRunning()) {
                            reloadWatcher.set(false)
                            watcherOf(effectiveRoots.toList(), withConfig = baseline != null)
                                .run(
                                    since = beforeBuild,
                                    stopped = {
                                        stopFlag.get() ||
                                            !services.isRunning() ||
                                            reloadWatcher.get()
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
                                                runCatching { client.emitLog(skipLine, true) }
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
                                            services.withProjectLock(projectDir) {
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
                                                    client::emitProgress,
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
                                        runCatching { client.emitLog(line, failed) }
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
                        services.hotReloadService.closeSession(projectDir, host, port)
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
            client.emitLog(
                "Watching ${effectiveRoots.joinToString { it.absolutePath }}: save a file to reload. Ctrl-C stops.",
                false,
            )

            // In the foreground until the client leaves, is cancelled, or another session replaces
            // this one.
            while (services.isRunning() && !BuildCancellation.isCancelled()) {
                val done =
                    try {
                        stopped.await(DEV_HEARTBEAT_MS, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        if (BuildCancellation.isCancelled()) throw BuildCancelledException()
                        break
                    }
                if (done) break
                try {
                    client.heartbeat()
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

    private fun devHeadless(
        projectDir: File,
        params: ConfigNode.ObjectNode,
        client: ClientStream,
    ): ConfigNode.ObjectNode {
        val profile =
            HeadlessDeviceProfile.resolve(
                device = strParam(params, "device"),
                size = strParam(params, "size"),
                density = doubleParam(params, "density")?.toFloat(),
                darkTheme =
                    boolParam(params, "dark") == true || boolParam(params, "darkTheme") == true,
                locale = strParam(params, "locale") ?: "en-US",
                fontScale = doubleParam(params, "fontScale")?.toFloat() ?: 1.0f,
            )
        val detach = boolParam(params, "detach") == true
        val opts =
            HeadlessSessionOptions(
                profile = profile,
                androidSdkDir = strParam(params, "androidSdkDir")?.let(::File),
                cacheDir = File(services.config.crowHome, "cache"),
                crowHome = services.config.crowHome,
                env = envParam(params) ?: emptyMap(),
            )
        val summary =
            services.withProjectLock(projectDir) {
                services.headlessSessionManager.startOrResume(
                    projectDir = projectDir,
                    options = opts,
                    restart = boolParam(params, "restart") == true,
                    wipeData = boolParam(params, "wipeData") == true,
                    onProgress = client::emitProgress,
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
        client.emitLog(summary.fidelityNotice, false)
        client.emitLog(
            "Headless session ready (${summary.device} ${summary.widthDp}x${summary.heightDp}dp @ ${summary.density}x, activity ${summary.activity})",
            false,
        )
        client.emitEvent(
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
            // Watch src/ for edits and hot-reload (Kotlin via CMD_RELOAD_CLASSES, res via
            // checkpoint-restart).
            var lastMtimes = snapshotProjectSourceMtimes(projectDir)
            var lastHeartbeatNs = System.nanoTime()
            try {
                while (services.isRunning()) {
                    BuildCancellation.checkCancelled()
                    Thread.sleep(300L)
                    val nowNs = System.nanoTime()
                    if (nowNs - lastHeartbeatNs >= 15_000_000_000L) {
                        client.heartbeat()
                        lastHeartbeatNs = nowNs
                    }
                    val curMtimes = snapshotProjectSourceMtimes(projectDir)
                    if (curMtimes != lastMtimes) {
                        lastMtimes = curMtimes
                        val reload =
                            services.withProjectLock(projectDir) {
                                services.headlessSessionManager.hotReload(
                                    projectDir,
                                    opts,
                                    client::emitProgress,
                                )
                            }
                        if (reload.ok) {
                            client.emitLog(
                                "Reloaded headless session (${reload.reloadedVia})",
                                false,
                            )
                        } else {
                            client.emitLog(
                                "Reload failed: ${reload.errorMessage ?: "unknown error"}",
                                true,
                            )
                        }
                    }
                }
            } catch (_: BuildCancelledException) {
                // Leave headless session checkpointed cleanly on Ctrl-C so subsequent commands can
                // resume.
                runCatching { services.headlessSessionManager.checkpoint(projectDir) }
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

    /** Lists all active `crow dev` watcher sessions (`DS-33`). */
    fun sessions(): ConfigNode.ObjectNode {
        val now = System.currentTimeMillis()
        val entries = devSessions.values.sortedBy { it.port }
        val sessionNodes = entries.map { s ->
            ConfigNode.ObjectNode(
                linkedMapOf(
                    "device" to (s.device?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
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
    fun stop(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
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
                "ports" to
                    ConfigNode.ArrayNode(stoppedPorts.map { ConfigNode.IntNode(it.toLong()) }),
                "stopped" to ConfigNode.IntNode(stoppedPorts.size.toLong()),
            )
        )
    }

    fun reload(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val useHeadless = services.resolveUseHeadlessRuntime(params, projectDir)
        if (useHeadless) {
            val outcome =
                services.withProjectLock(projectDir) {
                    services.headlessSessionManager.hotReload(
                        projectDir = projectDir,
                        options =
                            HeadlessSessionOptions(
                                cacheDir = File(services.config.crowHome, "cache"),
                                crowHome = services.config.crowHome,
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
            services.withProjectLock(projectDir) {
                services.hotReloadService.reload(
                    projectDir = projectDir,
                    options =
                        Tier2HotReloadOptions(
                            changedFiles = changedFiles,
                            host = host,
                            port = port,
                            minSdk = minSdk,
                            androidSdkDir = sdkDir,
                            cacheDir = File(services.config.crowHome, "cache"),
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
                "literalEdits" to ConfigNode.IntNode(res.literalEdits.toLong()),
                "skippedNoOp" to ConfigNode.BoolNode(res.skippedNoOp),
                "totalMs" to ConfigNode.IntNode(res.totalMs),
            )
        if (!res.ok) {
            reloadEntries["error"] = DaemonErrorEnvelope.errorNode("reload_failed", summary)
        }
        return ConfigNode.ObjectNode(reloadEntries)
    }

    /** Stops every session (the daemon is exiting). */
    fun closeAll() {
        for ((_, session) in devSessions) {
            runCatching { session.close() }
        }
        devSessions.clear()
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
            services.withProjectLock(projectDir) {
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
        services.hotReloadService.closeSession(projectDir, reloadOptions.host, reloadOptions.port)
        runCatching {
            services.withProjectLock(projectDir) { invokeDevWarmUp(projectDir, reloadOptions) }
        }
        val seconds = (System.nanoTime() - startNs) / 1_000_000_000.0
        return true to "restarted the app in ${"%.1f".format(seconds)} s ($restartReason)"
    }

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
            ?: buildHandlers.runOnDevice(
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
            ?: services.hotReloadService.warmUp(projectDir, options)

    private fun invokeDevReload(
        projectDir: File,
        options: Tier2HotReloadOptions,
    ): HotReloadOutcome =
        devReloadOverride?.invoke(projectDir, options)
            ?: services.hotReloadService.reload(projectDir = projectDir, options = options)

    /** One line describing a reload's outcome (the `live/reload` result and the `crow dev` log). */
    private fun reloadSummary(res: HotReloadOutcome): String =
        when {
            !res.ok -> res.message.ifBlank { "Tier-2 hot reload failed" }
            res.literalEdits > 0 ->
                "Updated ${res.literalEdits} ${if (res.literalEdits == 1) "value" else "values"} in " +
                    "${res.totalMs} ms (no compile, push=${res.pushMs}ms, apply=${res.applyMs}ms)"
            res.skippedNoOp -> "Hot reload skipped (0 changed classes, ${res.totalMs} ms)"
            else ->
                "Reloaded ${res.changedClassCount} class(es) (${res.dexBytes} B delta DEX) in ${res.totalMs} ms " +
                    "(compile=${res.compileMs}ms, diff=${res.diffMs}ms, dex=${res.dexMs}ms, push=${res.pushMs}ms, apply=${res.applyMs}ms)"
        }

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
}

/** The project's main source roots that exist inside [projectDir]: what `crow dev` watches. */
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
