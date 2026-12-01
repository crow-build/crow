package crow.material3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PathMeasure
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import androidx.test.core.app.ApplicationProvider
import crow.color.withAlpha
import crow.motion.FrameClock
import crow.motion.Motion
import crow.runtime.Ui
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.style.style
import crow.ui.RadioGroup
import crow.ui.dp
import crow.ui.node.CrowView
import crow.ui.node.LNode
import crow.ui.setContent
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * Robolectric tests for Material 3 [Checkbox] and [RadioButton] inside [RadioGroup]: accessibility
 * roles and checked state (`AccessibilityNodeProvider`), sizes (18 dp box / 20 dp ring / 10 dp dot
 * in a 40 dp target), colors and disabled states, checkmark path reuse and draw-phase animation,
 * radio dot scale, and live theme switching.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SelectionTest {
    private class StepClock : FrameClock {
        private val pending = ArrayList<(Long) -> Unit>()
        var now = 0L

        override fun requestFrame(onFrame: (frameTimeNanos: Long) -> Unit) {
            pending += onFrame
        }

        fun frames(n: Int) =
            repeat(n) {
                now += 16_666_667L
                if (pending.isNotEmpty()) {
                    val batch = pending.toList()
                    pending.clear()
                    for (cb in batch) cb(now)
                }
            }
    }

    private val clock = StepClock()

    @Before
    fun setUp() {
        Reactivity.scheduler = Scheduler.Manual
        Motion.clock = null
        Motion.timeScale = 1f
    }

    @After
    fun tearDown() {
        clock.frames(2)
        Motion.clock = null
        Motion.timeScale = 1f
    }

    private inner class MountedHost(
        val host: CrowView,
        val root: LNode,
        val provider: AccessibilityNodeProvider,
        private val onDispose: () -> Unit,
    ) {
        fun layout(width: Int = 400, height: Int = 600) {
            host.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
            )
            host.layout(0, 0, width, height)
        }

        fun renderBitmap(width: Int = 120, height: Int = 120): Bitmap {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            host.draw(Canvas(bitmap))
            return bitmap
        }

        fun dispose() {
            onDispose()
            clock.frames(2)
        }
    }

    private fun mount(
        density: Float = 1f,
        width: Int = 400,
        height: Int = 600,
        content: @Ui () -> Unit,
    ): MountedHost {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = CrowView(context)
        host.resources.displayMetrics.density = density
        val owner = host.setContent { content() }
        flush()
        val mounted =
            MountedHost(host, host.root!!, host.accessibilityNodeProvider) { owner.dispose() }
        mounted.layout(width, height)
        return mounted
    }

    private fun AccessibilityNodeProvider.allVirtualInfos():
        List<Pair<Int, AccessibilityNodeInfo>> {
        createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
        val out = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        // Virtual view IDs are assigned monotonically starting at 1; scan recent IDs to find those
        // in this host's snapshot.
        for (id in 1..256) {
            val info = createAccessibilityNodeInfo(id) ?: continue
            out += id to info
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun AccessibilityNodeInfo.isNodeChecked(): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 36) {
            checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
        } else {
            isChecked
        }

    @Test
    fun checkmarkDrawingBuildsOnceReusesPathAndScalesLengthWithFraction() {
        val drawing = CheckmarkDrawing()
        assertNull(drawing.segment(36f, 36f, 0f))
        assertNull(drawing.segment(36f, 36f, -0.5f))
        assertNull(drawing.segment(36f, 36f, Float.NaN))
        assertNull(drawing.segment(0f, 36f, 1f))

        val half = drawing.segment(36f, 36f, 0.5f)
        assertNotNull(half)
        val halfLen = PathMeasure(half.asAndroidPath(), false).length
        assertTrue(halfLen > 0f)

        val full = drawing.segment(36f, 36f, 1f)
        assertNotNull(full)
        // Reuses the exact same segment DrawPath instance across frames so drawBehind allocates
        // nothing.
        assertSame(half, full)
        val fullLen = PathMeasure(full.asAndroidPath(), false).length
        assertEquals(drawing.length, fullLen, 0.05f)
        assertEquals(fullLen * 0.5f, halfLen, 0.25f)

        // Stroke is cached per pixel width.
        val s1 = drawing.stroke(4f)
        val s2 = drawing.stroke(4f)
        assertSame(s1, s2)
        val s3 = drawing.stroke(6f)
        assertEquals(6f, s3.width)
    }

    @Test
    fun checkboxReportsRoleCheckedSemanticsSizesAndBlocksDisabledClicks() {
        var checked by signal(false)
        var enabled by signal(true)
        val m = mount {
            MaterialTheme {
                Checkbox(
                    checked = checked,
                    onCheckedChange = { checked = it },
                    enabled = enabled,
                )
            }
        }
        try {
            val targetNode = m.root.child(0)
            val boxNode = targetNode.child(0)

            assertEquals(40, targetNode.measuredWidth)
            assertEquals(40, targetNode.measuredHeight)
            assertEquals(18, boxNode.measuredWidth)
            assertEquals(18, boxNode.measuredHeight)
            assertEquals(LNode.ROLE_CHECKBOX, targetNode.role)
            assertEquals(LNode.UNCHECKED, targetNode.checked)

            val (cbId, info0) =
                m.provider.allVirtualInfos().single {
                    it.second.className == "android.widget.CheckBox"
                }
            assertEquals("android.widget.CheckBox", info0.className)
            assertTrue(info0.isCheckable)
            assertFalse(info0.isNodeChecked())
            assertTrue(info0.isClickable)
            assertTrue(info0.isEnabled)

            // Toggling via AccessibilityNodeProvider updates both state and semantics.
            assertTrue(m.provider.performAction(cbId, AccessibilityNodeInfo.ACTION_CLICK, null))
            assertTrue(checked)
            assertEquals(LNode.CHECKED, targetNode.checked)
            val info1 = m.provider.createAccessibilityNodeInfo(cbId)!!
            assertTrue(info1.isNodeChecked())

            // Direct click unchecks it.
            targetNode.onClick!!.invoke()
            flush()
            assertFalse(checked)
            assertEquals(LNode.UNCHECKED, targetNode.checked)

            // Disabling blocks both direct clicks and accessibility ACTION_CLICK.
            enabled = false
            flush()
            val infoDisabled = m.provider.createAccessibilityNodeInfo(cbId)!!
            assertFalse(infoDisabled.isEnabled)
            assertFalse(m.provider.performAction(cbId, AccessibilityNodeInfo.ACTION_CLICK, null))
            targetNode.onClick!!.invoke()
            flush()
            assertFalse(checked)
            assertEquals(LNode.UNCHECKED, targetNode.checked)
        } finally {
            m.dispose()
        }
    }

    @Test
    fun checkboxStylesStateLayerDisabledAlphaAndLiveThemeSwitch() {
        val scheme = lightColorScheme()
        var checked by signal(false)
        var enabled by signal(true)
        val interaction = Interaction()

        val m = mount {
            MaterialTheme(colorScheme = scheme) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = { checked = it },
                    enabled = enabled,
                    interaction = interaction,
                )
            }
        }
        try {
            val targetNode = m.root.child(0)
            val boxNode = targetNode.child(0)

            // Unchecked: transparent background, 2 dp onSurfaceVariant border.
            assertEquals(0, boxNode.background)
            assertEquals(2f, boxNode.borderWidth)
            assertEquals(scheme.onSurfaceVariant, boxNode.borderColor)
            assertEquals(1f, boxNode.layerProperties()[0])

            // Press shows the 40 dp circular state-layer overlay on the target node.
            interaction.set(Interaction.PRESSED, true)
            flush()
            assertEquals(LNode.SHAPE_CIRCLE, targetNode.backgroundShape)
            assertEquals(scheme.onSurface.withAlpha(0.10f), targetNode.overlayColor)
            interaction.set(Interaction.PRESSED, false)
            flush()
            assertEquals(0, targetNode.overlayColor)

            // Checked: primary background and border.
            checked = true
            flush()
            assertEquals(scheme.primary, boxNode.background)
            assertEquals(scheme.primary, boxNode.borderColor)

            // Live theme switch recolors the checked box in place.
            val dark = darkColorScheme()
            scheme.applyFrom(dark)
            flush()
            assertEquals(dark.primary, boxNode.background)
            assertEquals(dark.primary, boxNode.borderColor)

            // Disabled dims the box to 38% alpha in the layer phase and clears the state layer.
            interaction.set(Interaction.PRESSED, true)
            enabled = false
            flush()
            assertEquals(0, targetNode.overlayColor)
            assertEquals(0.38f, boxNode.layerProperties()[0])
        } finally {
            m.dispose()
        }
    }

    @Test
    fun checkboxCheckmarkAnimatesLengthOnCheckAndFollowsThemeSwitchInDrawBehind() {
        val scheme = lightColorScheme()
        var checked by signal(false)

        // Density 2f: 40 dp target = 80x80 px, 18 dp box = 36x36 px centered at (22..58, 22..58).
        val m =
            mount(density = 2f, width = 80, height = 80) {
                MaterialTheme(colorScheme = scheme) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { checked = it },
                    )
                }
            }
        try {
            fun countPixels(bmp: Bitmap, color: Int): Int {
                var count = 0
                for (y in 22 until 58) {
                    for (x in 22 until 58) {
                        if (bmp.getPixel(x, y) == color) count++
                    }
                }
                return count
            }

            // Unchecked: 0 checkmark pixels, hollow interior.
            val bmpUnchecked = m.renderBitmap(80, 80)
            assertEquals(0, countPixels(bmpUnchecked, scheme.onPrimary))
            assertEquals(0, bmpUnchecked.getPixel(40, 40))

            // Enable frame clock and check: checkmark path length animates from 0 to 1.
            Motion.clock = clock
            checked = true
            flush()

            // Mid-animation (2 frames = ~33 ms into the 200 ms effects spring): partial checkmark.
            clock.frames(2)
            val midCount = countPixels(m.renderBitmap(80, 80), scheme.onPrimary)

            // Settled (60 frames = 1 s): full checkmark and primary box.
            clock.frames(60)
            val bmpChecked = m.renderBitmap(80, 80)
            val fullCount = countPixels(bmpChecked, scheme.onPrimary)
            assertTrue(
                midCount in 1 until fullCount,
                "expected 0 < midCount ($midCount) < fullCount ($fullCount)",
            )
            // Box corner interior (e.g. (28, 28), away from the checkmark stroke) is filled with
            // primary.
            assertEquals(scheme.primary, bmpChecked.getPixel(28, 28))

            // Live theme switch to dark recolors both box and checkmark in the draw phase.
            val dark = darkColorScheme()
            scheme.applyFrom(dark)
            flush()
            clock.frames(60)
            val bmpDark = m.renderBitmap(80, 80)
            assertEquals(dark.primary, bmpDark.getPixel(28, 28))
            assertEquals(fullCount, countPixels(bmpDark, dark.onPrimary))

            // Unchecking animates the checkmark back out to 0 pixels.
            checked = false
            flush()
            clock.frames(60)
            val bmpUncheckedAgain = m.renderBitmap(80, 80)
            assertEquals(0, countPixels(bmpUncheckedAgain, dark.onPrimary))
        } finally {
            m.dispose()
        }
    }

    @Test
    fun radioGroupAndRadioButtonReportRoleCheckedGroupSemanticsAndExclusivity() {
        var selectedIndex by signal(0)
        val m = mount {
            MaterialTheme {
                RadioGroup {
                    RadioButton(selected = selectedIndex == 0, onClick = { selectedIndex = 0 })
                    RadioButton(selected = selectedIndex == 1, onClick = { selectedIndex = 1 })
                    RadioButton(
                        selected = selectedIndex == 2,
                        onClick = { selectedIndex = 2 },
                        enabled = false,
                    )
                }
            }
        }
        try {
            val groupNode = m.root.child(0)
            val radio0 = groupNode.child(0)
            val radio1 = groupNode.child(1)
            val radio2 = groupNode.child(2)

            assertEquals(LNode.ROLE_RADIO_GROUP, groupNode.role)
            assertEquals(LNode.ROLE_RADIO, radio0.role)
            assertEquals(LNode.ROLE_RADIO, radio1.role)
            assertEquals(LNode.ROLE_RADIO, radio2.role)

            // Sizes: 40 dp target, 20 dp ring, 10 dp dot.
            val ring0 = radio0.child(0)
            val dot0 = ring0.child(0)
            assertEquals(40, radio0.measuredWidth)
            assertEquals(40, radio0.measuredHeight)
            assertEquals(20, ring0.measuredWidth)
            assertEquals(20, ring0.measuredHeight)
            assertEquals(10, dot0.measuredWidth)
            assertEquals(10, dot0.measuredHeight)

            assertEquals(LNode.CHECKED, radio0.checked)
            assertEquals(LNode.UNCHECKED, radio1.checked)
            assertEquals(LNode.UNCHECKED, radio2.checked)

            val infos = m.provider.allVirtualInfos()
            val (_, groupInfo) = infos.single { it.second.className == "android.widget.RadioGroup" }
            assertEquals("android.widget.RadioGroup", groupInfo.className)
            assertEquals(3, groupInfo.childCount)

            val radios = infos.filter { it.second.className == "android.widget.RadioButton" }
            assertEquals(3, radios.size)
            val (id0, info0) = radios[0]
            val (id1, info1) = radios[1]
            val (id2, info2) = radios[2]
            assertEquals("android.widget.RadioButton", info0.className)
            assertTrue(info0.isCheckable)
            assertTrue(info0.isNodeChecked())
            assertFalse(info1.isNodeChecked())
            assertFalse(info2.isEnabled)

            // Clicking radio1 via accessibility selects radio1 and deselects radio0.
            assertTrue(m.provider.performAction(id1, AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(1, selectedIndex)
            assertEquals(LNode.UNCHECKED, radio0.checked)
            assertEquals(LNode.CHECKED, radio1.checked)
            assertFalse(m.provider.createAccessibilityNodeInfo(id0)!!.isNodeChecked())
            assertTrue(m.provider.createAccessibilityNodeInfo(id1)!!.isNodeChecked())

            // Clicking an already-selected radio button keeps it selected.
            radio1.onClick!!.invoke()
            flush()
            assertEquals(1, selectedIndex)
            assertEquals(LNode.CHECKED, radio1.checked)

            // Clicking the disabled radio2 does not change selection.
            assertFalse(m.provider.performAction(id2, AccessibilityNodeInfo.ACTION_CLICK, null))
            radio2.onClick!!.invoke()
            flush()
            assertEquals(1, selectedIndex)
        } finally {
            m.dispose()
        }
    }

    @Test
    fun radioButtonStylesDotScaleDisabledColorsAndLiveThemeSwitch() {
        val scheme = lightColorScheme()
        var selected by signal(false)
        var enabled by signal(true)
        val interaction = Interaction()

        val m = mount {
            MaterialTheme(colorScheme = scheme) {
                RadioButton(
                    selected = selected,
                    onClick = { selected = true },
                    enabled = enabled,
                    interaction = interaction,
                )
            }
        }
        try {
            val targetNode = m.root.child(0)
            val ringNode = targetNode.child(0)
            val dotNode = ringNode.child(0)

            // Unselected: 2 dp onSurfaceVariant circle ring; dot scaled and faded to 0.
            assertEquals(LNode.SHAPE_CIRCLE, ringNode.borderShape)
            assertEquals(2f, ringNode.borderWidth)
            assertEquals(scheme.onSurfaceVariant, ringNode.borderColor)
            assertEquals(0f, dotNode.layerProperties()[0]) // alpha
            assertEquals(0f, dotNode.layerProperties()[3]) // scaleX

            // Pressing shows the 40 dp circular state-layer overlay.
            interaction.set(Interaction.PRESSED, true)
            flush()
            assertEquals(scheme.onSurface.withAlpha(0.10f), targetNode.overlayColor)
            interaction.set(Interaction.PRESSED, false)
            flush()

            // Selecting switches the ring to primary and scales/fades the dot to 1.
            selected = true
            flush()
            assertEquals(scheme.primary, ringNode.borderColor)
            assertEquals(scheme.primary, dotNode.background)
            assertEquals(1f, dotNode.layerProperties()[0])
            assertEquals(1f, dotNode.layerProperties()[3])

            // Live theme switch updates selected ring and dot in place.
            val dark = darkColorScheme()
            scheme.applyFrom(dark)
            flush()
            assertEquals(dark.primary, ringNode.borderColor)
            assertEquals(dark.primary, dotNode.background)

            // Disabled while selected: both ring and dot use onSurface at 38%, dot stays at scale
            // 1.
            enabled = false
            flush()
            val expectedDisabled = dark.onSurface.withAlpha(0.38f)
            assertEquals(expectedDisabled, ringNode.borderColor)
            assertEquals(expectedDisabled, dotNode.background)
            assertEquals(1f, dotNode.layerProperties()[3])

            // Disabled while unselected: ring stays onSurface at 38%, dot scales to 0.
            selected = false
            flush()
            assertEquals(expectedDisabled, ringNode.borderColor)
            assertEquals(0f, dotNode.layerProperties()[3])
        } finally {
            m.dispose()
        }
    }

    @Test
    fun customStylesComposeWithCheckboxAndRadioDefaults() {
        val scheme = lightColorScheme()
        val customBox =
            CheckboxDefaults.Box +
                style {
                    selected {
                        background { MaterialTheme.colorScheme.tertiary }
                        border(2.dp) { MaterialTheme.colorScheme.tertiary }
                    }
                }
        val customRing =
            RadioButtonDefaults.Ring +
                style {
                    selected { border(2.dp) { MaterialTheme.colorScheme.tertiary } }
                }
        val m = mount {
            MaterialTheme(colorScheme = scheme) {
                Checkbox(checked = true, onCheckedChange = {}, style = customBox)
                RadioButton(selected = true, onClick = {}, ringStyle = customRing)
            }
        }
        try {
            val boxNode = m.root.child(0).child(0)
            val ringNode = m.root.child(1).child(0)
            assertEquals(scheme.tertiary, boxNode.background)
            assertEquals(scheme.tertiary, boxNode.borderColor)
            assertEquals(abs(2f - boxNode.borderWidth) < 0.01f, true)
            assertEquals(scheme.tertiary, ringNode.borderColor)
        } finally {
            m.dispose()
        }
    }
}
