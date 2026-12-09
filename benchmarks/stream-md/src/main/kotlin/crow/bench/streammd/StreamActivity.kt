package crow.bench.streammd

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import crow.agent.ui.MessageRole
import crow.agent.ui.MessageStatus
import crow.genui.GenUiActionHandler
import crow.genui.GenUiSecurityPolicy
import crow.genui.GenUiStandard
import crow.genui.GenUiStateRegistry
import crow.genui.GenUiStreamParser
import crow.genui.GenUiValue
import crow.lens.Lens
import crow.lens.LensTheme
import crow.lens.agent.AgentMarkdown
import crow.lens.agent.AgentMessage
import crow.lens.agent.LensGenUiCards
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.signal
import crow.ui.Box
import crow.ui.LazyColumn
import crow.ui.LazyListState
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.StickToBottomState
import crow.ui.Text
import crow.ui.background
import crow.ui.dp
import crow.ui.enableEdgeToEdge
import crow.ui.fillMaxSize
import crow.ui.node.AndroidScheduler
import crow.ui.node.CrowView
import crow.ui.setContent
import crow.ui.stickToBottom

/**
 * Streams [Reply] into a Lens chat list the way Raven shows a model's answer, and records frame
 * times while it streams. `am broadcast -a crow.streammd.START --ei cps <chars/s> --ei tick <ms>`
 * starts a run; when it ends, one JSON line goes to `StreamMdMetrics` (see measure.sh).
 */
class StreamActivity : Activity() {
    private lateinit var recorder: FrameMetricsRecorder
    private val main = Handler(Looper.getMainLooper())
    private val reply = signal("")
    private val streaming = signal(false)
    /** Mode: "markdown", "plain", or "genui". */
    private val mode = signal("markdown")
    private val genUiCatalog = GenUiStandard.catalog()
    private val seenCardKeys = LinkedHashSet<Long>()
    private var genUiRegistry = newGenUiRegistry()
    private val genUiHandler =
        object : GenUiActionHandler {
            override fun onSendMessage(text: String, security: GenUiSecurityPolicy) = Unit
            override fun onCallTool(toolName: String, argumentsJson: String, security: GenUiSecurityPolicy) = Unit
            override fun onOpenUrl(url: String, security: GenUiSecurityPolicy) = Unit
        }
    private var receiver: BroadcastReceiver? = null

