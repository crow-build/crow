package crow.material3

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.SheetDetent
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.test.headless
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BottomSheetsTest {

    @Test
    fun opensAtHalfHeightAndShowsDragHandle() {
        val sheetState = rememberModalBottomSheetState()
        headless(widthDp = 400, heightDp = 800, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Text("Behind")
                        ModalBottomSheet(
                            onDismissRequest = { sheetState.hide() },
                            sheetState = sheetState,
                        ) {
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text("Sheet Title")
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertFalse(sheetState.isVisible)
                assertNull(app.findOrNull("Sheet Title"))

                sheetState.show()
                app.settle()

                assertTrue(sheetState.isVisible)
                assertEquals(SheetDetent.Medium, sheetState.current)
                val handle = app.find("Drag handle")
                // Medium detent starts at half the window height (400 dp).
                assertTrue(
                    abs(handle.top - 400f) < 4f,
                    "Expected drag handle near 400 dp, got ${handle.top}",
                )
                assertEquals(
                    48f,
                    handle.height,
                    1f,
                    "Drag handle is 4 dp pill + 22 dp vertical padding on both sides",
                )
                assertNotNull(app.findOrNull("Sheet Title"))
            }
    }

    @Test
    fun dragsFromHalfToFullAndFlingsAwayToDismiss() {
        val sheetState = rememberModalBottomSheetState()
        headless(widthDp = 400, heightDp = 800, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        ModalBottomSheet(
                            onDismissRequest = { sheetState.hide() },
                            sheetState = sheetState,
                        ) {
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text("Draggable Sheet")
                            }
                        }
                    }
                }
            }
            .use { app ->
                sheetState.show()
                app.settle()
                assertEquals(SheetDetent.Medium, sheetState.current)

                // Drag upward past the halfway threshold between Medium (400) and Fraction(1f) (0).
                app.drag(fromXDp = 200f, fromYDp = 450f, toXDp = 200f, toYDp = 120f)
                app.settle()
                assertEquals(SheetDetent.Fraction(1f), sheetState.current)
                val expandedHandle = app.find("Drag handle")
                assertTrue(
                    expandedHandle.top < 10f,
                    "Expanded sheet should sit at the top of the window, got ${expandedHandle.top}",
                )

                // Fling downward fast enough to dismiss from the top.
                app.fling(
                    fromXDp = 200f,
                    fromYDp = 100f,
                    toXDp = 200f,
                    toYDp = 700f,
                    durationMs = 50L,
                )
                app.settle()
                assertFalse(sheetState.isVisible, "Fast downward fling should dismiss the sheet")
                assertNull(sheetState.current)
                assertNull(app.findOrNull("Draggable Sheet"))
            }
    }

    @Test
    fun skipPartiallyExpandedOpensDirectlyToFullHeight() {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        headless(widthDp = 400, heightDp = 800, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        ModalBottomSheet(
                            onDismissRequest = { sheetState.hide() },
                            sheetState = sheetState,
                        ) {
                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text("Full Sheet")
                            }
                        }
                    }
                }
            }
            .use { app ->
                sheetState.show()
                app.settle()

                assertTrue(sheetState.isVisible)
                assertEquals(SheetDetent.Fraction(1f), sheetState.current)
                val handle = app.find("Drag handle")
                assertTrue(handle.top < 10f, "Expected full-height sheet at top, got ${handle.top}")
            }
    }

    @Test
    fun listInsideHandsOffDragAtItsTop() {
        val sheetState = rememberModalBottomSheetState()
        headless(widthDp = 400, heightDp = 800, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        ModalBottomSheet(
                            onDismissRequest = { sheetState.hide() },
                            sheetState = sheetState,
                        ) {
                            VerticalScroll(Modifier.fillMaxSize()) {
                                Column(Modifier.fillMaxWidth()) {
                                    for (i in 1..30) {
                                        Box(
                                            Modifier.fillMaxWidth()
                                                .height(56.dp)
                                                .padding(horizontal = 16.dp)
                                        ) {
                                            Text("Row $i")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                sheetState.show()
                app.settle()
                assertEquals(SheetDetent.Medium, sheetState.current)

                // Dragging up on the list expands the sheet to full first.
                app.drag(fromXDp = 200f, fromYDp = 600f, toXDp = 200f, toYDp = 250f)
                app.settle()
                assertEquals(SheetDetent.Fraction(1f), sheetState.current)

                // Now at full height, dragging up scrolls the list down by ~200 dp.
                val row1Before = app.find("Row 1").top
                app.drag(fromXDp = 200f, fromYDp = 500f, toXDp = 200f, toYDp = 300f)
                app.settle()
                val row1AfterScroll = app.find("Row 1").top
                assertTrue(
                    row1AfterScroll < row1Before - 100f,
                    "List should scroll down once sheet is expanded",
                )
                assertEquals(SheetDetent.Fraction(1f), sheetState.current)

                // Dragging down scrolls the list back to its top (~200 dp) and hands off the
                // remaining
                // ~350 dp (> 200 dp threshold) to collapse the sheet back to Medium.
                app.drag(fromXDp = 200f, fromYDp = 150f, toXDp = 200f, toYDp = 700f)
                app.settle()
                assertEquals(
                    SheetDetent.Medium,
                    sheetState.current,
                    "Pulling past the top of the list should hand off and collapse the sheet to Medium",
                )
            }
    }

    @Test
    fun backPressCallsOnDismissRequestAndClosesSheet() {
        val sheetState = rememberModalBottomSheetState()
        var dismissCount = 0
        headless(widthDp = 400, heightDp = 800, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        ModalBottomSheet(
                            onDismissRequest = {
                                dismissCount++
                                sheetState.hide()
                            },
                            sheetState = sheetState,
                        ) {
                            Text("Back Test")
                        }
                    }
                }
            }
            .use { app ->
                sheetState.show()
                app.settle()
                assertTrue(sheetState.isVisible)

                assertTrue(app.back(), "Open modal bottom sheet should consume back")
                app.settle()

                assertEquals(1, dismissCount)
                assertFalse(sheetState.isVisible)
                assertNull(app.findOrNull("Back Test"))
            }
    }

    @Test
    fun sheetMaxWidthCentersSheetOnWideWindowAndAllowsSideScrimTap() {
        val sheetState = rememberModalBottomSheetState()
        var dismissCount = 0
        headless(widthDp = 1000, heightDp = 800, density = 1f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        ModalBottomSheet(
                            onDismissRequest = {
                                dismissCount++
                                sheetState.hide()
                            },
                            sheetState = sheetState,
                            sheetMaxWidth = 640.dp,
                        ) {
                            Box(Modifier.fillMaxWidth().padding(16.dp)) {
                                Text("Wide Sheet Content")
                            }
                        }
                    }
                }
            }
            .use { app ->
                sheetState.show()
                app.settle()

                val handle = app.find("Drag handle")
                // Drag handle is centered inside the 640 dp sheet, which is centered in the 1000 dp
                // window (center = 500 dp).
                assertEquals(
                    500f,
                    handle.centerX,
                    2f,
                    "Drag handle should be centered horizontally in the 1000 dp window",
                )

                // Find the painted Surface container (width == 640 dp, left == 180 dp, right == 820
                // dp).
                val expectedBg = lightColorScheme().surfaceContainerLow
                val wideContainers = app.findAll { node -> node.background == expectedBg }
                assertTrue(
                    wideContainers.isNotEmpty(),
                    "Expected a painted sheet container\n${app.dump()}",
                )
                val sheetBounds = wideContainers.first()
                assertEquals(
                    640f,
                    sheetBounds.width,
                    2f,
                    "Sheet width should be capped at sheetMaxWidth (640 dp)",
                )
                assertEquals(
                    180f,
                    sheetBounds.left,
                    2f,
                    "640 dp sheet should start at (1000 - 640) / 2 = 180 dp",
                )
                assertEquals(820f, sheetBounds.right, 2f, "640 dp sheet should end at 820 dp")

                // Tapping the scrim to the left of the centered 640 dp sheet (at x = 50 dp, y = 600
                // dp) dismisses it.
                app.tap(50f, 600f)
                app.settle()
                assertEquals(
                    1,
                    dismissCount,
                    "Tapping scrim beside the centered 640 dp sheet should dismiss it",
                )
                assertFalse(sheetState.isVisible)
            }
    }

    @Test
    fun containerColorFollowsThemeSwitchLiveAndNullDragHandleOmitsHandle() {
        val sheetState = rememberModalBottomSheetState()
        var dark by signal(false)
        val lightExpected = lightColorScheme().surfaceContainerLow
        val darkExpected = darkColorScheme().surfaceContainerLow

        headless(widthDp = 400, heightDp = 800, density = 1f) {
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    Box(Modifier.fillMaxSize()) {
                        ModalBottomSheet(
                            onDismissRequest = { sheetState.hide() },
                            sheetState = sheetState,
                            dragHandle = null,
                        ) {
                            Text("No Handle Sheet")
                        }
                    }
                }
            }
            .use { app ->
                sheetState.show()
                app.settle()

                assertNull(
                    app.findOrNull("Drag handle"),
                    "dragHandle = null should omit the drag handle",
                )
                assertTrue(
                    app.findAll { it.background == lightExpected }.isNotEmpty(),
                    "Open sheet should use light surfaceContainerLow",
                )

                dark = true
                app.settle()
                assertTrue(
                    app.findAll { it.background == darkExpected }.isNotEmpty(),
                    "Open sheet should recolor to dark surfaceContainerLow in place",
                )
            }
    }

    // The drag handle is how TalkBack users move the sheet; a swipe away asks to be dismissed.
    @Test
    fun dragHandleOffersExpandCollapseDismissAndASwipeAwayCallsOnDismissRequest() {
        val sheetState = rememberModalBottomSheetState()
        var dismissRequests = 0
        headless(widthDp = 400, heightDp = 800, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        ModalBottomSheet(
                            onDismissRequest = {
                                dismissRequests++
                                sheetState.hide()
                            },
                            sheetState = sheetState,
                        ) {
                            Text("Sheet body")
                        }
                    }
                }
            }
            .use { app ->
                sheetState.show()
                app.settle()
                val provider = app.host.accessibilityNodeProvider
                fun handle(): Pair<Int, AccessibilityNodeInfo> {
                    provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
                    return (1..200).firstNotNullOf { id ->
                        provider
                            .createAccessibilityNodeInfo(id)
                            ?.takeIf { it.contentDescription == "Drag handle" }
                            ?.let { id to it }
                    }
                }
                fun actions() = handle().second.actionList.map { it.id }
                assertTrue(AccessibilityNodeInfo.ACTION_EXPAND in actions())
                assertFalse(AccessibilityNodeInfo.ACTION_COLLAPSE in actions())
                assertTrue(AccessibilityNodeInfo.ACTION_DISMISS in actions())

                assertTrue(
                    provider.performAction(
                        handle().first,
                        AccessibilityNodeInfo.ACTION_EXPAND,
                        null,
                    )
                )
                app.settle()
                assertEquals(SheetDetent.Fraction(1f), sheetState.current)
                assertTrue(AccessibilityNodeInfo.ACTION_COLLAPSE in actions())
                assertTrue(
                    provider.performAction(
                        handle().first,
                        AccessibilityNodeInfo.ACTION_COLLAPSE,
                        null,
                    )
                )
                app.settle()
                assertEquals(SheetDetent.Medium, sheetState.current)

                // A fling down hides it, and the caller hears about it once.
                app.fling(
                    fromXDp = 200f,
                    fromYDp = 420f,
                    toXDp = 200f,
                    toYDp = 790f,
                    durationMs = 50L,
                )
                app.settle()
                assertFalse(sheetState.isVisible)
                assertEquals(1, dismissRequests)

                // Hidden by code: no dismiss request.
                sheetState.show()
                app.settle()
                sheetState.hide()
                app.settle()
                assertEquals(1, dismissRequests)
            }
    }
}
