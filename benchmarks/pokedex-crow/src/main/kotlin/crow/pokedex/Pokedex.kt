package crow.pokedex

import androidx.palette.graphics.Palette
import crow.inject.App
import crow.inject.AppGraph
import crow.inject.Inject
import crow.inject.InjectHost
import crow.inject.InjectedNavHost
import crow.inject.Provides
import crow.inject.Scoped
import crow.inject.Screen as DiScreen
import crow.inject.StateHolder
import crow.material3.ColorScheme
import crow.material3.HorizontalDivider
import crow.material3.IconButton
import crow.material3.MaterialTheme
import crow.material3.RadioButton
import crow.material3.Surface
import crow.material3.TextButton
import crow.material3.TopAppBar
import crow.material3.TopAppBarDefaults
import crow.material3.darkColorScheme
import crow.material3.lightColorScheme
import crow.query.LocalQueryClient
import crow.query.QueryClient
import crow.query.QueryPolicy
import crow.query.QueryResource
import crow.query.infiniteQuery
import crow.query.query
import crow.runtime.BackStack
import crow.runtime.CurrentEntry
import crow.runtime.Errored
import crow.runtime.Loading
import crow.runtime.ModalRoute
import crow.runtime.Once
import crow.runtime.Saver
import crow.runtime.Ui
import crow.runtime.navigator
import crow.runtime.savedBackStack
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Style
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.CircularProgress
import crow.ui.Column
import crow.ui.ContentScale
import crow.ui.FontWeight
import crow.ui.Image
import crow.ui.LazyVerticalGrid
import crow.ui.Modifier
import crow.ui.RadioGroup
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.TextStyle
import crow.ui.VerticalGradient
import crow.ui.VerticalScroll
import crow.ui.background
import crow.ui.clickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.shadow
import crow.ui.sharedElement
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.weight
import kotlin.time.Duration

// The Compose app's colors (core/designsystem/res/values/colors.xml), light and dark.
private const val Primary = 0xFFD53A47.toInt()
private const val White = 0xFFFFFFFF.toInt()

/** User-selected theme mode, matching `pokedex-compose`'s `UiTheme`. */
enum class UiTheme(val label: String) {
    FOLLOW_SYSTEM("Follow system"),
    DARK("Dark"),
    LIGHT("Light"),
}

/** Immutable color values for one theme (light or dark), from `pokedex-compose`'s `colors.xml`. */
data class ColorPalette(
    val background: Int,
    val text: Int,
    val secondaryText: Int,
    val divider: Int,
    val radioUnselected: Int,
)

val LightPalette =
    ColorPalette(
        background = 0xFFF4EBF4.toInt(),
        text = 0xFF000000.toInt(),
        secondaryText = 0xB3000000.toInt(),
        divider = 0x1F000000,
        radioUnselected = 0x8F000000.toInt(),
    )

val DarkPalette =
    ColorPalette(
        background = 0xFF2B292B.toInt(),
        text = 0xFFFFFFFF.toInt(),
        secondaryText = 0xB2FFFFFF.toInt(),
        divider = 0x33FFFFFF,
        radioUnselected = 0x8EFFFFFF.toInt(),
    )

/** Material 3 color schemes matching `pokedex-compose`'s light and dark palettes. */
val PokedexLightScheme: ColorScheme =
    lightColorScheme(
        primary = Primary,
        onPrimary = White,
        background = LightPalette.background,
        onBackground = LightPalette.text,
        surface = LightPalette.background,
        onSurface = LightPalette.text,
        onSurfaceVariant = LightPalette.radioUnselected,
        outlineVariant = LightPalette.divider,
    )

val PokedexDarkScheme: ColorScheme =
    darkColorScheme(
        primary = Primary,
        onPrimary = White,
        background = DarkPalette.background,
        onBackground = DarkPalette.text,
        surface = DarkPalette.background,
        onSurface = DarkPalette.text,
        onSurfaceVariant = DarkPalette.radioUnselected,
        outlineVariant = DarkPalette.divider,
    )

