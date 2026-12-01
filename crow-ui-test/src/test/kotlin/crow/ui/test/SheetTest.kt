package crow.ui.test

import crow.runtime.For
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.SheetBase
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.Text
import crow.ui.VerticalScroll
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Sheets on a real host: detents, drags, flings, a list inside, back and taps outside. */
@RunWith(RobolectricTestRunner::class)
class SheetTest {
    private fun assertNear(expected: Float, actual: Float, what: String, tolerance: Float = 2f) =
        assertTrue(
            abs(expected - actual) <= tolerance,
            "$what: expected $expected dp, got $actual dp",
        )

    @Test
    fun aSheetOpensAtItsLowestDetentDragsUpToTheNextAndDragsAwayToHide() {
        val sheet = SheetState()
        headless(widthDp = 400, heightDp = 800) {
                Box(Modifier.fillMaxSize()) { Text("Screen") }
                SheetBase(
                    sheet,
                    onDismissRequest = { sheet.hide() },
                    modifier = Modifier.background(0xFFFFFFFF.toInt()),
                ) {
                    Text("Sheet body")
                }
            }
            .use { app ->
                app.settle()
                assertNull(app.findOrNull("Sheet body"))
                sheet.show()
                app.settle()
                assertNear(400f, app.find("Sheet body").top, "half the window (Medium)")
                assertEquals(SheetDetent.Medium, sheet.current)

                app.drag(200f, 500f, 200f, 150f)
                app.settle()
                assertEquals(SheetDetent.Large, sheet.current)
                assertTrue(app.find("Sheet body").top < 40f, "near the top (Large)")

                app.drag(200f, 100f, 200f, 790f)
                app.settle()
                assertFalse(sheet.isVisible)
                assertNull(app.findOrNull("Sheet body"), "dragged away: unmounted")
            }
    }

    @Test
    fun aTapOutsideAsksToCloseAndANonDismissibleSheetStays() {
        val sheet = SheetState()
        val fixed = SheetState(detents = listOf(SheetDetent.Medium), dismissible = false)
        headless(widthDp = 400, heightDp = 800) {
                Box(Modifier.fillMaxSize())
                SheetBase(sheet, onDismissRequest = { sheet.hide() }) { Text("Closable") }
                SheetBase(fixed, onDismissRequest = { fixed.hide() }) { Text("Fixed") }
            }
            .use { app ->
                app.settle()
                sheet.show()
                app.settle()
                app.tap(200f, 100f)
                app.settle()
                assertFalse(sheet.isVisible)
                fixed.show()
                app.settle()
                app.tap(200f, 100f)
                app.drag(200f, 450f, 200f, 790f)
                app.settle()
                assertTrue(fixed.isVisible, "not dismissible: it settles back")
                assertEquals(SheetDetent.Medium, fixed.current)
            }
    }

    @Test
    fun aListInsideScrollsAndWhenAtItsTopHandsTheDragToTheSheet() {
        val sheet = SheetState(detents = listOf(SheetDetent.Large))
        var tapped = 0
        headless(widthDp = 400, heightDp = 800) {
                Box(Modifier.fillMaxSize())
                SheetBase(sheet, onDismissRequest = { sheet.hide() }) {
                    VerticalScroll(Modifier.fillMaxSize()) {
                        Column {
                            For((0 until 40).toList()) { i ->
                                Text(
                                    "Row $i",
                                    modifier =
                                        Modifier.fillMaxWidth().height(48.dp).clickable { tapped++ },
                                )
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                sheet.show()
                app.settle()
                val top = app.find("Row 0").top
                // Up: the list scrolls (the sheet is already at its top).
                app.drag(200f, 600f, 200f, 300f)
                app.settle()
                assertTrue(app.find("Row 0").top < top - 100f, "the list scrolled")
                assertEquals(SheetDetent.Large, sheet.current)
                // Back down past the list's top: the rest drags the sheet down, and a second drag
                // starting inside the lowered sheet finishes hiding it.
                app.drag(200f, 200f, 200f, 790f)
                app.drag(200f, 400f, 200f, 790f)
                app.settle()
                assertFalse(sheet.isVisible, "the list handed its leftover drag to the sheet")
                assertEquals(0, tapped, "drags aren't taps")
            }
    }

    @Test
    fun backClosesTheSheet() {
        val sheet = SheetState()
        headless(widthDp = 400, heightDp = 800) {
                Box(Modifier.fillMaxSize())
                SheetBase(sheet, onDismissRequest = { sheet.hide() }) { Text("Back closes me") }
            }
            .use { app ->
                app.settle()
                sheet.show()
                app.settle()
                assertTrue(app.back())
                app.settle()
                assertFalse(sheet.isVisible)
            }
    }
}
