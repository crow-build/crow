package crow.material3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.KeyEvent
import crow.color.withAlpha
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.style.Interaction
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Column
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.TooltipBase
import crow.ui.anchor
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.node.LNode
import crow.ui.size
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import crow.ui.tooltipTrigger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IconButtonsTest {

    private fun HeadlessApp.renderBitmap(): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        host.draw(Canvas(bitmap))
        return bitmap
    }

    @Test
    fun touchTargetIs48dpAround40dpContainer() {
        val scheme = lightColorScheme()
        var clicks = 0
        headless(widthDp = 120, heightDp = 120, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    FilledIconButton(onClick = { clicks++ }) {
                        Box(Modifier.size(24.dp).contentDescription("Add"))
                    }
                }
            }
            .use { app ->
                app.settle()
                val buttonBounds = app.findAll { it.role == LNode.ROLE_BUTTON }.single()
                // Touch target is 48 × 48 dp.
                assertEquals(48f, buttonBounds.width)
                assertEquals(48f, buttonBounds.height)

                // Container circle is 40 dp centered inside 48 dp (inset 4 px at density 1):
                // pixel at (24, 24) is inside the circle (primary), while pixels at (24, 2) and (2,
                // 24)
                // are in the 4 px touch-target rim (unfilled).
                val bmp = app.renderBitmap()
                assertEquals(scheme.primary, bmp.getPixel(24, 24))
                assertEquals(0, bmp.getPixel(24, 2))
                assertEquals(0, bmp.getPixel(2, 24))

                // Tapping inside the 4 dp rim still hits the 48 dp touch target.
                app.tap(24f, 2f)
                app.settle()
                assertEquals(1, clicks)
            }
    }

    @Test
    fun allFourButtonVariantsClickAndPropagateContentColor() {
        val scheme = lightColorScheme()
        var standard = 0
        var filled = 0
        var tonal = 0
        var outlined = 0
        var filledContentColor = 0
        var tonalContentColor = 0
        var outlinedContentColor = 0

        headless(widthDp = 300, heightDp = 100, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    Row {
                        IconButton(onClick = { standard++ }) {
                            Box(Modifier.size(24.dp).contentDescription("Standard"))
                        }
                        FilledIconButton(onClick = { filled++ }) {
                            filledContentColor = LocalContentColor.current?.value ?: 0
                            Box(Modifier.size(24.dp).contentDescription("Filled"))
                        }
                        FilledTonalIconButton(onClick = { tonal++ }) {
                            tonalContentColor = LocalContentColor.current?.value ?: 0
                            Box(Modifier.size(24.dp).contentDescription("Tonal"))
                        }
                        OutlinedIconButton(onClick = { outlined++ }) {
                            outlinedContentColor = LocalContentColor.current?.value ?: 0
                            Box(Modifier.size(24.dp).contentDescription("Outlined"))
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertEquals(scheme.onPrimary, filledContentColor)
                assertEquals(scheme.onSecondaryContainer, tonalContentColor)
                assertEquals(scheme.onSurfaceVariant, outlinedContentColor)

                app.tap("Standard")
                app.tap("Filled")
                app.tap("Tonal")
                app.tap("Outlined")
                app.settle()

                assertEquals(1, standard)
                assertEquals(1, filled)
                assertEquals(1, tonal)
                assertEquals(1, outlined)
            }
    }

    @Test
    fun togglesUpdateCheckedStateSemanticsAndColors() {
        val scheme = lightColorScheme()
        var standardOn by signal(false)
        var filledOn by signal(false)
        var tonalOn by signal(false)
        var outlinedOn by signal(false)
        val outlinedInteraction = Interaction()

        headless(widthDp = 300, heightDp = 100, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    Row {
                        IconToggleButton(
                            checked = standardOn,
                            onCheckedChange = { standardOn = it },
                        ) {
                            Box(Modifier.size(24.dp).contentDescription("StdToggle"))
                        }
                        FilledIconToggleButton(
                            checked = filledOn,
                            onCheckedChange = { filledOn = it },
                        ) {
                            Box(Modifier.size(24.dp).contentDescription("FilledToggle"))
                        }
                        FilledTonalIconToggleButton(
                            checked = tonalOn,
                            onCheckedChange = { tonalOn = it },
                        ) {
                            Box(Modifier.size(24.dp).contentDescription("TonalToggle"))
                        }
                        OutlinedIconToggleButton(
                            checked = outlinedOn,
                            onCheckedChange = { outlinedOn = it },
                            interaction = outlinedInteraction,
                        ) {
                            Box(Modifier.size(24.dp).contentDescription("OutlinedToggle"))
                        }
                    }
                }
            }
            .use { app ->
                app.settle()

                // Semantics: 4 checkbox nodes, all unchecked initially.
                assertEquals(4, app.findAll { it.role == LNode.ROLE_CHECKBOX }.size)
                assertEquals(
                    0,
                    app.findAll { it.role == LNode.ROLE_CHECKBOX && it.checked == LNode.CHECKED }
                        .size,
                )
                assertFalse(outlinedInteraction.has(Interaction.SELECTED))

                // Unchecked container colors: filled & tonal use surfaceContainerHighest, outlined
                // is transparent inside.
                val before = app.renderBitmap()
                assertEquals(scheme.surfaceContainerHighest, before.getPixel(48 + 24, 24))
                assertEquals(scheme.surfaceContainerHighest, before.getPixel(96 + 24, 24))
                assertEquals(0, before.getPixel(144 + 24, 24))

                // Toggle all four on.
                app.tap("StdToggle")
                app.tap("FilledToggle")
                app.tap("TonalToggle")
                app.tap("OutlinedToggle")
                app.settle()

                assertTrue(standardOn)
                assertTrue(filledOn)
                assertTrue(tonalOn)
                assertTrue(outlinedOn)
                assertTrue(outlinedInteraction.has(Interaction.SELECTED))
                assertEquals(
                    4,
                    app.findAll { it.role == LNode.ROLE_CHECKBOX && it.checked == LNode.CHECKED }
                        .size,
                )

                // Checked container colors: primary, secondaryContainer, inverseSurface.
                val after = app.renderBitmap()
                assertEquals(scheme.primary, after.getPixel(48 + 24, 24))
                assertEquals(scheme.secondaryContainer, after.getPixel(96 + 24, 24))
                assertEquals(scheme.inverseSurface, after.getPixel(144 + 24, 24))

                // Tap again to uncheck.
                app.tap("OutlinedToggle")
                app.settle()
                assertFalse(outlinedOn)
                assertEquals(
                    3,
                    app.findAll { it.role == LNode.ROLE_CHECKBOX && it.checked == LNode.CHECKED }
                        .size,
                )
            }
    }

    @Test
    fun disabledButtonsIgnoreTapsAndUseDisabledTokens() {
        val scheme = lightColorScheme()
        var clicks = 0
        var toggled = false
        var disabledContentColor = 0
        val btnInteraction = Interaction()
        val toggleInteraction = Interaction()

        headless(widthDp = 240, heightDp = 100, density = 1f) {
                MaterialTheme(colorScheme = scheme) {
                    Row {
                        FilledIconButton(
                            onClick = { clicks++ },
                            enabled = false,
                            interaction = btnInteraction,
                        ) {
                            disabledContentColor = LocalContentColor.current?.value ?: 0
                            Box(Modifier.size(24.dp).contentDescription("DisabledFilled"))
                        }
                        OutlinedIconToggleButton(
                            checked = true,
                            onCheckedChange = { toggled = true },
                            enabled = false,
                            interaction = toggleInteraction,
                        ) {
                            Box(Modifier.size(24.dp).contentDescription("DisabledOutlinedToggle"))
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertTrue(btnInteraction.has(Interaction.DISABLED))
                assertTrue(toggleInteraction.has(Interaction.DISABLED))
                assertEquals(scheme.onSurface.withAlpha(0.38f), disabledContentColor)

                // Disabled filled container uses onSurface at 12% (check alpha directly since Skia
                // premultiplies translucent pixels onto a transparent bitmap); disabled checked
                // outlined stays transparent inside.
                val bmp = app.renderBitmap()
                val disabledPixel = bmp.getPixel(24, 24)
                assertEquals(
                    Color.alpha(scheme.onSurface.withAlpha(0.12f)),
                    Color.alpha(disabledPixel),
                )
                assertEquals(0, bmp.getPixel(48 + 24, 24))

                app.tap("DisabledFilled")
                app.tap("DisabledOutlinedToggle")
                app.settle()
                assertEquals(0, clicks)
                assertFalse(toggled)
            }
    }

    @Test
    fun modifierOnTouchTargetSupportsTooltipTrigger() {
        val tip = crow.ui.TooltipState()
        val infoAnchor = AnchorRef()
        headless(widthDp = 240, heightDp = 180, density = 1f) {
                MaterialTheme {
                    Column {
                        IconButton(
                            onClick = {},
                            modifier = Modifier.anchor(infoAnchor).tooltipTrigger(tip),
                        ) {
                            Box(Modifier.size(24.dp).contentDescription("Info"))
                        }
                        TooltipBase(tip, infoAnchor) {
                            Text("More info")
                        }
                    }
                }
            }
            .use { app ->
                app.settle()
                assertNull(app.findOrNull("More info"))
                app.key(KeyEvent.KEYCODE_TAB)
                app.settle()
                assertTrue(tip.isVisible)
                assertNotNull(app.findOrNull("More info"), app.dump())
            }
    }

    @Test
    fun liveThemeSwitchRecolorsWithoutRemounting() {
        val light = lightColorScheme()
        val dark = darkColorScheme()
        var isDark by signal(false)
        var mounts = 0

        headless(widthDp = 100, heightDp = 100, density = 1f) {
                MaterialTheme(colorScheme = if (isDark) dark else light) {
                    FilledIconButton(onClick = {}) {
                        mounts++
                        Box(Modifier.size(24.dp).contentDescription("ThemeBtn"))
                    }
                }
            }
            .use { app ->
                app.settle()
                val lightPixel = app.renderBitmap().getPixel(24, 24)
                assertEquals(light.primary, lightPixel)
                assertEquals(1, mounts)

                isDark = true
                app.settle()
                val darkPixel = app.renderBitmap().getPixel(24, 24)
                assertEquals(dark.primary, darkPixel)
                assertNotEquals(lightPixel, darkPixel)
                assertEquals(1, mounts)
            }
    }
}
