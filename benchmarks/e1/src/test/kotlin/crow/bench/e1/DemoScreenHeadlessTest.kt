package crow.bench.e1

import android.graphics.BitmapFactory
import crow.ui.test.headless
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * End-to-end headless tests for [DemoScreen] and [renderNamedScreen]: driving navigation,
 * scrolling, chip toggling, and back navigation without an emulator or device.
 */
@RunWith(RobolectricTestRunner::class)
class DemoScreenHeadlessTest {
    @Test
    fun demoScreenHomeToGalleryToggleChipAndBack() {
        withOfflineImages {
            headless(widthDp = 411, heightDp = 891, density = 2.625f) {
                    DemoScreen()
                }
                .use { app ->
                    app.settle()
                    val homeDump = app.dump()
                    assertTrue("\"Open the Material 3 gallery →\"" in homeDump, homeDump)

                    // 1. Navigate from Home -> Material 3 Gallery.
                    app.tap("Open the Material 3 gallery →")
                    // Step 60 frames (~1s at 60Hz) for SlideNavTransition's Spring.Calm to settle.
                    // (MaterialGalleryScreen also mounts indeterminate progress indicators that
                    // animate
                    // continuously while the gallery screen is active.)
                    app.frames(60)

                    val galleryDump = app.dump()
                    assertTrue("\"Cards & Chips\"" in galleryDump, galleryDump)
                    assertTrue(
                        "dormant" in galleryDump,
                        "HomeScreen should remain dormant in the back stack:\n$galleryDump",
                    )

                    // 2. Scroll down if needed until the "Videos" FilterChip is well inside the
                    // viewport.
                    var scrollAttempts = 0
                    while (app.find("Videos").centerY !in 100f..790f && scrollAttempts < 5) {
                        app.drag(fromXDp = 205f, fromYDp = 700f, toXDp = 205f, toYDp = 300f)
                        app.frames(10)
                        scrollAttempts++
                    }

                    // Locate the FilterChip line (role=checkbox) that precedes the "Videos" label
                    // in dump().
                    fun chipLineForLabel(dump: String, label: String): String {
                        val lines = dump.lines()
                        val labelIndex = lines.indexOfFirst { "\"$label\"" in it }
                        assertTrue(labelIndex >= 0, "Expected '$label' in dump:\n$dump")
                        val chipLine =
                            (labelIndex - 1 downTo 0)
                                .asSequence()
                                .map { lines[it] }
                                .firstOrNull { "role=checkbox" in it }
                        return assertNotNull(
                            chipLine,
                            "Expected role=checkbox ancestor before '$label' in dump:\n$dump",
                        )
                    }

                    val beforeChipDump = app.dump()
                    val videosChipLineBefore = chipLineForLabel(beforeChipDump, "Videos")
                    assertTrue(
                        "role=checkbox unchecked" in videosChipLineBefore,
                        videosChipLineBefore,
                    )

                    // Verify the disabled "Locked" chip reports role=checkbox checked disabled in
                    // dump().
                    assertTrue(
                        beforeChipDump.lineSequence().any {
                            "role=checkbox checked disabled" in it
                        },
                        "Expected disabled 'Locked' FilterChip in dump:\n$beforeChipDump",
                    )

                    // 3. Tap the "Videos" chip and verify its checked semantics flip to checked.
                    app.tap("Videos")
                    app.frames(20)
                    val afterChipDump = app.dump()
                    val videosChipLineAfter = chipLineForLabel(afterChipDump, "Videos")
                    assertTrue("role=checkbox checked" in videosChipLineAfter, videosChipLineAfter)
                    assertFalse("unchecked" in videosChipLineAfter, videosChipLineAfter)

                    // 4. Press Back to pop MaterialGalleryScreen and return to HomeScreen.
                    // Once MaterialGalleryScreen finishes exiting, NavHost disposes its owner and
                    // stops
                    // its indeterminate progress animations, so app.settle() completes cleanly.
                    app.back()
                    app.settle()

                    val backHomeDump = app.dump()
                    assertTrue("\"Open the Material 3 gallery →\"" in backHomeDump, backHomeDump)
                    assertFalse("\"Cards & Chips\"" in backHomeDump, backHomeDump)
                    assertFalse("dormant" in backHomeDump, backHomeDump)
                }
        }
    }

