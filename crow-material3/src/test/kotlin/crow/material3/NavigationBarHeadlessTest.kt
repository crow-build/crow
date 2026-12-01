package crow.material3

import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Text
import crow.ui.node.LNode
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless tests for [NavigationBar] and [NavigationBarItem]: tapping destinations via real
 * [android.view.MotionEvent]s and verifying `role=tab`, `selected`, and `disabled` semantics in
 * both [crow.ui.test.HeadlessApp.dump] and the host's [AccessibilityNodeProvider].
 */
@RunWith(RobolectricTestRunner::class)
class NavigationBarHeadlessTest {
    @Test
    fun tappingNavigationBarItemUpdatesSelectedSemantics() {
        var selectedTab by signal(0)

        headless(widthDp = 360, heightDp = 120, density = 2f) {
                MaterialTheme {
                    NavigationBar(navigationBarInsets = false) {
                        NavigationBarItem(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            icon = { Text("⌂") },
                            label = { Text("Home") },
                        )
                        NavigationBarItem(
                            selected = selectedTab == 1,
                            onClick = { selectedTab = 1 },
                            icon = { Text("⌕") },
                            label = { Text("Search") },
                        )
                        NavigationBarItem(
                            selected = selectedTab == 2,
                            onClick = { selectedTab = 2 },
                            icon = { Text("★") },
                            label = { Text("Saved") },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val tabBounds = app.findAll { it.role == LNode.ROLE_TAB }
                assertEquals(3, tabBounds.size)

                val initialDump = app.dump()
                val initialTabLines =
                    initialDump.lineSequence().filter { "role=tab" in it }.toList()
                assertEquals(3, initialTabLines.size, initialDump)
                assertTrue("role=tab selected" in initialTabLines[0], initialDump)
                assertFalse("selected" in initialTabLines[1], initialDump)
                assertFalse("selected" in initialTabLines[2], initialDump)
                assertFalse(
                    "checked" in initialDump,
                    "Tabs must report selected, never checked:\n$initialDump",
                )

                val provider = app.host.accessibilityNodeProvider
                val homeInfo0 =
                    provider
                        .findAccessibilityNodeInfosByText(
                            "Home",
                            AccessibilityNodeProvider.HOST_VIEW_ID,
                        )
                        .orEmpty()
                        .single()
                val searchInfo0 =
                    provider
                        .findAccessibilityNodeInfosByText(
                            "Search",
                            AccessibilityNodeProvider.HOST_VIEW_ID,
                        )
                        .orEmpty()
                        .single()
                assertTrue(homeInfo0.isSelected)
                assertFalse(homeInfo0.isCheckable)
                assertFalse(searchInfo0.isSelected)
                assertFalse(searchInfo0.isCheckable)

                // Tap the Search item and verify selection moves to tab 1.
                app.tap("Search")
                app.settle()
                assertEquals(1, selectedTab)

                val searchDump = app.dump()
                val searchTabLines = searchDump.lineSequence().filter { "role=tab" in it }.toList()
                assertFalse("selected" in searchTabLines[0], searchDump)
                assertTrue("role=tab selected" in searchTabLines[1], searchDump)
                assertFalse("selected" in searchTabLines[2], searchDump)

                val homeInfo1 =
                    provider
                        .findAccessibilityNodeInfosByText(
                            "Home",
                            AccessibilityNodeProvider.HOST_VIEW_ID,
                        )
                        .orEmpty()
                        .single()
                val searchInfo1 =
                    provider
                        .findAccessibilityNodeInfosByText(
                            "Search",
                            AccessibilityNodeProvider.HOST_VIEW_ID,
                        )
                        .orEmpty()
                        .single()
                assertFalse(homeInfo1.isSelected)
                assertTrue(searchInfo1.isSelected)

                // Tap the Saved item and verify selection moves to tab 2.
                app.tap("Saved")
                app.settle()
                assertEquals(2, selectedTab)

                val savedDump = app.dump()
                val savedTabLines = savedDump.lineSequence().filter { "role=tab" in it }.toList()
                assertFalse("selected" in savedTabLines[0], savedDump)
                assertFalse("selected" in savedTabLines[1], savedDump)
                assertTrue("role=tab selected" in savedTabLines[2], savedDump)
            }
    }

    @Test
    fun disabledNavigationBarItemReportsDisabledSemanticsAndIgnoresTaps() {
        var selectedTab by signal(0)

        headless(widthDp = 300, heightDp = 120, density = 2f) {
                MaterialTheme {
                    NavigationBar(navigationBarInsets = false) {
                        NavigationBarItem(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            icon = { Text("⌂") },
                            label = { Text("Home") },
                        )
                        NavigationBarItem(
                            selected = selectedTab == 1,
                            onClick = { selectedTab = 1 },
                            icon = { Text("⚙") },
                            label = { Text("Locked") },
                            enabled = false,
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val before = app.dump()
                val tabLines = before.lineSequence().filter { "role=tab" in it }.toList()
                assertEquals(2, tabLines.size, before)
                assertTrue("role=tab selected" in tabLines[0], before)
                assertTrue("role=tab disabled" in tabLines[1], before)

                app.tap("Locked")
                app.settle()
                assertEquals(0, selectedTab)
                val after = app.dump()
                val afterTabLines = after.lineSequence().filter { "role=tab" in it }.toList()
                assertNotNull(afterTabLines)
                assertTrue("role=tab selected" in afterTabLines[0], after)
                assertTrue("role=tab disabled" in afterTabLines[1], after)
                assertFalse("selected" in afterTabLines[1], after)
            }
    }
}
