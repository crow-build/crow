package crow.lens

import crow.symbols.Symbols
import crow.symbols.rounded.Home
import crow.symbols.rounded.LibraryMusic
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.padding
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A [TabBar] in [LensScaffold]'s bottom bar floats clear of the navigation bar on an edge-to-edge
 * phone with no padding from the app (the first real Lens app's tab bar sat on the gesture pill).
 */
@RunWith(RobolectricTestRunner::class)
class TabBarInsetsTest {
    private val items =
        listOf(
            TabItem("Home", Symbols.Rounded.Home),
            TabItem("Library", Symbols.Rounded.LibraryMusic),
        )

    private fun shell(navigationBarInsets: Boolean = true) =
        headless(widthDp = 400, heightDp = 800) {
            LensTheme {
                LensScaffold(
                    bottomBar = {
                        TabBar(items, 0, onSelect = {}, navigationBarInsets = navigationBarInsets)
                    }
                ) { padding ->
                    Box(Modifier.fillMaxSize().padding(padding)) {
                        Box(Modifier.fillMaxSize().contentDescription("Content"))
                    }
                }
            }
        }

    @Test
    fun aTabBarFloatsAboveTheNavigationBarAndTheContentStopsAboveIt() {
        shell().use { app ->
            app.windowInsets(statusBars = 24.dp, navigationBars = 48.dp)
            app.settle()
            val home = app.find("Home")
            val library = app.find("Library")
            assertTrue(home.bottom <= 800f - 48f - 10f, "clear of the navigation bar: $home")
            assertTrue(home.left >= 16f, "inset from the start edge: $home")
            assertTrue(library.right <= 400f - 16f, "inset from the end edge: $library")
            assertTrue(app.find("Content").bottom <= home.top, "content ends above the bar")

            // The bar follows the insets live (rotation, switching gesture/3-button navigation).
            app.windowInsets(statusBars = 24.dp, navigationBars = 16.dp)
            app.settle()
            assertEquals(32f, app.find("Home").bottom - home.bottom, 0.5f)
        }
    }

    @Test
    fun anAppThatHandlesTheInsetsItselfCanTurnThemOff() {
        shell(navigationBarInsets = false).use { app ->
            app.windowInsets(navigationBars = 48.dp)
            app.settle()
            assertTrue(app.find("Home").bottom > 800f - 48f, "drawn over the navigation bar")
        }
    }
}
