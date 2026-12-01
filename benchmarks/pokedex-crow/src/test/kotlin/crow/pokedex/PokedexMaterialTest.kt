package crow.pokedex

import crow.inject.createGraph
import crow.query.QueryClient
import crow.signals.untrack
import crow.ui.node.LNode
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PokedexMaterialTest {

    @Test
    fun topAppBarOpensSettingsDialogAndOkDismisses() {
        val theme = ThemeState(UiTheme.FOLLOW_SYSTEM, initialSystemDark = false)
        val client = QueryClient()
        try {
            createGraph<PokedexGraph>(theme) {
                    replace<QueryClient>(client)
                }
                .use { graph ->
                    headless {
                        PokedexApp(graph)
                    }
                        .use { app ->
                            app.frames(4)
                            assertNotNull(
                                app.findOrNull("Pokedex"),
                                "TopAppBar title should be visible",
                            )
                            assertNotNull(
                                app.findOrNull("Settings"),
                                "Settings action should be visible",
                            )
                            assertNull(
                                app.findOrNull("Theme"),
                                "Settings dialog should start closed",
                            )

                            app.tap("Settings")
                            app.frames(10)
                            assertNotNull(app.findOrNull("Theme"), "Settings dialog should open")
                            assertNotNull(app.findOrNull("Follow system"))
                            assertNotNull(app.findOrNull("Dark"))
                            assertNotNull(app.findOrNull("Light"))
                            assertNotNull(app.findOrNull("OK"))

                            app.tap("OK")
                            app.frames(20)
                            assertNull(
                                app.findOrNull("Theme"),
                                "Tapping OK should dismiss Settings dialog",
                            )
                        }
                }
        } finally {
            client.close()
        }
    }

    @Test
    fun settingsDialogRadioButtonsSwitchThemeLive() {
        val persisted = mutableListOf<UiTheme>()
        val theme =
            ThemeState(
                initialTheme = UiTheme.FOLLOW_SYSTEM,
                initialSystemDark = false,
                onThemeChanged = { persisted += it },
            )
        val client = QueryClient()
        try {
            createGraph<PokedexGraph>(theme) {
                    replace<QueryClient>(client)
                }
                .use { graph ->
                    headless {
                        PokedexApp(graph)
                    }
                        .use { app ->
                            app.frames(4)
                            app.tap("Settings")
                            app.frames(10)

                            // Verify Material RadioGroup and RadioButton roles are present in the
                            // node tree.
                            assertEquals(
                                1,
                                app.findAll { it.role == LNode.ROLE_RADIO_GROUP }.size,
                                "Settings options should be inside a RadioGroup",
                            )
                            assertEquals(
                                UiTheme.entries.size,
                                app.findAll { it.role == LNode.ROLE_RADIO }.size,
                                "One RadioButton per UiTheme",
                            )

                            app.tap("Dark")
                            app.frames(10)
                            assertEquals(UiTheme.DARK, untrack { theme.uiTheme })
                            assertTrue(untrack { theme.isDark })
                            assertEquals(
                                DarkPalette.background,
                                untrack { theme.colors.background },
                            )

                            app.tap("Light")
                            app.frames(10)
                            assertEquals(UiTheme.LIGHT, untrack { theme.uiTheme })
                            assertFalse(untrack { theme.isDark })
                            assertEquals(
                                LightPalette.background,
                                untrack { theme.colors.background },
                            )

                            app.tap("Follow system")
                            app.frames(10)
                            assertEquals(UiTheme.FOLLOW_SYSTEM, untrack { theme.uiTheme })
                            assertEquals(
                                listOf(UiTheme.DARK, UiTheme.LIGHT, UiTheme.FOLLOW_SYSTEM),
                                persisted,
                            )
                        }
                }
        } finally {
            client.close()
        }
    }

    @Test
    fun loadThresholdMatchesTailItems() {
        val empty = emptyList<Pokemon>()
        assertFalse(isWithinLoadThreshold(empty, 1))

        val shortList = (1..5).map { Pokemon(it, "P$it") }
        assertTrue(isWithinLoadThreshold(shortList, 1))
        assertTrue(isWithinLoadThreshold(shortList, 5))
        assertFalse(isWithinLoadThreshold(shortList, 99))

        val page = (1..20).map { Pokemon(it, "P$it") }
        assertFalse(isWithinLoadThreshold(page, 1))
        assertFalse(isWithinLoadThreshold(page, 12))
        assertTrue(isWithinLoadThreshold(page, 13))
        assertTrue(isWithinLoadThreshold(page, 20))

        // Non-contiguous IDs (e.g. PokeAPI regional forms >= 10001).
        val sparse = (1..15).map { Pokemon(it, "P$it") } + listOf(Pokemon(10001, "Form"))
        assertTrue(isWithinLoadThreshold(sparse, 10001))
        assertFalse(isWithinLoadThreshold(sparse, 8))
        assertTrue(isWithinLoadThreshold(sparse, 9))
    }
}
