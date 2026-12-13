@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui.node

import android.graphics.RenderNode
import crow.runtime.BackStack
import crow.runtime.NavHost
import crow.runtime.Ui
import crow.signals.Owner
import crow.signals.Read
import crow.signals.SignalInspector
import crow.signals.dependenciesOf
import crow.signals.getValue
import crow.signals.installSignalInspector
import crow.signals.nodeKindOf
import crow.signals.setValue
import crow.signals.signal
import crow.signals.uninstallSignalInspector
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.LazyVerticalGrid
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.TextStyle
import crow.ui.VerticalScroll
import crow.ui.background
import crow.ui.clip
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.node.PerfGuardHelpers.allocatedBytes
import crow.ui.padding
import crow.ui.semantics
import crow.ui.shadow
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.vectorSymbol
import crow.ui.weight
import java.util.IdentityHashMap
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Deterministic mount-cost probe for Crow UI's core mount path (build + first measure/layout +
 * first draw recording) across four realistic scenarios:
 * - A: VerticalScroll + Column of 100 feed-style rows (avatar, two Texts, clickable icon button)
 * - B: LazyVerticalGrid of 20 rounded cards (image placeholder + centered bold name)
 * - C: LazyColumn (DSL) of 30 rows with clickable, padding, background, clip, and semantics
 * - D: NavHost push of a new screen with the default SlideNavTransition
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MountCostProbeTest {
    private val titleStyle = TextStyle(fontSizeSp = 16f, color = 0xFF1B1B1F.toInt())
    private val subtitleStyle = TextStyle(fontSizeSp = 14f, color = 0xFF5E5E66.toInt())
    private val cardNameStyle =
        TextStyle(
            fontSizeSp = 16f,
            color = 0xFF1B1B1F.toInt(),
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )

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
            0xFFBA68C8.toInt(),
            0xFF4DB6AC.toInt(),
        )

    private data class CardItem(val id: Int, val name: String)

    private data class ListRowItem(val id: Int, val title: String, val subtitle: String)

    private sealed interface ProbeRoute {
        data object Home : ProbeRoute

        data class Detail(val id: Int) : ProbeRoute
    }

    private class MountSnapshot(
        val name: String,
        val netBytes: Long,
        val rawBytes: Long,
        val baselineBytes: Long,
        val nodesCreated: Int,
        val textNodesCreated: Int,
        val nodeExtAllocated: Int,
        val layoutChainPromoted: Int,
        val measureEntered: Int,
        val measureExecuted: Int,
        val nodesMeasuredMoreThanOnce: Int,
        val maxMeasuresPerNode: Int,
        val intrinsicQueries: Int,
        val placeExecuted: Int,
        val textShaped: Int,
        val textBoringChecks: Int,
        val textBoringBuilt: Int,
        val textStaticBuilt: Int,
        val textDesiredWidth: Int,
        val ownersCreated: Int,
        val ownersDisposed: Int,
        val ownersByKind: Map<String, Int>,
        val liveOwnersByKind: Map<String, Int>,
        val signalsCreated: Int,
        val signalsByKind: Map<String, Int>,
        val signalWrites: Int,
        val activeSubscriptions: Int,
        val modifiersAllocated: Int,
        val modifiersByType: Map<String, Int>,
        val swDrawSelfCalls: Int,
        val hwDrawSelfCalls: Int,
        val hwLayersRecorded: Int,
        val hwChunksRecorded: Int,
        val hwRootRecorded: Int,
    ) {
        fun report(): String {
            val n = nodesCreated.coerceAtLeast(1).toDouble()
            val t = textNodesCreated.coerceAtLeast(1).toDouble()
            val modTop =
                modifiersByType.entries
                    .sortedByDescending { it.value }
                    .joinToString(", ") { "${it.key}=${it.value}" }
            val ownerTop =
                ownersByKind.entries
                    .sortedByDescending { it.value }
                    .joinToString(", ") { "${it.key}=${it.value}" }
            val liveOwnerTop =
                liveOwnersByKind.entries
                    .sortedByDescending { it.value }
                    .joinToString(", ") { "${it.key}=${it.value}" }
            val sigTop =
                signalsByKind.entries
                    .sortedByDescending { it.value }
                    .joinToString(", ") { "${it.key}=${it.value}" }
            return buildString {
                appendLine("=== MOUNT_PROBE $name ===")
                appendLine(
                    "  bytes: net=$netBytes B (raw=$rawBytes, base=$baselineBytes), perNode=${(netBytes / n).toLong()} B"
                )
                appendLine(
                    "  nodes: created=$nodesCreated (text=$textNodesCreated), nodeExt=$nodeExtAllocated (${String.format("%.2f", nodeExtAllocated / n)}/node), chainPromoted=$layoutChainPromoted"
                )
                appendLine(
                    "  layout: measureEntered=$measureEntered, measureExec=$measureExecuted (${String.format("%.2f", measureExecuted / n)}/node), multiMeasured=$nodesMeasuredMoreThanOnce (max=$maxMeasuresPerNode), intrinsics=$intrinsicQueries, placeExec=$placeExecuted (${String.format("%.2f", placeExecuted / n)}/node)"
                )
                appendLine(
                    "  text: shaped=$textShaped (${String.format("%.2f", textShaped / t)}/text), boringChecks=$textBoringChecks, boringBuilt=$textBoringBuilt, staticBuilt=$textStaticBuilt, desiredWidth=$textDesiredWidth"
                )
                appendLine(
                    "  signals: ownersCreated=$ownersCreated (disposed=$ownersDisposed, live=${ownersCreated - ownersDisposed}, ${String.format("%.2f", ownersCreated / n)}/node), signalsCreated=$signalsCreated, writes=$signalWrites, activeSubs=$activeSubscriptions (${String.format("%.2f", activeSubscriptions / n)}/node)"
                )
                appendLine("    ownersCreatedByKind: $ownerTop")
                appendLine("    ownersLiveByKind: $liveOwnerTop")
                appendLine("    signalsCreatedByKind: $sigTop")
                appendLine(
                    "  modifiers: total=$modifiersAllocated (${String.format("%.2f", modifiersAllocated / n)}/node) [$modTop]"
                )
                appendLine(
                    "  draw: swDrawSelf=$swDrawSelfCalls (${String.format("%.2f", swDrawSelfCalls / n)}/node) | hwDrawSelf=$hwDrawSelfCalls (${String.format("%.2f", hwDrawSelfCalls / n)}/node), hwLayers=$hwLayersRecorded, hwChunks=$hwChunksRecorded, hwRoot=$hwRootRecorded"
                )
            }
        }
    }

    private class Recorder : MountProbe, SignalInspector {
        var nodesCreated = 0
        var textNodesCreated = 0
        var nodeExtAllocated = 0
        var layoutChainPromoted = 0
        var measureEntered = 0
        var measureExecuted = 0
        var intrinsicQueries = 0
        var placeExecuted = 0
        var textShaped = 0
        var textBoringChecks = 0
        var textBoringBuilt = 0
        var textStaticBuilt = 0
        var textDesiredWidth = 0
        var modifiersAllocated = 0
        var drawSelfCalls = 0
        var layersRecorded = 0
        var chunksRecorded = 0
        var rootRecorded = 0

        val measuresPerNode = IdentityHashMap<LNode, Int>()
        val modifiersByType = HashMap<String, Int>()

        val createdOwners = ArrayList<Owner>()
        val ownersByKind = HashMap<String, Int>()
        val signalsByKind = HashMap<String, Int>()
        var ownersDisposed = 0
        var signalsCreated = 0
        var signalWrites = 0

        override fun onNodeCreated(node: LNode) {
            nodesCreated++
            if (node is TextNode) textNodesCreated++
        }

        override fun onNodeExtAllocated(node: LNode) {
            nodeExtAllocated++
        }

        override fun onLayoutChainPromoted(node: LNode) {
            layoutChainPromoted++
        }

        override fun onMeasureEntered(node: LNode) {
            measureEntered++
        }

        override fun onMeasureExecuted(node: LNode) {
            measureExecuted++
            measuresPerNode[node] = (measuresPerNode[node] ?: 0) + 1
        }

        override fun onIntrinsicQuery(node: LNode) {
            intrinsicQueries++
        }

        override fun onPlaceExecuted(node: LNode) {
            placeExecuted++
        }

        override fun onTextShaped(node: TextNode) {
            textShaped++
        }

        override fun onTextBoringLayoutCheck(node: TextNode) {
            textBoringChecks++
        }

        override fun onTextBoringLayoutBuilt(node: TextNode) {
            textBoringBuilt++
        }

        override fun onTextStaticLayoutBuilt(node: TextNode) {
            textStaticBuilt++
        }

        override fun onTextDesiredWidth(node: TextNode) {
            textDesiredWidth++
        }

        override fun onModifierAllocated(modifier: Any) {
            modifiersAllocated++
            val key = modifier.javaClass.simpleName.ifEmpty { modifier.javaClass.name }
            modifiersByType[key] = (modifiersByType[key] ?: 0) + 1
        }

        override fun onDrawSelf(node: LNode) {
            drawSelfCalls++
        }

        override fun onLayerRecorded(node: LNode) {
            layersRecorded++
        }

        override fun onChunkRecorded(node: LNode) {
            chunksRecorded++
        }

        override fun onRootLayerRecorded() {
            rootRecorded++
        }

        override fun onOwnerCreated(owner: Owner, parent: Owner?) {
            createdOwners.add(owner)
            val kind = nodeKindOf(owner)
            ownersByKind[kind] = (ownersByKind[kind] ?: 0) + 1
        }

        override fun onOwnerDisposed(owner: Owner) {
            ownersDisposed++
        }

        override fun onSignalCreated(signal: Read<*>, owner: Owner?) {
            signalsCreated++
            val kind = nodeKindOf(signal)
            signalsByKind[kind] = (signalsByKind[kind] ?: 0) + 1
        }

        override fun onSignalWrite(signal: Read<*>, oldValue: Any?, newValue: Any?) {
            signalWrites++
        }
    }

    private fun HeadlessApp.drawHardwareOnce() {
        val rn = RenderNode("mount-probe-hw")
        rn.setPosition(0, 0, widthPx, heightPx)
        val c = rn.beginRecording()
        try {
            host.draw(c)
        } finally {
            rn.endRecording()
        }
    }

    private fun measureToggleBaseline(widthDp: Int, heightDp: Int, density: Float): Long {
        var shown by signal(false)
        headless(widthDp = widthDp, heightDp = heightDp, density = density) {
                Box(Modifier.fillMaxSize()) {
                    if (shown) {
                        Box(Modifier.fillMaxSize())
                    }
                }
            }
            .use { app ->
                app.settle()
                // Warm up toggle path.
                shown = true
                app.frame(dtMillis = 0L)
                shown = false
                app.frame(dtMillis = 0L)
                val before = allocatedBytes()
                shown = true
                app.frame(dtMillis = 0L)
                return allocatedBytes() - before
            }
    }

    private fun measureToggleScenario(
        name: String,
        widthDp: Int,
        heightDp: Int,
        density: Float = 2f,
        verifyMounted: (HeadlessApp) -> Unit = {},
        content: @Ui () -> Unit,
    ): MountSnapshot {
        val savedWorkers = ParallelShaper.workers
        ParallelShaper.workers = 0
        try {
            // Warm up all classes, font metrics, SVG paths, and Robolectric caches once.
            run {
                var warm by signal(false)
                headless(widthDp = widthDp, heightDp = heightDp, density = density) {
                        Box(Modifier.fillMaxSize()) {
                            if (warm) content()
                        }
                    }
                    .use { app ->
                        app.settle()
                        warm = true
                        app.frame(dtMillis = 0L)
                        app.drawHardwareOnce()
                    }
            }

            val baseline = measureToggleBaseline(widthDp, heightDp, density)

            // Pass 1: measure allocations without probe/inspector overhead (so HashMap/ArrayList
            // allocations inside Recorder never pollute ThreadMXBean bytes).
            val rawBytes: Long
            run {
                var shown by signal(false)
                headless(widthDp = widthDp, heightDp = heightDp, density = density) {
                        Box(Modifier.fillMaxSize()) {
                            if (shown) content()
                        }
                    }
                    .use { app ->
                        app.settle()
                        val before = allocatedBytes()
                        shown = true
                        app.frame(dtMillis = 0L)
                        rawBytes = allocatedBytes() - before
                        verifyMounted(app)
                    }
            }

            // Pass 2: identical mount with MountProbe + SignalInspector attached for exact counts.
            val rec = Recorder()
            val swDraw: Int
            val liveOwnersByKind = HashMap<String, Int>()
            var activeSubs = 0
            val hwDraw: Int
            val hwLayers: Int
            val hwChunks: Int
            val hwRoot: Int
            run {
                var shown by signal(false)
                headless(widthDp = widthDp, heightDp = heightDp, density = density) {
                        Box(Modifier.fillMaxSize()) {
                            if (shown) content()
                        }
                    }
                    .use { app ->
                        app.settle()
                        activeMountProbe = rec
                        installSignalInspector(rec)
                        try {
                            shown = true
                            app.frame(dtMillis = 0L)
                        } finally {
                            uninstallSignalInspector()
                            activeMountProbe = null
                        }
                        swDraw = rec.drawSelfCalls
                        // Inspect live owners and active subscriptions BEFORE app.close() disposes them.
                        for (owner in rec.createdOwners) {
                            if (!owner.isDisposed) {
                                val k = nodeKindOf(owner)
                                liveOwnersByKind[k] = (liveOwnersByKind[k] ?: 0) + 1
                                activeSubs += dependenciesOf(owner).size
                            }
                        }

                        // Also measure hardware display-list recording on the first HW draw.
                        val hwRec = Recorder()
                        activeMountProbe = hwRec
                        try {
                            app.drawHardwareOnce()
                        } finally {
                            activeMountProbe = null
                        }
                        hwDraw = hwRec.drawSelfCalls
                        hwLayers = hwRec.layersRecorded
                        hwChunks = hwRec.chunksRecorded
                        hwRoot = hwRec.rootRecorded
                    }
            }

            return buildSnapshot(
                name = name,
                rawBytes = rawBytes,
                baseline = baseline,
                rec = rec,
                liveOwnersByKind = liveOwnersByKind,
                activeSubs = activeSubs,
                swDraw = swDraw,
                hwDraw = hwDraw,
                hwLayers = hwLayers,
                hwChunks = hwChunks,
                hwRoot = hwRoot,
            )
        } finally {
            ParallelShaper.workers = savedWorkers
        }
    }

    private fun buildSnapshot(
        name: String,
        rawBytes: Long,
        baseline: Long,
        rec: Recorder,
        liveOwnersByKind: Map<String, Int>,
        activeSubs: Int,
        swDraw: Int,
        hwDraw: Int,
        hwLayers: Int,
        hwChunks: Int,
        hwRoot: Int,
    ): MountSnapshot {
        var multiMeasured = 0
        var maxMeasures = 0
        for (count in rec.measuresPerNode.values) {
            if (count > 1) multiMeasured++
            if (count > maxMeasures) maxMeasures = count
        }
        return MountSnapshot(
            name = name,
            netBytes = (rawBytes - baseline).coerceAtLeast(0L),
            rawBytes = rawBytes,
            baselineBytes = baseline,
            nodesCreated = rec.nodesCreated,
            textNodesCreated = rec.textNodesCreated,
            nodeExtAllocated = rec.nodeExtAllocated,
            layoutChainPromoted = rec.layoutChainPromoted,
            measureEntered = rec.measureEntered,
            measureExecuted = rec.measureExecuted,
            nodesMeasuredMoreThanOnce = multiMeasured,
            maxMeasuresPerNode = maxMeasures,
            intrinsicQueries = rec.intrinsicQueries,
            placeExecuted = rec.placeExecuted,
            textShaped = rec.textShaped,
            textBoringChecks = rec.textBoringChecks,
            textBoringBuilt = rec.textBoringBuilt,
            textStaticBuilt = rec.textStaticBuilt,
            textDesiredWidth = rec.textDesiredWidth,
            ownersCreated = rec.createdOwners.size,
            ownersDisposed = rec.ownersDisposed,
            ownersByKind = rec.ownersByKind,
            liveOwnersByKind = liveOwnersByKind,
            signalsCreated = rec.signalsCreated,
            signalsByKind = rec.signalsByKind,
            signalWrites = rec.signalWrites,
            activeSubscriptions = activeSubs,
            modifiersAllocated = rec.modifiersAllocated,
            modifiersByType = rec.modifiersByType,
            swDrawSelfCalls = swDraw,
            hwDrawSelfCalls = hwDraw,
            hwLayersRecorded = hwLayers,
            hwChunksRecorded = hwChunks,
            hwRootRecorded = hwRoot,
        )
    }

    @Ui
    private fun ScenarioAContent(rows: Int = 100) {
        VerticalScroll(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth()) {
                for (i in 0 until rows) {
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
                            Icon(
                                favoriteIcon,
                                size = 24.dp,
                                contentDescription = "Like",
                            )
                        }
                    }
                }
            }
        }
    }

    @Ui
    private fun ScenarioBContent(cards: List<CardItem>) {
        LazyVerticalGrid(
            items = cards,
            columns = 2,
            key = { it.id },
            modifier = Modifier.fillMaxSize().padding(all = 12.dp),
            horizontalSpacing = 12.dp,
            verticalSpacing = 12.dp,
        ) { card ->
            Column(
                Modifier.fillMaxWidth()
                    .shadow(4.dp, RoundedCornerShape(14.dp))
                    .background(0xFFF4EBF4.toInt(), RoundedCornerShape(14.dp))
                    .clickable {}
            ) {
                Box(
                    Modifier.fillMaxWidth().padding(top = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(80.dp)
                            .background(0xFFE0E0E0.toInt(), RoundedCornerShape(12.dp))
                    )
                }
                Text(
                    card.name,
                    style = cardNameStyle,
                    modifier = Modifier.fillMaxWidth().padding(all = 8.dp),
                )
            }
        }
    }

    @Ui
    private fun ScenarioCContent(rows: List<ListRowItem>) {
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            items(rows, key = { it.id }) { row ->
                Row(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(0xFFF7F7FA.toInt(), RoundedCornerShape(12.dp))
                        .clickable {}
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .semantics(mergeDescendants = true) { contentDescription = row.title },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(row.title, style = titleStyle, modifier = Modifier.weight(1f))
                    Text(row.subtitle, style = subtitleStyle)
                }
            }
        }
    }

    @Test
    fun probeAllMountScenarios() {
        val snapA =
            measureToggleScenario(
                name = "A_ScrollColumn100Rows",
                widthDp = 360,
                heightDp = 640,
                verifyMounted = { app ->
                    assertTrue(app.findOrNull("Item 0") != null)
                    assertTrue(app.findOrNull("Item 99") != null)
                },
            ) {
                ScenarioAContent(100)
            }
        println(snapA.report())

        val cards = List(20) { CardItem(it, "Pokemon #${it + 1}") }
        val snapB =
            measureToggleScenario(
                name = "B_LazyVerticalGrid20Cards",
                widthDp = 411,
                heightDp = 1600,
                verifyMounted = { app ->
                    assertTrue(app.findOrNull("Pokemon #1") != null)
                    assertTrue(app.findOrNull("Pokemon #20") != null)
                },
            ) {
                ScenarioBContent(cards)
            }
        println(snapB.report())

        val listRows = List(30) { ListRowItem(it, "Row title $it", "Meta $it") }
        val snapC =
            measureToggleScenario(
                name = "C_LazyColumn30Rows",
                widthDp = 360,
                heightDp = 2000,
                verifyMounted = { app ->
                    assertTrue(app.findOrNull("Row title 0") != null)
                    assertTrue(app.findOrNull("Row title 29") != null)
                },
            ) {
                ScenarioCContent(listRows)
            }
        println(snapC.report())

        // Scenario D: one push of a new screen through NavHost with default SlideNavTransition.
        val snapD = measureNavHostPushScenario()
        println(snapD.report())

        // Basic sanity assertions so the probe actually exercised all scenarios.
        assertTrue(snapA.nodesCreated >= 700, "Scenario A should mount ~700+ nodes")
        assertEquals(20, snapB.textNodesCreated, "Scenario B should mount all 20 card names")
        assertEquals(60, snapC.textNodesCreated, "Scenario C should mount all 30 rows x 2 texts")
        assertTrue(snapD.nodesCreated >= 700, "Scenario D should mount the pushed 100-row screen")
    }

    private fun measureNavHostPushScenario(): MountSnapshot {
        val savedWorkers = ParallelShaper.workers
        ParallelShaper.workers = 0
        try {
            // Warm up NavHost + SlideNavTransition + detail screen.
            run {
                val stack = BackStack<ProbeRoute>(ProbeRoute.Home)
                headless(widthDp = 360, heightDp = 640, density = 2f) {
                        Box(Modifier.fillMaxSize()) {
                            NavHost(stack) { route ->
                                when (route) {
                                    ProbeRoute.Home ->
                                        Box(Modifier.fillMaxSize()) {
                                            Text("Home", style = titleStyle)
                                        }
                                    is ProbeRoute.Detail -> ScenarioAContent(100)
                                }
                            }
                        }
                    }
                    .use { app ->
                        app.settle()
                        stack.push(ProbeRoute.Detail(0))
                        app.frame(dtMillis = 0L)
                        app.drawHardwareOnce()
                        app.settle()
                    }
            }

            val baseline = measureToggleBaseline(widthDp = 360, heightDp = 640, density = 2f)

            // Pass 1: allocation bytes for one push + first frame.
            val rawBytes: Long
            run {
                val stack = BackStack<ProbeRoute>(ProbeRoute.Home)
                headless(widthDp = 360, heightDp = 640, density = 2f) {
                        Box(Modifier.fillMaxSize()) {
                            NavHost(stack) { route ->
                                when (route) {
                                    ProbeRoute.Home ->
                                        Box(Modifier.fillMaxSize()) {
                                            Text("Home", style = titleStyle)
                                        }
                                    is ProbeRoute.Detail -> ScenarioAContent(100)
                                }
                            }
                        }
                    }
                    .use { app ->
                        app.settle()
                        val before = allocatedBytes()
                        stack.push(ProbeRoute.Detail(1))
                        app.frame(dtMillis = 0L)
                        rawBytes = allocatedBytes() - before
                        assertTrue(app.findOrNull("Item 0") != null)
                    }
            }

            // Pass 2: exact counters on software push frame.
            val rec = Recorder()
            val swDraw: Int
            val liveOwnersByKind = HashMap<String, Int>()
            var activeSubs = 0
            run {
                val stack = BackStack<ProbeRoute>(ProbeRoute.Home)
                headless(widthDp = 360, heightDp = 640, density = 2f) {
                        Box(Modifier.fillMaxSize()) {
                            NavHost(stack) { route ->
                                when (route) {
                                    ProbeRoute.Home ->
                                        Box(Modifier.fillMaxSize()) {
                                            Text("Home", style = titleStyle)
                                        }
                                    is ProbeRoute.Detail -> ScenarioAContent(100)
                                }
                            }
                        }
                    }
                    .use { app ->
                        app.settle()
                        activeMountProbe = rec
                        installSignalInspector(rec)
                        try {
                            stack.push(ProbeRoute.Detail(1))
                            app.frame(dtMillis = 0L)
                        } finally {
                            uninstallSignalInspector()
                            activeMountProbe = null
                        }
                        swDraw = rec.drawSelfCalls
                        for (owner in rec.createdOwners) {
                            if (!owner.isDisposed) {
                                val k = nodeKindOf(owner)
                                liveOwnersByKind[k] = (liveOwnersByKind[k] ?: 0) + 1
                                activeSubs += dependenciesOf(owner).size
                            }
                        }
                    }
            }

            // Pass 3: hardware display-list recordings on a fresh HW-drawn push (Home already
            // recorded on hardware, then push Detail -> layout -> first hardware draw).
            val hwRec = Recorder()
            run {
                val stack = BackStack<ProbeRoute>(ProbeRoute.Home)
                headless(widthDp = 360, heightDp = 640, density = 2f) {
                        Box(Modifier.fillMaxSize()) {
                            NavHost(stack) { route ->
                                when (route) {
                                    ProbeRoute.Home ->
                                        Box(Modifier.fillMaxSize()) {
                                            Text("Home", style = titleStyle)
                                        }
                                    is ProbeRoute.Detail -> ScenarioAContent(100)
                                }
                            }
                        }
                    }
                    .use { app ->
                        app.settle()
                        app.drawHardwareOnce()
                        stack.push(ProbeRoute.Detail(1))
                        // Flush & measure/layout without software draw first, then record HW frame.
                        crow.signals.flush()
                        app.host.measure(
                            android.view.View.MeasureSpec.makeMeasureSpec(
                                app.widthPx,
                                android.view.View.MeasureSpec.EXACTLY,
                            ),
                            android.view.View.MeasureSpec.makeMeasureSpec(
                                app.heightPx,
                                android.view.View.MeasureSpec.EXACTLY,
                            ),
                        )
                        app.host.layout(0, 0, app.widthPx, app.heightPx)
                        activeMountProbe = hwRec
                        try {
                            app.drawHardwareOnce()
                        } finally {
                            activeMountProbe = null
                        }
                    }
            }

            return buildSnapshot(
                name = "D_NavHostPush100Rows",
                rawBytes = rawBytes,
                baseline = baseline,
                rec = rec,
                liveOwnersByKind = liveOwnersByKind,
                activeSubs = activeSubs,
                swDraw = swDraw,
                hwDraw = hwRec.drawSelfCalls,
                hwLayers = hwRec.layersRecorded,
                hwChunks = hwRec.chunksRecorded,
                hwRoot = hwRec.rootRecorded,
            )
        } finally {
            ParallelShaper.workers = savedWorkers
        }
    }
}
