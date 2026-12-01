package crow.bench.e1

import crow.material3.MaterialTheme
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.VerticalScroll
import crow.ui.fillMaxSize
import crow.ui.test.headless
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless smoke test for [NavigationSuiteGallery] (AGENTS.md: every gallery demo that opens a
 * sheet/drawer/dialog must be exercised end-to-end).
 */
@RunWith(RobolectricTestRunner::class)
class GalleryNavigationSuiteTest {
    @Test
    fun opensNavigationSuiteGalleryExercisesRailDrawerAndSuiteModes() {
        headless(widthDp = 411, heightDp = 891, density = 2.625f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        VerticalScroll(Modifier.fillMaxSize()) {
                            NavigationSuiteGallery()
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("NavigationRail"), app.dump())
                assertNotNull(app.findOrNull("Open modal drawer"), app.dump())
                assertNull(app.findOrNull("Close drawer"))

                // Tap a rail item.
                app.tap("Starred")
                app.settle()
                assertNotNull(app.findOrNull("Selected: Starred"))

                // Open the modal navigation drawer, select Drafts, and verify it closes.
                app.tap("Open modal drawer")
                app.settle()
                assertNotNull(app.findOrNull("Close drawer"), app.dump())
                assertNotNull(app.findOrNull("Drafts"))

                app.tap("Drafts")
                app.settle()
                assertNull(app.findOrNull("Close drawer"))
                assertNotNull(app.findOrNull("Selected Drafts"))

                // Re-open the modal drawer and dismiss via Back.
                app.tap("Open modal drawer")
                app.settle()
                assertNotNull(app.findOrNull("Close drawer"))
                app.back()
                app.settle()
                assertNull(app.findOrNull("Close drawer"))

                // Switch adaptive suite preview modes (Rail, Drawer, Bar).
                app.tap("Rail")
                app.settle()
                assertNotNull(app.findOrNull("Chrome: NavigationRail (600–839 dp)"))

                app.tap("Bar")
                app.settle()
                assertNotNull(app.findOrNull("Chrome: NavigationBar (<600 dp)"))
            }
    }
}
