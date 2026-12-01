package crow.ui

import android.os.SystemClock
import android.view.MotionEvent
import crow.runtime.For
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.node.TextNode
import crow.ui.test.headless
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

/** [Modifier.reorderableItem] frame by frame: the dragged item never leaves the finger. */
@RunWith(RobolectricTestRunner::class)
class ReorderDragContinuityTest {
    @Test
    fun draggedItemStaysUnderTheFingerAcrossASwapAndSettlesWithoutAJump() {
        var items by signal(listOf("Alpha", "Beta", "Gamma"))
        val state =
            ReorderableState<String>(
                onMove = { from, to ->
                    val l = items.toMutableList()
                    l.add(l.indexOf(to), l.removeAt(l.indexOf(from)))
                    items = l
                }
            )
        headless(widthDp = 320, heightDp = 300, density = 1f) {
                Column(Modifier.fillMaxWidth()) {
                    For(items, key = { it }) { item ->
                        Box(Modifier.fillMaxWidth().height(60.dp).reorderableItem(item, state)) {
                            Text(item)
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val col = app.root.children!!.single()
                val alpha =
                    col.children!!.first { c ->
                        c.children?.any { it is TextNode && it.text.toString() == "Alpha" } == true
                    }
                fun visualTop() = alpha.y + alpha.layerProperties()[2]
                val down = SystemClock.uptimeMillis()
                fun touch(action: Int, y: Float) {
                    val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 120f, y, 0)
                    app.host.dispatchTouchEvent(e)
                    e.recycle()
                }

                touch(MotionEvent.ACTION_DOWN, 30f)
                var y = 30f
                var previous = visualTop()
                while (y < 130f) {
                    y += 5f
                    ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
                    touch(MotionEvent.ACTION_MOVE, y)
                    app.frame(dtMillis = 16L)
                    val now = visualTop()
                    assertTrue(
                        abs(now - previous) <= 5.5f,
                        "the item jumped from $previous to $now with the finger at ${y - 30f}",
                    )
                    previous = now
                }
                assertEquals(
                    listOf("Beta", "Alpha", "Gamma"),
                    items,
                    "the drag crossed Beta's midpoint",
                )

                touch(MotionEvent.ACTION_UP, y)
                app.frame(dtMillis = 0L)
                assertTrue(
                    abs(visualTop() - previous) <= 1f,
                    "release jumped from $previous to ${visualTop()}",
                )
                app.settle()
                assertEquals(60f, visualTop(), 0.5f, "settles into its new slot")
            }
    }
}