private val PokedexTopAppBarStyle: Style =
    TopAppBarDefaults.Container +
        style {
            background { MaterialTheme.colorScheme.primary }
            contentColor { MaterialTheme.colorScheme.onPrimary }
        }

/**
 * Theme colors, provided by [LocalColors] and read where needed (the Crow CompositionLocal).
 *
 * Each token is backed by a [signal] so switching themes updates only the color bindings that read
 * changed tokens in the draw phase without remounting any screen (keeping scroll position and
 * screen state intact).
 */
class PokedexColors(initial: ColorPalette = LightPalette) {
    private val backgroundSignal = signal(initial.background)
    var background: Int by backgroundSignal
        private set

    internal val backgroundRead: Read<Int>
        get() = backgroundSignal

    var text: Int by signal(initial.text)
        private set

    var secondaryText: Int by signal(initial.secondaryText)
        private set

    var divider: Int by signal(initial.divider)
        private set

    var radioUnselected: Int by signal(initial.radioUnselected)
        private set

    /** Switches all tokens to [palette]; unchanged tokens notify nobody. */
    fun apply(palette: ColorPalette) {
        background = palette.background
        text = palette.text
        secondaryText = palette.secondaryText
        divider = palette.divider
        radioUnselected = palette.radioUnselected
    }
}

val LocalColors = contextOf(PokedexColors(LightPalette))

/**
 * Reactive theme controller shared by [PokedexApp] and [SettingsDialog].
 *
 * Keeps [colors] synchronized with [uiTheme] and the system night-mode flag so switching themes
 * updates live color bindings in place without remounting the navigation tree.
 */
class ThemeState(
    initialTheme: UiTheme = UiTheme.FOLLOW_SYSTEM,
    initialSystemDark: Boolean = false,
    private val onThemeChanged: (UiTheme) -> Unit = {},
) {
    var uiTheme: UiTheme by signal(initialTheme)
        private set

    private var systemDark: Boolean by signal(initialSystemDark)

    /** Whether the resolved theme is currently dark. Tracked. */
    val isDark: Boolean
        get() =
            when (uiTheme) {
                UiTheme.FOLLOW_SYSTEM -> systemDark
                UiTheme.DARK -> true
                UiTheme.LIGHT -> false
            }

    /** Signal-backed colors provided through [LocalColors]. */
    val colors: PokedexColors = PokedexColors(if (isDark) DarkPalette else LightPalette)

    /** Selects [theme], persists it through [onThemeChanged], and applies the resolved palette. */
    fun select(theme: UiTheme) {
        if (uiTheme == theme) return
        uiTheme = theme
        onThemeChanged(theme)
        syncColors()
    }

    /** Updates whether the system is in night mode (from `Activity.onConfigurationChanged`). */
    fun onSystemDarkChanged(dark: Boolean) {
        if (systemDark == dark) return
        systemDark = dark
        syncColors()
    }

    private fun syncColors() {
        colors.apply(if (isDark) DarkPalette else LightPalette)
    }
}

private val TypeColors =
    mapOf(
            "bug" to 0xFF179A55,
            "dark" to 0xFF040706,
            "dragon" to 0xFF378A94,
            "electric" to 0xFFE0E64B,
            "fairy" to 0xFF9E1A44,
            "fire" to 0xFFB22328,
            "fighting" to 0xFF9F422A,
            "flying" to 0xFF90B1C5,
            "ghost" to 0xFF363069,
            "ice" to 0xFF7ECFF2,
            "poison" to 0xFF642785,
            "psychic" to 0xFFAC296B,
            "rock" to 0xFF4B190E,
            "steel" to 0xFF5C756D,
            "water" to 0xFF2648DC,
            "grass" to 0xFF007C42,
            "ground" to 0xFFAD7235,
        )
        .mapValues { it.value.toInt() }

sealed interface Screen

data object Home : Screen

data class Details(val pokemon: Pokemon) : Screen

data object Settings : Screen, ModalRoute

