@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui

import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Behavioral and leak tests for [StickToBottomState] and [Modifier.stickToBottom] over
 * [LazyListState]: appending messages, last-item streaming growth, user scroll up/down,
 * [StickToBottomState.jumpToBottom], IME viewport shrink, and zero subscriber leaks on unmount.
 */
@RunWith(RobolectricTestRunner::class)
class StickToBottomTest {

    @Test
    fun followsAppendedMessagesAndLastItemGrowthWhileStuck() {
        val listState = LazyListState()
        val stick = StickToBottomState(listState)
        val items = signal((0 until 12).map { it to signal("Message $it") })

        headless(widthDp = 360, heightDp = 300, density = 1f) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().stickToBottom(stick),
                    state = listState,
                ) {
                    items(items.value, key = { it.first }) { (_, textSig) ->
                        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            Text(textSig.value, fontSize = 16.sp)
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(stick.isStuck, "Starts stuck at bottom")
                assertTrue(
                    listState.isAtEnd,
                    "Initial mount with overflowing items scrolls to bottom",
                )

                // Append a new message while stuck -> stays stuck and follows to bottom.
                val streaming = signal("Line 1")
                items.value = items.peek() + (12 to streaming)
                app.settle()
                assertTrue(stick.isStuck, "Appending an item while stuck keeps isStuck true")
                assertTrue(listState.isAtEnd, "Appending an item while stuck follows to the bottom")

                // Grow the last item's height significantly (simulating streaming tokens wrapping
                // lines).
                streaming.value = (1..18).joinToString("\n") { "Streamed paragraph line $it" }
                app.settle()
                assertTrue(stick.isStuck, "Growth of last item while streaming must NOT unstick")
                assertTrue(
                    listState.isAtEnd,
                    "Growth of last item while streaming keeps viewport pinned to bottom",
                )
            }

        assertEquals(0, subscriberCount(items), "No subscriber leaks after unmount")
    }

