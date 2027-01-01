package crow.ui

import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertTrue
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

    @Test
    fun whatHangsBelowTheWindowIsTheWayToTheHighestDetent() {
        val state = SheetState(listOf(SheetDetent.Medium, SheetDetent.Large))
        headless(widthDp = 400, heightDp = 800, density = 1f) {
                SheetBase(state, onDismissRequest = { state.hide() }) { Text("content") }
            }
            .use { app ->
                state.show(SheetDetent.Large)
                app.settle()
                assertEquals(0f, state.overhang)
                val top = state.drag.offset

                state.show(SheetDetent.Medium)
                app.settle()
                val medium = state.drag.offset
                assertEquals(medium - top, state.overhang, 0.5f)

                // On its way out it leaves as it is, instead of shrinking to nothing.
                state.hide()
                repeat(6) { app.frame(16L) }
                assertTrue(state.drag.offset > medium + 20f, "leaving")
                assertEquals(medium - top, state.overhang, 0.5f)
            }
    }
}
