package crow.ui.node

import crow.ui.Box
import crow.ui.Modifier
import crow.ui.fillMaxSize
import crow.ui.test.headless
import java.lang.management.ManagementFactory

/**
 * Small test-only helpers for HotSpot per-thread allocation guards and tree node counting on the
 * headless harness.
 */
internal object PerfGuardHelpers {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Suppress("DEPRECATION")
    fun allocatedBytes(): Long = threads.getThreadAllocatedBytes(Thread.currentThread().id)

    /**
     * Measures average bytes allocated per frame on an empty host that invalidates and redraws
     * every frame. Subtracting this baseline isolates Crow's per-frame work from Robolectric's
     * `ShadowLooper`, `Bitmap.eraseColor`, and software `Canvas` plumbing.
     */
    fun measureBaselineRedrawFrameBytes(
        widthDp: Int = 360,
        heightDp: Int = 640,
        density: Float = 2f,
        warmup: Int = 60,
        samples: Int = 60,
    ): Long {
        headless(widthDp = widthDp, heightDp = heightDp, density = density) {
                Box(Modifier.fillMaxSize())
            }
            .use { app ->
                app.settle()
                repeat(warmup) {
                    app.host.invalidate()
                    app.frame()
                }
                val before = allocatedBytes()
                repeat(samples) {
                    app.host.invalidate()
                    app.frame()
                }
                return (allocatedBytes() - before) / samples
            }
    }

    /** Counts every [LNode] reachable from [node] (inclusive), including region anchors. */
    fun countNodes(node: LNode): Int {
        var total = 1
        for (i in 0 until node.childCount) {
            total += countNodes(node.child(i))
        }
        return total
    }
}
