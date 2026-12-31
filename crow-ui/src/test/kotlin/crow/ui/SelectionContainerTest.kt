package crow.ui

import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.runtime.For
import crow.runtime.LayoutDirection
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.node.TextSelectionController
import crow.ui.node.accessibilityId
import crow.ui.node.enclosingSelection
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** Selecting text across a [SelectionContainer], with real touches on a real host. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SelectionContainerTest {
    private val state = SelectionContainerState()
    private var downAt = 0L

    private fun HeadlessApp.touch(action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downAt = now
        val event = MotionEvent.obtain(downAt, now, action, x, y, 0)
        host.dispatchTouchEvent(event)
        event.recycle()
    }

    private fun HeadlessApp.hold(x: Float, y: Float) {
        touch(MotionEvent.ACTION_DOWN, x, y)
        val hold = ViewConfiguration.getLongPressTimeout() + 100L
        frame(dtMillis = hold)
        ShadowLooper.idleMainLooper(hold, TimeUnit.MILLISECONDS)
    }

    private fun HeadlessApp.longPress(x: Float, y: Float) {
        hold(x, y)
        touch(MotionEvent.ACTION_UP, x, y)
        settle()
    }

    private fun texts(node: LNode): List<TextNode> =
        if (node is TextNode) listOf(node) else node.children.orEmpty().flatMap(::texts)

    private fun HeadlessApp.text(content: String): TextNode =
        texts(root).first { it.text.toString() == content }

    /** The middle of [word] in the text [content]. */
    private fun HeadlessApp.on(content: String, word: String = content): Pair<Float, Float> {
        val node = text(content)
        val pos = IntArray(2)
        node.positionInRoot(pos)
        val at = content.indexOf(word)
        val from = FloatArray(3).also { node.selectionEdge(at, false, it) }
        val to = FloatArray(3).also { node.selectionEdge(at + word.length, true, it) }
        return (pos[0] + (from[0] + to[0]) / 2f) to (pos[1] + (from[1] + from[2]) / 2f)
    }

    private fun HeadlessApp.selection(): TextSelectionController =
        assertNotNull(texts(root).first().enclosingSelection())

    private fun HeadlessApp.handle(isStart: Boolean): Pair<Float, Float> {
        val at = FloatArray(3)
        assertTrue(selection().handle(isStart, 1f, at))
        return at[0] to at[1]
    }

    private fun clipboard(app: HeadlessApp): String? =
        (app.host.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()

    @crow.runtime.Ui
    private fun Article() {
        SelectionContainer(state = state) {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Alpha beta gamma")
                Text("Delta epsilon zeta")
                Text("Eta theta iota")
            }
        }
    }

    @Test
    fun aHandleTakesTheSelectionAcrossParagraphs() {
        headless(widthDp = 320, heightDp = 400, density = 1f) { Article() }
            .use { app ->
                app.settle()
                val (x, y) = app.on("Alpha beta gamma", "beta")
                app.longPress(x, y)
                assertEquals("beta", state.selectedText.peek())

                val (hx, hy) = app.handle(isStart = false)
                val (tx, ty) = app.on("Eta theta iota", "theta")
                app.touch(MotionEvent.ACTION_DOWN, hx, hy)
                app.touch(MotionEvent.ACTION_MOVE, hx + 5, hy + 20)
                app.touch(MotionEvent.ACTION_MOVE, tx, ty + (hy - y))
                app.touch(MotionEvent.ACTION_UP, tx, ty + (hy - y))
                app.settle()
                val text = state.selectedText.peek()
                assertTrue(text.startsWith("beta gamma\n\nDelta epsilon zeta\n\nEta t"), text)
                assertFalse("iota" in text, text)

                // Past the other end, the handles trade places and something stays selected.
                val (ex, ey) = app.handle(isStart = false)
                val (ax, ay) = app.on("Alpha beta gamma", "Alpha")
                app.touch(MotionEvent.ACTION_DOWN, ex, ey)
                app.touch(MotionEvent.ACTION_MOVE, ax, ay + (hy - y))
                app.touch(MotionEvent.ACTION_UP, ax, ay + (hy - y))
                app.settle()
                val swapped = state.selectedText.peek()
                assertTrue(swapped.endsWith("a ") && swapped.length in 2..6, "'$swapped'")
            }
    }

    @Test
    fun draggingOnFromALongPressAddsWholeWordsBothWays() {
        headless(widthDp = 320, heightDp = 400, density = 1f) { Article() }
            .use { app ->
                app.settle()
                val (x, y) = app.on("Delta epsilon zeta", "epsilon")
                app.hold(x, y)
                val (gx, gy) = app.on("Alpha beta gamma", "gamma")
                app.touch(MotionEvent.ACTION_MOVE, gx, gy)
                assertEquals("gamma\n\nDelta epsilon", state.selectedText.peek())
                val (zx, zy) = app.on("Delta epsilon zeta", "zeta")
                app.touch(MotionEvent.ACTION_MOVE, zx, zy)
                assertEquals("epsilon zeta", state.selectedText.peek())
                app.touch(MotionEvent.ACTION_UP, zx, zy)
                assertEquals("epsilon zeta", state.selectedText.peek())
            }
    }

    @Test
    fun aTapOrBackDropsTheSelection() {
        var clicks = 0
        headless(widthDp = 320, heightDp = 400, density = 1f) {
                Column {
                    Article()
                    Box(Modifier.size(60.dp).clickable { clicks++ }) { Text("Go") }
                }
            }
            .use { app ->
                app.settle()
                val (x, y) = app.on("Alpha beta gamma", "beta")
                app.longPress(x, y)
                assertTrue(state.hasSelection)
                val (gx, gy) = app.on("Go")
                app.tap(gx, gy)
                assertFalse(state.hasSelection)
                assertEquals(1, clicks, "the tap still does what it's on")

                app.longPress(x, y)
                assertTrue(state.hasSelection)
                assertTrue(app.back(), "back is the selection's")
                assertFalse(state.hasSelection)
                assertFalse(app.back(), "and then the screen's again")
            }
    }

    @Test
    fun copyingReadsAsItLooksAndLeavesOutTheControls() {
        headless(widthDp = 320, heightDp = 600, density = 1f) {
                SelectionContainer(state = state) {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("Steps")
                        For(listOf("One", "Two")) { item ->
                            Row {
                                Text(if (item == "One") "1." else "2.")
                                Text(item)
                            }
                        }
                        Column {
                            Text("kotlin", modifier = Modifier.disableSelection())
                            Box(Modifier.clickable {}) { Text("Copy code") }
                            Text("val a = 1")
                            Text("val b = 2")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                state.selectAll()
                val touch = app.host.textSelectionTouch()
                assertTrue(touch.act(android.R.id.copy))
                assertEquals("Steps\n\n1. One\n2. Two\n\nval a = 1\nval b = 2", clipboard(app))
                assertFalse(state.hasSelection, "copying is the end of it")
                assertFalse(touch.act(android.R.id.copy), "nothing left to copy")
            }
    }

    @Test
    fun ctrlCCopies() {
        headless(widthDp = 320, heightDp = 400, density = 1f) { Article() }
            .use { app ->
                app.settle()
                val (x, y) = app.on("Alpha beta gamma", "gamma")
                app.longPress(x, y)
                val now = SystemClock.uptimeMillis()
                val key =
                    KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON)
                assertTrue(app.host.dispatchKeyEvent(key))
                assertEquals("gamma", clipboard(app))
            }
    }

    @Test
    fun aSelectionFollowsTextThatChangesUnderIt() {
        var text by signal("Alpha beta gamma")
        var second by signal(true)
        headless(widthDp = 320, heightDp = 400, density = 1f) {
                SelectionContainer(state = state) {
                    Column {
                        Text(text)
                        if (second) Text("Second")
                    }
                }
            }
            .use { app ->
                app.settle()
                state.selectAll()
                assertEquals("Alpha beta gamma\nSecond", state.selectedText.peek())
                second = false
                app.settle()
                ShadowLooper.idleMainLooper()
                app.settle()
                assertFalse(state.hasSelection, "its end is gone")

                state.selectAll()
                text = "Alpha"
                app.settle()
                assertEquals("Alpha", state.selectedText.peek())
            }
    }

    @Test
    fun holdingAHandleAtTheEdgeScrollsTheList() {
        val list = LazyListState()
        headless(widthDp = 320, heightDp = 400, density = 1f) {
                LazyColumn(modifier = Modifier.fillMaxSize(), state = list) {
                    item {
                        SelectionContainer(state = state) {
                            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                For((1..40).toList()) { Text("Paragraph $it") }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val (x, y) = app.on("Paragraph 3", "Paragraph")
                app.longPress(x, y)
                val (hx, hy) = app.handle(isStart = false)
                app.touch(MotionEvent.ACTION_DOWN, hx, hy)
                app.touch(MotionEvent.ACTION_MOVE, hx, 390f)
                repeat(60) {
                    app.frame()
                    ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
                }
                assertTrue(list.firstVisibleItemScrollOffset > 100, "${list.firstVisibleItemScrollOffset}")
                val selected = state.selectedText.peek().lines().count { it.isNotEmpty() }
                assertTrue(selected > 12, "the selection grows as it scrolls: $selected")
                app.touch(MotionEvent.ACTION_UP, hx, 390f)
            }
    }

    @Test
    fun aChatPinnedToItsEndLetsGoWhenAHandleScrollsIt() {
        val list = LazyListState()
        val stick = StickToBottomState(list)
        headless(widthDp = 320, heightDp = 400, density = 1f) {
                LazyColumn(modifier = Modifier.fillMaxSize().stickToBottom(stick), state = list) {
                    item {
                        SelectionContainer(state = state) {
                            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                For((1..40).toList()) { Text("Paragraph $it") }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val before = list.firstVisibleItemScrollOffset
                val (x, y) = app.on("Paragraph 39", "Paragraph")
                app.longPress(x, y)
                val (hx, hy) = app.handle(isStart = true)
                app.touch(MotionEvent.ACTION_DOWN, hx, hy)
                app.touch(MotionEvent.ACTION_MOVE, hx, 10f)
                repeat(60) { app.frame() }
                app.touch(MotionEvent.ACTION_UP, hx, 10f)
                val after = list.firstVisibleItemScrollOffset
                assertTrue(after < before - 100, "$before to $after")
                assertFalse(stick.isStuck)
            }
    }

    @Test
    fun findSelectsTheWordsAndScrollsToThem() {
        val list = LazyListState()
        val stick = StickToBottomState(list)
        headless(widthDp = 320, heightDp = 400, density = 1f) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().stickToBottom(stick),
                    state = list,
                    contentPadding = PaddingValues(vertical = 60.dp),
                ) {
                    item {
                        SelectionContainer(state = state) {
                            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                For((1..40).toList()) { Text("Paragraph $it") }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(state.find("paragraph 12"))
                app.settle()
                assertEquals("Paragraph 12", state.selectedText.peek())
                val (_, y) = app.on("Paragraph 12")
                assertTrue(y in 60f..340f, "in view, clear of the padding: $y")

                val at = list.firstVisibleItemScrollOffset
                assertTrue(state.find("Paragraph 13"))
                app.settle()
                assertEquals(at, list.firstVisibleItemScrollOffset, "already in view: stays put")
                assertFalse(state.find("Nowhere"))
            }
    }

    @Test
    fun findWaitsForALayoutThatIsStillToCome() {
        val list = LazyListState()
        headless(widthDp = 320, heightDp = 400, density = 1f) {
                LazyColumn(modifier = Modifier.fillMaxSize(), state = list) {
                    item { Box(Modifier.size(200.dp)) {} }
                    item {
                        SelectionContainer(state = state) {
                            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                For((1..40).toList()) { Text("Line $it") }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                // What a search result does: scroll to the row, then look for the words in it.
                list.scrollToItem(1)
                assertTrue(state.find("Line 30"))
                repeat(4) { app.frame() }
                app.settle()
                val (_, y) = app.on("Line 30")
                assertEquals(400f / 3, y, 20f, "a third of the way down")
            }
    }

    @Test
    fun handlesHangOutwardInBothDirections() {
        for (direction in LayoutDirection.entries) {
            val content = if (direction == LayoutDirection.Rtl) "سلام دنیا" else "Hello world"
            headless(widthDp = 320, heightDp = 200, density = 1f, layoutDirection = direction) {
                    SelectionContainer(Modifier.fillMaxWidth(), state) { Text(content) }
                }
                .use { app ->
                    app.settle()
                    state.selectAll()
                    val (start, _) = app.handle(isStart = true)
                    val (end, _) = app.handle(isStart = false)
                    val node = app.text(content)
                    val pos = IntArray(2)
                    node.positionInRoot(pos)
                    val left = pos[0].toFloat()
                    val right = left + node.measuredWidth
                    if (direction == LayoutDirection.Ltr) {
                        assertEquals(left - 10f, start, 2f)
                        assertEquals(right + 10f, end, 2f)
                    } else {
                        assertEquals(right + 10f, start, 2f)
                        assertEquals(left - 10f, end, 2f)
                    }
                }
        }
    }

    @Test
    fun textUnderSomethingElseIsntPicked() {
        headless(widthDp = 320, heightDp = 400, density = 1f) {
                Box {
                    Article()
                    Box(Modifier.size(320.dp).clickable {}) {}
                }
            }
            .use { app ->
                app.settle()
                val (x, y) = app.on("Alpha beta gamma", "beta")
                app.longPress(x, y)
                assertFalse(state.hasSelection)
            }
    }

    @Test
    fun toTalkBackItsTextWithALongPressNotAButton() {
        headless(widthDp = 320, heightDp = 400, density = 1f) {
                SelectionContainer(state = state) {
                    Column {
                        Text(
                            buildAnnotatedText {
                                withLink("a") { append("One") }
                                append(" or ")
                                withLink("b") { append("two") }
                            },
                            onLinkClick = { _, _ -> },
                        )
                        Text(
                            buildAnnotatedText { withLink("a") { append("Only") } },
                            onLinkClick = { _, _ -> },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val provider = assertNotNull(app.host.accessibilityNodeProvider)
                provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
                val two = app.text("One or two")
                val one = app.text("Only")
                val info = assertNotNull(provider.createAccessibilityNodeInfo(two.accessibilityId()))
                assertEquals("android.widget.TextView", info.className)
                assertFalse(info.isClickable, "a click without a position does nothing here")
                assertFalse(info.isFocusable)
                assertNotNull(
                    info.actionList.find { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }?.label
                )
                val single = assertNotNull(provider.createAccessibilityNodeInfo(one.accessibilityId()))
                assertTrue(single.isClickable && single.isFocusable, "it opens the one link")
                assertEquals("android.widget.TextView", single.className)

                assertTrue(
                    provider.performAction(
                        two.accessibilityId(),
                        AccessibilityNodeInfo.ACTION_LONG_CLICK,
                        null,
                    )
                )
                assertEquals("One or two", state.selectedText.peek())
            }
    }

    @Test
    fun aSelectableTextInsideIsPartOfTheContainersSelection() {
        headless(widthDp = 320, heightDp = 400, density = 1f) {
                SelectionContainer(state = state) {
                    Column {
                        SelectableText("Alpha")
                        SelectionContainer { Text("Beta") }
                    }
                }
            }
            .use { app ->
                app.settle()
                state.selectAll()
                assertEquals("Alpha\nBeta", state.selectedText.peek())
            }
        assertNull(state.selectedText.peek().ifEmpty { null }, "nothing stays selected after it's gone")
    }
}
