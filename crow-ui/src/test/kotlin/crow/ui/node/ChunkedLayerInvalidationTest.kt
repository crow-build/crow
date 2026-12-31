package crow.ui.node

import android.graphics.RenderNode
import crow.runtime.BackStack
import crow.runtime.NavHost
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.width
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A column with more than [LNode.CHUNK_SIZE] children records them in chunks, and when it is also a
 * layer, re-recording the layer replays every clean chunk unchanged. A child that moves or redraws
 * must mark its own chunk dirty as well as the layer, or it stays where and as it was first drawn:
 * Raven's RTL tab pill, whose x follows its animated width, stayed at its first, zero-width x.
 *
 * Headless frames draw to a software bitmap, which bypasses layers and chunks, so the draw blocks
 * here only count what the hardware recordings ([drawHardware]) record.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChunkedLayerInvalidationTest {

    private fun HeadlessApp.drawHardware() {
        val rn = RenderNode("chunked-layer-test-hw")
        rn.setPosition(0, 0, widthPx, heightPx)
        val c = rn.beginRecording()
        try {
            host.draw(c)
        } finally {
            rn.endRecording()
        }
    }

    @Test
    fun aChildMovedInsideAChunkedLayerIsRecordedAgain() {
        var width by signal(10)
        var holderDraws = 0
        headless(widthDp = 200, heightDp = 400, density = 1f) {
                Column(Modifier.fillMaxWidth().graphicsLayer { alpha = 0.99f }) {
                    repeat(40) { i ->
                        if (i == 35) {
                            // Like the tab pill: an end-aligned layer whose x follows its width.
                            Box(
                                Modifier.fillMaxWidth().height(4.dp).drawBehind { if (canvas.isHardwareAccelerated) holderDraws++ },
                                contentAlignment = Alignment.TopEnd,
                            ) {
                                Box(
                                    Modifier.width { width.dp }
                                        .height(4.dp)
                                        .graphicsLayer { alpha = 0.99f }
                                )
                            }
                        } else {
                            Box(Modifier.size(4.dp))
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                app.drawHardware()
                val column = app.root.child(0)
                val mover = column.child(35).child(0)
                assertTrue(column.extOrNull?.layer != null, "the column draws through a layer")
                assertTrue(column.extOrNull?.chunkDirty != null, "the column draws its children in chunks")
                assertTrue(mover.extOrNull?.layer != null, "the mover draws through its own layer")
                assertEquals(190, mover.x)
                val before = holderDraws

                width = 60
                app.settle()
                app.drawHardware()

                assertEquals(140, mover.x)
                assertTrue(
                    holderDraws > before,
                    "the chunk holding the moved child must be recorded again",
                )
            }
    }

    @Test
    fun aChildRedrawnInsideAChunkedLayerIsRecordedAgain() {
        var color by signal(0xFF000000.toInt())
        var drawnColor = 0
        headless(widthDp = 200, heightDp = 400, density = 1f) {
                Column(Modifier.fillMaxWidth().graphicsLayer { alpha = 0.99f }) {
                    repeat(40) { i ->
                        if (i == 35) {
                            Box(Modifier.size(4.dp).drawBehind { if (canvas.isHardwareAccelerated) drawnColor = color })
                        } else {
                            Box(Modifier.size(4.dp))
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                app.drawHardware()
                val column = app.root.child(0)
                assertTrue(column.extOrNull?.layer != null, "the column draws through a layer")
                assertTrue(column.extOrNull?.chunkDirty != null, "the column draws its children in chunks")
                assertEquals(0xFF000000.toInt(), drawnColor)

                color = 0xFFFF0000.toInt()
                app.settle()
                app.drawHardware()

                assertEquals(
                    0xFFFF0000.toInt(),
                    drawnColor,
                    "the chunk holding the redrawn child must be recorded again",
                )
            }
    }

    /**
     * The chunked column isn't always the layer: a settings card with more than
     * [LNode.CHUNK_SIZE] rows sits inside a pushed screen's layer. The layer replays its recording,
     * and the chunk in it, until it is marked dirty too: Raven's permission switches kept a grey
     * track after they turned on.
     */
    @Test
    fun aChildRedrawnInAChunkedColumnInsideALayerIsRecordedAgain() {
        var color by signal(0xFF000000.toInt())
        var drawnColor = 0
        headless(widthDp = 200, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = 0.99f }) {
                    Column(Modifier.fillMaxWidth()) {
                        repeat(40) { i ->
                            if (i == 35) {
                                Box(Modifier.size(4.dp).drawBehind { if (canvas.isHardwareAccelerated) drawnColor = color })
                            } else {
                                Box(Modifier.size(4.dp))
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                app.drawHardware()
                val screen = app.root.child(0)
                val column = screen.child(0)
                assertTrue(screen.extOrNull?.layer != null, "the screen draws through a layer")
                assertEquals(null, column.extOrNull?.layer, "the column has no layer of its own")
                assertTrue(column.extOrNull?.chunkDirty != null, "the column draws its children in chunks")

                color = 0xFFFF0000.toInt()
                app.settle()
                app.drawHardware()

                assertEquals(0xFFFF0000.toInt(), drawnColor, "the layer must replay the re-recorded chunk")
            }
    }

    /** A chunk replays the chunks nested in it, so all of them are dirty when one is. */
    @Test
    fun aChildRedrawnInAChunkNestedInAChunkIsRecordedAgain() {
        var color by signal(0xFF000000.toInt())
        var drawnColor = 0
        headless(widthDp = 200, heightDp = 800, density = 1f) {
                Column(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth()) {
                        repeat(40) { i ->
                            if (i == 35) {
                                Box(Modifier.size(4.dp).drawBehind { if (canvas.isHardwareAccelerated) drawnColor = color })
                            } else {
                                Box(Modifier.size(4.dp))
                            }
                        }
                    }
                    repeat(40) { Box(Modifier.size(4.dp)) }
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                app.drawHardware()
                val outer = app.root.child(0)
                assertTrue(outer.extOrNull?.chunkDirty != null, "the outer column draws in chunks")
                assertTrue(outer.child(0).extOrNull?.chunkDirty != null, "the inner column draws in chunks")

                color = 0xFFFF0000.toInt()
                app.settle()
                app.drawHardware()

                assertEquals(0xFFFF0000.toInt(), drawnColor, "the outer chunk must replay the re-recorded inner one")
            }
    }

    @Test
    fun verticalScrollDefersOffscreenChunksUntilScrolledIntoView() {
        var row0HwDraws = 0
        var row80HwDraws = 0
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxWidth()) {
                        repeat(100) { i ->
                            Box(
                                Modifier.fillMaxWidth().height(40.dp).drawBehind {
                                    if (canvas.isHardwareAccelerated) {
                                        if (i == 0) row0HwDraws++
                                        if (i == 80) row80HwDraws++
                                    }
                                }
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                assertEquals(1, row0HwDraws, "visible chunk 0 must be recorded on first HW draw")
                assertEquals(
                    0,
                    row80HwDraws,
                    "off-screen chunk 2 must not be recorded before scrolling into view",
                )

                val scroll = app.root.child(0)
                scroll.scrollY = 80 * 40
                app.drawHardware()

                assertEquals(1, row0HwDraws, "chunk 0 stays recorded once")
                assertEquals(
                    1,
                    row80HwDraws,
                    "scrolling row 80 into view must record its chunk on demand",
                )
            }
    }

    @Test
    fun verticalScrollWithDirectChildrenDefersOffscreenChunksAndUpdatesDirtyChunk() {
        var row0HwDraws = 0
        var row45HwDraws = 0
        var accent by signal(0xFF000000.toInt())
        var lastRow45Color = 0
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    repeat(60) { i ->
                        Box(
                            Modifier.fillMaxWidth().height(40.dp).drawBehind {
                                if (canvas.isHardwareAccelerated) {
                                    if (i == 0) row0HwDraws++
                                    if (i == 45) {
                                        row45HwDraws++
                                        lastRow45Color = accent
                                    }
                                }
                            }
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                assertEquals(1, row0HwDraws, "visible chunk 0 must be recorded on mount")
                assertEquals(
                    0,
                    row45HwDraws,
                    "off-screen direct-child chunk 1 must stay unrecorded on mount",
                )

                val scroll = app.root.child(0)
                assertTrue(
                    scroll.extOrNull?.chunkDirty != null,
                    "VerticalScroll with >32 direct children must record in chunks",
                )

                scroll.scrollY = 45 * 40
                app.drawHardware()
                assertEquals(1, row0HwDraws, "chunk 0 must stay recorded once while scrolling")
                assertEquals(1, row45HwDraws, "scrolling row 45 into view records chunk 1 once")
                assertEquals(0xFF000000.toInt(), lastRow45Color)

                // Invalidating a child inside chunk 1 re-records chunk 1 without re-recording chunk 0.
                accent = 0xFFFF0000.toInt()
                app.settle()
                app.drawHardware()
                assertEquals(1, row0HwDraws, "clean chunk 0 must not re-record")
                assertEquals(2, row45HwDraws, "dirty chunk 1 must re-record on child draw change")
                assertEquals(0xFFFF0000.toInt(), lastRow45Color)
            }
    }

    @Test
    fun navHostContainerBoxDoesNotPromoteToRedundantHardwareLayerAcrossPushes() {
        val stack = BackStack("home")
        headless(widthDp = 360, heightDp = 640, density = 2f) {
                Box(Modifier.fillMaxSize()) {
                    NavHost(stack) { route ->
                        Box(Modifier.fillMaxSize()) { Text(route) }
                    }
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val container = app.root.child(0)

                // Push multiple screens (exceeding PROMOTE_AFTER = 3); the bare NavHost wrapper Box
                // must never allocate its own redundant RenderNode layer.
                for (i in 1..4) {
                    stack.push("detail-$i")
                    app.frame(dtMillis = 0L)
                    app.drawHardware()
                    app.settle()
                }
                assertEquals(
                    null,
                    container.extOrNull?.layer,
                    "bare NavHost wrapper Box must not wrap promoted screen layers in an extra layer",
                )
            }
    }

    @Test
    fun anchorInsertionsAndRemovalsDoNotTriggerLayerPromotion() {
        headless(widthDp = 360, heightDp = 640, density = 1f) {
                Box(Modifier.fillMaxSize()) { Text("plain") }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val container = app.root.child(0)
                val endAnchor = LNode(LNode.BOX).apply { isAnchor = true }
                container.append(endAnchor)
                // Insert and remove invisible region anchors (more than PROMOTE_AFTER): must not
                // count as visible structure changes or promote the container to an HW layer.
                repeat(4) {
                    val a = LNode(LNode.BOX).apply { isAnchor = true }
                    container.insertBefore(a, endAnchor)
                    container.remove(a)
                }
                app.drawHardware()
                assertEquals(
                    null,
                    container.extOrNull?.layer,
                    "invisible anchor insertBefore/remove must not promote container to an HW layer",
                )
            }
    }
}
