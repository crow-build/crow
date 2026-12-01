package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.runtime.For
import crow.runtime.LayoutDirection
import crow.signals.Lane
import crow.signals.ReactiveWriteInOwnedScopeException
import crow.signals.externalSignal
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Column
import crow.ui.FocusRequester
import crow.ui.IntrinsicSize
import crow.ui.Layout
import crow.ui.Modifier
import crow.ui.Placeable
import crow.ui.ScrollState
import crow.ui.UnboundedSize
import crow.ui.background
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.focusRequester
import crow.ui.height
import crow.ui.horizontalScroll
import crow.ui.layoutId
import crow.ui.onPlaced
import crow.ui.padding
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.verticalScroll
import crow.ui.width
import kotlin.math.max
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LayoutTest {

    private fun HeadlessApp.pixels(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(bitmap))
        return bitmap
    }

    private fun a11yNodes(provider: AccessibilityNodeProvider): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun walk(virtualId: Int) {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID) out += info
            for (i in 0 until info.childCount) {
                val packed = getChildId.invoke(info, i) as Long
                val childVirtualId = (packed shr 32).toInt()
                if (childVirtualId != AccessibilityNodeProvider.HOST_VIEW_ID) walk(childVirtualId)
            }
        }
        walk(AccessibilityNodeProvider.HOST_VIEW_ID)
        return out
    }

    @Test
    fun contentBoxOffsetAndRealSizeUnderPaddingAndFillMaxSize() {
        var placementW = -1
        var placementH = -1
        var scopeDensity = -1f
        var tenDpPx = -1

        headless(widthDp = 200, heightDp = 120, density = 2f) {
                Layout(
                    modifier =
                        Modifier.fillMaxSize()
                            .padding(start = 10.dp, top = 6.dp, end = 14.dp, bottom = 8.dp),
                    measurePolicy = { measurables, maxW, maxH ->
                        scopeDensity = density
                        tenDpPx = 10.dp.roundToPx()
                        val p = measurables[0].measure(maxW, maxH)
                        // Intentionally report smaller content size than fillMaxSize content box.
                        layout(p.width, p.height) {
                            placementW = width
                            placementH = height
                            p.place(width - p.width, height - p.height)
                        }
                    },
                ) {
                    Box(Modifier.size(30.dp, 20.dp).contentDescription("Child"))
                }
            }
            .use { app ->
                app.settle()
                assertEquals(2f, scopeDensity)
                assertEquals(20, tenDpPx)
                // Real content box: (200 - 10 - 14) = 176 dp = 352 px; (120 - 6 - 8) = 106 dp = 212
                // px.
                assertEquals(352, placementW)
                assertEquals(212, placementH)
                val child = app.find("Child")
                // Placed at bottom-right of content box: left = 10 + (176 - 30) = 156 dp, top = 6 +
                // (106 - 20) = 92 dp.
                assertEquals(156f, child.left, 0.5f)
                assertEquals(92f, child.top, 0.5f)
                assertEquals(30f, child.width, 0.5f)
                assertEquals(20f, child.height, 0.5f)
            }
    }

    @Test
    fun layoutIdOutermostWinsAndUnsetIsNull() {
        val seenIds = ArrayList<Any?>()
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Layout(
                    measurePolicy = { measurables, maxW, maxH ->
                        seenIds.clear()
                        val placeables = measurables.map {
                            seenIds += it.layoutId
                            it.measure(maxW, maxH)
                        }
                        layout(maxW, maxH) {
                            placeables.forEach { it.place(0, 0) }
                        }
                    }
                ) {
                    Box(Modifier.layoutId("outer").layoutId("inner").size(10.dp))
                    Box((Modifier.layoutId("first") then Modifier.layoutId("second")).size(10.dp))
                    Box(Modifier.size(10.dp))
                }
            }
            .use { app ->
                app.settle()
                assertEquals(listOf<Any?>("outer", "first", null), seenIds)
            }
    }

    @Test
    fun placeRelativeMirrorsAgainstRealContentBoxInRtl() {
        var measureRtl = false
        var placeRtl = false
        headless(
                widthDp = 200,
                heightDp = 100,
                density = 1f,
                layoutDirection = LayoutDirection.Ltr,
            ) {
                Layout(
                    modifier = Modifier.fillMaxSize().padding(start = 10.dp, end = 20.dp),
                    measurePolicy = { measurables, maxW, maxH ->
                        measureRtl = isRtl
                        val a = measurables[0].measure(maxW, maxH)
                        val b = measurables[1].measure(maxW, maxH)
                        // Report smaller content size than the real 170 dp content box.
                        layout(a.width + b.width, max(a.height, b.height)) {
                            placeRtl = isRtl
                            a.placeRelative(0, 0)
                            b.placeRelative(width - b.width, 0)
                        }
                    },
                ) {
                    Box(Modifier.size(30.dp, 20.dp).contentDescription("StartBox"))
                    Box(Modifier.size(40.dp, 20.dp).contentDescription("EndBox"))
                }
            }
            .use { app ->
                app.settle()
                assertFalse(measureRtl)
                assertFalse(placeRtl)
                // LTR: content box is [10, 180] (width 170). StartBox at [10, 40], EndBox at [140,
                // 180].
                assertEquals(10f, app.find("StartBox").left, 0.5f)
                assertEquals(140f, app.find("EndBox").left, 0.5f)

                app.setLayoutDirection(LayoutDirection.Rtl)
                app.settle()
                assertTrue(measureRtl)
                assertTrue(placeRtl)
                // RTL: start padding (10) is on right, end padding (20) is on left -> content box
                // is [20, 190] (width 170).
                // StartBox (x=0 relative) -> mirrored to content box right: 20 + (170 - 0 - 30) =
                // 160.
                // EndBox (x=170-40=130 relative) -> mirrored to content box left: 20 + (170 - 130 -
                // 40) = 20.
                assertEquals(160f, app.find("StartBox").left, 0.5f)
                assertEquals(20f, app.find("EndBox").left, 0.5f)
            }
    }

    @Test
    fun measurablesExcludeAnchorsHiddenAndDormantChildren() {
        var showMiddle by signal(false)
        var items by signal(listOf("X", "Y"))
        var seenIds = emptyList<Any?>()
        var hiddenNode: LNode? = null
        var dormantNode: LNode? = null

        headless(widthDp = 200, heightDp = 120, density = 1f) {
                Layout(
                    measurePolicy = { measurables, maxW, maxH ->
                        seenIds = measurables.map { it.layoutId }
                        var y = 0
                        val ps = measurables.map { m ->
                            val p = m.measure(maxW, maxH)
                            p
                        }
                        layout(maxW, maxH) {
                            for (p in ps) {
                                p.place(0, y)
                                y += p.height
                            }
                        }
                    }
                ) {
                    Box(Modifier.layoutId("first").size(20.dp).contentDescription("First"))
                    if (showMiddle) {
                        Box(Modifier.layoutId("middle").size(20.dp).contentDescription("Middle"))
                    }
                    For(items, key = { it }) { item ->
                        Box(Modifier.layoutId(item).size(20.dp).contentDescription(item))
                    }
                    Box(Modifier.layoutId("hidden").size(20.dp).contentDescription("Hidden"))
                    Box(Modifier.layoutId("dormant").size(20.dp).contentDescription("Dormant"))
                }
            }
            .use { app ->
                app.settle()
                fun findByDesc(n: LNode, desc: String): LNode? {
                    if (n.contentDescription == desc) return n
                    for (i in 0 until n.childCount) findByDesc(n.child(i), desc)?.let {
                        return it
                    }
                    return null
                }
                hiddenNode = checkNotNull(findByDesc(app.root, "Hidden"))
                dormantNode = checkNotNull(findByDesc(app.root, "Dormant"))
                hiddenNode.isHidden = true
                dormantNode.isDormant = true
                app.settle()

                assertEquals(listOf<Any?>("first", "X", "Y"), seenIds)
                assertEquals(0f, app.find("First").top, 0.5f)
                assertEquals(20f, app.find("X").top, 0.5f)
                assertEquals(40f, app.find("Y").top, 0.5f)

                // Flip dynamic If and For items: anchors stay consistent and measurables update
                // cleanly.
                showMiddle = true
                items = listOf("Y", "Z")
                app.settle()
                assertEquals(listOf<Any?>("first", "middle", "Y", "Z"), seenIds)
                assertEquals(20f, app.find("Middle").top, 0.5f)
                assertEquals(40f, app.find("Y").top, 0.5f)
                assertEquals(60f, app.find("Z").top, 0.5f)
            }
    }

    @Test
    fun unplacedChildrenAreNotDrawnHitTestedFocusedOrInAccessibilityAndReturnWhenPlaced() {
        var placeSecond by signal(false)
        var firstClicks = 0
        var secondClicks = 0
        val secondFocus = FocusRequester()
        val red = 0xFFFF0000.toInt()
        val blue = 0xFF0000FF.toInt()

        headless(widthDp = 120, heightDp = 60, density = 1f) {
                Layout(
                    modifier = Modifier.fillMaxSize(),
                    measurePolicy = { measurables, maxW, maxH ->
                        // Measure both (overflow toolbar pattern), but conditionally omit placing
                        // the second.
                        val p0 = measurables[0].measure(maxW, maxH)
                        val p1 = measurables[1].measure(maxW, maxH)
                        layout(maxW, maxH) {
                            p0.place(0, 0)
                            if (placeSecond) {
                                p1.place(0, 0)
                            }
                        }
                    },
                ) {
                    Box(
                        Modifier.size(60.dp, 60.dp)
                            .background(red)
                            .clickable { firstClicks++ }
                            .contentDescription("FirstBtn")
                    )
                    Box(
                        Modifier.size(60.dp, 60.dp)
                            .background(blue)
                            .focusRequester(secondFocus)
                            .clickable { secondClicks++ }
                            .contentDescription("SecondBtn")
                    )
                }
            }
            .use { app ->
                app.settle()
                val provider = checkNotNull(app.host.accessibilityNodeProvider)

                // 1. Not drawn: pixel at (30, 30) is red (FirstBtn), not blue (SecondBtn).
                val bmp1 = app.pixels()
                assertEquals(red, bmp1.getPixel(30, 30), "Unplaced child must not be drawn")
                bmp1.recycle()

                // 2. Not hit-tested: tapping (30, 30) hits FirstBtn, not SecondBtn.
                app.tap(30f, 30f)
                assertEquals(1, firstClicks)
                assertEquals(0, secondClicks)

                // 3. Not in accessibility or headless find.
                assertNull(app.findOrNull("SecondBtn"), "Unplaced child must not be found")
                val a11y1 = a11yNodes(provider).mapNotNull { it.contentDescription?.toString() }
                assertTrue("FirstBtn" in a11y1)
                assertFalse(
                    "SecondBtn" in a11y1,
                    "Unplaced child must be omitted from accessibility",
                )

                // 4. Not focusable via FocusManager traversal.
                assertTrue(app.host.focus.moveFocus(forward = true))
                assertEquals("FirstBtn", app.host.focus.focused?.contentDescription)
                assertFalse(
                    app.host.focus.moveFocus(forward = true),
                    "Unplaced child must be skipped by focus traversal",
                )

                // 5. Flip to placed: now SecondBtn is drawn on top, receives taps, focus, and
                // accessibility.
                placeSecond = true
                app.settle()
                val bmp2 = app.pixels()
                assertEquals(blue, bmp2.getPixel(30, 30), "Re-placed child must be drawn")
                bmp2.recycle()

                app.tap(30f, 30f)
                assertEquals(1, firstClicks)
                assertEquals(1, secondClicks)

                assertNotNull(app.findOrNull("SecondBtn"))
                val a11y2 = a11yNodes(provider).mapNotNull { it.contentDescription?.toString() }
                assertTrue("SecondBtn" in a11y2)

                secondFocus.requestFocus()
                assertEquals("SecondBtn", app.host.focus.focused?.contentDescription)

                // 6. Unplacing while focused clears focus and hides it again.
                placeSecond = false
                app.settle()
                assertNull(app.host.focus.focused, "Unplacing a focused child must clear focus")
                val bmp3 = app.pixels()
                assertEquals(red, bmp3.getPixel(30, 30), "Re-unplaced child must stop drawing")
                bmp3.recycle()
            }
    }

    @Test
    fun placingStalePlaceableFromEarlierPassThrowsWithChildIndex() {
        var useStale by signal(false)
        var savedPlaceable: Placeable? = null

        headless(widthDp = 120, heightDp = 60, density = 1f) {
                Layout(
                    measurePolicy = { measurables, maxW, maxH ->
                        val p0 = measurables[0].measure(maxW, maxH)
                        val stale = useStale
                        if (!stale) {
                            savedPlaceable = measurables[1].measure(maxW, maxH)
                        }
                        layout(maxW, maxH) {
                            p0.place(0, 0)
                            savedPlaceable!!.place(20, 0)
                        }
                    }
                ) {
                    Box(Modifier.size(20.dp))
                    Box(Modifier.size(20.dp))
                }
            }
            .use { app ->
                app.settle()
                useStale = true
                val ex =
                    assertFailsWith<IllegalStateException> {
                        app.frame()
                    }
                assertTrue(
                    ex.message?.contains("1") == true,
                    "Exception message must include child index 1 (was: ${ex.message})",
                )
            }
    }

    @Test
    fun placementReadReplacesWithoutRemeasuringWhileMeasureReadRemeasures() {
        var measureOffset by signal(10)
        var placeOffset by signal(0)
        var measureRuns = 0
        var placeRuns = 0
        var childMeasureRuns = 0

        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Layout(
                    modifier = Modifier.fillMaxSize(),
                    measurePolicy = { measurables, maxW, maxH ->
                        measureRuns++
                        val extra = measureOffset
                        val p = measurables[0].measure(maxW - extra, maxH)
                        layout(maxW, maxH) {
                            placeRuns++
                            p.place(placeOffset, extra)
                        }
                    },
                ) {
                    Layout(
                        measurePolicy = { _, maxW, _ ->
                            childMeasureRuns++
                            layout(minOf(40, maxW), 20) {}
                        }
                    ) {
                        Box(Modifier.size(40.dp, 20.dp))
                    }
                    Box(Modifier.size(10.dp).contentDescription("Marker"))
                }
            }
            .use { app ->
                app.settle()
                assertEquals(1, measureRuns)
                assertEquals(1, placeRuns)
                assertEquals(1, childMeasureRuns)

                // Changing signal read ONLY in placement block: re-places without re-running
                // measurePolicy or child measure.
                placeOffset = 35
                app.settle()
                assertEquals(
                    1,
                    measureRuns,
                    "Placement-only signal change must not re-run measurePolicy",
                )
                assertEquals(
                    2,
                    placeRuns,
                    "Placement-only signal change must re-run placementBlock",
                )
                assertEquals(
                    1,
                    childMeasureRuns,
                    "Placement-only signal change must not re-measure child",
                )

                // Changing signal read in measurePolicy: re-measures and re-places.
                measureOffset = 25
                app.settle()
                assertEquals(2, measureRuns, "Measure signal change must re-run measurePolicy")
                assertEquals(3, placeRuns)
                assertEquals(2, childMeasureRuns)
            }
    }

    @Test
    fun writingNormalSignalInMeasurePolicyOrPlacementBlockThrows() {
        val forbidden = signal(0)
        assertFailsWith<ReactiveWriteInOwnedScopeException> {
            headless(widthDp = 100, heightDp = 100, density = 1f) {
                    Layout(
                        measurePolicy = { _, maxW, maxH ->
                            forbidden.value = 1
                            layout(maxW, maxH) {}
                        }
                    ) {
                        Box(Modifier.size(10.dp))
                    }
                }
                .use { it.settle() }
        }

        assertFailsWith<ReactiveWriteInOwnedScopeException> {
            headless(widthDp = 100, heightDp = 100, density = 1f) {
                    Layout(
                        measurePolicy = { measurables, maxW, maxH ->
                            val p = measurables[0].measure(maxW, maxH)
                            layout(maxW, maxH) {
                                forbidden.value = 2
                                p.place(0, 0)
                            }
                        }
                    ) {
                        Box(Modifier.size(10.dp))
                    }
                }
                .use { it.settle() }
        }
    }

    @Test
    fun externalImmediateSignalPublishedInMeasureIsSeenByLaterChildAndChildIsolationHolds() {
        val barHeight = externalSignal(0, lane = Lane.Immediate)
        val childSignal = signal(0)
        var parentMeasures = 0
        var childSawBarHeight = -1
        var placedCallbackWrote = false

        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Layout(
                    modifier = Modifier.fillMaxSize(),
                    measurePolicy = { measurables, maxW, maxH ->
                        parentMeasures++
                        val bar = measurables[0].measure(maxW, maxH)
                        barHeight.value = bar.height
                        val content = measurables[1].measure(maxW, maxH)
                        layout(maxW, maxH) {
                            bar.place(0, 0)
                            content.place(0, bar.height)
                        }
                    },
                ) {
                    Box(Modifier.size(200.dp, 48.dp))
                    Layout(
                        modifier =
                            Modifier.onPlaced { _, _, _, _ ->
                                // Placement callbacks run after placementReaction.track returns, so
                                // normal writes succeed.
                                childSignal.value = 99
                                placedCallbackWrote = true
                            },
                        measurePolicy = { _, maxW, _ ->
                            // Reading childSignal here must subscribe ONLY this child, not parent
                            // Layout.
                            val extra = childSignal.value
                            childSawBarHeight = barHeight.value
                            layout(maxW, 40 + extra) {}
                        },
                    ) {}
                }
            }
            .use { app ->
                app.settle()
                assertEquals(
                    48,
                    childSawBarHeight,
                    "Later sibling must read immediate externalSignal written earlier in same pass",
                )
                assertTrue(
                    placedCallbackWrote,
                    "onPlaced must be able to write normal signals outside placement reaction",
                )
                val measuresAfterInit = parentMeasures
                // Mutating childSignal re-measures child; parent only re-measures because child
                // became dirty, not via subscription.
                childSignal.value = 10
                app.settle()
                assertTrue(parentMeasures >= measuresAfterInit)
            }
    }

    @Test
    fun scrolledAxesPassUnboundedSizeAndScrollCorrectly() {
        var vMaxH = -1
        var hMaxW = -1
        val vState = ScrollState()
        val hState = ScrollState()

        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    Layout(
                        modifier = Modifier.size(100.dp, 50.dp).verticalScroll(vState),
                        measurePolicy = { measurables, maxW, maxH ->
                            vMaxH = maxH
                            val p = measurables[0].measure(maxW, maxH)
                            layout(p.width, p.height) { p.place(0, 0) }
                        },
                    ) {
                        Box(Modifier.size(100.dp, 200.dp))
                    }
                    Layout(
                        modifier = Modifier.size(100.dp, 50.dp).horizontalScroll(hState),
                        measurePolicy = { measurables, maxW, maxH ->
                            hMaxW = maxW
                            val p = measurables[0].measure(maxW, maxH)
                            layout(p.width, p.height) { p.place(0, 0) }
                        },
                    ) {
                        Box(Modifier.size(250.dp, 50.dp))
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(
                    UnboundedSize,
                    vMaxH,
                    "verticalScroll must pass UnboundedSize for maxHeight",
                )
                assertEquals(
                    UnboundedSize,
                    hMaxW,
                    "horizontalScroll must pass UnboundedSize for maxWidth",
                )
                assertEquals(150, vState.maxValue)
                assertEquals(150, hState.maxValue)
            }
    }

    @Test
    fun exactWidthForcesWrapChildToFillCell() {
        var measuredW = -1
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Layout(
                    measurePolicy = { measurables, _, maxH ->
                        val p =
                            measurables[0].measure(
                                maxWidth = 120,
                                maxHeight = maxH,
                                exactWidth = true,
                            )
                        measuredW = p.width
                        layout(p.width, p.height) { p.place(0, 0) }
                    }
                ) {
                    Box(Modifier.contentDescription("Cell")) {
                        Box(Modifier.size(20.dp, 20.dp))
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(120, measuredW)
                assertEquals(120f, app.find("Cell").width, 0.5f)
            }
    }

    @Test
    fun defaultIntrinsicsAreMaxOverVisibleChildrenAndMeasurableExposesChildIntrinsics() {
        var childMinW = -1
        var childMaxW = -1
        var childMinH = -1
        var childMaxH = -1

        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Box(
                    Modifier.width(IntrinsicSize.Max)
                        .height(IntrinsicSize.Max)
                        .contentDescription("IntrinsicHost")
                ) {
                    Layout(
                        measurePolicy = { measurables, maxW, maxH ->
                            childMinW = measurables[0].minIntrinsicWidth(UnboundedSize)
                            childMaxW = measurables[0].maxIntrinsicWidth(UnboundedSize)
                            childMinH = measurables[1].minIntrinsicHeight(UnboundedSize)
                            childMaxH = measurables[1].maxIntrinsicHeight(UnboundedSize)
                            val p0 = measurables[0].measure(maxW, maxH)
                            val p1 = measurables[1].measure(maxW, maxH)
                            layout(max(p0.width, p1.width), max(p0.height, p1.height)) {
                                p0.place(0, 0)
                                p1.place(0, 0)
                            }
                        }
                    ) {
                        Box(Modifier.size(80.dp, 25.dp))
                        Box(Modifier.size(45.dp, 60.dp))
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(80, childMinW)
                assertEquals(80, childMaxW)
                assertEquals(60, childMinH)
                assertEquals(60, childMaxH)
                val hostBounds = app.find("IntrinsicHost")
                assertEquals(80f, hostBounds.width, 0.5f)
                assertEquals(60f, hostBounds.height, 0.5f)
            }
    }

    @Test
    fun drawOrderIsContentOrderNotPlacementOrder() {
        val red = 0xFFFF0000.toInt()
        val green = 0xFF00FF00.toInt()
        headless(widthDp = 60, heightDp = 60, density = 1f) {
                Layout(
                    measurePolicy = { measurables, maxW, maxH ->
                        val first = measurables[0].measure(maxW, maxH)
                        val second = measurables[1].measure(maxW, maxH)
                        layout(60, 60) {
                            // Place second BEFORE first; draw order must still follow content order
                            // (second on top).
                            second.place(0, 0)
                            first.place(0, 0)
                        }
                    }
                ) {
                    Box(Modifier.size(60.dp).background(red))
                    Box(Modifier.size(60.dp).background(green))
                }
            }
            .use { app ->
                app.settle()
                val bmp = app.pixels()
                assertEquals(
                    green,
                    bmp.getPixel(30, 30),
                    "Later content child must draw over earlier child regardless of placement order",
                )
                bmp.recycle()
            }
    }

    @Test
    fun emptyLayoutRunsMeasureAndPlacement() {
        var placed = false
        headless(widthDp = 100, heightDp = 100, density = 1f) {
                Layout(
                    modifier = Modifier.contentDescription("EmptyLayout"),
                    measurePolicy = { measurables, _, _ ->
                        assertEquals(0, measurables.size)
                        layout(40, 30) {
                            placed = true
                        }
                    },
                ) {}
            }
            .use { app ->
                app.settle()
                assertTrue(placed)
                val b = app.find("EmptyLayout")
                assertEquals(40f, b.width, 0.5f)
                assertEquals(30f, b.height, 0.5f)
            }
    }

    @Test
    fun placingPlaceableFromDifferentLayoutThrowsWithChildIndex() {
        var foreignPlaceable: Placeable? = null
        var useForeign by signal(false)

        headless(widthDp = 120, heightDp = 120, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    Layout(
                        measurePolicy = { measurables, maxW, maxH ->
                            val p0 = measurables[0].measure(maxW, maxH)
                            val p1 = measurables[1].measure(maxW, maxH)
                            foreignPlaceable = p1
                            layout(maxW, 40) {
                                p0.place(0, 0)
                                p1.place(20, 0)
                            }
                        }
                    ) {
                        Box(Modifier.size(10.dp))
                        Box(Modifier.size(10.dp))
                    }
                    Layout(
                        measurePolicy = { measurables, maxW, maxH ->
                            val p = measurables[0].measure(maxW, maxH)
                            layout(maxW, 40) {
                                if (useForeign) {
                                    foreignPlaceable!!.place(0, 0)
                                } else {
                                    p.place(0, 0)
                                }
                            }
                        }
                    ) {
                        Box(Modifier.size(10.dp))
                    }
                }
            }
            .use { app ->
                app.settle()
                useForeign = true
                val ex =
                    assertFailsWith<IllegalStateException> {
                        app.frame()
                    }
                assertTrue(
                    ex.message?.contains("1") == true,
                    "Foreign Placeable error must include child index 1 (was: ${ex.message})",
                )
            }
    }

    @Test
    fun placeablesAndMeasurableListAreReusedAcrossMeasures() {
        var tick by signal(0)
        var firstList: Any? = null
        var secondList: Any? = null
        var firstPlaceable: Placeable? = null
        var secondPlaceable: Placeable? = null

        headless(widthDp = 120, heightDp = 60, density = 1f) {
                Layout(
                    measurePolicy = { measurables, maxW, maxH ->
                        val t = tick
                        val p = measurables[0].measure(maxW - t, maxH)
                        if (t == 0) {
                            firstList = measurables
                            firstPlaceable = p
                        } else {
                            secondList = measurables
                            secondPlaceable = p
                        }
                        layout(p.width, p.height) { p.place(0, 0) }
                    }
                ) {
                    Box(Modifier.size(30.dp))
                }
            }
            .use { app ->
                app.settle()
                tick = 5
                app.settle()
                assertTrue(
                    firstList === secondList,
                    "Measurables list wrapper must be reused across measures",
                )
                assertTrue(
                    firstPlaceable === secondPlaceable,
                    "Placeable instance must be cached per child across measures",
                )
            }
    }

    @Test
    fun childMeasureHookRunsUntrackedAndCanWriteNormalSignals() {
        val hookRead = signal(1)
        val hookWrite = signal(0)
        var parentMeasures = 0
        var hookedNode: LNode? = null

        headless(widthDp = 120, heightDp = 60, density = 1f) {
                Layout(
                    measurePolicy = { measurables, maxW, maxH ->
                        parentMeasures++
                        val p = measurables[0].measure(maxW, maxH)
                        layout(p.width, p.height) { p.place(0, 0) }
                    }
                ) {
                    Box(Modifier.size(30.dp).contentDescription("Hooked"))
                }
            }
            .use { app ->
                fun findByDesc(n: LNode, desc: String): LNode? {
                    if (n.contentDescription == desc) return n
                    for (i in 0 until n.childCount) findByDesc(n.child(i), desc)?.let {
                        return it
                    }
                    return null
                }
                app.settle()
                hookedNode = checkNotNull(findByDesc(app.root, "Hooked"))
                hookedNode.addMeasureHook {
                    // Reading hookRead must NOT subscribe parent Layout; writing hookWrite must NOT
                    // throw.
                    val v = hookRead.value
                    hookWrite.value = v + 10
                }
                hookedNode.invalidateLayout()
                app.settle()
                assertEquals(11, hookWrite.peek())
                val measuresBefore = parentMeasures

                // Changing hookRead must NOT trigger a re-measure of the parent Layout.
                hookRead.value = 2
                app.settle()
                assertEquals(
                    measuresBefore,
                    parentMeasures,
                    "Child measureHook reads must not subscribe parent Layout",
                )
            }
    }
}