    @Test
    fun userScrollUpUnsticksAndStopsFollowingUntilJumpOrScrollBackToBottom() {
        val listState = LazyListState()
        val stick = StickToBottomState(listState, thresholdPx = 16)
        val streaming = signal("Initial reply")
        val items =
            signal((0 until 15).map { it to signal("History message $it") } + (15 to streaming))

        headless(widthDp = 360, heightDp = 300, density = 1f) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().stickToBottom(stick),
                    state = listState,
                ) {
                    items(items.value, key = { it.first }) { (_, textSig) ->
                        Box(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                            Text(textSig.value, fontSize = 16.sp)
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(stick.isStuck)
                assertTrue(listState.isAtEnd)

                // User drags finger DOWN -> scrolls UP toward older messages -> unsticks
                // immediately.
                app.drag(fromXDp = 180f, fromYDp = 80f, toXDp = 180f, toYDp = 260f)
                app.settle()
                assertFalse(stick.isStuck, "Scrolling up must release sticky following")
                assertFalse(listState.isAtEnd, "List should remain scrolled away from bottom")
                val indexWhileReadingHistory = listState.firstVisibleItemIndex

                // Streaming grows the last item AND appends another item while unstuck -> must NOT
                // yank user back!
                streaming.value = (1..12).joinToString("\n") { "Streamed line $it" }
                items.value = items.peek() + (16 to signal("Brand new message"))
                app.settle()
                assertFalse(stick.isStuck, "Streaming growth while unstuck must keep isStuck false")
                assertFalse(
                    listState.isAtEnd,
                    "Streaming growth while unstuck must not jump to bottom",
                )
                assertEquals(
                    indexWhileReadingHistory,
                    listState.firstVisibleItemIndex,
                    "Reading position stays stable",
                )

                // jumpToBottom() re-sticks and animates cleanly to the end.
                stick.jumpToBottom(animate = true)
                assertTrue(stick.isStuck, "jumpToBottom immediately reports isStuck = true")
                app.settle()
                assertTrue(stick.isStuck, "Remains stuck after jumpToBottom settles")
                assertTrue(listState.isAtEnd, "jumpToBottom lands at the very end")

                // Scroll up again, then manually drag all the way back down -> auto re-sticks at
                // bottom.
                app.drag(fromXDp = 180f, fromYDp = 80f, toXDp = 180f, toYDp = 240f)
                app.settle()
                assertFalse(stick.isStuck)

                // Drag finger UP multiple times to reach bottom again.
                repeat(4) {
                    app.drag(fromXDp = 180f, fromYDp = 260f, toXDp = 180f, toYDp = 40f)
                    app.settle()
                }
                assertTrue(listState.isAtEnd, "Dragging back down reaches bottom")
                assertTrue(stick.isStuck, "Reaching bottom by manual scroll re-engages isStuck")
            }

        assertEquals(0, subscriberCount(streaming), "Streaming signal has zero leaked subscribers")
    }

    @Test
    fun staysStuckWhenViewportShrinksForIme() {
        val listState = LazyListState()
        val stick = StickToBottomState(listState)
        var hostInsets: WindowInsetsState? = null
        val items = (0 until 15).map { "Msg $it" }

        headless(widthDp = 360, heightDp = 600, density = 1f) {
                hostInsets = windowInsets()
                Column(Modifier.fillMaxSize().imePadding()) {
                    LazyColumn(
                        items = items,
                        key = { it },
                        modifier = Modifier.fillMaxWidth().weight(1f).stickToBottom(stick),
                        state = listState,
                    ) { msg ->
                        Box(Modifier.fillMaxWidth().height(60.dp)) {
                            Text(msg)
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(56.dp)) {
                        Text("Composer")
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(stick.isStuck)
                assertTrue(listState.isAtEnd)

                // Simulate keyboard opening (bottom IME inset grows to 260 px).
                val insets = requireNotNull(hostInsets)
                val next = IntArray(WindowInsetsType.KINDS * 4)
                next[2 * 4 + 3] = 260
                insets.applyValues(next)
                app.settle()

                assertTrue(
                    stick.isStuck,
                    "Viewport shrink from IME must keep stick-to-bottom engaged",
                )
                assertTrue(
                    listState.isAtEnd,
                    "Latest message stays pinned right above composer when IME opens",
                )
            }
    }

    @Test
    fun programmaticScrollUpAndUnstickReleaseFollowing() {
        val listState = LazyListState()
        val stick = StickToBottomState(listState)
        val items = (0 until 20).map { "Row $it" }

        headless(widthDp = 360, heightDp = 300, density = 1f) {
                LazyColumn(
                    items = items,
                    key = { it },
                    modifier = Modifier.fillMaxSize().stickToBottom(stick),
                    state = listState,
                ) { row ->
                    Box(Modifier.fillMaxWidth().height(50.dp)) {
                        Text(row)
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(stick.isStuck)
                assertTrue(listState.isAtEnd)

                // Programmatically jumping to the top releases sticky following.
                listState.scrollToItem(0)
                app.settle()
                assertFalse(stick.isStuck, "Programmatic scroll away from bottom unsticks")
                assertEquals(0, listState.firstVisibleItemIndex)

                // Instant jumpToBottom(animate = false) snaps back to the bottom.
                stick.jumpToBottom(animate = false)
                app.settle()
                assertTrue(stick.isStuck)
                assertTrue(listState.isAtEnd)

                // Explicit unstick() sets isStuck = false without scrolling away.
                stick.unstick()
                assertFalse(stick.isStuck)
                assertTrue(listState.isAtEnd)
            }
    }

    @Test
    fun zeroFrameLagOnStreamingGrowthImeAnimationAndThreadOpen() {
        val listState = LazyListState()
        val stick = StickToBottomState(listState)
        val streaming = signal("First line")
        val items = signal((0 until 14).map { it to signal("Msg $it") } + (14 to streaming))
        var hostInsets: WindowInsetsState? = null

        headless(widthDp = 360, heightDp = 500, density = 1f) {
                hostInsets = windowInsets()
                Column(Modifier.fillMaxSize().imePadding()) {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f).stickToBottom(stick),
                        state = listState,
                        contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp),
                    ) {
                        items(items.value, key = { it.first }) { (_, textSig) ->
                            Box(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                                Text(textSig.value, fontSize = 16.sp)
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(56.dp)) {
                        Text("Composer")
                    }
                }
            }
            .use { app ->
                // Frame 0 on mount: ALREADY at bottom with zero visible scroll!
                assertTrue(stick.isStuck)
                assertEquals(
                    0,
                    stick.distanceFromBottomPx(listState.layoutInfo),
                    "Initial mount must land at bottom on frame 0",
                )

                // Streaming grows the last item: after ONE single frame, gap is already exact (0px
                // lag).
                streaming.value = (1..10).joinToString("\n") { "Streamed token line $it" }
                app.frame(dtMillis = 0L)
                assertTrue(stick.isStuck)
                assertEquals(
                    0,
                    stick.distanceFromBottomPx(listState.layoutInfo),
                    "Streaming growth must have 0-frame lag",
                )

                // IME animates step-by-step: on EVERY single animation frame, bottom stays pinned
                // with 0px gap error.
                val insets = requireNotNull(hostInsets)
                for (imePx in listOf(40, 110, 190, 260, 140, 0)) {
                    val next = IntArray(WindowInsetsType.KINDS * 4)
                    next[2 * 4 + 3] = imePx
                    insets.applyValues(next)
                    app.frame(dtMillis = 0L)
                    assertTrue(stick.isStuck, "Must stay stuck during IME=$imePx")
                    assertEquals(
                        0,
                        stick.distanceFromBottomPx(listState.layoutInfo),
                        "Zero-jitter IME frame $imePx must keep last item pinned right above composer",
                    )
                }

                // Switching to a brand-new thread (replacing all items) lands at bottom on frame 0
                // with no visible scroll.
                stick.jumpToBottom(animate = false)
                items.value = (100 until 130).map { it to signal("Other thread msg $it") }
                app.frame(dtMillis = 0L)
                assertTrue(stick.isStuck)
                assertTrue(listState.isAtEnd)
                assertEquals(
                    0,
                    stick.distanceFromBottomPx(listState.layoutInfo),
                    "Opening a thread must land at bottom on frame 0",
                )
                assertEquals(129, listState.layoutInfo.visibleItems.last().key)
            }
    }

    @Test
    fun preservesReadingAnchorWhenNotFollowingAcrossUpperCollapseAndLowerGrowth() {
        val listState = LazyListState()
        val stick = StickToBottomState(listState)
        val heights = (0 until 16).map { signal(80) }

        headless(widthDp = 360, heightDp = 320, density = 1f) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().stickToBottom(stick),
                    state = listState,
                ) {
                    items((0 until 16).toList(), key = { it }) { idx ->
                        Box(Modifier.fillMaxWidth().height { heights[idx].value.dp }) {
                            Text("Item $idx")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                // Scroll up into history so we are NOT following.
                listState.scrollToItem(5, 0)
                app.settle()
                assertFalse(stick.isStuck)

                // Visible items are 5@0, 6@80, 7@160, 8@240 (viewport midpoint = 160 -> Item 7).
                val beforeItem7Offset =
                    listState.layoutInfo.visibleItems.first { it.key == 7 }.offset
                assertEquals(160, beforeItem7Offset)

                // Collapse Item 5 (inside upper viewport) from 80dp -> 24dp: Item 7 must NOT move!
                heights[5].value = 24
                app.frame(dtMillis = 0L)
                val afterCollapseOffset =
                    listState.layoutInfo.visibleItems.first { it.key == 7 }.offset
                assertEquals(
                    beforeItem7Offset,
                    afterCollapseOffset,
                    "Collapsing upper row must not shift reading item",
                )

                // Grow Item 2 (above viewport) from 80dp -> 200dp: Item 7 must NOT move!
                heights[2].value = 200
                app.frame(dtMillis = 0L)
                val afterAboveGrowthOffset =
                    listState.layoutInfo.visibleItems.first { it.key == 7 }.offset
                assertEquals(
                    beforeItem7Offset,
                    afterAboveGrowthOffset,
                    "Growth above viewport must not shift reading item",
                )

                // Grow Item 15 (streaming at bottom) from 80dp -> 400dp: Item 7 must NOT move!
                heights[15].value = 400
                app.frame(dtMillis = 0L)
                val afterBottomGrowthOffset =
                    listState.layoutInfo.visibleItems.first { it.key == 7 }.offset
                assertEquals(
                    beforeItem7Offset,
                    afterBottomGrowthOffset,
                    "Streaming growth at bottom must not shift reading item",
                )
            }
    }
}
