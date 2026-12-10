package crow.lens.agent

import crow.agent.ui.TraceState
import crow.agent.ui.TraceStatus
import crow.genui.GenUiActionHandler
import crow.genui.GenUiSecurityPolicy
import crow.genui.GenUiStandard
import crow.genui.GenUiStreamState
import crow.genui.GenUiSurface
import crow.lens.LensTheme
import crow.ui.Box
import crow.ui.Column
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
 * Headless motion tests verifying that [ReasoningBlock], [TraceRow], and the Lens GenUI Accordion
 * animate vertical height smoothly across multiple frames on both expand and collapse, move
 * following siblings smoothly every frame, and jump directly under reduced motion.
 */
@RunWith(RobolectricTestRunner::class)
class ReasoningCollapseMotionTest {

    @Test
    fun reasoningBlockAnimatesHeightMonotonicallyOnExpandAndCollapseAndRespectsReducedMotion() {
        val state = TraceState(initialExpanded = false)
        var blockHeight = 0

        headless(widthDp = 400, heightDp = 640, density = 1f) {
                LensTheme {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        ReasoningBlock(
                            reasoning =
                                "First I will check the constraints carefully.\n" +
                                    "Then I will compare the candidate designs.\n" +
                                    "Finally I will pick the simplest approach.\n" +
                                    "And verify every edge case before answering.",
                            isStreaming = false,
                            durationSeconds = 3,
                            state = state,
                            modifier = Modifier.onSizeChanged { _, h -> blockHeight = h },
                        )
                        Box(Modifier.fillMaxWidth().height(32.dp)) {
                            Text("Assistant answer below")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val closedHeight = blockHeight
                val closedAnswerTop = app.find("Assistant answer below").top
                assertTrue(closedHeight > 0)
                assertNull(app.findOrNull("First I will check"))

                // Expand by tapping "Thought for 3s": sample frames and verify monotonic growth
                // and smooth downward shift of the following answer.
                app.tap("Thought for 3s")
                val expandHeights = ArrayList<Int>()
                val expandAnswerTops = ArrayList<Float>()
                repeat(12) {
                    app.frame(16L)
                    expandHeights += blockHeight
                    expandAnswerTops += app.find("Assistant answer below").top
                }
                app.settle()
                val openHeight = blockHeight
                val openAnswerTop = app.find("Assistant answer below").top
                assertTrue(
                    openHeight > closedHeight + 40,
                    "Expected open height > closedHeight + 40, got open=$openHeight closed=$closedHeight",
                )
                assertNotNull(app.findOrNull("First I will check"))

                val intermediateExpand = expandHeights.filter { it in (closedHeight + 1) until openHeight }.distinct()
                assertTrue(
                    intermediateExpand.size >= 4,
                    "ReasoningBlock expand must animate through >=4 intermediate heights, got $expandHeights",
                )
                for (i in 1 until expandHeights.size) {
                    assertTrue(
                        expandHeights[i] >= expandHeights[i - 1],
                        "ReasoningBlock expand height must be monotonically non-decreasing: $expandHeights",
                    )
                    assertTrue(
                        expandAnswerTops[i] >= expandAnswerTops[i - 1] - 0.01f,
                        "Following answer must move down smoothly on expand: $expandAnswerTops",
                    )
                }

                // Collapse by tapping "Thought for 3s": sample frames and verify monotonic shrink
                // from openHeight to closedHeight (never one jump) while the answer moves up smoothly.
                app.tap("Thought for 3s")
                val collapseHeights = ArrayList<Int>()
                val collapseAnswerTops = ArrayList<Float>()
                repeat(12) {
                    app.frame(16L)
                    collapseHeights += blockHeight
                    collapseAnswerTops += app.find("Assistant answer below").top
                }
                app.settle()
                assertEquals(closedHeight, blockHeight)
                assertEquals(closedAnswerTop, app.find("Assistant answer below").top, 0.5f)
                assertNull(app.findOrNull("First I will check"))

                val intermediateCollapse = collapseHeights.filter { it in (closedHeight + 1) until openHeight }.distinct()
                assertTrue(
                    intermediateCollapse.size >= 4,
                    "ReasoningBlock collapse must animate through >=4 intermediate heights, got $collapseHeights",
                )
                for (i in 1 until collapseHeights.size) {
                    assertTrue(
                        collapseHeights[i] <= collapseHeights[i - 1],
                        "ReasoningBlock collapse height must be monotonically non-increasing: $collapseHeights",
                    )
                    assertTrue(
                        collapseAnswerTops[i] <= collapseAnswerTops[i - 1] + 0.01f,
                        "Following answer must move up smoothly on collapse: $collapseAnswerTops",
                    )
                }

                // Reduced motion skips the animation on both expand and collapse.
                app.setReducedMotion(true)
                app.tap("Thought for 3s")
                assertEquals(openHeight, blockHeight, "Reduced-motion expand must jump directly")
                assertEquals(openAnswerTop, app.find("Assistant answer below").top, 0.5f)

                app.tap("Thought for 3s")
                assertEquals(closedHeight, blockHeight, "Reduced-motion collapse must jump directly")
                assertEquals(closedAnswerTop, app.find("Assistant answer below").top, 0.5f)
                assertNull(app.findOrNull("First I will check"))
            }
    }

    @Test
    fun traceRowDetailsAnimateHeightSmoothlyOnCollapse() {
        val state = TraceState(initialExpanded = true)
        var rowHeight = 0

        headless(widthDp = 400, heightDp = 640, density = 1f) {
                LensTheme {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        TraceRow(
                            title = "Inspecting workspace",
                            status = TraceStatus.Completed,
                            hasDetails = true,
                            state = state,
                            modifier = Modifier.onSizeChanged { _, h -> rowHeight = h },
                            details = {
                                Box(Modifier.fillMaxWidth().height(96.dp)) {
                                    Text("Trace detail payload")
                                }
                            },
                        )
                        Box(Modifier.fillMaxWidth().height(24.dp)) { Text("Next row") }
                    }
                }
            }
            .use { app ->
                app.settle()
                val openHeight = rowHeight
                val openNextTop = app.find("Next row").top

                app.tap("Inspecting workspace")
                val heights = ArrayList<Int>()
                val nextTops = ArrayList<Float>()
                repeat(12) {
                    app.frame(16L)
                    heights += rowHeight
                    nextTops += app.find("Next row").top
                }
                app.settle()
                val closedHeight = rowHeight
                assertTrue(openHeight > closedHeight + 80)
                assertTrue(app.find("Next row").top < openNextTop - 80f)
                assertNull(app.findOrNull("Trace detail payload"))

                val intermediate = heights.filter { it in (closedHeight + 1) until openHeight }.distinct()
                assertTrue(
                    intermediate.size >= 4,
                    "TraceRow collapse should animate through >=4 intermediate heights, got $heights",
                )
                for (i in 1 until heights.size) {
                    assertTrue(heights[i] <= heights[i - 1], "Non-monotonic TraceRow collapse: $heights")
                    assertTrue(nextTops[i] <= nextTops[i - 1] + 0.01f)
                }
            }
    }

    @Test
    fun genUiLensAccordionAnimatesHeightSmoothlyOnCollapse() {
        val spec =
            """
            {"v":1,"op":"meta","id":"acc","title":"FAQ","fallback":"FAQ"}
            {"op":"node","id":"root","type":"Accordion","props":{"items":[{"id":"a","title":"Shipping details","body":"Orders ship within two business days with full tracking and insurance included on every parcel."}],"defaultOpenId":"a"}}
            """
                .trimIndent()
        val stream = GenUiStreamState(GenUiStandard.catalog()).apply { setSource(spec, isClosed = true) }
        val noopHandler =
            object : GenUiActionHandler {
                override fun onSendMessage(text: String, security: GenUiSecurityPolicy) {}
                override fun onCallTool(toolName: String, argumentsJson: String, security: GenUiSecurityPolicy) {}
                override fun onOpenUrl(url: String, security: GenUiSecurityPolicy) {}
            }
        var surfaceHeight = 0

        headless(widthDp = 360, heightDp = 640, density = 1f) {
                LensTheme {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        GenUiSurface(
                            stream,
                            noopHandler,
                            component = { ctx, child -> LensGenUiComponent(ctx, child) },
                            fallbackContent = { Text(it) },
                            modifier = Modifier.fillMaxWidth().onSizeChanged { _, h -> surfaceHeight = h },
                        )
                        Box(Modifier.fillMaxWidth().height(24.dp)) { Text("Below card") }
                    }
                }
            }
            .use { app ->
                app.settle()
                val openHeight = surfaceHeight
                val openBelowTop = app.find("Below card").top
                assertNotNull(app.findOrNull("Orders ship"))

                app.tap("Shipping details")
                val heights = ArrayList<Int>()
                val belowTops = ArrayList<Float>()
                repeat(12) {
                    app.frame(16L)
                    heights += surfaceHeight
                    belowTops += app.find("Below card").top
                }
                app.settle()
                val closedHeight = surfaceHeight
                assertTrue(openHeight > closedHeight + 20)
                assertTrue(app.find("Below card").top < openBelowTop - 20f)
                assertNull(app.findOrNull("Orders ship"))

                val intermediate = heights.filter { it in (closedHeight + 1) until openHeight }.distinct()
                assertTrue(
                    intermediate.size >= 4,
                    "GenUI Lens Accordion collapse should animate through >=4 intermediate heights, got $heights",
                )
                for (i in 1 until heights.size) {
                    assertTrue(heights[i] <= heights[i - 1], "Non-monotonic GenUI Accordion collapse: $heights")
                    assertTrue(belowTops[i] <= belowTops[i - 1] + 0.01f)
                }
            }
    }
}
