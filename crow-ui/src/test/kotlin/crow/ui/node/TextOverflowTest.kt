package crow.ui.node

import android.util.TypedValue
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.TextStyle
import crow.ui.clickable
import crow.ui.dp
import crow.ui.test.headless
import crow.ui.width
import kotlin.math.ceil
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric tests for `Text(maxLines, minLines, softWrap, overflow)` and `TextStyle(lineHeightSp,
 * letterSpacingSp)`:
 * - two-line ellipsis across widths and font scales,
 * - `Clip`, `Ellipsis`, `StartEllipsis`, `MiddleEllipsis`,
 * - `softWrap = false` with `Clip` and `Ellipsis` (including explicit newlines),
 * - `minLines` reserving height (short text, empty text, capped by `maxLines`),
 * - `lineHeightSp` and `letterSpacingSp` (single-line and multi-line),
 * - live updates re-measuring only the changed `TextNode` without remounting or dirtying siblings,
 * - `@LeafVariant("TextLeaf")` binding fusion preserving overflow/line parameters,
 * - accessibility exposing the full un-truncated string even when visually ellipsized.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TextOverflowTest {

    private val longText =
        "The quick brown fox jumps over the lazy dog while exploring fine-grained reactive layout systems on Android."

    private fun collectTexts(root: LNode): List<TextNode> {
        val out = ArrayList<TextNode>()
        fun walk(n: LNode) {
            if (n is TextNode) out += n
            for (i in 0 until n.childCount) walk(n.child(i))
        }
        walk(root)
        return out
    }

    @Test
    fun twoLinesThenEllipsisAcrossWidthsAndFontScales() {
        val widths = listOf(120, 180, 260)
        val fontScales = listOf(1.0f, 1.5f, 2.0f)
        for (fontScale in fontScales) {
            for (widthDp in widths) {
                headless(widthDp = 400, fontScale = fontScale) {
                        Text(
                            longText,
                            style = TextStyle(fontSizeSp = 16f),
                            modifier = Modifier.width(widthDp.dp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    .use { app ->
                        val node = collectTexts(app.root).single()
                        assertEquals(
                            2,
                            node.lineCount,
                            "width=$widthDp fontScale=$fontScale should cap at 2 lines",
                        )
                        assertTrue(
                            node.ellipsisCount(1) > 0,
                            "width=$widthDp fontScale=$fontScale should ellipsize line 2",
                        )
                        assertEquals(longText, node.text.toString(), "TextNode keeps full string")
                    }
            }
        }
    }

    @Test
    fun wideContainerDoesNotEllipsizeWhenTextFitsWithinMaxLines() {
        headless(widthDp = 400) {
                Text(
                    "Short title",
                    style = TextStyle(fontSizeSp = 14f),
                    modifier = Modifier.width(300.dp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            .use { app ->
                val node = collectTexts(app.root).single()
                assertEquals(1, node.lineCount)
                assertEquals(0, node.ellipsisCount(0))
            }
    }

    @Test
    fun overflowModesClipEllipsisStartAndMiddle() {
        headless(widthDp = 400) {
                Column {
                    Text(
                        longText,
                        style = TextStyle(fontSizeSp = 14f),
                        modifier = Modifier.width(120.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                    )
                    Text(
                        longText,
                        style = TextStyle(fontSizeSp = 14f),
                        modifier = Modifier.width(120.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        longText,
                        style = TextStyle(fontSizeSp = 14f),
                        modifier = Modifier.width(120.dp),
                        maxLines = 1,
                        overflow = TextOverflow.StartEllipsis,
                    )
                    Text(
                        longText,
                        style = TextStyle(fontSizeSp = 14f),
                        modifier = Modifier.width(120.dp),
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                }
            }
            .use { app ->
                val (clip, end, start, middle) = collectTexts(app.root)
                assertEquals(1, clip.maxLines, "clip.maxLines")
                assertEquals(
                    1,
                    clip.lineCount,
                    "clip.lineCount (maxLines=${clip.maxLines}, overflow=${clip.overflow}, softWrap=${clip.softWrap})",
                )
                assertEquals(0, clip.ellipsisCount(0))

                assertEquals(1, end.lineCount)
                assertTrue(end.ellipsisCount(0) > 0, "Ellipsis should ellipsize")
                assertTrue(end.ellipsisStart(0) > 0, "End ellipsis starts after leading text")

                assertEquals(1, start.lineCount)
                assertTrue(start.ellipsisCount(0) > 0, "StartEllipsis should ellipsize")
                assertEquals(0, start.ellipsisStart(0), "StartEllipsis starts at offset 0")

                assertEquals(1, middle.lineCount)
                assertTrue(middle.ellipsisCount(0) > 0, "MiddleEllipsis should ellipsize")
                assertTrue(middle.ellipsisStart(0) > 0, "MiddleEllipsis starts after prefix")
                assertTrue(
                    middle.ellipsisStart(0) + middle.ellipsisCount(0) < longText.length,
                    "MiddleEllipsis keeps suffix after ellipsis",
                )
            }
    }

    @Test
    fun softWrapFalsePreventsWrappingWithClipAndEllipsis() {
        headless(widthDp = 400) {
                Column {
                    Text(
                        longText,
                        style = TextStyle(fontSizeSp = 14f),
                        modifier = Modifier.width(100.dp),
                        softWrap = false,
                        overflow = TextOverflow.Clip,
                    )
                    Text(
                        longText,
                        style = TextStyle(fontSizeSp = 14f),
                        modifier = Modifier.width(100.dp),
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "First very long line without soft wrap\nSecond line",
                        style = TextStyle(fontSizeSp = 14f),
                        modifier = Modifier.width(100.dp),
                        softWrap = false,
                        overflow = TextOverflow.Clip,
                    )
                }
            }
            .use { app ->
                val (clipped, ellipsized, explicitBreak) = collectTexts(app.root)
                assertEquals(1, clipped.lineCount)
                assertEquals(0, clipped.ellipsisCount(0))
                assertTrue(
                    clipped.measuredWidth <=
                        (100 * app.host.resources.displayMetrics.density + 1f).toInt()
                )

                assertEquals(1, ellipsized.lineCount)
                assertTrue(ellipsized.ellipsisCount(0) > 0)

                assertEquals(
                    2,
                    explicitBreak.lineCount,
                    "Explicit newline still breaks lines when softWrap=false",
                )
            }
    }

    @Test
    fun minLinesReservesHeightAndCapsAtMaxLines() {
        headless(widthDp = 400) {
                Column {
                    Text("One line", style = TextStyle(fontSizeSp = 16f), minLines = 1)
                    Text("One line", style = TextStyle(fontSizeSp = 16f), minLines = 3)
                    Text("", style = TextStyle(fontSizeSp = 16f), minLines = 2)
                    Text("Capped", style = TextStyle(fontSizeSp = 16f), minLines = 4, maxLines = 2)
                }
            }
            .use { app ->
                val (one, three, emptyTwo, capped) = collectTexts(app.root)
                val lineH = one.style.lineHeight
                assertTrue(lineH > 0)
                assertEquals(lineH, one.measuredHeight)
                assertEquals(3 * lineH, three.measuredHeight)
                assertEquals(2 * lineH, emptyTwo.measuredHeight)
                assertEquals(2 * lineH, capped.measuredHeight, "minLines must not exceed maxLines")
            }
    }

    @Test
    fun lineHeightSpAndLetterSpacingSpAffectMeasurement() {
        headless(widthDp = 400) {
                Column {
                    Text("Natural height", style = TextStyle(fontSizeSp = 14f))
                    Text(
                        "Tall single line",
                        style = TextStyle(fontSizeSp = 14f, lineHeightSp = 32f),
                    )
                    Text(
                        longText,
                        style = TextStyle(fontSizeSp = 14f, lineHeightSp = 28f),
                        modifier = Modifier.width(140.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text("Tracking sample", style = TextStyle(fontSizeSp = 16f))
                    Text(
                        "Tracking sample",
                        style = TextStyle(fontSizeSp = 16f, letterSpacingSp = 4f),
                    )
                    Text(
                        "Tracking sample",
                        style = TextStyle(fontSizeSp = 16f, letterSpacingSp = -1f),
                    )
                }
            }
            .use { app ->
                val texts = collectTexts(app.root)
                val natural = texts[0]
                val tallSingle = texts[1]
                val tallMulti = texts[2]
                val normalTrack = texts[3]
                val wideTrack = texts[4]
                val tightTrack = texts[5]

                val metrics = app.host.resources.displayMetrics
                val expected32 =
                    ceil(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 32f, metrics))
                        .toInt()
                val expected28 =
                    ceil(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 28f, metrics))
                        .toInt()

                assertTrue(expected32 > natural.measuredHeight)
                assertEquals(expected32, tallSingle.measuredHeight)
                assertEquals(2, tallMulti.lineCount)
                assertEquals(2 * expected28, tallMulti.measuredHeight)

                assertTrue(
                    wideTrack.laidOutMaxLineWidth > normalTrack.laidOutMaxLineWidth,
                    "Positive letterSpacingSp should widen text: ${wideTrack.laidOutMaxLineWidth} vs ${normalTrack.laidOutMaxLineWidth}",
                )
                assertTrue(
                    tightTrack.laidOutMaxLineWidth < normalTrack.laidOutMaxLineWidth,
                    "Negative letterSpacingSp should tighten text: ${tightTrack.laidOutMaxLineWidth} vs ${normalTrack.laidOutMaxLineWidth}",
                )
            }
    }

    @Test
    fun liveChangesRemeasureOnlyTargetNodeWithoutRemount() {
        val maxLines = signal(2)
        val minLines = signal(1)
        val softWrap = signal(true)
        val overflow = signal(TextOverflow.Ellipsis)
        val style = signal(TextStyle(fontSizeSp = 14f))

        headless(widthDp = 400) {
                Column {
                    Text(
                        longText,
                        style = style.value,
                        modifier = Modifier.width(140.dp),
                        maxLines = maxLines.value,
                        minLines = minLines.value,
                        softWrap = softWrap.value,
                        overflow = overflow.value,
                    )
                    Text("Static sibling", style = TextStyle(fontSizeSp = 14f))
                }
            }
            .use { app ->
                val texts = collectTexts(app.root)
                val target = texts[0]
                val sibling = texts[1]
                assertEquals(2, target.lineCount)
                assertTrue(target.ellipsisCount(1) > 0)
                val twoLineHeight = target.measuredHeight
                var expectedTargetMeasures = target.measureCount
                val initialSiblingMeasures = sibling.measureCount

                // 1. Expand maxLines live -> only target re-measures, same node instance, taller
                // height.
                maxLines.value = Int.MAX_VALUE
                app.frame()
                expectedTargetMeasures++
                assertEquals(
                    expectedTargetMeasures,
                    target.measureCount,
                    "Target should re-measure after maxLines change",
                )
                assertEquals(
                    initialSiblingMeasures,
                    sibling.measureCount,
                    "Sibling must not re-measure",
                )
                assertSame(target, collectTexts(app.root)[0])
                assertTrue(target.lineCount > 2)
                assertTrue(target.measuredHeight > twoLineHeight)
                assertEquals(0, target.ellipsisCount(target.lineCount - 1))

                // 2. Shrink maxLines to 1 live.
                maxLines.value = 1
                app.frame()
                expectedTargetMeasures++
                assertEquals(expectedTargetMeasures, target.measureCount)
                assertEquals(initialSiblingMeasures, sibling.measureCount)
                assertEquals(1, target.lineCount)
                assertTrue(target.ellipsisCount(0) > 0)

                // 3. Switch overflow live to StartEllipsis.
                overflow.value = TextOverflow.StartEllipsis
                app.frame()
                expectedTargetMeasures++
                assertEquals(expectedTargetMeasures, target.measureCount)
                assertEquals(initialSiblingMeasures, sibling.measureCount)
                assertEquals(0, target.ellipsisStart(0))
                assertTrue(target.ellipsisCount(0) > 0)

                // 4. Switch softWrap live (with Clip and maxLines=3).
                maxLines.value = 3
                overflow.value = TextOverflow.Clip
                softWrap.value = false
                app.frame()
                expectedTargetMeasures++
                assertEquals(expectedTargetMeasures, target.measureCount)
                assertEquals(initialSiblingMeasures, sibling.measureCount)
                assertEquals(1, target.lineCount)

                // 5. Increase minLines live -> reserves height even with softWrap=false.
                minLines.value = 3
                app.frame()
                expectedTargetMeasures++
                assertEquals(expectedTargetMeasures, target.measureCount)
                assertEquals(initialSiblingMeasures, sibling.measureCount)
                assertEquals(3 * target.style.lineHeight, target.measuredHeight)

                // 6. Change lineHeightSp live -> re-measures target only.
                style.value = TextStyle(fontSizeSp = 14f, lineHeightSp = 30f)
                app.frame()
                expectedTargetMeasures++
                assertEquals(expectedTargetMeasures, target.measureCount)
                assertEquals(initialSiblingMeasures, sibling.measureCount)
                val expected30 =
                    ceil(
                            TypedValue.applyDimension(
                                TypedValue.COMPLEX_UNIT_SP,
                                30f,
                                app.host.resources.displayMetrics,
                            )
                        )
                        .toInt()
                assertEquals(3 * expected30, target.measuredHeight)

                // 7. Color-only style change -> draw phase only, zero re-measures on either node.
                style.value =
                    TextStyle(fontSizeSp = 14f, lineHeightSp = 30f, color = 0xFFCC0000.toInt())
                app.frame()
                assertEquals(
                    expectedTargetMeasures,
                    target.measureCount,
                    "Color-only style change must not re-measure",
                )
                assertEquals(initialSiblingMeasures, sibling.measureCount)
                assertEquals(0xFFCC0000.toInt(), target.color)
            }
    }

    @Test
    fun textLeafBindingFusionPreservesOverflowAndLineParams() {
        var updateTitle: ((String) -> Unit)? = null

        @Ui
        fun CardTitle() {
            var title by signal(longText)
            updateTitle = { title = it }
            Text(
                title,
                style = TextStyle(fontSizeSp = 14f),
                modifier = Modifier.width(120.dp),
                maxLines = 2,
                minLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        headless(widthDp = 400) {
                CardTitle()
            }
            .use { app ->
                val node = collectTexts(app.root).single()
                assertEquals(2, node.maxLines)
                assertEquals(2, node.minLines)
                assertEquals(TextNode.OVERFLOW_ELLIPSIS, node.overflow)
                assertEquals(2, node.lineCount)
                assertTrue(node.ellipsisCount(1) > 0)

                // Shortening the fused local signal keeps 2-line minLines height and clears
                // ellipsis.
                updateTitle!!.invoke("Hi")
                app.frame()
                assertSame(node, collectTexts(app.root).single())
                assertEquals(1, node.lineCount)
                assertEquals(0, node.ellipsisCount(0))
                assertEquals(2 * node.style.lineHeight, node.measuredHeight)
            }
    }

    @Test
    fun accessibilityExposesFullStringWhenEllipsized() {
        headless(widthDp = 400) {
                Column {
                    Text(
                        longText,
                        style = TextStyle(fontSizeSp = 14f),
                        modifier = Modifier.width(100.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(Modifier.width(100.dp).clickable {}) {
                        Text(
                            longText,
                            style = TextStyle(fontSizeSp = 14f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            .use { app ->
                val texts = collectTexts(app.root)
                assertEquals(2, texts.size)
                for (t in texts) {
                    assertEquals(1, t.lineCount)
                    assertTrue(t.ellipsisCount(0) > 0, "Text should be visually ellipsized")
                }

                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                checkNotNull(
                    provider.createAccessibilityNodeInfo(
                        android.view.accessibility.AccessibilityNodeProvider.HOST_VIEW_ID
                    )
                )

                val standaloneInfo =
                    checkNotNull(provider.createAccessibilityNodeInfo(texts[0].accessibilityId()))
                assertEquals(
                    longText,
                    standaloneInfo.text?.toString(),
                    "Standalone ellipsized Text must expose full string",
                )

                val clickableBox = checkNotNull(texts[1].parent)
                val mergedInfo =
                    checkNotNull(
                        provider.createAccessibilityNodeInfo(clickableBox.accessibilityId())
                    )
                assertEquals(
                    longText,
                    mergedInfo.text?.toString(),
                    "Merged clickable Box must expose full string",
                )
            }
    }

    @Test
    fun wrappingParagraphSkipsPreShapingAndDropsUnusedMeasuredText() {
        val probe =
            object : MountProbe {
                val shaped = HashSet<TextNode>()
                val staticBuilt = HashSet<TextNode>()

                override fun onTextShaped(node: TextNode) {
                    shaped.add(node)
                }

                override fun onTextStaticLayoutBuilt(node: TextNode) {
                    staticBuilt.add(node)
                }
            }
        val prevProbe = activeMountProbe
        val prevWorkers = ParallelShaper.workers
        ParallelShaper.workers = 0
        activeMountProbe = probe
        try {
            // 180px box, 16px text:
            // - longText (107 chars): 107 * 16 * 0.25 = 428 > 180 -> skipped by collectTextToShape.
            // - borderline (30 wide chars): 30 * 16 * 0.25 = 120 <= 180 -> pre-shaped, then
            //   exceeds 180px so measureContent falls through to StaticLayout and drops `measured`.
            val borderline = "WWWWWWWWWWWWWWWWWWWWWWWWWWWWWW"
            headless(widthDp = 180, heightDp = 400, density = 1f) {
                    Column {
                        Text(longText, style = TextStyle(fontSizeSp = 16f))
                        Text(borderline, style = TextStyle(fontSizeSp = 16f))
                    }
                }
                .use { app ->
                    app.frame()
                    val texts = collectTexts(app.root)
                    val longNode = texts[0]
                    val borderlineNode = texts[1]

                    assertTrue(longNode.lineCount > 1, "longText should wrap")
                    assertTrue(
                        longNode !in probe.shaped,
                        "clearly wrapping text must not be pre-shaped into MeasuredText",
                    )
                    assertTrue(longNode in probe.staticBuilt)
                    assertTrue(!longNode.hasMeasuredText)

                    assertTrue(borderlineNode.lineCount > 1, "borderline text should wrap")
                    assertTrue(
                        !borderlineNode.hasMeasuredText,
                        "falling through to StaticLayout must release unused MeasuredText",
                    )
                }
        } finally {
            activeMountProbe = prevProbe
            ParallelShaper.workers = prevWorkers
        }
    }

    @Test
    fun collectTextToShapePropagatesRtlAndHorizontalScrollBounds() {
        val prevWorkers = ParallelShaper.workers
        ParallelShaper.workers = 0
        try {
            headless(widthDp = 200, heightDp = 200, density = 1f) {
                    Column {
                        crow.ui.WithLayoutDirection(crow.runtime.LayoutDirection.Rtl) {
                            Text("123-456", style = TextStyle(fontSizeSp = 16f))
                        }
                        crow.ui.HorizontalScroll(Modifier.width(120.dp)) {
                            Text(longText, style = TextStyle(fontSizeSp = 16f))
                        }
                    }
                }
                .use { app ->
                    app.frame()
                    val texts = collectTexts(app.root)
                    val rtlNode = texts[0]
                    val hScrollNode = texts[1]

                    // Pre-shaped once with propagated RTL: measureContent must NOT re-shape it.
                    assertEquals(1, rtlNode.shapeCount, "RTL text must be shaped once, not twice")
                    assertTrue(rtlNode.drawsShapedRuns)

                    // HorizontalScroll gives INFINITE width: longText stays single-line & shaped once.
                    assertEquals(1, hScrollNode.lineCount)
                    assertEquals(1, hScrollNode.shapeCount)
                    assertTrue(hScrollNode.drawsShapedRuns)
                }
        } finally {
            ParallelShaper.workers = prevWorkers
        }
    }
}
