package crow.bench.e1

import crow.ui.test.headless
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Drives the file-routes demo, whose screens and table are generated from src/main/routes: tabs
 * with their own histories, a typed link opening in the tab showing, a query updated in place, a
 * sheet over the tab bar closed by back, a page covering the tabs, a catch-all and not-found.
 */
@RunWith(RobolectricTestRunner::class)
class FileRoutesDemoTest {
    private fun demo(block: (crow.ui.test.HeadlessApp) -> Unit) {
        headless(widthDp = 411, heightDp = 891, density = 2.625f) { FileRoutesDemo(onBack = {}) }
            .use { app ->
                app.settle()
                block(app)
            }
    }

    private fun crow.ui.test.HeadlessApp.go(text: String) {
        tap(text)
        settle()
    }

    private fun crow.ui.test.HeadlessApp.sees(text: String) =
        assertNotNull(findOrNull(text), "expected \"$text\"\n${dump()}")

    private fun crow.ui.test.HeadlessApp.doesntSee(text: String) =
        assertNull(findOrNull(text), "didn't expect \"$text\"\n${dump()}")

    /** Writes PNGs of the demo to build/headless/routes-*.png, for looking at (not compared). */
    @Test
    fun rendersTheTabsAUserAndTheSheet() = demo { app ->
        val out = java.io.File(System.getProperty("user.dir"), "build/headless").apply { mkdirs() }
        app.png(java.io.File(out, "routes-home.png"))
        // Links are announced as links (TalkBack reads the role description).
        val dump = app.dump()
        assertTrue(
            Regex("role=link\\n\\s+Text [^\\n]*\"Ada's profile\"").containsMatchIn(dump),
            dump,
        )
        app.go("Ada's profile")
        app.png(java.io.File(out, "routes-user.png"))
        app.back()
        app.settle()
        app.go("Write a post")
        app.png(java.io.File(out, "routes-sheet.png"))
        app.sees("New post")
    }

    @Test
    fun tabsKeepTheirHistoriesAndLinksOpenInTheTabShowing() = demo { app ->
        app.sees("Welcome")
        app.go("Ada's profile")
        app.sees("User 1")
        app.sees("Showing posts")
        app.sees("Home") // the tab bar stays: the user page opened in the home tab
        app.go("Search")
        app.sees("Find people")
        app.go("Home")
        app.sees("User 1") // the home tab kept its history
        app.back()
        app.settle()
        app.sees("Welcome")
    }

    // SCREEN-SCOPE: a page's Screen holder lives as long as the page stays open, across tab
    // switches and pages pushed over it; reopening the page starts a new one.
    @Test
    fun aUserPageKeepsItsScreenHolderWhileItStaysOpen() = demo { app ->
        app.go("Ada's profile")
        app.go("Follow")
        app.sees("Following")
        app.go("Search")
        app.go("Home")
        app.sees("Following") // the tab kept the page and its holder
        app.go("All posts by 1")
        app.sees("Posts by 1")
        app.back()
        app.settle()
        app.sees("Following")
        app.back()
        app.settle()
        app.go("Ada's profile")
        app.sees("Follow") // a new page: a new holder
        app.doesntSee("Following")
    }

    @Test
    fun queriesUpdateTheScreenInPlace() = demo { app ->
        app.go("Search")
        app.sees("Nothing searched yet")
        app.go("Search for crow")
        app.sees("Results for crow, relevant first")
        app.go("Newest first")
        app.sees("Results for crow, newest first")
        app.sees("URL: /search?q=crow&sort=newest")
        app.go("Home")
        app.go("What Linus liked")
        app.sees("User 2")
        app.sees("Showing likes")
        app.go("All posts by 2")
        app.sees("Posts by 2")
    }

    @Test
    fun theSheetCoversTheTabBarAndBackClosesIt() = demo { app ->
        app.go("Write a post")
        app.sees("New post")
        app.back()
        app.settle()
        app.doesntSee("New post")
        app.sees("Welcome")
        app.go("Write a post")
        app.go("Discard")
        app.doesntSee("New post")
    }

    @Test
    fun pagesOutsideTheTabsCoverThemAndCatchAllsAndNotFoundWork() = demo { app ->
        app.go("Profile")
        app.go("Open settings")
        app.sees("A page outside the tabs covers them.")
        app.doesntSee("Search") // the tab bar is covered
        app.back()
        app.settle()
        app.go("Home")
        app.go("Read the routing guide")
        app.sees("guide › routing")
        app.back()
        app.settle()
        app.go("A broken link")
        app.sees("Nothing lives at /nowhere")
    }
}
