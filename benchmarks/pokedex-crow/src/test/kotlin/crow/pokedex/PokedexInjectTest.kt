package crow.pokedex

import crow.inject.createGraph
import crow.signals.SignalInspection
import crow.signals.subscriberCount
import crow.signals.untrack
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
class PokedexInjectTest {

    private class FakePokemonRepository : PokemonRepository {
        override val pageSize: Int = 20

        val pageRequests = mutableListOf<Int>()
        val infoRequests = mutableListOf<String>()

        private val roster =
            listOf(
                Pokemon(1, "Bulbasaur"),
                Pokemon(4, "Charmander"),
                Pokemon(7, "Squirtle"),
                Pokemon(25, "Pikachu"),
            )

        private val detailsByName =
            mapOf(
                "Bulbasaur" to
                    PokemonInfo(
                        id = 1,
                        name = "Bulbasaur",
                        heightDm = 7,
                        weightHg = 69,
                        types = listOf("grass", "poison"),
                        hp = 45,
                        attack = 49,
                        defense = 49,
                        speed = 45,
                        exp = 64,
                    ),
                "Charmander" to
                    PokemonInfo(
                        id = 4,
                        name = "Charmander",
                        heightDm = 6,
                        weightHg = 85,
                        types = listOf("fire"),
                        hp = 39,
                        attack = 52,
                        defense = 43,
                        speed = 65,
                        exp = 62,
                    ),
                "Squirtle" to
                    PokemonInfo(
                        id = 7,
                        name = "Squirtle",
                        heightDm = 5,
                        weightHg = 90,
                        types = listOf("water"),
                        hp = 44,
                        attack = 48,
                        defense = 65,
                        speed = 43,
                        exp = 63,
                    ),
                "Pikachu" to
                    PokemonInfo(
                        id = 25,
                        name = "Pikachu",
                        heightDm = 4,
                        weightHg = 60,
                        types = listOf("electric"),
                        hp = 35,
                        attack = 55,
                        defense = 40,
                        speed = 90,
                        exp = 112,
                    ),
            )

        override suspend fun page(index: Int): List<Pokemon> {
            pageRequests += index
            return if (index == 0) roster else emptyList()
        }

