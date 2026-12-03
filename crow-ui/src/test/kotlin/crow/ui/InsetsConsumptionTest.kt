package crow.ui

import crow.ui.test.headless
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Each window inset is padded once down a branch of the tree: an inset padding leaves out what its
 * ancestors and the earlier modifiers on its own node already padded by. From the first real app:
 * `safeDrawingPadding().imePadding()` counted the keyboard twice, and the list between a header and
 * a composer got no height at all once the keyboard opened.
 */
@RunWith(RobolectricTestRunner::class)
class InsetsConsumptionTest {

    @Test
    fun theKeyboardIsPaddedOnceWhenSafeDrawingAlreadyIncludesIt() {
        headless(widthDp = 400, heightDp = 800, density = 2f) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                    Box(Modifier.fillMaxWidth().height(60.dp).contentDescription("Header"))
                    Box(Modifier.fillMaxWidth().weight(1f).contentDescription("List"))
                    Box(Modifier.fillMaxWidth().height(60.dp).contentDescription("Composer"))
                }
            }
            .use { app ->
                app.windowInsets(statusBars = 24.dp, navigationBars = 24.dp, ime = 300.dp)
                app.settle()
                assertEquals(800f - 300f, app.find("Composer").bottom, 0.5f)
                // 800 - 24 (status) - 300 (keyboard) - 2 × 60.
                assertEquals(356f, app.find("List").height, 0.5f)

                app.windowInsets(statusBars = 24.dp, navigationBars = 24.dp)
                app.settle()
                assertEquals(800f - 24f, app.find("Composer").bottom, 0.5f)
            }
    }

    @Test
    fun aDescendantPadsOnlyWhatItsAncestorsLeft() {
        headless(widthDp = 400, heightDp = 800, density = 2f) {
                Box(Modifier.fillMaxSize().navigationBarsPadding()) {
                    Box(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                        Box(Modifier.fillMaxSize().contentDescription("Inner"))
                    }
                }
            }
            .use { app ->
                app.windowInsets(statusBars = 24.dp, navigationBars = 24.dp)
                app.settle()
                val closed = app.find("Inner")
                // The status bar once (the ancestor didn't pad it), the navigation bar once.
                assertEquals(24f, closed.top, 0.5f)
                assertEquals(800f - 24f, closed.bottom, 0.5f)

                // The keyboard is taller than the navigation bar the ancestor already pads by: the
                // descendant adds only the difference.
                app.windowInsets(statusBars = 24.dp, navigationBars = 24.dp, ime = 300.dp)
                app.settle()
                assertEquals(800f - 300f, app.find("Inner").bottom, 0.5f)
            }
    }

    @Test
    fun siblingsEachPadByTheInsets() {
        headless(widthDp = 400, heightDp = 800, density = 2f) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().navigationBarsPadding()) {
                        Box(Modifier.fillMaxSize().contentDescription("First"))
                    }
                    Box(Modifier.fillMaxSize().navigationBarsPadding()) {
                        Box(Modifier.fillMaxSize().contentDescription("Second"))
                    }
                }
            }
            .use { app ->
                app.windowInsets(navigationBars = 24.dp)
                app.settle()
                assertEquals(800f - 24f, app.find("First").bottom, 0.5f)
                assertEquals(800f - 24f, app.find("Second").bottom, 0.5f)
            }
    }
}
