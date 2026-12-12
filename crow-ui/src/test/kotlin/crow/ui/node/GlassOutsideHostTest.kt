package crow.ui.node

import crow.ui.Box
import crow.ui.GlassStyle
import crow.ui.HorizontalPager
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.PagerState
import crow.ui.RectangleShape
import crow.ui.RoundedCornerShape
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.height
import crow.ui.offset
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Glass placed wholly outside its host sleeps: a pager's neighbouring pages stay placed beside the
 * current one, and their glass used to record, blur and render its layers on every frame of
 * scrolling on the current page (six extra blurred layers per frame in Raven's chat on a
 * Snapdragon 695).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlassOutsideHostTest {

    private val style = GlassStyle(blur = 12.dp)

    private fun surfacesIn(node: LNode, out: MutableList<GlassSurface> = ArrayList()):
        List<GlassSurface> {
        node.glassSurface?.let { out += it }
        for (i in 0 until node.childCount) surfacesIn(node.child(i), out)
        return out
    }

    private fun prepareAll(surfaces: List<GlassSurface>): List<Boolean> =
        surfaces.map {
            it.prepare(1f / 60f, 0f)
            it.isActive
        }

    @Test
    fun aClippedSurfaceSleepsAndWakesAsSoonAsOnePixelIsVisible() {
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(Modifier.size(100.dp)) {
                    Box(Modifier.offset { Offset(0f, 60f) }.size(40.dp).glass(style, RectangleShape))
                }
            }
            .use { app ->
                app.settle()
                val surface = surfacesIn(app.root).single()
                val parent = checkNotNull(surface.node.parent)
                for (bottom in listOf(0, 40, 39, 100, 0)) {
                    parent.setLayerClip(0, 0, 0, bottom)
                    surface.prepare(1f / 60f, 0f)
                    assertEquals(bottom < 40, surface.isActive, "bottom clip $bottom")
                }
            }
    }

    @Test
    fun onlyGlassReachingIntoTheHostIsActive() {
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                Box(Modifier.fillMaxSize()) {
                    // Inside.
                    Box(Modifier.size(40.dp).glass(style, RoundedCornerShape(20.dp)))
                    // One pixel inside the right edge.
                    Box(
                        Modifier.offset { Offset(299f, 0f) }
                            .size(40.dp)
                            .glass(style, RoundedCornerShape(20.dp))
                    )
                    // A full-width bar starting exactly at the right edge: a neighbouring page's.
                    Box(
                        Modifier.offset { Offset(300f, 0f) }
                            .fillMaxWidth()
                            .height(30.dp)
                            .glass(style, RectangleShape)
                    )
                    // Past the left edge and below the bottom.
                    Box(
                        Modifier.offset { Offset(-40f, 50f) }
                            .size(40.dp)
                            .glass(style, RoundedCornerShape(20.dp))
                    )
                    Box(
                        Modifier.offset { Offset(10f, 200f) }
                            .size(40.dp)
                            .glass(style, RoundedCornerShape(20.dp))
                    )
                }
            }
            .use { app ->
                app.settle()
                val surfaces = surfacesIn(app.root)
                assertEquals(5, surfaces.size)
                assertEquals(listOf(true, true, false, false, false), prepareAll(surfaces))
                surfaces.forEach { s ->
                    if (!s.isActive) assertFalse(s.render(generation = 1L), "asleep: no recording")
                }
            }
    }

    @Test
    fun aPagersNeighbouringPagesSleepUntilTheyComeIntoView() {
        val state = PagerState(initialPage = 1, pageCount = 3)
        headless(widthDp = 300, heightDp = 200, density = 1f) {
                HorizontalPager(
                    state = state,
                    modifier = Modifier.size(300.dp, 200.dp),
                    beyondViewportPageCount = 1,
                ) { _ ->
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxWidth().height(30.dp).glass(style, RectangleShape))
                    }
                }
            }
            .use { app ->
                app.settle()
                val surfaces = surfacesIn(app.root)
                assertEquals(3, surfaces.size, "the current page and both neighbours are placed")
                assertEquals(1, prepareAll(surfaces).count { it }, "only the current page's glass")

                // Halfway to the next page, both pages on screen are awake.
                state.scrollToPage(1, pageOffsetFraction = 0.5f)
                app.frame(dtMillis = 16L)
                assertEquals(2, prepareAll(surfacesIn(app.root)).count { it })

                state.scrollToPage(2)
                app.settle()
                val after = surfacesIn(app.root)
                assertTrue(after.isNotEmpty())
                assertEquals(1, prepareAll(after).count { it }, "the page scrolled away sleeps")
            }
    }
}
