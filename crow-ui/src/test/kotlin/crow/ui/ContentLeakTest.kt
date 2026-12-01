@file:OptIn(crow.signals.SignalInspection::class)

package crow.ui

import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Leak checks for content that mounts and unmounts as state changes: what a disposed branch or page
 * read must lose its subscription, while mounted and after the screen goes away.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContentLeakTest {

    @Test
    fun animatedContentDisposesReplacedContent() {
        var target by signal(0)
        val label = signal("x")
        headless(widthDp = 300, heightDp = 300, density = 1f) {
                AnimatedContent(target) { value ->
                    Box(Modifier.size(100.dp, 50.dp)) { Text("$value ${label.value}") }
                }
            }
            .use { app ->
                app.settle()
                repeat(20) {
                    target = it + 1
                    app.frame(dtMillis = 16L) // switch mid-animation too
                }
                app.settle()
                assertEquals(
                    1,
                    subscriberCount(label),
                    "only the shown content may still read the label",
                )
            }
        assertEquals(0, subscriberCount(label))
    }

    @Test
    fun pagerDisposesPagesItScrollsAwayFrom() {
        val label = signal("x")
        val state = PagerState(initialPage = 0, pageCount = 50)
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                HorizontalPager(
                    state = state,
                    modifier = Modifier.size(300.dp, 200.dp),
                    beyondViewportPageCount = 1,
                ) { page ->
                    Box(Modifier.fillMaxSize()) { Text("$page ${label.value}") }
                }
            }
            .use { app ->
                app.settle()
                for (page in 1 until 50) {
                    state.scrollToPage(page)
                    app.frame(dtMillis = 16L)
                }
                app.settle()
                val live = subscriberCount(label)
                assertTrue(live in 1..3, "the current page and its neighbours only, got $live")
            }
        assertEquals(0, subscriberCount(label))
    }
}
