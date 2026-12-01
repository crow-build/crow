@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui.node

import android.os.SystemClock
import android.view.MotionEvent
import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.BackStack
import crow.runtime.For
import crow.runtime.NavHost
import crow.signals.derived
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.style.Interaction
import crow.style.style
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.Layout
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.node.PerfGuardHelpers.allocatedBytes
import crow.ui.node.PerfGuardHelpers.countNodes
import crow.ui.node.PerfGuardHelpers.measureBaselineRedrawFrameBytes
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Allocation and leak guards for Crow UI's hot paths, measured with HotSpot's per-thread allocation
 * counter ([com.sun.management.ThreadMXBean.getThreadAllocatedBytes]) on the headless harness.
 *
 * Each allocation guard warms up first, measures steady-state frames, subtracts a baseline
 * Robolectric redraw frame, and enforces a documented per-frame byte budget.
 *
 * Leak guards mount and dispose screens/items 1,000 times and assert zero node-count growth and
 * zero lingering subscriptions on lazy derived inputs. (Direct `subscriberCount(signal) == 0`
 * assertions on arbitrary `Signal` instances require a `crow-signals` public/test API.)
 */
@RunWith(RobolectricTestRunner::class)
class PerfGuardTest {
    private val BodyStyle = TextStyle(fontSizeSp = 15f, color = 0xFF1B1B1F.toInt())

    // --- Allocation guards ------------------------------------------------------------------

