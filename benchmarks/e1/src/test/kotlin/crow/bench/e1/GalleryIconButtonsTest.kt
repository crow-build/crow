package crow.bench.e1

import crow.material3.MaterialTheme
import crow.ui.node.LNode
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GalleryIconButtonsTest {
    @Test
    fun iconButtonsGalleryHandlesClicksTogglesAndDisabled() {
        headless(widthDp = 411, heightDp = 891, density = 2.625f) {
                MaterialTheme { IconButtonsGallery() }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Toggles (last: None)"), app.dump())

                app.tap("Filled icon button")
                app.settle()
                assertNotNull(app.findOrNull("Toggles (last: Filled)"), app.dump())

                // Initially 2 of the 4 toggles are checked (filledOn and outlinedOn).
                assertEquals(
                    2,
                    app.findAll { it.role == LNode.ROLE_CHECKBOX && it.checked == LNode.CHECKED }
                        .size,
                )
                app.tap("Favorite toggle")
                app.settle()
                assertEquals(
                    3,
                    app.findAll { it.role == LNode.ROLE_CHECKBOX && it.checked == LNode.CHECKED }
                        .size,
                )

                app.tap("Disabled filled")
                app.settle()
                assertNotNull(app.findOrNull("Toggles (last: Filled)"), app.dump())
            }
    }
}
