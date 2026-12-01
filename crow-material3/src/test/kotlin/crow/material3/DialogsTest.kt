package crow.material3

import android.view.KeyEvent
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Column
import crow.ui.IntrinsicSize
import crow.ui.LocalOverlay
import crow.ui.Modifier
import crow.ui.OverlayProperties
import crow.ui.PopupBase
import crow.ui.Row
import crow.ui.Text
import crow.ui.anchor
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import crow.ui.width
import crow.ui.widthIn
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DialogsTest {

    @Test
    fun alertDialogOpensCenteredWithinM3WidthBounds() {
        var open by signal(false)
        var confirmed by signal(0)
        var cancelled by signal(0)

        // Narrow phone: short dialog meets M3's 280 dp minimum width and is centered.
        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Text("Behind")
                        AlertDialog(
                            open = open,
                            onDismissRequest = { open = false },
                            title = { Text("Discard?") },
                            text = { Text("Unsaved draft.") },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        confirmed++
                                        open = false
                                    }
                                ) {
                                    Text("Discard")
                                }
                            },
                            dismissButton = {
                                TextButton(
                                    onClick = {
                                        cancelled++
                                        open = false
                                    }
                                ) {
                                    Text("Cancel")
                                }
                            },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNull(app.findOrNull("Discard?"))

                open = true
                app.settle()

                val title = app.find("Discard?")
                val cancel = app.find("Cancel")
                val discard = app.find("Discard")
                val scheme = lightColorScheme()
                val surfaceBounds =
                    app.findAll { it.background == scheme.surfaceContainerHigh }.single()

                assertEquals(
                    280f,
                    surfaceBounds.width,
                    1f,
                    "Short dialog should clamp to M3 MinWidth (280 dp)",
                )
                assertEquals(
                    411f / 2f,
                    surfaceBounds.centerX,
                    2f,
                    "Dialog should be horizontally centered",
                )
                assertEquals(
                    891f / 2f,
                    surfaceBounds.centerY,
                    2f,
                    "Dialog should be vertically centered",
                )
                assertTrue(
                    cancel.right < discard.left,
                    "Dismiss button should sit before confirm button",
                )
                assertTrue(
                    abs(title.left - (surfaceBounds.left + 24f)) < 2f,
                    "Title without icon should be start-aligned inside 24 dp padding",
                )
                assertTrue(
                    abs(discard.right - (surfaceBounds.right - 24f)) < 16f,
                    "Action row should be end-aligned inside 24 dp padding",
                )

                app.tap("Discard")
                app.settle()
                assertEquals(1, confirmed)
                assertEquals(0, cancelled)
                assertFalse(open)
                assertNull(app.findOrNull("Discard?"))
            }

        // Wide window: long text dialog caps at M3's 560 dp maximum width.
        open = true
        headless(widthDp = 1000, heightDp = 800, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        AlertDialog(
                            open = open,
                            onDismissRequest = { open = false },
                            title = {
                                Text(
                                    "Very long dialog title that would otherwise stretch across a tablet window"
                                )
                            },
                            text = {
                                Text(
                                    "Supporting text that is deliberately long enough to exceed 560 dp on a wide tablet " +
                                        "screen so we can verify that AlertDialog enforces Material 3's 560 dp max width."
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = { open = false }) { Text("OK") }
                            },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val scheme = lightColorScheme()
                val surfaceBounds =
                    app.findAll { it.background == scheme.surfaceContainerHigh }.single()
                assertTrue(
                    surfaceBounds.width in 500f..560.5f,
                    "Wide dialog should wrap within M3 MaxWidth (<= 560 dp), got ${surfaceBounds.width}",
                )
                assertEquals(500f, surfaceBounds.centerX, 2f, "Wide dialog should stay centered")
            }
    }

    @Test
    fun alertDialogWithIconCentersIconAndTitle() {
        var open by signal(true)
        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        AlertDialog(
                            open = open,
                            onDismissRequest = { open = false },
                            icon = { Box(Modifier.size(24.dp).background(0xFF625B71.toInt())) },
                            title = { Text("Delete item?") },
                            text = { Text("This action cannot be undone.") },
                            confirmButton = {
                                TextButton(onClick = { open = false }) { Text("Delete") }
                            },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val scheme = lightColorScheme()
                val surface = app.findAll { it.background == scheme.surfaceContainerHigh }.single()
                val icon = app.findAll { it.background == 0xFF625B71.toInt() }.single()
                val title = app.find("Delete item?")
                val body = app.find("This action cannot be undone.")

                assertEquals(
                    surface.centerX,
                    icon.centerX,
                    2f,
                    "Hero icon should be horizontally centered",
                )
                assertEquals(
                    surface.centerX,
                    title.centerX,
                    2f,
                    "Title with icon should be horizontally centered",
                )
                assertTrue(icon.bottom < title.top, "Icon should appear above title")
                assertTrue(title.bottom < body.top, "Title should appear above body text")
            }
    }

    @Test
    fun dismissalPathsOutsideTapBackEscapeAndMandatoryMode() {
        var open by signal(true)
        var dismissCount = 0
        var behindClicks = 0

        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Text(
                            "Behind button",
                            modifier = Modifier.padding(16.dp).clickable { behindClicks++ },
                        )
                        AlertDialog(
                            open = open,
                            onDismissRequest = {
                                dismissCount++
                                open = false
                            },
                            title = { Text("Confirm") },
                            text = { Text("Tap outside, Back, or Escape.") },
                            confirmButton = {
                                TextButton(onClick = { open = false }) { Text("OK") }
                            },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val scheme = lightColorScheme()
                val surface = app.findAll { it.background == scheme.surfaceContainerHigh }.single()

                // 1. Tapping blank area inside the dialog must NOT dismiss it.
                app.tap(surface.centerX, surface.top + 8f)
                app.settle()
                assertTrue(open, "Tap inside dialog surface should not dismiss")
                assertEquals(0, dismissCount)

                // 2. Outside tap on scrim dismisses and does not reach the button behind.
                app.tap(20f, 20f)
                app.settle()
                assertFalse(open, "Outside tap should dismiss dialog")
                assertEquals(1, dismissCount)
                assertEquals(
                    0,
                    behindClicks,
                    "Modal dialog scrim must block touches to content behind",
                )

                // 3. Back press dismisses.
                open = true
                app.settle()
                assertTrue(app.back(), "Back press should be consumed by open dialog")
                app.settle()
                assertFalse(open, "Back press should dismiss dialog")
                assertEquals(2, dismissCount)

                // 4. Escape key dismisses.
                open = true
                app.settle()
                app.key(KeyEvent.KEYCODE_ESCAPE)
                app.settle()
                assertFalse(open, "Escape key should dismiss dialog")
                assertEquals(3, dismissCount)
            }

        // 5. Mandatory dialog: dismissOnOutsideTap = false, dismissOnBack = false.
        var mandatoryOpen by signal(true)
        var mandatoryDismisses = 0
        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        AlertDialog(
                            open = mandatoryOpen,
                            onDismissRequest = {
                                mandatoryDismisses++
                                mandatoryOpen = false
                            },
                            properties =
                                OverlayProperties(
                                    modal = true,
                                    dismissOnBack = false,
                                    dismissOnOutsideTap = false,
                                    paneTitle = "Mandatory dialog",
                                ),
                            title = { Text("Update required") },
                            confirmButton = {
                                TextButton(onClick = { mandatoryOpen = false }) { Text("Update") }
                            },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                app.tap(10f, 10f)
                app.back()
                app.key(KeyEvent.KEYCODE_ESCAPE)
                app.settle()
                assertTrue(
                    mandatoryOpen,
                    "Mandatory dialog must ignore outside tap, back, and Escape",
                )
                assertEquals(0, mandatoryDismisses)
                assertNotNull(app.findOrNull("Update required"))
            }
    }

    @Test
    fun enterExitMotionRunsAndReversesMidExit() {
        var open by signal(false)
        var mounts = 0
        var unmounts = 0
        var latestScope: crow.ui.OverlayScope? = null

        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        AlertDialog(
                            open = open,
                            onDismissRequest = { open = false },
                            title = {
                                mounts++
                                latestScope = LocalOverlay.current
                                crow.signals.onCleanup { unmounts++ }
                                Text("Animated")
                            },
                            confirmButton = {
                                TextButton(onClick = { open = false }) { Text("Close") }
                            },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(0, mounts)

                open = true
                app.frames(2)
                assertEquals(1, mounts, "Dialog should mount immediately on open")
                val midEnter = latestScope?.progress?.peek() ?: 0f
                assertTrue(
                    midEnter > 0f && midEnter < 1f,
                    "Progress should be animating during enter, got $midEnter",
                )

                app.settle()
                assertEquals(
                    1f,
                    latestScope?.progress?.peek() ?: 0f,
                    0.01f,
                    "Progress should settle at 1.0",
                )
                assertEquals(crow.ui.OverlayPhase.Open, latestScope?.phase?.peek())

                // Start closing, step 2 frames (mid-exit): still mounted and animating down, inert
                // to input.
                open = false
                app.frames(2)
                assertEquals(0, unmounts, "Dialog must stay mounted while exit spring runs")
                assertEquals(crow.ui.OverlayPhase.Exiting, latestScope?.phase?.peek())
                val midExit = latestScope?.progress?.peek() ?: 0f
                assertTrue(
                    midExit > 0f && midExit < 1f,
                    "Progress should be animating during exit, got $midExit",
                )

                // Reopen mid-exit: turns the same dialog around without unmounting/remounting.
                open = true
                app.settle()
                assertEquals(1, mounts, "Reopening mid-exit should reuse the same mount")
                assertEquals(0, unmounts)
                assertEquals(crow.ui.OverlayPhase.Open, latestScope?.phase?.peek())
                assertEquals(1f, latestScope?.progress?.peek() ?: 0f, 0.01f)

                // Now let exit finish completely.
                open = false
                app.settle()
                assertEquals(1, unmounts, "Dialog should unmount once exit spring settles")
                assertNull(app.findOrNull("Close"))
            }
    }

    @Test
    fun liveThemeSwitchRecolorsOpenDialogWithoutRemount() {
        val scheme = lightColorScheme()
        var open by signal(true)
        var mounts = 0

        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme(colorScheme = scheme) {
                    Box(Modifier.fillMaxSize()) {
                        AlertDialog(
                            open = open,
                            onDismissRequest = { open = false },
                            title = {
                                mounts++
                                Text("Theme switch")
                            },
                            text = { Text("Container recolors in place.") },
                            confirmButton = {
                                TextButton(onClick = { open = false }) { Text("OK") }
                            },
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(1, mounts)
                assertEquals(
                    1,
                    app.findAll { it.background == lightColorScheme().surfaceContainerHigh }.size,
                )

                scheme.applyFrom(darkColorScheme())
                app.frames(2)

                assertEquals(1, mounts, "Theme switch must recolor open dialog without remounting")
                assertEquals(
                    1,
                    app.findAll { it.background == darkColorScheme().surfaceContainerHigh }.size,
                )
            }
    }

    @Test
    fun basicAlertDialogCustomSurfaceAndModalInertness() {
        var open by signal(true)
        var behindClicks = 0

        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Button(onClick = { behindClicks++ }, modifier = Modifier.padding(24.dp)) {
                            Text("Behind Action")
                        }
                        BasicAlertDialog(
                            open = open,
                            onDismissRequest = { open = false },
                        ) {
                            Surface(
                                shape = AlertDialogDefaults.shape,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) {
                                Column(Modifier.widthIn(min = 280.dp).padding(24.dp)) {
                                    Text("Custom body")
                                    TextButton(onClick = { open = false }) { Text("Dismiss") }
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNotNull(app.findOrNull("Custom body"))

                // Tap Dismiss button inside BasicAlertDialog.
                app.tap("Dismiss")
                app.settle()
                assertFalse(open)
                assertNull(app.findOrNull("Custom body"))

                // Screen behind is interactive again.
                app.tap("Behind Action")
                app.settle()
                assertEquals(1, behindClicks)
            }
    }

    @Test
    fun headlessRendersLightAndDark() {
        val outDir = File("build/reports/dialogs-headless").apply { mkdirs() }
        for ((name, scheme) in listOf("light" to lightColorScheme(), "dark" to darkColorScheme())) {
            headless(widthDp = 411, heightDp = 891, density = 2f) {
                    MaterialTheme(colorScheme = scheme) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                            Column(Modifier.padding(24.dp)) {
                                Text(
                                    "Underlying screen",
                                    style = MaterialTheme.typography.titleLarge,
                                )
                                Text(
                                    "This content sits behind the Material 3 scrim while the dialog is open.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(top = 8.dp),
                                )
                            }
                            AlertDialog(
                                open = true,
                                onDismissRequest = {},
                                icon = {
                                    Box(
                                        Modifier.size(24.dp)
                                            .background(MaterialTheme.colorScheme.secondary)
                                    )
                                },
                                title = { Text("Discard draft?") },
                                text = {
                                    Text(
                                        "Your unsaved changes will be lost. Tapping outside, Back or Escape closes this dialog."
                                    )
                                },
                                confirmButton = { TextButton(onClick = {}) { Text("Discard") } },
                                dismissButton = { TextButton(onClick = {}) { Text("Cancel") } },
                            )
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    val png = app.png(File(outDir, "alert-dialog-$name.png"))
                    assertTrue(
                        png.exists() && png.length() > 0L,
                        "Expected non-empty $name render PNG",
                    )
                }
        }
    }

    /**
     * Regression test for the former `intrinsic-size` gap: with
     * `Modifier.width(IntrinsicSize.Max)`, a wrapping menu column (`widthIn(min = 112.dp, max =
     * 280.dp)`) with short `fillMaxWidth()` items ("Cut", "Copy") wraps cleanly down to the 112 dp
     * minimum instead of expanding to the 280 dp maximum, while both items still span the full 112
     * dp menu width.
     */
    @Test
    fun wrappingMenuUsesIntrinsicMaxWidthForEqualFullWidthItems() {
        val anchor = AnchorRef()
        headless(widthDp = 411, heightDp = 891, density = 2f) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        Text("Open", modifier = Modifier.padding(24.dp).anchor(anchor))
                        PopupBase(open = true, anchor = anchor, onDismissRequest = {}) {
                            Column(
                                Modifier.widthIn(min = 112.dp, max = 280.dp)
                                    .width(IntrinsicSize.Max)
                                    .background(MaterialTheme.colorScheme.surfaceContainer)
                            ) {
                                Row(
                                    Modifier.fillMaxWidth()
                                        .background(0x11000001)
                                        .padding(horizontal = 12.dp, vertical = 12.dp)
                                ) {
                                    Text("Cut")
                                }
                                Row(
                                    Modifier.fillMaxWidth()
                                        .background(0x11000002)
                                        .padding(horizontal = 12.dp, vertical = 12.dp)
                                ) {
                                    Text("Copy")
                                }
                            }
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                val menu =
                    app.findAll { it.background == lightColorScheme().surfaceContainer }.single()
                val cutRow = app.findAll { it.background == 0x11000001 }.single()
                val copyRow = app.findAll { it.background == 0x11000002 }.single()
                assertEquals(
                    112f,
                    menu.width,
                    1f,
                    "Short wrapping menu should clamp to 112 dp min width, not 280 dp",
                )
                assertEquals(
                    menu.width,
                    cutRow.width,
                    0.5f,
                    "First item should fill the menu's intrinsic width",
                )
                assertEquals(
                    menu.width,
                    copyRow.width,
                    0.5f,
                    "Second item should fill the menu's intrinsic width",
                )
            }
    }
}
