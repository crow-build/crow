package crow.ui.node

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.EdgeEffect
import androidx.test.core.app.ApplicationProvider
import crow.runtime.LazyItems
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Overscroll gesture and drawing tests for vertical, horizontal and lazy scroll containers across
 * API 31+ (stretch) and API < 31 (glow).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [OverscrollTest.StretchEdgeEffectShadow::class])
class OverscrollTest {
    /**
     * Robolectric's built-in `ShadowEdgeEffect` overrides `getCurrentEdgeEffectBehavior()` to
     * return `TYPE_NONE`, turning every API 31+ `EdgeEffect` call into a no-op. Returning
     * `TYPE_STRETCH` (1) lets real AOSP `EdgeEffect` physics run in JVM tests.
     */
    @Implements(EdgeEffect::class)
    public class StretchEdgeEffectShadow {
        @Implementation(minSdk = Build.VERSION_CODES.S)
        protected fun getCurrentEdgeEffectBehavior(): Int = 1
    }

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun hostWith(root: LNode, width: Int = 400, height: Int = 600): CrowView {
        val host = CrowView(context())
        host.root = root
        host.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, width, height)
        return host
    }

    private fun verticalScroll(contentHeight: Int = 2000): LNode =
        LNode(LNode.SCROLL).apply {
            width = LNode.FILL
            height = LNode.FILL
            append(
                LNode(LNode.BOX).apply {
                    width = LNode.FILL
                    height = contentHeight
                }
            )
        }

    private fun horizontalScroll(contentWidth: Int = 2000): LNode =
        LNode(LNode.HSCROLL).apply {
            width = LNode.FILL
            height = LNode.FILL
            append(
                LNode(LNode.BOX).apply {
                    width = contentWidth
                    height = LNode.FILL
                }
            )
        }

    private fun lazyList(horizontal: Boolean, count: Int = 20, itemSize: Int = 100): LazyListNode {
        val node =
            LazyListNode(horizontal = horizontal).apply {
                width = LNode.FILL
                height = LNode.FILL
            }
        node.items =
            object : LazyItems {
                override val count: Int = count

                override fun key(index: Int): Any = index

                override fun indexOf(key: Any?): Int =
                    (key as? Int)?.takeIf { it in 0 until count } ?: -1

                override fun isMounted(index: Int): Boolean = index in node.nodes

                override fun measure(index: Int, crossSize: Int): Int {
                    val child =
                        node.nodes.getOrPut(index) {
                            LNode(LNode.BOX)
                                .apply {
                                    width = if (horizontal) itemSize else LNode.FILL
                                    height = if (horizontal) LNode.FILL else itemSize
                                }
                                .also { node.append(it) }
                        }
                    return node.measureItem(child, crossSize)
                }

                override fun setVisible(key: Any?, visible: Boolean) {}

                override fun retainOnly(keep: Set<Any?>) {
                    val it = node.nodes.entries.iterator()
                    while (it.hasNext()) {
                        val entry = it.next()
                        if (entry.key !in keep) {
                            node.remove(entry.value)
                            it.remove()
                        }
                    }
                }
            }
        return node
    }

    private fun touch(
        action: Int,
        x: Float,
        y: Float,
        downTime: Long,
        eventTime: Long,
    ): MotionEvent = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)

    private fun drag(
        host: CrowView,
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        steps: Int = 6,
        release: Boolean = true,
        durationMs: Long = 120L,
    ) {
        val t0 = SystemClock.uptimeMillis()
        host.onTouchEvent(touch(MotionEvent.ACTION_DOWN, fromX, fromY, t0, t0))
        for (i in 1..steps) {
            val f = i.toFloat() / steps
            val x = fromX + (toX - fromX) * f
            val y = fromY + (toY - fromY) * f
            val t = t0 + (durationMs * i / steps)
            host.onTouchEvent(touch(MotionEvent.ACTION_MOVE, x, y, t0, t))
        }
        if (release) {
            host.onTouchEvent(touch(MotionEvent.ACTION_UP, toX, toY, t0, t0 + durationMs))
        }
    }

    @Test
    fun verticalScrollPullPastStartAndEndActivatesEdgeEffects() {
        val scroll = verticalScroll(contentHeight = 2000)
        val host = hostWith(scroll, width = 400, height = 600)
        assertNull(scroll.overscroll)

        // At top (scrollY == 0), drag downward to pull start edge.
        drag(host, 200f, 100f, 200f, 350f, release = false)
        val os = assertNotNull(scroll.overscroll)
        assertFalse(os.startEdge.isFinished, "start edge should be active after pulling past top")
        assertTrue(os.endEdge.isFinished, "end edge should remain idle")
        assertTrue(scroll.isOverscrollStretched, "stretch distance should be non-zero on API 31+")
        assertEquals(0, scroll.scrollY)

        // Release: edge effect starts springing back (still active until drawn to rest).
        val now = SystemClock.uptimeMillis() + 200L
        host.onTouchEvent(touch(MotionEvent.ACTION_UP, 200f, 350f, now - 200L, now))
        os.startEdge.finish()

        // Scroll to bottom, then drag upward to pull end edge.
        scroll.scrollY = scroll.maxScrollY
        assertEquals(scroll.maxScrollY, scroll.scrollY)
        drag(host, 200f, 450f, 200f, 200f, release = false)
        assertFalse(os.endEdge.isFinished, "end edge should be active after pulling past bottom")
        assertTrue(scroll.isOverscrollStretched)
        assertEquals(scroll.maxScrollY, scroll.scrollY)
    }

    @Test
    fun horizontalScrollPullPastStartAndEndActivatesEdgeEffects() {
        val scroll = horizontalScroll(contentWidth = 2000)
        val host = hostWith(scroll, width = 400, height = 200)

        // At left (scrollX == 0), drag right to pull start edge.
        drag(host, 100f, 100f, 320f, 100f, release = false)
        val os = assertNotNull(scroll.overscroll)
        assertFalse(
            os.startEdge.isFinished,
            "left edge should be active after pulling right at start",
        )
        assertTrue(os.endEdge.isFinished)
        assertTrue(scroll.isOverscrollStretched)
        os.startEdge.finish()

        // Scroll to right end, then drag left to pull end edge.
        scroll.scrollX = scroll.maxScrollX
        drag(host, 320f, 100f, 80f, 100f, release = false)
        assertFalse(os.endEdge.isFinished, "right edge should be active after pulling left at end")
        assertTrue(scroll.isOverscrollStretched)
    }

    @Test
    fun reversingDragUnwindsStretchBeforeScrolling() {
        val scroll = verticalScroll(contentHeight = 2000)
        val host = hostWith(scroll, width = 400, height = 600)
        val t0 = SystemClock.uptimeMillis()

        // Pull down at top to build stretch.
        host.onTouchEvent(touch(MotionEvent.ACTION_DOWN, 200f, 100f, t0, t0))
        host.onTouchEvent(touch(MotionEvent.ACTION_MOVE, 200f, 200f, t0, t0 + 16))
        host.onTouchEvent(touch(MotionEvent.ACTION_MOVE, 200f, 320f, t0, t0 + 32))
        val os = assertNotNull(scroll.overscroll)
        val peak = os.startEdge.distance
        assertTrue(peak > 0f, "expected stretch distance > 0")
        assertEquals(0, scroll.scrollY)

        // Reverse drag slightly upward: must unwind stretch without scrolling yet.
        host.onTouchEvent(touch(MotionEvent.ACTION_MOVE, 200f, 280f, t0, t0 + 48))
        assertTrue(os.startEdge.distance < peak, "stretch should unwind when dragging back")
        assertEquals(0, scroll.scrollY, "container should not scroll while still stretched")

        // Drag far enough upward to fully unwind stretch and then scroll down.
        host.onTouchEvent(touch(MotionEvent.ACTION_MOVE, 200f, 50f, t0, t0 + 64))
        assertEquals(0f, os.startEdge.distance, "stretch should be fully unwound")
        assertTrue(scroll.scrollY > 0, "leftover drag after unwinding should scroll the container")
        host.onTouchEvent(touch(MotionEvent.ACTION_UP, 200f, 50f, t0, t0 + 80))
    }

    @Test
    fun lazyColumnOverscrollPullIsDrawPhaseOnly() {
        val lazy = lazyList(horizontal = false, count = 30, itemSize = 100)
        val host = hostWith(lazy, width = 400, height = 600)
        assertTrue(lazy.layout.atStart)

        // Pull down at the top of LazyColumn.
        drag(host, 200f, 100f, 200f, 320f, release = false)
        val os = assertNotNull(lazy.overscroll)
        assertFalse(os.startEdge.isFinished, "LazyColumn start edge should activate on pull")
        assertTrue(lazy.isOverscrollStretched)
        assertFalse(host.isLayoutRequested, "overscroll pull must not trigger re-layout")

        // Drawing the stretched container onto a canvas succeeds without requesting layout.
        val bmp = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(bmp))
        assertFalse(host.isLayoutRequested, "drawing overscroll must not trigger re-layout")
    }

    @Test
    fun lazyRowOverscrollPullPastBothEndsIsDrawPhaseOnly() {
        val lazy = lazyList(horizontal = true, count = 15, itemSize = 100)
        val host = hostWith(lazy, width = 400, height = 200)
        assertTrue(lazy.layout.atStart)

        // Pull right past left end.
        drag(host, 100f, 100f, 320f, 100f, release = false)
        val os = assertNotNull(lazy.overscroll)
        assertFalse(os.startEdge.isFinished, "LazyRow start edge should activate on pull")
        assertTrue(lazy.isOverscrollStretched)
        assertFalse(host.isLayoutRequested)
        os.startEdge.finish()

        // Scroll to end, then pull left past right end.
        lazy.scrollBy(5000)
        host.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, 400, 200)
        assertTrue(lazy.layout.atEnd)

        drag(host, 320f, 100f, 80f, 100f, release = false)
        assertFalse(os.endEdge.isFinished, "LazyRow end edge should activate on pull")
        assertTrue(lazy.isOverscrollStretched)
        assertFalse(host.isLayoutRequested)
    }

    @Test
    fun cancelReleasesActiveStretchAndDownCatchesIt() {
        val scroll = verticalScroll(contentHeight = 2000)
        val host = hostWith(scroll, width = 400, height = 600)
        drag(host, 200f, 100f, 200f, 320f, release = false)
        val os = assertNotNull(scroll.overscroll)
        assertTrue(os.startEdge.distance > 0f)

        // ACTION_CANCEL releases the pull so it springs back.
        val t = SystemClock.uptimeMillis() + 200L
        host.onTouchEvent(touch(MotionEvent.ACTION_CANCEL, 200f, 320f, t - 200L, t))
        assertFalse(os.startEdge.isFinished)

        // Touching down while stretched catches the stretch immediately (no click).
        var clicked = false
        scroll.child(0).clickable { clicked = true }
        host.onTouchEvent(touch(MotionEvent.ACTION_DOWN, 200f, 200f, t + 16L, t + 16L))
        host.onTouchEvent(touch(MotionEvent.ACTION_UP, 200f, 200f, t + 16L, t + 32L))
        assertFalse(
            clicked,
            "touching a stretched scroll container should catch the stretch, not click",
        )
    }

    @Test
    fun flingIntoEndAbsorbsVelocity() {
        val scroll = verticalScroll(contentHeight = 2000)
        val host = hostWith(scroll, width = 400, height = 600)
        // Start close to the top so a fast downward fling hits y = 0 with velocity left.
        scroll.scrollY = 40
        drag(host, 200f, 100f, 200f, 260f, steps = 4, release = true, durationMs = 40L)

        // Advance computeScroll until the fling hits the start edge.
        for (step in 1..20) {
            SystemClock.setCurrentTimeMillis(SystemClock.uptimeMillis() + 16L)
            host.computeScroll()
            val os = scroll.overscroll
            if (os != null && !os.startEdge.isFinished) break
        }
        val os = assertNotNull(scroll.overscroll, "fling into top edge should create overscroll")
        assertFalse(os.startEdge.isFinished, "start edge should absorb fling velocity")
        assertEquals(0, scroll.scrollY)
    }

    @Test
    fun nonScrollableContainerDoesNotOverscroll() {
        val scroll = verticalScroll(contentHeight = 300) // fits inside 600px viewport
        val host = hostWith(scroll, width = 400, height = 600)
        assertEquals(0, scroll.maxScrollY)

        drag(host, 200f, 100f, 200f, 350f, release = true)
        assertNull(scroll.overscroll, "a container whose content fits should not overscroll")
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    fun preApi31GlowOverscrollPullReleaseAndDraw() {
        val scroll = verticalScroll(contentHeight = 2000)
        val host = hostWith(scroll, width = 400, height = 600)

        drag(host, 200f, 100f, 200f, 320f, release = false)
        val os = assertNotNull(scroll.overscroll)
        assertFalse(os.startEdge.isFinished, "pre-API 31 glow should be active on pull")
        assertFalse(scroll.isOverscrollStretched, "pre-API 31 uses glow, not stretch distance")

        val bmp = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(bmp))
        assertFalse(host.isLayoutRequested)
    }

    @Test
    fun eachStretchedFrameRecordsIntoAFreshNode() {
        // EdgeEffect merges its stretch into the node it draws on, and only the hidden
        // RenderNode.clearStretch resets it: a reused node accumulated stretch frame after frame
        // (content grew to twice its height on repeated pulls). See
        // OverscrollEffect.obtainStretchLayer.
        val effect =
            OverscrollEffect(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        val first = effect.obtainStretchLayer(100, 200)
        val second = effect.obtainStretchLayer(100, 200)
        kotlin.test.assertNotSame(first, second)
        kotlin.test.assertEquals(200, second.height)
    }
}
