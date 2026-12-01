package crow.bench.e1

import crow.material3.MaterialTheme
import crow.ui.test.headless
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Opens both tooltips in [TooltipsGallery] headlessly so any layout or overlay wiring error in the
 * gallery section fails in unit tests.
 */
@RunWith(RobolectricTestRunner::class)
class GalleryTooltipsTest {
    @Test
    fun theTooltipsSectionOpensPlainAndRichTooltips() {
        headless(widthDp = 411, heightDp = 891, density = 2.625f) {
                MaterialTheme { TooltipsGallery() }
            }
            .use { app ->
                app.settle()

                app.tap("Plain tooltip")
                app.settle()
                assertNotNull(app.findOrNull("Add to favorites"), app.dump())

                app.tap("Rich tooltip")
                app.settle()
                assertNull(app.findOrNull("Add to favorites"), app.dump())
                assertNotNull(app.findOrNull("Permissions"), app.dump())
                assertNotNull(
                    app.findOrNull("Choose who can view, comment on, or edit this document."),
                    app.dump(),
                )
                assertNotNull(app.findOrNull("Learn more"), app.dump())

                app.tap("Learn more")
                app.settle()
                assertNull(
                    app.findOrNull("Choose who can view, comment on, or edit this document."),
                    app.dump(),
                )
                assertNotNull(app.findOrNull("Opened permissions help"), app.dump())
            }
    }
}