    @Test
    fun lazyColumnScrollAllocationsStayWithinBudget() {
        val baseline = measureBaselineRedrawFrameBytes(widthDp = 360, heightDp = 640, density = 2f)
        val rows = List(1_000) { "Row #$it" }
        var totalPerFrame = 0L
        var moved = false

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                LazyColumn(items = rows, modifier = Modifier.fillMaxSize()) { item ->
                    Box(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp)) {
                        Text(item, style = BodyStyle)
                    }
                }
            }
            .use { app ->
                app.settle()
                // Warm up fling, layout, row mounting/unmounting, and text shaping caches.
                app.fling(180f, 560f, 180f, 80f, steps = 5, durationMs = 40L)
                repeat(20) { app.frame() }

                // Measure steady-state fling frames scrolling across the 1,000-row list.
                app.fling(180f, 560f, 180f, 40f, steps = 5, durationMs = 30L)
                val beforeDump = app.dump()
                val samples = 20
                val before = allocatedBytes()
                repeat(samples) { app.frame() }
                totalPerFrame = (allocatedBytes() - before) / samples
                moved = app.dump() != beforeDump
            }

        val net = totalPerFrame - baseline
        println(
            "PERF_GUARD lazyColumnScroll: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        assertTrue(moved, "LazyColumn must scroll during the measured frames")
        // Measured ~9.6-12.6 KB/frame net on HotSpot while flinging across newly mounted 48 dp
        // rows per frame (new LNode/TextNode, MeasuredText shaping, Owner/Binding setup, and
        // old row disposal). Budget gives ~1.5-1.9x headroom for JVM/Robolectric variance.
        assertTrue(
            net <= 18_000L,
            "LazyColumn scroll allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=18000)",
        )
    }

    @Test
    fun drawBehindAnimationAllocationsStayWithinBudget() {
        val baseline = measureBaselineRedrawFrameBytes(widthDp = 200, heightDp = 200, density = 2f)
        val anim = Animatable(0f, threshold = 0.0001f)
        var totalPerFrame = 0L
        var moved = false

        headless(widthDp = 200, heightDp = 200, density = 2f) {
                Box(
                    Modifier.size(120.dp).drawBehind {
                        drawRect(0xFF6750A4.toInt(), right = width * anim.value)
                    }
                )
            }
            .use { app ->
                app.settle()
                anim.animateTo(1f, Spring(duration = 2500.milliseconds, bounce = 0f))
                repeat(40) { app.frame() }
                val startVal = anim.peek()
                val samples = 60
                val before = allocatedBytes()
                repeat(samples) { app.frame() }
                totalPerFrame = (allocatedBytes() - before) / samples
                moved = anim.peek() > startVal + 0.05f
            }

        val net = totalPerFrame - baseline
        println(
            "PERF_GUARD drawBehindAnim: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        assertTrue(moved, "drawBehind animation must advance during the measured frames")
        // Measured ~184 B/frame net after warmup (Animatable tick, Reaction re-tracking, and
        // RenderNode/Canvas redraw). Budget gives ~2.8x headroom for HotSpot/Robolectric variance.
        assertTrue(
            net <= 512L,
            "drawBehind animation allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=512)",
        )
    }

    @Test
    fun pressedButtonBaseStyleSpringAllocationsStayWithinBudget() {
        val baseline = measureBaselineRedrawFrameBytes(widthDp = 240, heightDp = 120, density = 2f)
        val btnStyle = style {
            background(0xFF6750A4.toInt())
            padding(horizontal = 24.dp, vertical = 12.dp)
            pressed {
                background(0xFF4F378B.toInt())
                scale(0.95f)
            }
        }
        val interaction = Interaction()
        var totalPerFrame = 0L
        var active = false

        headless(widthDp = 240, heightDp = 120, density = 2f) {
                ButtonBase(onClick = {}, style = btnStyle, interaction = interaction) {
                    Text("Press", style = BodyStyle)
                }
            }
            .use { app ->
                app.settle()
                val bounds = app.find("Press")
                val x = bounds.centerX * app.density
                val y = bounds.centerY * app.density

                // Warm up two full press/release spring cycles.
                repeat(2) {
                    val t = SystemClock.uptimeMillis()
                    val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
                    app.host.dispatchTouchEvent(down)
                    down.recycle()
                    repeat(15) { app.frame() }
                    val up =
                        MotionEvent.obtain(
                            t,
                            SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_UP,
                            x,
                            y,
                            0,
                        )
                    app.host.dispatchTouchEvent(up)
                    up.recycle()
                    app.settle()
                }

                // Press and measure steady-state frames while the background color & scale spring.
                val t = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
                app.host.dispatchTouchEvent(down)
                down.recycle()
                app.frame() // start the style springs
                val samples = 8
                val before = allocatedBytes()
                repeat(samples) { app.frame() }
                totalPerFrame = (allocatedBytes() - before) / samples
                active = interaction.has(Interaction.PRESSED)
            }

        val net = totalPerFrame - baseline
        println(
            "PERF_GUARD buttonBaseSpring: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        assertTrue(active, "ButtonBase must remain pressed during the measured frames")
        // Measured ~120 B/frame net (node-owned color/scale springs run directly without flushing
        // the reactive graph). Budget gives generous headroom above zero while catching
        // regressions.
        assertTrue(
            net <= 512L,
            "ButtonBase style spring allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=512)",
        )
    }

    @Test
    fun textContentSignalChangeAllocationsStayWithinBudget() {
        val baseline = measureBaselineRedrawFrameBytes(widthDp = 240, heightDp = 120, density = 2f)
        val label = signal("Frame 0")
        // Pre-allocate strings so the test loop itself does not allocate.
        val labels = Array(120) { "Frame $it" }
        var totalPerFrame = 0L

        headless(widthDp = 240, heightDp = 120, density = 2f) {
                Text(label.value, style = BodyStyle)
            }
            .use { app ->
                app.settle()
                for (i in 0 until 60) {
                    label.value = labels[i]
                    app.frame()
                }
                val samples = 60
                val before = allocatedBytes()
                for (i in 60 until 60 + samples) {
                    label.value = labels[i]
                    app.frame()
                }
                totalPerFrame = (allocatedBytes() - before) / samples
            }

        val net = totalPerFrame - baseline
        println(
            "PERF_GUARD textSignalChange: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        // Measured ~860 B/frame net (binding flush, MeasuredText shaping in Robolectric, and
        // layout/draw of the single TextNode). Budget gives ~1.8x headroom.
        assertTrue(
            net <= 1_536L,
            "Text content change allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=1536)",
        )
    }

    @Test
    fun graphicsLayerInsideCustomLayoutCostsNoMeasureAndNoAllocationPerFrame() {
        val baseline = measureBaselineRedrawFrameBytes(widthDp = 200, heightDp = 200, density = 2f)
        val anim = Animatable(0f, threshold = 0.0001f)
        var measureCount = 0
        var totalPerFrame = 0L
        var moved = false

        headless(widthDp = 200, heightDp = 200, density = 2f) {
                Layout(
                    modifier = Modifier.fillMaxSize(),
                    measurePolicy = { measurables, maxW, maxH ->
                        measureCount++
                        val p = measurables[0].measure(maxW, maxH)
                        layout(maxW, maxH) {
                            p.place(0, 0)
                        }
                    },
                ) {
                    Box(
                        Modifier.size(80.dp).background(0xFF6750A4.toInt()).graphicsLayer {
                            translationX = anim.value * 100f
                            alpha = 0.5f + 0.5f * anim.value
                        }
                    )
                }
            }
            .use { app ->
                app.settle()
                val measuresAtRest = measureCount
                anim.animateTo(1f, Spring(duration = 2500.milliseconds, bounce = 0f))
                repeat(40) { app.frame() }
                val startVal = anim.peek()
                val samples = 60
                val before = allocatedBytes()
                repeat(samples) { app.frame() }
                totalPerFrame = (allocatedBytes() - before) / samples
                moved = anim.peek() > startVal + 0.05f
                assertEquals(
                    measuresAtRest,
                    measureCount,
                    "Animating graphicsLayer inside Layout must not re-measure",
                )
            }

        val net = totalPerFrame - baseline
        println(
            "PERF_GUARD customLayoutGraphicsLayer: total=$totalPerFrame B, baseline=$baseline B, net=$net B, measures=$measureCount"
        )
        assertTrue(moved, "graphicsLayer animation must advance during the measured frames")
        assertTrue(
            net <= 512L,
            "graphicsLayer animation inside Layout allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=512)",
        )
    }

    // --- Leak guards ------------------------------------------------------------------------

    private sealed interface Route {
        data object Home : Route

        data class Detail(val id: Int) : Route
    }

    @Test
    fun routerPushPop1000TimesDoesNotLeakNodesOrSubscriptions() {
        val backing = signal(0)
        var recomputes = 0
        val trackedLabel =
            derived(lazy = true) {
                recomputes++
                "Detail value ${backing.value}"
            }
        val stack = BackStack<Route>(Route.Home)

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                NavHost(stack) { route ->
                    when (route) {
                        Route.Home ->
                            Box(Modifier.fillMaxSize()) { Text("Home", style = BodyStyle) }
                        is Route.Detail ->
                            Column(Modifier.fillMaxSize().padding(all = 16.dp)) {
                                Text("Screen ${route.id}", style = BodyStyle)
                                Text(trackedLabel.value, style = BodyStyle)
                            }
                    }
                }
            }
            .use { app ->
                app.settle()
                val baselineNodes = countNodes(app.root)

                // Push and pop 1,000 times, checking periodically and at the end.
                for (i in 1..1_000) {
                    stack.push(Route.Detail(i))
                    app.frame(dtMillis = 0L)
                    stack.pop()
                    app.frame(dtMillis = 0L)
                }
                app.settle()

                val finalNodes = countNodes(app.root)
                println(
                    "LEAK_GUARD routerPushPop1000: baselineNodes=$baselineNodes, finalNodes=$finalNodes"
                )
                assertEquals(
                    baselineNodes,
                    finalNodes,
                    "Node count grew after 1,000 push/pop cycles",
                )
                assertEquals(
                    0,
                    subscriberCount(trackedLabel),
                    "a detail screen's binding outlived it",
                )
                assertEquals(0, subscriberCount(backing))

                // Verify trackedLabel has zero live subscribers left: mutating backing + flushing
                // must
                // not trigger a recomputation of the lazy derived.
                val recomputesBefore = recomputes
                backing.value += 1
                app.frame(dtMillis = 0L)
                assertEquals(
                    recomputesBefore,
                    recomputes,
                    "Leaked subscriber kept lazy derived subscribed after 1,000 router push/pop cycles",
                )
            }
    }

    @Test
    fun forListGrowAndShrink1000TimesDoesNotLeakNodesOrSubscriptions() {
        val backing = signal(0)
        var recomputes = 0
        val trackedPrefix =
            derived(lazy = true) {
                recomputes++
                "v${backing.value}"
            }
        val items = signal<List<Int>>(emptyList())
        val populated = listOf(1, 2, 3, 4, 5)
        val empty = emptyList<Int>()

        headless(widthDp = 360, heightDp = 640, density = 2f) {
                Column(Modifier.fillMaxSize()) {
                    For(items.value, key = { it }) { id ->
                        Text("${trackedPrefix.value} #$id", style = BodyStyle)
                    }
                }
            }
            .use { app ->
                app.settle()
                val baselineNodes = countNodes(app.root)
                val baselineItemSubscribers = subscriberCount(items)

                for (i in 1..1_000) {
                    items.value = populated
                    app.frame(dtMillis = 0L)
                    items.value = empty
                    app.frame(dtMillis = 0L)
                }
                app.settle()

                val finalNodes = countNodes(app.root)
                println(
                    "LEAK_GUARD forGrowShrink1000: baselineNodes=$baselineNodes, finalNodes=$finalNodes"
                )
                assertEquals(
                    baselineNodes,
                    finalNodes,
                    "Node count grew after 1,000 For grow/shrink cycles",
                )
                assertEquals(
                    0,
                    subscriberCount(trackedPrefix),
                    "a removed row's binding outlived it",
                )
                assertEquals(0, subscriberCount(backing))
                assertEquals(
                    baselineItemSubscribers,
                    subscriberCount(items),
                    "only the For itself reads the list",
                )

                val recomputesBefore = recomputes
                backing.value += 1
                app.frame(dtMillis = 0L)
                assertEquals(
                    recomputesBefore,
                    recomputes,
                    "Leaked subscriber kept lazy derived subscribed after 1,000 For grow/shrink cycles",
                )
            }
    }
}
