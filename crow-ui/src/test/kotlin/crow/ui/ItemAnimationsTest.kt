@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui

import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** [Modifier.animateItem] and [AnimatedFor]. */
@RunWith(RobolectricTestRunner::class)
class ItemAnimationsTest {

    /** The node whose direct child is the text [label] (the item's animated root). */
    private fun itemRoot(node: LNode, label: String): LNode? {
        node.children?.forEach { c ->
            if (c.children?.any { it is TextNode && it.text.toString() == label } == true) return c
            itemRoot(c, label)?.let {
                return it
            }
        }
        return null
    }

    private fun alphaOf(app: crow.ui.test.HeadlessApp, label: String): Float =
        assertNotNull(itemRoot(app.root, label), "$label is not mounted").layerProperties()[0]

    @Test
    fun lazyAnimateItemEntersOnlyForInsertionsNotFirstRenderOrScroll() {
        val state = LazyListState()
        val rows = signal((0 until 100).toList())
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                LazyColumn(
                    items = rows.value,
                    key = { it },
                    modifier = Modifier.fillMaxSize(),
                    state = state,
                ) { i ->
                    Box(Modifier.fillMaxWidth().height(50.dp).animateItem()) { Text("Item $i") }
                }
            }
            .use { app ->
                app.frame(dtMillis = 0L)
                assertEquals(
                    1f,
                    alphaOf(app, "Item 0"),
                    "items of the first render must not fade in",
                )

                app.settle()
                state.scrollToItem(40)
                app.frame(dtMillis = 0L)
                assertEquals(
                    1f,
                    alphaOf(app, "Item 41"),
                    "an item scrolled into view must not fade in",
                )

                // A visible insertion enters; an off-screen one appears at once when scrolled to
                // later.
                rows.value =
                    rows.value.toMutableList().apply {
                        add(41, 1000)
                        add(90, 2000)
                    }
                app.frame(dtMillis = 0L)
                assertTrue(alphaOf(app, "Item 1000") < 1f, "a visible insertion must animate in")
                app.settle()
                assertEquals(1f, alphaOf(app, "Item 1000"))
                state.scrollToItem(88)
                app.frame(dtMillis = 0L)
                assertEquals(
                    1f,
                    alphaOf(app, "Item 2000"),
                    "an insertion first mounted by a later scroll must not animate",
                )
            }
        assertEquals(0, subscriberCount(rows))
    }

    @Test
    fun dslAnimateItemEntersOnlyForInsertions() {
        val rows = signal(listOf(1, 2, 3))
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(rows.value, key = { it }) { i ->
                        Box(Modifier.fillMaxWidth().height(50.dp).animateItem()) { Text("Row $i") }
                    }
                }
            }
            .use { app ->
                app.frame(dtMillis = 0L)
                assertEquals(1f, alphaOf(app, "Row 1"))
                app.settle()
                rows.value = listOf(1, 4, 2, 3)
                app.frame(dtMillis = 0L)
                assertTrue(alphaOf(app, "Row 4") < 1f, "an inserted DSL item must animate in")
                assertEquals(1f, alphaOf(app, "Row 2"), "kept items must not re-enter")
            }
        assertEquals(0, subscriberCount(rows))
    }

    @Test
    fun animatedForKeepsOrderAcrossReorderRemoveAndInsertWithoutLeaks() {
        val items = signal(listOf(1, 2, 3))
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                Column(Modifier.fillMaxSize()) {
                    AnimatedFor(items.value, key = { it }) { i ->
                        Box(Modifier.fillMaxWidth().height(50.dp)) { Text("Row $i") }
                    }
                }
            }
            .use { app ->
                app.settle()
                items.value = listOf(3, 1, 4)
                app.settle()
                val col = app.root.children!!.single()
                val order =
                    col.children!!.mapNotNull { c ->
                        (1..4).firstOrNull { n -> itemRoot(col, "Row $n") === c }
                    }
                assertEquals(listOf(3, 1, 4), order)
                assertEquals(
                    null,
                    itemRoot(col, "Row 2"),
                    "a removed key is disposed once its exit settles",
                )
            }
        assertEquals(0, subscriberCount(items))
    }
}
