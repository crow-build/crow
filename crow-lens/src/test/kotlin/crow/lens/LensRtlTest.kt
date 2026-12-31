package crow.lens

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import crow.runtime.LayoutDirection
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Home
import crow.symbols.rounded.Search
import crow.symbols.rounded.Settings
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.SwipeToDismissState
import crow.ui.SwipeToDismissValue
import crow.ui.Text
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.width
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Headless RTL tests for every Lens component in `CORE-GAPS.md` §1 & `audit-skins.md` R-07:
 * [Switch], [SegmentedControl], [Slider], [RangeSlider], [ProgressBar], [TabBar], [TabList], and
 * [SwipeToDismissRow].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LensRtlTest {

    private fun renderBitmap(app: HeadlessApp): Bitmap {
        val bmp = Bitmap.createBitmap(app.widthPx, app.heightPx, Bitmap.Config.ARGB_8888)
        app.host.draw(Canvas(bmp))
        return bmp
    }

    private fun collectNodes(root: LNode, predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        fun walk(n: LNode) {
            if (predicate(n)) out += n
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(root)
        return out
    }

    private fun absCenterX(node: LNode): Float {
        val pos = IntArray(2)
        node.positionInRoot(pos)
        return pos[0] + node.layerProperties()[1] + node.measuredWidth / 2f
    }

    private fun countColorPixels(
        bmp: Bitmap,
        targetColor: Int,
        xStart: Int,
        xEnd: Int,
        yStart: Int,
        yEnd: Int,
    ): Int {
        val tr = Color.red(targetColor)
        val tg = Color.green(targetColor)
        val tb = Color.blue(targetColor)
        var count = 0
        for (y in yStart.coerceAtLeast(0) until yEnd.coerceAtMost(bmp.height)) {
            for (x in xStart.coerceAtLeast(0) until xEnd.coerceAtMost(bmp.width)) {
                val p = bmp.getPixel(x, y)
                if (
                    Color.alpha(p) > 200 &&
                        abs(Color.red(p) - tr) < 35 &&
                        abs(Color.green(p) - tg) < 35 &&
                        abs(Color.blue(p) - tb) < 35
                ) {
                    count++
                }
            }
        }
        return count
    }

    @Test
    fun lensSwitchSlidesRightToLeftInRtlAndUpdatesOnLiveFlip() {
        var checked by signal(false)

        headless(
                widthDp = 160,
                heightDp = 100,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LensTheme {
                    Box(Modifier.fillMaxSize().padding(24.dp)) {
                        Switch(checked = checked, onCheckedChange = { checked = it })
                    }
                }
            }
            .use { app ->
                app.settle()
                val switchNode = collectNodes(app.root) { it.role == LNode.ROLE_SWITCH }.single()
                val thumb = switchNode.child(0).child(0) // in the track
                val trackCenter = absCenterX(switchNode)
                val offCenter = absCenterX(thumb)
                assertTrue(
                    offCenter > trackCenter,
                    "RTL Lens Switch unchecked thumb must sit on right: thumb=$offCenter center=$trackCenter",
                )

                checked = true
                app.settle()
                val onCenter = absCenterX(thumb)
                assertTrue(
                    onCenter < trackCenter,
                    "RTL Lens Switch checked thumb must slide left: thumb=$onCenter center=$trackCenter",
                )

                app.setLayoutDirection(LayoutDirection.Ltr)
                app.settle()
                // The switch itself moves to the left on the flip: measure against its new center.
                val onLtrCenter = absCenterX(thumb)
                val ltrTrackCenter = absCenterX(switchNode)
                assertTrue(
                    onLtrCenter > ltrTrackCenter,
                    "Live LTR flip must move checked Lens Switch thumb to right: thumb=$onLtrCenter center=$ltrTrackCenter",
                )
            }
    }

    @Test
    fun segmentedControlPillStartsRightAndDragsLeftToAdvanceInRtl() {
        var selected by signal(0)

        headless(
                widthDp = 300,
                heightDp = 80,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LensTheme {
                    Box(Modifier.fillMaxSize().padding(16.dp)) {
                        SegmentedControl(
                            items = listOf("One", "Two", "Three"),
                            selected = selected,
                            onSelect = { selected = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val one = app.find("One")
                val three = app.find("Three")
                assertTrue(
                    one.left > three.left,
                    "RTL SegmentedControl option 0 must sit right of option 2",
                )

                // Find the sliding pill (first child of the SegmentedControl container Box).
                val segRoot = app.root.child(0).child(0)
                val pill = segRoot.child(0)
                assertTrue(
                    abs(absCenterX(pill) - one.centerX) < 12f,
                    "RTL SegmentedControl pill at index 0 must align with One: pill=${absCenterX(pill)} one=${one.centerX}",
                )

                // Drag LEFT from One towards Three -> must advance selected index in RTL!
                app.drag(
                    fromXDp = one.centerX,
                    fromYDp = one.centerY,
                    toXDp = three.centerX,
                    toYDp = three.centerY,
                )
                app.settle()
                assertEquals(2, selected, "Dragging RTL SegmentedControl left must select index 2")
                assertTrue(
                    abs(absCenterX(pill) - three.centerX) < 12f,
                    "RTL SegmentedControl pill at index 2 must align with Three: pill=${absCenterX(pill)} three=${three.centerX}",
                )
            }
    }

    @Test
    fun lensSliderAndRangeSliderMirrorFillAndDragDirectionInRtl() {
        var value by signal(0.2f)
        var range by signal(0.2f..0.6f)
        val accent = LensColors.Blue

        headless(
                widthDp = 300,
                heightDp = 140,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LensTheme {
                    Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(20.dp)) {
                        Slider(
                            value = value,
                            onValueChange = { value = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        RangeSlider(
                            value = range,
                            onValueChange = { range = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val bmp = renderBitmap(app)
                try {
                    // Single Slider at 0.2f in RTL fills right side (x=215..275), not left side
                    // (x=25..85).
                    val rightFill = countColorPixels(bmp, accent, 215, 275, 20, 62)
                    val leftFill = countColorPixels(bmp, accent, 25, 85, 20, 62)
                    assertTrue(
                        rightFill > 20 && leftFill == 0,
                        "RTL Lens Slider must fill from right: R=$rightFill L=$leftFill",
                    )
                } finally {
                    bmp.recycle()
                }

                // Drag Slider LEFT -> increases value in RTL.
                val sliders = collectNodes(app.root) { it.role == LNode.ROLE_SLIDER }
                val pos = IntArray(2)
                sliders.first().positionInRoot(pos)
                val cy = pos[1] + sliders.first().measuredHeight / 2f
                app.drag(fromXDp = 230f, fromYDp = cy, toXDp = 75f, toYDp = cy)
                app.settle()
                assertTrue(
                    value > 0.6f,
                    "Dragging RTL Lens Slider left must increase value, got $value",
                )

                // Drag RangeSlider start thumb (right side) LEFT -> increases range.start.
                sliders.last().positionInRoot(pos)
                val rcy = pos[1] + sliders.last().measuredHeight / 2f
                app.drag(fromXDp = 230f, fromYDp = rcy, toXDp = 170f, toYDp = rcy)
                app.settle()
                assertTrue(
                    range.start > 0.3f,
                    "Dragging RTL Lens RangeSlider start thumb left must increase start, got $range",
                )
            }
    }

    @Test
    fun lensProgressBarFillsAndSweepsRightToLeftInRtl() {
        val accent = LensColors.Blue

        headless(
                widthDp = 240,
                heightDp = 80,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LensTheme {
                    Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(20.dp)) {
                        ProgressBar(progress = { 0.25f }, modifier = Modifier.fillMaxWidth())
                        Box(Modifier.height(20.dp))
                        ProgressBar(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            .use { app ->
                // The indeterminate bar grows in from nothing: sample once it is visible.
                app.frames(12)
                val bmp1 = renderBitmap(app)
                val indCx1: Float
                try {
                    val rightFill = countColorPixels(bmp1, accent, 170, 220, 18, 28)
                    val leftFill = countColorPixels(bmp1, accent, 20, 70, 18, 28)
                    assertTrue(
                        rightFill > 30 && leftFill == 0,
                        "RTL Lens ProgressBar must fill from right: R=$rightFill L=$leftFill",
                    )

                    var sumX = 0.0
                    var cnt = 0
                    for (y in 40..54) {
                        for (x in 20 until 220) {
                            val p = bmp1.getPixel(x, y)
                            if (
                                abs(Color.red(p) - Color.red(accent)) < 35 &&
                                    abs(Color.green(p) - Color.green(accent)) < 35 &&
                                    abs(Color.blue(p) - Color.blue(accent)) < 35
                            ) {
                                sumX += x
                                cnt++
                            }
                        }
                    }
                    assertTrue(cnt > 0, "Lens indeterminate ProgressBar must paint active pixels")
                    indCx1 = (sumX / cnt).toFloat()
                } finally {
                    bmp1.recycle()
                }

                app.frames(12)
                val bmp2 = renderBitmap(app)
                try {
                    var sumX = 0.0
                    var cnt = 0
                    for (y in 40..54) {
                        for (x in 20 until 220) {
                            val p = bmp2.getPixel(x, y)
                            if (
                                abs(Color.red(p) - Color.red(accent)) < 35 &&
                                    abs(Color.green(p) - Color.green(accent)) < 35 &&
                                    abs(Color.blue(p) - Color.blue(accent)) < 35
                            ) {
                                sumX += x
                                cnt++
                            }
                        }
                    }
                    assertTrue(cnt > 0)
                    val indCx2 = (sumX / cnt).toFloat()
                    assertTrue(
                        indCx2 < indCx1 - 10f,
                        "RTL Lens indeterminate ProgressBar must sweep right-to-left: t1=$indCx1 t2=$indCx2",
                    )
                } finally {
                    bmp2.recycle()
                }
            }
    }

    @Test
    fun tabBarPillStartsRightAndDragsLeftToAdvanceInRtl() {
        var selected by signal(0)
        val items =
            listOf(
                TabItem("Home", Symbols.Rounded.Home),
                TabItem("Search", Symbols.Rounded.Search),
                TabItem("Settings", Symbols.Rounded.Settings),
            )

        headless(
                widthDp = 320,
                heightDp = 120, // the bar floats 10 dp above and below itself
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LensTheme {
                    Box(Modifier.fillMaxSize().padding(16.dp)) {
                        TabBar(items = items, selected = selected, onSelect = { selected = it })
                    }
                }
            }
            .use { app ->
                app.settle()
                val home = app.find("Home")
                val settings = app.find("Settings")
                assertTrue(home.left > settings.left, "RTL TabBar item 0 must sit right of item 2")

                // The lens, invisible at rest, waits where the pill is.
                val lens =
                    collectNodes(app.root) {
                            it.measuredHeight == 62 && it.measuredWidth < 200 && it.childCount == 0
                        }
                        .single()
                assertTrue(
                    abs(absCenterX(lens) - home.centerX) < 16f,
                    "RTL TabBar pill for tab 0 must align with Home: pill=${absCenterX(lens)} home=${home.centerX}",
                )

                // Drag LEFT from Home to Settings -> selects tab 2 in RTL!
                app.drag(
                    fromXDp = home.centerX,
                    fromYDp = home.centerY,
                    toXDp = settings.centerX,
                    toYDp = settings.centerY,
                )
                app.settle()
                assertEquals(2, selected, "Dragging RTL TabBar left must advance to tab 2")
                assertTrue(
                    abs(absCenterX(lens) - settings.centerX) < 16f,
                    "RTL TabBar pill for tab 2 must align with Settings: pill=${absCenterX(lens)} settings=${settings.centerX}",
                )
            }
    }

    @Test
    fun tabListIndicatorAlignsWithRtlTabTriggers() {
        headless(
                widthDp = 320,
                heightDp = 100,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LensTheme {
                    Box(Modifier.fillMaxSize().padding(16.dp)) {
                        Tabs(defaultValue = "first") {
                            TabList(glassIndicator = false) {
                                TabTrigger("first", "First")
                                TabTrigger("second", "Second")
                                TabTrigger("third", "Third")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val first = app.find("First")
                val third = app.find("Third")
                assertTrue(
                    first.left > third.left,
                    "RTL TabList trigger 0 must sit right of trigger 2",
                )

                // Indicator wrapper Box is child(0) of the TabList padded Box.
                val tabListBox =
                    collectNodes(app.root) {
                            it.childCount == 2 && it.child(0).measuredHeight == 34
                        }
                        .first()
                val indicator = tabListBox.child(0)
                assertTrue(
                    abs(absCenterX(indicator) - first.centerX) < 10f,
                    "RTL TabList indicator must align with First: ind=${absCenterX(indicator)} first=${first.centerX}",
                )

                // Tap Third (leftmost) and confirm indicator slides to Third.
                app.tap("Third")
                app.settle()
                assertTrue(
                    abs(absCenterX(indicator) - third.centerX) < 10f,
                    "RTL TabList indicator must align with Third after tap: ind=${absCenterX(indicator)} third=${third.centerX}",
                )
            }
    }

    @Test
    fun swipeToDismissRowRevealsStartTrayOnLeftSwipeAndEndTrayOnRightSwipeInRtl() {
        val stateLeft = SwipeToDismissState()
        val stateRight = SwipeToDismissState()
        var dismissedLeft: SwipeToDismissValue? = null
        var dismissedRight: SwipeToDismissValue? = null

        headless(
                widthDp = 320,
                heightDp = 160,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                LensTheme {
                    Column(Modifier.fillMaxSize().padding(12.dp)) {
                        SwipeToDismissRow(
                            state = stateLeft,
                            modifier = Modifier.fillMaxWidth().height(56.dp),
                            onDismissed = { dismissedLeft = it },
                            startBackground = {
                                Box(
                                    Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    Text("ArchiveTray")
                                }
                            },
                            endBackground = {
                                Box(
                                    Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.CenterEnd,
                                ) {
                                    Text("DeleteTray")
                                }
                            },
                        ) {
                            Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                                Text("RowA")
                            }
                        }
                        Box(Modifier.height(12.dp))
                        SwipeToDismissRow(
                            state = stateRight,
                            modifier = Modifier.fillMaxWidth().height(56.dp),
                            onDismissed = { dismissedRight = it },
                            startBackground = {
                                Box(
                                    Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    Text("ArchiveTray2")
                                }
                            },
                            endBackground = {
                                Box(
                                    Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.CenterEnd,
                                ) {
                                    Text("DeleteTray2")
                                }
                            },
                        ) {
                            Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                                Text("RowB")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                // In RTL, dragging RowA LEFT (StartToEnd, negative offsetX) reveals startBackground
                // ("ArchiveTray")
                // aligned to the start (right) edge!
                val rowA = app.find("RowA")
                app.drag(fromXDp = 280f, fromYDp = rowA.centerY, toXDp = 40f, toYDp = rowA.centerY)
                app.settle()
                assertEquals(SwipeToDismissValue.StartToEnd, dismissedLeft)
                val archiveTray = app.find("ArchiveTray")
                assertTrue(
                    archiveTray.centerX > 160f,
                    "RTL startBackground tray must align to right (start) edge: $archiveTray",
                )
                assertEquals(
                    null,
                    app.findOrNull("DeleteTray"),
                    "End tray must not appear on StartToEnd swipe",
                )

                // In RTL, dragging RowB RIGHT (EndToStart, positive offsetX) reveals endBackground
                // ("DeleteTray2")
                // aligned to the end (left) edge!
                val rowB = app.find("RowB")
                app.drag(fromXDp = 40f, fromYDp = rowB.centerY, toXDp = 280f, toYDp = rowB.centerY)
                app.settle()
                assertEquals(SwipeToDismissValue.EndToStart, dismissedRight)
                val deleteTray = app.find("DeleteTray2")
                assertTrue(
                    deleteTray.centerX < 160f,
                    "RTL endBackground tray must align to left (end) edge: $deleteTray",
                )
                assertEquals(
                    null,
                    app.findOrNull("ArchiveTray2"),
                    "Start tray must not appear on EndToStart swipe",
                )
            }
    }

    @Test
    fun renderPairedLtrAndRtlLensShowcaseSnapshots() {
        val items =
            listOf(
                TabItem("Home", Symbols.Rounded.Home),
                TabItem("Search", Symbols.Rounded.Search),
                TabItem("Settings", Symbols.Rounded.Settings),
            )
        fun renderMode(dir: LayoutDirection, outName: String) {
            headless(widthDp = 360, heightDp = 460, density = 2f, layoutDirection = dir) {
                    LensTheme {
                        Column(
                            Modifier.fillMaxSize().background(Lens.colors.background).padding(16.dp)
                        ) {
                            SegmentedControl(
                                items = listOf("Day", "Week", "Month"),
                                selected = 0,
                                onSelect = {},
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Box(Modifier.height(14.dp))
                            Tabs(defaultValue = "one") {
                                TabList(glassIndicator = false) {
                                    TabTrigger("one", "First")
                                    TabTrigger("two", "Second")
                                    TabTrigger("three", "Third")
                                }
                            }
                            Box(Modifier.height(14.dp))
                            Slider(
                                value = 0.25f,
                                onValueChange = {},
                                modifier = Modifier.fillMaxWidth(),
                            )
                            RangeSlider(
                                value = 0.2f..0.6f,
                                onValueChange = {},
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Box(Modifier.height(10.dp))
                            ProgressBar(progress = { 0.35f }, modifier = Modifier.fillMaxWidth())
                            Box(Modifier.height(16.dp))
                            Row(Modifier.fillMaxWidth()) {
                                Switch(checked = false, onCheckedChange = {})
                                Box(Modifier.width(16.dp))
                                Switch(checked = true, onCheckedChange = {})
                            }
                            Box(Modifier.height(24.dp))
                            TabBar(items = items, selected = 0, onSelect = {})
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    if (System.getenv("CROW_WRITE_RTL_PNGS") == "1") {
                        app.png(
                            File("build/test-pngs/rtl/$outName").also { it.parentFile?.mkdirs() }
                        )
                    }
                }
        }
        renderMode(LayoutDirection.Ltr, "lens-controls-ltr.png")
        renderMode(LayoutDirection.Rtl, "lens-controls-rtl.png")
    }
}
