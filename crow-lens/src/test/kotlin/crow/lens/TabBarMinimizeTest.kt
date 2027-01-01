package crow.lens

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Home
import crow.symbols.rounded.LibraryMusic
import crow.ui.Box
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A [TabBar] that draws in to a circle while the content is read. */
@RunWith(RobolectricTestRunner::class)
class TabBarMinimizeTest {
    private val items =
        listOf(
            TabItem("Home", Symbols.Rounded.Home),
            TabItem("Library", Symbols.Rounded.LibraryMusic),
        )
    private var tab by signal(0)
    private var rowTaps = 0

    private fun shell() =
        headless(widthDp = 400, heightDp = 800, density = 1f) {
            LensTheme {
                LensScaffold(
                    bottomBar = { TabBar(items, tab, { tab = it }, minimizeOnScroll = true) }
                ) { padding ->
                    LazyColumn((0 until 100).toList(), contentPadding = padding) { i ->
                        Box(Modifier.fillMaxWidth().height(60.dp).clickable { rowTaps++ }) {
                            Text("Row $i")
                        }
                    }
                }
            }
        }

    private fun HeadlessApp.scroll(dy: Float) {
        drag(200f, 400f, 200f, 400f + dy)
        settle()
    }

    /** The circle a minimized bar is, or null while the bar is open. */
    private fun HeadlessApp.circle() = findAll { it.contentDescription == "Home" }.singleOrNull()

    @Test
    fun readingOnMinimizesTheBarAndGoingBackOpensIt() {
        shell().use { app ->
            app.settle()
            assertNull(app.circle())

            app.scroll(-20f) // past the touch slop, so the list does move
            assertNull(app.circle(), "a tremble is not reading")

            app.scroll(-300f)
            val circle = assertNotNull(app.circle(), "only the circle is left")
            assertEquals(48f, circle.right - circle.left, 1f)
            assertEquals(16f, circle.left, 1f)

            app.scroll(120f)
            assertNull(app.circle(), "on the way back it is whole again")
        }
    }

    @Test
    fun theCircleOpensTheBarAndTheRoomBesideItIsTheContents() {
        shell().use { app ->
            app.settle()
            app.scroll(-300f)
            val circle = assertNotNull(app.circle())
            val y = (circle.top + circle.bottom) / 2
            app.tap(300f, y) // where the Library tab was
            app.settle()
            assertEquals(1, rowTaps, "the row under it gets the tap")
            assertEquals(0, tab)
            assertNotNull(app.circle())

            app.tap(circle.left + 24f, y)
            app.settle()
            assertNull(app.circle(), "a tap on the circle opens the bar")
            assertEquals(0, tab)
            assertEquals(1, rowTaps)

            app.scroll(-200f)
            assertNotNull(app.circle(), "and reading on minimizes it again")
        }
    }
}