    private fun newGenUiRegistry(): GenUiStateRegistry {
        seenCardKeys.clear()
        return GenUiStateRegistry(genUiCatalog) { key ->
            seenCardKeys += key
            emptyMap()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidScheduler.install()
        recorder = FrameMetricsRecorder(this).also { it.start() }
        val host = CrowView(this)
        setContentView(host)
        enableEdgeToEdge()
        host.setContent {
            StreamScreen(
                reply = reply,
                streaming = streaming,
                mode = mode,
                genUiCards = { LensGenUiCards(genUiRegistry, genUiHandler) },
            )
        }

        val r =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != ACTION_START || streaming.value) return
                    val requestedMode =
                        intent.getStringExtra("mode")
                            ?: if (intent.getBooleanExtra("plain", false)) "plain" else "markdown"
                    when (requestedMode) {
                        "genui_parse" -> runGenUiParseBench(intent.getIntExtra("iters", 200))
                        "genui_interact" ->
                            runGenUiInteractBench(
                                steps = intent.getIntExtra("steps", 60),
                                tickMs = intent.getIntExtra("tick", 16).toLong(),
                            )
                        else -> {
                            reply.value = ""
                            mode.value = requestedMode
                            if (requestedMode == "genui") {
                                genUiRegistry = newGenUiRegistry()
                            }
                            start(
                                source = if (requestedMode == "genui") GenUiReply else Reply,
                                modeName = requestedMode,
                                cps = intent.getIntExtra("cps", 400),
                                tickMs = intent.getIntExtra("tick", 32).toLong(),
                            )
                        }
                    }
                }
            }
        receiver = r
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(r, IntentFilter(ACTION_START), Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(r, IntentFilter(ACTION_START))
        }
    }

    /** Appends [cps] characters a second in ticks of [tickMs], like tokens arriving in bursts. */
    private fun start(source: String, modeName: String, cps: Int, tickMs: Long) {
        val chunk = (cps * tickMs / 1000).toInt().coerceAtLeast(1)
        reply.value = ""
        streaming.value = true
        recorder.reset()
        val startedAt = SystemClock.uptimeMillis()
        var sent = 0
        val tick =
            object : Runnable {
                override fun run() {
                    sent = minOf(source.length, sent + chunk)
                    reply.value = source.substring(0, sent)
                    if (sent < source.length) {
                        main.postDelayed(this, tickMs)
                    } else {
                        streaming.value = false
                        // Let the last frames land before reading them.
                        main.postDelayed(
                            {
                                val ms = SystemClock.uptimeMillis() - startedAt
                                val genUiMeta =
                                    if (modeName == "genui") {
                                        val states = seenCardKeys.map { genUiRegistry.state(it) }
                                        val nodes = states.sumOf { it.spec.nodes.size }
                                        val diags = states.sumOf { it.diagnostics.size }
                                        ",\"nodes\":$nodes,\"diagnostics\":$diags"
                                    } else {
                                        ""
                                    }
                                recorder.dump(
                                    "\"mode\":\"$modeName\",\"cps\":$cps,\"tickMs\":$tickMs,\"chars\":${source.length}," +
                                        "\"streamMs\":$ms$genUiMeta"
                                )
                                Log.i(FrameMetricsRecorder.TAG, "done")
                            },
                            500,
                        )
                    }
                }
            }
        main.postDelayed(tick, tickMs)
    }

    /**
     * Drives live local state mutations (Slider drag, Toggle flip, Tabs switch) inside the already
     * rendered 30-node card at [tickMs] intervals and records frame times (`RAVEN-R10.md` §7.2).
     */
    private fun runGenUiInteractBench(steps: Int, tickMs: Long) {
        val card = seenCardKeys.firstOrNull()?.let { genUiRegistry.state(it) }
        if (card == null) {
            Log.e(FrameMetricsRecorder.TAG, "genui_interact: no rendered card")
            Log.i(FrameMetricsRecorder.TAG, "done")
            return
        }
        val nodes = card.spec.nodes.size
        val diags = card.diagnostics.size
        val store = card.store
        recorder.reset()
        val startedAt = SystemClock.uptimeMillis()
        var step = 0
        val tick =
            object : Runnable {
                override fun run() {
                    // Alternate Slider sweep, Toggle flip, and Tabs switch inside the 30-node card.
                    val budget = 50.0 + ((step * 10) % 360)
                    store.set("/budget", GenUiValue.Num(budget))
                    if (step % 4 == 0) {
                        store.set("/remind", GenUiValue.Bool((step / 4) % 2 == 0))
                    }
                    if (step % 6 == 0) {
                        store.set("/day", GenUiValue.Str(if ((step / 6) % 2 == 0) "sun" else "sat"))
                    }
                    step++
                    if (step < steps) {
                        main.postDelayed(this, tickMs)
                    } else {
                        main.postDelayed(
                            {
                                val ms = SystemClock.uptimeMillis() - startedAt
                                recorder.dump(
                                    "\"mode\":\"genui_interact\",\"steps\":$steps,\"tickMs\":$tickMs," +
                                        "\"nodes\":$nodes,\"diagnostics\":$diags,\"elapsedMs\":$ms"
                                )
                                Log.i(FrameMetricsRecorder.TAG, "done")
                            },
                            300,
                        )
                    }
                }
            }
        main.postDelayed(tick, tickMs)
    }

    /** Measures per-line `GenUiStreamParser` latency on the 80-node spec on-device (`RAVEN-R10.md` §7.2). */
    private fun runGenUiParseBench(iters: Int) {
        val lines = GenUiSpec80Lines.map { "$it\n" }
        // Warm up JIT/ART before timing.
        repeat(20) {
            val p = GenUiStreamParser(genUiCatalog)
            for (line in lines) p.append(line)
            p.close()
        }
        val lineNs = LongArray(iters * lines.size)
        var idx = 0
        var lastNodes = 0
        var lastDiags = 0
        repeat(iters) {
            val p = GenUiStreamParser(genUiCatalog)
            for (line in lines) {
                val t0 = System.nanoTime()
                p.append(line)
                lineNs[idx++] = System.nanoTime() - t0
            }
            p.close()
            lastNodes = p.spec.nodes.size
            lastDiags = p.diagnostics.size
        }
        lineNs.sort()
        fun pctMs(p: Double): String {
            val i = ((lineNs.size - 1) * p).toInt().coerceIn(0, lineNs.lastIndex)
            return String.format(java.util.Locale.US, "%.4f", lineNs[i] / 1_000_000.0)
        }
        val json =
            "{\"mode\":\"genui_parse\",\"iters\":$iters,\"linesPerSpec\":${lines.size}," +
                "\"nodes\":$lastNodes,\"diagnostics\":$lastDiags," +
                "\"lineP50Ms\":${pctMs(0.50)},\"lineP90Ms\":${pctMs(0.90)},\"lineP99Ms\":${pctMs(0.99)},\"lineMaxMs\":${pctMs(1.0)}}"
        Log.i(FrameMetricsRecorder.TAG, json)
        Log.i(FrameMetricsRecorder.TAG, "done")
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        receiver?.let { runCatching { unregisterReceiver(it) } }
        recorder.stop()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "crow.streammd.START"
    }
}

@Ui
private fun StreamScreen(
    reply: Read<String>,
    streaming: Read<Boolean>,
    mode: Read<String>,
    @Once genUiCards: () -> LensGenUiCards,
) {
    LensTheme(dark = true) {
        val listState = LazyListState()
        val stick = StickToBottomState(listState)
        Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().stickToBottom(stick),
                state = listState,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 48.dp),
            ) {
                items(History, key = { it.second }) { (fromUser, text) ->
                    if (fromUser) {
                        AgentMessage(role = MessageRole.User) {
                            Text(text, style = Lens.typography.body, color = Lens.colors.foreground)
                        }
                    } else {
                        AgentMessage(role = MessageRole.Assistant) { AgentMarkdown(text = text) }
                    }
                }
                item(key = "reply") {
                    AgentMessage(
                        role = MessageRole.Assistant,
                        status = if (streaming.value) MessageStatus.Working else MessageStatus.Sent,
                        showFooter = !streaming.value,
                    ) {
                        when (mode.value) {
                            "plain" -> Text(reply.value, style = Lens.typography.body, color = Lens.colors.foreground)
                            "genui" ->
                                if (reply.value.isNotEmpty()) {
                                    AgentMarkdown(
                                        text = reply.value,
                                        isStreaming = streaming.value,
                                        genUi = genUiCards(),
                                    )
                                }
                            else ->
                                if (reply.value.isNotEmpty()) {
                                    AgentMarkdown(text = reply.value, isStreaming = streaming.value)
                                }
                        }
                    }
                }
            }
        }
    }
}
