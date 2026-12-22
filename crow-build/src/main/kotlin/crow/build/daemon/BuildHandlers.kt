package crow.build.daemon

import crow.build.android.AdbRunner
import crow.build.android.AndroidBuildOptions
import crow.build.android.AndroidSdkLocator
import crow.build.android.BuildCancellation
import crow.build.android.BuildProgressEvent
import crow.build.android.TestRunner
import crow.build.android.installFailureHint
import crow.build.android.plural
import crow.build.headless.PreviewRunner
import crow.codegen.manifest.ConfigNode
import crow.live.CompileDiagnostic
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Compiles, tests, renders and runs a project. */
internal class BuildHandlers(private val services: DaemonServices) {
    /** `build/android`: an APK, or an App Bundle with `bundle`. */
    fun android(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".")
        val release = boolParam(params, "release") ?: false
        val explicitMinify = boolParam(params, "minify")
        val noMinify = boolParam(params, "noMinify") ?: false
        if (explicitMinify == true && noMinify) {
            throw InvalidParamsException("Cannot combine 'minify: true' with 'noMinify: true'")
        }
        val minify = if (noMinify) false else (explicitMinify ?: release)
        val bundle = boolParam(params, "bundle") ?: false
        val apks = boolParam(params, "apks") ?: false
        val locked = boolParam(params, "locked") ?: false
        val flavor = strParam(params, "flavor")?.takeIf { it.isNotBlank() }
        val versionCodeOverride = optionalPositiveIntParam(params, "versionCode")
        val versionNameOverride = strParam(params, "versionName")?.takeIf { it.isNotBlank() }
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
        client.emitDaemonLog(
            "daemon pid=${ProcessHandle.current().pid()} build/android project=${projectDir.absolutePath} variant=${if (release) "release" else "debug"}"
        )
        val res =
            services.withHeavyJob(forksJvm = release || bundle || apks) {
                services.withProjectLock(projectDir) {
                    services.androidPipeline.build(
                        projectDir = projectDir,
                        options =
                            AndroidBuildOptions(
                                release = release,
                                minify = minify,
                                locked = locked,
                                androidSdkDir = sdkDir,
                                cacheDir = File(services.config.crowHome, "cache"),
                                flavor = flavor,
                                versionCodeOverride = versionCodeOverride,
                                versionNameOverride = versionNameOverride,
                                env = clientEnv,
                                bundle = bundle,
                                apks = apks,
                            ),
                        onProgress = client::emitProgress,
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
                    (finalAab?.absolutePath?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "apksPath" to
                    (res.apksFile?.absolutePath?.let(ConfigNode::StringNode)
                        ?: ConfigNode.NullNode()),
                "apkName" to
                    (finalArtifact?.name?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "apkPath" to
                    (finalApk?.absolutePath?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "apkSizeBytes" to (apkSizeBytes?.let(ConfigNode::IntNode) ?: ConfigNode.NullNode()),
                "applicationId" to ConfigNode.StringNode(res.applicationId),
                "diagnostics" to diagnosticsArrayNode(res.diagnostics),
                "durationMs" to ConfigNode.IntNode(res.durationMs),
                "exitCode" to ConfigNode.IntNode(if (res.ok) 0L else 1L),
                "launchActivity" to
                    (res.launchActivity?.let(ConfigNode::StringNode) ?: ConfigNode.NullNode()),
                "mappingPath" to
                    (res.mappingFile?.absolutePath?.let(ConfigNode::StringNode)
                        ?: ConfigNode.NullNode()),
                "ok" to ConfigNode.BoolNode(res.ok),
                "output" to
                    ConfigNode.StringNode(
                        if (res.ok) {
                            if (finalAab != null) {
                                val apksNote =
                                    res.apksFile
                                        ?.let { "\nBuilt universal APKS: ${it.absolutePath}" }
                                        .orEmpty()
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
        return ConfigNode.ObjectNode(buildEntries)
    }

    /** `build/test`: the project's tests in a forked JVM. */
    fun test(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".")
        val filter = strParam(params, "filter")
        val locked = boolParam(params, "locked") ?: false
        val sdkDir = strParam(params, "androidSdkDir")?.let(::File)
        val clientEnv = envParam(params)
        client.emitDaemonLog(
            "daemon pid=${ProcessHandle.current().pid()} build/test project=${projectDir.absolutePath}" +
                (filter?.let { " filter=$it" }.orEmpty())
        )
        val res =
            services.withHeavyJob(forksJvm = true) {
                services.withProjectLock(projectDir) {
                    services.testRunner.run(
                        projectDir = projectDir,
                        options =
                            TestRunner.Options(
                                filter = filter,
                                locked = locked,
                                androidSdkDir = sdkDir,
                                cacheDir = File(services.config.crowHome, "cache"),
                                env = clientEnv,
                            ),
                        onProgress = client::emitProgress,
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
                res.errorMessage ?: "Tests failed: ${res.failed} failed, ${res.passed} passed"
            }
        val testEntries =
            linkedMapOf<String, ConfigNode>(
                "cases" to
                    ConfigNode.ArrayNode(
                        res.cases.map { c ->
                            ConfigNode.ObjectNode(
                                linkedMapOf(
                                    "className" to ConfigNode.StringNode(c.className),
                                    "durationMs" to ConfigNode.IntNode(c.durationMs),
                                    "failureLocation" to
                                        (c.failureLocation?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "failureMessage" to
                                        (c.failureMessage?.let(ConfigNode::StringNode)
                                            ?: ConfigNode.NullNode()),
                                    "methodName" to ConfigNode.StringNode(c.methodName),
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
        return ConfigNode.ObjectNode(testEntries)
    }

    /** `build/preview`: every `@Preview` as an image. */
    fun preview(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode {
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
        val density = doubleParam(params, "density")?.toFloat() ?: PreviewRunner.DEFAULT_DENSITY
        if (!density.isFinite() || density <= 0f) {
            throw InvalidParamsException(
                "Invalid 'density' parameter '$density' (expected a positive number)"
            )
        }
        val dumpTree = boolParam(params, "dump") ?: false
        val locked = boolParam(params, "locked") ?: false
        val sdkDir = strParam(params, "androidSdkDir")?.let(::File)
        val clientEnv = envParam(params)
        client.emitDaemonLog(
            "daemon pid=${ProcessHandle.current().pid()} build/preview project=${projectDir.absolutePath} outDir=${outDir.absolutePath}" +
                (filter?.let { " filter=$it" }.orEmpty())
        )
        val res =
            services.withHeavyJob(forksJvm = true) {
                services.withProjectLock(projectDir) {
                    services.previewRunner.run(
                        projectDir = projectDir,
                        options =
                            PreviewRunner.Options(
                                outDir = outDir,
                                filter = filter,
                                density = density,
                                dumpTree = dumpTree,
                                locked = locked,
                                androidSdkDir = sdkDir,
                                cacheDir = File(services.config.crowHome, "cache"),
                                env = clientEnv,
                            ),
                        onProgress = client::emitProgress,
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
        return ConfigNode.ObjectNode(previewEntries)
    }

    /** `build/diagnostics`: compiles without packaging. */
    fun diagnostics(params: ConfigNode.ObjectNode): ConfigNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".")
        val res =
            services.withProjectLock(projectDir) {
                services.androidPipeline.checkDiagnostics(
                    projectDir = projectDir,
                    options =
                        AndroidBuildOptions(cacheDir = File(services.config.crowHome, "cache")),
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
        return ConfigNode.ObjectNode(diagEntries)
    }

    /** `build/run`: builds, installs and starts the app. */
    fun run(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".")
        val release = boolParam(params, "release") ?: false
        val device = requireValidDeviceSerial(params)
        val flavor = strParam(params, "flavor")?.takeIf { it.isNotBlank() }
        val versionCodeOverride = optionalPositiveIntParam(params, "versionCode")
        val versionNameOverride = strParam(params, "versionName")?.takeIf { it.isNotBlank() }
        val clientEnv = envParam(params)
        client.emitDaemonLog(
            "daemon pid=${ProcessHandle.current().pid()} build/run project=${projectDir.absolutePath} device=${device ?: "auto"} flavor=${flavor ?: "default"}"
        )
        return runOnDevice(
            projectDir = projectDir,
            release = release,
            device = device,
            emitProgress = client::emitProgress,
            flavor = flavor,
            versionCodeOverride = versionCodeOverride,
            versionNameOverride = versionNameOverride,
            env = clientEnv,
        )
    }

    /**
     * Builds [projectDir], installs it on [device] and starts it: `crow run` and the first step of
     * `crow dev`. Install and launch report progress too, so the terminal never sits silent.
     */
    fun runOnDevice(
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
            services.withProjectLock(projectDir) {
                services.androidPipeline.build(
                    projectDir = projectDir,
                    options =
                        AndroidBuildOptions(
                            release = release,
                            cacheDir = File(services.config.crowHome, "cache"),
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
}
