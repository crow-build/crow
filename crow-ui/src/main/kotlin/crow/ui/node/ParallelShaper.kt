package crow.ui.node

import android.annotation.TargetApi
import android.graphics.Paint
import android.os.Build
import android.os.Process
import android.text.TextPaint
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.getOrSet

/**
 * Adaptive multi-threaded text shaper for batches of dirty [TextNode]s on API 29+ (RFC §5.11,
 * §8.7).
 *
 * Shaping (HarfBuzz + Minikin) dominates frames that update many distinct strings. Because each
 * node's shaping touches only its own `MeasuredText`, large expensive batches are split across a
 * small daemon worker pool plus the main thread, with the main thread awaiting completion so layout
 * still measures complete, consistent text. Worker threads maintain thread-local copies of each
 * [TextNodeStyle]'s paint; the style's own paint remains main-thread only.
 *
 * Parallelism only pays off when individual texts miss Minikin's word cache without lock
 * contention. On heterogeneous big.LITTLE Android SoCs, Minikin's global `LayoutCache` lock and
 * slow efficiency cores make parallel shaping slower than inline main-thread shaping, so [workers]
 * defaults to `0`. When [workers] is set above `0` for batches of at least 12 nodes on API 29+,
 * the main thread first times a 4-node probe inline and fans the remainder out to workers only if
 * the probe averaged more than 200 µs per text. Below API 29, shaping falls back to inline
 * `StaticLayout`.
 */
public object ParallelShaper {
    /** Below this many texts, shaping inline is cheaper than handing work to other threads. */
    private const val MIN_BATCH = 8

    /** Texts shaped (and timed) on the main thread before deciding to fan out. */
    private const val PROBE = 4

    /** Average shaping time per probed text above which the rest of the batch goes parallel. */
    private const val PARALLEL_ABOVE_NANOS = 200_000L

    private val maxWorkers: Int = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(0, 4)

    /**
     * Maximum number of background shaping worker threads to use (`0` forces all shaping onto the
     * main thread, which is the default: on heterogeneous big.LITTLE SoCs, Minikin's global
     * `LayoutCache` lock and slow efficiency cores make parallel shaping slower than inline
     * main-thread shaping across both warm and cold batches).
     *
     * Assigned values are clamped to `0..(availableProcessors - 1).coerceIn(0, 4)`. Intended for
     * profiling, experiments, and benchmarks; read and configure on the main thread.
     */
    public var workers: Int = 0
        set(value) {
            field = value.coerceIn(0, maxWorkers)
        }

    private val pool by lazy {
        Executors.newFixedThreadPool(maxOf(1, maxWorkers)) { r ->
            Thread(
                    {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
                        r.run()
                    },
                    "crow-shaper",
                )
                .apply { isDaemon = true }
        }
    }

    /**
     * Per worker thread: its copy of each style's paint (weak keys so old styles don't pin memory
     * on daemon threads).
     */
    private val paints = ThreadLocal<WeakHashMap<TextNodeStyle, Paint>>()

    internal fun shape(nodes: List<TextNode>) {
        if (nodes.isEmpty() || Build.VERSION.SDK_INT < 29) return
        if (workers == 0 || nodes.size < PROBE + MIN_BATCH) {
            for (node in nodes) node.shapeWith(node.style.paint, node.pendingShapeRtl)
            return
        }
        shapeInParallel(nodes)
    }

    /**
     * Shapes a batch: a short timed probe on the main thread alone, then workers if it was
     * expensive.
     */
    @TargetApi(29)
    private fun shapeInParallel(nodes: List<TextNode>) {
        // The probe runs before any worker starts: with workers running, their contention would
        // slow the probe and make cheap text look expensive.
        val start = System.nanoTime()
        for (i in 0 until PROBE) {
            val node = nodes[i]
            node.shapeWith(node.style.paint, node.pendingShapeRtl)
        }
        val probe = (System.nanoTime() - start) / PROBE
        if (probe <= PARALLEL_ABOVE_NANOS) {
            for (i in PROBE until nodes.size) {
                val node = nodes[i]
                node.shapeWith(node.style.paint, node.pendingShapeRtl)
            }
            return
        }
        val next = AtomicInteger(PROBE)
        val helpers = minOf(workers, (nodes.size - PROBE) / MIN_BATCH)
        val done = CountDownLatch(helpers)
        val failure = AtomicReference<Throwable?>()
        repeat(helpers) {
            pool.execute {
                try {
                    val own = paints.getOrSet { WeakHashMap() }
                    while (true) {
                        val i = next.getAndIncrement()
                        if (i >= nodes.size) break
                        val node = nodes[i]
                        node.shapeWith(
                            own.getOrPut(node.style) { TextPaint(node.style.paint) },
                            node.pendingShapeRtl,
                        )
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
        }
        // The main thread works too, with the styles' own paints.
        while (true) {
            val i = next.getAndIncrement()
            if (i >= nodes.size) break
            val node = nodes[i]
            node.shapeWith(node.style.paint, node.pendingShapeRtl)
        }
        done.await() // happens-before: the workers' results are visible from here on
        failure.get()?.let { throw it }
    }
}
