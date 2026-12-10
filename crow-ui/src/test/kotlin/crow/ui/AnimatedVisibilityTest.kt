@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui

import crow.motion.Motion
import crow.motion.Spring
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.test.headless
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless motion, layout, interruption, reduced-motion, and leak tests for
 * [AnimatedVisibility] with [VisibilityTransition.ExpandVertically] and [DisclosureBase].
 */
@RunWith(RobolectricTestRunner::class)
class AnimatedVisibilityTest {

    @Test
    fun expandVerticallyAnimatesHeightMonotonicallyOnExpandAndCollapseAndMovesFollowingSibling() {
        var visible by signal(false)
        val bodyText = signal("Collapsible body")
        var wrapperHeight = 0

        headless(widthDp = 320, heightDp = 400, density = 1f) {
                Column(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier.fillMaxWidth().onSizeChanged { _, h -> wrapperHeight = h }
                    ) {
                        Box(Modifier.fillMaxWidth().height(40.dp)) { Text("Header") }
                        AnimatedVisibility(
                            visible = visible,
                            transition = VisibilityTransition.ExpandVertically,
                        ) {
                            Box(Modifier.fillMaxWidth().height(120.dp)) {
                                Text(bodyText.value)
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(32.dp)) { Text("After") }
                }
            }
            .use { app ->
                app.settle()
                val closedHeight = wrapperHeight
                val closedAfterTop = app.find("After").top
                assertEquals(40, closedHeight)
                assertEquals(40f, closedAfterTop, 0.5f)
                assertNull(app.findOrNull("Collapsible body"))
                assertEquals(0, subscriberCount(bodyText))

                // Expand: sample multiple frames and verify height increases monotonically
                // from closedHeight to openHeight while "After" moves down smoothly.
                visible = true
                val expandHeights = ArrayList<Int>()
                val expandAfterTops = ArrayList<Float>()
                repeat(12) {
                    app.frame(16L)
                    expandHeights += wrapperHeight
                    expandAfterTops += app.find("After").top
                }
                app.settle()
                val openHeight = wrapperHeight
                val openAfterTop = app.find("After").top
                assertEquals(160, openHeight)
                assertEquals(160f, openAfterTop, 0.5f)
                assertNotNull(app.findOrNull("Collapsible body"))
                assertTrue(subscriberCount(bodyText) > 0)

                val intermediateExpand = expandHeights.filter { it in (closedHeight + 1) until openHeight }.distinct()
                assertTrue(
                    intermediateExpand.size >= 4,
                    "Expected smooth height expansion across >=4 intermediate heights, got $expandHeights",
                )
                for (i in 1 until expandHeights.size) {
                    assertTrue(
                        expandHeights[i] >= expandHeights[i - 1],
                        "Expand height must be monotonically non-decreasing: $expandHeights",
                    )
                    assertTrue(
                        expandAfterTops[i] >= expandAfterTops[i - 1] - 0.01f,
                        "Following node must move down smoothly on expand: $expandAfterTops",
                    )
                }

                // Collapse: sample multiple frames and verify height decreases monotonically
                // from openHeight to closedHeight (not one jump) while "After" moves up smoothly.
                visible = false
                val collapseHeights = ArrayList<Int>()
                val collapseAfterTops = ArrayList<Float>()
                repeat(12) {
                    app.frame(16L)
                    collapseHeights += wrapperHeight
                    collapseAfterTops += app.find("After").top
                }
                app.settle()
                assertEquals(closedHeight, wrapperHeight)
                assertEquals(closedAfterTop, app.find("After").top, 0.5f)
                assertNull(app.findOrNull("Collapsible body"))
                assertEquals(0, subscriberCount(bodyText), "Collapsed subtree must dispose subscribers")

                val intermediateCollapse = collapseHeights.filter { it in (closedHeight + 1) until openHeight }.distinct()
                assertTrue(
                    intermediateCollapse.size >= 4,
                    "Expected smooth height collapse across >=4 intermediate heights, got $collapseHeights",
                )
                for (i in 1 until collapseHeights.size) {
                    assertTrue(
                        collapseHeights[i] <= collapseHeights[i - 1],
                        "Collapse height must be monotonically non-increasing: $collapseHeights",
                    )
                    assertTrue(
                        collapseAfterTops[i] <= collapseAfterTops[i - 1] + 0.01f,
                        "Following node must move up smoothly on collapse: $collapseAfterTops",
                    )
                }
            }
    }

    @Test
    fun expandVerticallyMidFlightReversalPreservesStateAndContinuesSmoothly() {
        var visible by signal(false)
        var mounts = 0
        var wrapperHeight = 0

        headless(widthDp = 320, heightDp = 400, density = 1f) {
                Column(Modifier.fillMaxWidth().onSizeChanged { _, h -> wrapperHeight = h }) {
                    Box(Modifier.fillMaxWidth().height(40.dp)) { Text("Header") }
                    AnimatedVisibility(
                        visible = visible,
                        transition =
                            VisibilityTransition(
                                expandVertically = true,
                                spring = Spring(300.milliseconds),
                            ),
                    ) {
                        mounts++
                        Box(Modifier.fillMaxWidth().height(120.dp)) { Text("Body") }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(40, wrapperHeight)

                // Expand fully, then start collapsing.
                visible = true
                app.settle()
                assertEquals(160, wrapperHeight)
                assertEquals(1, mounts)

                visible = false
                app.frames(4)
                val midCollapseHeight = wrapperHeight
                assertTrue(
                    midCollapseHeight in 41..159,
                    "Expected mid-collapse height in 41..159, got $midCollapseHeight",
                )

                // Reverse mid-collapse back to visible: must revive the same subtree without
                // remounting and without jumping straight to 160 or 40.
                visible = true
                app.frame(16L)
                assertEquals(1, mounts, "Reversing mid-collapse must not remount content")
                assertTrue(
                    wrapperHeight in 41..159,
                    "Reversing mid-collapse must continue smoothly without jumping, got $wrapperHeight",
                )

                app.settle()
                assertEquals(160, wrapperHeight)
                assertEquals(1, mounts)
            }
    }

    @Test
    fun expandVerticallyAndDisclosureBaseRespectReducedMotionAndTimeScaleZero() {
        val state = DisclosureState(initialExpanded = false)
        var blockHeight = 0

        headless(widthDp = 320, heightDp = 400, density = 1f) {
                Column(Modifier.fillMaxWidth()) {
                    DisclosureBase(
                        state = state,
                        modifier = Modifier.fillMaxWidth().onSizeChanged { _, h -> blockHeight = h },
                        trigger = {
                            Box(Modifier.fillMaxWidth().height(48.dp)) { Text("Toggle") }
                        },
                    ) {
                        Box(Modifier.fillMaxWidth().height(100.dp)) { Text("Details") }
                    }
                    Box(Modifier.fillMaxWidth().height(32.dp)) { Text("Below") }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(48, blockHeight)
                assertEquals(48f, app.find("Below").top, 0.5f)

                // With reduced motion enabled, expand jumps directly on the next frame.
                app.setReducedMotion(true)
                app.tap("Toggle")
                assertEquals(148, blockHeight, "Reduced-motion expand must jump directly to open height")
                assertEquals(148f, app.find("Below").top, 0.5f)
                assertNotNull(app.findOrNull("Details"))

                // Collapse also jumps directly with reduced motion.
                app.tap("Toggle")
                assertEquals(48, blockHeight, "Reduced-motion collapse must jump directly to closed height")
                assertEquals(48f, app.find("Below").top, 0.5f)
                assertNull(app.findOrNull("Details"))

                // Motion.timeScale = 0f also skips animation cleanly.
                app.setReducedMotion(false)
                val prevScale = Motion.timeScale
                Motion.timeScale = 0f
                try {
                    app.tap("Toggle")
                    assertEquals(148, blockHeight)
                    app.tap("Toggle")
                    assertEquals(48, blockHeight)
                    assertNull(app.findOrNull("Details"))
                } finally {
                    Motion.timeScale = prevScale
                }
            }
    }
}
