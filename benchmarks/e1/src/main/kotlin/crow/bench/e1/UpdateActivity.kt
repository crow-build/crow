package crow.bench.e1

import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.FrameMetrics
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.ComposeRuntimeFlags
import androidx.compose.runtime.ExperimentalComposeApi
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.platform.ComposeView
import crow.signals.Signal
import crow.signals.detachedRoot
import crow.signals.signal
import crow.ui.node.CrowView
import crow.ui.node.FrameAlignedScheduler
import crow.ui.setContent

/**
 * Update benchmark (RFC §20.2 "update 1 of 1,000 rows" and "update every 10th row").
 *
 * am start -n crow.bench.e1/.UpdateActivity --es framework crow|crow-compiled|compose --ei rows 1000
 *
 * `--ez lazy true` shows the same rows in each framework's lazy column (crow-compiled and compose
 * only) and updates rows that are on screen: one of them, then ten. This is the shape most apps
 * have; the eager column measures how an update scales with the rows around it.
 *
 * The screen is shown normally. Each round writes external row state between frames, then measures
 * the UI-thread work of the frame that applies it with FrameMetrics (input + animation +
 * layout/measure + draw). Both frameworks do all of their update work inside that frame: Compose
 * recomposes in the frame's animation phase, and Crow flushes at frame start
 * (FrameAlignedScheduler). Results are logged as one JSON line tagged "CrowE1U".
 */
class UpdateActivity : ComponentActivity() {
    private lateinit var container: FrameLayout
    private var framework = "crow"
    private var rows = 1000
    private var lazy = false
    private var warmup = 10
    private var rounds = 40

    private var crowCounts: List<Signal<Int>> = emptyList()
    private var composeCounts: List<MutableIntState> = emptyList()

    private val metricsThread = HandlerThread("frame-metrics").apply { start() }

    /** Vsync of the last frame reported; a round waits for the first frame after it. */
    @Volatile private var lastReportedVsync = 0L
    @Volatile private var waitingAfter = Long.MAX_VALUE
    @Volatile private var onFrame: ((Long, Long) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Benchmarks run for minutes on real phones: don't let the screen time out mid-run.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (intent.hasExtra("shapers"))
            crow.ui.node.ParallelShaper.workers = intent.getIntExtra("shapers", 0)
        FrameAlignedScheduler.install()
        framework = intent.getStringExtra("framework") ?: framework
        rows = intent.getIntExtra("rows", rows)
        lazy = intent.getBooleanExtra("lazy", false)
        require(!lazy || framework != "crow") { "The hand-written feed has no lazy version" }
        warmup = intent.getIntExtra("warmup", warmup)
        rounds = intent.getIntExtra("rounds", rounds)
        container = FrameLayout(this)
        setContentView(container)
        buildScreen()
        window.addOnFrameMetricsAvailableListener(metricsListener, Handler(metricsThread.looper))
        afterFrames(10) { runRounds() }
    }

    private val metricsListener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
        val vsync = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
        lastReportedVsync = maxOf(lastReportedVsync, vsync)
        // Idle frames don't draw and report nothing, so the first frame after the write is ours.
        // (Comparing against wall-clock time races: the frame applying a write can carry the vsync
        // of a frame that was already scheduled before the write.)
        if (vsync <= waitingAfter) return@OnFrameMetricsAvailableListener
        waitingAfter = Long.MAX_VALUE
        val ui =
            metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION) +
                metrics.getMetric(FrameMetrics.ANIMATION_DURATION) +
                metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION) +
                metrics.getMetric(FrameMetrics.DRAW_DURATION)
        val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
        val callback = onFrame
        container.post { callback?.invoke(ui, total) }
    }

    private fun buildScreen() {
        val match =
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        if (framework == "crow-compiled") {
            crowCounts = List(rows) { signal(it) }
            val host = CrowView(this)
            if (lazy) host.setContent { CompiledLazyUpdateFeed(crowCounts) }
            else host.setContent { CompiledUpdateFeed(crowCounts) }
            container.addView(host, match)
            return
        }
        if (framework == "crow") {
            val metrics = resources.displayMetrics
            val scope =
                FeedScope(metrics.density) { sp ->
                    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)
                }
            crowCounts = List(rows) { signal(it) }
            val host = CrowView(this)
            host.root = detachedRoot { CrowUpdateFeed(scope, crowCounts) }
            container.addView(host, match)
        } else {
            composeCounts = List(rows) { mutableIntStateOf(it) }
            val view = ComposeView(this)
            if (lazy) view.setContent { ComposeLazyUpdateFeed(composeCounts) }
            else view.setContent { ComposeUpdateFeed(composeCounts) }
            container.addView(view, match)
        }
    }

    private fun write(kind: String, round: Int) {
        val targets =
            when (kind) {
                "one" -> listOf(if (lazy) 5 else rows / 2)
                "ten" -> (0 until 10).toList() // 640 dp: on screen on every phone in portrait.
                else -> (0 until rows step 10).toList()
            }
        for (i in targets) {
            if (framework.startsWith("crow")) crowCounts[i].value = 1_000_000 + round * rows + i
            else composeCounts[i].intValue = 1_000_000 + round * rows + i
        }
    }

    private fun runRounds() {
        val kinds =
            (intent.getStringExtra("kinds") ?: if (lazy) "one,ten" else "one,tenth").split(
                ","
            ) // "tenth" alone for profiling
        val results = LinkedHashMap<String, MutableList<Pair<Long, Long>>>()
        var kindIndex = 0
        var round = 0
        fun next() {
            if (kindIndex == kinds.size) {
                report(results)
                finish()
                return
            }
            val kind = kinds[kindIndex]
            val r = round
            waitingAfter = lastReportedVsync
            onFrame = { ui, total ->
                if (r >= warmup) results.getOrPut(kind) { ArrayList() } += ui to total
                round++
                if (round == warmup + rounds) {
                    round = 0
                    kindIndex++
                }
                afterFrames(3) { next() }
            }
            write(kind, kindIndex * 1000 + r)
        }
        next()
    }

    private fun afterFrames(frames: Int, block: () -> Unit) {
        Choreographer.getInstance().postFrameCallback {
            if (frames <= 1) container.post(block) else afterFrames(frames - 1, block)
        }
    }

    private fun report(results: Map<String, List<Pair<Long, Long>>>) {
        @OptIn(ExperimentalComposeApi::class)
        val linkTable = ComposeRuntimeFlags.isLinkBufferComposerEnabled
        val json = buildString {
            append(
                "{\"framework\":\"$framework\",\"package\":\"$packageName\",\"composeLinkTable\":$linkTable,\"rows\":$rows,\"lazy\":$lazy"
            )
            for ((kind, samples) in results) {
                val ui = samples.map { it.first }.sorted()
                val total = samples.map { it.second }.sorted()
                append(
                    ",\"$kind\":{\"n\":${samples.size},\"uiMedianUs\":${ui[ui.size / 2] / 1000},\"uiP90Us\":${ui[(ui.size - 1) * 9 / 10] / 1000},"
                )
                append("\"frameTotalMedianUs\":${total[total.size / 2] / 1000}}")
            }
            append("}")
        }
        Log.i("CrowE1U", "RESULT $json")
    }

    override fun onDestroy() {
        window.removeOnFrameMetricsAvailableListener(metricsListener)
        metricsThread.quitSafely()
        super.onDestroy()
    }
}
