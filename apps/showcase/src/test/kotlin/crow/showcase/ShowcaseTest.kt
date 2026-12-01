package crow.showcase

import crow.showcase.model.DataSourceMode
import crow.showcase.model.ShowcaseStore
import crow.showcase.model.parseStudioDeepLink
import crow.ui.test.headless
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ShowcaseTest {

    @Test
    fun tabs3DStackGlassSkinsAndBackToExploreWorkInteractively() {
        assertEquals("3d-stack", parseStudioDeepLink("crow://showcase/3d-stack"))
        assertEquals("glass", parseStudioDeepLink("crow://showcase/glass"))

        ShowcaseStore(defaultDataMode = DataSourceMode.LocalMock).use { store ->
            headless(widthDp = 411, heightDp = 891, density = 1f) {
                    ShowcaseRoot(store = store)
                }
                .use { app ->
                    app.settle()
                    assertNotNull(app.findOrNull("Crow Showcase"))
                    assertNotNull(app.findOrNull("3D Stack & Spatial Nav"))

                    // 1. Switch to 3D Stack tab via floating Liquid Glass TabBar
                    app.tap("3D Stack")
                    app.settle()
                    assertEquals(1, store.selectedTab.peek())
                    assertNotNull(app.findOrNull("Push Card"))
                    assertNotNull(app.findOrNull("3D Cube"))
                    app.tap("Push Card")
                    app.settle()
                    app.tap("Cupertino")
                    app.settle()
                    app.tap("Depth Zoom")
                    app.settle()

                    // Pressing system Back on tab 1 returns to Explore (tab 0) instead of closing
                    // app!
                    assertTrue(app.back(), "Back from 3D Stack tab should return to Explore")
                    app.settle()
                    assertEquals(0, store.selectedTab.peek())

                    // 2. Switch to Glass & Shaders tab
                    app.tap("Glass")
                    app.settle()
                    assertEquals(2, store.selectedTab.peek())
                    assertNotNull(app.findOrNull("1-Finger Drag"))
                    assertNotNull(app.findOrNull("Drag to Merge"))
                    app.tap("Plasma")
                    app.settle()
                    app.tap("Frosted")
                    app.settle()
                    app.tap("Clear")
                    app.settle()

                    // Back from Glass returns to Explore
                    assertTrue(app.back(), "Back from Glass tab should return to Explore")
                    app.settle()
                    assertEquals(0, store.selectedTab.peek())

                    // 3. Switch to the Design & OKLCH Color tab, test accent recoloring + Material
                    // 3
                    app.tap("Design")
                    app.settle()
                    assertEquals(3, store.selectedTab.peek())
                    assertNotNull(app.findOrNull("OKLCH Studio"))
                    app.tap("Pink")
                    app.settle()
                    app.tap("Material 3")
                    app.settle()
                    assertNotNull(app.findOrNull("crow-material3"))

                    // Back from Design returns to Explore, then Back on Explore exits (returns
                    // false)
                    assertTrue(app.back(), "Back from Design tab should return to Explore")
                    app.settle()
                    assertEquals(0, store.selectedTab.peek())
                    assertFalse(app.back(), "Back on Explore root should yield to system exit")
                }
        }
    }

    @Test
    fun allDeepStudiosMountInteractAndNavigateBackCleanly() {
        val deepTargets =
            listOf(
                "parallax" to "Parallax Header",
                "carousel" to "3D Carousel & Physics",
                "gestures" to "Gestures & Live Chat",
                "overlays" to "Overlays & Spotlight",
                "data" to "Live Data & Device",
            )
        for ((target, title) in deepTargets) {
            ShowcaseStore(defaultDataMode = DataSourceMode.LocalMock).use { store ->
                headless(widthDp = 411, heightDp = 891, density = 1f) {
                        ShowcaseRoot(store = store, initialTarget = target)
                    }
                    .use { app ->
                        app.settle()
                        assertNotNull(
                            app.findOrNull(title),
                            "Studio '$target' missing title '$title'",
                        )
                        assertTrue(app.back(), "Studio '$target' should pop back to Explore")
                        app.settle()
                        assertNotNull(app.findOrNull("Crow Showcase"))
                    }
            }
        }
    }

    @Test
    fun overlaysTourStudioTriggersSheetDialogBalloonPopupAndTour() {
        ShowcaseStore(defaultDataMode = DataSourceMode.LocalMock).use { store ->
            headless(widthDp = 411, heightDp = 891, density = 1f) {
                    ShowcaseRoot(store = store, initialTarget = "overlays")
                }
                .use { app ->
                    app.settle()
                    app.tap("Open Multi-Detent Sheet")
                    app.settle()
                    assertNotNull(app.findOrNull("Draggable Multi-Detent Sheet"))
                    app.tap("Done")
                    app.settle()

                    app.tap("Open Liquid Glass Dialog")
                    app.settle()
                    assertNotNull(app.findOrNull("Liquid Glass Dialog"))
                    app.tap("Confirm")
                    app.settle()

                    app.tap("Launch Morphing Spotlight Tour")
                    app.settle()
                    assertNotNull(app.findOrNull("1. Multi-Detent Sheet"))
                }
        }
    }

    @Test
    fun exploreCardOpensParallaxStudioWithContainerTransformAndCollapsesBack() {
        ShowcaseStore(defaultDataMode = DataSourceMode.LocalMock).use { store ->
            headless(widthDp = 411, heightDp = 891, density = 1f) {
                    ShowcaseRoot(store = store)
                }
                .use { app ->
                    app.settle()
                    assertNotNull(app.findOrNull("Parallax & Collapsible Bar"))

                    app.tap("Parallax & Collapsible Bar")
                    app.frame(16L)
                    assertTrue(
                        app.hasPendingWork(),
                        "Container transform animation must be active on push",
                    )
                    app.settle()
                    assertNotNull(app.findOrNull("Parallax Header"))

                    assertTrue(
                        app.back(),
                        "Back from Parallax studio must collapse back to Explore",
                    )
                    app.frame(16L)
                    assertTrue(
                        app.hasPendingWork(),
                        "Container transform animation must be active on pop",
                    )
                    app.settle()
                    assertNotNull(app.findOrNull("Parallax & Collapsible Bar"))
                }
        }
    }

    @Test
    fun rendersShowcaseSnapshots() {
        val outDir = File("build/showcase-snapshots").apply { mkdirs() }
        for ((name, target) in
            listOf(
                "explore" to null,
                "3d-stack" to "3d-stack",
                "glass" to "glass",
                "parallax" to "parallax",
            )) {
            ShowcaseStore(defaultDataMode = DataSourceMode.LocalMock).use { store ->
                headless(widthDp = 411, heightDp = 891, density = 2f) {
                        ShowcaseRoot(store = store, initialTarget = target)
                    }
                    .use { app ->
                        app.settle()
                        val f = app.png(File(outDir, "$name.png"))
                        assertTrue(f.isFile && f.length() > 1000L)
                    }
            }
        }
    }

    @Test
    fun dataDeviceStudioScopeHostCreatesAndClearsScopedService() {
        ShowcaseStore(defaultDataMode = DataSourceMode.LocalMock).use { store ->
            headless(widthDp = 411, heightDp = 891, density = 1f) {
                    ShowcaseRoot(store = store, initialTarget = "data")
                }
                .use { app ->
                    app.settle()
                    assertNotNull(app.findOrNull("Active LiveScopedService #1"))
                    assertNotNull(app.findOrNull("created=1 · auto-closed=0"))

                    // Toggle ScopeHost off -> StateHolder.onCleared() runs and badge unmounts.
                    app.tap("Toggle StudioScope")
                    app.settle()
                    assertNotNull(app.findOrNull("created=1 · auto-closed=1"))
                    assertEquals(null, app.findOrNull("Active LiveScopedService #1"))

                    // Toggle ScopeHost back on -> fresh LiveScopedService #2 is created.
                    app.tap("Toggle StudioScope")
                    app.settle()
                    assertNotNull(app.findOrNull("Active LiveScopedService #2"))
                    assertNotNull(app.findOrNull("created=2 · auto-closed=1"))
                }
        }
    }
}
