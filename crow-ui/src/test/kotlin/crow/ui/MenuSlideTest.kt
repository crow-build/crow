package crow.ui

import android.os.SystemClock
import android.view.MotionEvent
import crow.signals.signal
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

/** One touch opens a menu and picks from it: hold, slide to an item, let go. */
@RunWith(RobolectricTestRunner::class)
class MenuSlideTest {
    private val open = signal(false)
    private val picked = ArrayList<Int>()
    private val scroll = ScrollState()
    private val page = ScrollState()
    private var opened = 0
    private var longClicks = 0

    private fun app(
        modal: Boolean = false,
        items: Int = 4,
        menuHeight: Int = 400,
        kind: PaneKind = PaneKind.Menu,
        ownLongClick: Boolean = false,
    ) =
        headless(widthDp = 400, heightDp = 800, density = 1f) {
            val anchor = AnchorRef()
            val click = {
                opened++
                open.value = true
            }
            Column(Modifier.fillMaxSize().verticalScroll(page)) {
                Box(
                    (if (ownLongClick)
                            Modifier.combinedClickable(onLongClick = { longClicks++ }, onClick = click)
                        else Modifier.clickable(onClick = click))
                        .anchor(anchor)
                        .size(100.dp, 48.dp)
                ) {
                    Text("Open")
                }
                Box(Modifier.size(100.dp, 2000.dp))
            }
            PopupBase(
                open.value,
                anchor,
                onDismissRequest = { open.value = false },
                properties =
                    OverlayProperties(modal = modal, consumeOutsideTaps = true, paneKind = kind),
            ) {
                Column(Modifier.size(200.dp, menuHeight.dp).verticalScroll(scroll)) {
                    repeat(items) { i ->
                        Box(
                            Modifier.size(200.dp, 50.dp).clickable {
                                picked += i
                                open.value = false
                            }
                        ) {
                            Text("Item $i")
                        }
                    }
                }
            }
        }

    private var downTime = 0L

    private fun HeadlessApp.touch(action: Int, x: Float, y: Float) {
        if (action == MotionEvent.ACTION_DOWN) downTime = SystemClock.uptimeMillis()
        val event =
            MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        host.dispatchTouchEvent(event)
        event.recycle()
        ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
    }

    private fun HeadlessApp.hold(ms: Long) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)
        frame(16L)
    }

    private fun HeadlessApp.middle(text: String): Float = find(text).let { (it.top + it.bottom) / 2 }

    @Test
    fun aHoldOpensTheMenuAndTheSameFingerPicks() {
        for (modal in listOf(false, true)) {
            picked.clear()
            opened = 0
            app(modal).use { app ->
                app.settle()
                app.touch(MotionEvent.ACTION_DOWN, 50f, 24f)
                app.hold(100)
                assertFalse(open.value, "a tap's length is not a hold")
                app.hold(200)
                assertTrue(open.value, "the hold opens it under the finger")
                app.settle()

                app.touch(MotionEvent.ACTION_MOVE, 60f, app.middle("Item 1"))
                app.touch(MotionEvent.ACTION_MOVE, 60f, app.middle("Item 2"))
                assertEquals(0, page.value, "the page below stays")
                app.touch(MotionEvent.ACTION_UP, 60f, app.middle("Item 2"))
                app.settle()
                assertEquals(listOf(2), picked.toList())
                assertEquals(1, opened, "the release is not another click")
                assertFalse(open.value)
            }
        }
    }

    @Test
    fun lettingGoWithoutSlidingOrBesideTheMenuLeavesItOpen() {
        app().use { app ->
            app.settle()
            app.touch(MotionEvent.ACTION_DOWN, 50f, 24f)
            app.hold(300)
            app.settle()
            app.touch(MotionEvent.ACTION_UP, 50f, 24f)
            app.settle()
            assertTrue(open.value)
            assertEquals(1, opened)
            open.value = false
            app.settle()

            app.touch(MotionEvent.ACTION_DOWN, 50f, 24f)
            app.hold(300)
            app.settle()
            app.touch(MotionEvent.ACTION_MOVE, 60f, app.middle("Item 1"))
            app.touch(MotionEvent.ACTION_MOVE, 380f, 700f)
            app.touch(MotionEvent.ACTION_UP, 380f, 700f)
            app.settle()
            assertTrue(open.value)
            assertTrue(picked.isEmpty())
        }
    }

    @Test
    fun anOpenMenuIsPickedFromBySliding() {
        app().use { app ->
            open.value = true
            app.settle()
            app.touch(MotionEvent.ACTION_DOWN, 60f, app.middle("Item 0"))
            app.touch(MotionEvent.ACTION_MOVE, 60f, app.middle("Item 1"))
            app.touch(MotionEvent.ACTION_MOVE, 60f, app.middle("Item 3"))
            app.touch(MotionEvent.ACTION_UP, 60f, app.middle("Item 3"))
            app.settle()
            assertEquals(listOf(3), picked.toList())
        }
    }

    @Test
    fun aMenuWithMoreThanFitsScrollsInstead() {
        app(items = 20, menuHeight = 300).use { app ->
            open.value = true
            app.settle()
            app.drag(60f, 300f, 60f, 120f)
            app.settle()
            assertTrue(scroll.value > 100)
            assertTrue(picked.isEmpty())
        }
    }

    @Test
    fun onlyAMenuOpensOnAHoldAndALongClickOfItsOwnWins() {
        app(kind = PaneKind.Popup).use { app ->
            app.settle()
            app.touch(MotionEvent.ACTION_DOWN, 50f, 24f)
            app.hold(300)
            assertFalse(open.value)
            app.touch(MotionEvent.ACTION_CANCEL, 50f, 24f)
        }
        app(ownLongClick = true).use { app ->
            app.settle()
            app.touch(MotionEvent.ACTION_DOWN, 50f, 24f)
            app.hold(300)
            assertFalse(open.value)
            app.hold(400)
            assertEquals(1, longClicks)
            app.touch(MotionEvent.ACTION_CANCEL, 50f, 24f)
        }
    }

    @Test
    fun aDragFromTheButtonStillScrollsThePage() {
        app().use { app ->
            app.settle()
            app.drag(50f, 40f, 50f, -200f)
            app.hold(400)
            assertFalse(open.value)
            assertTrue(page.value > 100)
        }
    }

    @Test
    fun aDragOnAPopupDoesNotScrollWhatIsBeneathIt() {
        app(kind = PaneKind.Popup).use { app ->
            open.value = true
            app.settle()
            app.drag(60f, 300f, 60f, 120f)
            app.settle()
            assertEquals(0, page.value)
            assertTrue(picked.isEmpty())

            app.drag(380f, 700f, 380f, 400f) // beside it the page is free
            app.settle()
            assertTrue(page.value > 100)
        }
    }
}