    @Test
    fun renderNamedScreenWritesGalleryPngAndDump() {
        val tmpDir = Files.createTempDirectory("crow-headless-render").toFile()
        try {
            val result =
                renderNamedScreen(
                    screen = "gallery",
                    outDir = tmpDir,
                )
            assertTrue(result.pngFile.exists(), "Expected PNG at ${result.pngFile}")
            assertTrue(result.pngFile.length() > 1_000L, "Expected non-trivial PNG size")
            val bitmap = BitmapFactory.decodeFile(result.pngFile.absolutePath)
            assertNotNull(bitmap, "Expected valid PNG bitmap")
            assertEquals(1079, bitmap.width)
            assertEquals(2339, bitmap.height)

            assertTrue(result.dumpFile.exists(), "Expected tree dump at ${result.dumpFile}")
            assertTrue("\"Cards & Chips\"" in result.dump, result.dump)
            assertTrue("role=checkbox" in result.dump, result.dump)
            assertTrue("role=tab selected" in result.dump, result.dump)
            assertTrue("disabled" in result.dump, result.dump)
            assertTrue("role=progress" in result.dump, result.dump)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun feedScreenShowsErrorFallbackWhenHeroSpriteOffline() {
        withOfflineImages {
            headless(widthDp = 411, heightDp = 891, density = 2.625f) {
                    DemoScreen(instantTransitions = true)
                }
                .use { app ->
                    app.frames(5)
                    app.tap("Open feed (10,000 lazy rows) →")
                    // Wait for the off-thread image fetch failure to land on the main thread.
                    val deadline = System.nanoTime() + 5_000_000_000L
                    var dump = ""
                    while (System.nanoTime() < deadline) {
                        app.frames(2)
                        dump = app.dump()
                        if ("Couldn't load #151 (tap to retry)" in dump) break
                        Thread.sleep(20)
                    }
                    assertTrue("Couldn't load #151 (tap to retry)" in dump, dump)
                }
        }
    }

    @Test
    fun transitionSwitcherSelectsPresetAndNavigatesToDetail() {
        withOfflineImages {
            headless(widthDp = 411, heightDp = 891, density = 2.625f) {
                    DemoScreen()
                }
                .use { app ->
                    app.settle()
                    assertNotNull(app.findOrNull("Axis Z"))
                    app.tap("Axis Z")
                    app.frames(2)

                    // Navigate to Detail 1 using SharedAxisTransition(Z): mid-flight must animate
                    // scale, not tx.
                    app.tap("Open details →")
                    app.frame()
                    val midPush = app.dump()
                    assertTrue("\"Detail 1\"" in midPush, midPush)
                    assertTrue(
                        "scale=" in midPush,
                        "Expected SharedAxis(Z) scale animation mid-push:\n$midPush",
                    )

                    app.settle()
                    assertNotNull(app.findOrNull("Detail 1"))
                    assertTrue(app.back())
                    app.settle()
                    assertNotNull(app.findOrNull("Open details →"))
                }
        }
    }

    @Test
    fun animatedContentDemoUpdatesCounterTabsAndCrossfade() {
        headless(widthDp = 411, heightDp = 891, density = 2.625f) {
                AnimatedContentDemo(onBack = {})
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("0"))
                assertNotNull(app.findOrNull("Overview"))

                // Increment counter twice.
                app.tap("+")
                app.frames(2)
                app.tap("+")
                app.settle()
                assertNotNull(app.findOrNull("2"))

                // Switch to Specs tab and verify new body appears.
                app.tap("Specs")
                app.settle()
                assertNotNull(app.findOrNull("Technical Specs"))

                // Cycle Crossfade status pill.
                assertNotNull(app.findOrNull("Idle"))
                app.tap("Idle")
                app.settle()
                assertNotNull(app.findOrNull("Syncing"))
            }
    }

    @Test
    fun overlaysDemoMenuItemsFillIntrinsicWidthAndRespondAcrossFullRow() {
        headless(widthDp = 411, heightDp = 891, density = 2.625f) {
                OverlaysDemo(onBack = {})
            }
            .use { app ->
                app.settle()
                app.tap("More ⋮")
                app.settle()

                val rename = app.find("Rename")
                val duplicate = app.find("Duplicate")
                val delete = app.find("Delete")

                // All three fillMaxWidth() items share the exact same width inside the wrapping
                // widthIn(min = 160.dp).width(IntrinsicSize.Max) menu column (and do not expand to
                // 411 dp).
                assertEquals(rename.width, duplicate.width, 0.5f)
                assertEquals(duplicate.width, delete.width, 0.5f)
                assertTrue(
                    rename.width >= 159.5f,
                    "Expected menu width >= 160 dp, got ${rename.width}",
                )
                assertTrue(
                    rename.width < 300f,
                    "Menu must wrap instead of filling the 411 dp window, got ${rename.width}",
                )

                // Tapping near the trailing edge of the shorter "Rename" item hits its full-width
                // box.
                app.tap(rename.right - 6f, rename.centerY)
                app.settle()
                assertNotNull(app.findOrNull("Picked: rename"))
            }
    }
}
