package crow.showcase

import crow.inject.createGraph
import crow.runtime.TestProcessHost
import crow.showcase.data.DataSourceMode
import crow.showcase.data.MockWeatherRepository
import crow.showcase.data.WeatherRepository
import crow.showcase.data.parseOpenMeteoResponse
import crow.showcase.data.parseStudioDeepLink
import crow.signals.SignalInspection
import crow.signals.subscriberCount
import crow.system.FakeShares
import crow.system.FakeShortcuts
import crow.system.IncomingShare
import crow.system.SharedStream
import crow.system.ShortcutIcon
import crow.system.shares
import crow.system.shortcuts
import crow.ui.test.headless
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(SignalInspection::class)
@RunWith(RobolectricTestRunner::class)
class ShowcaseTest {

    private fun testGraph(): ShowcaseGraph {
        val process = TestProcessHost()
        val graph =
            createGraph<ShowcaseGraph>(process) {
                replace<WeatherRepository>(MockWeatherRepository())
            }
        graph.store.dataSourceMode.value = DataSourceMode.LocalMock
        return graph
    }

    @Test
    fun pureParsersHandleDeepLinksAndOpenMeteoJson() {
        assertEquals("3d-stack", parseStudioDeepLink("crow://showcase/3d-stack"))
        assertEquals("glass", parseStudioDeepLink("crow://showcase/glass?foo=1"))
        assertNull(parseStudioDeepLink("https://example.com"))

        val reading =
            parseOpenMeteoResponse(
                200,
                """{"current":{"temperature_2m":19.8,"wind_speed_10m":12.4}}""",
            )
        assertEquals("19.8°C", reading.temperatureC)
        assertTrue("12.4" in reading.summary)
    }

    @Test
    fun tabs3DStackGlassDesignOwnedButtonAndBackToExploreWorkInteractively() {
        val graph = testGraph()
        val store = graph.store
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f) { ShowcaseRoot(graph = graph) }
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

                    assertTrue(app.back(), "Back from Glass tab should return to Explore")
                    app.settle()
                    assertEquals(0, store.selectedTab.peek())

                    // 3. Switch to Design tab: test accent recoloring, Material 3, AND OwnedButton live label
                    app.tap("Design")
                    app.settle()
                    assertEquals(3, store.selectedTab.peek())
                    assertNotNull(app.findOrNull("OKLCH Studio"))
                    app.tap("Pink")
                    app.settle()
                    app.tap("Material 3")
                    app.settle()
                    assertNotNull(app.findOrNull("crow-material3"))

                    // Regression test for Bug #1: OwnedButton label must update reactively on tap
                    app.tap("Your Own")
                    app.settle()
                    assertNotNull(app.findOrNull("Tap Action (0)"), app.dump())
                    app.tap("Tap Action (0)")
                    app.settle()
                    assertNotNull(app.findOrNull("Tap Action (1)"), app.dump())

