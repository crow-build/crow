@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui.node

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.motion.Spring
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.style.Interaction
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.RangeSliderBase
import crow.ui.SliderBase
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.size
import crow.ui.sliderFraction
import crow.ui.sliderStepIncrement
import crow.ui.snapSliderValue
import crow.ui.test.headless
import crow.ui.width
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SliderBaseTest {

    @Test
    fun fractionSnapAndStepMathHandleEdgeCases() {
        assertEquals(0f, sliderFraction(Float.NaN, 0f..1f))
        assertEquals(0f, sliderFraction(5f, 5f..5f))
        assertEquals(0f, sliderFraction(-10f, 0f..100f))
        assertEquals(1f, sliderFraction(150f, 0f..100f))
        assertEquals(0.25f, sliderFraction(25f, 0f..100f), 1e-5f)

        // steps = 3 -> 4 intervals -> stops at 0, 25, 50, 75, 100
        assertEquals(0f, snapSliderValue(10f, 0f..100f, steps = 3), 1e-5f)
        assertEquals(25f, snapSliderValue(13f, 0f..100f, steps = 3), 1e-5f)
        assertEquals(50f, snapSliderValue(49f, 0f..100f, steps = 3), 1e-5f)
        assertEquals(100f, snapSliderValue(95f, 0f..100f, steps = 3), 1e-5f)
        assertEquals(0f, snapSliderValue(Float.NaN, 0f..100f, steps = 3), 1e-5f)

        assertEquals(5f, sliderStepIncrement(0f..100f, steps = 0), 1e-5f)
        assertEquals(25f, sliderStepIncrement(0f..100f, steps = 3), 1e-5f)
    }

    @Test
    fun aGlidingThumbIsShownOnItsWayButTheValueIsNeverLate() {
        var value by signal(0f)
        var shown: () -> Float = { 0f }
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                SliderBase(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    glide = Spring(300.milliseconds),
                    track = { fraction -> shown = fraction },
                    thumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.settle()
                value = 1f // from the app
                app.frame()
                app.frame()
                assertTrue(shown() in 0.001f..0.9f, "on its way: ${shown()}")
                app.settle()
                assertEquals(1f, shown(), 1e-3f)

                // A touch on the track: the value is there at once, the thumb glides.
                val t = SystemClock.uptimeMillis()
                fun touch(action: Int, x: Float, at: Long) {
                    val e = MotionEvent.obtain(t, t + at, action, x, 20f, 0)
                    app.host.onTouchEvent(e)
                    e.recycle()
                }
                touch(MotionEvent.ACTION_DOWN, 114f, 0)
                app.frame()
                assertEquals(0.5f, value, 0.01f)
                assertTrue(shown() > 0.6f, "still coming: ${shown()}")
                app.settle()
                // From there a finger is followed exactly.
                for (i in 1..5) {
                    touch(MotionEvent.ACTION_MOVE, 114f + i * 12f, 100L + i * 16)
                    app.frame()
                    assertEquals(value, shown(), 1e-3f)
                }
                // Held still before it's let go, so nothing carries on.
                repeat(4) { touch(MotionEvent.ACTION_MOVE, 174f, 400L + it * 50) }
                touch(MotionEvent.ACTION_UP, 174f, 600)
                app.settle()
                assertEquals(0.8f, value, 0.01f)
            }
    }

    @Test
    fun aFlickCarriesAGlidingSliderOnAndFinishesOnce() {
        for (glide in listOf(null, Spring(300.milliseconds))) {
            var value by signal(0f)
            var finished = 0
            headless(widthDp = 400, heightDp = 200, density = 1f) {
                    SliderBase(
                        value = value,
                        onValueChange = { value = it },
                        modifier = Modifier.width(328.dp).height(40.dp),
                        glide = glide,
                        onValueChangeFinished = { finished++ },
                        track = {},
                        thumb = { Box(Modifier.size(28.dp)) },
                    )
                }
                .use { app ->
                    app.settle()
                    val t = SystemClock.uptimeMillis()
                    fun touch(action: Int, x: Float, at: Long) {
                        val e = MotionEvent.obtain(t, t + at, action, x, 20f, 0)
                        app.host.onTouchEvent(e)
                        e.recycle()
                    }
                    touch(MotionEvent.ACTION_DOWN, 14f, 0)
                    for (i in 1..6) touch(MotionEvent.ACTION_MOVE, 14f + i * 15f, i * 10L)
                    touch(MotionEvent.ACTION_UP, 104f, 61)
                    assertEquals(0.3f, value, 0.01f)
                    app.settle()
                    if (glide == null) assertEquals(0.3f, value, 0.01f)
                    else assertTrue(value > 0.4f, "carried on: $value")
                    assertEquals(1, finished)
                }
        }
    }

    @Test
    fun draggingMovesValueClampsToRangeAndCallsFinished() {
        var value by signal(0f)
        var finishedCount = 0
        val interaction = Interaction()
        var draggedDuringMove = false

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                SliderBase(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    valueRange = 0f..100f,
                    onValueChangeFinished = { finishedCount++ },
                    interaction = interaction,
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.settle()
                // Travel = 228 - 28 = 200 px. Drag right from the thumb's centre.
                val downTime = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 14f, 20f, 0)
                app.host.onTouchEvent(down)
                down.recycle()

                val m1 =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 20,
                        MotionEvent.ACTION_MOVE,
                        34f,
                        20f,
                        0,
                    )
                app.host.onTouchEvent(m1)
                m1.recycle()
                draggedDuringMove = interaction.has(Interaction.DRAGGED)

                val m2 =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 40,
                        MotionEvent.ACTION_MOVE,
                        134f,
                        20f,
                        0,
                    )
                app.host.onTouchEvent(m2)
                m2.recycle()

                val up =
                    MotionEvent.obtain(downTime, downTime + 60, MotionEvent.ACTION_UP, 134f, 20f, 0)
                app.host.onTouchEvent(up)
                up.recycle()
                app.frame(dtMillis = 0L)

                assertTrue(draggedDuringMove, "DRAGGED should be set while dragging")
                assertFalse(interaction.has(Interaction.DRAGGED), "DRAGGED should clear on release")
                // The drag starts at the touch down (startDragImmediately), so the thumb's centre
                // follows the finger exactly: 134 px is (134 - 14) / 200 of the way.
                assertEquals(60f, value, 1f)
                assertEquals(1, finishedCount)

                // Drag far past the right end -> clamps to 100f.
                app.drag(fromXDp = 50f, fromYDp = 20f, toXDp = 290f, toYDp = 20f)
                assertEquals(100f, value, 1e-4f)
                assertEquals(2, finishedCount)

                // Drag far past the left end -> clamps to 0f.
                app.drag(fromXDp = 220f, fromYDp = 20f, toXDp = -20f, toYDp = 20f)
                assertEquals(0f, value, 1e-4f)
                assertEquals(3, finishedCount)
            }
    }

    @Test
    fun discreteStepsSnapAcrossIncrementalDragMoves() {
        var value by signal(0f)
        val reported = ArrayList<Float>()

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                SliderBase(
                    value = value,
                    onValueChange = {
                        value = it
                        reported += it
                    },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    valueRange = 0f..1f,
                    steps = 3, // stops: 0.0, 0.25, 0.5, 0.75, 1.0 (50 px each over 200 px travel)
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.settle()
                // Drag in 20 small steps (~10 px each) across the whole track.
                app.drag(fromXDp = 14f, fromYDp = 20f, toXDp = 224f, toYDp = 20f, steps = 20)
                assertTrue(reported.isNotEmpty(), "expected step updates during drag")
                for (v in reported) {
                    val quarter = (v * 4f)
                    assertTrue(
                        abs(quarter - kotlin.math.round(quarter)) < 1e-4f,
                        "value $v was not snapped to a 1/4 step",
                    )
                }
                assertEquals(1f, value, 1e-4f)
            }
    }

    @Test
    fun disabledSliderIgnoresDrag() {
        var value by signal(0.5f)
        var enabled by signal(false)
        var finished = 0

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                SliderBase(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    enabled = enabled,
                    onValueChangeFinished = { finished++ },
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.settle()
                app.drag(fromXDp = 100f, fromYDp = 20f, toXDp = 200f, toYDp = 20f)
                assertEquals(0.5f, value, 1e-5f)
                assertEquals(0, finished)

                enabled = true
                app.settle()
                app.drag(fromXDp = 100f, fromYDp = 20f, toXDp = 200f, toYDp = 20f)
                assertTrue(value > 0.5f, "enabling slider live should allow drag")
                assertEquals(1, finished)
            }
    }

    @Test
    fun accessibilityExposesRangeInfoAndUpdatesLive() {
        var value by signal(25f)

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                SliderBase(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    valueRange = 0f..100f,
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.settle()
                val provider = app.host.accessibilityNodeProvider
                assertNotNull(provider)

                fun findRangeInfo(): AccessibilityNodeInfo.RangeInfo? {
                    provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
                    val id = app.root.child(0).accessibilityId()
                    return provider.createAccessibilityNodeInfo(id)?.rangeInfo
                }

                val r1 = findRangeInfo()
                assertNotNull(r1, "SliderBase must expose RangeInfo")
                assertEquals(0f, r1.min, 1e-4f)
                assertEquals(100f, r1.max, 1e-4f)
                assertEquals(25f, r1.current, 1e-4f)

                value = 75f
                app.settle()
                val r2 = findRangeInfo()
                assertNotNull(r2)
                assertEquals(75f, r2.current, 1e-4f)
            }
    }

    @Test
    fun draggingPerformsZeroMeasuresAndMovesThumbInLayerPhase() {
        var value by signal(0f)

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                SliderBase(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.settle()
                val sliderNode = app.root.child(0)
                val thumbWrapper = sliderNode.child(1)
                assertEquals(0, thumbWrapper.offsetX)
                assertFalse(
                    app.host.isLayoutRequested,
                    "settled tree should have no pending layout",
                )

                val downTime = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 14f, 20f, 0)
                app.host.onTouchEvent(down)
                down.recycle()

                // Cross touch slop to start drag.
                val m1 =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 16,
                        MotionEvent.ACTION_MOVE,
                        34f,
                        20f,
                        0,
                    )
                app.host.onTouchEvent(m1)
                m1.recycle()
                assertFalse(app.host.isLayoutRequested, "starting drag must not request layout")

                // Move across the track in several steps; none may trigger a layout pass.
                for (step in 1..5) {
                    val x = 34f + step * 30f
                    val move =
                        MotionEvent.obtain(
                            downTime,
                            downTime + 16L * (step + 1),
                            MotionEvent.ACTION_MOVE,
                            x,
                            20f,
                            0,
                        )
                    app.host.onTouchEvent(move)
                    move.recycle()
                    assertFalse(
                        app.host.isLayoutRequested,
                        "drag move $step must not request layout",
                    )
                }

                val up =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 120,
                        MotionEvent.ACTION_UP,
                        184f,
                        20f,
                        0,
                    )
                app.host.onTouchEvent(up)
                up.recycle()
                assertFalse(app.host.isLayoutRequested, "ending drag must not request layout")
                assertTrue(value > 0.7f, "expected value to advance to ~0.75, got $value")
                assertTrue(
                    thumbWrapper.offsetX > 140,
                    "expected thumb layer offsetX > 140, got ${thumbWrapper.offsetX}",
                )
            }
    }

    @Test
    fun rangeSliderBaseDragsNearestThumbWithoutCrossingAndSupportsSteps() {
        var range by signal(0.2f..0.8f)
        var finishedCount = 0
        val startInteraction = Interaction()
        val endInteraction = Interaction()

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                RangeSliderBase(
                    value = range,
                    onValueChange = { range = it },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    steps = 9, // 0.0, 0.1, ..., 1.0
                    onValueChangeFinished = { finishedCount++ },
                    startInteraction = startInteraction,
                    endInteraction = endInteraction,
                    track = { _, _ -> Box(Modifier.fillMaxWidth().height(4.dp)) },
                    startThumb = { Box(Modifier.size(28.dp)) },
                    endThumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.settle()

                // Touch near start thumb (x ~ 54 => ~0.2) and drag right past end thumb: must clamp
                // to end (0.8).
                val t0 = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 54f, 20f, 0)
                app.host.onTouchEvent(down)
                down.recycle()
                assertTrue(startInteraction.has(Interaction.DRAGGED))
                assertFalse(endInteraction.has(Interaction.DRAGGED))

                val move = MotionEvent.obtain(t0, t0 + 16, MotionEvent.ACTION_MOVE, 214f, 20f, 0)
                app.host.onTouchEvent(move)
                move.recycle()
                val up = MotionEvent.obtain(t0, t0 + 32, MotionEvent.ACTION_UP, 214f, 20f, 0)
                app.host.onTouchEvent(up)
                up.recycle()
                assertFalse(startInteraction.has(Interaction.DRAGGED))
                assertEquals(1, finishedCount)
                assertEquals(0.8f, range.start, 1e-4f)
                assertEquals(0.8f, range.endInclusive, 1e-4f)

                // Touch to the right of coincident thumbs => selects end thumb and drags to 1.0.
                val t1 = t0 + 100
                val down2 = MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, 214f, 20f, 0)
                app.host.onTouchEvent(down2)
                down2.recycle()
                assertTrue(endInteraction.has(Interaction.DRAGGED))
                val up2 = MotionEvent.obtain(t1, t1 + 16, MotionEvent.ACTION_UP, 214f, 20f, 0)
                app.host.onTouchEvent(up2)
                up2.recycle()
                assertEquals(0.8f, range.start, 1e-4f)
                assertEquals(1.0f, range.endInclusive, 1e-4f)
                assertEquals(2, finishedCount)
            }
    }

    @Test
    fun rangeSliderBaseCoincidentThumbsAtEdgesAndCenterDragBothDirections() {
        var range by signal(0f..0f)
        var finishedCount = 0
        val startInteraction = Interaction()
        val endInteraction = Interaction()

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                RangeSliderBase(
                    value = range,
                    onValueChange = { range = it },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    valueRange = 0f..1f,
                    onValueChangeFinished = { finishedCount++ },
                    startInteraction = startInteraction,
                    endInteraction = endInteraction,
                    track = { _, _ -> Box(Modifier.fillMaxWidth().height(4.dp)) },
                    startThumb = { Box(Modifier.size(28.dp)) },
                    endThumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.settle()

                fun sendTouch(action: Int, downTime: Long, eventTime: Long, x: Float) {
                    val ev = MotionEvent.obtain(downTime, eventTime, action, x, 20f, 0)
                    app.host.onTouchEvent(ev)
                    ev.recycle()
                }

                // 1. Both thumbs at 0f: touching at 0f (x = 14) defers selection.
                // Pushing left does not deadlock; reversing right engages end thumb.
                val t0 = SystemClock.uptimeMillis()
                sendTouch(MotionEvent.ACTION_DOWN, t0, t0, 14f)
                assertFalse(startInteraction.has(Interaction.DRAGGED))
                assertFalse(endInteraction.has(Interaction.DRAGGED))
                sendTouch(MotionEvent.ACTION_MOVE, t0, t0 + 16, 4f)
                assertEquals(0f, range.start, 1e-4f)
                assertEquals(0f, range.endInclusive, 1e-4f)
                sendTouch(MotionEvent.ACTION_MOVE, t0, t0 + 32, 104f)
                assertTrue(
                    endInteraction.has(Interaction.DRAGGED),
                    "dragging right from 0f..0f must select end thumb",
                )
                assertFalse(startInteraction.has(Interaction.DRAGGED))
                sendTouch(MotionEvent.ACTION_UP, t0, t0 + 48, 104f)
                assertEquals(0f, range.start, 1e-4f)
                assertEquals(0.5f, range.endInclusive, 0.05f)
                assertEquals(1, finishedCount)

                // 2. Both thumbs at 1f: touching at 1f (x = 214) defers selection.
                // Pushing right does not deadlock; reversing left engages start thumb.
                range = 1f..1f
                app.settle()
                val t1 = t0 + 200
                sendTouch(MotionEvent.ACTION_DOWN, t1, t1, 214f)
                assertFalse(startInteraction.has(Interaction.DRAGGED))
                assertFalse(endInteraction.has(Interaction.DRAGGED))
                sendTouch(MotionEvent.ACTION_MOVE, t1, t1 + 16, 224f)
                assertEquals(1f, range.start, 1e-4f)
                assertEquals(1f, range.endInclusive, 1e-4f)
                sendTouch(MotionEvent.ACTION_MOVE, t1, t1 + 32, 124f)
                assertTrue(
                    startInteraction.has(Interaction.DRAGGED),
                    "dragging left from 1f..1f must select start thumb",
                )
                assertFalse(endInteraction.has(Interaction.DRAGGED))
                sendTouch(MotionEvent.ACTION_UP, t1, t1 + 48, 124f)
                assertEquals(0.5f, range.start, 0.05f)
                assertEquals(1f, range.endInclusive, 1e-4f)
                assertEquals(2, finishedCount)

                // 3. Both thumbs at 0.5f (x = 114): dragging left selects start, dragging right
                // selects end.
                range = 0.5f..0.5f
                app.settle()
                val t2 = t1 + 200
                sendTouch(MotionEvent.ACTION_DOWN, t2, t2, 114f)
                sendTouch(MotionEvent.ACTION_MOVE, t2, t2 + 16, 54f)
                assertTrue(startInteraction.has(Interaction.DRAGGED))
                assertFalse(endInteraction.has(Interaction.DRAGGED))
                sendTouch(MotionEvent.ACTION_UP, t2, t2 + 32, 54f)
                assertEquals(0.2f, range.start, 0.05f)
                assertEquals(0.5f, range.endInclusive, 1e-4f)
                assertEquals(3, finishedCount)

                range = 0.5f..0.5f
                app.settle()
                val t3 = t2 + 200
                sendTouch(MotionEvent.ACTION_DOWN, t3, t3, 114f)
                sendTouch(MotionEvent.ACTION_MOVE, t3, t3 + 16, 174f)
                assertTrue(endInteraction.has(Interaction.DRAGGED))
                assertFalse(startInteraction.has(Interaction.DRAGGED))
                sendTouch(MotionEvent.ACTION_UP, t3, t3 + 32, 174f)
                assertEquals(0.5f, range.start, 1e-4f)
                assertEquals(0.8f, range.endInclusive, 0.05f)
                assertEquals(4, finishedCount)
            }
    }

    @Test
    fun rangeSliderBaseKeyboardNavigationSupportsTabArrowsPageAndHomeEnd() {
        var range by signal(20f..80f)
        var finished = 0
        val startInteraction = Interaction()
        val endInteraction = Interaction()

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                RangeSliderBase(
                    value = range,
                    onValueChange = { range = it },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    valueRange = 0f..100f,
                    steps = 19, // 5-unit stops
                    onValueChangeFinished = { finished++ },
                    startInteraction = startInteraction,
                    endInteraction = endInteraction,
                    track = { _, _ -> Box(Modifier.fillMaxWidth().height(4.dp)) },
                    startThumb = { Box(Modifier.size(28.dp)) },
                    endThumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.settle()

                // First Tab focuses start thumb.
                app.key(KeyEvent.KEYCODE_TAB)
                assertTrue(startInteraction.has(Interaction.FOCUSED))
                assertFalse(endInteraction.has(Interaction.FOCUSED))

                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals(25f, range.start, 1e-4f)
                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                assertEquals(20f, range.start, 1e-4f)
                app.key(KeyEvent.KEYCODE_PAGE_UP)
                assertEquals(30f, range.start, 1e-4f)
                app.key(KeyEvent.KEYCODE_PAGE_DOWN)
                assertEquals(20f, range.start, 1e-4f)
                app.key(KeyEvent.KEYCODE_MOVE_END)
                assertEquals(80f, range.start, 1e-4f)
                app.key(KeyEvent.KEYCODE_MOVE_HOME)
                assertEquals(0f, range.start, 1e-4f)
                assertEquals(6, finished)

                // Second Tab focuses end thumb.
                app.key(KeyEvent.KEYCODE_TAB)
                assertTrue(endInteraction.has(Interaction.FOCUSED))
                assertFalse(startInteraction.has(Interaction.FOCUSED))

                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                assertEquals(75f, range.endInclusive, 1e-4f)
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals(80f, range.endInclusive, 1e-4f)
                app.key(KeyEvent.KEYCODE_PAGE_DOWN)
                assertEquals(70f, range.endInclusive, 1e-4f)
                app.key(KeyEvent.KEYCODE_PAGE_UP)
                assertEquals(80f, range.endInclusive, 1e-4f)
                app.key(KeyEvent.KEYCODE_MOVE_HOME)
                assertEquals(0f, range.endInclusive, 1e-4f)
                app.key(KeyEvent.KEYCODE_MOVE_END)
                assertEquals(100f, range.endInclusive, 1e-4f)
                assertEquals(12, finished)
            }
    }

    @Test
    fun sliderBaseAndRangeSliderBaseInvertDragAndKeysInRtl() {
        var single by signal(20f)
        var range by signal(0f..0f)
        val singleInteraction = Interaction()
        val startInteraction = Interaction()
        val endInteraction = Interaction()

        // 1. SliderBase RTL drag, layer offset, and key inversion.
        headless(widthDp = 228, heightDp = 200, density = 1f) {
                SliderBase(
                    value = single,
                    onValueChange = { single = it },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    valueRange = 0f..100f,
                    steps = 19,
                    interaction = singleInteraction,
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.root.child(0).isRtl = true
                app.settle()
                val thumbWrapper = app.root.child(0).child(1)
                assertEquals(
                    200,
                    thumbWrapper.x,
                    "RTL thumb base layout position should align to start (right edge)",
                )
                assertEquals(
                    -40,
                    thumbWrapper.offsetX,
                    "RTL thumb at 20% should offset leftward by -40 px",
                )

                // Dragging physically left (from x = 174 toward x = 74) increases value in RTL.
                app.drag(fromXDp = 174f, fromYDp = 20f, toXDp = 74f, toYDp = 20f)
                assertEquals(70f, single, 5f)

                // Keyboard DPAD_LEFT increases value in RTL; DPAD_RIGHT decreases value.
                app.key(KeyEvent.KEYCODE_TAB)
                val beforeKey = single
                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                assertEquals(beforeKey + 5f, single, 1e-4f)
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals(beforeKey, single, 1e-4f)
            }

        // 2. RangeSliderBase RTL coincident-thumb drag and key inversion.
        headless(widthDp = 228, heightDp = 200, density = 1f) {
                RangeSliderBase(
                    value = range,
                    onValueChange = { range = it },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    valueRange = 0f..1f,
                    steps = 9,
                    startInteraction = startInteraction,
                    endInteraction = endInteraction,
                    track = { _, _ -> Box(Modifier.fillMaxWidth().height(4.dp)) },
                    startThumb = { Box(Modifier.size(28.dp)) },
                    endThumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.root.child(0).isRtl = true
                app.settle()

                // In RTL, 0f sits at physical right (x = 214). Dragging physically left increases
                // end.
                val t0 = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 214f, 20f, 0)
                app.host.onTouchEvent(down)
                down.recycle()
                val move = MotionEvent.obtain(t0, t0 + 16, MotionEvent.ACTION_MOVE, 114f, 20f, 0)
                app.host.onTouchEvent(move)
                move.recycle()
                assertTrue(
                    endInteraction.has(Interaction.DRAGGED),
                    "RTL drag left from 0f..0f must select end thumb",
                )
                val up = MotionEvent.obtain(t0, t0 + 32, MotionEvent.ACTION_UP, 114f, 20f, 0)
                app.host.onTouchEvent(up)
                up.recycle()
                assertEquals(0f, range.start, 1e-4f)
                assertEquals(0.5f, range.endInclusive, 0.1f)

                // In RTL, 1f sits at physical left (x = 14). Dragging physically right decreases
                // start.
                range = 1f..1f
                app.settle()
                val t1 = t0 + 200
                val down2 = MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, 14f, 20f, 0)
                app.host.onTouchEvent(down2)
                down2.recycle()
                val move2 = MotionEvent.obtain(t1, t1 + 16, MotionEvent.ACTION_MOVE, 114f, 20f, 0)
                app.host.onTouchEvent(move2)
                move2.recycle()
                assertTrue(
                    startInteraction.has(Interaction.DRAGGED),
                    "RTL drag right from 1f..1f must select start thumb",
                )
                val up2 = MotionEvent.obtain(t1, t1 + 32, MotionEvent.ACTION_UP, 114f, 20f, 0)
                app.host.onTouchEvent(up2)
                up2.recycle()
                assertEquals(0.5f, range.start, 0.1f)
                assertEquals(1f, range.endInclusive, 1e-4f)

                // RTL keys on start thumb: DPAD_LEFT increases start, DPAD_RIGHT decreases start.
                app.key(KeyEvent.KEYCODE_TAB)
                val startBefore = range.start
                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                assertEquals(startBefore + 0.1f, range.start, 1e-4f)
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals(startBefore, range.start, 1e-4f)
            }
    }

    @Test
    fun rangeSliderBaseLiveEnabledToggleMidDragCancelsDragAndResumesCleanly() {
        var range by signal(0.2f..0.8f)
        var enabled by signal(true)
        var finished = 0
        val startInteraction = Interaction()
        val endInteraction = Interaction()

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                RangeSliderBase(
                    value = range,
                    onValueChange = { range = it },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    enabled = enabled,
                    onValueChangeFinished = { finished++ },
                    startInteraction = startInteraction,
                    endInteraction = endInteraction,
                    track = { _, _ -> Box(Modifier.fillMaxWidth().height(4.dp)) },
                    startThumb = { Box(Modifier.size(28.dp)) },
                    endThumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.settle()

                val t0 = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 54f, 20f, 0)
                app.host.onTouchEvent(down)
                down.recycle()
                val move1 = MotionEvent.obtain(t0, t0 + 16, MotionEvent.ACTION_MOVE, 94f, 20f, 0)
                app.host.onTouchEvent(move1)
                move1.recycle()
                assertTrue(startInteraction.has(Interaction.DRAGGED))
                val midValue = range.start
                assertTrue(midValue > 0.3f)

                // Disable live mid-drag: DRAGGED must clear immediately and further moves are
                // ignored.
                enabled = false
                app.frame(dtMillis = 0L)
                assertFalse(startInteraction.has(Interaction.DRAGGED))
                assertTrue(startInteraction.has(Interaction.DISABLED))
                assertTrue(endInteraction.has(Interaction.DISABLED))

                val move2 = MotionEvent.obtain(t0, t0 + 32, MotionEvent.ACTION_MOVE, 154f, 20f, 0)
                app.host.onTouchEvent(move2)
                move2.recycle()
                val up = MotionEvent.obtain(t0, t0 + 48, MotionEvent.ACTION_UP, 154f, 20f, 0)
                app.host.onTouchEvent(up)
                up.recycle()
                assertEquals(midValue, range.start, 1e-4f)
                assertEquals(0, finished)

                // Re-enable live: subsequent drag works and calls finished.
                enabled = true
                app.settle()
                app.drag(fromXDp = 174f, fromYDp = 20f, toXDp = 214f, toYDp = 20f)
                assertEquals(1f, range.endInclusive, 0.05f)
                assertEquals(1, finished)
            }
    }

    @Test
    fun rangeSliderBaseAccessibilityExposesLiveDynamicBoundsAndAdjustsWithinBounds() {
        var range by signal(20f..80f)
        var finished = 0

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                RangeSliderBase(
                    value = range,
                    onValueChange = { range = it },
                    modifier = Modifier.width(228.dp).height(40.dp),
                    valueRange = 0f..100f,
                    steps = 19,
                    onValueChangeFinished = { finished++ },
                    startContentDescription = "Min price",
                    endContentDescription = "Max price",
                    track = { _, _ -> Box(Modifier.fillMaxWidth().height(4.dp)) },
                    startThumb = { Box(Modifier.size(28.dp)) },
                    endThumb = { Box(Modifier.size(28.dp)) },
                )
            }
            .use { app ->
                app.settle()
                val provider = app.host.accessibilityNodeProvider
                assertNotNull(provider)
                val sliderNode = app.root.child(0)
                val startNode = sliderNode.child(1)
                val endNode = sliderNode.child(2)

                fun nodeInfo(node: LNode): AccessibilityNodeInfo {
                    provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
                    return assertNotNull(
                        provider.createAccessibilityNodeInfo(node.accessibilityId())
                    )
                }

                val startInfo1 = nodeInfo(startNode)
                val endInfo1 = nodeInfo(endNode)
                assertEquals("Min price", startInfo1.contentDescription?.toString())
                assertEquals("Max price", endInfo1.contentDescription?.toString())
                assertEquals(0f, startInfo1.rangeInfo.min, 1e-4f)
                assertEquals(80f, startInfo1.rangeInfo.max, 1e-4f)
                assertEquals(20f, startInfo1.rangeInfo.current, 1e-4f)
                assertEquals(20f, endInfo1.rangeInfo.min, 1e-4f)
                assertEquals(100f, endInfo1.rangeInfo.max, 1e-4f)
                assertEquals(80f, endInfo1.rangeInfo.current, 1e-4f)

                // TalkBack scroll forward on start thumb advances start and updates end thumb's
                // live min.
                assertTrue(
                    provider.performAction(
                        startNode.accessibilityId(),
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                        null,
                    )
                )
                app.settle()
                assertEquals(25f, range.start, 1e-4f)
                assertEquals(1, finished)
                assertEquals(25f, nodeInfo(endNode).rangeInfo.min, 1e-4f)

                // Switch Access / Voice Access ACTION_SET_PROGRESS above end clamps to end's
                // current value.
                val args =
                    Bundle().apply {
                        putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 95f)
                    }
                assertTrue(
                    provider.performAction(
                        startNode.accessibilityId(),
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                        args,
                    )
                )
                app.settle()
                assertEquals(80f, range.start, 1e-4f)
                assertEquals(80f, range.endInclusive, 1e-4f)
                assertEquals(2, finished)

                // Adjust end thumb upward via TalkBack and verify start thumb's live max follows.
                assertTrue(
                    provider.performAction(
                        endNode.accessibilityId(),
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                        null,
                    )
                )
                app.settle()
                assertEquals(85f, range.endInclusive, 1e-4f)
                assertEquals(85f, nodeInfo(startNode).rangeInfo.max, 1e-4f)
            }
    }

    @Test
    fun rangeSliderBaseDragRequestsZeroLayoutsAndUnmountLeaksZeroSubscribers() {
        val rangeSig = signal(0.2f..0.8f)
        val enabledSig = signal(true)
        var mounted by signal(true)

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                if (mounted) {
                    RangeSliderBase(
                        value = rangeSig.value,
                        onValueChange = { rangeSig.value = it },
                        modifier = Modifier.width(228.dp).height(40.dp),
                        enabled = enabledSig.value,
                        track = { _, _ -> Box(Modifier.fillMaxWidth().height(4.dp)) },
                        startThumb = { Box(Modifier.size(28.dp)) },
                        endThumb = { Box(Modifier.size(28.dp)) },
                    )
                }
            }
            .use { app ->
                app.settle()
                assertFalse(
                    app.host.isLayoutRequested,
                    "settled RangeSliderBase must have no pending layout",
                )
                assertTrue(subscriberCount(rangeSig) > 0)
                assertTrue(subscriberCount(enabledSig) > 0)

                val t0 = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 54f, 20f, 0)
                app.host.onTouchEvent(down)
                down.recycle()
                assertFalse(app.host.isLayoutRequested, "ACTION_DOWN must not request layout")

                for (step in 1..5) {
                    val move =
                        MotionEvent.obtain(
                            t0,
                            t0 + 16L * step,
                            MotionEvent.ACTION_MOVE,
                            54f + step * 16f,
                            20f,
                            0,
                        )
                    app.host.onTouchEvent(move)
                    move.recycle()
                    assertFalse(
                        app.host.isLayoutRequested,
                        "drag move $step must not request layout",
                    )
                }
                val up = MotionEvent.obtain(t0, t0 + 112L, MotionEvent.ACTION_UP, 134f, 20f, 0)
                app.host.onTouchEvent(up)
                up.recycle()
                assertFalse(app.host.isLayoutRequested, "ACTION_UP must not request layout")
                assertTrue(rangeSig.value.start > 0.4f)

                // Unmounting must dispose every reactive subscription on caller signals.
                mounted = false
                app.settle()
                assertEquals(
                    0,
                    subscriberCount(rangeSig),
                    "RangeSliderBase leaked subscribers on value signal",
                )
                assertEquals(
                    0,
                    subscriberCount(enabledSig),
                    "RangeSliderBase leaked subscribers on enabled signal",
                )
            }
    }
}
