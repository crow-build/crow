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
}
