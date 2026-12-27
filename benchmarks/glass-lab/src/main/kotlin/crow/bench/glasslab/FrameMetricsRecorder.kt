package crow.bench.glasslab

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.FrameMetrics
import android.view.Window

/**
 * Records per-frame durations from Android's [Window.OnFrameMetricsAvailableListener] during
 * scripted scroll runs and emits a single JSON summary line on `GlassLabMetrics` when prompted by
 * `am broadcast -a crow.glasslab.DUMP_METRICS` (or reset via `RESET_METRICS`).
 */
class FrameMetricsRecorder(private val activity: Activity, private val flavor: String) {
    private val lock = Any()
    private val totalNs = ArrayList<Long>(2048)
    private val uiNs = ArrayList<Long>(2048)
    private val rtNs = ArrayList<Long>(2048)
    private val gpuNs = ArrayList<Long>(2048)
    /** Every stage of each frame over 16 ms, to say where a slow frame's time went. */
    private val slowStages = ArrayList<LongArray>(256)
    private var thread: HandlerThread? = null
    private var listener: Window.OnFrameMetricsAvailableListener? = null
    private var receiver: BroadcastReceiver? = null

    fun start() {
        GpuLoad.start(activity.intent.getIntExtra("load", 0))
        val ht = HandlerThread("glass-lab-metrics").apply { start() }
        thread = ht
        val l = Window.OnFrameMetricsAvailableListener { _, fm, _ ->
            val total = fm.getMetric(FrameMetrics.TOTAL_DURATION)
            val ui =
                fm.getMetric(FrameMetrics.INPUT_HANDLING_DURATION) +
                    fm.getMetric(FrameMetrics.ANIMATION_DURATION) +
                    fm.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION) +
                    fm.getMetric(FrameMetrics.DRAW_DURATION)
            val rt =
                fm.getMetric(FrameMetrics.SYNC_DURATION) +
                    fm.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION) +
                    fm.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)
            // The GPU's own time for the frame (API 31+): what glass shaders and blurs cost,
            // which neither thread's duration shows.
            val gpu = if (Build.VERSION.SDK_INT >= 31) fm.getMetric(FrameMetrics.GPU_DURATION) else 0L
            val stages =
                if (total > SLOW_NS) LongArray(STAGES.size) { fm.getMetric(STAGES[it].second) }
                else null
            synchronized(lock) {
                if (stages != null) slowStages.add(stages)
                totalNs.add(total)
                uiNs.add(ui)
                rtNs.add(rt)
                gpuNs.add(gpu)
            }
        }
        listener = l
        activity.window.addOnFrameMetricsAvailableListener(l, Handler(ht.looper))

        val r =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.action) {
                        ACTION_RESET -> reset()
                        ACTION_DUMP -> dump()
                    }
                }
            }
        receiver = r
        val filter =
            IntentFilter().apply {
                addAction(ACTION_RESET)
                addAction(ACTION_DUMP)
            }
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag") activity.registerReceiver(r, filter)
        }
    }

    fun stop() {
        receiver?.let { runCatching { activity.unregisterReceiver(it) } }
        receiver = null
        listener?.let { runCatching { activity.window.removeOnFrameMetricsAvailableListener(it) } }
        listener = null
        thread?.quitSafely()
        thread = null
    }

    fun reset() =
        synchronized(lock) {
            totalNs.clear()
            uiNs.clear()
            rtNs.clear()
            gpuNs.clear()
            slowStages.clear()
        }

    fun dump() {
        val totals: LongArray
        val uis: LongArray
        val rts: LongArray
        val gpus: LongArray
        val slow: List<LongArray>
        synchronized(lock) {
            slow = ArrayList(slowStages)
            totals = totalNs.toLongArray()
            uis = uiNs.toLongArray()
            rts = rtNs.toLongArray()
            gpus = gpuNs.toLongArray()
        }
        totals.sort()
        uis.sort()
        rts.sort()
        gpus.sort()
        val n = totals.size
        val jank16 = totals.count { it > 16_666_667L }
        val json = buildString {
            append('{')
            append("\"flavor\":\"").append(flavor).append("\",")
            append("\"frames\":").append(n).append(',')
            append("\"janky16ms\":").append(jank16).append(',')
            append("\"totalP50Ms\":").append(pctMs(totals, 0.50)).append(',')
            append("\"totalP90Ms\":").append(pctMs(totals, 0.90)).append(',')
            append("\"totalP99Ms\":").append(pctMs(totals, 0.99)).append(',')
            append("\"uiP50Ms\":").append(pctMs(uis, 0.50)).append(',')
            append("\"uiP90Ms\":").append(pctMs(uis, 0.90)).append(',')
            append("\"rtP50Ms\":").append(pctMs(rts, 0.50)).append(',')
            append("\"rtP90Ms\":").append(pctMs(rts, 0.90)).append(',')
            append("\"gpuP50Ms\":").append(pctMs(gpus, 0.50)).append(',')
            append("\"gpuP90Ms\":").append(pctMs(gpus, 0.90)).append(',')
            append("\"gpuP99Ms\":").append(pctMs(gpus, 0.99))
            // Median of each stage across the frames over 16 ms.
            append(",\"slow\":{")
            for (i in STAGES.indices) {
                val v = LongArray(slow.size) { slow[it][i] }.also { it.sort() }
                if (i > 0) append(',')
                append('"').append(STAGES[i].first).append("\":").append(pctMs(v, 0.50))
            }
            append('}')
            append('}')
        }
        Log.i(TAG, json)
    }

    private fun pctMs(sortedNs: LongArray, p: Double): String {
        if (sortedNs.isEmpty()) return "0.00"
        val idx = ((sortedNs.size - 1) * p).toInt().coerceIn(0, sortedNs.lastIndex)
        return String.format(java.util.Locale.US, "%.2f", sortedNs[idx] / 1_000_000.0)
    }

    companion object {
        private const val SLOW_NS = 16_666_667L
        private val STAGES =
            listOf(
                "unknownDelay" to FrameMetrics.UNKNOWN_DELAY_DURATION,
                "input" to FrameMetrics.INPUT_HANDLING_DURATION,
                "animation" to FrameMetrics.ANIMATION_DURATION,
                "layout" to FrameMetrics.LAYOUT_MEASURE_DURATION,
                "draw" to FrameMetrics.DRAW_DURATION,
                "sync" to FrameMetrics.SYNC_DURATION,
                "commandIssue" to FrameMetrics.COMMAND_ISSUE_DURATION,
                "swapBuffers" to FrameMetrics.SWAP_BUFFERS_DURATION,
                "gpu" to FrameMetrics.GPU_DURATION,
                "total" to FrameMetrics.TOTAL_DURATION,
            )
        const val TAG = "GlassLabMetrics"
        const val ACTION_RESET = "crow.glasslab.RESET_METRICS"
        const val ACTION_DUMP = "crow.glasslab.DUMP_METRICS"
    }
}
