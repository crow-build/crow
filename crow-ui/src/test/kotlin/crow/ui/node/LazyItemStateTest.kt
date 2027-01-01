package crow.ui.node

import crow.runtime.LocalSavedState
import crow.runtime.Once
import crow.runtime.SavedStateRegistry
import crow.runtime.Ui
import crow.runtime.savedState
import crow.signals.Signal
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.HorizontalPager
import crow.ui.LazyColumn
import crow.ui.LazyListState
import crow.ui.LazyRow
import crow.ui.LazyVerticalGrid
import crow.ui.Modifier
import crow.ui.PagerState
import crow.ui.Text
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.size
import crow.ui.test.headless
import crow.ui.width
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What an item of a lazy container keeps, and how what it emits is laid out. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LazyItemStateTest {
    private val likes = HashMap<Any, Signal<Boolean>>()
    private var mounts = 0

    @Ui
    private fun LikeRow(@Once id: Any, @Once widthDp: Int = 300) {
        likes[id] = savedState("liked", false)
        mounts++
        Box(Modifier.size(widthDp.dp, 100.dp)) { Text("Row $id") }
    }

    private fun assertLiked(vararg ids: Any) =
        assertEquals(ids.toSet(), likes.filterValues { it.peek() }.keys)

    @Test
    fun aRowScrolledAwayAndBackKeepsItsSavedValues() {
        val state = LazyListState()
        val registry = SavedStateRegistry()
        var ids by signal((0..99).toList())
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                LocalSavedState(registry) {
                    LazyColumn(Modifier.size(300.dp, 300.dp), state = state) {
                        items(ids, key = { it }) { id -> LikeRow(id) }
                    }
                }
            }
            .use { app ->
                app.settle()
                likes.getValue(1).value = true
                app.settle()
                val before = mounts
                state.scrollToItem(60)
                app.settle()
                assertTrue(registry.liveKeys.none { it.endsWith("=1/liked") || it.endsWith(":1/liked") })
                // Off screen, it is still part of what the host saves.
                assertTrue(registry.save().keys.any { it.endsWith(":1/liked") })
                state.scrollToItem(0)
                app.settle()
                assertTrue(mounts > before + 3, "the row must really have been unmounted")
                assertLiked(1)

                // Removed from the data while off screen: a new row under that id starts over.
                state.scrollToItem(60)
                app.settle()
                ids = ids - 1
                app.settle()
                ids = (0..99).toList()
                state.scrollToItem(0)
                app.settle()
                assertLiked()
            }
        assertTrue(registry.save().isEmpty(), "the list is gone: ${registry.save().keys}")
    }

    @Test
    fun rowsOffScreenWhenTheProcessDiedComeBackToo() {
        val first = SavedStateRegistry()
        val state = LazyListState()
        fun list(registry: SavedStateRegistry, state: LazyListState, body: (() -> Unit) -> Unit) =
            headless(widthDp = 300, heightDp = 300, density = 1f) {
                    LocalSavedState(registry) {
                        LazyColumn(
                            (0..99).toList(),
                            key = { it },
                            modifier = Modifier.size(300.dp, 300.dp),
                            state = state,
                        ) { id ->
                            LikeRow(id)
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    body(app::settle)
                }
        var vault: Map<String, ByteArray> = emptyMap()
        list(first, state) { settle ->
            likes.getValue(0).value = true
            likes.getValue(2).value = true
            state.scrollToItem(50)
            settle()
            likes.getValue(51).value = true
            vault = first.save()
        }
        likes.clear()
        val restored = LazyListState()
        list(SavedStateRegistry(vault), restored) { settle ->
            assertLiked(0, 2)
            restored.scrollToItem(50)
            settle()
            assertLiked(0, 2, 51)
        }
    }

    @Test
    fun stickyHeadersKeepTheirValuesAsTheyPinAndUnpin() {
        val state = LazyListState()
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                LocalSavedState(SavedStateRegistry()) {
                    LazyColumn(Modifier.size(300.dp, 300.dp), state = state) {
                        item("top") { Box(Modifier.size(300.dp, 100.dp)) }
                        stickyHeader("header") { LikeRow("header") }
                        items((0..50).toList(), key = { it }) { id -> LikeRow(id) }
                    }
                }
            }
            .use { app ->
                app.settle()
                likes.getValue("header").value = true
                val inline = likes.getValue("header")
                state.scrollToItem(10)
                app.settle()
                assertTrue(likes.getValue("header") !== inline, "the pinned copy is its own mount")
                assertLiked("header")
                state.scrollToItem(0)
                app.settle()
                assertLiked("header")
            }
    }

    @Test
    fun aPageSwipedOutOfTheWindowKeepsItsValues() {
        val state = PagerState(initialPage = 0, pageCount = 10)
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                LocalSavedState(SavedStateRegistry()) {
                    HorizontalPager(state, Modifier.size(300.dp, 300.dp)) { page -> LikeRow(page) }
                }
            }
            .use { app ->
                app.settle()
                likes.getValue(0).value = true
                state.scrollToPage(6)
                app.settle()
                state.scrollToPage(0)
                app.settle()
                assertLiked(0)
            }
    }

    @Test
    fun whatAnItemEmitsStacksAlongTheListAndOverlaysInAGrid() {
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                LazyColumn(Modifier.size(300.dp, 100.dp)) {
                    items(listOf("a", "b"), key = { it }) { name ->
                        Box(Modifier.fillMaxWidth().height(20.dp)) { Text("col $name") }
                        Box(Modifier.fillMaxWidth().height(10.dp)) { Text("line $name") }
                    }
                }
                LazyRow(Modifier.size(300.dp, 40.dp)) {
                    items(listOf("a", "b"), key = { it }) { name ->
                        Box(Modifier.width(30.dp)) { Text("row $name") }
                        Box(Modifier.width(10.dp)) { Text("gap $name") }
                    }
                }
                LazyVerticalGrid(listOf("a"), columns = 1, modifier = Modifier.size(300.dp, 60.dp)) { name ->
                    Box(Modifier.size(50.dp, 50.dp)) { Text("cell $name") }
                    Box(Modifier.size(10.dp, 10.dp)) { Text("badge $name") }
                }
            }
            .use { app ->
                app.settle()
                fun top(text: String) = app.find(text).top
                fun left(text: String) = app.find(text).left
                assertEquals(20f, top("line a") - top("col a"))
                assertEquals(30f, top("col b") - top("col a"))
                assertEquals(30f, left("gap a") - left("row a"))
                assertEquals(40f, left("row b") - left("row a"))
                assertEquals(top("cell a"), top("badge a"))
            }
    }
}