/** Routes as savable values (the compiler will generate this for data classes and objects). */
val ScreenSaver: Saver<Screen> =
    Saver(
        save = { s ->
            when (s) {
                Home -> "home"
                Settings -> "settings"
                is Details -> listOf("details", s.pokemon.id, s.pokemon.name)
            }
        },
        restore = { v ->
            when (v) {
                "settings" -> Settings
                is List<*> -> Details(Pokemon(v[1] as Int, v[2] as String))
                else -> Home
            }
        },
    )

/** Provides the app-scoped [QueryClient] shared by all Pokédex queries and prefetch calls. */
@Provides(App::class) fun provideQueryClient(): QueryClient = QueryClient()

/**
 * Root dependency graph for Pokédex (`docs/proposal/INJECT.md`).
 *
 * Aggregates [PokeApiRepository] (`@ContributesBinding`), [provideQueryClient] (`@Provides`),
 * [DetailsModel] (`@Scoped(Screen)`), and all `@Inject @Ui` screens into a generated
 * [crow.inject.RouteScreenRegistry] dispatched by [InjectedNavHost].
 */
@AppGraph(inputs = [ThemeState::class])
interface PokedexGraph {
    val queryClient: QueryClient
    val theme: ThemeState
    val repository: PokemonRepository
}

@Ui
fun PokedexApp(@Once graph: PokedexGraph) {
    val theme = graph.theme
    val client = graph.queryClient
    // Survives process death: the user comes back to the same screens.
    val stack = savedBackStack("main", Home, ScreenSaver)
    val colors = theme.colors
    InjectHost(graph) {
        MaterialTheme(colorScheme = if (theme.isDark) PokedexDarkScheme else PokedexLightScheme) {
            LocalQueryClient(client) {
                LocalColors(colors) {
                    Box(Modifier.fillMaxSize().background(colors.background)) {
                        InjectedNavHost(stack)
                    }
                }
            }
        }
    }
}

private data class PokemonPage(val items: List<Pokemon>, val pageSize: Int)

/**
 * The list: repository pages of [PokemonRepository.pageSize], the next one loaded as the end comes
 * near (the Compose app's threshold of 8 items). Pokédex data never changes, so it never goes
 * stale.
 */
private val PokemonPages =
    infiniteQuery(
        initialCursor = { _: PokemonRepository -> 0 },
        nextCursor = { page, pages -> if (page.items.size < page.pageSize) null else pages.size },
        policy = QueryPolicy(staleTime = Duration.INFINITE),
    ) { repo, page ->
        PokemonPage(repo.page(page), repo.pageSize)
    }

/** Cache key pairing the active [PokemonRepository] with the Pokémon name for graph isolation. */
internal data class DetailsQueryKey(val repo: PokemonRepository, val name: String)

/**
 * One Pokémon's details, cached: going back and forth between the grid and a details screen loads
 * each once.
 */
internal val PokemonDetails =
    query(QueryPolicy(staleTime = Duration.INFINITE)) { key: DetailsQueryKey ->
        key.repo.info(key.name)
    }

/**
 * Screen-scoped state holder for [DetailsScreen].
 *
 * Created by the generated screen graph for one [Details] back-stack entry, retained while dormant,
 * and cleared via [onCleared] after the screen's UI cleanups finish when popped.
 */
@Inject
@Scoped(DiScreen::class)
class DetailsModel(
    val route: Details,
    val repo: PokemonRepository,
    val client: QueryClient,
) : StateHolder() {
    /** Observed details query sharing [client]'s cache with [PokemonDetails.prefetch]. */
    val details: QueryResource<PokemonInfo> =
        LocalQueryClient(client) { PokemonDetails(DetailsQueryKey(repo, route.pokemon.name)) }

    /** `true` once [onCleared] has run after the screen left the back stack. */
    var cleared: Boolean = false
        private set

    init {
        detailsLifecycleObserver?.invoke("model:init:${route.pokemon.name}")
    }

    /** Retries loading the Pokémon details after a failure. */
    fun reload() {
        details.reload()
    }

    override fun onCleared() {
        cleared = true
        detailsLifecycleObserver?.invoke("model:cleared:${route.pokemon.name}")
    }
}

/** Optional test hooks (null in production, so zero allocations outside lifecycle tests). */
internal var detailsLifecycleObserver: ((String) -> Unit)? = null
internal var homeMountObserver: (() -> Unit)? = null

