package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import crow.signals.Owner
import crow.signals.currentOwner
import crow.signals.root
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Direct [ImageNode] tests on the JVM via Robolectric: animated drawable playback, pausing while
 * dormant, hidden, owner-inactive, scrolled off screen (vertical/horizontal/lazy) or detached,
 * resuming when visible again, intrinsic sizing and content-scale drawing.
 */
@RunWith(RobolectricTestRunner::class)
class ImageNodeTest {

    private class FakeAnimatedDrawable(
        private val w: Int = 60,
        private val h: Int = 40,
        private val color: Int = 0xFFFF0000.toInt(),
    ) : Drawable(), Animatable {
        private var running = false
        var startCount = 0
        var stopCount = 0
        var drawCount = 0
        var lastAlpha = 255
        private val paint = Paint().apply { style = Paint.Style.FILL }

        override fun start() {
            if (!running) {
                running = true
                startCount++
            }
        }

        override fun stop() {
            if (running) {
                running = false
                stopCount++
            }
        }

        override fun isRunning(): Boolean = running

        override fun getIntrinsicWidth(): Int = w

        override fun getIntrinsicHeight(): Int = h

        override fun draw(canvas: Canvas) {
            drawCount++
            paint.color = color
            paint.alpha = lastAlpha
            canvas.drawRect(bounds, paint)
        }

        override fun setAlpha(alpha: Int) {
            lastAlpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun testCanvas(w: Int = 200, h: Int = 200): Canvas =
        Canvas(Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888))

    private fun layoutAndDraw(
        root: LNode,
        w: Int = 200,
        h: Int = 200,
        canvas: Canvas = testCanvas(w, h),
    ) {
        root.measure(w, h)
        root.place()
        root.draw(canvas, 0f, 0f)
    }

    @Test
    fun animatedImagesPauseBehindLayerClipsAndFollowPlacementAndTranslation() {
        val root = LNode(LNode.BOX).apply {
            width = 200
            height = 200
        }
        val image = ImageNode()
        root.append(image)
        image.setDrawable(FakeAnimatedDrawable())
        layoutAndDraw(root)
        assertTrue(image.isAnimating)
        root.setLayerClip(0, 0, 0, 100)
        image.setPlacementOffset(0, 100)
        assertFalse(image.updateAnimation())
        image.setLayerProperties(translationY = -0.5f)
        assertTrue(image.updateAnimation())
        image.setLayerProperties(alpha = 0f, translationY = -1f)
        assertFalse(image.updateAnimation())
        image.setLayerProperties()
        root.setLayerClip(0, 0, 0, 0)
        assertTrue(image.updateAnimation())
    }

    @Test
    fun animatedDrawableStartsWhenVisibleAndMeasuresFromIntrinsicSize() {
        val root =
            LNode(LNode.COLUMN).apply {
                width = 200
                height = 200
            }
        val image = ImageNode()
        root.append(image)

        val anim = FakeAnimatedDrawable(w = 80, h = 50)
        image.setDrawable(anim)
        // Not measured yet: measuredWidth/Height are 0, so it waits until laid out on screen.
        assertFalse(anim.isRunning)

        layoutAndDraw(root)
        assertEquals(80, image.measuredWidth)
        assertEquals(50, image.measuredHeight)
        assertTrue(anim.isRunning)
        assertTrue(image.isAnimating)
        assertEquals(1, anim.startCount)
        assertEquals(1, anim.drawCount)
    }

    @Test
    fun animatedDrawablePausesWhileNodeOrAncestorIsDormantOrHiddenAndResumesOnWake() {
        val root =
            LNode(LNode.COLUMN).apply {
                width = 200
                height = 200
            }
        val container =
            LNode(LNode.BOX).apply {
                width = 100
                height = 100
            }
        val image =
            ImageNode().apply {
                width = 64
                height = 64
            }
        container.append(image)
        root.append(container)

        val anim = FakeAnimatedDrawable()
        image.setDrawable(anim)
        layoutAndDraw(root)
        assertTrue(anim.isRunning)

        // 1. Ancestor becomes dormant (a covered screen in NavHost): next tick pauses the drawable.
        container.isDormant = true
        anim.invalidateSelf()
        assertFalse(anim.isRunning)
        assertFalse(image.isAnimating)

        // Waking the ancestor and laying out resumes playback.
        container.isDormant = false
        layoutAndDraw(root)
        assertTrue(anim.isRunning)

        // 2. Node itself is hidden (under an unrevealed Loading boundary): pauses until revealed.
        image.isHidden = true
        anim.invalidateSelf()
        assertFalse(anim.isRunning)

        image.isHidden = false
        layoutAndDraw(root)
        assertTrue(anim.isRunning)
    }

    @Test
    fun animatedDrawablePausesWhileOwnerIsInactiveOrDisposed() {
        val rootNode =
            LNode(LNode.BOX).apply {
                width = 200
                height = 200
            }
        val image =
            ImageNode().apply {
                width = 64
                height = 64
            }
        rootNode.append(image)

        lateinit var owner: Owner
        val dispose = root { d ->
            owner = currentOwner()!!
            d
        }
        image.owner = owner

        val anim = FakeAnimatedDrawable()
        image.setDrawable(anim)
        layoutAndDraw(rootNode)
        assertTrue(anim.isRunning)

        // Inactive owner (off-screen retained lazy item or dormant route): pauses on tick/update.
        owner.setActive(false)
        anim.invalidateSelf()
        assertFalse(anim.isRunning)

        // Reactivating owner resumes on next draw/update.
        owner.setActive(true)
        layoutAndDraw(rootNode)
        assertTrue(anim.isRunning)

        // Disposing owner stops and keeps it stopped.
        dispose()
        anim.invalidateSelf()
        assertFalse(anim.isRunning)
    }

    @Test
    fun animatedDrawablePausesWhenScrolledOffScreenInVerticalAndHorizontalScrollAndResumesWhenScrolledBack() {
        // 1. VerticalScroll: viewport 100x100, content 400px tall, image at top (0..64).
        val vScroll =
            LNode(LNode.SCROLL).apply {
                width = 100
                height = 100
            }
        val vImage =
            ImageNode().apply {
                width = 64
                height = 64
            }
        val vSpacer =
            LNode(LNode.BOX).apply {
                width = 100
                height = 336
            }
        vScroll.append(vImage)
        vScroll.append(vSpacer)

        val vAnim = FakeAnimatedDrawable()
        vImage.setDrawable(vAnim)
        layoutAndDraw(vScroll, 100, 100)
        assertTrue(vAnim.isRunning)

        // Partially visible (scrolled 40px: bottom is at +24px): still running.
        vScroll.scrollY = 40
        vScroll.draw(testCanvas(100, 100), 0f, 0f)
        assertTrue(vAnim.isRunning)

        // Completely scrolled off the top edge (scrolled 64px: bottom is at 0px): paused.
        vScroll.scrollY = 64
        vScroll.draw(testCanvas(100, 100), 0f, 0f)
        assertFalse(vAnim.isRunning)

        // Scrolled back into view: resumes automatically.
        vScroll.scrollY = 20
        vScroll.draw(testCanvas(100, 100), 0f, 0f)
        assertTrue(vAnim.isRunning)

        // 2. HorizontalScroll: viewport 100x100, content 400px wide, image at start (0..64).
        val hScroll =
            LNode(LNode.HSCROLL).apply {
                width = 100
                height = 100
            }
        val hImage =
            ImageNode().apply {
                width = 64
                height = 64
            }
        val hSpacer =
            LNode(LNode.BOX).apply {
                width = 336
                height = 100
            }
        hScroll.append(hImage)
        hScroll.append(hSpacer)

        val hAnim = FakeAnimatedDrawable()
        hImage.setDrawable(hAnim)
        layoutAndDraw(hScroll, 100, 100)
        assertTrue(hAnim.isRunning)

        // Scrolled past the left edge (scrollX = 70): paused.
        hScroll.scrollX = 70
        hScroll.draw(testCanvas(100, 100), 0f, 0f)
        assertFalse(hAnim.isRunning)

        // Scrolled back into view: resumes.
        hScroll.scrollX = 10
        hScroll.draw(testCanvas(100, 100), 0f, 0f)
        assertTrue(hAnim.isRunning)
    }

    @Test
    fun animatedDrawableStopsWhenDetachedFromParentOrReplacedByStaticBitmap() {
        val root =
            LNode(LNode.COLUMN).apply {
                width = 200
                height = 200
            }
        val row =
            LNode(LNode.ROW).apply {
                width = 200
                height = 64
            }
        val image =
            ImageNode().apply {
                width = 64
                height = 64
            }
        row.append(image)
        root.append(row)

        val anim1 = FakeAnimatedDrawable()
        image.setDrawable(anim1)
        layoutAndDraw(root)
        assertTrue(anim1.isRunning)

        // Removing the ancestor row from root detaches the subtree: next tick stops the drawable.
        root.remove(row)
        anim1.invalidateSelf()
        assertFalse(anim1.isRunning)

        // Re-attaching and drawing resumes it.
        root.append(row)
        layoutAndDraw(root)
        assertTrue(anim1.isRunning)

        // Replacing with a static bitmap stops the old drawable and clears its callback.
        val bmp = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        image.setBitmap(bmp)
        assertFalse(anim1.isRunning)
        assertNull(anim1.callback)
        assertNull(image.drawable)
        assertSame(bmp, image.bitmap)
    }

    @Test
    fun animatedDrawablePausesWhenScrolledOutOfLazyListViewportAndResumesWhenScrolledBack() {
        val lazy =
            LazyListNode().apply {
                width = 100
                height = 100
            }
        val itemNodes = ArrayList<LNode>()
        val anims = ArrayList<FakeAnimatedDrawable>()
        for (i in 0 until 6) {
            val box =
                LNode(LNode.BOX).apply {
                    width = 100
                    height = 50
                }
            val img =
                ImageNode().apply {
                    width = 50
                    height = 50
                }
            val anim = FakeAnimatedDrawable(w = 50, h = 50)
            img.setDrawable(anim)
            box.append(img)
            itemNodes += box
            anims += anim
        }

        lazy.items =
            object : crow.runtime.LazyItems {
                override val count: Int
                    get() = itemNodes.size

                override fun key(index: Int): Any = index

                override fun indexOf(key: Any?): Int = (key as? Int) ?: -1

                override fun measure(index: Int, crossSize: Int): Int {
                    val node = itemNodes[index]
                    if (index !in lazy.nodes) {
                        lazy.append(node)
                        lazy.nodes[index] = node
                    }
                    return lazy.measureItem(node, crossSize)
                }

                override fun isMounted(index: Int): Boolean = index in lazy.nodes

                override fun retainOnly(keep: Set<Any?>) {
                    val it = lazy.nodes.entries.iterator()
                    while (it.hasNext()) {
                        val (k, n) = it.next()
                        if (k !in keep) {
                            lazy.remove(n)
                            it.remove()
                        }
                    }
                }
            }

        // Viewport 100px shows items 0 (0..50) and 1 (50..100).
        layoutAndDraw(lazy, 100, 100)
        assertTrue(anims[0].isRunning)
        assertTrue(anims[1].isRunning)

        // Scroll down by 50px: item 0 moves to -50..0 (retained off screen), items 1 and 2 are
        // visible.
        lazy.scrollBy(50)
        layoutAndDraw(lazy, 100, 100)
        assertFalse(anims[0].isRunning)
        assertTrue(anims[1].isRunning)
        assertTrue(anims[2].isRunning)

        // Scroll back up by 50px: item 0 returns to 0..50 and resumes animating.
        lazy.scrollBy(-50)
        layoutAndDraw(lazy, 100, 100)
        assertTrue(anims[0].isRunning)
        assertTrue(anims[1].isRunning)
    }
}
