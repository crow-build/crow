package crow.ui.node

import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.BringIntoViewRequester
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.Sp
import crow.ui.Spacer
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.TextStyle
import crow.ui.bringIntoViewRequester
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.horizontalScroll
import crow.ui.size
import crow.ui.sp
import crow.ui.test.headless
import crow.ui.verticalScroll
import crow.ui.weight
import crow.ui.width
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Verifies Compose-familiar `crow.ui` ergonomics: [Spacer], [Sp] & [Text] convenience typography
 * parameters, [Row]'s Compose-aligned [Alignment.Top] default, and zero-wrapper
 * [Modifier.verticalScroll] / [Modifier.horizontalScroll].
 */
@RunWith(RobolectricTestRunner::class)
class ComposeErgonomicsTest {

    @Test
    fun spacerModifierWeightAndSizeShorthandMeasureAndPositionCleanly() {
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Column(Modifier.size(200.dp, 200.dp)) {
                    Row(Modifier.fillMaxWidth().height(40.dp)) {
                        Box(Modifier.size(30.dp)) {}
                        Spacer(Modifier.width(12.dp))
                        Box(Modifier.size(20.dp)) {}
                        Spacer(Modifier.weight(1f))
                        Box(Modifier.size(40.dp)) {}
                    }
                    Spacer(Modifier.height(10.dp))
                    Spacer(16.dp)
                    Spacer(Modifier.weight(1f))
                    Box(Modifier.size(50.dp, 24.dp)) {}
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.child(0)
                assertEquals(5, col.childCount)
                val row = col.child(0)
                assertEquals(5, row.childCount)
                // Row: 30 + 12 + 20 + weight(98) + 40 = 200
                assertEquals(0, row.child(0).x)
                assertEquals(12, row.child(1).measuredWidth)
                assertEquals(0, row.child(1).childCount)
                assertEquals(42, row.child(2).x)
                assertEquals(98, row.child(3).measuredWidth)
                assertEquals(160, row.child(4).x)

                // Column: 40 + 10 + 16 + weight(110) + 24 = 200
                assertEquals(10, col.child(1).measuredHeight)
                assertEquals(16, col.child(2).measuredWidth)
                assertEquals(16, col.child(2).measuredHeight)
                assertEquals(110, col.child(3).measuredHeight)
                assertEquals(176, col.child(4).y)
            }
    }

    @OptIn(crow.signals.SignalInspection::class)
    @Test
    fun spAndTextConvenienceParamsOverrideStyleAndStayLiveWithZeroLeaks() {
        val label = signal("Initial")
        val themeStyle = signal(TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Normal))

        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Column {
                    Text(
                        text = label.value,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        lineHeight = 28.sp,
                        letterSpacing = 1.1f.sp,
                    )
                    Text(
                        text = "Themed",
                        style = themeStyle.value,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.child(0)
                val first = col.child(0) as TextNode
                val second = col.child(1) as TextNode

                assertEquals("Initial", first.text.toString())
                assertEquals(22f, first.style.sizePx)
                assertEquals(FontWeight.Bold.weight, first.style.weight)
                assertEquals(TextNodeStyle.ALIGN_CENTER, first.style.align)
                assertEquals(28f, first.style.lineHeightPx)
                assertEquals(1.1f / 22f, first.style.letterSpacingEm, 0.001f)

                // Live text updates in place while preserving convenience typography overrides.
                label.value = "Updated"
                app.settle()
                assertEquals("Updated", first.text.toString())
                assertEquals(22f, first.style.sizePx)

                // Live style merges with static fontWeight override.
                assertEquals(14f, second.style.sizePx)
                assertEquals(FontWeight.SemiBold.weight, second.style.weight)
                themeStyle.value = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Normal)
                app.settle()
                assertEquals(20f, second.style.sizePx)
                assertEquals(FontWeight.SemiBold.weight, second.style.weight)
            }

