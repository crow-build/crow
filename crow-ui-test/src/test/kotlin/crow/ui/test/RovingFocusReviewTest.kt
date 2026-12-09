package crow.ui.test

import android.view.KeyEvent
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.LazyColumn
import crow.ui.LazyListState
import crow.ui.Modifier
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.SelectableItemBase
import crow.ui.SelectionGroupState
import crow.ui.Text
import crow.ui.TypeaheadState
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.onFocusChanged
import crow.ui.rovingFocus
import crow.ui.rovingItem
import crow.ui.verticalScroll
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Edge cases of [RovingFocusState] that the behavior tests leave open. */
@RunWith(RobolectricTestRunner::class)
class RovingFocusReviewTest {

    @Test
    fun programmaticFocusNeverSelectsEvenWhenSelectionFollowsFocus() {
        val selection = SelectionGroupState<String>()
        val roving =
            RovingFocusState<String>(
                orientation = RovingOrientation.Horizontal,
                selectionFollowsFocus = true,
            )
        headless(widthDp = 360, heightDp = 120) {
                Row(Modifier.rovingFocus(roving)) {
                    for (id in listOf("one", "two", "three")) {
                        SelectableItemBase(
                            item = id,
                            state = selection,
                            modifier = Modifier.rovingItem(roving, key = id),
                        ) {
                            Text(id)
                        }
                    }
                }
            }
            .use { app ->
                assertTrue(roving.focus("two"))
                app.frame(0L)
                assertEquals("two", roving.focusedKey)
                assertTrue(roving.focusLast())
                assertTrue(roving.move(-1))
                app.frame(0L)
                assertEquals("two", roving.focusedKey)
                // Code moved focus, the user chose nothing.
                assertNull(selection.selectedItem.value)
            }
    }

    @Test
    fun reversedLazyColumnMapsUpToTheNextItem() {
        val listState = LazyListState()
        val roving = RovingFocusState<Int>(orientation = RovingOrientation.Vertical)
        headless(widthDp = 320, heightDp = 240) {
                LazyColumn(
                    state = listState,
                    reverseLayout = true,
                    modifier =
                        Modifier.fillMaxSize()
                            .rovingFocus(
                                state = roving,
                                lazyListState = listState,
                                count = { 20 },
                                keyAt = { it },
                            ),
                ) {
                    items(20, key = { it }) { i ->
                        ButtonBase(
                            onClick = {},
                            modifier =
                                Modifier.fillMaxWidth().height(32.dp).rovingItem(roving, key = i),
                        ) {
                            Text("Row $i")
                        }
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals(0, roving.focusedKey)
                // Item 0 sits at the bottom, so the item above it is item 1.
                app.key(KeyEvent.KEYCODE_DPAD_UP)
                assertEquals(1, roving.focusedKey)
                app.key(KeyEvent.KEYCODE_DPAD_UP)
                assertEquals(2, roving.focusedKey)
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals(1, roving.focusedKey)
            }
    }

    @Test
    fun arrowsScrollAnEagerGroupToRevealTheFocusedItem() {
        val scroll = ScrollState()
        val roving = RovingFocusState<Int>(orientation = RovingOrientation.Vertical)
        headless(widthDp = 320, heightDp = 240) {
                Column(
                    Modifier.fillMaxWidth().height(96.dp).verticalScroll(scroll).rovingFocus(roving)
                ) {
                    for (i in 0 until 10) {
                        ButtonBase(
                            onClick = {},
                            modifier =
                                Modifier.fillMaxWidth().height(32.dp).rovingItem(roving, key = i),
                        ) {
                            Text("Row $i")
                        }
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB)
                assertEquals(0, roving.focusedKey)
                assertEquals(0, scroll.value)
                app.key(KeyEvent.KEYCODE_MOVE_END)
                app.frame(0L)
                assertEquals(9, roving.focusedKey)
                assertEquals(scroll.maxValue, scroll.value)
                assertTrue(scroll.value > 0)
            }
    }

    @Test
    fun anArrowStartsAFreshTypeaheadSearch() {
        var now = 0L
        val roving =
            RovingFocusState<String>(
                orientation = RovingOrientation.Vertical,
                typeahead = TypeaheadState(timeoutMillis = 1000L, clock = { now }),
            )
        val labels = listOf("Apple", "Banana", "Cherry", "Date")
        headless(widthDp = 320, heightDp = 240) {
                Column(Modifier.rovingFocus(roving)) {
                    for (label in labels) {
                        ButtonBase(
                            onClick = {},
                            modifier = Modifier.rovingItem(roving, key = label, label = { label }),
                        ) {
                            Text(label)
                        }
                    }
                }
            }
            .use { app ->
                app.key(KeyEvent.KEYCODE_TAB)
                app.keyChar("b")
                assertEquals("Banana", roving.focusedKey)
                now += 50L
                app.key(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals("Cherry", roving.focusedKey)
                now += 50L
                // Without the reset this would search "bd", match nothing, and stay put.
                app.keyChar("d")
                assertEquals("Date", roving.focusedKey)
            }
    }

    @Test
    fun tabWalksARecycledLazyListInPlacedOrder() {
        val listState = LazyListState()
        var focused = -1
        headless(widthDp = 320, heightDp = 240) {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    items(60, key = { it }) { i ->
                        ButtonBase(
                            onClick = {},
                            modifier =
                                Modifier.fillMaxWidth().height(32.dp).onFocusChanged {
                                    if (it) focused = i
                                },
                        ) {
                            Text("Row $i")
                        }
                    }
                }
            }
            .use { app ->
                for (target in listOf(10, 8)) {
                    listState.scrollToItem(target)
                    app.frame(0L)
                }
                val first = listState.firstVisibleItemIndex
                app.host.focus.clearFocus()
                val order =
                    List(4) {
                        app.key(KeyEvent.KEYCODE_TAB)
                        focused
                    }
                assertEquals(List(4) { first + it }, order)
            }
    }
}
