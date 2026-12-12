package crow.ui.test

import crow.signals.signal
import crow.ui.Box
import crow.ui.Collapsible
import crow.ui.Column
import crow.ui.Edge
import crow.ui.Floating
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Pinned
import crow.ui.ScrollAway
import crow.ui.ScrollBehavior
import crow.ui.ScrollCoordination
import crow.ui.ScrollCoordinator
import crow.ui.Text
import crow.ui.clickable
import crow.ui.collapsible
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Scroll choreography on a real host: parts drawn over content laid out at its true size, following
 * the content's exact position (docs/proposal/SCAFFOLD.md §0). The invariant everywhere: the first
 * item never comes loose from the bars' visible edge, and never hides under them at the start.
 */
@RunWith(RobolectricTestRunner::class)
class ScrollChoreographyTest {
    private fun HeadlessApp.dp(px: Float) = px / density

    /** A 200 dp header over a 60-row list padded by it. */
    private fun screen(
        header: ScrollBehavior,
        rows: Int = 60,
        minHeight: Int = 64,
        onHeaderTap: () -> Unit = {},
    ) =
        headless(widthDp = 400, heightDp = 800) {
            ScrollCoordination(Modifier.fillMaxSize()) {
                LazyColumn(
                    (0 until rows).toList(),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 200.dp),
                ) { i ->
                    Text("Row $i", modifier = Modifier.fillMaxWidth().height(48.dp))
                }
                Box(
                    Modifier.fillMaxWidth()
                        .height(200.dp)
                        .collapsible(header, minHeight = minHeight.dp)
                        .clickable { onHeaderTap() }
                ) {
                    Text("Header")
                }
            }
        }

    private fun assertNear(expected: Float, actual: Float, what: String) =
        assertTrue(abs(expected - actual) <= 1f, "$what: expected $expected dp, got $actual dp")

    @Test
    fun removingTheLastBarClearsTheOffsetAndStillTracksTheList() {
        val coordinator = ScrollCoordinator()
        val visible = signal(true)
        val header = Collapsible(snap = false)
        headless(widthDp = 400, heightDp = 800) {
                ScrollCoordination(Modifier.fillMaxSize(), coordinator) {
                    LazyColumn((0 until 60).toList(), modifier = Modifier.fillMaxSize()) { i ->
                        Text("Row $i", modifier = Modifier.fillMaxWidth().height(48.dp))
                    }
                    if (visible.value) {
                        Box(Modifier.fillMaxWidth().height(200.dp).collapsible(header)) {}
                    }
                }
            }
            .use { app ->
                app.settle()
                app.drag(200f, 700f, 200f, 400f)
                app.settle()
                assertTrue(coordinator.topOffset > 0f)
                visible.value = false
                app.settle()
                assertEquals(0f, coordinator.topOffset)
                app.drag(200f, 150f, 200f, 700f)
                app.settle()
                assertTrue(coordinator.isAtStart)
            }
    }

    @Test
    fun aCollapsibleHeaderFollowsTheListExactlyAndStopsAtItsMinimum() {
        val header = Collapsible(snap = false)
        screen(header).use { app ->
            app.settle()
            assertNear(200f, app.find("Row 0").top, "row 0 starts below the expanded header")
            app.drag(200f, 700f, 200f, 620f)
            app.settle()
            val row0 = app.find("Row 0").top
            assertTrue(row0 < 200f, "the list scrolled")
            assertNear(
                200f - app.dp(header.offset),
                row0,
                "row 0 stays glued to the header's visible edge",
            )
            app.drag(200f, 700f, 200f, 200f)
            app.settle()
            assertNear(136f, app.dp(header.offset), "collapsed to its 64 dp minimum, no further")
            assertEquals(1f, header.collapsedFraction, 0.01f)
            assertTrue(header.contentUnder)
            app.drag(200f, 100f, 200f, 790f)
            app.drag(200f, 100f, 200f, 790f)
            app.settle()
            assertEquals(0f, header.offset, 0.5f)
            assertNear(200f, app.find("Row 0").top, "back at the start, fully expanded")
        }
    }

    @Test
    fun aShortListCanStillBeScrolledToItsEndAndCollapsesOnlyAsFarAsItScrolls() {
        val header = Collapsible(snap = false)
        // 13 rows: 624 dp of rows + 200 dp of padding in an 800 dp viewport: 24 dp of scroll.
        screen(header, rows = 13).use { app ->
            app.settle()
            app.drag(200f, 700f, 200f, 300f)
            app.settle()
            assertNear(800f, app.find("Row 12").bottom, "the last row rests at the viewport's end")
            assertNear(
                24f,
                app.dp(header.offset),
                "the header gave up exactly what the list scrolled",
            )
        }
    }

    @Test
    fun aFloatingHeaderHidesTowardTheEndAndReturnsAsSoonAsTheListScrollsBack() {
        val header = Floating(snap = false)
        screen(header).use { app ->
            app.settle()
            app.drag(200f, 700f, 200f, 100f)
            app.settle()
            assertEquals(header.range, header.offset, 0.5f)
            val before = app.find("Row 20").top
            app.drag(200f, 300f, 200f, 380f)
            app.settle()
            val moved = app.find("Row 20").top - before
            assertTrue(moved > 40f, "the list itself scrolled back (nothing was taken from it)")
            assertNear(
                app.dp(header.range) - moved,
                app.dp(header.offset),
                "the header came back by as much",
            )
        }
    }

    @Test
    fun aHeaderLeftHalfCollapsedSettlesByScrollingAndStaysGlued() {
        val header = Collapsible(snap = true)
        screen(header).use { app ->
            app.settle()
            app.drag(200f, 700f, 200f, 630f) // ~60 dp past the slop: under half of the 136 dp range
            app.settle()
            assertEquals(0f, header.offset, 0.5f)
            assertNear(200f, app.find("Row 0").top, "settled open by scrolling the list back")
            app.drag(200f, 700f, 200f, 590f) // past half
            app.settle()
            assertEquals(header.range, header.offset, 0.5f)
            assertNear(64f, app.find("Row 0").top, "settled collapsed, row 0 under the 64 dp edge")
        }
    }

    @Test
    fun aCollapsedHeaderTakesTapsOnlyOnWhatIsStillShowing() {
        var taps = 0
        val header = ScrollAway()
        screen(header, onHeaderTap = { taps++ }).use { app ->
            app.settle()
            app.drag(200f, 700f, 200f, 600f)
            app.settle()
            val visibleBottom = 200f - app.dp(header.offset)
            assertTrue(visibleBottom in 20f..180f)
            app.tap(300f, visibleBottom + 10f)
            assertEquals(0, taps, "below the cut, the tap reaches the list")
            app.tap(300f, visibleBottom - 10f)
            assertEquals(1, taps)
        }
    }

    @Test
    fun partsOnAnEdgeStackAndATabRowRisesAsTheToolbarAboveItHides() {
        val toolbar = Floating(snap = false)
        val tabs = Pinned()
        headless(widthDp = 400, heightDp = 800) {
                ScrollCoordination(Modifier.fillMaxSize()) {
                    LazyColumn(
                        (0 until 60).toList(),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 112.dp),
                    ) { i ->
                        Text("Row $i", modifier = Modifier.fillMaxWidth().height(48.dp))
                    }
                    Column(Modifier.fillMaxWidth()) {
                        Box(Modifier.fillMaxWidth().height(64.dp).collapsible(toolbar)) {
                            Text("Toolbar")
                        }
                        Box(Modifier.fillMaxWidth().height(48.dp).collapsible(tabs)) {
                            Text("Tabs")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNear(64f, app.find("Tabs").top, "under the toolbar")
                app.drag(200f, 700f, 200f, 300f)
                app.settle()
                assertNear(0f, app.find("Tabs").top, "risen to the top as the toolbar hid")
                app.drag(200f, 300f, 200f, 340f)
                app.settle()
                val shown = 64f - app.dp(toolbar.offset)
                assertTrue(shown > 10f, "the toolbar is coming back")
                assertNear(shown, app.find("Tabs").top, "the tabs ride below it")
            }
    }

    @Test
    fun aBottomBarFloatsWithTheContentsMovementOnly() {
        val bar = Floating(snap = false)
        headless(widthDp = 400, heightDp = 800) {
                ScrollCoordination(Modifier.fillMaxSize()) {
                    LazyColumn(
                        (0 until 60).toList(),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 80.dp),
                    ) { i ->
                        Text("Row $i", modifier = Modifier.fillMaxWidth().height(48.dp))
                    }
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().height(720.dp))
                        Box(
                            Modifier.fillMaxWidth()
                                .height(80.dp)
                                .collapsible(bar, edge = Edge.Bottom)
                        ) {
                            Text("Nav")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNear(720f, app.find("Nav").top, "at the bottom")
                app.drag(200f, 600f, 200f, 560f)
                app.settle()
                val hidden = app.dp(bar.offset)
                assertTrue(hidden in 10f..79f, "partly hidden: $hidden")
                assertNear(720f + hidden, app.find("Nav").top, "slid down by as much")
            }
    }
}
