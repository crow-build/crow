package crow.lens

import crow.ui.Box
import crow.ui.Modifier
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.test.headless
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SheetInsetsTest {

    private fun contentBottom(edgeToEdge: Boolean): Float {
        val state = SheetState(detents = listOf(SheetDetent.Large))
        headless(widthDp = 400, heightDp = 800, density = 1f) {
                LensTheme {
                    Sheet(state, edgeToEdge = edgeToEdge) {
                        Box(Modifier.fillMaxSize().contentDescription("Content"))
                    }
                }
            }
            .use { app ->
                app.windowInsets(navigationBars = 48.dp)
                state.show()
                app.settle()
                return app.find("Content").bottom
            }
    }

    @Test
    fun aSheetsContentStopsAboveTheNavigationBarUnlessItIsEdgeToEdge() {
        val inset = contentBottom(edgeToEdge = false)
        val full = contentBottom(edgeToEdge = true)
        assertEquals(792f, full, 1f, "the panel floats 8 dp above the bottom")
        assertEquals(48f, full - inset, 1f)
    }

    @Test
    fun aSheetIsACenteredPanelInAWideWindow() {
        val state = SheetState(detents = listOf(SheetDetent.Large))
        headless(widthDp = 1200, heightDp = 800, density = 1f) {
                LensTheme {
                    Sheet(state) { Box(Modifier.fillMaxSize().contentDescription("Content")) }
                }
            }
            .use { app ->
                state.show()
                app.settle()
                val content = app.find("Content")
                assertEquals(624f, content.right - content.left, 1f, "640 dp less its 8 dp margins")
                assertEquals(600f, (content.left + content.right) / 2, 1f)
            }
    }

    @Test
    fun theCardIsSolidBeforeTheSheetReachesTheTop() {
        assertEquals(0f, solid(0f), "glass at its lowest detent")
        assertEquals(0.5f, solid(0.3f), 0.001f)
        assertEquals(1f, solid(0.6f), "opaque from here up, with no glass behind it to draw")
        assertEquals(1f, solid(1f))
    }
}
