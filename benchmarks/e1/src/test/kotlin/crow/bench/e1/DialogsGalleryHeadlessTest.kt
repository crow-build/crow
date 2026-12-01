package crow.bench.e1

import crow.material3.MaterialTheme
import crow.material3.darkColorScheme
import crow.material3.lightColorScheme
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.padding
import crow.ui.test.headless
import java.io.File
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DialogsGalleryHeadlessTest {

    @Test
    fun dialogsGalleryOpensAllThreeDialogsAndRendersLightAndDark() {
        val outDir = File("build/reports/dialogs-gallery-headless").apply { mkdirs() }
        for ((mode, scheme) in listOf("light" to lightColorScheme(), "dark" to darkColorScheme())) {
            headless(widthDp = 411, heightDp = 891, density = 2f) {
                    MaterialTheme(colorScheme = scheme) {
                        Box(
                            Modifier.fillMaxSize()
                                .background(MaterialTheme.colorScheme.surface)
                                .padding(16.dp)
                        ) {
                            DialogsGallery()
                        }
                    }
                }
                .use { app ->
                    app.settle()

                    // 1. Standard AlertDialog
                    app.tap("Alert dialog")
                    app.settle()
                    assertNotNull(app.findOrNull("Discard draft?"))
                    val alertPng = app.png(File(outDir, "gallery-alert-$mode.png"))
                    assertTrue(alertPng.exists() && alertPng.length() > 0L)
                    app.tap("Discard")
                    app.settle()
                    assertNull(app.findOrNull("Discard draft?"))
                    assertNotNull(app.findOrNull("Confirmed discard"))

                    // 2. Icon AlertDialog
                    app.tap("With icon")
                    app.settle()
                    assertNotNull(app.findOrNull("Delete item?"))
                    val iconPng = app.png(File(outDir, "gallery-icon-alert-$mode.png"))
                    assertTrue(iconPng.exists() && iconPng.length() > 0L)
                    app.back()
                    app.settle()
                    assertNull(app.findOrNull("Delete item?"))
                    assertNotNull(app.findOrNull("Dismissed icon dialog"))

                    // 3. BasicAlertDialog
                    app.tap("Basic")
                    app.settle()
                    assertNotNull(app.findOrNull("Custom dialog surface"))
                    app.tap("Got it")
                    app.settle()
                    assertNull(app.findOrNull("Custom dialog surface"))
                    assertNotNull(app.findOrNull("Closed basic dialog"))

                    // 4. DropdownMenu
                    app.tap("Dropdown menu")
                    app.settle()
                    assertNotNull(app.findOrNull("Settings"))
                    assertNotNull(app.findOrNull("Add to favorites"))
                    assertNotNull(app.findOrNull("Mute alerts"))
                    assertNotNull(app.findOrNull("Delete"))
                    val menuPng = app.png(File(outDir, "gallery-menu-$mode.png"))
                    assertTrue(menuPng.exists() && menuPng.length() > 0L)

                    // Disabled item does not dismiss or trigger action.
                    app.tap("Mute alerts")
                    app.settle()
                    assertNotNull(app.findOrNull("Settings"))

                    // Enabled item triggers action and closes menu.
                    app.tap("Add to favorites")
                    app.settle()
                    assertNull(app.findOrNull("Settings"))
                    assertNotNull(app.findOrNull("Selected Add to favorites"))
                }
        }
    }
}
