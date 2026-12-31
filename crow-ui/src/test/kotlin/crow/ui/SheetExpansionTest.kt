package crow.ui

import crow.ui.test.headless
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** How expanded a sheet says it is at rest: what a glass sheet turns solid with. */
@RunWith(RobolectricTestRunner::class)
class SheetExpansionTest {

    private fun expansionAtRest(detents: List<SheetDetent>, at: SheetDetent): Float {
        val state = SheetState(detents = detents)
        headless(widthDp = 400, heightDp = 800, density = 1f) {
                SheetBase(state, onDismissRequest = { state.hide() }) { Text("content") }
            }
            .use { app ->
                app.settle()
                state.show(at)
                app.settle()
                assertEquals(at, state.current)
                return state.expansion
            }
    }

    @Test
    fun aSheetThatOnlyOpensInFullIsFullyExpanded() {
        assertEquals(1f, expansionAtRest(listOf(SheetDetent.Large), SheetDetent.Large))
    }

    @Test
    fun aSheetThatOnlyOpensHalfwayIsNotExpanded() {
        assertEquals(0f, expansionAtRest(listOf(SheetDetent.Medium), SheetDetent.Medium))
    }

    @Test
    fun aSheetWithTwoDetentsGoesFromNoneToAll() {
        val both = listOf(SheetDetent.Medium, SheetDetent.Large)
        assertEquals(0f, expansionAtRest(both, SheetDetent.Medium))
        assertEquals(1f, expansionAtRest(both, SheetDetent.Large))
    }
}
