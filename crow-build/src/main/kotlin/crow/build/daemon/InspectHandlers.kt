package crow.build.daemon

import crow.build.headless.HeadlessDeviceProfile
import crow.build.headless.HeadlessSessionOptions
import crow.build.headless.WorkerJson
import crow.build.live.DevAgentClient
import crow.codegen.manifest.ConfigNode
import crow.codegen.manifest.JsoncParser
import crow.codegen.manifest.ManifestLoader
import crow.codegen.manifest.toCanonicalJson
import java.io.File

/** Reads and drives a running app, on a device or in a headless session. */
internal class InspectHandlers(private val services: DaemonServices) {
    fun inspect(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val target = (strParam(params, "target") ?: "tree").lowercase()
        val cwd =
            strParam(params, "cwd")?.let(::File)
                ?: strParam(params, "projectDir")?.let(::File)
                ?: File(".")
        val projectDir = (strParam(params, "projectDir")?.let(::File) ?: cwd).canonicalFile
        val useHeadless = services.resolveUseHeadlessRuntime(params, projectDir)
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
                            useHeadless ->
                                services.headlessSessionManager.inspectTree(projectDir, filter)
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
                                if (isQuery)
                                    services.headlessSessionManager.semanticQuery(projectDir, qJson)
                                else
                                    services.headlessSessionManager.semanticSnapshot(
                                        projectDir,
                                        qJson,
                                    )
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
                        useHeadless ->
                            services.headlessSessionManager.inspectTree(projectDir, filter)
                        adbTarget != null -> DevAgentClient.inspectTree(adbTarget, filter)
                        else -> DevAgentClient.inspectTree(host, port, filter)
                    }
                jsonInspectResult("tree", json)
            }
            "signals",
            "graph" -> {
                val json =
                    when {
                        useHeadless ->
                            services.headlessSessionManager.inspectGraph(projectDir, filter)
                        adbTarget != null -> DevAgentClient.inspectGraph(adbTarget, filter)
                        else -> DevAgentClient.inspectGraph(host, port, filter)
                    }
                jsonInspectResult("signals", json)
            }
            "hit-test",
            "hittest" -> {
                val json =
                    when {
                        useHeadless -> services.headlessSessionManager.hitTest(projectDir, x, y)
                        adbTarget != null -> DevAgentClient.hitTest(adbTarget, x, y)
                        else -> DevAgentClient.hitTest(host, port, x, y)
                    }
                jsonInspectResult("hit-test", json)
            }
            "screenshot",
            "png" -> {
                val format =
                    strParam(params, "format")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                        ?: if (outPath?.endsWith(".webp", ignoreCase = true) == true) "webp"
                        else "png"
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
                        useHeadless ->
                            services.headlessSessionManager.screenshot(projectDir, optsJson)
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
                    val defaultFile =
                        if (format == "webp") "crow-screenshot.webp" else "crow-screenshot.png"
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
                        useHeadless ->
                            services.headlessSessionManager.captureTrace(projectDir, durationMs)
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

    fun act(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val useHeadless = services.resolveUseHeadlessRuntime(params, projectDir)
        val adbTarget = if (useHeadless) null else resolveDaemonAdbTargetOrNull(params, projectDir)
        val host = if (useHeadless) "headless" else requireLoopbackHostParam(params)
        val port = requirePortParam(params, 19876)
        val jsonClient = boolParam(params, "json") == true
        val mode = strParam(params, "mode")?.trim()?.lowercase()
        val stepsNode = params.entries["steps"]
        val stepsRaw = strParam(params, "stepsJson")

        val replyJson =
            if (
                mode != "pointer" &&
                    (stepsNode is ConfigNode.ArrayNode || !stepsRaw.isNullOrBlank())
            ) {
                val payloadJson =
                    if (stepsNode is ConfigNode.ArrayNode) {
                        ConfigNode.ObjectNode(linkedMapOf("steps" to stepsNode)).toCanonicalJson()
                    } else {
                        val trimmed = stepsRaw.orEmpty().trim()
                        if (trimmed.startsWith("[")) """{"steps":$trimmed}""" else trimmed
                    }
                when {
                    useHeadless ->
                        services.headlessSessionManager.semanticAct(projectDir, payloadJson)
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
                    useHeadless -> services.headlessSessionManager.act(projectDir, payloadJson)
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

    fun session(params: ConfigNode.ObjectNode, client: ClientStream): ConfigNode.ObjectNode {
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
                        services.withProjectLock(projectDir) {
                            services.headlessSessionManager.startOrResume(
                                projectDir = projectDir,
                                options =
                                    HeadlessSessionOptions(
                                        profile = profile,
                                        cacheDir = File(services.config.crowHome, "cache"),
                                        crowHome = services.config.crowHome,
                                    ),
                                restart = action == "restart",
                                wipeData = boolParam(params, "wipeData") == true,
                                onProgress = client::emitProgress,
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
                    val s = services.headlessSessionManager.status(projectDir)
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
                    val s = services.headlessSessionManager.checkpoint(projectDir)
                    mapOf("ok" to (s != null), "status" to (s?.status?.wireName ?: "stopped"))
                }
                "stop" -> {
                    val s =
                        services.headlessSessionManager.stop(
                            projectDir,
                            boolParam(params, "wipeData") == true,
                        )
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

    fun logs(params: ConfigNode.ObjectNode): ConfigNode.ObjectNode {
        val projectDir = File(strParam(params, "projectDir") ?: ".").canonicalFile
        val cursor = intParam(params, "cursor")?.toLong() ?: 0L
        val level = strParam(params, "level")
        val limit = (intParam(params, "limit") ?: 200).coerceIn(1, 2000)
        val res = services.headlessSessionManager.logs(projectDir, cursor, level, limit)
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
            runCatching { ManifestLoader.load(projectDir).manifest.resolvedApplicationId }
                .getOrNull() ?: return null
        val serial = if (rawTarget.equals("device", ignoreCase = true)) null else rawTarget
        return DevAgentClient.AdbTarget(applicationId = appId, serial = serial, env = env)
    }

    private fun parseDevAgentJson(raw: String): ConfigNode = runCatching {
        JsoncParser.parse(raw, "<dev-agent>")
    }
        .getOrElse {
            ConfigNode.StringNode(raw)
        }
}
