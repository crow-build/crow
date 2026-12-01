@file:OptIn(crow.signals.SignalInspection::class)

package crow.material3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import crow.color.withAlpha
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.style.Interaction
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.padding
import crow.ui.test.headless
import crow.ui.width
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SlidersTest {

    @Test
    fun tapOnTrackSetsValueAndCallsFinished() {
        var value by signal(0f)
        var finished = 0

        headless(widthDp = 300, heightDp = 120, density = 1f) {
                MaterialTheme {
                    Box(Modifier.padding(horizontal = 20.dp, vertical = 20.dp)) {
                        Slider(
                            value = value,
                            onValueChange = { value = it },
                            valueRange = 0f..100f,
                            onValueChangeFinished = { finished++ },
                            modifier = Modifier.width(204.dp),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                // Slider sits at x = [20, 224], thumb width = 4 dp, travel = 200 dp.
                // Thumb center at 50% is x = 20 + 2 + 100 = 122, y = 20 + 22 = 42.
                app.tap(122f, 42f)
                assertEquals(50f, value, 1.5f)
                assertEquals(1, finished)

                // Tap at 75%: x = 20 + 2 + 150 = 172.
                app.tap(172f, 42f)
                assertEquals(75f, value, 1.5f)
                assertEquals(2, finished)

                // Tap at 25%: x = 20 + 2 + 50 = 72.
                app.tap(72f, 42f)
                assertEquals(25f, value, 1.5f)
                assertEquals(3, finished)
            }
    }

    @Test
    fun dragUpdatesValueClampsAndCallsFinished() {
        var value by signal(0f)
        var finished = 0
        val interaction = Interaction()
        var draggedMidMove = false

        headless(widthDp = 300, heightDp = 120, density = 1f) {
                MaterialTheme {
                    Slider(
                        value = value,
                        onValueChange = { value = it },
                        valueRange = 0f..100f,
                        onValueChangeFinished = { finished++ },
                        interaction = interaction,
                        modifier = Modifier.width(204.dp),
                    )
                }
            }
            .use { app ->
                app.settle()
                val downTime = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 2f, 22f, 0)
                app.host.onTouchEvent(down)
                down.recycle()

                val move =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 20,
                        MotionEvent.ACTION_MOVE,
                        122f,
                        22f,
                        0,
                    )
                app.host.onTouchEvent(move)
                move.recycle()
                draggedMidMove = interaction.has(Interaction.DRAGGED)

                val up =
                    MotionEvent.obtain(downTime, downTime + 40, MotionEvent.ACTION_UP, 122f, 22f, 0)
                app.host.onTouchEvent(up)
                up.recycle()
                app.frame(dtMillis = 0L)

                assertTrue(draggedMidMove, "Interaction.DRAGGED should be active during drag")
                assertFalse(
                    interaction.has(Interaction.DRAGGED),
                    "Interaction.DRAGGED should clear on release",
                )
                assertEquals(60f, value, 1.5f)
                assertEquals(1, finished)

                // Drag far past right end -> clamps to 100.
                app.drag(fromXDp = 100f, fromYDp = 22f, toXDp = 280f, toYDp = 22f)
                assertEquals(100f, value, 1e-4f)
                assertEquals(2, finished)

                // Drag far past left end -> clamps to 0.
                app.drag(fromXDp = 180f, fromYDp = 22f, toXDp = -20f, toYDp = 22f)
                assertEquals(0f, value, 1e-4f)
                assertEquals(3, finished)
            }
    }

    @Test
    fun stepsSnapAndShowStopIndicatorsInOppositeColors() {
        val scheme = lightColorScheme()
        var value by signal(50f)
        val reported = ArrayList<Float>()

        headless(widthDp = 240, heightDp = 64, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    Box(Modifier.fillMaxSize().background(scheme.surface)) {
                        Slider(
                            value = value,
                            onValueChange = {
                                value = it
                                reported += it
                            },
                            valueRange = 0f..100f,
                            steps = 3, // stops at 0, 25, 50, 75, 100
                            modifier = Modifier.width(204.dp),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()

                // Render at value = 50f (fraction = 0.5f) and inspect pixels along track centerline
                // (y = 22).
                val bitmap = Bitmap.createBitmap(app.widthPx, app.heightPx, Bitmap.Config.ARGB_8888)
                try {
                    app.host.draw(Canvas(bitmap))
                    val cy = 22
                    // Track width = 204, outerRadius = 8, startX = 8, endX = 196, spanX = 188.
                    // Stop 0 at x = 8 (in active track -> secondaryContainer)
                    // Stop 1 at x = 55 (in active track -> secondaryContainer)
                    // Active track fill between stops at x = 30 -> primary
                    // Handle center at x = 2 + 0.5 * 200 = 102 -> primary
                    // 6 dp gap on left of handle at x = 97 -> surface (background)
                    // 6 dp gap on right of handle at x = 107 -> surface (background)
                    // Inactive track fill between stops at x = 125 -> secondaryContainer
                    // Stop 3 at x = 149 (in inactive track -> primary)
                    // Stop 4 at x = 196 (in inactive track -> primary)
                    assertEquals(
                        scheme.secondaryContainer,
                        bitmap.getPixel(8, cy),
                        "active stop 0 should be secondaryContainer",
                    )
                    assertEquals(
                        scheme.secondaryContainer,
                        bitmap.getPixel(55, cy),
                        "active stop 1 should be secondaryContainer",
                    )
                    assertEquals(
                        scheme.primary,
                        bitmap.getPixel(30, cy),
                        "active track should be primary",
                    )
                    assertEquals(
                        scheme.surface,
                        bitmap.getPixel(97, cy),
                        "6 dp gap left of handle should cut out track",
                    )
                    assertEquals(
                        scheme.primary,
                        bitmap.getPixel(102, cy),
                        "handle should be primary",
                    )
                    assertEquals(
                        scheme.surface,
                        bitmap.getPixel(107, cy),
                        "6 dp gap right of handle should cut out track",
                    )
                    assertEquals(
                        scheme.secondaryContainer,
                        bitmap.getPixel(125, cy),
                        "inactive track should be secondaryContainer",
                    )
                    assertEquals(
                        scheme.primary,
                        bitmap.getPixel(149, cy),
                        "inactive stop 3 should be primary",
                    )
                    assertEquals(
                        scheme.primary,
                        bitmap.getPixel(196, cy),
                        "inactive stop 4 should be primary",
                    )
                } finally {
                    bitmap.recycle()
                }

                // Drag across the whole track in small increments and confirm every reported value
                // snaps to 25-unit stops.
                app.drag(fromXDp = 2f, fromYDp = 22f, toXDp = 202f, toYDp = 22f, steps = 20)
                assertTrue(reported.isNotEmpty(), "expected discrete step updates while dragging")
                for (v in reported) {
                    val quarter = v / 25f
                    assertTrue(
                        abs(quarter - quarter.roundToInt()) < 1e-4f,
                        "value $v did not snap to a 25-unit stop",
                    )
                }
                assertEquals(100f, value, 1e-4f)
            }
    }

    @Test
    fun valueLabelAppearsAboveHandleWhileDraggingAndDisappearsOnRelease() {
        var value by signal(25f)

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                MaterialTheme {
                    Box(Modifier.padding(top = 80.dp, start = 20.dp)) {
                        Slider(
                            value = value,
                            onValueChange = { value = it },
                            valueRange = 0f..100f,
                            valueLabel = { "${it.roundToInt()}%" },
                            modifier = Modifier.width(204.dp),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNull(
                    app.findOrNull("25%"),
                    "value label must not show before dragging:\n${app.dump()}",
                )

                // Press and drag to 50% (x = 20 + 2 + 100 = 122, y = 80 + 22 = 102) without
                // releasing yet.
                val downTime = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 72f, 102f, 0)
                app.host.onTouchEvent(down)
                down.recycle()
                val move =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 16,
                        MotionEvent.ACTION_MOVE,
                        122f,
                        102f,
                        0,
                    )
                app.host.onTouchEvent(move)
                move.recycle()
                app.settle()

                val expectedLabel = "${value.roundToInt()}%"
                val labelBounds = app.findOrNull(expectedLabel)
                assertNotNull(
                    labelBounds,
                    "value label '$expectedLabel' should be visible while dragging:\n${app.dump()}",
                )
                assertTrue(
                    labelBounds.bottom <= 80f,
                    "value label should sit above the slider handle (bottom=${labelBounds.bottom})",
                )

                // Move further right to 75% (x = 172) and verify the label updates live.
                val move2 =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 32,
                        MotionEvent.ACTION_MOVE,
                        172f,
                        102f,
                        0,
                    )
                app.host.onTouchEvent(move2)
                move2.recycle()
                app.settle()
                val updatedLabel = "${value.roundToInt()}%"
                assertNotEquals(expectedLabel, updatedLabel, "value should advance on further drag")
                assertNotNull(
                    app.findOrNull(updatedLabel),
                    "value label should update live to '$updatedLabel':\n${app.dump()}",
                )

                // Release -> label exits and unmounts.
                val up =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 48,
                        MotionEvent.ACTION_UP,
                        172f,
                        102f,
                        0,
                    )
                app.host.onTouchEvent(up)
                up.recycle()
                app.settle()

                assertNull(
                    app.findOrNull(updatedLabel),
                    "value label must disappear after drag ends:\n${app.dump()}",
                )
            }
    }

    @Test
    fun disabledIgnoresTouchesAndKeysAndLiveEnableRestoresBoth() {
        var value by signal(50f)
        var enabled by signal(false)
        var finished = 0

        headless(widthDp = 300, heightDp = 120, density = 1f) {
                MaterialTheme {
                    Slider(
                        value = value,
                        onValueChange = { value = it },
                        enabled = enabled,
                        valueRange = 0f..100f,
                        steps = 3,
                        onValueChangeFinished = { finished++ },
                        modifier = Modifier.width(204.dp),
                    )
                }
            }
            .use { app ->
                app.settle()

                // Disabled: tap, drag, and keys all ignored.
                app.tap(170f, 22f)
                assertEquals(50f, value, 1e-4f)
                app.drag(fromXDp = 102f, fromYDp = 22f, toXDp = 180f, toYDp = 22f)
                assertEquals(50f, value, 1e-4f)
                app.key(KeyEvent.KEYCODE_TAB)
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                app.key(KeyEvent.KEYCODE_MOVE_END)
                assertEquals(50f, value, 1e-4f)
                assertEquals(0, finished)

                // Re-enable live: keyboard and touch both work.
                enabled = true
                app.settle()

                app.key(KeyEvent.KEYCODE_TAB)
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals(75f, value, 1e-4f)
                assertEquals(1, finished)

                app.key(KeyEvent.KEYCODE_MOVE_HOME)
                assertEquals(0f, value, 1e-4f)
                assertEquals(2, finished)

                app.tap(102f, 22f)
                assertEquals(50f, value, 1e-4f)
                assertEquals(3, finished)
            }
    }

    @Test
    fun draggingPerformsZeroLayoutRequests() {
        var value by signal(0f)

        headless(widthDp = 300, heightDp = 120, density = 1f) {
                MaterialTheme {
                    Slider(
                        value = value,
                        onValueChange = { value = it },
                        valueRange = 0f..100f,
                        modifier = Modifier.width(204.dp),
                    )
                }
            }
            .use { app ->
                app.settle()
                assertFalse(
                    app.host.isLayoutRequested,
                    "settled slider must have no pending layout",
                )

                val downTime = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 2f, 22f, 0)
                app.host.onTouchEvent(down)
                down.recycle()
                assertFalse(
                    app.host.isLayoutRequested,
                    "ACTION_DOWN on slider must not request layout",
                )

                for (step in 1..6) {
                    val x = 2f + step * 30f
                    val move =
                        MotionEvent.obtain(
                            downTime,
                            downTime + 16L * step,
                            MotionEvent.ACTION_MOVE,
                            x,
                            22f,
                            0,
                        )
                    app.host.onTouchEvent(move)
                    move.recycle()
                    assertFalse(
                        app.host.isLayoutRequested,
                        "drag move $step must not request layout",
                    )
                }
                assertTrue(value > 50f, "value should have advanced during drag, got $value")

                val up =
                    MotionEvent.obtain(
                        downTime,
                        downTime + 128L,
                        MotionEvent.ACTION_UP,
                        182f,
                        22f,
                        0,
                    )
                app.host.onTouchEvent(up)
                up.recycle()
                assertFalse(
                    app.host.isLayoutRequested,
                    "ACTION_UP on slider must not request layout",
                )
            }
    }

    @Test
    fun colorsDefaultsCopyEqualityAndLiveThemeSwitch() {
        val defaults = SliderDefaults.colors()
        assertEquals(defaults, SliderDefaults.colors())
        assertEquals(defaults.hashCode(), SliderDefaults.colors().hashCode())

        val custom = defaults.copy(activeTrackColor = 0xFF00AA00.toInt())
        assertNotEquals(defaults, custom)
        assertEquals(0xFF00AA00.toInt(), custom.activeTrackColor)

        val light = lightColorScheme()
        val dark = darkColorScheme()
        assertEquals(light.primary, defaults.resolveActiveTrackColor(light, enabled = true))
        assertEquals(
            light.secondaryContainer,
            defaults.resolveInactiveTrackColor(light, enabled = true),
        )
        assertEquals(
            light.secondaryContainer,
            defaults.resolveActiveTickColor(light, enabled = true),
        )
        assertEquals(light.primary, defaults.resolveInactiveTickColor(light, enabled = true))
        assertEquals(
            light.onSurface.withAlpha(0.38f),
            defaults.resolveThumbColor(light, enabled = false),
        )
        assertEquals(
            light.onSurface.withAlpha(0.12f),
            defaults.resolveInactiveTrackColor(light, enabled = false),
        )

        // Live theme switch recolors the rendered slider without remounting.
        var isDark by signal(false)
        headless(widthDp = 240, heightDp = 64, density = 1f) {
                MaterialTheme(colorScheme = if (isDark) dark else light) {
                    Slider(
                        value = 0.5f,
                        onValueChange = {},
                        modifier = Modifier.width(204.dp),
                    )
                }
            }
            .use { app ->
                app.settle()
                val sliderNode = app.root.child(0)
                val b1 = Bitmap.createBitmap(app.widthPx, app.heightPx, Bitmap.Config.ARGB_8888)
                val b2 = Bitmap.createBitmap(app.widthPx, app.heightPx, Bitmap.Config.ARGB_8888)
                try {
                    app.host.draw(Canvas(b1))
                    assertEquals(light.primary, b1.getPixel(30, 22))
                    assertEquals(light.secondaryContainer, b1.getPixel(150, 22))

                    isDark = true
                    app.settle()
                    assertTrue(
                        app.root.child(0) === sliderNode,
                        "theme switch must not remount Slider",
                    )
                    app.host.draw(Canvas(b2))
                    assertEquals(dark.primary, b2.getPixel(30, 22))
                    assertEquals(dark.secondaryContainer, b2.getPixel(150, 22))
                } finally {
                    b1.recycle()
                    b2.recycle()
                }
            }
    }

    @Test
    fun rangeSliderRendersThreeTrackSegmentsHandleGapsAndStopIndicators() {
        val scheme = lightColorScheme()
        var range by signal(25f..75f)

        headless(widthDp = 240, heightDp = 64, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    Box(Modifier.fillMaxSize().background(scheme.surface)) {
                        RangeSlider(
                            value = range,
                            onValueChange = { range = it },
                            valueRange = 0f..100f,
                            steps = 3, // stops at 0, 25, 50, 75, 100
                            modifier = Modifier.width(204.dp),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val bitmap = Bitmap.createBitmap(app.widthPx, app.heightPx, Bitmap.Config.ARGB_8888)
                try {
                    app.host.draw(Canvas(bitmap))
                    val cy = 22
                    // Track width = 204, outerRadius = 8, startX = 8, endX = 196, spanX = 188.
                    // Start handle center at x = 2 + 0.25 * 200 = 52 (gap [44..50] and [54..60]).
                    // End handle center at x = 2 + 0.75 * 200 = 152 (gap [144..150] and
                    // [154..160]).
                    // Stop 0 at x = 8 (in left inactive track -> primary)
                    // Left inactive track at x = 26 -> secondaryContainer
                    // Start handle at x = 52 -> primary; left gap x = 47, right gap x = 57 ->
                    // surface
                    // Active middle track at x = 80 -> primary; middle stop 2 at x = 102 ->
                    // secondaryContainer
                    // End handle at x = 152 -> primary; left gap x = 147, right gap x = 157 ->
                    // surface
                    // Right inactive track at x = 175 -> secondaryContainer
                    // Stop 4 at x = 196 (in right inactive track -> primary)
                    assertEquals(
                        scheme.primary,
                        bitmap.getPixel(8, cy),
                        "left inactive stop 0 should be primary",
                    )
                    assertEquals(
                        scheme.secondaryContainer,
                        bitmap.getPixel(26, cy),
                        "left inactive segment should be secondaryContainer",
                    )
                    assertEquals(
                        scheme.surface,
                        bitmap.getPixel(47, cy),
                        "6 dp gap left of start handle should cut out track",
                    )
                    assertEquals(
                        scheme.primary,
                        bitmap.getPixel(52, cy),
                        "start handle should be primary",
                    )
                    assertEquals(
                        scheme.surface,
                        bitmap.getPixel(57, cy),
                        "6 dp gap right of start handle should cut out track",
                    )
                    assertEquals(
                        scheme.primary,
                        bitmap.getPixel(80, cy),
                        "middle active segment should be primary",
                    )
                    assertEquals(
                        scheme.secondaryContainer,
                        bitmap.getPixel(102, cy),
                        "active stop 2 should be secondaryContainer",
                    )
                    assertEquals(
                        scheme.surface,
                        bitmap.getPixel(147, cy),
                        "6 dp gap left of end handle should cut out track",
                    )
                    assertEquals(
                        scheme.primary,
                        bitmap.getPixel(152, cy),
                        "end handle should be primary",
                    )
                    assertEquals(
                        scheme.surface,
                        bitmap.getPixel(157, cy),
                        "6 dp gap right of end handle should cut out track",
                    )
                    assertEquals(
                        scheme.secondaryContainer,
                        bitmap.getPixel(175, cy),
                        "right inactive segment should be secondaryContainer",
                    )
                    assertEquals(
                        scheme.primary,
                        bitmap.getPixel(196, cy),
                        "right inactive stop 4 should be primary",
                    )
                } finally {
                    bitmap.recycle()
                }
            }
    }

    @Test
    fun rangeSliderDualValueLabelsAppearIndependentlyOnDragAndFocus() {
        var range by signal(25f..75f)
        val startInteraction = Interaction()
        val endInteraction = Interaction()

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                MaterialTheme {
                    Box(Modifier.padding(top = 80.dp, start = 20.dp)) {
                        RangeSlider(
                            value = range,
                            onValueChange = { range = it },
                            valueRange = 0f..100f,
                            steps = 19,
                            startInteraction = startInteraction,
                            endInteraction = endInteraction,
                            valueLabel = { "${it.roundToInt()}%" },
                            modifier = Modifier.width(204.dp),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNull(app.findOrNull("25%"), "start label must be hidden at rest")
                assertNull(app.findOrNull("75%"), "end label must be hidden at rest")

                // Drag start handle from 25% (x = 72) to 40% (x = 102) without releasing.
                val t0 = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 72f, 102f, 0)
                app.host.onTouchEvent(down)
                down.recycle()
                val move = MotionEvent.obtain(t0, t0 + 16, MotionEvent.ACTION_MOVE, 102f, 102f, 0)
                app.host.onTouchEvent(move)
                move.recycle()
                app.settle()

                val startText = "${range.start.roundToInt()}%"
                val startLabel = app.findOrNull(startText)
                assertNotNull(
                    startLabel,
                    "start value label '$startText' should appear while dragging start:\n${app.dump()}",
                )
                assertTrue(startLabel.bottom <= 80f, "start value label should sit above handle")
                assertNull(
                    app.findOrNull("75%"),
                    "end value label must stay hidden while dragging start",
                )

                val up = MotionEvent.obtain(t0, t0 + 32, MotionEvent.ACTION_UP, 102f, 102f, 0)
                app.host.onTouchEvent(up)
                up.recycle()
                app.settle()
                assertNull(
                    app.findOrNull(startText),
                    "start value label must disappear after release",
                )

                // Keyboard Tab focuses start thumb -> shows start label; second Tab focuses end
                // thumb -> shows end label.
                app.key(KeyEvent.KEYCODE_TAB)
                app.settle()
                assertNotNull(
                    app.findOrNull(startText),
                    "start value label should appear on keyboard focus:\n${app.dump()}",
                )
                assertNull(app.findOrNull("75%"))

                app.key(KeyEvent.KEYCODE_TAB)
                app.settle()
                assertNull(
                    app.findOrNull(startText),
                    "start value label should hide when focus moves to end",
                )
                assertNotNull(
                    app.findOrNull("75%"),
                    "end value label should appear on keyboard focus:\n${app.dump()}",
                )
            }
    }

    @Test
    fun rangeSliderDraggingRequestsZeroLayoutsExposesLiveA11yAndLeaksZeroSubscribers() {
        val rangeSig = signal(20f..80f)
        val enabledSig = signal(true)
        var mounted by signal(true)

        headless(widthDp = 300, heightDp = 120, density = 1f) {
                MaterialTheme {
                    if (mounted) {
                        RangeSlider(
                            value = rangeSig.value,
                            onValueChange = { rangeSig.value = it },
                            enabled = enabledSig.value,
                            valueRange = 0f..100f,
                            startContentDescription = "Lower bound",
                            endContentDescription = "Upper bound",
                            modifier = Modifier.width(204.dp),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertFalse(
                    app.host.isLayoutRequested,
                    "settled RangeSlider must have no pending layout",
                )
                assertTrue(subscriberCount(rangeSig) > 0)
                assertTrue(subscriberCount(enabledSig) > 0)

                // Verify live accessibility bounds and labels on both handles.
                val sliderNode = app.root.child(0)
                val startNode = sliderNode.child(1)
                val endNode = sliderNode.child(2)
                assertEquals("Lower bound", startNode.contentDescription)
                assertEquals("Upper bound", endNode.contentDescription)
                assertEquals(listOf(20f, 0f, 80f), startNode.rangeInfo?.toList())
                assertEquals(listOf(80f, 20f, 100f), endNode.rangeInfo?.toList())

                // Drag end handle across multiple moves with zero layout requests.
                val t0 = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, 162f, 22f, 0)
                app.host.onTouchEvent(down)
                down.recycle()
                assertFalse(
                    app.host.isLayoutRequested,
                    "ACTION_DOWN on RangeSlider must not request layout",
                )

                for (step in 1..4) {
                    val move =
                        MotionEvent.obtain(
                            t0,
                            t0 + 16L * step,
                            MotionEvent.ACTION_MOVE,
                            162f - step * 15f,
                            22f,
                            0,
                        )
                    app.host.onTouchEvent(move)
                    move.recycle()
                    assertFalse(
                        app.host.isLayoutRequested,
                        "drag move $step on RangeSlider must not request layout",
                    )
                }
                val up = MotionEvent.obtain(t0, t0 + 96L, MotionEvent.ACTION_UP, 102f, 22f, 0)
                app.host.onTouchEvent(up)
                up.recycle()
                assertFalse(
                    app.host.isLayoutRequested,
                    "ACTION_UP on RangeSlider must not request layout",
                )
                assertTrue(
                    rangeSig.value.endInclusive < 60f,
                    "expected end handle to drag left, got ${rangeSig.value}",
                )
                assertEquals(rangeSig.value.endInclusive, startNode.rangeInfo?.get(2) ?: -1f, 1e-4f)

                // Unmounting releases every reactive subscriber cleanly.
                mounted = false
                app.settle()
                assertEquals(
                    0,
                    subscriberCount(rangeSig),
                    "RangeSlider leaked subscribers on value signal",
                )
                assertEquals(
                    0,
                    subscriberCount(enabledSig),
                    "RangeSlider leaked subscribers on enabled signal",
                )
            }
    }
}
