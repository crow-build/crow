package crow.ui

import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import crow.motion.Spring
import crow.signals.signal
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper

/** What a drag does where it has nowhere left to go: it gives, holds more and more, comes back. */
@RunWith(RobolectricTestRunner::class)
class ElasticDragTest {
    private enum class At {
        Start,
        End,
    }

    private var downTime = 0L
    private var x = 0f
    private var y = 0f

    private fun HeadlessApp.touch(action: Int) {
        if (action == MotionEvent.ACTION_DOWN) downTime = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        host.dispatchTouchEvent(event)
        event.recycle()
        ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
    }

    private fun HeadlessApp.down(atX: Float, atY: Float) {
        x = atX
        y = atY
        touch(MotionEvent.ACTION_DOWN)
    }

    private fun HeadlessApp.moveBy(dx: Float = 0f, dy: Float = 0f, steps: Int = 10) {
        repeat(steps) {
            x += dx / steps
            y += dy / steps
            touch(MotionEvent.ACTION_MOVE)
        }
    }

    /** Lets go without a flick: the finger rests first. */
    private fun HeadlessApp.letGo() {
        repeat(12) { touch(MotionEvent.ACTION_MOVE) }
        touch(MotionEvent.ACTION_UP)
    }

    /** The node showing [text] and all it sits in. */
    private fun HeadlessApp.around(text: String): Sequence<LNode> {
        fun all(node: LNode): Sequence<LNode> = sequence {
            yield(node)
            for (child in node.children.orEmpty()) yieldAll(all(child))
        }
        val node = all(root).first { it is TextNode && it.text.toString() == text }
        return generateSequence(node) { it.parent }
    }

    private fun HeadlessApp.shiftOf(text: String): Float =
        around(text).sumOf { it.layerProperties()[2].toDouble() }.toFloat()

    private fun state(elastic: Boolean) =
        AnchoredDraggableState(
            At.Start,
            DraggableAnchors {
                At.Start at 0f
                At.End at 300f
            },
            spring = Spring(300.milliseconds, bounce = 0.5f),
            elastic = elastic,
        )

    private fun row(state: AnchoredDraggableState<At>) =
        headless(widthDp = 400, heightDp = 200, density = 1f) {
            Box(Modifier.size(100.dp).anchoredDraggable(state, Orientation.Horizontal)) {}
        }

    @Test
    fun pastItsEndItGivesLessAndLessAndSpringsBack() {
        val state = state(elastic = true)
        row(state).use { app ->
            app.down(50f, 50f)
            app.moveBy(dx = -20f) // crosses the touch slop
            val first = state.offset
            app.moveBy(dx = -40f)
            val second = state.offset
            app.moveBy(dx = -40f)
            val third = state.offset
            assertTrue(second < first && third < second, "$first, $second, $third")
            assertTrue(first - second < 40f * 0.55f, "it holds: ${first - second} of 40")
            assertTrue(second - third < first - second, "more and more")
            assertTrue(third > -300f * 0.12f, "and never further than it can give: $third")
            app.letGo()
            app.settle()
            assertEquals(0f, state.offset)
            assertEquals(At.Start, state.currentValue)
        }
    }

    @Test
    fun theFingerFindsItWhereItTookIt() {
        val state = state(elastic = true)
        row(state).use { app ->
            app.down(50f, 50f)
            app.moveBy(dx = -20f)
            val before = state.offset
            app.moveBy(dx = -60f)
            app.moveBy(dx = 60f)
            assertEquals(before, state.offset, 0.5f)
            app.moveBy(dx = 120f)
            assertTrue(state.offset in 95f..125f, "moves freely once back inside: ${state.offset}")
        }
    }

    @Test
    fun withoutItADragStopsAtTheEnd() {
        val state = state(elastic = false)
        row(state).use { app ->
            app.down(50f, 50f)
            app.moveBy(dx = -100f)
            assertEquals(0f, state.offset)
            app.touch(MotionEvent.ACTION_UP)
            repeat(20) {
                app.frame()
                assertTrue(state.offset >= 0f, "a flick at the end moved it out: ${state.offset}")
            }
        }
    }

    @Test
    fun whatIsAroundItScrollsFirst() {
        val state = state(elastic = true)
        val page = ScrollState()
        headless(widthDp = 200, heightDp = 200, density = 1f) {
                Row(Modifier.fillMaxWidth().horizontalScroll(page)) {
                    Box(Modifier.size(150.dp).anchoredDraggable(state, Orientation.Horizontal)) {}
                    Box(Modifier.size(200.dp)) {}
                }
            }
            .use { app ->
                app.down(100f, 50f)
                app.moveBy(dx = -60f)
                assertTrue(page.value > 30, "the page scrolls: ${page.value}")
                assertEquals(0f, state.offset, "and the row in it stays whole")
                app.moveBy(dx = -300f)
                assertTrue(state.offset < 0f, "until the page is at its end too")
            }
    }

    @Test
    fun caughtWhileItBouncesItStaysUnderTheFinger() {
        for (elastic in listOf(true, false)) for (to in At.entries) {
            val state = state(elastic)
            row(state).use { app ->
                // How far past the anchor it flies to.
                val sign = if (to == At.End) 1f else -1f
                fun past() = (state.offset - state.anchors.positionOf(to)) * sign
                if (to == At.Start) state.snapTo(At.End)
                state.animateTo(to, velocity = 9000f * sign)
                var frames = 0
                while (past() <= 10f && frames++ < 60) app.frame()
                val at = state.offset
                assertTrue(past() > 10f, "it overshot $to: $at")
                state.onDragStart()
                state.dispatchRawDelta(-sign)
                assertEquals(at, state.offset, 9f, "elastic=$elastic, $to")
            }
        }
    }

