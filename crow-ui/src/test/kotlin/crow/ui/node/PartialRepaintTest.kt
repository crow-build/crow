package crow.ui.node

import android.graphics.Bitmap.Config.ARGB_8888
import android.graphics.RenderNode
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.CircularProgress
import crow.ui.Modifier
import crow.ui.RectangleShape
import crow.ui.Text
import crow.ui.TextField
import crow.ui.background
import crow.ui.clip
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.drawWithContent
import crow.ui.graphicsLayer
import crow.ui.padding
import crow.ui.size
import crow.ui.sp
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowLooper

/**
 * Android repaints the bounds of a RenderNode that changed, or the whole window if it isn't clipped
 * to them. So a layer's bounds have to hold everything it draws (too small cuts the picture), and
 * it has to be clipped whenever they do (or a switch repaints the screen). What ends up on the
 * display is checked on a device: benchmarks/glass-lab/stale.sh.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PartialRepaintTest {

    private fun HeadlessApp.drawHardware() {
        val rn = RenderNode("partial-repaint-test")
        rn.setPosition(0, 0, widthPx, heightPx)
        val c = rn.beginRecording()
        try {
            host.draw(c)
        } finally {
            rn.endRecording()
        }
    }

    /**
     * Draws twice, recording [node]'s layer again in between: the second has room for its reach.
     */
    private fun HeadlessApp.drawSettled(node: LNode) {
        settle()
        drawHardware()
        node.invalidateDraw()
        drawHardware()
    }

    private val LNode.renderNode: RenderNode
        get() = checkNotNull(extOrNull?.layer) { "the node draws through a layer" }

    /** The layer's bounds around its node's box: left, top, right, bottom. */
    private fun LNode.room(): List<Int> {
        val l = renderNode
        return listOf(-l.left, -l.top, l.right - measuredWidth, l.bottom - measuredHeight)
    }

    private val moved = Modifier.graphicsLayer { alpha = 0.99f }

    @Test
    fun aLayerThatDrawsInsideItsBoxIsClippedToIt() {
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(moved.size(50.dp).background(0xFFFF0000.toInt()))
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val n = app.root.child(0)
                assertTrue(n.renderNode.clipToBounds)
                assertEquals(listOf(0, 0, 0, 0), n.room())
            }
    }

    @Test
    fun aDrawingPastTheBoxGetsRoomBeforeTheLayerIsClipped() {
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(moved.size(50.dp).drawBehind { drawRect(0xFF00FF00.toInt(), -20f, 0f, 90f) })
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val n = app.root.child(0)
                assertFalse(n.renderNode.clipToBounds, "its first recording had no room")
                n.invalidateDraw()
                app.drawHardware()
                assertTrue(n.renderNode.clipToBounds)
                val (l, t, r, b) = n.room()
                assertTrue(l in 20..32, "room on the left: $l")
                assertTrue(r in 40..52, "room on the right: $r")
                assertTrue(t <= 8 && b <= 8, "little above and below: $t, $b")
            }
    }

    @Test
    fun aLayerThatMovesIsRecordedAgainToBeClipped() {
        var x by signal(0f)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(
                    Modifier.graphicsLayer { translationX = x }
                        .size(50.dp)
                        .drawBehind {
                            drawCircle(0xFF00FF00.toInt(), radius = 40f)
                        }
                )
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val n = app.root.child(0)
                assertFalse(n.renderNode.clipToBounds)
                x = 10f
                flush()
                app.drawHardware()
                assertTrue(n.renderNode.clipToBounds)
                assertEquals(10f, n.renderNode.translationX)
                // The pivot stays at the node's center, wherever the layer's origin went.
                assertEquals(25f - n.renderNode.left, n.renderNode.pivotX)
                assertEquals(25f - n.renderNode.top, n.renderNode.pivotY)
            }
    }

    @Test
    fun theAppsOwnCallsOnTheCanvasLeaveTheLayerUnclipped() {
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(moved.size(50.dp).drawBehind { canvas.drawColor(0) })
                Box(moved.size(50.dp).clip(RectangleShape).drawBehind { canvas.drawColor(0) })
            }
            .use { app ->
                app.drawSettled(app.root.child(0))
                assertFalse(app.root.child(0).renderNode.clipToBounds)
                assertTrue(app.root.child(1).renderNode.clipToBounds, "a clip bounds anything")
            }
    }

    @Test
    fun aClipWithoutABackgroundHoldsTheDrawingAfterIt() {
        val red = 0xFFFF0000.toInt()
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(
                    Modifier.size(50.dp).clip(RectangleShape).drawBehind {
                        drawRect(red, 0f, 0f, 90f)
                    }
                )
            }
            .use { app ->
                app.settle()
                val picture = android.graphics.Bitmap.createBitmap(200, 200, ARGB_8888)
                app.host.draw(android.graphics.Canvas(picture))
                assertEquals(red, picture.getPixel(40, 20))
                assertTrue(picture.getPixel(70, 20) != red, "drawn outside the clip")
            }
    }

    @Test
    fun aTransformAroundTheContentCounts() {
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(
                    moved.size(50.dp).drawWithContent {
                        scale(3f) { this@drawWithContent.drawContent() }
                    }
                ) {
                    Box(Modifier.size(50.dp).background(0xFFFF0000.toInt()))
                }
            }
            .use { app ->
                val n = app.root.child(0)
                app.drawSettled(n)
                assertTrue(n.renderNode.clipToBounds)
                for (side in n.room()) assertTrue(side >= 50, "three times as large: ${n.room()}")
            }
    }

    @Test
    fun textHasRoomForItsInk() {
        headless(widthDp = 400, heightDp = 200, density = 1f) {
                Text("fjord", modifier = moved, fontSize = 40.sp)
                Text("Z" + "\u0300".repeat(12), modifier = moved, fontSize = 40.sp)
            }
            .use { app ->
                val n = app.root.child(0)
                app.drawSettled(n)
                app.root.child(1).invalidateDraw()
                app.drawHardware()
                assertTrue(n.renderNode.clipToBounds)
                for (side in n.room()) assertTrue(side >= 40, "an em around it: ${n.room()}")
                assertFalse(app.root.child(1).renderNode.clipToBounds, "piled marks go anywhere")
            }
    }

    @Test
    fun aChildThatLeavesTakesTheClipsAroundItOff() {
        var x by signal(0f)
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(moved.size(200.dp)) {
                    Box(moved.size(100.dp)) {
                        Box(
                            Modifier.graphicsLayer { translationX = x }
                                .size(50.dp)
                                .background(0xFFFF0000.toInt())
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val outer = app.root.child(0)
                val inner = outer.child(0)
                val child = inner.child(0)
                x = 30f
                flush()
                assertTrue(outer.renderNode.clipToBounds && inner.renderNode.clipToBounds)
                x = 80f
                flush()
                assertFalse(inner.renderNode.clipToBounds, "the child is half outside")
                assertFalse(outer.renderNode.clipToBounds, "what draws an unclipped layer is too")
                assertTrue(child.renderNode.clipToBounds, "the child itself draws in its box")
                x = 20f
                flush()
                assertTrue(outer.renderNode.clipToBounds && inner.renderNode.clipToBounds, "back")
                x = 80f
                flush()
                app.drawHardware()
                assertTrue(outer.renderNode.clipToBounds && inner.renderNode.clipToBounds)
                assertTrue(
                    inner.room()[2] in 30..56,
                    "room for it, and ahead of it: ${inner.room()}",
                )
                x = 40f
                flush()
                app.drawHardware()
                x = 10_000f
                flush()
                app.drawHardware()
                assertFalse(inner.renderNode.clipToBounds, "too far to follow")
                assertFalse(outer.renderNode.clipToBounds, "what draws an unclipped layer is too")
            }
    }

    @Test
    fun whatMovesBesideALayerShortOfRoomGetsItRoom() {
        var x by signal(0f)
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(moved.size(100.dp)) {
                    Box(moved.size(50.dp).drawBehind { drawCircle(0xFF00FF00.toInt(), 40f) })
                    Box(Modifier.graphicsLayer { translationX = x }.size(20.dp))
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val outer = app.root.child(0)
                val glow = outer.child(0)
                assertFalse(outer.renderNode.clipToBounds || glow.renderNode.clipToBounds)
                app.drawHardware()
                assertFalse(glow.renderNode.clipToBounds, "nothing moves: not worth recording")
                x = 5f
                flush()
                app.drawHardware()
                assertTrue(glow.renderNode.clipToBounds)
                assertTrue(outer.renderNode.clipToBounds, "in the very same frame")
            }
    }

    @Test
    fun aChildInsideAClipNeverTakesItOff() {
        var x by signal(0f)
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(moved.size(100.dp).clip(RectangleShape)) {
                    Box(
                        Modifier.graphicsLayer { translationX = x }
                            .size(50.dp)
                            .background(0xFFFF0000.toInt())
                    )
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                x = 300f
                flush()
                app.drawHardware()
                assertTrue(app.root.child(0).renderNode.clipToBounds)
                assertEquals(listOf(0, 0, 0, 0), app.root.child(0).room())
            }
    }

    @Test
    fun aShadowOrAnEffectIsNotClipped() {
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(Modifier.size(50.dp).background(0xFFFF0000.toInt()))
            }
            .use { app ->
                val n = app.root.child(0)
                n.setLayerProperties(alpha = 0.9f)
                app.settle()
                app.drawHardware()
                assertTrue(n.renderNode.clipToBounds)
                n.setLayerBlur(8f)
                assertFalse(n.renderNode.clipToBounds)
                n.setLayerBlur(0f)
                assertTrue(n.renderNode.clipToBounds)
                n.setElevation(6f)
                app.drawHardware()
                assertFalse(n.renderNode.clipToBounds, "the platform's shadow is around it")
                n.setElevation(0f)
                app.drawHardware()
                assertTrue(n.renderNode.clipToBounds)
                n.setLayerProperties(alpha = 0.9f, shadowElevation = 6f)
                assertFalse(n.renderNode.clipToBounds)
            }
    }

    @Test
    fun theLayerAroundABlurOrAShadowHasRoomForIt() {
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(moved.size(200.dp)) {
                    Box(moved.size(100.dp).background(0xFFFF0000.toInt()))
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val outer = app.root.child(0)
                val inner = outer.child(0)
                assertTrue(outer.renderNode.clipToBounds)
                inner.setLayerBlur(10f)
                assertFalse(outer.renderNode.clipToBounds, "the blur leaves the outer layer")
                app.drawSettled(outer)
                assertTrue(outer.renderNode.clipToBounds)
                assertTrue(outer.room()[0] >= 18, "three sigmas of it: ${outer.room()}")
                inner.setLayerBlur(0f)
                inner.setLayerProperties(alpha = 0.9f, shadowElevation = 10f)
                assertFalse(outer.renderNode.clipToBounds, "the shadow reaches further")
                app.drawSettled(outer)
                assertTrue(outer.renderNode.clipToBounds)
                // The light's radius over its height, and how far it is moved across the window.
                assertTrue(outer.room()[0] >= 10 * (800 + 400) / 500, "${outer.room()}")
                assertFalse(inner.renderNode.clipToBounds)
            }
    }

    @Test
    fun aLayerAsLargeAsTheScreenIsNotClipped() {
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(moved.size(390.dp).background(0xFFFF0000.toInt()))
                Box(moved.size(200.dp).background(0xFFFF0000.toInt()))
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                assertFalse(app.root.child(0).renderNode.clipToBounds)
                assertTrue(app.root.child(1).renderNode.clipToBounds)
            }
    }

    @Test
    fun aBlurredLayerKeepsToItsBox() {
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(moved.size(100.dp).drawBehind { drawCircle(0xFF00FF00.toInt(), 80f) })
            }
            .use { app ->
                val n = app.root.child(0)
                app.drawSettled(n)
                assertTrue(n.room()[0] >= 30, "${n.room()}")
                n.setLayerBlur(10f)
                app.drawHardware()
                // A blur repeats the pixels at the layer's edge: with room, other ones.
                assertEquals(listOf(0, 0, 0, 0), n.room())
                n.setLayerBlur(0f)
                assertFalse(n.renderNode.clipToBounds, "its circle would be cut")
                app.drawHardware()
                assertTrue(n.room()[0] >= 30 && n.renderNode.clipToBounds, "${n.room()}")
            }
    }

    @Test
    fun aChangeUnderABlurRepaintsAllOfTheBlur() {
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(moved.size(200.dp)) {
                    Box(moved.size(100.dp).background(0xFFFF0000.toInt()))
                }
            }
            .use { app ->
                app.settle()
                app.drawHardware()
                val outer = app.root.child(0)
                val inner = outer.child(0)
                // What counts as a change to Android, and is not seen: see touchLayer.
                fun mark() = outer.renderNode.ambientShadowColor
                val before = mark()
                inner.setLayerProperties(alpha = 0.5f)
                assertEquals(before, mark(), "no blur, nothing more to repaint")
                outer.setLayerBlur(10f)
                inner.setLayerProperties(alpha = 0.6f)
                assertTrue(before != mark(), "the blurred layer is repainted with its child")
                val moved = mark()
                inner.invalidateDraw()
                assertTrue(moved != mark())
            }
    }

    @Test
    fun aSpinnerRecordsOnlyItself() {
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(Modifier.size(300.dp)) { CircularProgress() }
            }
            .use { app ->
                app.attach()
                app.drawHardware()
                val recorded = recordings {
                    idle(32) // its next frame is due
                    app.drawHardware()
                }
                assertEquals(listOf("SpinnerNode"), recorded)
                assertTrue(app.hasPendingWork(), "and it goes on")
            }
    }

    @Test
    fun aBlinkingCaretRecordsOnlyItsField() {
        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(Modifier.size(300.dp)) { TextField(crow.runtime.TextState("abc")) }
            }
            .use { app ->
                app.attach()
                val field = app.root.child(0).child(0) as TextFieldNode
                app.host.focus.requestFocus(field)
                idle(32)
                app.drawHardware()
                app.drawHardware()
                val before = recordings { app.drawHardware() }
                assertEquals(emptyList(), before, "nothing until it blinks")
                val recorded = recordings {
                    idle(520)
                    app.drawHardware()
                }
                assertEquals(listOf("TextFieldNode"), recorded.distinct())
            }
    }

    /** Puts the host in a window: a view without one keeps what it posts to itself. */
    private fun HeadlessApp.attach() {
        frame()
        // Or frames follow each other at once, and a spinner never lets the looper go idle.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        Robolectric.setupActivity(android.app.Activity::class.java).setContentView(host)
        idle(32)
    }

    private fun idle(millis: Long) = ShadowLooper.idleMainLooper(millis, TimeUnit.MILLISECONDS)

    /** The layers [block] records, by their node's type; "root" for the tree's own. */
    private fun recordings(block: () -> Unit): List<String> {
        val recorded = ArrayList<String>()
        val previous = activeMountProbe
        activeMountProbe =
            object : MountProbe {
                override fun onLayerRecorded(node: LNode) {
                    recorded += node.javaClass.simpleName
                }

                override fun onRootLayerRecorded() {
                    recorded += "root"
                }
            }
        try {
            block()
        } finally {
            activeMountProbe = previous
        }
        return recorded
    }

    /**
     * Whatever moves, a clipped layer's bounds hold all that is drawn in it: random trees of boxes
     * that draw past themselves, moved, scaled and turned at random, checked after every step
     * against an independent walk of the tree.
     */
    @Test
    fun aClippedLayerHoldsEverythingUnderIt() {
        val random = Random(42)
        repeat(60) { round ->
            val reach = ArrayList<Float>()
            val nodes = ArrayList<LNode>()
            headless(widthDp = 600, heightDp = 600, density = 1f) {
                    crow.signals.untrack {
                        fun past() = random.nextInt(0, 40).toFloat().also { reach += it }
                        val a = past()
                        val b = past()
                        val c = past()
                        val d = past()
                        Box(moved.size(300.dp).padding(20.dp).drawBehind { around(a) }) {
                            Box(moved.size(120.dp).drawBehind { around(b) }) {
                                Box(moved.size(60.dp).drawBehind { around(c) })
                            }
                            Box(moved.size(80.dp).drawBehind { around(d) })
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    val a = app.root.child(0)
                    nodes += listOf(a, a.child(0), a.child(0).child(0), a.child(1))
                    app.drawHardware()
                    repeat(12) { step ->
                        val n = nodes[random.nextInt(nodes.size)]
                        if (random.nextInt(4) == 0) n.invalidateDraw()
                        else
                            n.setLayerProperties(
                                alpha = 0.9f,
                                translationX = random.nextInt(-60, 60).toFloat(),
                                translationY = random.nextInt(-60, 60).toFloat(),
                                scaleX = 0.5f + random.nextFloat(),
                                scaleY = 0.5f + random.nextFloat(),
                                rotation =
                                    if (random.nextBoolean()) random.nextInt(360).toFloat() else 0f,
                            )
                        if (random.nextBoolean()) app.drawHardware()
                        for (i in nodes.indices) {
                            if (!nodes[i].renderNode.clipToBounds) continue
                            check(nodes[i], nodes, reach, "round $round, step $step, node $i")
                        }
                    }
                }
        }
    }

    private fun crow.ui.DrawScope.around(past: Float) =
        drawRect(0xFF00FF00.toInt(), -past, -past, width + past, height + past)

    /** Maps every drawing under [n] into its layer with the RenderNodes' own matrices. */
    private fun check(n: LNode, nodes: List<LNode>, reach: List<Float>, at: String) {
        val l = n.renderNode
        fun walk(m: LNode, toLayer: android.graphics.Matrix) {
            val i = nodes.indexOf(m)
            if (i >= 0) {
                val p = reach[i]
                // The padding of the outermost box is inside the box its block draws in.
                val r = android.graphics.RectF(-p, -p, m.measuredWidth + p, m.measuredHeight + p)
                if (i == 0)
                    r.set(20f - p, 20f - p, m.measuredWidth - 20f + p, m.measuredHeight - 20f + p)
                toLayer.mapRect(r)
                assertTrue(
                    r.left >= l.left - 0.5f &&
                        r.top >= l.top - 0.5f &&
                        r.right <= l.right + 0.5f &&
                        r.bottom <= l.bottom + 0.5f,
                    "$at: node $i draws to $r, the layer ends at ${l.left}, ${l.top}, ${l.right}, ${l.bottom}",
                )
            }
            for (c in m.children.orEmpty()) {
                val k = c.renderNode
                val own = android.graphics.Matrix()
                k.getMatrix(own) // about the layer's own origin
                own.preTranslate(-k.left.toFloat(), -k.top.toFloat())
                own.postTranslate(k.left.toFloat(), k.top.toFloat())
                own.postTranslate(c.x.toFloat(), c.y.toFloat())
                own.postConcat(toLayer)
                walk(c, own)
            }
        }
        walk(n, android.graphics.Matrix())
    }
}
