@file:OptIn(crow.signals.SignalInspection::class)

package crow.lens

import android.os.SystemClock
import android.view.MotionEvent
import crow.signals.derived
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.symbols.Symbols
import crow.symbols.rounded.Home
import crow.symbols.rounded.Search
import crow.symbols.rounded.Settings
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.SwipeToDismissState
import crow.ui.Text
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.test.headless
import java.lang.management.ManagementFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Allocation and leak guards for Lens components on the headless harness, modeled on
 * `MaterialPerfGuardTest` using HotSpot's per-thread allocation counter and min-of-3 sample windows
 * to filter one-off JVM/Robolectric spikes.
 */
@RunWith(RobolectricTestRunner::class)
class LensPerfGuardTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Suppress("DEPRECATION")
    private fun allocatedBytes(): Long = threads.getThreadAllocatedBytes(Thread.currentThread().id)

    /** Bytes per [frame] over [samples] frames, the smallest of [windows] consecutive windows. */
    private fun steadyBytesPerFrame(windows: Int = 3, samples: Int = 40, frame: () -> Unit): Long =
        (1..windows).minOf {
            val before = allocatedBytes()
            repeat(samples) { frame() }
            (allocatedBytes() - before) / samples
        }

    private fun measureBaselineRedrawFrameBytes(
        widthDp: Int = 360,
        heightDp: Int = 160,
        density: Float = 2f,
        warmup: Int = 40,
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
                return steadyBytesPerFrame {
                    app.host.invalidate()
                    app.frame()
                }
            }
    }

    /** Baseline for frames that dispatch a Robolectric [MotionEvent.ACTION_MOVE] + redraw. */
    private fun measureBaselineTouchMoveFrameBytes(
        widthDp: Int = 360,
        heightDp: Int = 160,
        density: Float = 2f,
        warmup: Int = 30,
    ): Long {
        headless(widthDp = widthDp, heightDp = heightDp, density = density) {
                Box(Modifier.fillMaxSize())
            }
            .use { app ->
                app.settle()
                val downTime = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 40f, 40f, 0)
                app.host.dispatchTouchEvent(down)
                down.recycle()
                var step = 0
                repeat(warmup) {
                    val ev =
                        MotionEvent.obtain(
                            downTime,
                            SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_MOVE,
                            40f + (step++ % 20) * 4f,
                            40f,
                            0,
                        )
                    app.host.dispatchTouchEvent(ev)
                    ev.recycle()
                    app.host.invalidate()
                    app.frame()
                }
                val perFrame =
                    steadyBytesPerFrame(windows = 3, samples = 30) {
                        val ev =
                            MotionEvent.obtain(
                                downTime,
                                SystemClock.uptimeMillis(),
                                MotionEvent.ACTION_MOVE,
                                40f + (step++ % 20) * 4f,
                                40f,
                                0,
                            )
                        app.host.dispatchTouchEvent(ev)
                        ev.recycle()
                        app.host.invalidate()
                        app.frame()
                    }
                val up =
                    MotionEvent.obtain(
                        downTime,
                        SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_UP,
                        80f,
                        40f,
                        0,
                    )
                app.host.dispatchTouchEvent(up)
                up.recycle()
                return perFrame
            }
    }

    private fun countNodes(node: LNode): Int {
        var total = 1
        for (i in 0 until node.childCount) total += countNodes(node.child(i))
        return total
    }

    @Test
    fun switchAnimationAllocationsStayWithinBudget() {
        val baseline = measureBaselineRedrawFrameBytes(widthDp = 160, heightDp = 100, density = 2f)
        var checked by signal(false)
        var totalPerFrame = 0L

        headless(widthDp = 160, heightDp = 100, density = 2f) {
                LensTheme {
                    Box(Modifier.padding(16.dp)) {
                        Switch(checked = checked, onCheckedChange = { checked = it })
                    }
                }
            }
            .use { app ->
                app.settle()
                // Warm up toggle animation.
                repeat(3) {
                    checked = !checked
                    repeat(15) { app.frame() }
                }
                var step = 0
                totalPerFrame =
                    steadyBytesPerFrame(windows = 3, samples = 30) {
                        if (step++ % 15 == 0) checked = !checked
                        app.frame()
                    }
            }

        val net = totalPerFrame - baseline
        println(
            "LENS_PERF_GUARD switchAnim: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        assertTrue(
            net <= LIQUID_BUDGET,
            "Switch animating allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=$LIQUID_BUDGET)",
        )
    }

    @Test
    fun sliderAnimationAllocationsStayWithinBudget() {
        val baseline = measureBaselineRedrawFrameBytes(widthDp = 320, heightDp = 100, density = 2f)
        var value by signal(0.2f)
        var totalPerFrame = 0L

        headless(widthDp = 320, heightDp = 100, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxWidth().padding(16.dp)) {
                        Slider(
                            value = value,
                            onValueChange = { value = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                repeat(30) { i ->
                    value = 0.1f + (i % 20) * 0.04f
                    app.frame()
                }
                var step = 0
                totalPerFrame =
                    steadyBytesPerFrame(windows = 3, samples = 40) {
                        value = 0.1f + (step++ % 20) * 0.04f
                        app.frame()
                    }
            }

        val net = totalPerFrame - baseline
        println(
            "LENS_PERF_GUARD sliderAnim: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        assertTrue(
            net <= LIQUID_BUDGET,
            "Slider animating allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=$LIQUID_BUDGET)",
        )
    }

    @Test
    fun segmentedControlAnimationAllocationsStayWithinBudget() {
        val baseline = measureBaselineRedrawFrameBytes(widthDp = 320, heightDp = 100, density = 2f)
        var selected by signal(0)
        var totalPerFrame = 0L

        headless(widthDp = 320, heightDp = 100, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxWidth().padding(16.dp)) {
                        SegmentedControl(
                            items = listOf("Day", "Week", "Month"),
                            selected = selected,
                            onSelect = { selected = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                repeat(3) {
                    selected = (selected + 1) % 3
                    repeat(15) { app.frame() }
                }
                var step = 0
                totalPerFrame =
                    steadyBytesPerFrame(windows = 3, samples = 30) {
                        if (step++ % 15 == 0) selected = (selected + 1) % 3
                        app.frame()
                    }
            }

        val net = totalPerFrame - baseline
        println(
            "LENS_PERF_GUARD segmentedAnim: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        assertTrue(
            net <= LIQUID_BUDGET,
            "SegmentedControl animating allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=$LIQUID_BUDGET)",
        )
    }

    @Test
    fun tabBarDragAllocationsStayWithinBudget() {
        val baseline =
            measureBaselineTouchMoveFrameBytes(widthDp = 360, heightDp = 120, density = 2f)
        var selected by signal(0)
        var totalPerFrame = 0L

        headless(widthDp = 360, heightDp = 120, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxWidth().padding(16.dp)) {
                        TabBar(
                            items =
                                listOf(
                                    TabItem("Home", Symbols.Rounded.Home),
                                    TabItem("Search", Symbols.Rounded.Search),
                                    TabItem("Settings", Symbols.Rounded.Settings),
                                ),
                            selected = selected,
                            onSelect = { selected = it },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val home = app.find("Home")
                val yPx = home.centerY * app.density
                val xStartPx = home.centerX * app.density
                val downTime = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(
                        downTime,
                        downTime,
                        MotionEvent.ACTION_DOWN,
                        xStartPx,
                        yPx,
                        0,
                    )
                app.host.dispatchTouchEvent(down)
                down.recycle()
                // Move past touch slop to engage drag lens.
                val startMove =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 16L,
                        MotionEvent.ACTION_MOVE,
                        xStartPx + 40f,
                        yPx,
                        0,
                    )
                app.host.dispatchTouchEvent(startMove)
                startMove.recycle()
                app.frame()

                var step = 0
                repeat(30) {
                    val p = step++ % 20
                    val tri = if (p < 10) p else 20 - p
                    val x = xStartPx + 40f + tri * 4f
                    val ev =
                        MotionEvent.obtain(
                            downTime,
                            SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_MOVE,
                            x,
                            yPx,
                            0,
                        )
                    app.host.dispatchTouchEvent(ev)
                    ev.recycle()
                    app.frame()
                }

                totalPerFrame =
                    steadyBytesPerFrame(windows = 3, samples = 30) {
                        val p = step++ % 20
                        val tri = if (p < 10) p else 20 - p
                        val x = xStartPx + 40f + tri * 4f
                        val ev =
                            MotionEvent.obtain(
                                downTime,
                                SystemClock.uptimeMillis(),
                                MotionEvent.ACTION_MOVE,
                                x,
                                yPx,
                                0,
                            )
                        app.host.dispatchTouchEvent(ev)
                        ev.recycle()
                        app.frame()
                    }

                val up =
                    MotionEvent.obtain(
                        downTime,
                        SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_UP,
                        xStartPx + 60f,
                        yPx,
                        0,
                    )
                app.host.dispatchTouchEvent(up)
                up.recycle()
                app.settle()
            }

        val net = totalPerFrame - baseline
        println(
            "LENS_PERF_GUARD tabBarDrag: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        // TabBar drag drives a GlassGroup + floating refractive Glass lens + Draggable
        // VelocityTracker
        // in Robolectric's software renderer. Budget gives ~1.8x headroom over the measured
        // baseline
        // so real per-frame allocation regressions fail immediately.
        assertTrue(
            net <= 8192L,
            "TabBar drag allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=8192)",
        )
    }

    @Test
    fun indeterminateProgressBarAndSkeletonLoopsStayWithinBudget() {
        val baseline = measureBaselineRedrawFrameBytes(widthDp = 360, heightDp = 120, density = 2f)
        var totalPerFrame = 0L
        var active = false

        headless(widthDp = 360, heightDp = 120, density = 2f) {
                LensTheme {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        ProgressBar(Modifier.fillMaxWidth())
                        Skeleton(Modifier.fillMaxWidth().height(16.dp))
                    }
                }
            }
            .use { app ->
                repeat(60) { app.frame() }
                totalPerFrame = steadyBytesPerFrame(windows = 3, samples = 60) { app.frame() }
                active = app.hasPendingWork()
            }

        val net = totalPerFrame - baseline
        println(
            "LENS_PERF_GUARD progressAndSkeletonLoop: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        assertTrue(active, "ProgressBar and Skeleton must keep looping")
        assertTrue(
            net <= 768L,
            "ProgressBar+Skeleton loops allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=768)",
        )
    }

    @Test
    fun toastHostAndSwipeToDismissRowStayWithinBudget() {
        val baseline =
            measureBaselineTouchMoveFrameBytes(widthDp = 360, heightDp = 240, density = 2f)
        val toasterState = ToasterState()
        val swipeState = SwipeToDismissState()
        var totalPerFrame = 0L

        headless(widthDp = 360, heightDp = 240, density = 2f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        SwipeToDismissRow(state = swipeState) {
                            Box(Modifier.fillMaxWidth().height(56.dp).padding(16.dp)) {
                                Text("Swipe Row")
                            }
                        }
                        Toaster(toasterState)
                    }
                }
            }
            .use { app ->
                app.settle()
                toasterState.toast("Saved", duration = Duration.INFINITE)
                app.frames(20)
                // Keep SwipeToDismissRow & Toaster warm with periodic small drags/redraws.
                val row = app.find("Swipe Row")
                val yPx = row.centerY * app.density
                val xStartPx = row.centerX * app.density
                val downTime = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(
                        downTime,
                        downTime,
                        MotionEvent.ACTION_DOWN,
                        xStartPx,
                        yPx,
                        0,
                    )
                app.host.dispatchTouchEvent(down)
                down.recycle()
                val startMove =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 16L,
                        MotionEvent.ACTION_MOVE,
                        xStartPx + 30f,
                        yPx,
                        0,
                    )
                app.host.dispatchTouchEvent(startMove)
                startMove.recycle()
                app.frame()

                var step = 0
                repeat(20) {
                    val x = xStartPx + 30f + ((step++ % 15) * 4f)
                    val ev =
                        MotionEvent.obtain(
                            downTime,
                            SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_MOVE,
                            x,
                            yPx,
                            0,
                        )
                    app.host.dispatchTouchEvent(ev)
                    ev.recycle()
                    app.frame()
                }

                totalPerFrame =
                    steadyBytesPerFrame(windows = 3, samples = 30) {
                        val x = xStartPx + 30f + ((step++ % 15) * 4f)
                        val ev =
                            MotionEvent.obtain(
                                downTime,
                                SystemClock.uptimeMillis(),
                                MotionEvent.ACTION_MOVE,
                                x,
                                yPx,
                                0,
                            )
                        app.host.dispatchTouchEvent(ev)
                        ev.recycle()
                        app.frame()
                    }

                val up =
                    MotionEvent.obtain(
                        downTime,
                        SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_UP,
                        xStartPx + 40f,
                        yPx,
                        0,
                    )
                app.host.dispatchTouchEvent(up)
                up.recycle()
                app.settle()
            }
        toasterState.close()

        val net = totalPerFrame - baseline
        println(
            "LENS_PERF_GUARD toastAndSwipe: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        // Measured ~1944 B/frame net (ToastCard Glass software redraw + AnchoredDraggable
        // VelocityTracker + SwipeTrayIcon layer updates). Budget gives ~1.8x headroom.
        assertTrue(
            net <= 3584L,
            "ToastHost+SwipeToDismissRow allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=3584)",
        )
    }

    @Test
    fun lensGallerySectionsMountDispose500TimesDoesNotLeakNodesOrSubscriptions() {
        val show = signal(false)
        val backing = signal(0)
        var recomputes = 0
        val trackedLabel =
            derived(lazy = true) {
                recomputes++
                "Item ${backing.value}"
            }
        val checked = signal(true)
        val selected = signal(0)
        val textVal = signal("Hello")

        headless(widthDp = 360, heightDp = 800, density = 2f) {
                LensTheme {
                    Column(Modifier.fillMaxSize()) {
                        if (show.value) {
                            Card {
                                CardTitle(trackedLabel.value)
                                CardDescription("Desc")
                                Badge("1")
                            }
                            Button(onClick = {}) { Text("Primary") }
                            Switch(
                                checked = checked.value,
                                onCheckedChange = { checked.value = it },
                            )
                            Checkbox(
                                checked = checked.value,
                                onCheckedChange = { checked.value = it },
                                label = "Check",
                            )
                            RadioItem(selected = checked.value, onClick = {}, label = "Radio")
                            SegmentedControl(
                                items = listOf("A", "B"),
                                selected = selected.value,
                                onSelect = { selected.value = it },
                            )
                            ProgressBar(Modifier.fillMaxWidth())
                            Skeleton(Modifier.fillMaxWidth().height(16.dp))
                            Input(value = textVal)
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val baselineNodes = countNodes(app.root)
                for (i in 1..500) {
                    show.value = true
                    app.frame(dtMillis = 0L)
                    show.value = false
                    app.frame(dtMillis = 0L)
                }
                app.settle()
                assertEquals(
                    baselineNodes,
                    countNodes(app.root),
                    "Node count grew after 500 Lens mount/dispose cycles",
                )
                for ((name, sig) in
                    listOf(
                        "trackedLabel" to trackedLabel,
                        "backing" to backing,
                        "checked" to checked,
                        "selected" to selected,
                        "textVal" to textVal,
                    )) {
                    assertEquals(
                        0,
                        subscriberCount(sig),
                        "$name leaked a subscriber after 500 mount/dispose cycles",
                    )
                }
                val before = recomputes
                backing.value += 1
                app.frame(dtMillis = 0L)
                assertEquals(before, recomputes, "Lazy derived stayed subscribed after unmount")
            }
    }
}

/**
 * Bytes per frame a control with a liquid lens may allocate while it moves: it runs four or five
 * springs at once (where it is, its lift, its stretch, its speed, the track's fill).
 */
private const val LIQUID_BUDGET = 2048L
