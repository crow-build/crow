package crow.material3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import crow.runtime.LayoutDirection
import crow.runtime.TextState
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.background
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.width
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Headless RTL tests for every Material 3 component in `CORE-GAPS.md` §1 & `audit-skins.md` R-07:
 * [Slider], [RangeSlider], [ModalNavigationDrawer] / [ModalDrawerSheet], [PrimaryTabRow],
 * [SecondaryTabRow], [ScrollableTabRow], [SingleChoiceSegmentedButtonRow] / [SegmentedButton],
 * [LinearProgressIndicator], [BadgedBox], [TextField], [OutlinedTextField], and [Switch].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Material3RtlTest {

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

    private fun absOriginX(node: LNode): Float {
        val pos = IntArray(2)
        node.positionInRoot(pos)
        return pos[0].toFloat() + node.layerProperties()[1]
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
                        abs(Color.red(p) - tr) < 30 &&
                        abs(Color.green(p) - tg) < 30 &&
                        abs(Color.blue(p) - tb) < 30
                ) {
                    count++
                }
            }
        }
        return count
    }

    @Test
    fun sliderAndRangeSliderMirrorThumbTrackFillAndDragDirectionInRtl() {
        val scheme = lightColorScheme()
        var value by signal(0.2f)
        var range by signal(0.2f..0.6f)

        headless(
                widthDp = 300,
                heightDp = 160,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                MaterialTheme(colorScheme = scheme) {
                    Column(
                        Modifier.fillMaxSize()
                            .background(0xFFFFFFFF.toInt())
                            .padding(horizontal = 20.dp, vertical = 16.dp)
                    ) {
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
                    // Single Slider at value=0.2f in RTL: active primary fill is on the RIGHT
                    // quarter (x=210..270),
                    // NOT the left quarter (x=30..90).
                    val rightActive = countColorPixels(bmp, scheme.primary, 210, 275, 16, 64)
                    // Starts past the inactive track's end stop dot, which M3 draws in primary at
                    // the far (left) end.
                    val leftActive = countColorPixels(bmp, scheme.primary, 34, 90, 16, 64)
                    assertTrue(
                        rightActive > 40 && leftActive == 0,
                        "RTL Slider at 0.2f must fill right side: rightActive=$rightActive leftActive=$leftActive",
                    )
                } finally {
                    bmp.recycle()
                }

                // Drag Slider LEFT from right-side thumb (around x=230) to x=80 -> value must
                // INCREASE in RTL!
                val sliderNode = collectNodes(app.root) { it.role == LNode.ROLE_SLIDER }.first()
                val pos = IntArray(2)
                sliderNode.positionInRoot(pos)
                val cy = pos[1] + sliderNode.measuredHeight / 2f
                app.drag(fromXDp = 230f, fromYDp = cy, toXDp = 80f, toYDp = cy)
                app.settle()
                assertTrue(value > 0.6f, "Dragging RTL Slider left must increase value, got $value")

                // RangeSlider: dragging right-side start thumb (0.2 -> near right) leftward
                // increases range.start.
                val rangeNode = collectNodes(app.root) { it.role == LNode.ROLE_SLIDER }.last()
                rangeNode.positionInRoot(pos)
                val rcy = pos[1] + rangeNode.measuredHeight / 2f
                app.drag(fromXDp = 230f, fromYDp = rcy, toXDp = 175f, toYDp = rcy)
                app.settle()
                assertTrue(
                    range.start > 0.3f,
                    "Dragging RTL RangeSlider start thumb left must increase start, got $range",
                )
            }
    }

    @Test
    fun modalNavigationDrawerOpensFromRightEdgeAndRoundsLeftCornersInRtl() {
        val scheme = lightColorScheme()
        val drawerState = DrawerState(DrawerValue.Closed)

        headless(
                widthDp = 360,
                heightDp = 300,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                MaterialTheme(colorScheme = scheme) {
                    ModalNavigationDrawer(
                        drawerState = drawerState,
                        drawerContent = {
                            ModalDrawerSheet(modifier = Modifier.width(240.dp)) {
                                Box(Modifier.fillMaxSize().padding(16.dp)) {
                                    Text("DrawerItem")
                                }
                            }
                        },
                    ) {
                        Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                            Text("MainScreen")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                // Closed in RTL: offset rests at +width (+240), offscreen to the right.
                assertTrue(
                    drawerState.currentOffset > 200f,
                    "Closed RTL drawer must sit at positive offset (+width), got ${drawerState.currentOffset}",
                )

                // Drag LEFT from the right bezel to open in RTL. Until the sheet is first measured
                // the
                // closed anchor is the 360 dp default width, so drag past its midpoint (as in LTR).
                app.drag(fromXDp = 355f, fromYDp = 150f, toXDp = 20f, toYDp = 150f)
                app.settle()
                assertEquals(
                    DrawerValue.Open,
                    drawerState.currentValue,
                    "Dragging left from right bezel must open RTL drawer",
                )

                // Open drawer sits pinned to the RIGHT edge (x = 120..360).
                val drawerText = app.find("DrawerItem")
                assertTrue(
                    drawerText.centerX > 180f,
                    "Open RTL drawer content must sit on right half: $drawerText",
                )

                // ModalDrawerSheet has topEnd/bottomEnd = 16.dp -> in RTL, top-LEFT corner (121, 1)
                // is rounded
                // (scrim/bg, not sheet container), while top-RIGHT corner (358, 1) is sharp (sheet
                // container).
                val bmp = renderBitmap(app)
                try {
                    val sheetColor = scheme.surfaceContainerLow
                    assertEquals(
                        sheetColor,
                        bmp.getPixel(358, 2),
                        "RTL drawer top-right corner must be sharp",
                    )
                    assertNotEquals(
                        sheetColor,
                        bmp.getPixel(121, 2),
                        "RTL drawer top-left corner must be rounded",
                    )
                } finally {
                    bmp.recycle()
                }

                // Drag RIGHT (from x=180 to x=350) to close in RTL.
                app.drag(fromXDp = 180f, fromYDp = 150f, toXDp = 350f, toYDp = 150f)
                app.settle()
                assertEquals(
                    DrawerValue.Closed,
                    drawerState.currentValue,
                    "Dragging right must close RTL drawer",
                )
            }
    }

    @Test
    fun primarySecondaryAndScrollableTabRowsAlignIndicatorsInRtl() {
        val scheme = lightColorScheme()
        var selected by signal(0)

        headless(
                widthDp = 360,
                heightDp = 240,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                MaterialTheme(colorScheme = scheme) {
                    Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                        PrimaryTabRow(selectedTabIndex = selected) {
                            Tab(
                                selected = selected == 0,
                                onClick = { selected = 0 },
                                text = { Text("P0") },
                            )
                            Tab(
                                selected = selected == 1,
                                onClick = { selected = 1 },
                                text = { Text("P1") },
                            )
                            Tab(
                                selected = selected == 2,
                                onClick = { selected = 2 },
                                text = { Text("P2") },
                            )
                        }
                        SecondaryTabRow(selectedTabIndex = selected) {
                            Tab(
                                selected = selected == 0,
                                onClick = { selected = 0 },
                                text = { Text("S0") },
                            )
                            Tab(
                                selected = selected == 1,
                                onClick = { selected = 1 },
                                text = { Text("S1") },
                            )
                            Tab(
                                selected = selected == 2,
                                onClick = { selected = 2 },
                                text = { Text("S2") },
                            )
                        }
                        ScrollableTabRow(selectedTabIndex = selected, edgePadding = 0.dp) {
                            Tab(
                                selected = selected == 0,
                                onClick = { selected = 0 },
                                text = { Text("C0") },
                            )
                            Tab(
                                selected = selected == 1,
                                onClick = { selected = 1 },
                                text = { Text("C1") },
                            )
                            Tab(
                                selected = selected == 2,
                                onClick = { selected = 2 },
                                text = { Text("C2") },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                // In RTL, tab 0 sits on the RIGHT side, tab 2 sits on the LEFT side.
                val p0 = app.find("P0")
                val p2 = app.find("P2")
                assertTrue(
                    p0.left > p2.left,
                    "RTL PrimaryTabRow tab 0 must sit right of tab 2: p0=$p0 p2=$p2",
                )
                assertTrue(
                    app.find("S0").left > app.find("S2").left,
                    "RTL SecondaryTabRow tab 0 must sit right of tab 2",
                )
                val c0Init = app.find("C0")
                val c2Init = app.find("C2")
                assertTrue(
                    c0Init.left > c2Init.left,
                    "RTL ScrollableTabRow tab 0 must sit right of tab 2",
                )
                assertTrue(
                    c0Init.right > 300f,
                    "RTL ScrollableTabRow tab 0 must start at the right edge of the 360dp viewport: $c0Init",
                )

                // Verify painted primary indicator pixels sit under tab 0 (right side) when
                // selected == 0.
                val bmp0 = renderBitmap(app)
                try {
                    // PrimaryTabRow indicator is at bottom of row 0 (y ~ 44..48)
                    val pRight0 = countColorPixels(bmp0, scheme.primary, 240, 360, 40, 50)
                    val pLeft0 = countColorPixels(bmp0, scheme.primary, 0, 120, 40, 50)
                    assertTrue(
                        pRight0 > 10 && pLeft0 == 0,
                        "RTL PrimaryTabRow indicator for tab 0 must be on right: R=$pRight0 L=$pLeft0",
                    )

                    // SecondaryTabRow indicator is at bottom of row 1 (y ~ 92..98)
                    val sRight0 = countColorPixels(bmp0, scheme.primary, 240, 360, 88, 100)
                    val sLeft0 = countColorPixels(bmp0, scheme.primary, 0, 120, 88, 100)
                    assertTrue(
                        sRight0 > 10 && sLeft0 == 0,
                        "RTL SecondaryTabRow indicator for tab 0 must be on right: R=$sRight0 L=$sLeft0",
                    )

                    // ScrollableTabRow indicator is at bottom of row 2 (y ~ 140..148), under C0 at
                    // the right edge.
                    val c0 = app.find("C0")
                    val c2At0 = app.find("C2")
                    val cUnder0 =
                        countColorPixels(
                            bmp0,
                            scheme.primary,
                            c0.left.toInt() - 6,
                            c0.right.toInt() + 6,
                            136,
                            150,
                        )
                    val cUnderTab2 =
                        countColorPixels(
                            bmp0,
                            scheme.primary,
                            c2At0.left.toInt() - 6,
                            c2At0.right.toInt() + 6,
                            136,
                            150,
                        )
                    assertTrue(
                        cUnder0 > 10 && cUnderTab2 == 0,
                        "RTL ScrollableTabRow indicator for tab 0 must sit under C0: under0=$cUnder0 underC2=$cUnderTab2",
                    )
                } finally {
                    bmp0.recycle()
                }

                // Switch to tab 2 (leftmost in RTL) and verify all three indicators move to the
                // left!
                selected = 2
                app.settle()
                val bmp2 = renderBitmap(app)
                try {
                    val pLeft2 = countColorPixels(bmp2, scheme.primary, 0, 120, 40, 50)
                    val pRight2 = countColorPixels(bmp2, scheme.primary, 240, 360, 40, 50)
                    assertTrue(
                        pLeft2 > 10 && pRight2 == 0,
                        "RTL PrimaryTabRow indicator for tab 2 must be on left: L=$pLeft2 R=$pRight2",
                    )

                    val sLeft2 = countColorPixels(bmp2, scheme.primary, 0, 120, 88, 100)
                    val sRight2 = countColorPixels(bmp2, scheme.primary, 240, 360, 88, 100)
                    assertTrue(
                        sLeft2 > 10 && sRight2 == 0,
                        "RTL SecondaryTabRow indicator for tab 2 must be on left: L=$sLeft2 R=$sRight2",
                    )

                    val c2 = app.find("C2")
                    val c2Ind =
                        countColorPixels(
                            bmp2,
                            scheme.primary,
                            c2.left.toInt() - 20,
                            c2.right.toInt() + 20,
                            136,
                            150,
                        )
                    assertTrue(
                        c2Ind > 10,
                        "RTL ScrollableTabRow indicator must align under tab C2: c2=$c2 pixels=$c2Ind",
                    )
                } finally {
                    bmp2.recycle()
                }
            }
    }

    @Test
    fun overflowingScrollableTabRowStartsAtRightScrollsToSelectedTabAndFlipsLiveInRtl() {
        val scheme = lightColorScheme()
        var selected by signal(0)
        val scrollState = crow.ui.ScrollState()
        val labels = (0 until 8).map { "Tab $it" }

        headless(
                widthDp = 360,
                heightDp = 80,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                MaterialTheme(colorScheme = scheme) {
                    Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt())) {
                        ScrollableTabRow(
                            selectedTabIndex = selected,
                            scrollState = scrollState,
                        ) {
                            labels.forEachIndexed { idx, label ->
                                Tab(
                                    selected = selected == idx,
                                    onClick = { selected = idx },
                                    text = { Text(label) },
                                )
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(
                    scrollState.maxValue > 200,
                    "8 tabs must overflow 360dp viewport: max=${scrollState.maxValue}",
                )
                assertEquals(
                    0,
                    scrollState.value,
                    "RTL ScrollableTabRow must start at scrollState.value == 0 (right edge)",
                )
                val t0 = app.find("Tab 0")
                val t1 = app.find("Tab 1")
                // Tab 0 sits at right edge inset by 52dp ScrollableEdgePadding (~218..308).
                assertTrue(
                    t0.right in 260f..320f,
                    "Tab 0 must sit near the right edge inside edgePadding: $t0",
                )
                assertTrue(t0.left > t1.left, "Tab 0 must sit right of Tab 1: t0=$t0 t1=$t1")

                val bmp0 = renderBitmap(app)
                try {
                    val ind0 =
                        countColorPixels(
                            bmp0,
                            scheme.primary,
                            t0.left.toInt() - 8,
                            t0.right.toInt() + 8,
                            40,
                            50,
                        )
                    assertTrue(
                        ind0 > 10,
                        "Indicator must sit under Tab 0 at right edge: pixels=$ind0",
                    )
                } finally {
                    bmp0.recycle()
                }

                // Selecting the last tab (Tab 7) scrolls to the left end and aligns the indicator
                // under Tab 7.
                selected = 7
                app.settle()
                assertEquals(
                    scrollState.maxValue,
                    scrollState.value,
                    "Selecting last tab in RTL must scroll to maxValue",
                )
                val t7 = app.find("Tab 7")
                assertTrue(t7.left in 40f..110f, "Tab 7 must be visible near the left edge: $t7")
                val bmp7 = renderBitmap(app)
                try {
                    val ind7 =
                        countColorPixels(
                            bmp7,
                            scheme.primary,
                            t7.left.toInt() - 8,
                            t7.right.toInt() + 8,
                            40,
                            50,
                        )
                    assertTrue(
                        ind7 > 10,
                        "Indicator must sit under Tab 7 at left end: pixels=$ind7",
                    )
                } finally {
                    bmp7.recycle()
                }

                // Selecting Tab 0 returns to the right start; live flip to LTR keeps Tab 0 at the
                // left start.
                selected = 0
                app.settle()
                assertEquals(0, scrollState.value)
                app.setLayoutDirection(LayoutDirection.Ltr)
                app.settle()
                assertEquals(0, scrollState.value)
                val t0Ltr = app.find("Tab 0")
                assertTrue(
                    t0Ltr.left in 40f..110f,
                    "After live flip to LTR, Tab 0 must sit near left edge: $t0Ltr",
                )
            }
    }

    @Test
    fun segmentedButtonDrawsOuterPillCornersAndSingleSeamInRtl() {
        val scheme = lightColorScheme()
        val bg = 0xFFFFFFFF.toInt()

        headless(
                widthDp = 300,
                heightDp = 80,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                MaterialTheme(colorScheme = scheme) {
                    Box(Modifier.fillMaxSize().background(bg).padding(16.dp)) {
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            SegmentedButton(
                                selected = true,
                                onClick = {},
                                shape = SegmentedButtonDefaults.itemShape(0, 3),
                                label = { Text("First") },
                            )
                            SegmentedButton(
                                selected = false,
                                onClick = {},
                                shape = SegmentedButtonDefaults.itemShape(1, 3),
                                label = { Text("Mid") },
                            )
                            SegmentedButton(
                                selected = false,
                                onClick = {},
                                shape = SegmentedButtonDefaults.itemShape(2, 3),
                                label = { Text("Last") },
                            )
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val first = app.find("First")
                val last = app.find("Last")
                assertTrue(
                    first.left > last.left,
                    "RTL SegmentedButton index 0 must sit right of index 2",
                )

                // Verify outer corners of the segmented bar are rounded (white bg at extreme
                // top-left and top-right)
                // while the interior seam corners (between First and Mid) are sharp/filled!
                val bmp = renderBitmap(app)
                try {
                    // Outer top-left (17, 17) and outer top-right (282, 17) are pill-rounded ->
                    // white bg.
                    assertEquals(
                        bg,
                        bmp.getPixel(17, 17),
                        "RTL segmented outer top-left must be pill rounded",
                    )
                    assertEquals(
                        bg,
                        bmp.getPixel(282, 17),
                        "RTL segmented outer top-right must be pill rounded",
                    )
                    // First segment (selected secondaryContainer) sits on the RIGHT third (x ~
                    // 195..284);
                    // its inner top-left corner at x=198, y=19 must be sharp (filled with
                    // secondaryContainer, NOT white!).
                    assertNotEquals(
                        bg,
                        bmp.getPixel(198, 19),
                        "RTL first segment inner top-left corner must be square",
                    )
                } finally {
                    bmp.recycle()
                }
            }
    }

    @Test
    fun linearProgressIndicatorFillsAndSweepsRightToLeftInRtl() {
        val scheme = lightColorScheme()
        val bg = 0xFFFFFFFF.toInt()

        headless(
                widthDp = 240,
                heightDp = 80,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                MaterialTheme(colorScheme = scheme) {
                    Column(Modifier.fillMaxSize().background(bg).padding(20.dp)) {
                        LinearProgressIndicator(
                            progress = { 0.25f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Box(Modifier.height(20.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            .use { app ->
                // The indeterminate bar grows in from nothing: sample once it is visible.
                app.frames(12)
                val bmp1 = renderBitmap(app)
                val indCentroid1: Float
                try {
                    // Determinate 25% bar at y=20..26, x=20..220: active primary must fill right
                    // quarter (170..220),
                    // not left quarter (20..70).
                    val rightActive = countColorPixels(bmp1, scheme.primary, 170, 220, 18, 28)
                    val leftActive = countColorPixels(bmp1, scheme.primary, 20, 70, 18, 28)
                    assertTrue(
                        rightActive > 40 && leftActive == 0,
                        "RTL determinate progress must fill from right: R=$rightActive L=$leftActive",
                    )

                    // Measure indeterminate primary pixel centroid on frame 2.
                    var sumX = 0.0
                    var cnt = 0
                    for (y in 40..54) {
                        for (x in 20 until 220) {
                            val p = bmp1.getPixel(x, y)
                            if (
                                abs(Color.red(p) - Color.red(scheme.primary)) < 30 &&
                                    abs(Color.green(p) - Color.green(scheme.primary)) < 30 &&
                                    abs(Color.blue(p) - Color.blue(scheme.primary)) < 30
                            ) {
                                sumX += x
                                cnt++
                            }
                        }
                    }
                    assertTrue(cnt > 0, "Indeterminate bar must paint active pixels")
                    indCentroid1 = (sumX / cnt).toFloat()
                } finally {
                    bmp1.recycle()
                }

                // Advance 12 frames (~200ms) and verify indeterminate bar sweeps LEFTWARD (smaller
                // X) in RTL!
                app.frames(12)
                val bmp2 = renderBitmap(app)
                try {
                    var sumX = 0.0
                    var cnt = 0
                    for (y in 40..54) {
                        for (x in 20 until 220) {
                            val p = bmp2.getPixel(x, y)
                            if (
                                abs(Color.red(p) - Color.red(scheme.primary)) < 30 &&
                                    abs(Color.green(p) - Color.green(scheme.primary)) < 30 &&
                                    abs(Color.blue(p) - Color.blue(scheme.primary)) < 30
                            ) {
                                sumX += x
                                cnt++
                            }
                        }
                    }
                    assertTrue(cnt > 0)
                    val indCentroid2 = (sumX / cnt).toFloat()
                    assertTrue(
                        indCentroid2 < indCentroid1 - 10f,
                        "RTL indeterminate progress must sweep right-to-left: t1=$indCentroid1 t2=$indCentroid2",
                    )
                } finally {
                    bmp2.recycle()
                }
            }
    }

    @Test
    fun badgedBoxAnchorsBadgesToTopLeftInRtl() {
        val scheme = lightColorScheme()

        headless(
                widthDp = 240,
                heightDp = 120,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                MaterialTheme(colorScheme = scheme) {
                    Row(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(32.dp)) {
                        BadgedBox(badge = { Badge { Text("99") } }) {
                            Box(Modifier.size(40.dp).contentDescription("AnchorBox"))
                        }
                    }
                }
            }
            .use { app ->
                // The badge is placed with a graphics-layer translation, which find() doesn't
                // report:
                // locate it by its pixels (the error-colored badge) instead.
                fun badgeCenterX(): Float {
                    val bmp = renderBitmap(app)
                    try {
                        var sum = 0.0
                        var n = 0
                        for (y in 0 until bmp.height) for (x in 0 until bmp.width) {
                            if (bmp.getPixel(x, y) == scheme.error) {
                                sum += x
                                n++
                            }
                        }
                        assertTrue(n > 20, "The badge must be drawn")
                        return (sum / n).toFloat()
                    } finally {
                        bmp.recycle()
                    }
                }
                app.settle()
                val anchor = app.find("AnchorBox")
                val rtlBadge = badgeCenterX()
                // In RTL the badge sits on the anchor's top-left (end) corner.
                assertTrue(
                    rtlBadge < anchor.left + 8f,
                    "RTL BadgedBox badge must anchor to the top-left: anchor=$anchor badgeCenterX=$rtlBadge",
                )

                // Flip live to LTR: the badge moves to the top-right corner.
                app.setLayoutDirection(LayoutDirection.Ltr)
                app.settle()
                val anchorLtr = app.find("AnchorBox")
                val ltrBadge = badgeCenterX()
                assertTrue(
                    ltrBadge > anchorLtr.right - 8f,
                    "LTR BadgedBox badge must anchor to the top-right: anchor=$anchorLtr badgeCenterX=$ltrBadge",
                )
            }
    }

    @Test
    fun textFieldAndOutlinedTextFieldMirrorFloatingLabelAndNotchInRtl() {
        val scheme = lightColorScheme()
        val filledState = TextState("hello")
        val outlinedState = TextState("world")

        headless(
                widthDp = 300,
                heightDp = 200,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                MaterialTheme(colorScheme = scheme) {
                    Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(16.dp)) {
                        TextField(
                            state = filledState,
                            label = { Text("FilledLbl") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Box(Modifier.height(16.dp))
                        OutlinedTextField(
                            state = outlinedState,
                            label = { Text("OutLbl") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                // Both fields are populated, so their floating labels are shrunk and pinned to the
                // START (right) edge in RTL!
                val filledLbl = app.find("FilledLbl")
                val outLbl = app.find("OutLbl")
                assertTrue(
                    filledLbl.centerX > 150f,
                    "RTL TextField floating label must sit on right half: $filledLbl",
                )
                assertTrue(
                    outLbl.centerX > 150f,
                    "RTL OutlinedTextField floating label must sit on right half: $outLbl",
                )

                // The OutlinedTextField's top border has its notch (the gap under the floating
                // label)
                // on the RIGHT in RTL. find() reports the label's layout box, not where its layer
                // transform draws it, so read the border itself: the field spans x = 16..284, and
                // its
                // top border is the topmost row whose left half is solid outline.
                val bmp = renderBitmap(app)
                try {
                    val outlineColor = scheme.outline
                    val filledBottom = app.find("FilledLbl").bottom.toInt()
                    val topBorderY =
                        (filledBottom until bmp.height).first { y ->
                            countColorPixels(bmp, outlineColor, 16, 150, y, y + 1) > 100
                        }
                    val left =
                        countColorPixels(bmp, outlineColor, 16, 150, topBorderY, topBorderY + 1)
                    val right =
                        countColorPixels(bmp, outlineColor, 150, 284, topBorderY, topBorderY + 1)
                    assertTrue(
                        right < left - 20,
                        "RTL OutlinedTextField notch must open on the right of the top border: y=$topBorderY left=$left right=$right",
                    )
                } finally {
                    bmp.recycle()
                }
            }
    }

    @Test
    fun switchThumbStartsOnRightWhenUncheckedAndSlidesLeftWhenCheckedInRtl() {
        val scheme = lightColorScheme()
        var checked by signal(false)

        headless(
                widthDp = 160,
                heightDp = 100,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                MaterialTheme(colorScheme = scheme) {
                    Box(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(24.dp)) {
                        Switch(checked = checked, onCheckedChange = { checked = it })
                    }
                }
            }
            .use { app ->
                app.settle()
                val switchNode = collectNodes(app.root) { it.role == LNode.ROLE_SWITCH }.single()
                // Thumb wrapper is child(0) of the switch track.
                val thumbWrapper = switchNode.child(0)
                val uncheckedX = absOriginX(thumbWrapper)
                val trackPos = IntArray(2)
                switchNode.positionInRoot(trackPos)
                val trackCenterX = trackPos[0] + switchNode.measuredWidth / 2f
                assertTrue(
                    uncheckedX + thumbWrapper.measuredWidth / 2f > trackCenterX,
                    "RTL unchecked Switch thumb must sit on right half: thumbX=$uncheckedX center=$trackCenterX",
                )

                // Toggle checked -> thumb slides LEFT in RTL!
                checked = true
                app.settle()
                val checkedX = absOriginX(thumbWrapper)
                assertTrue(
                    checkedX < uncheckedX - 10f,
                    "RTL checked Switch thumb must slide left: uncheckedX=$uncheckedX checkedX=$checkedX",
                )

                // Live flip host to LTR while checked -> thumb moves to the track's RIGHT half (the
                // switch itself moves to the left side of the screen, so measure against the
                // track).
                app.setLayoutDirection(LayoutDirection.Ltr)
                app.settle()
                switchNode.positionInRoot(trackPos)
                val ltrTrackCenterX = trackPos[0] + switchNode.measuredWidth / 2f
                val checkedLtrCenter = absOriginX(thumbWrapper) + thumbWrapper.measuredWidth / 2f
                assertTrue(
                    checkedLtrCenter > ltrTrackCenterX + 5f,
                    "Live flip to LTR must move checked Switch thumb to the track's right half: thumb=$checkedLtrCenter center=$ltrTrackCenterX",
                )
            }
    }

    @Test
    fun renderPairedLtrAndRtlMaterial3ShowcaseSnapshots() {
        val scheme = lightColorScheme()
        fun renderMode(dir: LayoutDirection, outName: String) {
            headless(widthDp = 360, heightDp = 520, density = 2f, layoutDirection = dir) {
                    MaterialTheme(colorScheme = scheme) {
                        Column(
                            Modifier.fillMaxSize().background(scheme.background).padding(16.dp)
                        ) {
                            PrimaryTabRow(selectedTabIndex = 0) {
                                Tab(selected = true, onClick = {}, text = { Text("Home") })
                                Tab(selected = false, onClick = {}, text = { Text("Feed") })
                                Tab(selected = false, onClick = {}, text = { Text("More") })
                            }
                            Box(Modifier.height(12.dp))
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                SegmentedButton(
                                    selected = true,
                                    onClick = {},
                                    shape = SegmentedButtonDefaults.itemShape(0, 3),
                                    label = { Text("Day") },
                                )
                                SegmentedButton(
                                    selected = false,
                                    onClick = {},
                                    shape = SegmentedButtonDefaults.itemShape(1, 3),
                                    label = { Text("Week") },
                                )
                                SegmentedButton(
                                    selected = false,
                                    onClick = {},
                                    shape = SegmentedButtonDefaults.itemShape(2, 3),
                                    label = { Text("Month") },
                                )
                            }
                            Box(Modifier.height(12.dp))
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
                            Box(Modifier.height(8.dp))
                            LinearProgressIndicator(
                                progress = { 0.35f },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Box(Modifier.height(16.dp))
                            Row(Modifier.fillMaxWidth()) {
                                Switch(checked = false, onCheckedChange = {})
                                Box(Modifier.width(16.dp))
                                Switch(checked = true, onCheckedChange = {})
                                Box(Modifier.width(24.dp))
                                BadgedBox(badge = { Badge { Text("9") } }) {
                                    Box(Modifier.size(32.dp).background(scheme.primaryContainer))
                                }
                            }
                            Box(Modifier.height(16.dp))
                            TextField(
                                state = TextState("Sample"),
                                label = { Text("Name") },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Box(Modifier.height(12.dp))
                            OutlinedTextField(
                                state = TextState("Value"),
                                label = { Text("Email") },
                                modifier = Modifier.fillMaxWidth(),
                            )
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
        renderMode(LayoutDirection.Ltr, "m3-controls-ltr.png")
        renderMode(LayoutDirection.Rtl, "m3-controls-rtl.png")
    }
}
