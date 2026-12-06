package crow.bench.streammd

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.FrameMetrics
import android.view.Window

/**
 * Records every frame's durations from [Window.OnFrameMetricsAvailableListener] (as Glass Lab does)
 * between [reset] and [dump], and logs one JSON line on `StreamMdMetrics`.
 */
class FrameMetricsRecorder(private val activity: Activity) {
    private val lock = Any()
    private val totalNs = ArrayList<Long>(4096)
    private val uiNs = ArrayList<Long>(4096)
    private val rtNs = ArrayList<Long>(4096)
    private var missedDeadline = 0
    private var thread: HandlerThread? = null
    private var listener: Window.OnFrameMetricsAvailableListener? = null

    fun start() {
        val ht = HandlerThread("stream-md-metrics").apply { start() }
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
            // The display's own deadline (8.3 ms at 120 Hz), from API 31.
            val missed =
                Build.VERSION.SDK_INT >= 31 && total > fm.getMetric(FrameMetrics.DEADLINE)
            synchronized(lock) {
                totalNs.add(total)
                uiNs.add(ui)
                rtNs.add(rt)
                if (missed) missedDeadline++
            }
        }
        listener = l
        activity.window.addOnFrameMetricsAvailableListener(l, Handler(ht.looper))
    }

    fun stop() {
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
            missedDeadline = 0
        }

    fun dump(extra: String) {
        val (totals, uis, rts, missed) =
            synchronized(lock) {
                Quad(totalNs.toLongArray(), uiNs.toLongArray(), rtNs.toLongArray(), missedDeadline)
            }
        totals.sort()
        uis.sort()
        rts.sort()
        val json = buildString {
            append('{').append(extra).append(',')
            append("\"frames\":").append(totals.size).append(',')
            append("\"missedDeadline\":").append(missed).append(',')
            append("\"janky16ms\":").append(totals.count { it > 16_666_667L }).append(',')
            append("\"totalP50Ms\":").append(pctMs(totals, 0.50)).append(',')
            append("\"totalP90Ms\":").append(pctMs(totals, 0.90)).append(',')
            append("\"totalP99Ms\":").append(pctMs(totals, 0.99)).append(',')
            append("\"totalMaxMs\":").append(pctMs(totals, 1.0)).append(',')
            append("\"uiP50Ms\":").append(pctMs(uis, 0.50)).append(',')
            append("\"uiP90Ms\":").append(pctMs(uis, 0.90)).append(',')
            append("\"uiP99Ms\":").append(pctMs(uis, 0.99)).append(',')
            append("\"rtP50Ms\":").append(pctMs(rts, 0.50)).append(',')
            append("\"rtP90Ms\":").append(pctMs(rts, 0.90))
            append('}')
        }
        Log.i(TAG, json)
    }

    private data class Quad(val a: LongArray, val b: LongArray, val c: LongArray, val d: Int)

    private fun pctMs(sortedNs: LongArray, p: Double): String {
        if (sortedNs.isEmpty()) return "0.00"
        val idx = ((sortedNs.size - 1) * p).toInt().coerceIn(0, sortedNs.lastIndex)
        return String.format(java.util.Locale.US, "%.2f", sortedNs[idx] / 1_000_000.0)
    }

    companion object {
        const val TAG = "StreamMdMetrics"
    }
}
