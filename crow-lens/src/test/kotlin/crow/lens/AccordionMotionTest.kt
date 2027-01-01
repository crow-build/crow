package crow.lens

import crow.ui.Box
import crow.ui.Column
import crow.ui.DisclosureState
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.test.headless
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Verifies Lens [Accordion] / [AccordionItem] smoothly animates height on both expand and collapse
 * (moving sibling items and following content every frame) and skips motion under reduced motion.
 */
@RunWith(RobolectricTestRunner::class)
class AccordionMotionTest {

    @Test
    fun accordionItemAnimatesHeightSmoothlyOnExpandCollapseAndJumpsWithReducedMotion() {
        val firstState = DisclosureState(initialExpanded = false)
        var accordionHeight = 0

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Accordion(
                            modifier =
                                Modifier.fillMaxWidth().onSizeChanged { _, h ->
                                    accordionHeight = h
                                }
                        ) {
                            AccordionItem("First section", state = firstState) {
                                Box(Modifier.fillMaxWidth().height(96.dp)) {
                                    Text("First section body")
                                }
                            }
                            AccordionItem("Second section", divider = false) {
                                Text("Second section body")
                            }
                        }
                        Box(Modifier.fillMaxWidth().height(32.dp)) { Text("Footer below") }
                    }
                }
            }
            .use { app ->
                app.settle()
                val closedHeight = accordionHeight
                val closedFooterTop = app.find("Footer below").top
                assertNull(app.findOrNull("First section body"))

                // Expand first section: height grows monotonically, footer moves down gradually.
                firstState.expand()
                val expandHeights = ArrayList<Int>()
                val expandFooterTops = ArrayList<Float>()
                repeat(12) {
                    app.frame(16L)
                    expandHeights += accordionHeight
                    expandFooterTops += app.find("Footer below").top
                }
                app.settle()
                val openHeight = accordionHeight
                val openFooterTop = app.find("Footer below").top
                assertTrue(openHeight > closedHeight + 80)
                assertTrue(openFooterTop > closedFooterTop + 80f)
                assertNotNull(app.findOrNull("First section body"))

                val intermediateExpand =
                    expandHeights.filter { it in (closedHeight + 1) until openHeight }.distinct()
                assertTrue(
                    intermediateExpand.size >= 4,
                    "Accordion expand should animate through >=4 intermediate heights, got $expandHeights",
                )
                for (i in 1 until expandHeights.size) {
                    assertTrue(
                        expandHeights[i] >= expandHeights[i - 1],
                        "Non-monotonic expand: $expandHeights",
                    )
                    assertTrue(expandFooterTops[i] >= expandFooterTops[i - 1] - 0.01f)
                }

                // Collapse first section: height shrinks monotonically, footer moves up gradually.
                firstState.collapse()
                val collapseHeights = ArrayList<Int>()
                val collapseFooterTops = ArrayList<Float>()
                repeat(12) {
                    app.frame(16L)
                    collapseHeights += accordionHeight
                    collapseFooterTops += app.find("Footer below").top
                }
                app.settle()
                assertEquals(closedHeight, accordionHeight)
                assertEquals(closedFooterTop, app.find("Footer below").top, 0.5f)
                assertNull(app.findOrNull("First section body"))

                val intermediateCollapse =
                    collapseHeights.filter { it in (closedHeight + 1) until openHeight }.distinct()
                assertTrue(
                    intermediateCollapse.size >= 4,
                    "Accordion collapse should animate through >=4 intermediate heights, got $collapseHeights",
                )
                for (i in 1 until collapseHeights.size) {
                    assertTrue(
                        collapseHeights[i] <= collapseHeights[i - 1],
                        "Non-monotonic collapse: $collapseHeights",
                    )
                    assertTrue(collapseFooterTops[i] <= collapseFooterTops[i - 1] + 0.01f)
                }

                // Reduced motion jumps directly on expand and collapse.
                app.setReducedMotion(true)
                firstState.expand()
                app.frame(0L)
                assertEquals(openHeight, accordionHeight)
                assertEquals(openFooterTop, app.find("Footer below").top, 0.5f)

                firstState.collapse()
                app.frame(0L)
                assertEquals(closedHeight, accordionHeight)
                assertEquals(closedFooterTop, app.find("Footer below").top, 0.5f)
                assertNull(app.findOrNull("First section body"))
            }
    }
}