/** O(1) tail check so mounting a grid item doesn't scan the whole list via `indexOf`. */
internal fun isWithinLoadThreshold(
    items: List<Pokemon>,
    pokemonId: Int,
    threshold: Int = 8,
): Boolean {
    val start = (items.size - threshold).coerceAtLeast(0)
    for (i in start until items.size) {
        if (items[i].id == pokemonId) return true
    }
    return false
}

@Inject
@Ui
internal fun HomeScreen(
    @Once route: Home,
    @Once repo: PokemonRepository,
    @Once client: QueryClient,
) {
    val stack = navigator<Screen>()
    val colors = LocalColors.current
    homeMountObserver?.invoke()
    val pages = PokemonPages(repo)
    val items by { pages().flatMap { it.items } }
    // No background of its own: PokedexApp already paints the same color behind every screen.
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Text("Pokedex", style = TextStyle(fontSizeSp = 18f, fontWeight = FontWeight.Bold))
            },
            actions = {
                IconButton(onClick = { stack.push(Settings) }) {
                    Image(
                        R.drawable.ic_settings,
                        contentDescription = "Settings",
                        modifier = Modifier.size(24.dp),
                        contentScale = ContentScale.Fit,
                        crossfade = false,
                    )
                }
            },
            style = PokedexTopAppBarStyle,
        )
        Box(Modifier.fillMaxWidth().weight(1f)) {
            Errored(
                fallback = { error, retry ->
                    // pages is observed above the boundary (the spinner below reads it): retrying
                    // must reload it too.
                    Text(
                        "Couldn't load: ${error.message} (tap to retry)",
                        style = TextStyle(fontSizeSp = 14f, color = Primary),
                        modifier =
                            Modifier.padding(all = 24.dp).clickable {
                                pages.reload()
                                retry()
                            },
                    )
                }
            ) {
                Loading(
                    fallback = {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgress(color = Primary)
                        }
                    }
                ) {
                    LazyVerticalGrid(
                        items,
                        columns = 2,
                        key = { it.id },
                        modifier = Modifier.fillMaxSize().padding(all = 12.dp),
                        horizontalSpacing = 12.dp,
                        verticalSpacing = 12.dp,
                    ) { pokemon ->
                        if (isWithinLoadThreshold(items, pokemon.id)) pages.loadMore()
                        PokemonCard(pokemon, repo, client, stack)
                    }
                }
            }
            if (pages.isLoadingMore)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgress(color = Primary)
                }
        }
    }
}

@Ui
private fun PokemonCard(
    @Once pokemon: Pokemon,
    @Once repo: PokemonRepository,
    @Once client: QueryClient,
    @Once stack: BackStack<Screen>,
) {
    val colors = LocalColors.current
    var paletteColor by signal<Int?>(null)
    Column(
        Modifier.fillMaxWidth()
            .shadow(4.dp, RoundedCornerShape(14.dp))
            .background(paletteColor ?: colors.background, RoundedCornerShape(14.dp))
            .clickable {
                // Start loading the details now: by the time the screen opens they are often there.
                PokemonDetails.prefetch(DetailsQueryKey(repo, pokemon.name), client)
                stack.push(Details(pokemon))
            }
    ) {
        Box(Modifier.fillMaxWidth().padding(top = 20.dp), contentAlignment = Alignment.Center) {
            Image(
                pokemon.imageUrl,
                contentDescription = pokemon.name,
                modifier = Modifier.size(120.dp).sharedElement("artwork-${pokemon.id}"),
                contentScale = ContentScale.Inside,
                allowHardware = false,
                onLoaded = { bitmap ->
                    Palette.from(bitmap).generate { p ->
                        p?.dominantSwatch?.rgb?.let { paletteColor = it }
                    }
                },
            )
        }
        // White on a light artwork color in dark mode, as in pokedex-compose (`colors.black` is
        // #ffffff in its dark theme): kept identical so the benchmark compares the same screen.
        Text(
            pokemon.name,
            style =
                TextStyle(
                    fontSizeSp = 16f,
                    color = colors.text,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                ),
            modifier = Modifier.fillMaxWidth().padding(all = 12.dp),
        )
    }
}