    @Test
    fun stretchingAndBackIsTheSamePull() {
        val random = Random(7)
        repeat(500) {
            val give = 10f + random.nextFloat() * 400f
            val pull = (random.nextFloat() - 0.5f) * give * 20f
            val moved = stretch(pull, give)
            assertTrue(kotlin.math.abs(moved) < give)
            assertEquals(pull, unstretch(moved, give), kotlin.math.abs(pull) * 0.01f + 0.01f)
        }
    }

    private fun sheet(state: SheetState) =
        headless(widthDp = 400, heightDp = 800, density = 1f) {
            SheetBase(state, onDismissRequest = { state.hide() }) {
                Column(Modifier.fillMaxSize()) {
                    Text("Top edge")
                    Box(Modifier.weight(1f)) {}
                    Text("Bottom edge")
                }
            }
        }

    @Test
    fun aSheetThatHasToStayGivesAndComesBack() {
        val state = SheetState(listOf(SheetDetent.Medium), dismissible = false)
        sheet(state).use { app ->
            state.show()
            app.settle()
            val rest = state.drag.offset
            app.down(200f, rest + 20f)
            app.moveBy(dy = 300f)
            val moved = state.drag.offset - rest
            assertTrue(moved > 5f && moved < 100f, "gives a little: $moved")
            app.letGo()
            app.settle()
            assertEquals(rest, state.drag.offset)
        }
    }

    @Test
    fun aSheetPulledAboveItsTopStretchesAndStaysOnTheEdge() {
        val state = SheetState(listOf(SheetDetent.Medium))
        sheet(state).use { app ->
            state.show()
            app.settle()
            val rest = state.drag.offset
            app.down(200f, rest + 20f)
            app.moveBy(dy = -200f)
            val over = rest - state.drag.offset
            assertTrue(over > 5f, "pulled out by $over")
            assertEquals(rest, app.find("Top edge").top, 1f, "its lower edge stays on the screen's")
            val stretched = app.around("Top edge").single { it.layerProperties()[4] != 1f }
            assertEquals(1f + over / (800f - rest), stretched.layerProperties()[4], 0.001f)
            app.letGo()
            app.settle()
            assertEquals(rest, state.drag.offset)
        }
    }

    // --- Pull to refresh --------------------------------------------------------------------

    private val refreshing = signal(false)
    private val pull = PullToRefreshState()
    private val list = ScrollState()
    private var refreshes = 0

    private fun page(pushes: Boolean) =
        headless(widthDp = 400, heightDp = 400, density = 1f) {
            PullToRefreshBase(
                isRefreshing = refreshing.value,
                onRefresh = {
                    refreshes++
                    refreshing.value = true
                },
                state = pull,
                pushesContent = pushes,
                indicator = {},
            ) {
                Column(Modifier.fillMaxSize().verticalScroll(list)) {
                    Text("First")
                    Box(Modifier.size(100.dp, 2000.dp)) {}
                }
            }
        }

    @Test
    fun aPullTicksWhenItIsFarEnoughAndThenHolds() {
        page(pushes = true).use { app ->
            app.down(200f, 50f)
            app.moveBy(dy = 120f)
            assertTrue(pull.distanceFraction in 0.5f..0.99f, "${pull.distanceFraction}")
            assertNotEquals(
                HapticFeedbackConstants.CLOCK_TICK,
                shadowOf(app.host).lastHapticFeedbackPerformed(),
            )
            app.moveBy(dy = 80f)
            assertEquals(
                HapticFeedbackConstants.CLOCK_TICK,
                shadowOf(app.host).lastHapticFeedbackPerformed(),
            )
            app.moveBy(dy = 1000f)
            assertTrue(pull.distanceFraction in 1.5f..2f, "held: ${pull.distanceFraction}")
            app.letGo()
            app.settle()
            assertEquals(1, refreshes)
            assertEquals(1f, pull.distanceFraction)
        }
    }

    @Test
    fun pushedBackItDoesNotRefresh() {
        page(pushes = true).use { app ->
            app.down(200f, 50f)
            app.moveBy(dy = 250f)
            assertTrue(pull.distanceFraction > 1f)
            app.moveBy(dy = -200f)
            app.letGo()
            app.settle()
            assertEquals(0, refreshes)
            assertEquals(0f, pull.distanceFraction)
            assertEquals(0, list.value, "the list waited for the pull to close")
        }
    }

    @Test
    fun theContentMovesDownAndAScrollWhileRefreshingClosesTheGapFirst() {
        page(pushes = true).use { app ->
            refreshing.value = true
            app.settle()
            assertEquals(80f, app.shiftOf("First"))
            app.down(200f, 300f)
            app.moveBy(dy = -60f)
            assertEquals(0, list.value)
            app.moveBy(dy = -100f)
            assertEquals(0f, pull.distanceFraction)
            assertTrue(list.value > 20, "then the list scrolls: ${list.value}")
            app.moveBy(dy = 300f)
            assertEquals(1f, pull.distanceFraction, "back at the top the gap opens again")
            app.letGo()
            refreshing.value = false
            app.settle()
            assertEquals(0f, app.shiftOf("First"))
        }
    }

    @Test
    fun byDefaultTheContentStays() {
        page(pushes = false).use { app ->
            refreshing.value = true
            app.settle()
            assertEquals(0f, app.shiftOf("First"))
        }
    }
}
