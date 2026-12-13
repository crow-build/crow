package crow.bench.e1

import android.graphics.RenderNode
import android.os.Bundle
import android.os.Debug
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.ComposeRuntimeFlags
import androidx.compose.runtime.ExperimentalComposeApi
import androidx.compose.ui.platform.ComposeView
import crow.signals.Owner
import crow.signals.currentOwner
import crow.signals.detachedRoot
import crow.ui.enableEdgeToEdge
import crow.ui.node.AndroidScheduler
import crow.ui.node.CrowView
import crow.ui.node.LNode
import crow.ui.setContent

/**
 * E1 harness (RFC §23.1): creation cost and heap, Crow vs Compose, same screen.
 *
 * Driven over adb, one framework per process: am start -W -n crow.bench.e1/.E1Activity --es
 * framework crow|compose --ei rows 1000
 *
 * Each measured iteration, synchronously on the main thread with the content attached: GC → build
 * (compose / build tree) → measure + layout → draw into a RenderNode → teardown. Strings include
 * the iteration number so text-shaping caches never hit across iterations. Results are logged as
 * one JSON line tagged "CrowE1".
 */
class E1Activity : ComponentActivity() {
    private lateinit var container: FrameLayout
    private var framework = "crow"
    private var rows = 1000
    private var warmup = 5
    private var iterations = 25
    private var heapSamples = 5

    private var demoHost: CrowView? = null

    @Deprecated("Forwarding back to Crow on APIs without OnBackInvokedCallback")
    override fun onBackPressed() {
        if (demoHost?.handleBack() != true) @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Benchmarks run for minutes on real phones: don't let the screen time out mid-run.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (intent.hasExtra("shapers"))
            crow.ui.node.ParallelShaper.workers = intent.getIntExtra("shapers", 0)
        AndroidScheduler.install()
        framework = intent.getStringExtra("framework") ?: framework
        rows = intent.getIntExtra("rows", rows)
        warmup = intent.getIntExtra("warmup", warmup)
        iterations = intent.getIntExtra("iterations", iterations)
        heapSamples = intent.getIntExtra("heapSamples", heapSamples)
        container = FrameLayout(this)
        setContentView(container)
        if (framework == "demo") {
            // Behind the bars, as on Android 15 (sheets' scrims and glass bars reach the edges).
            enableEdgeToEdge()
            val host = CrowView(this)
            setContentView(host)
            val instant = intent.getBooleanExtra("instantTransitions", false)
            val quietHome = intent.getBooleanExtra("quietHome", false)
            host.setContent { DemoScreen(instant, quietHome) }
            demoHost = host
            return
        }
        if (intent.getBooleanExtra("show", false)) {
            // Visual check: build the screen once and leave it on display for a screenshot.
            container.post {
                create(0)
                // Heap analysis: dump the heap after the screen is built (release builds are not
                // debuggable, so `am dumpheap` can't). Pull it from the app's external files dir.
                intent.getStringExtra("dumpHeap")?.let { name ->
                    // keepGarbage: dump without collecting, to see what mounting allocated and
                    // dropped.
                    val keepGarbage = intent.getBooleanExtra("keepGarbage", false)
                    container.postDelayed(
                        {
                            if (!keepGarbage) forceGc()
                            Debug.dumpHprofData(java.io.File(getExternalFilesDir(null), name).path)
                            android.util.Log.i("CrowE1", "HEAPDUMP done")
                        },
                        if (keepGarbage) 0L else 1500L,
                    )
                }
            }
        } else {
            container.post { run() }
        }
    }

    private class Content(
        val view: View,
        val owner: Owner?,
        val rowCount: () -> Int,
        val contentHeight: () -> Int,
    )

    private class Sample(
        val build: Long,
        val layout: Long,
        val draw: Long,
        val total: Long,
        val cpu: Long,
        val gc: Boolean,
    )

    /**
     * Runs iterations one per main-looper message, with two frames and an idle gap in between, so
     * each framework's deferred work (frame callbacks, disposal bookkeeping) runs between
     * iterations as it would in a real app.
     */
    private fun run() {
        val w = container.width
        val h = container.height
        val samples = ArrayList<Sample>()
        val heap = ArrayList<Pair<Long, Long>>()
        var iteration = 0
        var baselineJava = -1L
        var maxRetainedJava = 0L
        val total = warmup + iterations + heapSamples
        fun step() {
            when {
                iteration < warmup -> cycle(iteration, w, h)
                iteration < warmup + iterations -> samples += cycle(iteration, w, h)
                else -> heap += heapSample(iteration, w, h)
            }
            // Leak check: Java heap still retained after teardown, relative to the first
            // post-warmup value.
            forceGc()
            val used = javaUsed()
            if (iteration == warmup - 1 || (warmup == 0 && iteration == 0)) baselineJava = used
            if (baselineJava >= 0 && iteration >= warmup)
                maxRetainedJava = maxOf(maxRetainedJava, used - baselineJava)
            iteration++
            if (iteration < total) {
                afterFrames(2) { step() }
            } else {
                report(samples, heap, w, h, maxRetainedJava)
                finish()
            }
        }
        step()
    }

    private fun afterFrames(frames: Int, block: () -> Unit) {
        Choreographer.getInstance().postFrameCallback {
            if (frames <= 1) container.post(block) else afterFrames(frames - 1, block)
        }
    }

