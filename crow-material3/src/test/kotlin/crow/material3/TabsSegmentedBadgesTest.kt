package crow.material3

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import crow.motion.FrameClock
import crow.motion.Motion
import crow.runtime.Ui
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.LocalContentColor
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.RectangleShape
import crow.ui.RoundedCornerShape
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.dp
import crow.ui.node.CrowView
import crow.ui.node.LNode
import crow.ui.setContent
import crow.ui.size
import crow.ui.test.headless
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Before
import org.junit.Test as JUnitTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * Robolectric tests for Material 3 tabs ([PrimaryTabRow], [SecondaryTabRow], [Tab]), segmented
 * buttons ([SingleChoiceSegmentedButtonRow], [MultiChoiceSegmentedButtonRow], [SegmentedButton]),
 * and badges ([Badge], [BadgedBox]).
 */
@RunWith(RobolectricTestRunner::class)
class TabsSegmentedBadgesTest {
    @Before
    fun manualScheduler() {
        Reactivity.scheduler = Scheduler.Manual
    }

    private fun mount(
        widthPx: Int = 360,
        heightPx: Int = 400,
        density: Float = 1f,
        content: @Ui () -> Unit,
    ): Triple<CrowView, LNode, () -> Unit> {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val host = CrowView(context)
        host.resources.displayMetrics.density = density
        val owner = host.setContent { content() }
        flush()
        val root = host.root!!
        host.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, widthPx, heightPx)
        // Flush callbacks fired by onSizeChanged after placement.
        flush()
        return Triple(host, root) { owner.dispose() }
    }

    private fun LNode.collect(predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        fun walk(n: LNode) {
            if (predicate(n)) out += n
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(this)
        return out
    }

    private fun findOriginIn(root: LNode, target: LNode): Pair<Int, Int>? {
        fun walk(n: LNode, ox: Int, oy: Int): Pair<Int, Int>? {
            val nx = ox + n.x
            val ny = oy + n.y
            if (n === target) return nx to ny
            for (i in 0 until n.childCount) {
                walk(n.child(i), nx, ny)?.let {
                    return it
                }
            }
            return null
        }
        return walk(root, 0, 0)
    }

    // --- Pure geometry tests ----------------------------------------------------------------

    @JUnitTest
    fun indicatorTargetAndLayerTransformPlaceEdgesExactly() {
        assertNull(tabIndicatorTarget(0, 3, listOf(40, 60, 80), 0, true, 24f))
        assertNull(tabIndicatorTarget(300, 0, emptyList(), 0, true, 24f))
        assertNull(tabIndicatorTarget(300, 3, listOf(40, 60, 80), 3, true, 24f))

        // Primary: content width clamped to [24, tabWidth], centered in tab slot.
        val p0 =
            tabIndicatorTarget(
                300,
                3,
                listOf(12, 60, 140),
                0,
                matchContentSize = true,
                minIndicatorWidthPx = 24f,
            )!!
        assertEquals(50f, p0.centerPx)
        assertEquals(24f, p0.widthPx) // clamped up to min 24

        val p1 =
            tabIndicatorTarget(
                300,
                3,
                listOf(12, 60, 140),
                1,
                matchContentSize = true,
                minIndicatorWidthPx = 24f,
            )!!
        assertEquals(150f, p1.centerPx)
        assertEquals(60f, p1.widthPx)

        val p2 =
            tabIndicatorTarget(
                300,
                3,
                listOf(12, 60, 140),
                2,
                matchContentSize = true,
                minIndicatorWidthPx = 24f,
            )!!
        assertEquals(250f, p2.centerPx)
        assertEquals(100f, p2.widthPx) // clamped down to tabWidth

        // Secondary: full tab width.
        val s1 =
            tabIndicatorTarget(
                300,
                3,
                listOf(12, 60, 140),
                1,
                matchContentSize = false,
                minIndicatorWidthPx = 24f,
            )!!
        assertEquals(150f, s1.centerPx)
        assertEquals(100f, s1.widthPx)

        // Verify layer transform places visual left/right edges at [center - w/2, center + w/2].
        val baseW = 48f
        for (t in listOf(p0, p1, p2, s1)) {
            val sx = indicatorScaleX(t.widthPx, baseW)
            val tx = indicatorTranslationX(t.centerPx, baseW)
            val left = tx + baseW * 0.5f * (1f - sx)
            val right = tx + baseW * 0.5f * (1f + sx)
            assertTrue(abs(left - (t.centerPx - t.widthPx * 0.5f)) < 1e-4f)
            assertTrue(abs(right - (t.centerPx + t.widthPx * 0.5f)) < 1e-4f)
        }
    }

    @JUnitTest
    fun segmentedItemShapesMatchPositionForAllCounts() {
        val pill = RoundedCornerShape(20.dp)
        assertEquals(pill, SegmentedButtonDefaults.itemShape(0, 1))

        assertEquals(
            RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp),
            SegmentedButtonDefaults.itemShape(0, 2),
        )
        assertEquals(
            RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp),
            SegmentedButtonDefaults.itemShape(1, 2),
        )

        assertEquals(
            RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp),
            SegmentedButtonDefaults.itemShape(0, 3),
        )
        assertEquals(RectangleShape, SegmentedButtonDefaults.itemShape(1, 3))
        assertEquals(
            RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp),
            SegmentedButtonDefaults.itemShape(2, 3),
        )

        assertEquals(RectangleShape, SegmentedButtonDefaults.itemShape(1, 4))
        assertEquals(RectangleShape, SegmentedButtonDefaults.itemShape(2, 4))
    }

    @JUnitTest
    fun badgedBoxOffsetsMatchSmallAndLargeBadges() {
        // 24x24 icon with 6x6 small dot badge -> flush top-end (18, 0).
        assertEquals(18f, badgedBoxTranslationX(24, 24, 6, 6))
        assertEquals(0f, badgedBoxTranslationY(24, 6, 6))

        // 24x24 icon with 16x16 large badge -> overlap 6 px, rise 4 px.
        assertEquals(18f, badgedBoxTranslationX(24, 24, 16, 16))
        assertEquals(-4f, badgedBoxTranslationY(24, 16, 16))

        // Same proportions at 3x density (72x72 icon, 48x48 badge -> overlap 18 px, rise 12 px).
        assertEquals(54f, badgedBoxTranslationX(72, 72, 48, 48))
        assertEquals(-12f, badgedBoxTranslationY(72, 48, 48))
    }

    // --- Tabs Robolectric tests -------------------------------------------------------------

    @JUnitTest
    fun primaryTabRowExposesTabSelectedSemanticsAndSlidesSingleIndicatorInLayerPhase() {
        val prevClock = Motion.clock
        val prevScale = Motion.timeScale
        var pendingFrame: ((Long) -> Unit)? = null
        Motion.clock = FrameClock { cb -> pendingFrame = cb }
        Motion.timeScale = 1f

        val scheme = lightColorScheme()
        var selected by signal(0)
        val (_, root, dispose) =
            mount(widthPx = 300, heightPx = 200, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    PrimaryTabRow(selectedTabIndex = selected) {
                        Tab(
                            selected = selected == 0,
                            onClick = { selected = 0 },
                            text = { Text("A") },
                        )
                        Tab(
                            selected = selected == 1,
                            onClick = { selected = 1 },
                            text = { Text("Explore") },
                        )
                        Tab(
                            selected = selected == 2,
                            onClick = { selected = 2 },
                            enabled = false,
                            text = { Text("Off") },
                        )
                    }
                }
            }
        try {
            val tabs = root.collect { it.role == LNode.ROLE_TAB }
            assertEquals(3, tabs.size)

            // Tabs report selected (never checked) with equal widths (300 / 3 = 100 px) and 48 dp
            // height.
            for (t in tabs) {
                assertEquals(LNode.NOT_CHECKABLE, t.checked)
                assertEquals(100, t.measuredWidth)
                assertEquals(48, t.measuredHeight)
            }
            assertTrue(tabs[0].selected)
            assertFalse(tabs[1].selected)
            assertFalse(tabs[2].selected)

            // Exactly one indicator node (height = 3 dp, primary background).
            val indicators = root.collect {
                it.measuredHeight == 3 && it.background == scheme.primary
            }
            assertEquals(1, indicators.size)
            val indicator = indicators.single()

            // First layout snaps cleanly with no animation running.
            assertNull(pendingFrame, "Indicator must snap on first frame without animating")
            val p0 = indicator.layerProperties()
            assertEquals(1f, p0[0]) // alpha
            val center0 = p0[1] + indicator.measuredWidth * 0.5f
            val width0 = p0[3] * indicator.measuredWidth
            assertTrue(abs(center0 - 50f) < 0.5f, "Initial center should be 50, was $center0")
            assertTrue(
                width0 in 24f..100f,
                "Primary indicator width should be in [24, 100], was $width0",
            )

            // Disabled tab ignores clicks.
            tabs[2].onClick!!.invoke()
            flush()
            assertEquals(0, selected)

            // Tapping tab 1 switches selection semantics and starts a spring animation on the
            // single indicator.
            tabs[1].onClick!!.invoke()
            flush()
            assertEquals(1, selected)
            assertFalse(tabs[0].selected)
            assertTrue(tabs[1].selected)
            assertEquals(LNode.NOT_CHECKABLE, tabs[1].checked)
            assertNotNull(pendingFrame, "Switching tabs should start the indicator spring")

            // Step animation frames until settled.
            var now = 0L
            repeat(80) {
                val cb = pendingFrame ?: return@repeat
                pendingFrame = null
                now += 16_000_000L
                cb(now)
            }
            val p1 = indicator.layerProperties()
            val center1 = p1[1] + indicator.measuredWidth * 0.5f
            val width1 = p1[3] * indicator.measuredWidth
            assertTrue(abs(center1 - 150f) < 1f, "Settled center should be 150, was $center1")
            assertTrue(
                width1 >= width0,
                "Longer label 'Explore' should have >= width than 'A' ($width1 vs $width0)",
            )

            // Theme switch recolors container and indicator in place.
            val dark = darkColorScheme()
            scheme.applyFrom(dark)
            flush()
            assertEquals(dark.primary, indicator.background)
        } finally {
            Motion.clock = prevClock
            Motion.timeScale = prevScale
            dispose()
        }
    }

    @JUnitTest
    fun secondaryTabRowIndicatorSpansFullTabWidthAndIconTextTabIs64Dp() {
        Motion.clock = null // snap immediately
        val scheme = lightColorScheme()
        var selected by signal(1)
        val (_, root, dispose) =
            mount(widthPx = 300, heightPx = 200, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    SecondaryTabRow(selectedTabIndex = selected) {
                        Tab(
                            selected = selected == 0,
                            onClick = { selected = 0 },
                            text = { Text("Home") },
                            icon = { Text("⌂") },
                        )
                        Tab(
                            selected = selected == 1,
                            onClick = { selected = 1 },
                            text = { Text("Saved") },
                            icon = { Text("★") },
                        )
                    }
                }
            }
        try {
            val tabs = root.collect { it.role == LNode.ROLE_TAB }
            assertEquals(2, tabs.size)
            assertEquals(64, tabs[0].measuredHeight)
            assertEquals(64, tabs[1].measuredHeight)
            assertFalse(tabs[0].selected)
            assertTrue(tabs[1].selected)

            val indicator =
                root.collect { it.measuredHeight == 2 && it.background == scheme.primary }.single()
            val props = indicator.layerProperties()
            val center = props[1] + indicator.measuredWidth * 0.5f
            val width = props[3] * indicator.measuredWidth
            // Tab 1 spans [150, 300] -> center = 225, full width = 150.
            assertTrue(abs(center - 225f) < 0.5f, "Secondary center expected 225, got $center")
            assertTrue(
                abs(width - 150f) < 0.5f,
                "Secondary indicator width expected 150, got $width",
            )
        } finally {
            dispose()
        }
    }

    // --- Segmented buttons Robolectric tests ------------------------------------------------

    @JUnitTest
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun singleChoiceSegmentedButtonRowExposesRadioGroupSemanticsAndDrawsCheckmark() {
        val prevClock = Motion.clock
        val prevScale = Motion.timeScale
        var pendingFrame: ((Long) -> Unit)? = null
        Motion.clock = FrameClock { cb -> pendingFrame = cb }
        Motion.timeScale = 1f
        val scheme = lightColorScheme()
        var selected by signal(0)
        val (host, root, dispose) =
            mount(widthPx = 300, heightPx = 120, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    SingleChoiceSegmentedButtonRow {
                        val options = listOf("Day", "Week", "Month")
                        options.forEachIndexed { index, label ->
                            SegmentedButton(
                                selected = selected == index,
                                onClick = { selected = index },
                                shape = SegmentedButtonDefaults.itemShape(index, options.size),
                                enabled = index != 2,
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }
        try {
            val groups = root.collect { it.role == LNode.ROLE_RADIO_GROUP }
            assertEquals(1, groups.size)

            val buttons = root.collect { it.role == LNode.ROLE_RADIO }
            assertEquals(3, buttons.size)
            for (b in buttons) {
                assertEquals(40, b.measuredHeight)
                assertEquals(100, b.measuredWidth)
            }
            assertEquals(LNode.CHECKED, buttons[0].checked)
            assertEquals(LNode.UNCHECKED, buttons[1].checked)
            assertEquals(LNode.UNCHECKED, buttons[2].checked)
            assertEquals(scheme.secondaryContainer, buttons[0].background)
            assertEquals(0, buttons[1].background)

            // Selected segment has the 18x18 checkmark node; unselected segment does not.
            assertEquals(
                1,
                buttons[0].collect { it.measuredWidth == 18 && it.measuredHeight == 18 }.size,
            )
            assertEquals(
                0,
                buttons[1].collect { it.measuredWidth == 18 && it.measuredHeight == 18 }.size,
            )

            // Draw into a bitmap and verify the checkmark renders non-background pixels inside the
            // first segment.
            val bmp = Bitmap.createBitmap(300, 120, Bitmap.Config.ARGB_8888)
            host.draw(AndroidCanvas(bmp))
            val checkNode =
                buttons[0].collect { it.measuredWidth == 18 && it.measuredHeight == 18 }.single()
            val (cx, cy) = findOriginIn(root, checkNode)!!
            var nonBgPixels = 0
            for (py in cy until cy + 18) {
                for (px in cx until cx + 18) {
                    val c = bmp.getPixel(px, py)
                    if (c != scheme.secondaryContainer && c != 0) nonBgPixels++
                }
            }
            assertTrue(
                nonBgPixels > 0,
                "Selected checkmark should draw pixels over secondaryContainer",
            )

            // Disabled third segment ignores clicks.
            buttons[2].onClick!!.invoke()
            flush()
            assertEquals(0, selected)

            // Clicking second segment switches selection and settles its style transition.
            buttons[1].onClick!!.invoke()
            flush()
            var t = 0L
            repeat(80) {
                val cb = pendingFrame ?: return@repeat
                pendingFrame = null
                t += 16_666_667L
                cb(t)
                flush()
            }
            assertEquals(1, selected)
            assertEquals(LNode.UNCHECKED, buttons[0].checked)
            assertEquals(LNode.CHECKED, buttons[1].checked)
            assertEquals(scheme.secondaryContainer, buttons[1].background)
        } finally {
            dispose()
            Motion.clock = prevClock
            Motion.timeScale = prevScale
        }
    }

    @JUnitTest
    fun multiChoiceSegmentedButtonRowTogglesCheckboxesIndependently() {
        Motion.clock = null
        val scheme = lightColorScheme()
        var wifi by signal(true)
        var bt by signal(false)
        val (_, root, dispose) =
            mount(widthPx = 300, heightPx = 120, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    MultiChoiceSegmentedButtonRow {
                        SegmentedButton(
                            checked = wifi,
                            onCheckedChange = { wifi = it },
                            shape = SegmentedButtonDefaults.itemShape(0, 2),
                            label = { Text("Wi-Fi") },
                        )
                        SegmentedButton(
                            checked = bt,
                            onCheckedChange = { bt = it },
                            shape = SegmentedButtonDefaults.itemShape(1, 2),
                            label = { Text("BT") },
                        )
                    }
                }
            }
        try {
            val buttons = root.collect { it.role == LNode.ROLE_CHECKBOX }
            assertEquals(2, buttons.size)
            assertEquals(LNode.CHECKED, buttons[0].checked)
            assertEquals(LNode.UNCHECKED, buttons[1].checked)

            // Toggle second on: both checked.
            buttons[1].onClick!!.invoke()
            flush()
            assertTrue(wifi)
            assertTrue(bt)
            assertEquals(LNode.CHECKED, buttons[0].checked)
            assertEquals(LNode.CHECKED, buttons[1].checked)

            // Toggle first off: only second checked.
            buttons[0].onClick!!.invoke()
            flush()
            assertFalse(wifi)
            assertTrue(bt)
            assertEquals(LNode.UNCHECKED, buttons[0].checked)
            assertEquals(LNode.CHECKED, buttons[1].checked)
        } finally {
            dispose()
        }
    }

    // --- Badges Robolectric tests -----------------------------------------------------------

    @JUnitTest
    fun badgeSizesColorsAndBadgedBoxPositioning() {
        val scheme = lightColorScheme()
        var capturedContentColor: Int? = null
        var capturedTextStyle: TextStyle? = null

        val (_, root, dispose) =
            mount(widthPx = 300, heightPx = 200, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    Badge()
                    Badge {
                        capturedContentColor = LocalContentColor.current?.value
                        capturedTextStyle = LocalTextStyle.current
                        Text("3")
                    }
                    BadgedBox(badge = { Badge { Text("99+") } }) {
                        Box(Modifier.size(24.dp))
                    }
                }
            }
        try {
            val dot = root.child(0)
            assertEquals(6, dot.measuredWidth)
            assertEquals(6, dot.measuredHeight)
            assertEquals(LNode.SHAPE_CIRCLE, dot.backgroundShape)
            assertEquals(scheme.error, dot.background)

            val pill = root.child(1)
            assertEquals(16, pill.measuredHeight)
            assertTrue(
                pill.measuredWidth >= 16,
                "Large badge width should be >= 16, was ${pill.measuredWidth}",
            )
            assertEquals(scheme.error, pill.background)
            assertEquals(scheme.onError, capturedContentColor)
            assertEquals(11f, capturedTextStyle?.fontSizeSp)

            // BadgedBox positions the badge container at the top-end of the 24x24 anchor.
            val badgedBox = root.child(2)
            val badgeHolder = badgedBox.child(1)
            val layer = badgeHolder.layerProperties()
            assertEquals(1f, layer[0]) // alpha
            assertEquals(18f, layer[1]) // translationX = 24 - 16 * 0.375 = 18
            assertEquals(-4f, layer[2]) // translationY = -16 * 0.25 = -4

            // Live theme switch recolors badges in place.
            val dark = darkColorScheme()
            scheme.applyFrom(dark)
            flush()
            assertEquals(dark.error, dot.background)
            assertEquals(dark.error, pill.background)
        } finally {
            dispose()
        }
    }

    @Test
    fun scrollableTabRowPlacesIndicatorAcrossVaryingWidthsAndScrollsOffScreenTabIntoView() {
        var selected by signal(0)
        val scrollState = crow.ui.ScrollState()
        val labels =
            listOf(
                "A",
                "Short",
                "Much Longer Category Tab",
                "News",
                "Sports",
                "Entertainment Weekly",
            )
        headless(widthDp = 320, heightDp = 200, density = 1f) {
                MaterialTheme {
                    ScrollableTabRow(
                        selectedTabIndex = selected,
                        scrollState = scrollState,
                    ) {
                        labels.forEachIndexed { idx, title ->
                            Tab(
                                selected = selected == idx,
                                onClick = { selected = idx },
                                text = { Text(title) },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                // First tab starts after Compose's 52 dp edge padding and has at least 90 dp min
                // width.
                val firstTab = app.find("A")
                assertTrue(
                    firstTab.left >= 52f,
                    "Expected leading 52 dp edge padding, got left=${firstTab.left}",
                )
                val longTab = app.find("Much Longer Category Tab")
                assertTrue(
                    longTab.width > 90f,
                    "Long tab should exceed 90 dp minimum width, got ${longTab.width}",
                )
                assertEquals(0, scrollState.value)

                // Selecting an off-screen tab animates ScrollState to bring it into view.
                selected = labels.lastIndex
                app.settle()
                assertTrue(
                    scrollState.value > 0,
                    "Expected ScrollState to scroll toward off-screen tab, value=${scrollState.value}",
                )
                val lastTab = app.find("Entertainment Weekly")
                assertTrue(
                    lastTab.left >= 0f && lastTab.right <= 320f,
                    "Selected last tab should be visible inside 320 dp viewport: $lastTab",
                )

                // Switching back to tab 0 scrolls back toward the start.
                selected = 0
                app.settle()
                assertEquals(0, scrollState.value)
            }
    }
}
