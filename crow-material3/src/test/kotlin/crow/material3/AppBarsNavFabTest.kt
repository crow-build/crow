package crow.material3

import crow.color.withAlpha
import crow.runtime.Ui
import crow.runtime.UiRegion
import crow.runtime.UiScope
import crow.runtime.invokeUi
import crow.signals.flush
import crow.signals.renderEffect
import crow.signals.root
import crow.style.Interaction
import crow.style.contentColor
import crow.style.style
import kotlin.test.Test
import kotlin.test.assertEquals

class AppBarsNavFabTest {
    private object TestScope : UiScope {
        override fun openRegion(): UiRegion = error("regions not used in token tests")
    }

    private fun mount(content: @Ui () -> Unit) {
        invokeUi(content, TestScope)
    }

    @Test
    fun topAppBarContentColorsFollowThemeSwitch() = root { dispose ->
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val scheme = lightColorScheme()
        val dark = darkColorScheme()
        val titleColors = ArrayList<Int>()
        val actionColors = ArrayList<Int>()

        mount {
            MaterialTheme(colorScheme = scheme) {
                val titleRead = TopAppBarDefaults.Container.contentColor(null)
                val actionRead = TopAppBarDefaults.ActionContent.contentColor(null)
                renderEffect({ titleRead.value }) { c, _ -> titleColors += c }
                renderEffect({ actionRead.value }) { c, _ -> actionColors += c }
            }
        }
        flush()
        scheme.applyFrom(dark)
        flush()

        assertEquals(listOf(lightColorScheme().onSurface, dark.onSurface), titleColors)
        assertEquals(
            listOf(lightColorScheme().onSurfaceVariant, dark.onSurfaceVariant),
            actionColors,
        )
        dispose()
    }

    @Test
    fun navigationBarItemAndLabelContentColorsFollowSelectedDisabledAndTheme() = root { dispose ->
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val light = lightColorScheme()
        val dark = darkColorScheme()
        val scheme = lightColorScheme()
        val interaction = Interaction()
        var iconColor = 0
        var labelColor = 0

        mount {
            MaterialTheme(colorScheme = scheme) {
                val iconRead = NavigationBarDefaults.Item.contentColor(interaction)
                val labelRead = NavigationBarDefaults.Label.contentColor(interaction)
                renderEffect({ iconRead.value }) { c, _ -> iconColor = c }
                renderEffect({ labelRead.value }) { c, _ -> labelColor = c }
            }
        }
        flush()
        assertEquals(light.onSurfaceVariant, iconColor)
        assertEquals(light.onSurfaceVariant, labelColor)

        interaction.set(Interaction.SELECTED, true)
        flush()
        assertEquals(light.onSecondaryContainer, iconColor)
        assertEquals(light.onSurface, labelColor)

        // Disabled wins over selected (state precedence).
        interaction.set(Interaction.DISABLED, true)
        flush()
        assertEquals(light.onSurface.withAlpha(0.38f), iconColor)
        assertEquals(light.onSurface.withAlpha(0.38f), labelColor)

        // Theme switch updates selected colors in place.
        interaction.set(Interaction.DISABLED, false)
        scheme.applyFrom(dark)
        flush()
        assertEquals(dark.onSecondaryContainer, iconColor)
        assertEquals(dark.onSurface, labelColor)
        dispose()
    }

    @Test
    fun fabContentColorsFollowDisabledAndThemeAndComposeWithOverrides() = root { dispose ->
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val light = lightColorScheme()
        val dark = darkColorScheme()
        val scheme = lightColorScheme()
        val interaction = Interaction()
        var standardColor = 0
        var customColor = 0

        val tertiaryFab =
            FloatingActionButtonDefaults.Standard +
                style {
                    background { MaterialTheme.colorScheme.tertiaryContainer }
                    contentColor { MaterialTheme.colorScheme.onTertiaryContainer }
                }

        mount {
            MaterialTheme(colorScheme = scheme) {
                val stdRead = FloatingActionButtonDefaults.Standard.contentColor(interaction)
                val customRead = tertiaryFab.contentColor(interaction)
                renderEffect({ stdRead.value }) { c, _ -> standardColor = c }
                renderEffect({ customRead.value }) { c, _ -> customColor = c }
            }
        }
        flush()
        assertEquals(light.onPrimaryContainer, standardColor)
        assertEquals(light.onTertiaryContainer, customColor)

        interaction.set(Interaction.DISABLED, true)
        flush()
        assertEquals(light.onSurface.withAlpha(0.38f), standardColor)
        // Composed style inherits disabled contentColor from Standard.
        assertEquals(light.onSurface.withAlpha(0.38f), customColor)

        interaction.set(Interaction.DISABLED, false)
        scheme.applyFrom(dark)
        flush()
        assertEquals(dark.onPrimaryContainer, standardColor)
        assertEquals(dark.onTertiaryContainer, customColor)
        dispose()
    }
}
