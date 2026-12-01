package crow.ui.test

import crow.runtime.BackStack
import crow.runtime.NavHost
import crow.runtime.TextState
import crow.runtime.onBack
import crow.signals.Signal
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.Modifier
import crow.ui.OverlayProperties
import crow.ui.PopupBase
import crow.ui.PopupSide
import crow.ui.Text
import crow.ui.TextField
import crow.ui.VerticalScroll
import crow.ui.anchor
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.TextFieldNode
import crow.ui.node.TextNode
import crow.ui.padding
import crow.ui.size
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Overlays on a real host: dialogs and popups, modality, back, focus, dormancy and placement. */
@RunWith(RobolectricTestRunner::class)
class OverlayTest {
    @Test
    fun aDialogOpensOverTheContentAndClosesOnATapOutsideButNotOnItsOwnSurface() {
        var show by signal(false)
        var belowClicks = 0
        headless {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().height(80.dp).clickable { belowClicks++ }) {
                    Text("Below")
                }
                Box(Modifier.fillMaxWidth().height(80.dp).clickable { show = true }) {
                    Text("Open")
                }
            }
            DialogBase(show, onDismissRequest = { show = false }) {
                Box(Modifier.size(200.dp, 120.dp).background(0xFFFFFFFF.toInt())) {
                    Text("Dialog body")
                }
            }
        }
            .use { app ->
                app.tap("Open")
                app.settle()
                val body = app.find("Dialog body")
                assertNull(app.findOrNull("Below"), "content below a modal dialog is inert")
                // The surface's blank area (its bottom right) takes the tap: still open.
                app.tap(
                    body.left + 196f,
                    body.top + 116f,
                ) // the text sits at the surface's top left
                app.settle()
                assertTrue(show, "a tap on the dialog's own surface doesn't dismiss it")
                // Outside, over the button below: dismisses, and the button below never sees it.
                app.tap(20f, 40f)
                assertFalse(show)
                app.settle()
                assertNull(app.findOrNull("Dialog body"), "unmounted after its exit")
                assertEquals(0, belowClicks)
                assertNotNull(body)
                app.tap("Below")
                assertEquals(1, belowClicks, "the content is live again")
            }
    }

    @Test
    fun backClosesTheTopmostOverlayEvenOverHandlersTheScreenRegistersLater() {
        var show by signal(true)
        var lateItem by signal(false)
        var screenBacks = 0
        headless {
            Column(Modifier.fillMaxSize()) {
                Text("Screen")
                if (lateItem) {
                    Text("Late item")
                    onBack { screenBacks++ }
                }
            }
            DialogBase(show, onDismissRequest = { show = false }) { Text("Dialog") }
        }
            .use { app ->
                app.settle()
                lateItem = true // registered after the dialog opened, below it
                app.settle()
                assertTrue(app.back())
                assertFalse(show)
                assertEquals(0, screenBacks)
                app.settle()
                assertTrue(app.back())
                assertEquals(1, screenBacks, "with the dialog gone, back reaches the screen")
            }
    }

    @Test
    fun aMandatoryDialogSwallowsBackSoTheScreenBehindIsNotPopped() {
        val stack = BackStack<String>("home")
        stack.push("details")
        var show by signal(true)
        headless {
            NavHost(stack) { route ->
                Text("Screen $route")
                if (route == "details") {
                    DialogBase(
                        show,
                        onDismissRequest = { show = false },
                        properties =
                            OverlayProperties(dismissOnBack = false, dismissOnOutsideTap = false),
                    ) {
                        Text("Accept the terms")
                    }
                }
            }
        }
            .use { app ->
                app.settle()
                assertTrue(app.back(), "the modal takes back")
                app.settle()
                assertEquals(listOf("home", "details"), stack.entries.map { it.route })
                assertTrue(show)
                app.find("Accept the terms")
            }
    }

    @Test
    fun aCoveredScreensDialogHidesWithItAndComesBackWhenItIsRevealed() {
        val stack = BackStack<String>("home")
        headless {
            NavHost(stack) { route ->
                Text("Screen $route")
                if (route == "home") {
                    var open by signal(true)
                    DialogBase(open, onDismissRequest = { open = false }) { Text("Home's dialog") }
                }
            }
        }
            .use { app ->
                app.settle()
                app.find("Home's dialog")
                stack.push("details")
                app.settle()
                assertNull(
                    app.findOrNull("Home's dialog"),
                    "a covered screen's dialog never floats over the next screen",
                )
                app.find("Screen details") // and doesn't make it inert
                stack.pop()
                app.settle()
                app.find("Home's dialog")
            }
    }

    @Test
    fun reopeningMidExitTurnsTheSameOverlayAround() {
        var show by signal(true)
        var mounts = 0
        headless {
            DialogBase(show, onDismissRequest = { show = false }) {
                mounts++
                onCleanup { mounts-- }
                Text("Once")
            }
        }
            .use { app ->
                app.settle()
                show = false
                app.frames(3) // mid-exit
                show = true
                app.settle()
                assertEquals(1, mounts)
                assertEquals(1, app.findAll { (it as? TextNode)?.text == "Once" }.size)
            }
    }

    @Test
    fun focusLeavesWhatIsBelowWhenAModalOpensAndReturnsWhenItCloses() {
        val text = TextState("draft")
        var show by signal(false)
        headless {
            Column {
                TextField(text, Modifier.fillMaxWidth())
                Box(Modifier.size(100.dp, 48.dp).clickable { show = true }) { Text("Confirm") }
            }
            DialogBase(show, onDismissRequest = { show = false }) { Text("Sure?") }
        }
            .use { app ->
                app.tap("draft")
                val field = app.host.focus.focused
                assertTrue(field is TextFieldNode)
                show = true
                app.settle()
                assertNull(app.host.focus.focused, "the field below lost focus (and the keyboard)")
                app.back()
                app.settle()
                assertTrue(app.host.focus.focused === field, "focus came back to the field")
            }
    }

    @Test
    fun escapeDismissesTheTopmostOverlay() {
        var show by signal(true)
        headless {
            DialogBase(show, onDismissRequest = { show = false }) { Text("Esc me") }
        }
            .use { app ->
                app.settle()
                app.key(android.view.KeyEvent.KEYCODE_ESCAPE)
                assertFalse(show)
            }
    }

    @Test
    fun aPopupSitsBelowItsAnchorFlipsAboveNearTheBottomAndFollowsAScrollInTheSameFrame() {
        val anchor = AnchorRef()
        var open by signal(true)
        var topSpace: Signal<Int>? = null
        headless(widthDp = 400, heightDp = 800) {
                val space = signal(100)
                topSpace = space
                VerticalScroll(Modifier.fillMaxSize()) {
                    Column {
                        Box(Modifier.fillMaxWidth().height({ space.value.dp }))
                        Text("Anchor", modifier = Modifier.size(80.dp, 40.dp).anchor(anchor))
                        Box(Modifier.fillMaxWidth().height(2000.dp))
                    }
                }
                PopupBase(open, anchor, onDismissRequest = { open = false }) {
                    Text("Menu", modifier = Modifier.size(120.dp, 200.dp))
                }
            }
            .use { app ->
                app.settle()
                val a = app.find("Anchor")
                var menu = app.find("Menu")
                assertNear(a.bottom, menu.top, "below the anchor")
                assertNear(a.left, menu.left, "start-aligned")

                // Scrolling moves the anchor without a layout pass; the popup follows in the same
                // frame.
                app.drag(200f, 700f, 200f, 560f)
                val moved = app.find("Anchor")
                menu = app.find("Menu")
                assertTrue(moved.top < a.top - 20f, "the content scrolled")
                assertNear(moved.bottom, menu.top, "still attached after the scroll")

                // Near the bottom: not enough room below, so it flips above.
                topSpace!!.value = 700
                app.settle()
                val low = app.find("Anchor")
                menu = app.find("Menu")
                assertNear(low.top, menu.bottom, "flipped above the anchor")
            }
    }

    @Test
    fun aPopupWhoseAnchorScrollsOutOfSightAsksToClose() {
        val anchor = AnchorRef()
        var open by signal(true)
        headless(widthDp = 400, heightDp = 400) {
                VerticalScroll(Modifier.fillMaxSize()) {
                    Column {
                        Box(Modifier.size(80.dp, 40.dp).anchor(anchor)) { Text("Anchor") }
                        Box(Modifier.fillMaxWidth().height(2000.dp))
                    }
                }
                PopupBase(
                    open,
                    anchor,
                    onDismissRequest = { open = false },
                    side = PopupSide.Below,
                ) {
                    Box(Modifier.size(120.dp, 60.dp).padding(4.dp)) { Text("Menu") }
                }
            }
            .use { app ->
                app.settle()
                app.drag(200f, 380f, 200f, 100f)
                app.settle()
                assertFalse(open)
            }
    }

    private fun assertNear(expected: Float, actual: Float, what: String) {
        assertTrue(abs(expected - actual) < 1.5f, "$what: expected $expected dp, got $actual dp")
    }
}
