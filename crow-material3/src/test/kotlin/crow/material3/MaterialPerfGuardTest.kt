@file:OptIn(crow.signals.SignalInspection::class)

package crow.material3

import crow.signals.derived
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.test.headless
import java.lang.management.ManagementFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Allocation and leak guards for Material 3 components on the headless harness, measured with
 * HotSpot's per-thread allocation counter
 * ([com.sun.management.ThreadMXBean.getThreadAllocatedBytes]).
 *
 * Allocation guards warm up first, subtract a baseline Robolectric redraw frame, and enforce
 * documented per-frame byte budgets. Each figure is the smallest of several sample windows: now and
 * then something on the test thread allocates once (~54 KB, seen in the baseline on one run and in
 * the measured frames on another), which a single window would charge to every frame. A real
 * per-frame allocation shows up in every window, so the minimum still catches it. The leak guard
 * mounts and disposes Material gallery sections 1,000 times and asserts zero node-count growth and
 * zero lingering subscriptions on lazy derived inputs, and zero subscribers left on every signal
 * the gallery read (`subscriberCount`). `MaterialTheme.colorScheme`'s token signals are private to
 * the scheme, so they aren't checked here.
 */
@RunWith(RobolectricTestRunner::class)
class MaterialPerfGuardTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Suppress("DEPRECATION")
    private fun allocatedBytes(): Long = threads.getThreadAllocatedBytes(Thread.currentThread().id)

    /** Bytes per [frame] over [samples] frames, the smallest of [windows] consecutive windows. */
    private fun steadyBytesPerFrame(windows: Int = 3, samples: Int = 60, frame: () -> Unit): Long =
        (1..windows).minOf {
            val before = allocatedBytes()
            repeat(samples) { frame() }
            (allocatedBytes() - before) / samples
        }

    private fun measureBaselineRedrawFrameBytes(
        widthDp: Int = 360,
        heightDp: Int = 240,
        density: Float = 2f,
        warmup: Int = 60,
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

    private fun countNodes(node: LNode): Int {
        var total = 1
        for (i in 0 until node.childCount) total += countNodes(node.child(i))
        return total
    }

    // --- Allocation guards ------------------------------------------------------------------

    @Test
    fun indeterminateLinearProgressAllocationsStayWithinBudget() {
        val baseline = measureBaselineRedrawFrameBytes(widthDp = 360, heightDp = 120, density = 2f)
        var totalPerFrame = 0L
        var active = false

        headless(widthDp = 360, heightDp = 120, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxWidth().padding(all = 16.dp)) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
            .use { app ->
                repeat(60) { app.frame() }
                totalPerFrame = steadyBytesPerFrame { app.frame() }
                active = app.hasPendingWork()
            }

        val net = totalPerFrame - baseline
        println(
            "M3_PERF_GUARD linearIndeterminate: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        assertTrue(active, "Indeterminate LinearProgressIndicator must keep animating")
        // Measured ~360 B/frame net (one Animatable ticking two layer-phase graphicsLayer bars,
        // no layout or draw re-recording). Budget gives ~2.1x headroom for JVM/Robolectric
        // variance.
        assertTrue(
            net <= 768L,
            "Indeterminate LinearProgressIndicator allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=768)",
        )
    }

    @Test
    fun indeterminateCircularProgressAllocationsStayWithinBudget() {
        val baseline = measureBaselineRedrawFrameBytes(widthDp = 120, heightDp = 120, density = 2f)
        var totalPerFrame = 0L
        var active = false

        headless(widthDp = 120, heightDp = 120, density = 2f) {
                MaterialTheme {
                    Box(Modifier.padding(all = 16.dp)) {
                        CircularProgressIndicator()
                    }
                }
            }
            .use { app ->
                repeat(60) { app.frame() }
                totalPerFrame = steadyBytesPerFrame { app.frame() }
                active = app.hasPendingWork()
            }

        val net = totalPerFrame - baseline
        println(
            "M3_PERF_GUARD circularIndeterminate: total=$totalPerFrame B, baseline=$baseline B, net=$net B"
        )
        assertTrue(active, "Indeterminate CircularProgressIndicator must keep animating")
        // Measured ~184 B/frame net (one Animatable + Canvas drawArc with cached Stroke).
        // Budget gives ~2.8x headroom for JVM/Robolectric variance.
        assertTrue(
            net <= 512L,
            "Indeterminate CircularProgressIndicator allocated $net B/frame net (total=$totalPerFrame, baseline=$baseline, budget=512)",
        )
    }

    // --- Leak guard -------------------------------------------------------------------------

    @Test
    fun materialGallerySectionsMountDispose1000TimesDoesNotLeakNodesOrSubscriptions() {
        val show = signal(false)
        val backing = signal(0)
        var recomputes = 0
        val trackedLabel =
            derived(lazy = true) {
                recomputes++
                "Item ${backing.value}"
            }
        val checked = signal(true)
        val selectedTab = signal(0)
        val textValue = signal("Hello")

        headless(widthDp = 360, heightDp = 800, density = 2f) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize()) {
                        if (show.value) {
                            // Representative Material 3 gallery sections: buttons, selection,
                            // chips,
                            // cards, surfaces, list items, progress indicators, tabs, nav bar, FAB,
                            // badge, top bar, text field.
                            TopAppBar(title = { Text(trackedLabel.value) })
                            Surface(Modifier.fillMaxWidth().padding(all = 8.dp)) {
                                Column {
                                    Row {
                                        Button(onClick = {}) { Text("Filled") }
                                        FilledTonalButton(onClick = {}) { Text("Tonal") }
                                        OutlinedButton(onClick = {}) { Text("Outlined") }
                                        TextButton(onClick = {}) { Text("Text") }
                                    }
                                    Row {
                                        Switch(
                                            checked = checked.value,
                                            onCheckedChange = { checked.value = it },
                                        )
                                        Checkbox(
                                            checked = checked.value,
                                            onCheckedChange = { checked.value = it },
                                        )
                                        RadioButton(selected = checked.value, onClick = {})
                                        FilterChip(
                                            selected = checked.value,
                                            onClick = {},
                                            label = { Text("Filter") },
                                        )
                                        AssistChip(onClick = {}, label = { Text("Assist") })
                                    }
                                    Card(Modifier.fillMaxWidth()) { Text(trackedLabel.value) }
                                    ElevatedCard(Modifier.fillMaxWidth()) { Text("Elevated") }
                                    OutlinedCard(Modifier.fillMaxWidth()) { Text("Outlined") }
                                    HorizontalDivider()
                                    ListItem(headlineContent = { Text(trackedLabel.value) })
                                    LinearProgressIndicator(
                                        progress = { 0.5f },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    CircularProgressIndicator(progress = { 0.5f })
                                    CircularProgressIndicator()
                                    PrimaryTabRow(selectedTabIndex = selectedTab.value) {
                                        Tab(
                                            selected = selectedTab.value == 0,
                                            onClick = { selectedTab.value = 0 },
                                            text = { Text("One") },
                                        )
                                        Tab(
                                            selected = selectedTab.value == 1,
                                            onClick = { selectedTab.value = 1 },
                                            text = { Text("Two") },
                                        )
                                    }
                                    Row {
                                        FloatingActionButton(onClick = {}) { Text("+") }
                                        Badge { Text("3") }
                                    }
                                    OutlinedTextField(value = textValue, label = { Text("Name") })
                                    NavigationBar {
                                        NavigationBarItem(
                                            selected = true,
                                            onClick = {},
                                            icon = { Text("A") },
                                            label = { Text("Home") },
                                        )
                                        NavigationBarItem(
                                            selected = false,
                                            onClick = {},
                                            icon = { Text("B") },
                                            label = { Text("Settings") },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val baselineNodes = countNodes(app.root)

                for (i in 1..1_000) {
                    show.value = true
                    app.frame(dtMillis = 0L)
                    show.value = false
                    app.frame(dtMillis = 0L)
                }
                app.settle()

                val finalNodes = countNodes(app.root)
                println(
                    "M3_LEAK_GUARD gallery1000: baselineNodes=$baselineNodes, finalNodes=$finalNodes"
                )
                assertEquals(
                    baselineNodes,
                    finalNodes,
                    "Node count grew after 1,000 Material gallery mount/dispose cycles",
                )
                // Hidden: nothing the gallery bound is still subscribed.
                for ((name, sig) in
                    listOf(
                        "trackedLabel" to trackedLabel,
                        "backing" to backing,
                        "checked" to checked,
                        "selectedTab" to selectedTab,
                        "textValue" to textValue,
                    )) {
                    assertEquals(
                        0,
                        subscriberCount(sig),
                        "$name kept a subscriber after 1,000 mount/dispose cycles",
                    )
                }

                // Verify trackedLabel has zero live subscribers left after unmount.
                val recomputesBefore = recomputes
                backing.value += 1
                app.frame(dtMillis = 0L)
                assertEquals(
                    recomputesBefore,
                    recomputes,
                    "Leaked subscriber kept lazy derived subscribed after 1,000 Material gallery mount/dispose cycles",
                )
            }
    }
}
