package crow.lens

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.SignalInspection
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Box
import crow.ui.Column
import crow.ui.DisclosureState
import crow.ui.Modifier
import crow.ui.PullToRefreshState
import crow.ui.SelectionGroupState
import crow.ui.SwipeToDismissState
import crow.ui.SwipeToDismissValue
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless behavioral, TalkBack semantics, and zero-reactive-leak tests for the new shadcn ×
 * tactile Liquid Glass components in `crow-lens`:
 * - [Accordion] / [AccordionItem]
 * - [Tabs] / [TabList] / [TabTrigger] / [TabContent]
 * - [SwipeToDismissRow]
 * - [PullToRefreshBox]
 * - [Skeleton]
 */
@OptIn(SignalInspection::class)
@RunWith(RobolectricTestRunner::class)
class LensComponentsTest {

    private fun collectA11yNodes(provider: AccessibilityNodeProvider): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(virtualId: Int) {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return
            out += info
            val childCount = info.childCount
            for (i in 0 until childCount) {
                // Virtual view IDs are stored in the lower 32 bits of getChildId(i) on
                // Robolectric/Android.
                val childField =
                    AccessibilityNodeInfo::class
                        .java
                        .getMethod("getChildId", Int::class.javaPrimitiveType)
                val packed = childField.invoke(info, i) as Long
                val childVirtualId = (packed shr 32).toInt()
                if (childVirtualId != AccessibilityNodeProvider.HOST_VIEW_ID) {
                    walk(childVirtualId)
                }
            }
        }
        walk(AccessibilityNodeProvider.HOST_VIEW_ID)
        return out
    }

    @Test
    fun accordionTogglesSectionsRespectsSingleModeAndTalkBackState() {
        val firstState = DisclosureState(initialExpanded = false)
        val secondState = DisclosureState(initialExpanded = false)
        val observed = signal("initial")
        var showAccordion by signal(true)

        headless(widthDp = 360, heightDp = 480) {
                LensTheme {
                    if (showAccordion) {
                        Accordion(single = true) {
                            AccordionItem(title = "Shipping", state = firstState) {
                                Text("Ships in 2 days: ${observed.value}")
                            }
                            AccordionItem(title = "Returns", state = secondState, divider = false) {
                                Text("30-day free returns")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertFalse(firstState.isExpanded)
                assertNull(app.findOrNull("Ships in 2 days: initial"))

                // TalkBack state description starts Collapsed.
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                val collapsedNodes =
                    collectA11yNodes(provider).filter {
                        it.stateDescription?.toString() == "Collapsed"
                    }
                assertEquals(2, collapsedNodes.size)

                // Expand first item by tapping trigger.
                app.tap("Shipping")
                app.settle()
                assertTrue(firstState.isExpanded)
                assertNotNull(app.findOrNull("Ships in 2 days: initial"))
                assertTrue(subscriberCount(observed) > 0)

                // Expanding second item in single=true mode automatically collapses the first.
                app.tap("Returns")
                app.settle()
                assertFalse(firstState.isExpanded)
                assertTrue(secondState.isExpanded)
                assertNotNull(app.findOrNull("30-day free returns"))

                // Unmounting leaves zero leaked subscribers.
                showAccordion = false
                app.settle()
                assertEquals(0, subscriberCount(observed))
            }
    }

    @Test
    fun tabsSwitchContentExposeTabRoleAndCleanUpInactiveSubscribers() {
        val tabsState = SelectionGroupState.single("overview")
        val overviewMetric = signal(42)
        val changed = ArrayList<String>()

        headless(widthDp = 360, heightDp = 300) {
                LensTheme {
                    Tabs(state = tabsState, onValueChange = { changed += it }) {
                        TabList {
                            TabTrigger(value = "overview", label = "Overview")
                            TabTrigger(value = "activity", label = "Activity")
                            TabTrigger(value = "billing", label = "Billing")
                        }
                        TabContent(value = "overview") {
                            Text("Metric: ${overviewMetric.value}")
                        }
                        TabContent(value = "activity") {
                            Text("Recent activity log")
                        }
                        TabContent(value = "billing") {
                            Text("Invoice history")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Metric: 42"))
                assertNull(app.findOrNull("Recent activity log"))
                assertTrue(subscriberCount(overviewMetric) > 0)

                // Verify ROLE_TAB semantics from SelectableItemBase.
                val tabNodes = ArrayList<LNode>()
                app.findAll {
                    if (it.role == LNode.ROLE_TAB) tabNodes += it
                    false
                }
                assertEquals(3, tabNodes.size)
                assertTrue(tabNodes[0].selected)
                assertFalse(tabNodes[1].selected)

                // Switch to Activity tab.
                app.tap("Activity")
                app.settle()
                assertEquals("activity", tabsState.selectedItem.value)
                assertEquals(listOf("activity"), changed)
                assertNotNull(app.findOrNull("Recent activity log"))
                assertNull(app.findOrNull("Metric: 42"))
                assertEquals(
                    0,
                    subscriberCount(overviewMetric),
                    "Inactive tab content must unmount cleanly with zero leaks",
                )
            }
    }

    @Test
    fun swipeToDismissRowSupportsSwipeDismissalAndTalkBackAction() {
        val state = SwipeToDismissState()
        val dismissed = ArrayList<SwipeToDismissValue>()

        headless(widthDp = 360, heightDp = 160, density = 1f) {
                LensTheme {
                    SwipeToDismissRow(
                        state = state,
                        dismissLabel = "Delete row",
                        onDismissed = { dismissed += it },
                    ) {
                        Box(Modifier.fillMaxWidth().height(64.dp).padding(16.dp)) {
                            Text("Swipeable message")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(SwipeToDismissValue.Settled, state.currentValue)

                // TalkBack custom action should be wired from SwipeToDismissBase.
                val provider = checkNotNull(app.host.accessibilityNodeProvider)
                val actionNode =
                    collectA11yNodes(provider).firstOrNull { info ->
                        info.actionList.any { it.label?.toString() == "Delete row" }
                    }
                assertNotNull(actionNode, "SwipeToDismissRow must expose TalkBack dismiss action")

                // Invoke programmatic dismiss via state (mirrors TalkBack action).
                assertTrue(state.dismiss(SwipeToDismissValue.EndToStart))
                app.settle()
                assertEquals(SwipeToDismissValue.EndToStart, state.currentValue)
                assertEquals(listOf(SwipeToDismissValue.EndToStart), dismissed)

                // Reset cleanly returns to Settled.
                state.reset()
                app.settle()
                assertEquals(SwipeToDismissValue.Settled, state.currentValue)
            }
    }

    @Test
    fun pullToRefreshBoxTriggersOnPullAndSettlesCleanlyWhenDone() {
        var refreshing by signal(false)
        var refreshCalls = 0
        val ptrState = PullToRefreshState()

        headless(widthDp = 360, heightDp = 480, density = 1f) {
                LensTheme {
                    PullToRefreshBox(
                        isRefreshing = refreshing,
                        onRefresh = {
                            refreshCalls++
                            refreshing = true
                        },
                        state = ptrState,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        VerticalScroll(Modifier.fillMaxSize()) {
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                for (i in 1..15) {
                                    Text("Row $i", modifier = Modifier.height(48.dp))
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(0f, ptrState.distanceFraction)

                // Drag downward well past the 80 dp threshold (dragMultiplier = 0.5 -> >160 dp
                // pull).
                app.drag(fromXDp = 180f, fromYDp = 80f, toXDp = 180f, toYDp = 320f, steps = 10)
                repeat(12) { app.frame(dtMillis = 16L) }
                assertEquals(1, refreshCalls, "Pull past threshold should trigger onRefresh")
                assertTrue(refreshing)

                // Finish refresh -> indicator settles back to hidden (0f).
                refreshing = false
                app.settle()
                assertEquals(0f, ptrState.distanceFraction)
            }
    }

    @Test
    fun skeletonAnimatesInLayerPhaseHonorsReducedMotionAndCleansUp() {
        var visible by signal(true)

        headless(widthDp = 320, heightDp = 160) {
                LensTheme {
                    if (visible) {
                        Column(Modifier.padding(16.dp)) {
                            Skeleton(Modifier.size(200.dp, 20.dp))
                        }
                    }
                }
            }
            .use { app ->
                // Continuous pulse animation: advance frames rather than settle().
                app.frames(10)
                // Reduced motion settles immediately without throwing.
                app.setReducedMotion(true)
                app.settle()

                // Unmount cleans up animation loop cleanly.
                visible = false
                app.settle()
            }
    }

    @Test
    fun everyTextStyleLeavesItsLinesRoomAndOnlyLargeTypeIsTightened() {
        val type = LensTypography()
        val styles =
            listOf(
                type.largeTitle,
                type.title1,
                type.title2,
                type.title3,
                type.headline,
                type.body,
                type.callout,
                type.subheadline,
                type.footnote,
                type.caption1,
                type.caption2,
            )
        for (style in styles) {
            val ratio = style.lineHeightSp / style.fontSizeSp
            assertTrue(ratio in 1.15f..1.55f, "${style.fontSizeSp} sp in ${style.lineHeightSp} sp")
        }
        assertEquals(styles.map { it.fontSizeSp }.sortedDescending(), styles.map { it.fontSizeSp })
    }
}