                    assertTrue(app.back(), "Back from Design tab should return to Explore")
                    app.settle()
                    assertEquals(0, store.selectedTab.peek())
                    assertFalse(app.back(), "Back on Explore root should yield to system exit")
                }

            // Reactive leak assertion: zero lingering subscribers on ShowcaseStore signals after close
            assertEquals(0, subscriberCount(store.darkTheme))
            assertEquals(0, subscriberCount(store.accentColor))
            assertEquals(0, subscriberCount(store.selectedTab))
            assertEquals(0, subscriberCount(store.dataSourceMode))
            assertEquals(0, subscriberCount(store.walNote))
            assertEquals(0, subscriberCount(store.walWrites))
        } finally {
            graph.queryClient.close()
            graph.close()
        }
    }

    @Test
    fun allDeepStudiosMountPopAndLeaveZeroReactiveLeaks() {
        val deepTargets =
            listOf(
                "parallax" to "Parallax Header",
                "carousel" to "3D Carousel & Physics",
                "gestures" to "Gestures & Live Chat",
                "overlays" to "Overlays & Spotlight",
                "data" to "Live Data & Device",
                "mixer" to "Agent Mixer",
            )
        for ((target, title) in deepTargets) {
            val graph = testGraph()
            val store = graph.store
            try {
                headless(widthDp = 411, heightDp = 891, density = 1f) {
                        ShowcaseRoot(graph = graph, initialTarget = target)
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
                assertEquals(0, subscriberCount(store.darkTheme), "Leak on darkTheme after $target")
                assertEquals(0, subscriberCount(store.accentColor), "Leak on accentColor after $target")
                assertEquals(0, subscriberCount(store.walNote), "Leak on walNote after $target")
                assertEquals(
                    0,
                    subscriberCount(store.dataSourceMode),
                    "Leak on dataSourceMode after $target",
                )
            } finally {
                graph.queryClient.close()
                graph.close()
            }
        }
    }

    @Test
    fun gesturesChatStudioHandlesDuplicateMessageTextWithoutCrash() {
        val graph = testGraph()
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f) {
                    ShowcaseRoot(graph = graph, initialTarget = "gestures")
                }
                .use { app ->
                    app.settle()
                    app.tap("Chat")
                    app.settle()
                    // Send identical text twice — must not crash with duplicate LazyColumn key!
                    val composerBounds =
                        app.findAll { it.contentDescription == "Message Crow Chat" }.single()
                    app.tap(composerBounds.centerX, composerBounds.centerY)
                    app.type("duplicate-hi")
                    app.settle()
                    app.tap("Send")
                    app.settle()

                    app.tap(composerBounds.centerX, composerBounds.centerY)
                    app.type("duplicate-hi")
                    app.settle()
                    app.tap("Send")
                    app.settle()

                    val dump = app.dump()
                    val occurrences = dump.split("duplicate-hi").size - 1
                    assertTrue(occurrences >= 2, "Expected at least 2 duplicate messages:\n$dump")
                }
        } finally {
            graph.queryClient.close()
            graph.close()
        }
    }

    @Test
    fun dataDeviceStudioValidatesFormUsesCrowQueryAndRotatesScopeHost() {
        val graph = testGraph()
        val store = graph.store
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f) {
                    ShowcaseRoot(graph = graph, initialTarget = "data")
                }
                .use { app ->
                    app.settle()
                    // 1. Weather loads via crow-query + injected MockWeatherRepository
                    assertNotNull(app.findOrNull("21.4°C"), app.dump())

                    // 2. Form validation rejects 1-char handle and blocks WAL commit
                    val initialWal = store.walNote.peek()
                    val initialWrites = store.walWrites.peek()
                    app.tap("crow")
                    // Replace default "crow" (4 chars) with "a" (1 char)
                    repeat(4) { app.key(android.view.KeyEvent.KEYCODE_DEL) }
                    app.type("a")
                    app.settle()
                    app.tap("Commit WAL (#1)")
                    app.settle()
                    assertNotNull(app.findOrNull("Min 3 characters"), app.dump())
                    assertEquals(initialWal, store.walNote.peek(), "Invalid handle must not commit to WAL")
                    assertEquals(initialWrites, store.walWrites.peek())

                    // Fix handle to valid >= 3 chars -> commits cleanly
                    app.type("tlas")
                    app.settle()
                    app.tap("Commit WAL (#1)")
                    app.settle()
                    assertEquals("atlas #2", store.walNote.peek())
                    assertEquals(initialWrites + 1, store.walWrites.peek())

                    // 3. Keyed ScopeHost mounts, rotates key, and toggles cleanly
                    assertNotNull(app.findOrNull("Active LiveScopedService #1 (key=1)"), app.dump())
                    assertNotNull(app.findOrNull("created=1 · auto-closed=0"), app.dump())

                    app.tap("Rotate Scope Key")
                    app.settle()
                    assertNotNull(app.findOrNull("Active LiveScopedService #2 (key=2)"), app.dump())
                    assertNotNull(app.findOrNull("created=2 · auto-closed=1"), app.dump())

                    app.tap("Toggle StudioScope")
                    app.settle()
                    assertNotNull(app.findOrNull("created=2 · auto-closed=2"), app.dump())
                    assertNull(app.findOrNull("Active LiveScopedService #2 (key=2)"))

                    app.tap("Toggle StudioScope")
                    app.settle()
                    assertNotNull(app.findOrNull("Active LiveScopedService #3 (key=2)"), app.dump())
                    assertNotNull(app.findOrNull("created=3 · auto-closed=2"), app.dump())
                }
        } finally {
            graph.queryClient.close()
            graph.close()
        }
    }

    @Test
    fun overlaysTourStudioTriggersSheetDialogBalloonPopupAndTour() {
        val graph = testGraph()
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f) {
                    ShowcaseRoot(graph = graph, initialTarget = "overlays")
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
        } finally {
            graph.queryClient.close()
            graph.close()
        }
    }

    @Test
    fun parallaxKeepsTheSameReadingPositionWhenChangingBarMode() {
        val graph = testGraph()
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f) { ShowcaseRoot(graph = graph) }
                .use { app ->
                    app.settle()
                    app.tap("Parallax & Collapsible Bar")
                    app.settle()
                    val title = "Collapsible vs Floating"
                    val start = app.find("Integrated Parallax Hero").top
                    app.drag(205f, 700f, 205f, 370f)
                    app.settle()
                    assertTrue(app.find("Integrated Parallax Hero").top < start - 200f)
                    val before = app.find(title).top
                    for (mode in listOf("FloatingCollapsible", "Collapsible")) {
                        app.tap(mode)
                        app.settle()
                        assertEquals(before, app.find(title).top, 1f, mode)
                    }
                }
        } finally {
            graph.queryClient.close()
            graph.close()
        }
    }

    @Test
    fun exploreCardOpensParallaxStudioWithContainerTransformAndCollapsesBack() {
        val graph = testGraph()
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f) { ShowcaseRoot(graph = graph) }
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
        } finally {
            graph.queryClient.close()
            graph.close()
        }
    }

    @Test
    fun dynamicShortcutsSyncWithAccentAndOpenRoutesWithoutLeaks() {
        TestProcessHost().use { process ->
            val graph =
                createGraph<ShowcaseGraph>(process) {
                    replace<WeatherRepository>(MockWeatherRepository())
                }
            val store = graph.store
            store.dataSourceMode.value = DataSourceMode.LocalMock
            val fake = process.shortcuts as FakeShortcuts
            try {
                headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                        ShowcaseRoot(graph = graph)
                    }
                    .use { app ->
                        app.settle()
                        assertEquals(listOf("design", "data"), fake.dynamicShortcuts.map { it.id })
                        val initialDesignIcon = fake.dynamicShortcuts[0].icon as ShortcutIcon.Symbol
                        val initialDataIcon = fake.dynamicShortcuts[1].icon as ShortcutIcon.Monogram
                        assertEquals(store.accentColor.peek(), initialDesignIcon.background)
                        assertEquals(store.accentColor.peek(), initialDataIcon.backgroundColor)

                        // Changing accent updates dynamic shortcut icons reactively.
                        val pink = 0xFFE11D48.toInt()
                        store.accentColor.value = pink
                        app.settle()
                        val updatedDesignIcon = fake.dynamicShortcuts[0].icon as ShortcutIcon.Symbol
                        val updatedDataIcon = fake.dynamicShortcuts[1].icon as ShortcutIcon.Monogram
                        assertEquals(pink, updatedDesignIcon.background)
                        assertEquals(pink, updatedDataIcon.backgroundColor)

                        // Tapping dynamic shortcuts opens their Showcase routes.
                        val designUri = requireNotNull(fake.tap("design"))
                        assertEquals("crow://showcase/design", designUri)
                        app.openDeepLink(designUri)
                        app.settle()
                        assertEquals(3, store.selectedTab.peek())
                        assertNotNull(app.findOrNull("OKLCH Studio"))

                        val dataUri = requireNotNull(fake.tap("data"))
                        assertEquals("crow://showcase/data", dataUri)
                        app.openDeepLink(dataUri)
                        app.settle()
                        assertNotNull(app.findOrNull("Live Data & Device"))
                    }
                assertEquals(0, subscriberCount(store.accentColor))
                assertEquals(0, subscriberCount(store.darkTheme))
            } finally {
                graph.queryClient.close()
                graph.close()
            }
        }
    }

    @Test
    fun incomingShareOpensSharedWithShowcasePageAndReleasesOnDismiss() {
        TestProcessHost().use { process ->
            val graph =
                createGraph<ShowcaseGraph>(process) {
                    replace<WeatherRepository>(MockWeatherRepository())
                }
            graph.store.dataSourceMode.value = DataSourceMode.LocalMock
            val fakeShares = process.shares as FakeShares
            val sampleFile =
                File.createTempFile("showcase-share-", ".png").apply {
                    writeBytes(
                        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
                    )
                    deleteOnExit()
                }
            try {
                headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                        ShowcaseRoot(graph = graph)
                    }
                    .use { app ->
                        app.settle()
                        fakeShares.send(
                            IncomingShare(
                                id = "share-ui-1",
                                mimeType = "text/plain",
                                subject = "Crow Release",
                                text = "https://crow.build",
                                url = "https://crow.build",
                                streams =
                                    listOf(
                                        SharedStream(
                                            file = sampleFile,
                                            sniffedMimeType = "image/png",
                                            declaredMimeType = "image/png",
                                            displayName = "banner.png",
                                            sizeBytes = sampleFile.length(),
                                        )
                                    ),
                            )
                        )
                        app.settle()
                        assertNotNull(app.findOrNull("Shared with Showcase"), app.dump())
                        assertNotNull(app.findOrNull("Crow Release"), app.dump())
                        assertNotNull(app.findOrNull("https://crow.build"), app.dump())
                        assertNotNull(app.findOrNull("banner.png"), app.dump())

                        app.tap("Done & Clear")
                        app.settle()
                        assertEquals(listOf("share-ui-1"), fakeShares.releasedIds)
                        assertNotNull(app.findOrNull("Crow Showcase"), app.dump())
                    }
            } finally {
                sampleFile.delete()
                graph.queryClient.close()
                graph.close()
            }
        }
    }

    @Test
    fun rendersShowcaseSnapshotsInDarkAndLightModes() {
        val outDir = File("build/showcase-snapshots").apply { mkdirs() }
        for ((name, target, dark) in
            listOf(
                Triple("explore", null, true),
                Triple("explore-light", null, false),
                Triple("3d-stack", "3d-stack", true),
                Triple("glass", "glass", true),
                Triple("parallax", "parallax", true),
            )) {
            val graph = testGraph()
            graph.store.darkTheme.value = dark
            try {
                headless(widthDp = 411, heightDp = 891, density = 2f, darkTheme = dark) {
                        ShowcaseRoot(graph = graph, initialTarget = target)
                    }
                    .use { app ->
                        app.settle()
                        val f = app.png(File(outDir, "$name.png"))
                        assertTrue(f.isFile && f.length() > 1000L)
                    }
            } finally {
                graph.queryClient.close()
                graph.close()
            }
        }
    }
}