        override suspend fun info(name: String): PokemonInfo {
            infoRequests += name
            return detailsByName[name] ?: error("Unknown test pokemon: $name")
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun homeRendersFakedCardsNavigatesToDetailsWithStateHolderAndDisposesCleanly() {
        val fakeRepo = FakePokemonRepository()
        val theme = ThemeState(UiTheme.FOLLOW_SYSTEM, initialSystemDark = false)
        val lifecycleEvents = mutableListOf<String>()
        detailsLifecycleObserver = { lifecycleEvents += it }

        try {
            assertEquals(0, subscriberCount(theme.colors.backgroundRead))

            createGraph<PokedexGraph>(theme) {
                    replace<PokemonRepository>(fakeRepo)
                }
                .use { graph ->
                    try {
                        assertTrue(
                            graph.repository === fakeRepo,
                            "replace<PokemonRepository> should inject fake repo",
                        )

                        headless {
                            PokedexApp(graph)
                        }
                            .use { app ->
                                // Allow async query load from FakePokemonRepository to land and lay
                                // out.
                                app.frames(12)

                                assertTrue(
                                    subscriberCount(theme.colors.backgroundRead) > 0,
                                    "Mounted tree should subscribe to theme colors",
                                )
                                assertEquals(
                                    listOf(0),
                                    fakeRepo.pageRequests,
                                    "Home should load page 0 from FakePokemonRepository",
                                )
                                assertNotNull(
                                    app.findOrNull("Bulbasaur"),
                                    "Bulbasaur card should render on HomeScreen",
                                )
                                assertNotNull(
                                    app.findOrNull("Pikachu"),
                                    "Pikachu card should render on HomeScreen",
                                )

                                // Tap Pikachu -> InjectedNavHost dispatches DetailsScreen + creates
                                // DetailsModel.
                                app.tap("Pikachu")
                                app.frames(20)

                                assertNotNull(
                                    app.findOrNull("#025"),
                                    "DetailsScreen header should show Pikachu's id",
                                )
                                assertNotNull(
                                    app.findOrNull("electric"),
                                    "DetailsScreen should render faked type from DetailsModel",
                                )
                                assertNotNull(
                                    app.findOrNull("6.0 KG"),
                                    "DetailsScreen should render faked weight",
                                )
                                assertNotNull(
                                    app.findOrNull("0.4 M"),
                                    "DetailsScreen should render faked height",
                                )
                                assertNotNull(
                                    app.findOrNull("35/300"),
                                    "DetailsScreen should render faked HP stat",
                                )
                                assertNotNull(
                                    app.findOrNull("112/1000"),
                                    "DetailsScreen should render faked EXP stat",
                                )
                                assertEquals(
                                    listOf("Pikachu"),
                                    fakeRepo.infoRequests,
                                    "Prefetch + DetailsModel should deduplicate info fetch",
                                )
                                assertEquals(listOf("model:init:Pikachu"), lifecycleEvents)

                                // Back pops DetailsScreen: UI cleanup MUST run before
                                // DetailsModel.onCleared().
                                assertTrue(
                                    app.back(),
                                    "Back press on DetailsScreen should pop back to HomeScreen",
                                )
                                app.settle()

                                assertNotNull(
                                    app.findOrNull("Bulbasaur"),
                                    "Back should return to HomeScreen",
                                )
                                assertNull(
                                    app.findOrNull("Base Stats"),
                                    "DetailsScreen should no longer be visible",
                                )
                                assertEquals(
                                    listOf(
                                        "model:init:Pikachu",
                                        "ui:cleanup:Pikachu",
                                        "model:cleared:Pikachu",
                                    ),
                                    lifecycleEvents,
                                    "UI cleanups must run strictly before DetailsModel.onCleared()",
                                )
                            }
                    } finally {
                        graph.queryClient.close()
                    }
                }

            // Zero reactive leaks after HeadlessApp + PokedexGraph teardown.
            assertEquals(
                0,
                subscriberCount(theme.colors.backgroundRead),
                "No reactive subscribers may leak after teardown",
            )
        } finally {
            detailsLifecycleObserver = null
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun settingsModalSwitchesThemeLiveWithoutRemountingHomeScreen() {
        val fakeRepo = FakePokemonRepository()
        val theme = ThemeState(UiTheme.FOLLOW_SYSTEM, initialSystemDark = false)
        var homeMounts = 0
        homeMountObserver = { homeMounts++ }

        try {
            createGraph<PokedexGraph>(theme) {
                    replace<PokemonRepository>(fakeRepo)
                }
                .use { graph ->
                    try {
                        headless {
                            PokedexApp(graph)
                        }
                            .use { app ->
                                app.frames(12)
                                assertEquals(
                                    1,
                                    homeMounts,
                                    "HomeScreen should mount exactly once initially",
                                )
                                assertNotNull(
                                    app.findOrNull("Charmander"),
                                    "Faked cards should be visible on HomeScreen",
                                )

                                // Open modal SettingsDialog over HomeScreen.
                                app.tap("Settings")
                                app.frames(12)
                                assertNotNull(
                                    app.findOrNull("Theme"),
                                    "SettingsDialog should open via RouteScreenRegistry",
                                )
                                assertEquals(
                                    1,
                                    homeMounts,
                                    "Opening Settings modal must not remount HomeScreen",
                                )

                                // Switch theme live: Dark -> Light -> Dark.
                                app.tap("Dark")
                                app.frames(10)
                                assertTrue(untrack { theme.isDark })
                                assertEquals(
                                    DarkPalette.background,
                                    untrack { theme.colors.background },
                                )
                                assertEquals(
                                    1,
                                    homeMounts,
                                    "Switching theme to Dark must not remount HomeScreen",
                                )

                                app.tap("Light")
                                app.frames(10)
                                assertFalse(untrack { theme.isDark })
                                assertEquals(
                                    LightPalette.background,
                                    untrack { theme.colors.background },
                                )
                                assertEquals(
                                    1,
                                    homeMounts,
                                    "Switching theme to Light must not remount HomeScreen",
                                )

                                // Dismiss modal and confirm HomeScreen is still the same single
                                // mount.
                                app.tap("OK")
                                app.frames(20)
                                assertNull(
                                    app.findOrNull("Theme"),
                                    "SettingsDialog should dismiss on OK",
                                )
                                assertNotNull(
                                    app.findOrNull("Charmander"),
                                    "HomeScreen should remain visible with faked cards",
                                )
                                assertEquals(
                                    1,
                                    homeMounts,
                                    "HomeScreen should never have remounted across modal open/theme switch/dismiss",
                                )
                            }
                    } finally {
                        graph.queryClient.close()
                    }
                }

            assertEquals(
                0,
                subscriberCount(theme.colors.backgroundRead),
                "No reactive subscribers may leak after teardown",
            )
        } finally {
            homeMountObserver = null
        }
    }
}
