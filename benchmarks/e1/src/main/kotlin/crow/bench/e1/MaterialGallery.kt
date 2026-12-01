package crow.bench.e1

import android.os.Build
import crow.material3.Button
import crow.material3.ColorScheme
import crow.material3.FilledTonalButton
import crow.material3.FilterChip
import crow.material3.MaterialTheme
import crow.material3.OutlinedButton
import crow.material3.Surface
import crow.material3.Switch
import crow.material3.TextButton
import crow.material3.darkColorScheme
import crow.material3.dynamicDarkColorScheme
import crow.material3.dynamicLightColorScheme
import crow.material3.lightColorScheme
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.VerticalScroll
import crow.ui.appContext
import crow.ui.background
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.safeDrawingPadding
import crow.ui.semantics
import crow.ui.systemDarkTheme

private enum class GalleryThemeMode {
    System,
    Light,
    Dark,
}

/**
 * The optional Material 3 design system's gallery (crow-material3). Each catalog task adds one
 * section, in its own file (`CardsGallery.kt` with `@Ui internal fun CardsGallery()`), and one line
 * below, so parallel tasks don't edit the same code.
 */
@Ui
internal fun MaterialGalleryScreen(@Once onBack: () -> Unit) {
    val systemDark = systemDarkTheme()
    var themeMode by signal(GalleryThemeMode.System)
    var dynamicColor by signal(Build.VERSION.SDK_INT >= 31)
    val appContext = appContext()

    fun resolveScheme(): ColorScheme {
        val isDark =
            when (themeMode) {
                GalleryThemeMode.System -> systemDark.value
                GalleryThemeMode.Light -> false
                GalleryThemeMode.Dark -> true
            }
        return when {
            dynamicColor && isDark -> dynamicDarkColorScheme(appContext)
            dynamicColor -> dynamicLightColorScheme(appContext)
            isDark -> darkColorScheme()
            else -> lightColorScheme()
        }
    }

    MaterialTheme(colorScheme = resolveScheme()) {
        val scheme = MaterialTheme.colorScheme
        VerticalScroll(Modifier.fillMaxSize().background(scheme.surface).safeDrawingPadding()) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(
                    "← Back",
                    style = TextStyle(fontSizeSp = 18f),
                    modifier = Modifier.padding(vertical = 12.dp).clickable { onBack() },
                )
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = scheme.surfaceContainerLow,
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                if (systemDark.value) "Theme (system: dark)"
                                else "Theme (system: light)",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Dynamic", style = MaterialTheme.typography.labelLarge)
                                Switch(
                                    checked = dynamicColor,
                                    onCheckedChange = { dynamicColor = it },
                                    enabled = Build.VERSION.SDK_INT >= 31,
                                )
                            }
                        }
                        Row(
                            Modifier.padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = themeMode == GalleryThemeMode.System,
                                onClick = { themeMode = GalleryThemeMode.System },
                                label = { Text("System") },
                            )
                            FilterChip(
                                selected = themeMode == GalleryThemeMode.Light,
                                onClick = { themeMode = GalleryThemeMode.Light },
                                label = { Text("Light") },
                            )
                            FilterChip(
                                selected = themeMode == GalleryThemeMode.Dark,
                                onClick = { themeMode = GalleryThemeMode.Dark },
                                label = { Text("Dark") },
                            )
                        }
                    }
                }
                GallerySection("Color roles") { ColorRolesGallery() }
                GallerySection("Typography") { TypographyGallery() }
                GallerySection("Buttons") { ButtonsGallery() }
                GallerySection("Cards & Chips") { CardsChipsGallery() }
                GallerySection("Surfaces, lists & progress") { SurfacesProgressGallery() }
                GallerySection("App bars, navigation & FAB") { AppBarsNavGallery() }
                GallerySection("Checkboxes & radio buttons") { SelectionGallery() }
                GallerySection("Tabs, segmented buttons & badges") { TabsBadgesGallery() }
                GallerySection("Text fields") { TextFieldsGallery() }
                GallerySection("Snackbars & banners") { SnackbarBannerGallery() }
                GallerySection("Pull to refresh") { PullToRefreshGallery() }
                GallerySection("Bottom sheets") { BottomSheetsGallery() }
                GallerySection("Sliders") { SlidersGallery() }
                GallerySection("Tooltips") { TooltipsGallery() }
                GallerySection("Icon buttons") { IconButtonsGallery() }
                GallerySection("Dialogs") { DialogsGallery() }
                GallerySection("Navigation rail, drawer & suite") { NavigationSuiteGallery() }
                // Catalog tasks add their section here, one line each.
            }
        }
    }
}

/** A titled section of the gallery. */
@Ui
internal fun GallerySection(@Once title: String, content: @Ui () -> Unit) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(top = 20.dp, bottom = 8.dp).semantics { heading() },
    )
    content()
}

@Ui
private fun ButtonsGallery() {
    var on by signal(true)
    var clicks by signal(0)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { clicks++ }) { Text("Filled") }
        FilledTonalButton(onClick = { clicks++ }) { Text("Tonal") }
        OutlinedButton(onClick = { clicks++ }) { Text("Outlined") }
    }
    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { clicks++ }) { Text("Text ($clicks)") }
        Button(onClick = {}, enabled = false) { Text("Disabled") }
        Switch(
            checked = on,
            onCheckedChange = { on = it },
            modifier = Modifier.contentDescription("Notifications"),
        )
    }
}