/**
 * Modal settings dialog matching `pokedex-compose`'s `feature/settings/PokedexSettings.kt`.
 *
 * Shown as a [ModalRoute] over [HomeScreen] so the grid stays mounted and keeps its scroll position
 * while themes switch live.
 */
@Inject
@Ui
internal fun SettingsDialog(@Once route: Settings, @Once theme: ThemeState) {
    val stack = navigator<Screen>()
    val entry = untrack { CurrentEntry.current }
    val dismiss = {
        if (entry != null) entry.finish() else stack.pop()
        Unit
    }
    Box(
        Modifier.fillMaxSize().background(0x66000000).clickable(dismiss),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier =
                Modifier.padding(horizontal = 32.dp)
                    .fillMaxWidth()
                    .clickable {}, // absorb taps inside the card so only scrim taps dismiss
            shape = RoundedCornerShape(32.dp),
            color = MaterialTheme.colorScheme.background,
            shadowElevation = 6.dp,
        ) {
            Column(Modifier.fillMaxWidth().padding(all = 32.dp)) {
                Text(
                    "Settings",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.fillMaxWidth(),
                )
                Box(Modifier.height(24.dp))
                HorizontalDivider()
                Box(Modifier.height(24.dp))
                Text(
                    "Theme",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.fillMaxWidth(),
                )
                Box(Modifier.height(16.dp))
                RadioGroup(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    for (option in UiTheme.entries) {
                        ThemeOptionRow(
                            label = option.label,
                            selected = theme.uiTheme == option,
                            onSelect = { theme.select(option) },
                        )
                    }
                }
                Box(Modifier.height(24.dp))
                HorizontalDivider()
                Box(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = dismiss) {
                        Text("OK")
                    }
                }
            }
        }
    }
}

@Ui
private fun ThemeOptionRow(@Once label: String, selected: Boolean, @Once onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onSelect).padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Inject
@Ui
internal fun DetailsScreen(@Once route: Details, @Once model: DetailsModel) {
    val pokemon = route.pokemon
    val stack = navigator<Screen>()
    val colors = LocalColors.current
    detailsLifecycleObserver?.let { observer ->
        onCleanup { observer("ui:cleanup:${pokemon.name}") }
    }
    var paletteGradient by signal<VerticalGradient?>(null)
    VerticalScroll(Modifier.background(colors.background)) {
        Box(
            Modifier.fillMaxWidth()
                .height(290.dp)
                .shadow(9.dp, RoundedCornerShape(bottomStart = 64.dp, bottomEnd = 64.dp))
                .background(
                    paletteGradient ?: VerticalGradient(colors.background, colors.background),
                    RoundedCornerShape(bottomStart = 64.dp, bottomEnd = 64.dp),
                )
        ) {
            Row(
                Modifier.fillMaxWidth().statusBarsPadding().padding(all = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "←  ${pokemon.name}",
                    style =
                        TextStyle(fontSizeSp = 18f, color = White, fontWeight = FontWeight.Bold),
                    modifier = Modifier.clickable { stack.pop() },
                )
                Text(
                    "#%03d".format(pokemon.id),
                    style =
                        TextStyle(fontSizeSp = 18f, color = White, fontWeight = FontWeight.Bold),
                )
            }
            Box(
                Modifier.fillMaxWidth().height(290.dp).padding(top = 80.dp),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    pokemon.imageUrl,
                    contentDescription = pokemon.name,
                    modifier = Modifier.size(190.dp).sharedElement("artwork-${pokemon.id}"),
                    contentScale = ContentScale.Inside,
                    allowHardware = false,
                    onLoaded = { bitmap ->
                        Palette.from(bitmap).generate { p ->
                            val dominant = p?.dominantSwatch?.rgb ?: return@generate
                            paletteGradient =
                                VerticalGradient(dominant, p.lightVibrantSwatch?.rgb ?: dominant)
                        }
                    },
                )
            }
        }
        Text(
            pokemon.name,
            style =
                TextStyle(
                    fontSizeSp = 36f,
                    color = colors.text,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                ),
            modifier = Modifier.fillMaxWidth().padding(top = 24.dp),
        )
        Errored(
            fallback = { error, retry ->
                Text(
                    "Couldn't load: ${error.message} (tap to retry)",
                    style = TextStyle(fontSizeSp = 14f, color = Primary),
                    modifier =
                        Modifier.padding(all = 24.dp).clickable {
                            model.reload()
                            retry()
                        },
                )
            }
        ) {
            Loading(
                fallback = {
                    Box(
                        Modifier.fillMaxWidth().padding(all = 48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgress(color = Primary)
                    }
                }
            ) {
                DetailsInfo(untrack { model.details.value })
            }
        }
    }
}

