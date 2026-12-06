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
import crow.lens.Lens
import crow.lens.LensTheme
import crow.lens.agent.AgentMarkdown
import crow.lens.agent.AgentMessage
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
    /** Plain `Text` instead of markdown: separates the list's cost from markdown's. */
    private val plain = signal(false)
    private var receiver: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidScheduler.install()
        recorder = FrameMetricsRecorder(this).also { it.start() }
        val host = CrowView(this)
        setContentView(host)
        enableEdgeToEdge()
        host.setContent { StreamScreen(reply, streaming, plain) }

        val r =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != ACTION_START || streaming.value) return
                    plain.value = intent.getBooleanExtra("plain", false)
                    start(
                        cps = intent.getIntExtra("cps", 400),
                        tickMs = intent.getIntExtra("tick", 32).toLong(),
                    )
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
    private fun start(cps: Int, tickMs: Long) {
        val chunk = (cps * tickMs / 1000).toInt().coerceAtLeast(1)
        reply.value = ""
        streaming.value = true
        recorder.reset()
        val startedAt = SystemClock.uptimeMillis()
        var sent = 0
        val tick =
            object : Runnable {
                override fun run() {
                    sent = minOf(Reply.length, sent + chunk)
                    reply.value = Reply.substring(0, sent)
                    if (sent < Reply.length) {
                        main.postDelayed(this, tickMs)
                    } else {
                        streaming.value = false
                        // Let the last frames land before reading them.
                        main.postDelayed(
                            {
                                val ms = SystemClock.uptimeMillis() - startedAt
                                recorder.dump(
                                    "\"mode\":\"${if (plain.value) "plain" else "markdown"}\",\"cps\":$cps,\"tickMs\":$tickMs,\"chars\":${Reply.length}," +
                                        "\"streamMs\":$ms"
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
private fun StreamScreen(reply: Read<String>, streaming: Read<Boolean>, plain: Read<Boolean>) {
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
                        if (plain.value) {
                            Text(reply.value, style = Lens.typography.body, color = Lens.colors.foreground)
                        } else if (reply.value.isNotEmpty()) {
                            AgentMarkdown(text = reply.value, isStreaming = streaming.value)
                        }
                    }
                }
            }
        }
    }
}
