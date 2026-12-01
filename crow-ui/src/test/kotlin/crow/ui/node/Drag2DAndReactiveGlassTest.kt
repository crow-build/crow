package crow.ui.node

import android.os.SystemClock
import android.view.MotionEvent
import crow.signals.signal
import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.Draggable2DState
import crow.ui.GlassGroup
import crow.ui.GlassStyle
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.SymbolEffect
import crow.ui.Velocity
import crow.ui.dp
import crow.ui.draggable2D
import crow.ui.fillMaxSize
import crow.ui.glass
import crow.ui.offset
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.vectorSymbol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Drag2DAndReactiveGlassTest {

    private fun swipePx(
        app: HeadlessApp,
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        steps: Int = 8,
        durationMs: Long = 200L,
    ) {
        val downTime = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float, y: Float, t: Long) {
            val ev = MotionEvent.obtain(downTime, t, action, x, y, 0)
            try {
                app.host.onTouchEvent(ev)
            } finally {
                ev.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN, fromX, fromY, downTime)
        val stepDt = maxOf(1L, durationMs / steps)
        for (i in 1..steps) {
            val f = i.toFloat() / steps
            app.frame(stepDt)
            send(
                MotionEvent.ACTION_MOVE,
                fromX + (toX - fromX) * f,
                fromY + (toY - fromY) * f,
                downTime + stepDt * i,
            )
        }
        send(MotionEvent.ACTION_UP, toX, toY, downTime + stepDt * steps)
        app.frame(0L)
    }

    @Test
    fun reactiveGlassStyle_updatesSurfaceInPlace() {
        val styleSig = signal(GlassStyle.Clear)
        var styleReads = 0

        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(
                    Modifier.size(80.dp)
                        .glass(
                            style = {
                                styleReads++
                                styleSig.value
                            },
                            shape = CircleShape,
                        )
                )
            }
            .use { app ->
                app.settle()
                val node = app.host.root!!.child(0)
                assertEquals(GlassStyle.Clear, node.glassSurface?.style)

                styleSig.value = GlassStyle.Frosted
                app.settle()
                assertEquals(GlassStyle.Frosted, node.glassSurface?.style)

                styleSig.value = GlassStyle.Lens
                app.settle()
                assertEquals(GlassStyle.Lens, node.glassSurface?.style)
            }

        // After dispose, writing the signal must not re-run the cleaned-up renderEffect.
        val readsAfterDispose = styleReads
        styleSig.value = GlassStyle.Regular
        assertEquals(readsAfterDispose, styleReads)
    }

    @Test
    fun reactiveGlassGroup_updatesSharedStyleInPlace() {
        val styleSig = signal(GlassStyle.Regular)
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                GlassGroup(style = { styleSig.value }, spacing = 20.dp) {
                    Box(Modifier.size(48.dp).glass(shape = CircleShape))
                }
            }
            .use { app ->
                app.settle()
                val groupNode = app.host.root!!.child(0)
                assertEquals(GlassStyle.Regular, groupNode.glassSurface?.style)

                styleSig.value = GlassStyle.Lens
                app.settle()
                assertEquals(GlassStyle.Lens, groupNode.glassSurface?.style)
            }
    }

    @Test
    fun draggable2D_movesInBothAxesWithSingleFingerAndTracksOffset() {
        val xSig = signal(0f)
        val ySig = signal(0f)
        var started: Offset? = null
        var stopped: Velocity? = null

        headless(widthDp = 400, heightDp = 400, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.offset { Offset(xSig.value, ySig.value) }
                            .size(100.dp)
                            .draggable2D(
                                state =
                                    Draggable2DState { delta ->
                                        xSig.value = xSig.peek() + delta.x
                                        ySig.value = ySig.peek() + delta.y
                                    },
                                onDragStarted = { started = it },
                                onDragStopped = { stopped = it },
                            )
                    )
                }
            }
            .use { app ->
                app.settle()
                // Single-finger diagonal drag starting inside the 100dp box at (50, 50)
                swipePx(app, 50f, 50f, 170f, 190f, steps = 8)
                assertNotNull("onDragStarted should fire", started)
                assertNotNull("onDragStopped should fire", stopped)
                assertTrue("Expected positive X drag, got ${xSig.value}", xSig.value > 60f)
                assertTrue("Expected positive Y drag, got ${ySig.value}", ySig.value > 80f)

                // Drag again from the NEW offset position to verify hit-testing tracks
                // offsetX/offsetY
                val prevX = xSig.value
                val prevY = ySig.value
                val hitX = 50f + prevX
                val hitY = 50f + prevY
                swipePx(app, hitX, hitY, hitX + 60f, hitY - 40f, steps = 6)
                assertTrue("Second drag should move further right", xSig.value > prevX + 20f)
                assertTrue("Second drag should move back up", ySig.value < prevY - 10f)
            }
    }

    @Test
    fun iconEffect_switchesLiveBetweenBounceWiggleAndSpin() {
        val effectSig = signal(SymbolEffect.Bounce)
        val triggerSig = signal(0)
        val sym = vectorSymbol("test", "M0,0 L24,0 L24,24 L0,24 Z")

        headless(widthDp = 120, heightDp = 120, density = 1f) {
                Icon(sym, size = 44.dp, effect = effectSig.value, trigger = triggerSig.value)
            }
            .use { app ->
                app.settle()
                val iconNode = app.host.root!!.child(0) as IconNode

                // 1. Bounce -> scale > 1, lift < 0, rotation == 0
                triggerSig.value += 1
                repeat(6) { app.frame(16L) }
                assertTrue(
                    "Bounce should scale up, got ${iconNode.effectScale}",
                    iconNode.effectScale > 1.05f,
                )
                assertTrue(
                    "Bounce should lift up, got ${iconNode.effectLift}",
                    iconNode.effectLift < -0.02f,
                )
                assertEquals(0f, iconNode.effectRotation, 0.01f)
                app.settle()

                // 2. Switch live to Wiggle -> rotation oscillates (<= 16°), scale == 1
                effectSig.value = SymbolEffect.Wiggle
                triggerSig.value += 1
                var maxWiggleRot = 0f
                repeat(16) {
                    app.frame(16L)
                    maxWiggleRot = maxOf(maxWiggleRot, kotlin.math.abs(iconNode.effectRotation))
                }
                assertTrue(
                    "Wiggle should rotate icon, max=$maxWiggleRot",
                    maxWiggleRot > 4f && maxWiggleRot <= 17f,
                )
                assertEquals(1f, iconNode.effectScale, 0.01f)
                app.settle()

                // 3. Switch live to Spin -> rotates well past 90° toward 360°
                effectSig.value = SymbolEffect.Spin
                triggerSig.value += 1
                repeat(12) { app.frame(16L) }
                assertTrue(
                    "Spin should rotate past 90°, got ${iconNode.effectRotation}",
                    iconNode.effectRotation > 90f,
                )
                assertEquals(1f, iconNode.effectScale, 0.01f)
            }
    }
}