@Ui
private fun DetailsInfo(@Once info: PokemonInfo) {
    val colors = LocalColors.current
    Row(
        Modifier.fillMaxWidth().padding(top = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(22.dp, Arrangement.Center),
    ) {
        for (type in info.types) {
            Text(
                type,
                style =
                    TextStyle(
                        fontSizeSp = 16f,
                        color = White,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    ),
                modifier =
                    Modifier.background(TypeColors[type] ?: Primary, RoundedCornerShape(64.dp))
                        .padding(horizontal = 40.dp, vertical = 4.dp),
            )
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 24.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        InfoItem(info.weightString, "Weight")
        InfoItem(info.heightString, "Height")
    }
    Text(
        "Base Stats",
        style =
            TextStyle(
                fontSizeSp = 21f,
                color = colors.text,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            ),
        modifier = Modifier.fillMaxWidth().padding(top = 32.dp, bottom = 16.dp),
    )
    StatRow("HP", info.hp, 300, 0xFFD53A47.toInt())
    StatRow("ATK", info.attack, 300, 0xFFFFA726.toInt())
    StatRow("DEF", info.defense, 300, 0xFF2196F3.toInt())
    StatRow("SPD", info.speed, 300, 0xFF90A4AE.toInt())
    StatRow("EXP", info.exp, 1000, 0xFF388E3C.toInt())
    Box(Modifier.height(32.dp))
}

@Ui
private fun InfoItem(@Once title: String, @Once label: String) {
    val colors = LocalColors.current
    Column {
        Text(
            title,
            style =
                TextStyle(
                    fontSizeSp = 21f,
                    color = colors.text,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                ),
        )
        Text(
            label,
            style =
                TextStyle(
                    fontSizeSp = 12f,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                ),
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Ui
private fun StatRow(@Once label: String, @Once value: Int, @Once max: Int, @Once color: Int) {
    val colors = LocalColors.current
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(
            label,
            style =
                TextStyle(
                    fontSizeSp = 12f,
                    color = colors.secondaryText,
                    fontWeight = FontWeight.Bold,
                ),
            modifier = Modifier.padding(start = 32.dp).size(width = 48.dp, height = 18.dp),
        )
        // The label sits inside the bar when it fits, after it otherwise (the Compose bar decides
        // from measured sizes; here from the fraction). The Compose bar also animates its fill.
        val fraction = if (max <= 0) 0f else (value.toFloat() / max).coerceIn(0f, 1f)
        val label = "$value/$max"
        Box(
            Modifier.weight(1f)
                .padding(horizontal = 16.dp)
                .height(18.dp)
                .background(White, RoundedCornerShape(64.dp))
        ) {
            if (fraction >= 0.3f) {
                Row(
                    Modifier.fillMaxWidth(fraction)
                        .height(18.dp)
                        .background(color, RoundedCornerShape(64.dp)),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Text(
                        label,
                        style = TextStyle(fontSizeSp = 12f, color = White),
                        modifier = Modifier.padding(end = 12.dp),
                    )
                }
            } else {
                Row(Modifier.fillMaxWidth()) {
                    Box(
                        Modifier.fillMaxWidth(fraction)
                            .height(18.dp)
                            .background(color, RoundedCornerShape(64.dp))
                    )
                    Text(
                        label,
                        style = TextStyle(fontSizeSp = 12f, color = colors.text),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
        }
    }
}
