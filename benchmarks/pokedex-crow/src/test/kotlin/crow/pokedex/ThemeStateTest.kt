package crow.pokedex

import crow.runtime.ModalRoute
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.renderEffect
import crow.signals.root
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ThemeStateTest {
    private lateinit var previousScheduler: Scheduler

    @BeforeTest
    fun setUp() {
        previousScheduler = Reactivity.scheduler
        Reactivity.scheduler = Scheduler.Manual
    }

    @AfterTest
    fun tearDown() {
        Reactivity.scheduler = previousScheduler
    }

    @Test
    fun initialPaletteResolvesFromThemeAndSystemMode() {
        val followLight = ThemeState(UiTheme.FOLLOW_SYSTEM, initialSystemDark = false)
        assertFalse(followLight.isDark)
        assertEquals(LightPalette.background, followLight.colors.background)
        assertEquals(LightPalette.text, followLight.colors.text)

        val followDark = ThemeState(UiTheme.FOLLOW_SYSTEM, initialSystemDark = true)
        assertTrue(followDark.isDark)
        assertEquals(DarkPalette.background, followDark.colors.background)
        assertEquals(DarkPalette.text, followDark.colors.text)

        val forcedDark = ThemeState(UiTheme.DARK, initialSystemDark = false)
        assertTrue(forcedDark.isDark)
        assertEquals(DarkPalette.background, forcedDark.colors.background)

        val forcedLight = ThemeState(UiTheme.LIGHT, initialSystemDark = true)
        assertFalse(forcedLight.isDark)
        assertEquals(LightPalette.background, forcedLight.colors.background)
    }

    @Test
    fun switchingThemesNotifiesOnlyChangedColorBindings() {
        val persisted = mutableListOf<UiTheme>()
        val theme =
            ThemeState(
                initialTheme = UiTheme.FOLLOW_SYSTEM,
                initialSystemDark = false,
                onThemeChanged = { persisted += it },
            )
        val observedBackgrounds = mutableListOf<Int>()
        val observedThemes = mutableListOf<UiTheme>()

        val dispose = root { dispose ->
            renderEffect({ theme.colors.background }) { bg, _ -> observedBackgrounds += bg }
            renderEffect({ theme.uiTheme }) { t, _ -> observedThemes += t }
            dispose
        }
        try {
            assertEquals(listOf(LightPalette.background), observedBackgrounds)
            assertEquals(listOf(UiTheme.FOLLOW_SYSTEM), observedThemes)

            // Follow system (light) -> Light: radio selection changes, palette values do not.
            theme.select(UiTheme.LIGHT)
            flush()
            assertEquals(listOf(LightPalette.background), observedBackgrounds)
            assertEquals(listOf(UiTheme.FOLLOW_SYSTEM, UiTheme.LIGHT), observedThemes)
            assertEquals(listOf(UiTheme.LIGHT), persisted)

            // Re-selecting the active theme is a no-op.
            theme.select(UiTheme.LIGHT)
            flush()
            assertEquals(listOf(UiTheme.LIGHT), persisted)

            // Light -> Dark: both selection and color bindings update in one flush.
            theme.select(UiTheme.DARK)
            flush()
            assertEquals(
                listOf(LightPalette.background, DarkPalette.background),
                observedBackgrounds,
            )
            assertEquals(DarkPalette.text, theme.colors.text)
            assertEquals(DarkPalette.secondaryText, theme.colors.secondaryText)
            assertEquals(DarkPalette.divider, theme.colors.divider)
            assertEquals(DarkPalette.radioUnselected, theme.colors.radioUnselected)
            assertEquals(listOf(UiTheme.LIGHT, UiTheme.DARK), persisted)
        } finally {
            dispose()
        }
    }

    @Test
    fun systemNightModeChangesApplyOnlyWhenFollowingSystem() {
        val theme = ThemeState(UiTheme.FOLLOW_SYSTEM, initialSystemDark = false)
        val observedBackgrounds = mutableListOf<Int>()

        val dispose = root { dispose ->
            renderEffect({ theme.colors.background }) { bg, _ -> observedBackgrounds += bg }
            dispose
        }
        try {
            theme.onSystemDarkChanged(true)
            flush()
            assertTrue(theme.isDark)
            assertEquals(
                listOf(LightPalette.background, DarkPalette.background),
                observedBackgrounds,
            )

            // Explicit Light ignores subsequent system mode flips.
            theme.select(UiTheme.LIGHT)
            flush()
            assertEquals(
                listOf(LightPalette.background, DarkPalette.background, LightPalette.background),
                observedBackgrounds,
            )

            theme.onSystemDarkChanged(false)
            theme.onSystemDarkChanged(true)
            flush()
            assertFalse(theme.isDark)
            assertEquals(3, observedBackgrounds.size)

            // Returning to Follow system picks up the latest system night-mode flag.
            theme.select(UiTheme.FOLLOW_SYSTEM)
            flush()
            assertTrue(theme.isDark)
            assertEquals(DarkPalette.background, theme.colors.background)
        } finally {
            dispose()
        }
    }

    @Test
    fun settingsRouteIsModal() {
        val route: Screen = Settings
        assertTrue(route is ModalRoute)
    }
}
