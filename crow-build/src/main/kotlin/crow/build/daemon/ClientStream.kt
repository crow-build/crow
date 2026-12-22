package crow.build.daemon

import crow.build.android.BuildCancellation
import crow.build.android.BuildProgressEvent
import crow.codegen.manifest.ConfigNode

/**
 * The client's side of one RPC call: progress, terminal lines and events sent while the call runs.
 * A call without a stream ([streamId] 0) and a cancelled job send nothing.
 */
internal class ClientStream(
    private val streamId: Int,
    private val verbose: Boolean,
    private val sendFrame: (DaemonFrame) -> Unit,
) {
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

    /** Verbose-only daemon log line (`daemon/log`), shown by `crow` when `-v/--verbose` is set. */
    fun emitDaemonLog(line: String) {
        if (streamId == 0 || !verbose || BuildCancellation.isCancelled()) return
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

    /** A line for the client's terminal (stderr when [stderr]), as a `live/log` notification. */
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
     * Proves the client is still there: throws once it has gone (a `crow dev` stopped with Ctrl-C).
     */
    fun heartbeat() {
        if (streamId == 0) throw java.io.IOException("no stream to the client")
        sendNotification(sendFrame, streamId, "live/heartbeat", linkedMapOf())
    }
}
