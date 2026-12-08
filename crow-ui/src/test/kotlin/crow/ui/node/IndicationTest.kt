package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.os.SystemClock
import android.view.MotionEvent
import crow.style.Interaction
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.DrawScope
import crow.ui.Indication
import crow.ui.InteractionState
import crow.ui.LocalIndication
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Shape
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.indication
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Core `Indication`, `InteractionState`, `LocalIndication`, and `Modifier.indication` tests. */
@RunWith(RobolectricTestRunner::class)
class IndicationTest {
    private val Red = 0xFFFF0000.toInt()
    private val Blue = 0xFF0000FF.toInt()
    private val Green = 0xFF00FF00.toInt()
    private val White = 0xFFFFFFFF.toInt()

    private fun HeadlessApp.pixels(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(AndroidCanvas(bitmap))
        return bitmap
    }

    private fun dispatchTouch(
        app: HeadlessApp,
        action: Int,
        x: Float,
        y: Float,
        downTime: Long = 100L,
    ) {
        val ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            app.host.dispatchTouchEvent(ev)
        } finally {
            ev.recycle()
        }
    }

    private fun dispatchHover(app: HeadlessApp, action: Int, x: Float, y: Float) {
        val ev = MotionEvent.obtain(100L, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            app.host.dispatchGenericMotionEvent(ev)
        } finally {
            ev.recycle()
        }
    }

    @Test
    fun pressPositionFlagsAndTimingAreDeliveredAsSignalsInDrawPhase() {
        val interaction = Interaction()
        var lastPressed = false
        var lastPressX = Float.NaN
        var lastPressY = Float.NaN
        var lastPressCount = 0
        var lastStartTime = -1f
        var lastEndTime = -1f
        var drawRuns = 0

        val probe =
            object : Indication {
                override fun draw(scope: DrawScope, state: InteractionState) {
                    drawRuns++
                    lastPressed = state.isPressed
                    lastPressX = state.pressX
                    lastPressY = state.pressY
                    lastPressCount = state.pressCount
                    lastStartTime = state.pressStartTime
                    lastEndTime = state.pressEndTime
                    if (state.isPressed) {
                        scope.drawCircle(
                            Red,
                            radius = 6f,
                            centerX = state.pressX,
                            centerY = state.pressY,
                        )
                        state.requestFrame()
                    }
                }
            }

        headless(widthDp = 120, heightDp = 120, density = 1f) {
                Box(
                    Modifier.padding(all = 10.dp)
                        .size(80.dp)
                        .background(White)
                        .clickable {}
                        .indication(interaction, probe)
                )
            }
            .use { app ->
                app.settle()
                val rootNode = app.root
                assertFalse(lastPressed)
                assertEquals(0, lastPressCount)
                assertEquals(-1f, lastStartTime)

                // Press at host (35, 45) -> box starts at (10, 10) due to outer margin, so local
                // (25, 35).
                val runsBeforePress = drawRuns
                dispatchTouch(app, MotionEvent.ACTION_DOWN, 35f, 45f)
                app.frame(dtMillis = 16L)

                assertTrue(lastPressed)
                assertEquals(1, lastPressCount)
                assertEquals(25f, lastPressX, 0.5f)
                assertEquals(35f, lastPressY, 0.5f)
                assertTrue(lastStartTime >= 0f)
                assertTrue(drawRuns > runsBeforePress)

                // Pixel at host (35, 45) should be Red from the drawn circle; far corner stays
                // White.
                val pressedPx = app.pixels()
                assertEquals(Red, pressedPx.getPixel(35, 45))
                assertEquals(White, pressedPx.getPixel(85, 85))

                // Advance a frame while pressed: indication clock advances and re-draws without
                // relayout.
                assertFalse(app.host.isLayoutRequested)
                app.frame(dtMillis = 16L)
                assertFalse(app.host.isLayoutRequested)

                // Release: pressEndTime >= pressStartTime and clock stops requesting frames.
                dispatchTouch(app, MotionEvent.ACTION_UP, 35f, 45f)
                app.frame(dtMillis = 16L)
                assertFalse(lastPressed)
                assertTrue(lastEndTime >= lastStartTime)
                assertEquals(White, app.pixels().getPixel(35, 45))
                // Node count is 2 (host root + the single Box): indication adds zero extra nodes.
                assertEquals(2, rootNode.subtreeSize())
            }
    }

    @Test
    fun hoverAndFocusFlagsAndTimingUpdateReactively() {
        val interaction = Interaction()
        var hovered = false
        var focused = false
        var hoverTime = -1f
        var focusTime = -1f

        val probe =
            object : Indication {
                override fun draw(scope: DrawScope, state: InteractionState) {
                    hovered = state.isHovered
                    focused = state.isFocused
                    hoverTime = state.hoverChangeTime
                    focusTime = state.focusChangeTime
                    if (hovered) scope.drawRect(Green) else if (focused) scope.drawRect(Blue)
                }
            }

        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Box(
                    Modifier.size(60.dp)
                        .background(White)
                        .clickable {}
                        .indication(interaction, probe)
                )
            }
            .use { app ->
                app.settle()
                assertFalse(hovered)
                assertFalse(focused)

                dispatchHover(app, MotionEvent.ACTION_HOVER_ENTER, 30f, 30f)
                app.frame()
                assertTrue(hovered)
                assertTrue(hoverTime >= 0f)
                assertEquals(Green, app.pixels().getPixel(30, 30))

                dispatchHover(app, MotionEvent.ACTION_HOVER_EXIT, 30f, 30f)
                app.frame()
                assertFalse(hovered)

                interaction.set(Interaction.FOCUSED, true)
                app.frame()
                assertTrue(focused)
                assertTrue(focusTime >= 0f)
                assertEquals(Blue, app.pixels().getPixel(30, 30))
            }
    }

    @Test
    fun clipToShapeRespectsCircleAndRoundedCorners() {
        val interaction = Interaction()
        val fullFill =
            object : Indication {
                override fun draw(scope: DrawScope, state: InteractionState) {
                    if (state.isPressed) {
                        state.clipToShape(scope) {
                            drawRect(Red)
                        }
                    }
                }
            }

        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Box(
                    Modifier.size(80.dp)
                        .background(White, Shape.Circle)
                        .clickable {}
                        .indication(interaction, fullFill)
                )
            }
            .use { app ->
                app.settle()
                interaction.set(Interaction.PRESSED, true)
                app.frame()

                val px = app.pixels()
                // Center of 80×80 circle is painted Red.
                assertEquals(Red, px.getPixel(40, 40))
                // Outer corner (2, 2) is outside the circle clip, so it must NOT be painted Red.
                assertNotEquals(Red, px.getPixel(2, 2))
            }

        val roundedInteraction = Interaction()
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Box(
                    Modifier.size(80.dp)
                        .background(White, RoundedCornerShape(30.dp))
                        .clickable {}
                        .indication(roundedInteraction, fullFill)
                )
            }
            .use { app ->
                app.settle()
                roundedInteraction.set(Interaction.PRESSED, true)
                app.frame()

                val px = app.pixels()
                assertEquals(Red, px.getPixel(40, 40))
                assertNotEquals(Red, px.getPixel(2, 2))
            }
    }

    @Test
    fun localIndicationAppliesToButtonBaseAndExplicitIndicationOverridesIt() {
        val defaultInteraction = Interaction()
        val overriddenInteraction = Interaction()
        var defaultDrawn = 0
        var customDrawn = 0

        val defaultInd =
            object : Indication {
                override fun draw(scope: DrawScope, state: InteractionState) {
                    if (state.isPressed) defaultDrawn++
                }
            }
        val customInd =
            object : Indication {
                override fun draw(scope: DrawScope, state: InteractionState) {
                    if (state.isPressed) customDrawn++
                }
            }

        headless(widthDp = 200, heightDp = 100, density = 1f) {
                LocalIndication(defaultInd) {
                    Box(Modifier.size(200.dp, 100.dp)) {
                        ButtonBase(
                            onClick = {},
                            modifier = Modifier.size(80.dp, 40.dp),
                            interaction = defaultInteraction,
                        ) {}
                        ButtonBase(
                            onClick = {},
                            modifier =
                                Modifier.padding(top = 50.dp)
                                    .size(80.dp, 40.dp)
                                    .indication(overriddenInteraction, customInd),
                            interaction = overriddenInteraction,
                        ) {}
                    }
                }
            }
            .use { app ->
                app.settle()
                defaultInteraction.set(Interaction.PRESSED, true)
                overriddenInteraction.set(Interaction.PRESSED, true)
                app.frame()
                assertTrue(defaultDrawn > 0, "LocalIndication should apply to ButtonBase")
                assertTrue(
                    customDrawn > 0,
                    "Explicit Modifier.indication should override LocalIndication",
                )
                assertEquals(1, defaultDrawn, "Overridden button must not invoke LocalIndication")
            }
    }

    @Test
    @OptIn(crow.signals.SignalInspection::class)
    fun indicationClockPausesOnInactiveOwnerAloneWithoutIsDormantAndResumes() {
        val interaction = Interaction()
        var capturedOwner: crow.signals.Owner? = null
        var lastTime = -1f
        val continuousIndication =
            object : Indication {
                override fun draw(scope: DrawScope, state: InteractionState) {
                    if (state.isPressed) {
                        lastTime = state.timeSeconds
                        state.requestFrame()
                    }
                }
            }

        headless(widthDp = 100, heightDp = 100, density = 1f) {
                capturedOwner = crow.signals.currentOwner()
                Box(
                    Modifier.size(60.dp)
                        .clickable {}
                        .indication(interaction, continuousIndication)
                )
            }
            .use { app ->
                val owner = assertNotNull(capturedOwner)
                val node = app.root.child(0)
                app.settle()

                interaction.set(Interaction.PRESSED, true)
                app.frame()
                app.frame()
                val tActive = lastTime
                assertTrue(tActive > 0f, "indication clock should advance while active (was $tActive)")
                assertTrue(app.hasPendingWork())

                // Pause via owner.setActive(false) ALONE without setting node.isDormant = true.
                owner.setActive(false)
                app.frame()
                assertFalse(node.isDormant)
                assertFalse(
                    app.hasPendingWork(),
                    "IndicationClock must stop requesting frames on owner.setActive(false) alone",
                )
                val tPaused = lastTime
                app.frames(5)
                assertEquals(tPaused, lastTime, "indication clock must stay frozen while inactive")
                assertFalse(app.hasPendingWork())

                // Reactivate owner: indication redraws and resumes advancing without a time jump.
                owner.setActive(true)
                app.frame(dtMillis = 0L)
                assertTrue(app.hasPendingWork())
                app.frame()
                assertTrue(
                    lastTime > tPaused,
                    "indication clock should resume after owner reactivation ($lastTime <= $tPaused)",
                )
                assertTrue(
                    lastTime - tPaused < 0.05f,
                    "indication clock should not jump across the inactive pause",
                )
            }

        assertEquals(
            0,
            crow.signals.subscriberCount(assertNotNull(capturedOwner).active),
            "Indication must not leak owner.active subscribers after disposal",
        )
    }
}
