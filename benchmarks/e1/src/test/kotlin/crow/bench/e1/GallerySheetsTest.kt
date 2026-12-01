package crow.bench.e1

import crow.material3.MaterialTheme
import crow.ui.test.headless
import kotlin.test.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Opens what the gallery sections open: an agent's section once crashed only when its sheet opened
 * (a list that wasn't given a bounded height), which the components' own tests can't see.
 */
@RunWith(RobolectricTestRunner::class)
class GallerySheetsTest {
    @Test
    fun theBottomSheetsSectionOpensBothSheets() {
        headless(widthDp = 411, heightDp = 891, density = 2.625f) {
                MaterialTheme { BottomSheetsGallery() }
            }
            .use { app ->
                app.settle()
                app.tap("Modal sheet")
                app.settle()
                assertNotNull(app.findOrNull("Share with"), app.dump())
                app.back()
                app.settle()
                app.tap("Full sheet")
                app.settle()
                assertNotNull(app.findOrNull("Drag handle") ?: app.findOrNull("Done"), app.dump())
            }
    }
}