        assertTrue(Sp.Unspecified.value.isNaN())
        assertEquals(0, subscriberCount(label))
        assertEquals(0, subscriberCount(themeStyle))
    }

    @Test
    fun rowDefaultsToTopAlignmentLikeComposeAndRespectsExplicitVerticalAlignment() {
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Column {
                    Row(Modifier.fillMaxWidth().height(60.dp)) {
                        Box(Modifier.size(20.dp, 20.dp)) {}
                    }
                    Row(
                        Modifier.fillMaxWidth().height(60.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(20.dp, 20.dp)) {}
                    }
                    Row(
                        Modifier.fillMaxWidth().height(60.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Box(Modifier.size(20.dp, 20.dp)) {}
                    }
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.child(0)
                assertEquals(0, col.child(0).child(0).y)
                assertEquals(20, col.child(1).child(0).y)
                assertEquals(40, col.child(2).child(0).y)
            }
    }

    @Test
    fun verticalScrollModifierTurnsColumnIntoSingleNodeScrollContainerWithSpacingAndBringIntoView() {
        val state = ScrollState()
        val requester = BringIntoViewRequester()
        var lastTapped = -1

        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Column(
                    Modifier.size(200.dp, 100.dp).verticalScroll(state),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    for (i in 0 until 5) {
                        val mod =
                            Modifier.fillMaxWidth()
                                .height(50.dp)
                                .clickable { lastTapped = i }
                                .let { if (i == 4) it.bringIntoViewRequester(requester) else it }
                        Box(mod) {}
                    }
                }
            }
            .use { app ->
                app.settle()

                // Single Column LNode — zero extra wrapper node!
                val col = app.root.child(0)
                assertEquals(LNode.COLUMN, col.kind)
                assertTrue(col.isScrollContainer)
                // Content = 5 * 50 + 4 * 10 = 290; viewport = 100 -> maxValue = 190.
                assertEquals(190, state.maxValue)
                assertEquals(0, state.value)

                // User drag scrolls the Column directly.
                app.drag(100f, 80f, 100f, 20f)
                app.settle()
                assertTrue(
                    state.value > 0,
                    "Expected vertical drag to scroll Column, got ${state.value}",
                )

                // Programmatic scrollTo + hit testing on newly scrolled-in item #4 (y in 240..290).
                state.scrollTo(190)
                app.settle()
                assertEquals(190, state.value)
                app.tap(100f, 75f)
                app.settle()
                assertEquals(4, lastTapped)

                // Scroll back to top, then BringIntoViewRequester brings item #4 back into view.
                state.scrollTo(0)
                app.settle()
                assertEquals(0, state.value)
                requester.bringIntoView()
                app.settle()
                assertEquals(190, state.value)
            }
    }

    @Test
    fun horizontalScrollModifierTurnsRowIntoSingleNodeHorizontalScroller() {
        val state = ScrollState()
        var tapped = -1

        headless(widthDp = 100, heightDp = 60, density = 1f) {
                Row(
                    Modifier.size(100.dp, 60.dp).horizontalScroll(state),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    for (i in 0 until 4) {
                        Box(Modifier.size(60.dp, 40.dp).clickable { tapped = i }) {}
                    }
                }
            }
            .use { app ->
                app.settle()
                val row = app.root.child(0)
                assertEquals(LNode.ROW, row.kind)
                assertTrue(row.scrollsHorizontally)
                // Content = 4 * 60 + 3 * 10 = 270; viewport = 100 -> maxValue = 170.
                assertEquals(170, state.maxValue)

                app.drag(80f, 20f, 20f, 20f)
                app.settle()
                assertTrue(
                    state.value > 0,
                    "Expected horizontal drag to scroll Row, got ${state.value}",
                )

                state.scrollTo(170)
                app.settle()
                app.tap(70f, 20f)
                app.settle()
                assertEquals(3, tapped)
            }
    }

    @Test
    fun verticalScrollModifierEnabledFalseBlocksUserDragButAllowsProgrammaticScroll() {
        val state = ScrollState()

        headless(widthDp = 200, heightDp = 100, density = 1f) {
                Column(Modifier.size(200.dp, 100.dp).verticalScroll(state, enabled = false)) {
                    Box(Modifier.size(200.dp, 300.dp)) {}
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.child(0)
                assertEquals(200, state.maxValue)
                assertFalse(col.canScroll(1))

                app.drag(100f, 80f, 100f, 10f)
                app.settle()
                assertEquals(0, state.value)

                state.scrollTo(80)
                app.settle()
                assertEquals(80, state.value)
            }
    }

    @Test
    fun verticalScrollModifierWithUnboundedHeightThrows() {
        val state = ScrollState()
        assertFailsWith<IllegalStateException> {
            headless(widthDp = 200, heightDp = 400, density = 1f) {
                    Column {
                        Column(Modifier.verticalScroll(state)) {
                            Box(Modifier.size(100.dp, 50.dp)) {}
                        }
                    }
                }
                .use { app ->
                    app.settle()
                }
        }
    }
}
