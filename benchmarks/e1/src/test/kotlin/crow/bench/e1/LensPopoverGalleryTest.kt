package crow.bench.e1

import crow.lens.LensTheme
import crow.lens.ToasterState
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.fillMaxSize
import crow.ui.test.headless
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Opens the popover in [LensToastsSection] headlessly (AGENTS.md: every gallery demo that opens an
 * overlay is exercised end-to-end).
 */
@RunWith(RobolectricTestRunner::class)
class LensPopoverGalleryTest {
    @Test
    fun theLensToastsSectionOpensAndDismissesItsPopover() {
        val toaster = ToasterState()
        headless(widthDp = 411, heightDp = 891, density = 2.625f) {
                LensTheme {
                    Box(Modifier.fillMaxSize()) {
                        LensToastsSection(toaster = toaster, onStatus = {})
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNull(app.findOrNull("Glass Popover"))

                app.tap("Popover")
                app.settle()
                assertNotNull(app.findOrNull("Glass Popover"), app.dump())

                app.tap("Close")
                app.settle()
                assertNull(app.findOrNull("Glass Popover"))

                app.tap("Popover")
                app.settle()
                assertNotNull(app.findOrNull("Glass Popover"), app.dump())
                app.back()
                app.settle()
                assertNull(app.findOrNull("Glass Popover"))
            }
    }
}
