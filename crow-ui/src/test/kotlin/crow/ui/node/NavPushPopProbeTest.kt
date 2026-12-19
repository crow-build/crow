package crow.ui.node

import android.graphics.RenderNode
import android.os.Looper
import android.view.View.MeasureSpec
import crow.motion.FrameClock
import crow.motion.Motion
import crow.runtime.BackStack
import crow.runtime.NavHost
import crow.runtime.NavTransition
import crow.runtime.Ui
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.style
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.NestedScrollConnection
import crow.ui.NestedScrollSource
import crow.ui.Offset
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.SlideNavTransition
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.VerticalScroll
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.nestedScroll
import crow.ui.padding
import crow.ui.safeDrawingPadding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.vectorSymbol
import crow.ui.weight
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Deterministic repeated push/pop recording guard across 6 cycles (both instant and animated
 * [SlideNavTransition]) using a hardware-accelerated `RenderNode` frame loop.
 *
 * Ensures waking the covered home screen on repeated pops never re-records more hardware layers,
 * nodes (`hwDrawSelf`), chunks, or shaped texts than `main`, and never regresses on later cycles as
 * `contentChanges` accumulates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NavPushPopProbeTest {

    private sealed interface Route {
        data object Home : Route

        data class Detail(val n: Int) : Route
    }

    private val headingStyle = TextStyle(fontSizeSp = 18f, color = 0xFF1B1B1F.toInt())
    private val bodyStyle = TextStyle(fontSizeSp = 15f, color = 0xFF5E5E66.toInt())
    private val titleStyle = TextStyle(fontSizeSp = 16f, color = 0xFF1B1B1F.toInt())
    private val subtitleStyle = TextStyle(fontSizeSp = 14f, color = 0xFF5E5E66.toInt())
    private val buttonStyle = style {
        background(0xFF6750A4.toInt())
        contentColor(0xFFFFFFFF.toInt())
        shape(RoundedCornerShape(20.dp))
        padding(horizontal = 24.dp, vertical = 10.dp)
        textStyle(TextStyle(fontSizeSp = 15f, fontWeight = FontWeight.Medium))
        pressed {
            scale(0.96f)
            overlay(0x29FFFFFF)
        }
    }
    private val favoriteIcon =
        vectorSymbol(
            name = "favorite",
            pathData =
                "M12 21.35l-1.45-1.32C5.4 15.36 2 12.28 2 8.5 2 5.42 4.42 3 7.5 3c1.74 0 3.41.81 4.5 2.09C13.09 3.81 14.76 3 16.5 3 19.58 3 22 5.42 22 8.5c0 3.78-3.4 6.86-8.55 11.54L12 21.35z",
        )
    private val avatars =
        intArrayOf(
            0xFFE57373.toInt(),
            0xFF64B5F6.toInt(),
            0xFF81C784.toInt(),
            0xFFFFB74D.toInt(),
        )

    private class Counts : MountProbe {
        var hwLayers = 0
        var hwDrawSelf = 0
        var hwChunks = 0
        var hwRoot = 0
        var textShaped = 0

        override fun onTextShaped(node: TextNode) {
            textShaped++
        }

        override fun onDrawSelf(node: LNode) {
            hwDrawSelf++
        }

        override fun onLayerRecorded(node: LNode) {
            hwLayers++
        }

        override fun onChunkRecorded(node: LNode) {
            hwChunks++
        }

        override fun onRootLayerRecorded() {
            hwRoot++
        }
    }

    private data class CycleSample(
        val cycle: Int,
        val pushF0: Counts,
        val pushRest: Counts,
        val popF0: Counts,
        val popRest: Counts,
    ) {
        val popLayers: Int
            get() = popF0.hwLayers + popRest.hwLayers

        val popDrawSelf: Int
            get() = popF0.hwDrawSelf + popRest.hwDrawSelf

        val popChunks: Int
            get() = popF0.hwChunks + popRest.hwChunks

        val popShaped: Int
            get() = popF0.textShaped + popRest.textShaped
    }

    private class HwClock : FrameClock {
        private val pending = ArrayList<(Long) -> Unit>()
        val hasPending: Boolean
            get() = pending.isNotEmpty()

        override fun requestFrame(onFrame: (Long) -> Unit) {
            pending += onFrame
        }

        fun tick(nowNanos: Long) {
            if (pending.isEmpty()) return
            val batch = pending.toTypedArray()
            pending.clear()
            for (cb in batch) cb(nowNanos)
        }
    }

    /** Steps a [HeadlessApp] on a hardware-accelerated `RenderNode` canvas and [HwClock]. */
    private class HwDriver(private val app: HeadlessApp) : AutoCloseable {
        private val prevClock = Motion.clock
        private val clock = HwClock()
        private var nowNanos = 1_000_000_000L
        private var laidOut = false
        private var drawn = false

        init {
            Motion.clock = clock
        }

        override fun close() {
            Motion.clock = prevClock
        }

        fun hwFrame(dtMillis: Long = 16L) {
            if (dtMillis > 0L) {
                shadowOf(Looper.getMainLooper()).idleFor(dtMillis, TimeUnit.MILLISECONDS)
                nowNanos += dtMillis * 1_000_000L
                clock.tick(nowNanos)
                app.host.computeScroll()
            } else {
                shadowOf(Looper.getMainLooper()).idle()
            }
            flush()
            if (!laidOut || app.host.isLayoutRequested) {
                app.host.measure(
                    MeasureSpec.makeMeasureSpec(app.widthPx, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(app.heightPx, MeasureSpec.EXACTLY),
                )
                app.host.layout(0, 0, app.widthPx, app.heightPx)
                laidOut = true
            }
            if (!drawn || app.host.hasPendingFrame) {
                val rn = RenderNode("nav-push-pop-hw")
                rn.setPosition(0, 0, app.widthPx, app.heightPx)
                val c = rn.beginRecording()
                try {
                    app.host.draw(c)
                } finally {
                    rn.endRecording()
                }
                drawn = true
            }
        }

        fun hwSettle(maxFrames: Int = 300): Int {
            var n = 0
            while (
                !laidOut ||
                    !drawn ||
                    clock.hasPending ||
                    app.host.isLayoutRequested ||
                    app.host.hasPendingFrame
            ) {
                if (n >= maxFrames) error("UI did not settle within $maxFrames HW frames")
                hwFrame(if (n == 0 && !clock.hasPending) 0L else 16L)
                n++
            }
            return n
        }
    }

    @Ui
    private fun FeedHome100() {
        VerticalScroll(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
            Column(Modifier.fillMaxWidth()) {
                for (i in 0 until 100) {
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable {}
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(40.dp)
                                .background(avatars[i % avatars.size], CircleShape)
                        )
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text("Item $i", style = titleStyle)
                            Text("$i likes", style = subtitleStyle)
                        }
                        ButtonBase(onClick = {}, modifier = Modifier.size(48.dp)) {
                            Icon(favoriteIcon, size = 24.dp, contentDescription = "Like")
                        }
                    }
                }
            }
        }
    }

    @Ui
    private fun DirectScrollHome60() {
        VerticalScroll(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
            repeat(60) { i ->
                Text(
                    "Home row $i",
                    style = headingStyle,
                    modifier = Modifier.padding(vertical = 10.dp).clickable {},
                )
            }
        }
    }

    @Ui
    private fun DetailScreen60(n: Int) {
        var taps by signal(0)
        var lastTapped by signal(-1)
        val density = 2.75f
        val maxHeader = 160f * density
        val minHeader = 56f * density
        var headerPx by signal(maxHeader)
        val collapse =
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    if (available.y >= 0f) return Offset.Zero
                    val take = maxOf(available.y, minHeader - headerPx)
                    headerPx += take
                    return Offset(0f, take)
                }

                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    if (available.y <= 0f) return Offset.Zero
                    val give = minOf(available.y, maxHeader - headerPx)
                    headerPx += give
                    return Offset(0f, give)
                }
            }
        val scrollState = ScrollState()
        Column(
            Modifier.fillMaxSize()
                .background(0xFFF3F0FA.toInt())
                .safeDrawingPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp)
        ) {
            Text("Detail $n", style = headingStyle)
            Text(
                "Tapped $taps times",
                style = bodyStyle,
                modifier = Modifier.padding(vertical = 12.dp).clickable { taps++ },
            )
            Text("Last tapped line: $lastTapped", style = bodyStyle)
            Column(Modifier.weight(1f).nestedScroll(collapse)) {
                Box(
                    Modifier.fillMaxWidth()
                        .height { (headerPx / density).dp }
                        .background(0xFF6750A4.toInt())
                        .padding(all = 16.dp)
                ) {
                    Text("Collapsing header", style = headingStyle, color = 0xFFFFFFFF.toInt())
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    VerticalScroll(Modifier.fillMaxSize(), state = scrollState) {
                        repeat(60) { i ->
                            Text(
                                "Line $i (drag to scroll, tap to select)",
                                style = headingStyle,
                                modifier =
                                    Modifier.padding(vertical = 10.dp).clickable { lastTapped = i },
                            )
                        }
                    }
                    Box(
                        Modifier.fillMaxSize().padding(all = 12.dp).graphicsLayer {
                            alpha = (scrollState.value / (40f * density)).coerceIn(0f, 1f)
                        },
                        contentAlignment = Alignment.BottomEnd,
                    ) {
                        ButtonBase(onClick = {}, style = buttonStyle) { Text("↑ Back to top") }
                    }
                }
            }
        }
    }

    private fun runPushPopCycles(
        transition: NavTransition?,
        homeMarker: String,
        cycles: Int = 6,
        home: @Ui () -> Unit,
    ): Pair<List<CycleSample>, LNode?> {
        val savedWorkers = ParallelShaper.workers
        ParallelShaper.workers = 0
        try {
            val stack = BackStack<Route>(Route.Home)
            val samples = ArrayList<CycleSample>(cycles)
            var navBoxLayerAfter: LNode? = null
            headless(widthDp = 393, heightDp = 873, density = 2.75f) {
                    Box(Modifier.fillMaxSize()) {
                        NavHost(stack, transition = transition) { route ->
                            when (route) {
                                Route.Home -> home()
                                is Route.Detail -> DetailScreen60(route.n)
                            }
                        }
                    }
                }
                .use { app ->
                    HwDriver(app).use { drv ->
                        drv.hwSettle()
                        val navBox = app.root.child(0)
                        for (c in 1..cycles) {
                            val pushF0 = Counts()
                            activeMountProbe = pushF0
                            try {
                                stack.push(Route.Detail(c))
                                drv.hwFrame(dtMillis = 0L)
                            } finally {
                                activeMountProbe = null
                            }
                            val pushRest = Counts()
                            activeMountProbe = pushRest
                            try {
                                drv.hwSettle()
                            } finally {
                                activeMountProbe = null
                            }
                            assertNotNull(
                                app.findOrNull("Detail $c"),
                                "Detail $c should be mounted after push cycle $c",
                            )

                            val popF0 = Counts()
                            activeMountProbe = popF0
                            try {
                                assertTrue(stack.pop(), "stack.pop() should succeed on cycle $c")
                                drv.hwFrame(dtMillis = 0L)
                            } finally {
                                activeMountProbe = null
                            }
                            val popRest = Counts()
                            activeMountProbe = popRest
                            try {
                                drv.hwSettle()
                            } finally {
                                activeMountProbe = null
                            }
                            assertNotNull(
                                app.findOrNull(homeMarker),
                                "$homeMarker should be visible after pop cycle $c",
                            )

                            samples.add(CycleSample(c, pushF0, pushRest, popF0, popRest))
                        }
                        if (navBox.extOrNull?.layer != null) navBoxLayerAfter = navBox
                    }
                }
            return samples to navBoxLayerAfter
        } finally {
            ParallelShaper.workers = savedWorkers
        }
    }

    private fun assertAnimatedScenario(label: String, marker: String, home: @Ui () -> Unit) {
        val (samples, navBoxWithLayer) =
            runPushPopCycles(
                transition = SlideNavTransition(),
                homeMarker = marker,
                cycles = 6,
                home = home,
            )
        assertNull(
            navBoxWithLayer,
            "$label: bare NavHost container Box must not promote to a hardware layer",
        )
        val firstPop = samples[0]
        for (s in samples) {
            // Pop bounds: must never exceed main (layers: main=2, drawSelf: main=9+6=15,
            // chunks: main=0, shaped: main=0) and must not degrade on later cycles.
            assertEquals(
                0,
                s.popLayers,
                "$label c${s.cycle}: animated pop must record 0 HW layers (main=2)",
            )
            assertTrue(
                s.popF0.hwDrawSelf <= 9,
                "$label c${s.cycle}: pop f0 hwDrawSelf ${s.popF0.hwDrawSelf} exceeded guard 9",
            )
            assertTrue(
                s.popDrawSelf <= 15,
                "$label c${s.cycle}: pop total hwDrawSelf ${s.popDrawSelf} exceeded guard 15",
            )
            assertEquals(
                0,
                s.popChunks,
                "$label c${s.cycle}: animated pop must record 0 chunks (home chunks stay cached)",
            )
            assertEquals(
                0,
                s.popShaped,
                "$label c${s.cycle}: animated pop must shape 0 texts (home text stays shaped)",
            )
            assertTrue(
                s.popLayers <= firstPop.popLayers &&
                    s.popDrawSelf <= firstPop.popDrawSelf &&
                    s.popChunks <= firstPop.popChunks &&
                    s.popShaped <= firstPop.popShaped,
                "$label c${s.cycle}: later pop must not exceed cycle 1 pop recording work",
            )

            // Push bounds: preserve scroll-chunking and wrapper-promotion gains.
            val maxPushLayers = if (s.cycle == 1) 3 else 2
            assertTrue(
                s.pushF0.hwLayers <= maxPushLayers,
                "$label c${s.cycle}: push f0 hwLayers ${s.pushF0.hwLayers} exceeded $maxPushLayers",
            )
            assertEquals(
                1,
                s.pushF0.hwChunks,
                "$label c${s.cycle}: DetailScreen VerticalScroll must record 1 visible chunk",
            )
            assertTrue(
                s.pushF0.hwDrawSelf <= 56,
                "$label c${s.cycle}: push f0 hwDrawSelf ${s.pushF0.hwDrawSelf} exceeded guard 56",
            )
        }
    }

    @Test
    fun animatedRepeatedPushPopDoesNotReRecordHomeOrPromoteNavWrapper() {
        assertAnimatedScenario("FeedHome100_Animated", "Item 0") { FeedHome100() }
        assertAnimatedScenario("DirectScrollHome60_Animated", "Home row 0") { DirectScrollHome60() }
    }

    @Test
    fun instantRepeatedPushPopDoesNotExceedMainRecordingCounters() {
        // 1. FeedHome100 (VerticalScroll -> Column of 100 rows)
        run {
            val (samples, _) =
                runPushPopCycles(
                    transition = null,
                    homeMarker = "Item 0",
                    cycles = 6,
                    home = { FeedHome100() },
                )
            val firstPop = samples[0]
            for (s in samples) {
                assertTrue(
                    s.popLayers <= 1,
                    "FeedHome100_Instant c${s.cycle}: pop hwLayers ${s.popLayers} exceeded main guard 1",
                )
                assertTrue(
                    s.popDrawSelf <= 8,
                    "FeedHome100_Instant c${s.cycle}: pop hwDrawSelf ${s.popDrawSelf} exceeded main guard 8",
                )
                assertEquals(
                    0,
                    s.popChunks,
                    "FeedHome100_Instant c${s.cycle}: pop must record 0 chunks",
                )
                assertEquals(
                    0,
                    s.popShaped,
                    "FeedHome100_Instant c${s.cycle}: pop must shape 0 texts",
                )
                assertTrue(
                    s.popLayers <= firstPop.popLayers &&
                        s.popDrawSelf <= firstPop.popDrawSelf &&
                        s.popChunks <= firstPop.popChunks &&
                        s.popShaped <= firstPop.popShaped,
                    "FeedHome100_Instant c${s.cycle}: later pop must not exceed cycle 1 pop",
                )
                val maxPushLayers = if (s.cycle == 1) 1 else 2
                assertTrue(
                    s.pushF0.hwLayers <= maxPushLayers,
                    "FeedHome100_Instant c${s.cycle}: push hwLayers ${s.pushF0.hwLayers} exceeded $maxPushLayers",
                )
                assertEquals(
                    1,
                    s.pushF0.hwChunks,
                    "FeedHome100_Instant c${s.cycle}: push must record 1 visible chunk",
                )
                assertTrue(
                    s.pushF0.hwDrawSelf <= 55,
                    "FeedHome100_Instant c${s.cycle}: push hwDrawSelf ${s.pushF0.hwDrawSelf} exceeded guard 55",
                )
            }
        }

        // 2. DirectScrollHome60 (VerticalScroll with 60 direct Text children)
        run {
            val (samples, _) =
                runPushPopCycles(
                    transition = null,
                    homeMarker = "Home row 0",
                    cycles = 6,
                    home = { DirectScrollHome60() },
                )
            val firstPop = samples[0]
            for (s in samples) {
                assertTrue(
                    s.popLayers <= 1,
                    "DirectScrollHome60_Instant c${s.cycle}: pop hwLayers ${s.popLayers} exceeded main guard 1",
                )
                assertTrue(
                    s.popDrawSelf <= 7,
                    "DirectScrollHome60_Instant c${s.cycle}: pop hwDrawSelf ${s.popDrawSelf} exceeded guard 7 (main=67)",
                )
                assertEquals(
                    0,
                    s.popChunks,
                    "DirectScrollHome60_Instant c${s.cycle}: pop must record 0 chunks",
                )
                assertEquals(
                    0,
                    s.popShaped,
                    "DirectScrollHome60_Instant c${s.cycle}: pop must shape 0 texts",
                )
                assertTrue(
                    s.popLayers <= firstPop.popLayers &&
                        s.popDrawSelf <= firstPop.popDrawSelf &&
                        s.popChunks <= firstPop.popChunks &&
                        s.popShaped <= firstPop.popShaped,
                    "DirectScrollHome60_Instant c${s.cycle}: later pop must not exceed cycle 1 pop",
                )
                val maxPushLayers = if (s.cycle == 1) 1 else 2
                assertTrue(
                    s.pushF0.hwLayers <= maxPushLayers,
                    "DirectScrollHome60_Instant c${s.cycle}: push hwLayers ${s.pushF0.hwLayers} exceeded $maxPushLayers",
                )
                assertEquals(
                    1,
                    s.pushF0.hwChunks,
                    "DirectScrollHome60_Instant c${s.cycle}: push must record 1 visible chunk",
                )
                assertTrue(
                    s.pushF0.hwDrawSelf <= 55,
                    "DirectScrollHome60_Instant c${s.cycle}: push hwDrawSelf ${s.pushF0.hwDrawSelf} exceeded guard 55",
                )
            }
        }
    }
}
