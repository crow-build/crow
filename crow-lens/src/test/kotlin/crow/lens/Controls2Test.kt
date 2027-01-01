@file:OptIn(crow.signals.SignalInspection::class)

package crow.lens

import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.style.Interaction
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.node.LNode
import crow.ui.test.headless
import crow.ui.width
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Controls2Test {

    @Test
    fun sliderDragsSnapsAndRendersLeadingTrailingSlots() {
        var continuous by signal(0f)
        var stepped by signal(0f)
        var finished = 0

        headless(widthDp = 320, heightDp = 240, density = 1f) {
                LensTheme {
                    Column(Modifier.width(260.dp)) {
                        Slider(
                            value = continuous,
                            onValueChange = { continuous = it },
                            onValueChangeFinished = { finished++ },
                            leading = { Text("Min") },
                            trailing = { Text("Max") },
                        )
                        Slider(
                            value = stepped,
                            onValueChange = { stepped = it },
                            valueRange = 0f..100f,
                            steps = 3,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val minBounds = app.find("Min")
                val maxBounds = app.find("Max")
                assertTrue(
                    maxBounds.left > minBounds.right,
                    "trailing slot should sit to the right of leading slot",
                )

                // Drag the continuous slider from near its left edge rightward.
                val sliderY = minBounds.centerY
                app.drag(
                    fromXDp = minBounds.right + 20f,
                    fromYDp = sliderY,
                    toXDp = maxBounds.left - 20f,
                    toYDp = sliderY,
                )
                assertTrue(
                    continuous > 0.5f,
                    "expected continuous slider to advance, got $continuous",
                )
                assertEquals(1, finished)

                // Drag the stepped slider below it.
                val steppedY = minBounds.bottom + 24f
                app.drag(
                    fromXDp = 20f,
                    fromYDp = steppedY,
                    toXDp = 150f,
                    toYDp = steppedY,
                    steps = 12,
                )
                assertTrue(stepped > 0f, "expected stepped slider to advance, got $stepped")
                val stepIndex = stepped / 25f
                assertTrue(
                    abs(stepIndex - kotlin.math.round(stepIndex)) < 1e-3f,
                    "expected stepped value on 25-unit grid, got $stepped",
                )
            }
    }

    @Test
    fun rangeSliderDragsStepsKeyboardFocusesExposesLiveBoundsAndLeaksZeroSubscribers() {
        val rangeSig = signal(25f..75f)
        val enabledSig = signal(true)
        var mounted by signal(true)
        var finished = 0
        val startInteraction = Interaction()
        val endInteraction = Interaction()

        headless(widthDp = 320, heightDp = 240, density = 1f) {
                LensTheme {
                    if (mounted) {
                        Column(Modifier.width(260.dp)) {
                            RangeSlider(
                                value = rangeSig.value,
                                onValueChange = { rangeSig.value = it },
                                enabled = enabledSig.value,
                                valueRange = 0f..100f,
                                steps = 3, // stops at 0, 25, 50, 75, 100
                                onValueChangeFinished = { finished++ },
                                startInteraction = startInteraction,
                                endInteraction = endInteraction,
                                leading = { Text("Low") },
                                trailing = { Text("High") },
                                startContentDescription = "Minimum value",
                                endContentDescription = "Maximum value",
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val lowBounds = app.find("Low")
                val highBounds = app.find("High")
                assertTrue(
                    highBounds.left > lowBounds.right,
                    "trailing slot should sit to the right of leading slot",
                )

                val startThumb = app.find("Minimum value")
                val endThumb = app.find("Maximum value")
                assertTrue(
                    endThumb.left > startThumb.left,
                    "end thumb should sit to the right of start thumb",
                )

                // Accessibility role and live bounds on both thumbs.
                val sliders = app.findAll { it.role == LNode.ROLE_SLIDER }
                assertEquals(2, sliders.size)
                val dump = app.dump()
                assertTrue(
                    "range=25[0..75]" in dump,
                    "start thumb should expose live upper bound 75:\n$dump",
                )
                assertTrue(
                    "range=75[25..100]" in dump,
                    "end thumb should expose live lower bound 25:\n$dump",
                )

                // Drag start thumb rightward -> snaps to 50 and updates range without crossing 75.
                app.drag(
                    fromXDp = startThumb.centerX,
                    fromYDp = startThumb.centerY,
                    toXDp = (startThumb.centerX + endThumb.centerX) * 0.5f,
                    toYDp = startThumb.centerY,
                )
                assertEquals(50f, rangeSig.value.start, 1e-3f)
                assertEquals(75f, rangeSig.value.endInclusive, 1e-3f)
                assertEquals(1, finished)

                // Keyboard Tab focuses start thumb (FOCUS_VISIBLE set), arrow steps back to 25;
                // second Tab focuses end thumb, arrow steps up to 100.
                app.key(KeyEvent.KEYCODE_TAB)
                assertTrue(startInteraction.has(Interaction.FOCUS_VISIBLE))
                app.key(KeyEvent.KEYCODE_DPAD_LEFT)
                assertEquals(25f, rangeSig.value.start, 1e-3f)
                assertEquals(2, finished)

                app.key(KeyEvent.KEYCODE_TAB)
                assertTrue(endInteraction.has(Interaction.FOCUS_VISIBLE))
                app.key(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals(100f, rangeSig.value.endInclusive, 1e-3f)
                assertEquals(3, finished)

                // Unmounting leaks zero subscribers on caller signals.
                mounted = false
                app.settle()
                assertEquals(
                    0,
                    subscriberCount(rangeSig),
                    "Lens RangeSlider leaked subscribers on value signal",
                )
                assertEquals(
                    0,
                    subscriberCount(enabledSig),
                    "Lens RangeSlider leaked subscribers on enabled signal",
                )
            }
    }

    @Test
    fun stepperTapsClampToRangeAndRepeatsWhileHeld() {
        var count by signal(2)

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                LensTheme {
                    Stepper(
                        value = count,
                        onValueChange = { count = it },
                        range = 0..10,
                        step = 1,
                    )
                }
            }
            .use { app ->
                app.settle()
                app.tap("Increase")
                assertEquals(3, count)
                app.tap("Decrease")
                assertEquals(2, count)

                // Hold Increase: initial delay is 400 ms, then every 80 ms.
                val plus = app.find("Increase")
                val px = plus.centerX * app.density
                val py = plus.centerY * app.density
                val downTime = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0)
                app.host.onTouchEvent(down)
                down.recycle()
                app.frame(dtMillis = 0L)

                // Before 400 ms: no repeat yet.
                app.frame(dtMillis = 350L)
                assertEquals(2, count, "should not repeat before 400 ms initial delay")

                // Cross 400 ms (at 410 ms): first repeat fires.
                app.frame(dtMillis = 60L)
                assertEquals(3, count, "first repeat should fire at 400 ms")

                // Every 80 ms thereafter: repeats increment.
                app.frame(dtMillis = 80L)
                assertEquals(4, count, "second repeat should fire after +80 ms")
                app.frame(dtMillis = 80L)
                assertEquals(5, count, "third repeat should fire after another +80 ms")

                // Release: must NOT add a duplicate click step, and must stop repeating.
                val up =
                    MotionEvent.obtain(
                        downTime,
                        SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_UP,
                        px,
                        py,
                        0,
                    )
                app.host.onTouchEvent(up)
                up.recycle()
                app.frame(dtMillis = 0L)
                assertEquals(5, count, "releasing after repeats must not fire an extra click step")

                app.frame(dtMillis = 200L)
                assertEquals(5, count, "released stepper must stop repeating")

                // Clamping at lower bound.
                count = 0
                app.settle()
                app.tap("Decrease")
                assertEquals(0, count, "Decrease at min must stay at min")
            }
    }

    @Test
    fun progressBarDeterminateAndIndeterminateExposeProgressSemantics() {
        var progress by signal(0.3f)

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                LensTheme {
                    Column(Modifier.width(200.dp)) {
                        ProgressBar(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        ProgressBar(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            .use { app ->
                app.frames(2)
                val dump1 = app.dump()
                assertTrue(
                    "range=0.3/0.0..1.0" in dump1 || "range=0.3" in dump1,
                    "determinate bar should expose range:\n$dump1",
                )
                assertTrue(
                    "role=progress" in dump1,
                    "progress bars should expose progress role:\n$dump1",
                )

                progress = 0.8f
                app.frames(2)
                val dump2 = app.dump()
                assertTrue(
                    "range=0.8" in dump2,
                    "determinate bar range should update live:\n$dump2",
                )
            }
    }

    @Test
    fun activityIndicatorRotatesInLayerPhaseWithZeroMeasures() {
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                LensTheme {
                    ActivityIndicator(size = 24.dp)
                }
            }
            .use { app ->
                app.frames(1)
                val dumpStart = app.dump()
                assertTrue(
                    "role=progress" in dumpStart,
                    "ActivityIndicator should expose progress role:\n$dumpStart",
                )
                assertFalse(app.host.isLayoutRequested)

                // Step through several frames (total ~320 ms) and confirm zero layout requests
                // while spoke layer alphas advance.
                repeat(20) {
                    app.frame(dtMillis = 16L)
                    assertFalse(
                        app.host.isLayoutRequested,
                        "ActivityIndicator tick must not request layout",
                    )
                }
                val dumpLater = app.dump()
                assertTrue(
                    dumpLater != dumpStart,
                    "ActivityIndicator should turn in the layer phase:\n$dumpLater",
                )
            }
    }

    @Test
    fun checkboxTogglesAndRespectsDisabled() {
        var agreed by signal(false)
        var locked by signal(false)

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                LensTheme {
                    Column {
                        Checkbox(
                            checked = agreed,
                            onCheckedChange = { agreed = it },
                            label = "Accept terms",
                        )
                        Checkbox(
                            checked = locked,
                            onCheckedChange = { locked = it },
                            enabled = false,
                            label = "Locked",
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val boxes = app.findAll { it.role == LNode.ROLE_CHECKBOX }
                assertEquals(2, boxes.size)

                app.tap("Accept terms")
                assertTrue(agreed)
                app.settle()
                app.tap("Accept terms")
                assertFalse(agreed)

                app.tap("Locked")
                assertFalse(locked, "disabled checkbox must not toggle")
            }
    }

    @Test
    fun radioGroupAndRadioItemsSelectExclusively() {
        var choice by signal("Small")

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                LensTheme {
                    RadioGroup {
                        RadioItem(
                            selected = choice == "Small",
                            onClick = { choice = "Small" },
                            label = "Small",
                        )
                        RadioItem(
                            selected = choice == "Medium",
                            onClick = { choice = "Medium" },
                            label = "Medium",
                        )
                        RadioItem(
                            selected = choice == "Large",
                            onClick = { choice = "Large" },
                            enabled = false,
                            label = "Large",
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val groups = app.findAll { it.role == LNode.ROLE_RADIO_GROUP }
                val radios = app.findAll { it.role == LNode.ROLE_RADIO }
                assertEquals(1, groups.size)
                assertEquals(3, radios.size)

                app.tap("Medium")
                assertEquals("Medium", choice)
                app.settle()
                app.tap("Large")
                assertEquals("Medium", choice, "disabled RadioItem must not select")
            }
    }

    @Test
    fun aSlidersFillRunsOutAtItsEndsAndMeetsTheThumbBetweenThem() {
        val width = 300f
        val radius = 20f
        assertEquals(0f, sliderFillEdge(0f, width, radius), "nothing shows through at the start")
        assertEquals(width, sliderFillEdge(1f, width, radius), "the track is full at the end")
        assertEquals(150f, sliderFillEdge(0.5f, width, radius), 0.01f)
        var last = 0f
        for (i in 1..100) {
            val edge = sliderFillEdge(i / 100f, width, radius)
            val center = radius + i / 100f * (width - 2 * radius)
            assertTrue(edge > last, "at $i the fill went back")
            assertTrue(kotlin.math.abs(edge - center) <= radius + 0.01f, "at $i it left the thumb")
            last = edge
        }
    }

    @Test
    fun aLiftedLensIsDrawnByLightInTheDarkAndByALineInTheLight() {
        fun lens(dark: Boolean): crow.ui.GlassStyle {
            lateinit var style: crow.ui.GlassStyle
            headless { LensTheme(dark = dark) { style = clearLens(lift = 1f, lip = 9f) } }
                .use { it.settle() }
            return style
        }
        assertEquals(0, lens(dark = true).outline)
        assertTrue(lens(dark = true).fresnel > 0f)
        assertTrue(lens(dark = false).outline ushr 24 > 0)
        assertEquals(0f, lens(dark = false).fresnel)
    }
}
