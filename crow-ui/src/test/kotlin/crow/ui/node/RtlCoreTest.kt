package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import crow.runtime.LayoutDirection
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.FabPosition
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.PopupAlignment
import crow.ui.PopupBase
import crow.ui.PopupSide
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScaffoldBase
import crow.ui.SwipeToDismissBase
import crow.ui.SwipeToDismissState
import crow.ui.SwipeToDismissValue
import crow.ui.SymbolLayer
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.TextStyle
import crow.ui.UiEnv
import crow.ui.VectorSymbol
import crow.ui.WithLayoutDirection
import crow.ui.anchor
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.layoutDirection
import crow.ui.offset
import crow.ui.padding
import crow.ui.setContent
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.TestAppHost
import crow.ui.test.headless
import crow.ui.update
import crow.ui.weight
import crow.ui.width
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Comprehensive headless tests for Crow's core RTL engine (`CORE-GAPS.md` §1):
 * - Three-state `LNode` direction inheritance (zero-allocation inheriting descendants)
 * - `WithLayoutDirection` islands (LTR-in-RTL, RTL-in-LTR, nested, zero wrapper node)
 * - Overlays opened inside an island inheriting the island's direction
 * - `PopupBase` placing relative to its anchor's effective direction
 * - Reactive `layoutDirection()` and live host direction flips (`HeadlessApp.setLayoutDirection`)
 * - Mount order (host direction seeded before `setContent`, stamped direction visible on first
 *   modifier run)
 * - Logical edges: `Modifier.padding(start, end)`, `StyleScope.padding`, `RoundedCornerShape`
 *   corners (background, clip, border), `TextNode` `ALIGN_START`/`ALIGN_END` & RTL shaping
 * - `DrawScope.isRtl`
 * - `SwipeToDismissBase` using own node's direction (including inside an island and across live
 *   flip)
 * - `VectorSymbol.autoMirrored` horizontal flip in `IconNode`
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RtlCoreTest {

    private fun renderBitmap(app: HeadlessApp): Bitmap {
        val bmp = Bitmap.createBitmap(app.widthPx, app.heightPx, Bitmap.Config.ARGB_8888)
        app.host.draw(Canvas(bmp))
        return bmp
    }

    /**
     * Asymmetric right-pointing arrow filling only the right half (x in 50..100) of a 100x100
     * viewport.
     */
    private fun asymmetricArrow(autoMirrored: Boolean): VectorSymbol =
        VectorSymbol(
            name = if (autoMirrored) "arrow_mirrored" else "arrow_fixed",
            viewportWidth = 100f,
            viewportHeight = 100f,
            layers = listOf(SymbolLayer(pathData = "M55,15 L95,50 L55,85 Z")),
            autoMirrored = autoMirrored,
        )

    private class ProbeModifier(outer: Modifier, private val onApply: (LNode) -> Unit) :
        Modifier(outer) {
        override fun applySelf(node: LNode, env: UiEnv) {
            onApply(node)
        }
    }

    private fun LNode.hasNodeExt(): Boolean {
        val field = LNode::class.java.getDeclaredField("ext")
        field.isAccessible = true
        return field.get(this) != null
    }

    @Test
    fun withLayoutDirectionIslandsNestedZeroWrapperAndZeroAllocInheritance() {
        var rootDirRead: LayoutDirection? = null
        var outerIslandDirRead: LayoutDirection? = null
        var innerIslandDirRead: LayoutDirection? = null

        headless(
                widthDp = 300,
                heightDp = 240,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                rootDirRead = layoutDirection().value
                Column(Modifier.fillMaxSize()) {
                    // Direct RTL root row: "R1" on right, "R2" on left.
                    Row(Modifier.fillMaxWidth().height(40.dp)) {
                        Box(Modifier.width(60.dp).height(40.dp)) { Text("R1") }
                        Box(Modifier.width(60.dp).height(40.dp)) { Text("R2") }
                    }

                    // LTR island inside an RTL root, containing direct Row children with weight
                    // (verifies WithLayoutDirection emits NO wrapper node!).
                    Row(Modifier.fillMaxWidth().height(40.dp)) {
                        WithLayoutDirection(LayoutDirection.Ltr) {
                            outerIslandDirRead = layoutDirection().value
                            Box(Modifier.weight(1f).height(40.dp)) { Text("W1") }
                            Box(Modifier.weight(1f).height(40.dp)) { Text("W2") }
                        }
                    }

                    // LTR island with a Row inside + nested RTL island inside it.
                    WithLayoutDirection(LayoutDirection.Ltr) {
                        Column(Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth().height(40.dp)) {
                                Box(Modifier.width(60.dp).height(40.dp)) { Text("L1") }
                                Box(Modifier.width(60.dp).height(40.dp)) { Text("L2") }
                            }
                            WithLayoutDirection(LayoutDirection.Rtl) {
                                innerIslandDirRead = layoutDirection().value
                                Row(Modifier.fillMaxWidth().height(40.dp)) {
                                    Box(Modifier.width(60.dp).height(40.dp)) { Text("N1") }
                                    Box(Modifier.width(60.dp).height(40.dp)) { Text("N2") }
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(LayoutDirection.Rtl, rootDirRead)
                assertEquals(LayoutDirection.Ltr, outerIslandDirRead)
                assertEquals(LayoutDirection.Rtl, innerIslandDirRead)

                // Root RTL row: R1 is to the right of R2.
                val r1 = app.find("R1")
                val r2 = app.find("R2")
                assertTrue(
                    r1.left > r2.right,
                    "RTL root row should place R1 right of R2: r1=$r1 r2=$r2",
                )

                // Direct children of Row inside WithLayoutDirection: no wrapper node, weights still
                // work!
                val col = app.root.child(0)
                val weightedRow = col.child(1)
                assertEquals(
                    2,
                    weightedRow.childCount,
                    "WithLayoutDirection must not insert a wrapper LNode",
                )
                assertEquals(150, weightedRow.child(0).measuredWidth)
                assertEquals(150, weightedRow.child(1).measuredWidth)

                // LTR island inside RTL root: L1 is to the left of L2.
                val l1 = app.find("L1")
                val l2 = app.find("L2")
                assertTrue(
                    l1.right <= l2.left,
                    "LTR island should place L1 left of L2: l1=$l1 l2=$l2",
                )

                // Nested RTL island inside LTR island: N1 is to the right of N2.
                val n1 = app.find("N1")
                val n2 = app.find("N2")
                assertTrue(
                    n1.left >= n2.right,
                    "Nested RTL island should place N1 right of N2: n1=$n1 n2=$n2",
                )

                // Zero-allocation inheritance: plain inheriting descendants must NOT allocate
                // NodeExt.
                val rtlRootRow = col.child(0)
                assertFalse(rtlRootRow.hasNodeExt(), "Inheriting Row should not allocate NodeExt")
                assertFalse(
                    rtlRootRow.child(0).hasNodeExt(),
                    "Inheriting Box child should not allocate NodeExt",
                )
                // The stamped island root allocates NodeExt for F_DIR_EXPLICIT, but its inheriting
                // children do not.
                val ltrIslandColumn = col.child(2)
                assertTrue(
                    ltrIslandColumn.hasNodeExt(),
                    "Island root node carries explicit direction in NodeExt",
                )
                assertFalse(
                    ltrIslandColumn.child(0).hasNodeExt(),
                    "Inheriting Row inside island should not allocate NodeExt",
                )
            }
    }

    @Test
    fun rtlIslandInsideLtrRootMirrorsOnlyInsideIsland() {
        headless(
                widthDp = 300,
                heightDp = 120,
                density = 1f,
                layoutDirection = LayoutDirection.Ltr,
            ) {
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().height(40.dp)) {
                        Box(Modifier.width(60.dp).height(40.dp)) { Text("Host1") }
                        Box(Modifier.width(60.dp).height(40.dp)) { Text("Host2") }
                    }
                    WithLayoutDirection(LayoutDirection.Rtl) {
                        Row(Modifier.fillMaxWidth().height(40.dp)) {
                            Box(Modifier.width(60.dp).height(40.dp)) { Text("Iso1") }
                            Box(Modifier.width(60.dp).height(40.dp)) { Text("Iso2") }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(app.find("Host1").left < app.find("Host2").left)
                assertTrue(app.find("Iso1").left > app.find("Iso2").left)
            }
    }

    @Test
    fun overlayOpenedInsideIslandInheritsIslandDirection() {
        var open by signal(true)
        var dialogDir: LayoutDirection? = null

        headless(
                widthDp = 320,
                heightDp = 240,
                density = 1f,
                layoutDirection = LayoutDirection.Ltr,
            ) {
                WithLayoutDirection(LayoutDirection.Rtl) {
                    DialogBase(open = open, onDismissRequest = { open = false }) {
                        dialogDir = layoutDirection().value
                        Row(Modifier.width(200.dp).height(48.dp)) {
                            Box(Modifier.width(60.dp).height(48.dp)) { Text("DlgStart") }
                            Box(Modifier.width(60.dp).height(48.dp)) { Text("DlgEnd") }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(LayoutDirection.Rtl, dialogDir)
                val dlgStart = app.find("DlgStart")
                val dlgEnd = app.find("DlgEnd")
                assertTrue(
                    dlgStart.left > dlgEnd.left,
                    "Dialog opened inside RTL island must inherit RTL layout: start=$dlgStart end=$dlgEnd",
                )
            }
    }

    @Test
    fun popupPlacesByAnchorsEffectiveDirectionNotHostDirection() {
        val anchorRef = AnchorRef()
        headless(
                widthDp = 320,
                heightDp = 240,
                density = 1f,
                layoutDirection = LayoutDirection.Ltr,
            ) {
                Box(Modifier.fillMaxSize()) {
                    // Place anchor inside an RTL island inside an LTR host.
                    WithLayoutDirection(LayoutDirection.Rtl) {
                        Box(Modifier.padding(start = 60.dp, top = 40.dp)) {
                            Box(
                                Modifier.size(width = 160.dp, height = 32.dp)
                                    .anchor(anchorRef)
                                    .contentDescription("AnchorBox")
                            )
                        }
                    }
                    // PopupBase opened OUTSIDE the island, anchored to the RTL-island anchor:
                    // PopupAlignment.Start must align to the anchor's start edge (right edge in
                    // RTL!).
                    PopupBase(
                        open = true,
                        anchor = anchorRef,
                        onDismissRequest = {},
                        side = PopupSide.Below,
                        alignment = PopupAlignment.Start,
                    ) {
                        Box(
                            Modifier.size(width = 40.dp, height = 24.dp)
                                .contentDescription("PopBox")
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val anchor = app.find("AnchorBox")
                val pop = app.find("PopBox")
                // The anchor is RTL, so Start means its right edge: the popup's right edge goes
                // there
                // (an LTR host would put the popup's left edge on the anchor's left edge instead).
                assertEquals(
                    anchor.right,
                    pop.right,
                    1f,
                    "Start-aligned popup must share the RTL anchor's right edge: anchor=$anchor pop=$pop",
                )
                assertTrue(
                    pop.left > anchor.left + 1f,
                    "Popup must not be left-aligned to the RTL anchor: anchor=$anchor pop=$pop",
                )
            }
    }

    @Test
    fun mountOrderSeedsHostDirectionBeforeSetContentAndFirstModifierRun() {
        var dirDuringMount: LayoutDirection? = null
        var firstModifierRunEffectiveRtl: Boolean? = null
        var islandFirstModifierRunEffectiveRtl: Boolean? = null
        var leafFirstModifierRunEffectiveRtl: Boolean? = null

        headless(
                widthDp = 240,
                heightDp = 120,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                dirDuringMount = layoutDirection().peek()
                val probeHost =
                    ProbeModifier(Modifier) { node ->
                        firstModifierRunEffectiveRtl = node.effectiveRtl()
                    }
                val probeIsland =
                    ProbeModifier(Modifier) { node ->
                        islandFirstModifierRunEffectiveRtl = node.effectiveRtl()
                    }
                // A leaf (Text) goes through emit(), containers through container(): probe both.
                val probeLeaf =
                    ProbeModifier(Modifier) { node ->
                        leafFirstModifierRunEffectiveRtl = node.effectiveRtl()
                    }
                Column(probeHost.fillMaxWidth()) {
                    Text("Leaf", modifier = probeLeaf)
                    WithLayoutDirection(LayoutDirection.Ltr) {
                        Box(probeIsland.size(20.dp))
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(
                    LayoutDirection.Rtl,
                    dirDuringMount,
                    "Host direction must be seeded before setContent runs",
                )
                assertEquals(
                    true,
                    firstModifierRunEffectiveRtl,
                    "Node must resolve host RTL on first synchronous modifier run",
                )
                assertEquals(
                    false,
                    islandFirstModifierRunEffectiveRtl,
                    "Island root must resolve explicit LTR on first synchronous modifier run",
                )
                assertEquals(
                    true,
                    leafFirstModifierRunEffectiveRtl,
                    "A leaf node must be attached (and resolve host RTL) before its modifiers run",
                )
            }
    }

    @Test
    fun setContentSeedsHostDirectionFromAppHostBeforeTheViewResolvesItsOwn() {
        // On a device the view's own direction resolves only once it is attached; until then the
        // app host's configuration is the source. Leave the view LTR and say RTL only through it.
        var dirDuringMount: LayoutDirection? = null
        var rootRtlDuringMount: Boolean? = null
        val view = CrowView(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        val appHost = TestAppHost(initialLayoutDirection = LayoutDirection.Rtl)
        val owner =
            view.setContent(savedInstanceState = null, appHost = appHost) {
                dirDuringMount = layoutDirection().peek()
                Box(
                    ProbeModifier(Modifier) { node -> rootRtlDuringMount = node.effectiveRtl() }
                        .size(10.dp)
                )
            }
        try {
            assertEquals(
                LayoutDirection.Rtl,
                dirDuringMount,
                "layoutDirection() must read the app host's RTL during mount",
            )
            assertEquals(
                true,
                rootRtlDuringMount,
                "Nodes must resolve the app host's RTL during mount",
            )
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun liveHostFlipUpdatesReactiveDirectionOffsetDrawScopeAndPadding() {
        var lastDrawIsRtl: Boolean? = null
        headless(
                widthDp = 240,
                heightDp = 220,
                density = 1f,
                layoutDirection = LayoutDirection.Ltr,
            ) {
                val dir = layoutDirection()
                Column(Modifier.fillMaxSize()) {
                    // 1. Component capturing layoutDirection() at mount for physical offset.
                    Box(Modifier.fillMaxWidth().height(30.dp)) {
                        Box(
                            Modifier.size(20.dp).offset {
                                Offset(if (dir.value == LayoutDirection.Rtl) -24f else 24f, 0f)
                            }
                        ) {
                            Text("Off")
                        }
                    }
                    // 2. DrawScope.isRtl check.
                    Box(
                        Modifier.size(width = 100.dp, height = 20.dp).drawBehind {
                            lastDrawIsRtl = isRtl
                            drawRect(
                                0xFF0000FF.toInt(),
                                left = if (isRtl) width / 2f else 0f,
                                right = if (isRtl) width else width / 2f,
                            )
                        }
                    )
                    // 3. Modifier.padding(start, end)
                    Box(Modifier.fillMaxWidth().height(30.dp).padding(start = 32.dp, end = 4.dp)) {
                        Box(Modifier.size(16.dp)) { Text("ModPad") }
                    }
                    // 4. Sibling inside explicit LTR island must stay LTR across host flip.
                    WithLayoutDirection(LayoutDirection.Ltr) {
                        Row(Modifier.fillMaxWidth().height(30.dp)) {
                            Box(Modifier.width(50.dp).height(30.dp)) { Text("Pin1") }
                            Box(Modifier.width(50.dp).height(30.dp)) { Text("Pin2") }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(false, lastDrawIsRtl)
                val offLtr = app.find("Off")
                val modPadLtr = app.find("ModPad")
                // In LTR: Off sits at 0 + 24 = 24; ModPad & StyPad sit at x = 32.
                assertEquals(24f, offLtr.left, 1f)
                assertEquals(32f, modPadLtr.left, 1f)
                assertTrue(app.find("Pin1").left < app.find("Pin2").left)

                // Live flip host to RTL.
                app.setLayoutDirection(LayoutDirection.Rtl)
                app.settle()
                assertEquals(true, lastDrawIsRtl, "DrawScope.isRtl must update on live host flip")
                val offRtl = app.find("Off")
                val modPadRtl = app.find("ModPad")
                // In RTL: Box TopStart aligns Off at right (240 - 20 = 220), then offset(-24) ->
                // 196.
                assertEquals(196f, offRtl.left, 1f)
                // In RTL: start=32 is right edge, end=4 is left edge; TopStart places 16dp box at
                // 240 - 32 - 16 = 192.
                assertEquals(192f, modPadRtl.left, 1f)
                // Pinned LTR island stayed LTR!
                assertTrue(app.find("Pin1").left < app.find("Pin2").left)

                // Live flip host back to LTR.
                app.setLayoutDirection(LayoutDirection.Ltr)
                app.settle()
                assertEquals(false, lastDrawIsRtl)
                assertEquals(24f, app.find("Off").left, 1f)
                assertEquals(32f, app.find("ModPad").left, 1f)
            }
    }

    @Test
    fun roundedCornerShapeMirrorsTopStartInRtlForBackgroundClipAndBorder() {
        val asymmetricShape =
            RoundedCornerShape(
                topStart = 28.dp,
                topEnd = 0.dp,
                bottomEnd = 0.dp,
                bottomStart = 0.dp,
            )
        val fillColor = 0xFFFF0000.toInt()
        val borderColor = 0xFF00AA00.toInt()
        val bg = 0xFFFFFFFF.toInt()

        headless(
                widthDp = 220,
                heightDp = 100,
                density = 1f,
                layoutDirection = LayoutDirection.Ltr,
            ) {
                Row(Modifier.fillMaxSize().background(bg).padding(10.dp)) {
                    // 1. Background + border with asymmetric topStart corner.
                    Box(
                        Modifier.size(60.dp)
                            .background(fillColor, asymmetricShape)
                            .border(4.dp, borderColor, asymmetricShape)
                    )
                    Box(Modifier.width(20.dp))
                    // 2. Clipped child fill with asymmetric topStart corner.
                    Box(Modifier.size(60.dp).clip(asymmetricShape)) {
                        Box(Modifier.fillMaxSize().background(fillColor))
                    }
                }
            }
            .use { app ->
                app.settle()
                val ltrBmp = renderBitmap(app)
                try {
                    // Box 1 sits at x=10..70, y=10..70. Top-left corner (12, 12) is rounded (white
                    // bg),
                    // top-right corner (68, 12) is sharp (border green).
                    assertEquals(
                        bg,
                        ltrBmp.getPixel(12, 12),
                        "LTR bg/border top-left must be rounded",
                    )
                    assertNotEquals(
                        bg,
                        ltrBmp.getPixel(68, 12),
                        "LTR bg/border top-right must be sharp",
                    )

                    // Box 2 (clipped) sits at x=90..150, y=10..70.
                    assertEquals(
                        bg,
                        ltrBmp.getPixel(92, 12),
                        "LTR clipped top-left must be rounded",
                    )
                    assertEquals(
                        fillColor,
                        ltrBmp.getPixel(148, 12),
                        "LTR clipped top-right must be sharp",
                    )
                } finally {
                    ltrBmp.recycle()
                }

                // Flip live to RTL: Box 1 is now at x=150..210, Box 2 is at x=70..130.
                app.setLayoutDirection(LayoutDirection.Rtl)
                app.settle()
                val rtlBmp = renderBitmap(app)
                try {
                    // Box 1 at x=150..210: topStart is now top-RIGHT (208, 12) -> rounded (white);
                    // top-LEFT (152, 12) is sharp (not white).
                    assertNotEquals(
                        bg,
                        rtlBmp.getPixel(152, 12),
                        "RTL bg/border top-left must be sharp",
                    )
                    assertEquals(
                        bg,
                        rtlBmp.getPixel(208, 12),
                        "RTL bg/border top-right must be rounded",
                    )

                    // Box 2 (clipped) at x=70..130: top-LEFT (72, 12) is sharp (red); top-RIGHT
                    // (128, 12) is rounded (white).
                    assertEquals(
                        fillColor,
                        rtlBmp.getPixel(72, 12),
                        "RTL clipped top-left must be sharp",
                    )
                    assertEquals(
                        bg,
                        rtlBmp.getPixel(128, 12),
                        "RTL clipped top-right must be rounded",
                    )
                } finally {
                    rtlBmp.recycle()
                }
            }
    }

    @Test
    fun textNodeStartEndAlignmentMirrorsInRtlForSingleAndMultilineText() {
        val bg = 0xFFFFFFFF.toInt()
        val ink = 0xFF000000.toInt()
        val startStyle = TextStyle(fontSizeSp = 18f, color = ink, textAlign = TextAlign.Start)
        val endStyle = TextStyle(fontSizeSp = 18f, color = ink, textAlign = TextAlign.End)

        fun horizontalInkCentroid(bmp: Bitmap, yStart: Int, yEnd: Int): Float {
            var sumX = 0.0
            var count = 0
            for (y in yStart until yEnd) {
                for (x in 0 until bmp.width) {
                    val p = bmp.getPixel(x, y)
                    if (Color.red(p) < 200 || Color.green(p) < 200 || Color.blue(p) < 200) {
                        sumX += x
                        count++
                    }
                }
            }
            assertTrue(count > 0, "Expected dark text ink in y=$yStart..$yEnd")
            return (sumX / count).toFloat()
        }

        headless(
                widthDp = 240,
                heightDp = 180,
                density = 1f,
                layoutDirection = LayoutDirection.Ltr,
            ) {
                Column(Modifier.fillMaxSize().background(bg)) {
                    Text("Hi", style = startStyle, modifier = Modifier.fillMaxWidth().height(40.dp))
                    Text("Hi", style = endStyle, modifier = Modifier.fillMaxWidth().height(40.dp))
                    Text(
                        "Short wrap\nline",
                        style = startStyle,
                        modifier = Modifier.fillMaxWidth().height(80.dp),
                    )
                }
            }
            .use { app ->
                app.settle()
                val ltrBmp = renderBitmap(app)
                val ltrStartCx: Float
                val ltrEndCx: Float
                val ltrMultiCx: Float
                try {
                    ltrStartCx = horizontalInkCentroid(ltrBmp, 0, 40)
                    ltrEndCx = horizontalInkCentroid(ltrBmp, 40, 80)
                    ltrMultiCx = horizontalInkCentroid(ltrBmp, 80, 160)
                } finally {
                    ltrBmp.recycle()
                }
                assertTrue(
                    ltrStartCx < 100f,
                    "LTR TextAlign.Start should draw on left: cx=$ltrStartCx",
                )
                assertTrue(ltrEndCx > 140f, "LTR TextAlign.End should draw on right: cx=$ltrEndCx")
                assertTrue(
                    ltrMultiCx < 110f,
                    "LTR multiline Start should draw on left: cx=$ltrMultiCx",
                )

                app.setLayoutDirection(LayoutDirection.Rtl)
                app.settle()
                val rtlBmp = renderBitmap(app)
                val rtlStartCx: Float
                val rtlEndCx: Float
                val rtlMultiCx: Float
                try {
                    rtlStartCx = horizontalInkCentroid(rtlBmp, 0, 40)
                    rtlEndCx = horizontalInkCentroid(rtlBmp, 40, 80)
                    rtlMultiCx = horizontalInkCentroid(rtlBmp, 80, 160)
                } finally {
                    rtlBmp.recycle()
                }
                assertTrue(
                    rtlStartCx > 140f,
                    "RTL TextAlign.Start should draw on right: cx=$rtlStartCx",
                )
                assertTrue(rtlEndCx < 100f, "RTL TextAlign.End should draw on left: cx=$rtlEndCx")
                assertTrue(
                    rtlMultiCx > 130f,
                    "RTL multiline Start should draw on right: cx=$rtlMultiCx",
                )
            }
    }

    @Test
    fun swipeToDismissBaseUsesOwnDirectionInIslandAndLiveFlip() {
        val islandState = SwipeToDismissState()
        val hostState = SwipeToDismissState()
        var islandDismissed: SwipeToDismissValue? = null
        var hostDismissed: SwipeToDismissValue? = null

        headless(
                widthDp = 300,
                heightDp = 160,
                density = 1f,
                layoutDirection = LayoutDirection.Ltr,
            ) {
                Column(Modifier.fillMaxSize()) {
                    // Inside an RTL island inside an LTR host: dragging LEFT must dismiss as
                    // StartToEnd!
                    WithLayoutDirection(LayoutDirection.Rtl) {
                        SwipeToDismissBase(
                            state = islandState,
                            modifier = Modifier.fillMaxWidth().height(60.dp),
                            onDismissed = { islandDismissed = it },
                            backgroundContent = { Box(Modifier.fillMaxSize()) },
                        ) {
                            Box(Modifier.fillMaxSize()) { Text("IslandRow") }
                        }
                    }
                    // Directly under host: starts LTR, then flips live to RTL.
                    SwipeToDismissBase(
                        state = hostState,
                        modifier = Modifier.fillMaxWidth().height(60.dp),
                        onDismissed = { hostDismissed = it },
                        backgroundContent = { Box(Modifier.fillMaxSize()) },
                    ) {
                        Box(Modifier.fillMaxSize()) { Text("HostRow") }
                    }
                }
            }
            .use { app ->
                app.settle()
                val islandBounds = app.find("IslandRow")
                // Drag LEFT (from x=260 to x=40) inside the RTL island -> StartToEnd!
                app.drag(
                    fromXDp = 260f,
                    fromYDp = islandBounds.centerY,
                    toXDp = 40f,
                    toYDp = islandBounds.centerY,
                )
                app.settle()
                assertEquals(SwipeToDismissValue.StartToEnd, islandState.currentValue)
                assertEquals(SwipeToDismissValue.StartToEnd, islandDismissed)
                assertTrue(
                    islandState.offset < -100f,
                    "RTL StartToEnd should settle at negative offset, was ${islandState.offset}",
                )

                // Flip host live to RTL, then drag HostRow RIGHT -> EndToStart!
                app.setLayoutDirection(LayoutDirection.Rtl)
                app.settle()
                val hostBounds = app.find("HostRow")
                app.drag(
                    fromXDp = 40f,
                    fromYDp = hostBounds.centerY,
                    toXDp = 260f,
                    toYDp = hostBounds.centerY,
                )
                app.settle()
                assertEquals(SwipeToDismissValue.EndToStart, hostState.currentValue)
                assertEquals(SwipeToDismissValue.EndToStart, hostDismissed)
                assertTrue(
                    hostState.offset > 100f,
                    "RTL EndToStart should settle at positive offset, was ${hostState.offset}",
                )
            }
    }

    @Test
    fun vectorSymbolAutoMirroredFlipsHorizontallyInRtlAndRespectsOptOut() {
        val mirroredSym = asymmetricArrow(autoMirrored = true)
        val fixedSym = asymmetricArrow(autoMirrored = false)
        val bg = 0xFFFFFFFF.toInt()
        val tint = 0xFF0000FF.toInt()

        fun countBluePixels(bmp: Bitmap, xStart: Int, xEnd: Int, yStart: Int, yEnd: Int): Int {
            var c = 0
            for (y in yStart until yEnd) {
                for (x in xStart until xEnd) {
                    val p = bmp.getPixel(x, y)
                    if (Color.blue(p) > 200 && Color.red(p) < 80) c++
                }
            }
            return c
        }

        headless(
                widthDp = 100,
                heightDp = 200,
                density = 1f,
                layoutDirection = LayoutDirection.Ltr,
            ) {
                Column(Modifier.fillMaxSize().background(bg)) {
                    Icon(mirroredSym, tint = tint, modifier = Modifier.size(100.dp))
                    Icon(fixedSym, tint = tint, modifier = Modifier.size(100.dp))
                }
            }
            .use { app ->
                app.settle()
                val ltrBmp = renderBitmap(app)
                try {
                    // Both arrows occupy right half (x=50..100) in LTR.
                    assertEquals(
                        0,
                        countBluePixels(ltrBmp, 0, 48, 0, 100),
                        "LTR mirrored icon should have no ink on left half",
                    )
                    assertTrue(
                        countBluePixels(ltrBmp, 52, 100, 0, 100) > 100,
                        "LTR mirrored icon should draw on right half",
                    )
                    assertEquals(0, countBluePixels(ltrBmp, 0, 48, 100, 200))
                    assertTrue(countBluePixels(ltrBmp, 52, 100, 100, 200) > 100)
                } finally {
                    ltrBmp.recycle()
                }

                // Flip live to RTL: autoMirrored icon flips to left half; fixed icon stays on right
                // half.
                app.setLayoutDirection(LayoutDirection.Rtl)
                app.settle()
                val rtlBmp = renderBitmap(app)
                try {
                    assertTrue(
                        countBluePixels(rtlBmp, 0, 48, 0, 100) > 100,
                        "RTL autoMirrored icon must flip to left half",
                    )
                    assertEquals(
                        0,
                        countBluePixels(rtlBmp, 52, 100, 0, 100),
                        "RTL autoMirrored icon should leave right half empty",
                    )
                    assertEquals(
                        0,
                        countBluePixels(rtlBmp, 0, 48, 100, 200),
                        "Non-mirrored icon must NOT flip in RTL",
                    )
                    assertTrue(
                        countBluePixels(rtlBmp, 52, 100, 100, 200) > 100,
                        "Non-mirrored icon stays on right half in RTL",
                    )
                } finally {
                    rtlBmp.recycle()
                }

                if (System.getenv("CROW_WRITE_RTL_PNGS") == "1") {
                    app.png(
                        File("build/test-pngs/rtl/core-icon-mirror-rtl.png").also {
                            it.parentFile?.mkdirs()
                        }
                    )
                }
            }
    }

    @Test
    fun graphicsLayerStartCornerRoundsTheRightCornerInRtlOnce() {
        val fill = 0xFFFF0000.toInt()
        // The layer path resolves start/end itself; drawing must not flip those radii a second
        // time.
        headless(
                widthDp = 120,
                heightDp = 120,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                Box(
                    Modifier.size(80.dp)
                        .graphicsLayer { cornerTopStart = 30f }
                        .background(fill)
                        .contentDescription("Layered")
                )
            }
            .use { app ->
                app.settle()
                fun find(n: LNode): LNode? {
                    if (n.contentDescription == "Layered") return n
                    for (i in 0 until n.childCount) find(n.child(i))?.let {
                        return it
                    }
                    return null
                }
                val node = checkNotNull(find(app.root))
                // Draw the node alone on a software canvas: the transformed (non-RenderNode) path,
                // which
                // clips to the layer corners (Robolectric doesn't clip RenderNodes to a path
                // outline).
                val bmp = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
                try {
                    node.draw(Canvas(bmp), 0f, 0f)
                    // RTL: the start corner is the top-RIGHT one.
                    assertEquals(
                        0,
                        bmp.getPixel(78, 1),
                        "RTL layer cornerTopStart must round the top-right corner",
                    )
                    assertEquals(
                        fill,
                        bmp.getPixel(1, 1),
                        "RTL layer top-left (end) corner must stay sharp",
                    )
                } finally {
                    bmp.recycle()
                }
            }
    }

    @Test
    fun scaffoldFabStartAndContentPaddingFollowLayoutDirectionWhileInsetsStayPhysical() {
        var env: UiEnv? = null
        headless(
                widthDp = 300,
                heightDp = 400,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                env = crow.ui.currentUiEnv()
                ScaffoldBase(
                    floatingActionButton = { Box(Modifier.size(40.dp).contentDescription("Fab")) },
                    fabPosition = FabPosition.Start,
                ) { padding ->
                    Box(Modifier.fillMaxSize().padding(padding)) {
                        Box(Modifier.size(10.dp).contentDescription("Probe"))
                    }
                }
            }
            .use { app ->
                // A 24 px inset on the physical left, 8 px on the physical right.
                checkNotNull(env)
                    .insets
                    .update(
                        android.view.WindowInsets.Builder()
                            .setInsets(
                                android.view.WindowInsets.Type.systemBars(),
                                android.graphics.Insets.of(24, 0, 8, 0),
                            )
                            .build()
                    )
                app.settle()
                // RTL: Start is the right side, and the start padding is the right-hand (8 px)
                // inset.
                assertTrue(
                    app.find("Fab").right > 250f,
                    "RTL FabPosition.Start must sit on the right: ${app.find("Fab")}",
                )
                assertEquals(
                    282f,
                    app.find("Probe").left,
                    1f,
                    "RTL content start padding must be the right inset (300 - 8 - 10)",
                )

                app.setLayoutDirection(LayoutDirection.Ltr)
                app.settle()
                assertTrue(
                    app.find("Fab").left < 50f,
                    "LTR FabPosition.Start must sit on the left: ${app.find("Fab")}",
                )
                assertEquals(
                    24f,
                    app.find("Probe").left,
                    1f,
                    "LTR content start padding must be the left inset",
                )
            }
    }

    @Test
    fun accessibilityBoundsAreTheNodesOwnBoxWhenStartPaddingPrecedesItsSize() {
        for (dir in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            headless(widthDp = 200, heightDp = 100, density = 1f, layoutDirection = dir) {
                    // Asymmetric start padding resolves in the layout chain: TalkBack must get the
                    // 20 dp clickable box, not the 50 dp outer bounds that include the padding.
                    Box(
                        Modifier.padding(start = 30.dp)
                            .size(20.dp)
                            .clickable {}
                            .contentDescription("Target")
                    )
                }
                .use { app ->
                    app.settle()
                    val provider = checkNotNull(app.host.accessibilityNodeProvider)
                    provider.createAccessibilityNodeInfo(
                        android.view.accessibility.AccessibilityNodeProvider.HOST_VIEW_ID
                    )
                    fun findTarget(n: LNode): LNode? {
                        if (n.contentDescription == "Target") return n
                        for (i in 0 until n.childCount) findTarget(n.child(i))?.let {
                            return it
                        }
                        return null
                    }
                    val target =
                        checkNotNull(findTarget(app.root)) { "Target node must exist ($dir)" }
                    val info = provider.createAccessibilityNodeInfo(target.accessibilityId())
                    val rect = android.graphics.Rect()
                    @Suppress("DEPRECATION")
                    checkNotNull(info, { "Target must be exposed ($dir)" }).getBoundsInParent(rect)
                    val expected =
                        if (dir == LayoutDirection.Rtl) android.graphics.Rect(150, 0, 170, 20)
                        else android.graphics.Rect(30, 0, 50, 20)
                    assertEquals(
                        expected,
                        rect,
                        "Accessibility bounds must be the node's own box in $dir",
                    )
                }
        }
    }

    @Test
    fun wrappedLatinTextInAnRtlLayoutKeepsLtrParagraphOrderButStartsOnTheRight() {
        headless(
                widthDp = 160,
                heightDp = 200,
                density = 1f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                Column(Modifier.fillMaxSize()) {
                    Text(
                        "Peel depth cards and rotate a cube with one finger.",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "\u0645\u0631\u062d\u0628\u0627 \u0628\u0643\u0645 \u0641\u064a \u0627\u0644\u0639\u0631\u0636 \u0627\u0644\u062a\u062c\u0631\u064a\u0628\u064a \u0644\u0644\u0645\u0643\u0648\u0646\u0627\u062a.",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            .use { app ->
                app.settle()
                fun layoutOf(prefix: String): android.text.Layout {
                    fun find(n: LNode): TextNode? {
                        if (n is TextNode && n.text.startsWith(prefix)) return n
                        for (i in 0 until n.childCount) find(n.child(i))?.let {
                            return it
                        }
                        return null
                    }
                    val node = checkNotNull(find(app.root)) { "no text starting with $prefix" }
                    val f =
                        TextNode::class.java.getDeclaredField("layout").apply {
                            isAccessible = true
                        }
                    return checkNotNull(f.get(node) as android.text.Layout?) {
                        "$prefix must wrap (StaticLayout)"
                    }
                }
                val latin = layoutOf("Peel")
                assertTrue(latin.lineCount > 1, "The Latin sentence must wrap")
                // Content decides the paragraph direction: the period stays at the end of the
                // sentence.
                assertEquals(android.text.Layout.DIR_LEFT_TO_RIGHT, latin.getParagraphDirection(0))
                // Start is the layout's start: lines hug the right edge in an RTL layout.
                assertTrue(
                    latin.getLineRight(0) >= latin.width - 2f,
                    "RTL Start must align the Latin lines right: ${latin.getLineRight(0)} of ${latin.width}",
                )

                val arabic = layoutOf("\u0645")
                assertEquals(android.text.Layout.DIR_RIGHT_TO_LEFT, arabic.getParagraphDirection(0))
                assertTrue(
                    arabic.getLineRight(0) >= arabic.width - 2f,
                    "Arabic lines must hug the right edge too",
                )
            }
    }
}