    private fun create(iteration: Int): Content {
        val metrics = resources.displayMetrics
        if (framework == "crow-compiled") {
            val host = CrowView(this)
            container.addView(
                host,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            val owner = host.setContent { CompiledFeed(iteration, rows) }
            val column = host.root!!.child(0).child(0)
            return Content(
                host,
                owner,
                rowCount = { column.childCount },
                contentHeight = { column.measuredHeight },
            )
        }
        return if (framework == "crow") {
            val host = CrowView(this)
            container.addView(
                host,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            val scope =
                FeedScope(metrics.density) { sp ->
                    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)
                }
            var tree: LNode? = null
            val owner = detachedRoot {
                tree = Feed(scope, iteration, rows)
                currentOwner()
            }
            host.root = tree
            Content(
                host,
                owner,
                rowCount = { tree!!.child(0).childCount },
                contentHeight = { tree!!.child(0).measuredHeight },
            )
        } else {
            composedRows = 0
            val view = ComposeView(this)
            container.addView(
                view,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            view.setContent { ComposeFeed(iteration, rows) }
            Content(
                view,
                null,
                rowCount = { composedRows },
                contentHeight = { composeContentHeight },
            )
        }
    }

    private fun teardown(content: Content) {
        when (val v = content.view) {
            is ComposeView -> v.disposeComposition()
            is CrowView -> v.root = null
        }
        content.owner?.dispose()
        container.removeView(content.view)
    }

    private fun measureLayout(view: View, w: Int, h: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, w, h)
    }

    private fun record(view: View, w: Int, h: Int): RenderNode {
        val node = RenderNode("e1")
        node.setPosition(0, 0, w, h)
        val canvas = node.beginRecording()
        view.draw(canvas)
        node.endRecording()
        return node
    }

    private fun cycle(iteration: Int, w: Int, h: Int): Sample {
        forceGc()
        val gcBefore = gcCount()
        val cpu0 = Debug.threadCpuTimeNanos()
        val t0 = System.nanoTime()
        val content = create(iteration)
        val t1 = System.nanoTime()
        measureLayout(content.view, w, h)
        val t2 = System.nanoTime()
        val displayList = record(content.view, w, h)
        val t3 = System.nanoTime()
        val cpu1 = Debug.threadCpuTimeNanos()
        val gcDuring = gcCount() != gcBefore
        check(content.rowCount() == rows) {
            "$framework built ${content.rowCount()} rows, expected $rows"
        }
        check(content.contentHeight() > rows) {
            "$framework content was not laid out (height ${content.contentHeight()})"
        }
        lastContentHeight = content.contentHeight()
        teardown(content)
        displayList.discardDisplayList()
        return Sample(t1 - t0, t2 - t1, t3 - t2, t3 - t0, cpu1 - cpu0, gcDuring)
    }

    private var lastContentHeight = 0

    private fun heapSample(iteration: Int, w: Int, h: Int): Pair<Long, Long> {
        forceGc()
        val java0 = javaUsed()
        val native0 = Debug.getNativeHeapAllocatedSize()
        val content = create(iteration)
        measureLayout(content.view, w, h)
        val displayList = record(content.view, w, h)
        forceGc()
        val java1 = javaUsed()
        val native1 = Debug.getNativeHeapAllocatedSize()
        teardown(content)
        displayList.discardDisplayList()
        return (java1 - java0) to (native1 - native0)
    }

    private fun forceGc() {
        repeat(3) {
            Runtime.getRuntime().gc()
            System.runFinalization()
        }
    }

    private fun gcCount(): Long = Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull() ?: -1

    private fun javaUsed(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    private fun report(
        samples: List<Sample>,
        heap: List<Pair<Long, Long>>,
        w: Int,
        h: Int,
        retainedJava: Long,
    ) {
        val clean = samples.filter { !it.gc }
        val used = clean.ifEmpty { samples }
        fun stats(name: String, pick: (Sample) -> Long): String {
            val sorted = used.map(pick).sorted()
            val median = sorted[sorted.size / 2] / 1000
            val p90 = sorted[((sorted.size - 1) * 9) / 10] / 1000
            return "\"$name\":{\"medianUs\":$median,\"p90Us\":$p90}"
        }
        val javaKb = heap.map { it.first }.sorted()[heap.size / 2] / 1024
        val nativeKb = heap.map { it.second }.sorted()[heap.size / 2] / 1024
        val json = buildString {
            @OptIn(ExperimentalComposeApi::class)
            val linkTable = ComposeRuntimeFlags.isLinkBufferComposerEnabled
            append(
                "{\"framework\":\"$framework\",\"package\":\"$packageName\",\"composeLinkTable\":$linkTable,\"rows\":$rows,"
            )
            append(
                "\"iterations\":${samples.size},\"gcContaminated\":${samples.size - clean.size},"
            )
            append("\"viewport\":\"${w}x$h\",\"contentHeightPx\":$lastContentHeight,")
            append(stats("build") { it.build }).append(',')
            append(stats("measureLayout") { it.layout }).append(',')
            append(stats("draw") { it.draw }).append(',')
            append(stats("total") { it.total }).append(',')
            append(stats("threadCpu") { it.cpu }).append(',')
            append(
                "\"heap\":{\"javaKbMedian\":$javaKb,\"nativeKbMedian\":$nativeKb,\"retainedAfterTeardownKbMax\":${retainedJava / 1024}}}"
            )
        }
        Log.i("CrowE1", "RESULT $json")
    }
}
