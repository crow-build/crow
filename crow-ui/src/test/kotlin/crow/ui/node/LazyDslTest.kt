package crow.ui.node

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.LazyColumn
import crow.ui.LazyListState
import crow.ui.LazyRow
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Text
import crow.ui.anchor
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.size
import crow.ui.test.headless
import crow.ui.width
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LazyDslTest {

    private data class RowItem(val id: Int, val label: String)

    @Test
    fun lazyColumnDslSupportsHeterogeneousItemsReactiveUpdatesAndStickyHeaders() {
        var rows by signal((1..20).map { RowItem(it, "Row $it") })
        val state = LazyListState()
        val mountCounts = HashMap<Int, Int>()

        headless(widthDp = 300, heightDp = 240, density = 1f) {
                LazyColumn(
                    modifier = Modifier.size(300.dp, 240.dp),
                    state = state,
                ) {
                    item("banner") {
                        Box(Modifier.fillMaxWidth().height(50.dp)) {
                            Text("Hero Banner")
                        }
                    }
                    stickyHeader("section-a") {
                        Box(Modifier.fillMaxWidth().height(40.dp)) {
                            Text("Section A")
                        }
                    }
                    items(rows.take(10), key = { it.id }) { row ->
                        mountCounts[row.id] = (mountCounts[row.id] ?: 0) + 1
                        Box(Modifier.fillMaxWidth().height(40.dp)) {
                            Text(row.label)
                        }
                    }
                    stickyHeader("section-b") {
                        Box(Modifier.fillMaxWidth().height(40.dp)) {
                            Text("Section B")
                        }
                    }
                    itemsIndexed(rows.drop(10), key = { _, r -> r.id }) { idx, row ->
                        Box(Modifier.fillMaxWidth().height(40.dp)) {
                            Text("#$idx ${row.label}")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Hero Banner"))
                assertNotNull(app.findOrNull("Section A"))
                assertNotNull(app.findOrNull("Row 1"))
                assertEquals(1, mountCounts[1])

                // Updating an item with the same key updates its Text in place without remounting!
                rows = rows.map { if (it.id == 1) it.copy(label = "Row 1 Updated") else it }
                app.settle()
                assertNotNull(app.findOrNull("Row 1 Updated"))
                assertEquals(1, mountCounts[1], "kept key must update in place without remounting")

                // Scroll down past Hero Banner and Section A -> Section A stays pinned at the top!
                state.scrollToItem(4)
                app.settle()
                assertNull(app.findOrNull("Hero Banner"))
                assertNotNull(
                    app.findOrNull("Section A"),
                    "sticky header Section A should remain pinned",
                )
                assertNotNull(app.findOrNull("Row 4"))

                // Scroll further into Section B -> Section B replaces Section A as the pinned
                // header.
                state.scrollToItem(14)
                app.settle()
                assertNotNull(
                    app.findOrNull("Section B"),
                    "sticky header Section B should be pinned",
                )
                assertNotNull(app.findOrNull("#2 Row 13"))
            }
    }

    @Test
    fun lazyRowDslMountsCountedItemsAndUpdatesReactively() {
        var count by signal(4)
        headless(widthDp = 300, heightDp = 80, density = 1f) {
                LazyRow(Modifier.size(300.dp, 80.dp)) {
                    item("lead") {
                        Box(Modifier.width(60.dp).height(60.dp)) { Text("Lead") }
                    }
                    items(count, key = { "chip-$it" }) { idx ->
                        Box(Modifier.width(60.dp).height(60.dp)) { Text("Chip $idx") }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Lead"))
                assertNotNull(app.findOrNull("Chip 0"))
                assertNotNull(app.findOrNull("Chip 2"))
                count = 1
                app.settle()
                assertNotNull(app.findOrNull("Chip 0"))
                assertNull(app.findOrNull("Chip 2"))
            }
    }

    @Test
    fun pinnedHeaderStickyHeaderStatePushProgressContentPaddingAndEmptySlot() {
        var rows by signal((1..12).map { RowItem(it, "Item $it") })
        val state = LazyListState()
        var pinnedHeaderMounts = 0
        var lastPinnedPush = -1f

        headless(widthDp = 300, heightDp = 240, density = 1f) {
                LazyColumn(
                    modifier = Modifier.size(300.dp, 240.dp),
                    state = state,
                    contentPadding = PaddingValues(start = 16.dp, top = 20.dp, end = 16.dp),
                ) {
                    pinnedHeader("toolbar") {
                        pinnedHeaderMounts++
                        Box(Modifier.fillMaxWidth().height(40.dp)) {
                            Text(if (isScrolled) "Pinned (Scrolled)" else "Pinned (Rest)")
                        }
                    }
                    if (rows.isNotEmpty()) {
                        stickyHeader("sec-1") {
                            Box(Modifier.fillMaxWidth().height(40.dp)) {
                                Text(if (isPinned) "Sec 1 [PINNED]" else "Sec 1 [INLINE]")
                                crow.signals.renderEffect({ pushProgress }) { p, _ ->
                                    if (isPinned) lastPinnedPush = p
                                }
                            }
                        }
                        items(rows.take(5), key = { it.id }) { row ->
                            Box(Modifier.fillMaxWidth().height(40.dp)) {
                                Text(row.label)
                            }
                        }
                        stickyHeader("sec-2") {
                            Box(Modifier.fillMaxWidth().height(40.dp)) {
                                Text(if (isPinned) "Sec 2 [PINNED]" else "Sec 2 [INLINE]")
                            }
                        }
                        items(rows.drop(5), key = { it.id }) { row ->
                            Box(Modifier.fillMaxWidth().height(40.dp)) {
                                Text(row.label)
                            }
                        }
                    }
                    empty {
                        Box(Modifier.fillMaxWidth().height(80.dp)) {
                            Text("Nothing here yet")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()

                // At rest: pinnedHeader sits at top (0..40) with isScrolled = false; Sec 1 is
                // inline below
                // pinnedHeader (40) + contentPadding.top (20) = 60dp, inset by 16dp horizontal
                // padding.
                val pinnedBounds = app.find("Pinned (Rest)")
                assertEquals(0f, pinnedBounds.top, 0.5f)
                assertEquals(1, pinnedHeaderMounts)
                val sec1Inline = app.find("Sec 1 [INLINE]")
                assertEquals(60f, sec1Inline.top, 1f)
                assertEquals(16f, sec1Inline.left, 1f)
                assertNull(app.findOrNull("Sec 1 [PINNED]"))
                assertNull(app.findOrNull("Nothing here yet"))

                // Scroll into Section 1: pinnedHeader flips to Scrolled, Sec 1 pins directly BELOW
                // pinnedHeader (top == 40dp, NOT overlapping 0..40!) and keeps 16dp horizontal
                // padding.
                state.scrollToItem(2)
                app.settle()
                assertNotNull(app.findOrNull("Pinned (Scrolled)"))
                val sec1Pinned = app.find("Sec 1 [PINNED]")
                assertEquals(40f, sec1Pinned.top, 1f)
                assertEquals(16f, sec1Pinned.left, 1f)
                assertEquals(0f, lastPinnedPush, 0.01f)

                // With contentPadding.top = 20, scrollToItem(5, 20) places item 5 at y = 0..40 so
                // Sec 2
                // (index 6) just kisses the bottom of the 40px pinned Sec 1 (pushProgress == 0f).
                state.scrollToItem(5, 20)
                app.settle()
                assertEquals(0f, lastPinnedPush, 0.01f)

                // Scrolling 20px further puts item 5 at y = -20..+20 and Sec 2 at y = +20, pushing
                // the
                // 40px pinned Sec 1 halfway off the top -> pushProgress == 0.5f!
                state.scrollToItem(5, 40)
                app.settle()
                assertNotNull(app.findOrNull("Sec 1 [PINNED]"))
                assertEquals(0.5f, lastPinnedPush, 0.05f)

                // Scroll past Sec 2 -> Sec 2 becomes pinned below pinnedHeader!
                state.scrollToItem(8)
                app.settle()
                assertNull(app.findOrNull("Sec 1 [PINNED]"))
                val sec2Pinned = app.find("Sec 2 [PINNED]")
                assertEquals(40f, sec2Pinned.top, 1f)

                // Clearing all rows mounts empty() slot while keeping pinnedHeader mounted in place
                // (never remounted!).
                rows = emptyList()
                app.settle()
                assertNotNull(app.findOrNull("Nothing here yet"))
                assertNotNull(app.findOrNull("Pinned (Rest)"))
                assertEquals(
                    1,
                    pinnedHeaderMounts,
                    "pinnedHeader must stay mounted in place across list updates",
                )

                // Restoring rows unmounts empty() slot and shows items again.
                rows = listOf(RowItem(99, "Back Again"))
                app.settle()
                assertNull(app.findOrNull("Nothing here yet"))
                assertNotNull(app.findOrNull("Back Again"))
                assertEquals(1, pinnedHeaderMounts)
            }
    }

    @Test
    fun stickyHeaderSingleInstanceHandoffAllowsAnchorRefAcrossPinAndUnpin() {
        val state = LazyListState()
        val headerAnchor = AnchorRef()
        var liveInstances = 0
        var maxConcurrentInstances = 0

        headless(widthDp = 300, heightDp = 240, density = 1f) {
                LazyColumn(Modifier.size(300.dp, 240.dp), state = state) {
                    item("hero") { Box(Modifier.fillMaxWidth().height(60.dp)) { Text("Hero") } }
                    stickyHeader("filter") {
                        liveInstances++
                        if (liveInstances > maxConcurrentInstances)
                            maxConcurrentInstances = liveInstances
                        crow.signals.onCleanup { liveInstances-- }
                        Box(Modifier.fillMaxWidth().height(40.dp).anchor(headerAnchor)) {
                            Text(if (isPinned) "Filter Pinned" else "Filter Inline")
                        }
                    }
                    items(15, key = { it }) { i ->
                        Box(Modifier.fillMaxWidth().height(40.dp)) { Text("Row $i") }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(1, liveInstances)
                assertNotNull(app.findOrNull("Filter Inline"))

                // Scroll down so sticky header pins -> AnchorRef hands off cleanly with NEVER 2
                // instances!
                state.scrollToItem(4)
                app.settle()
                assertEquals(1, liveInstances)
                assertEquals(
                    1,
                    maxConcurrentInstances,
                    "sticky header must never mount 2 concurrent instances",
                )
                assertNotNull(app.findOrNull("Filter Pinned"))

                // Scroll back to top -> AnchorRef hands back cleanly to inline header!
                state.scrollToItem(0)
                app.settle()
                assertEquals(1, liveInstances)
                assertEquals(1, maxConcurrentInstances)
                assertNotNull(app.findOrNull("Filter Inline"))
            }
    }

    // Items without keys are keyed by position and content: a conditional item going away must not
    // leave its content showing in the next item's place (it used to show "Banner" and drop
    // "Sticky").
    @Test
    fun unkeyedItemsFollowTheirContentWhenAConditionalItemGoes() {
        var showBanner by signal(true)
        var showSearch by signal(true)
        var tick by signal(0)
        val mounts = ArrayList<String>()
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                LazyColumn(modifier = Modifier.size(300.dp, 400.dp)) {
                    tick // read: changing it re-runs the builder without changing its structure
                    if (showSearch) pinnedHeader { Text("Search") }
                    pinnedHeader { Text("Filters") }
                    if (showBanner)
                        item {
                            mounts += "banner"
                            Text("Banner")
                        }
                    item {
                        mounts += "header"
                        Text("Header")
                    }
                    stickyHeader { Text("Sticky") }
                    items(2) { i ->
                        mounts += "row$i"
                        Text("Row $i")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(listOf("banner", "header", "row0", "row1"), mounts)

                tick = 1
                app.settle()
                assertEquals(
                    listOf("banner", "header", "row0", "row1"),
                    mounts,
                    "same structure: nothing remounts",
                )

                showBanner = false
                showSearch = false
                app.settle()
                assertNull(app.findOrNull("Banner"))
                assertNull(app.findOrNull("Search"))
                assertNotNull(app.findOrNull("Header"))
                assertNotNull(app.findOrNull("Sticky"))
                assertNotNull(app.findOrNull("Filters"))
                assertNotNull(app.findOrNull("Row 1"))
            }
    }
}
