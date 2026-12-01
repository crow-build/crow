package crow.ui

import android.graphics.Insets
import android.view.WindowInsets
import crow.runtime.LayoutDirection
import crow.ui.test.headless
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Headless tests for [WindowInsetsState.asPaddingValues]: density conversion, live reactive updates
 * (IME / system bar changes), union types + [PaddingValues.plus], and RTL mirroring.
 */
@RunWith(RobolectricTestRunner::class)
class InsetsPaddingValuesTest {

    @Test
    fun convertsPxUsingHostDensityAndTracksLiveInsetAndImeChanges() {
        var env: UiEnv? = null
        headless(widthDp = 300, heightDp = 600, density = 2f) {
                env = currentUiEnv()
                val insetPadding =
                    windowInsets()
                        .asPaddingValues(WindowInsetsType.SystemBars or WindowInsetsType.Ime) +
                        PaddingValues(start = 10.dp, top = 20.dp, end = 10.dp, bottom = 8.dp)
                Box(Modifier.fillMaxSize().padding(insetPadding)) {
                    Box(Modifier.fillMaxSize().contentDescription("Content"))
                }
            }
            .use { app ->
                val hostEnv = checkNotNull(env)
                // Initial: status bar 48 px (24 dp), nav bar 32 px (16 dp), IME 0 px.
                hostEnv.insets.update(
                    WindowInsets.Builder()
                        .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 48, 0, 0))
                        .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, 32))
                        .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 0))
                        .build()
                )
                app.settle()

                var bounds = app.find("Content")
                // Density is 2f: 24 dp + 20 dp = 44 dp top; 16 dp + 8 dp = 24 dp bottom -> height =
                // 600 - 44 - 24 = 532 dp.
                assertEquals(10f, bounds.left, 0.5f, "start padding should be 10 dp")
                assertEquals(
                    44f,
                    bounds.top,
                    0.5f,
                    "top should be statusBar (24 dp) + extra (20 dp)",
                )
                assertEquals(290f, bounds.right, 0.5f, "end padding should be 10 dp")
                assertEquals(
                    576f,
                    bounds.bottom,
                    0.5f,
                    "bottom should clear navBar (16 dp) + extra (8 dp)",
                )

                // IME opens to 400 px (200 dp), exceeding nav bar 32 px (16 dp): bottom tracks IME
                // live.
                hostEnv.insets.update(
                    WindowInsets.Builder()
                        .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 48, 0, 0))
                        .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, 32))
                        .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 400))
                        .build()
                )
                app.frame(dtMillis = 0L)

                bounds = app.find("Content")
                assertEquals(44f, bounds.top, 0.5f)
                assertEquals(
                    392f,
                    bounds.bottom,
                    0.5f,
                    "bottom must track IME (200 dp) + extra (8 dp)",
                )

                // IME closes: falls back to navBar (16 dp) + extra (8 dp).
                hostEnv.insets.update(
                    WindowInsets.Builder()
                        .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 48, 0, 0))
                        .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, 32))
                        .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 0))
                        .build()
                )
                app.frame(dtMillis = 0L)

                bounds = app.find("Content")
                assertEquals(
                    576f,
                    bounds.bottom,
                    0.5f,
                    "closing IME must restore navBar + extra bottom padding",
                )
            }
    }

    @Test
    fun mapsPhysicalLeftRightInsetsToLogicalStartEndAcrossHostFlipAndRtlIsland() {
        var env: UiEnv? = null
        headless(
                widthDp = 300,
                heightDp = 200,
                density = 2f,
                layoutDirection = LayoutDirection.Rtl,
            ) {
                env = currentUiEnv()
                val hostPadding = windowInsets().asPaddingValues(WindowInsetsType.SystemBars)
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().height(60.dp).padding(hostPadding)) {
                        Box(Modifier.fillMaxSize().contentDescription("HostBox"))
                    }
                    WithLayoutDirection(LayoutDirection.Ltr) {
                        val islandPadding =
                            windowInsets().asPaddingValues(WindowInsetsType.SystemBars)
                        Box(Modifier.fillMaxWidth().height(60.dp).padding(islandPadding)) {
                            Box(Modifier.fillMaxSize().contentDescription("LtrIslandBox"))
                        }
                    }
                }
            }
            .use { app ->
                val hostEnv = checkNotNull(env)
                // Asymmetric physical insets: 40 px (20 dp) on physical left, 16 px (8 dp) on
                // physical right.
                hostEnv.insets.update(
                    WindowInsets.Builder()
                        .setInsets(WindowInsets.Type.systemBars(), Insets.of(40, 0, 16, 0))
                        .build()
                )
                app.settle()

                // In both RTL host and LTR island, physical left stays 20 dp and physical right
                // stays 8 dp.
                val rtlBox = app.find("HostBox")
                assertEquals(
                    20f,
                    rtlBox.left,
                    0.5f,
                    "RTL host box must keep 20 dp physical left inset",
                )
                assertEquals(
                    292f,
                    rtlBox.right,
                    0.5f,
                    "RTL host box must keep 8 dp physical right inset",
                )

                val ltrIsland = app.find("LtrIslandBox")
                assertEquals(
                    20f,
                    ltrIsland.left,
                    0.5f,
                    "LTR island must keep 20 dp physical left inset",
                )
                assertEquals(
                    292f,
                    ltrIsland.right,
                    0.5f,
                    "LTR island must keep 8 dp physical right inset",
                )

                // Verify PaddingValues.start/end directly flip with host layout direction.
                val paddingValues = hostEnv.insets.asPaddingValues(WindowInsetsType.SystemBars)
                assertEquals(
                    8f,
                    paddingValues.start.value,
                    0.01f,
                    "RTL start should be physical right (8 dp)",
                )
                assertEquals(
                    20f,
                    paddingValues.end.value,
                    0.01f,
                    "RTL end should be physical left (20 dp)",
                )

                app.setLayoutDirection(LayoutDirection.Ltr)
                app.settle()
                assertEquals(
                    20f,
                    paddingValues.start.value,
                    0.01f,
                    "LTR start should flip to physical left (20 dp)",
                )
                assertEquals(
                    8f,
                    paddingValues.end.value,
                    0.01f,
                    "LTR end should flip to physical right (8 dp)",
                )

                val flippedBox = app.find("HostBox")
                assertEquals(20f, flippedBox.left, 0.5f)
                assertEquals(292f, flippedBox.right, 0.5f)
            }
    }

    @Test
    fun worksAsLazyColumnContentPaddingAndTracksImeLive() {
        var env: UiEnv? = null
        headless(widthDp = 300, heightDp = 400, density = 1f) {
                env = currentUiEnv()
                val padding =
                    windowInsets()
                        .asPaddingValues(WindowInsetsType.StatusBars or WindowInsetsType.Ime) +
                        PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                LazyColumn(
                    items = listOf("First"),
                    key = { it },
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = padding,
                ) { label ->
                    Box(Modifier.fillMaxWidth().height(40.dp).contentDescription(label)) {
                        Text(label)
                    }
                }
            }
            .use { app ->
                val hostEnv = checkNotNull(env)
                hostEnv.insets.update(
                    WindowInsets.Builder()
                        .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 30, 0, 0))
                        .build()
                )
                app.settle()
                val item = app.find("First")
                assertEquals(12f, item.left, 0.5f)
                assertEquals(
                    38f,
                    item.top,
                    0.5f,
                    "item top should be statusBar (30) + vertical (8)",
                )

                // Status bar inset changes live -> LazyColumn contentPadding updates in place.
                hostEnv.insets.update(
                    WindowInsets.Builder()
                        .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 50, 0, 0))
                        .build()
                )
                app.frame(dtMillis = 0L)
                assertEquals(
                    58f,
                    app.find("First").top,
                    0.5f,
                    "LazyColumn item top must follow updated status bar inset",
                )
            }
    }
}
