package crow.showcase.explore

import crow.inject.inject
import crow.lens.Lens
import crow.lens.LensGlass
import crow.lens.TabBar
import crow.lens.TabItem
import crow.runtime.Once
import crow.runtime.TabSet
import crow.runtime.Ui
import crow.runtime.onBack
import crow.showcase.R
import crow.showcase.ShowcaseRoute
import crow.showcase.chrome.FloatingPillShape
import crow.showcase.data.ShowcaseStore
import crow.showcase.design.DesignStudio
import crow.showcase.glass.GlassShaderStudio
import crow.showcase.spatial.Spatial3DStudio
import crow.signals.currentCoroutineScope
import crow.signals.effect
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.ArrowForward
import crow.symbols.rounded.Bolt
import crow.symbols.rounded.Cloud
import crow.symbols.rounded.DarkMode
import crow.symbols.rounded.Dashboard
import crow.symbols.rounded.Equalizer
import crow.symbols.rounded.Forum
import crow.symbols.rounded.Layers
import crow.symbols.rounded.LightMode
import crow.symbols.rounded.Palette
import crow.symbols.rounded.Refresh
import crow.symbols.rounded.TouchApp
import crow.symbols.rounded.ViewCarousel
import crow.symbols.rounded.Waves
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Brush
import crow.ui.CircleShape
import crow.ui.CollapseMode
import crow.ui.Collapsible
import crow.ui.Column
import crow.ui.Edge
import crow.ui.FontWeight
import crow.ui.HapticType
import crow.ui.Icon
import crow.ui.Image
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.PullToRefreshBase
import crow.ui.PullToRefreshState
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScrollCoordination
import crow.ui.Spacer
import crow.ui.TabSetHost
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.VectorSymbol
import crow.ui.WindowInsetsType
import crow.ui.align
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.collapsible
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.hapticFeedback
import crow.ui.height
import crow.ui.padding
import crow.ui.sharedContainer
import crow.ui.size
import crow.ui.splashTarget
import crow.ui.statusBarsPadding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class ShowcaseTile(
    val id: String,
    val title: String,
    val subtitle: String,
    val badge: String,
    val icon: VectorSymbol,
    val colors: List<Int>,
    val action: () -> Unit,
)

/**
 * Root 4-tab showcase shell with a floating, interactive Liquid Glass [TabBar] positioned via
 * `Modifier.align(Alignment.BottomCenter)`.
 *
 * Uses [TabSet] + [TabSetHost] (`maxAlive = 4`) so tabs mount lazily on first visit and keep orb
 * positions, OKLCH sliders, and 3D deck state alive across tab switches. Pressing system Back on
 * any non-Home tab returns smoothly to `Explore` (tab `0`) instead of exiting the app.
 */
@Ui
internal fun MainShell(@Once onOpenStudio: (ShowcaseRoute) -> Unit) {
    val store = inject<ShowcaseStore>()
    val haptics = hapticFeedback()
    val tab by { store.selectedTab.value }

    val tabSet =
        TabSet(
            initial = listOf(0 to 0, 1 to 1, 2 to 2, 3 to 3),
            activeKey = store.selectedTab.peek(),
            maxAlive = 4,
        )
    effect({ store.selectedTab.value }) { idx, _ -> tabSet.activate(idx) }

    // Return to Explore tab on system Back instead of closing the app.
    onBack(enabled = { store.selectedTab.value != 0 }) {
        haptics.perform(HapticType.Light)
        store.selectedTab.value = 0
    }

    Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
        TabSetHost(tabSet = tabSet, modifier = Modifier.fillMaxSize()) { tabIdx, _ ->
            when (tabIdx) {
                0 ->
                    ExploreGallery(
                        onSwitchTab = { store.selectedTab.value = it },
                        onOpenStudio = onOpenStudio,
                    )
                1 -> Spatial3DStudio()
                2 -> GlassShaderStudio()
                else -> DesignStudio()
            }
        }

        // Floating interactive Liquid Glass TabBar anchored cleanly at BottomCenter.
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
            TabBar(
                items =
                    listOf(
                        TabItem("Explore", Symbols.Rounded.Dashboard),
                        TabItem("3D Stack", Symbols.Rounded.Layers),
                        TabItem("Glass", Symbols.Rounded.Bolt),
                        TabItem("Design", Symbols.Rounded.Palette),
                    ),
                selected = tab,
                onSelect = { next ->
                    haptics.perform(HapticType.Selection)
                    store.selectedTab.value = next
                },
            )
        }
    }
}

@Ui
private fun ExploreGallery(
    @Once onSwitchTab: (Int) -> Unit,
    @Once onOpenStudio: (ShowcaseRoute) -> Unit,
) {
    val store = inject<ShowcaseStore>()
    val haptics = hapticFeedback()
    val scope = currentCoroutineScope()
    val topBehavior = Collapsible()
    val refreshState = PullToRefreshState()
    val refreshing = signal(false)
    val refreshCount = signal(0)

    val tiles =
        listOf(
            ShowcaseTile(
                id = "3d-stack",
                title = "3D Stack & Spatial Nav",
                subtitle =
                    "Peel 3D depth cards, rotate a 3D cube, Cupertino parallax & Z-zoom — 1:1 with 1 finger.",
                badge = "SPATIAL 3D",
                icon = Symbols.Rounded.Layers,
                colors = listOf(0xFF312E81.toInt(), 0xFF7C3AED.toInt(), 0xFFEC4899.toInt()),
                action = { onSwitchTab(1) },
            ),
            ShowcaseTile(
                id = "liquid-glass",
                title = "Liquid Glass & AGSL",
                subtitle =
                    "Drag refractive orbs with 1 finger to melt like mercury & switch live glass presets.",
                badge = "GPU SHADERS",
                icon = Symbols.Rounded.Bolt,
                colors = listOf(0xFF0C4A6E.toInt(), 0xFF0891B2.toInt(), 0xFF6366F1.toInt()),
                action = { onSwitchTab(2) },
            ),
            ShowcaseTile(
                id = "parallax-scroll",
                title = "Parallax & Collapsible Bar",
                subtitle =
                    "Integrated full-bleed collapsing parallax hero, FloatingCollapsible & Pull-to-Refresh.",
                badge = "SCROLL CHOREOGRAPHY",
                icon = Symbols.Rounded.Waves,
                colors = listOf(0xFF0F172A.toInt(), 0xFF1D4ED8.toInt(), 0xFF06B6D4.toInt()),
                action = { onOpenStudio(ShowcaseRoute.ParallaxScroll) },
            ),
            ShowcaseTile(
                id = "carousel-physics",
                title = "3D Carousel & Physics",
                subtitle =
                    "HorizontalPager 3D tilt/depth/parallax, throwable 120 Hz spring puck & morphing bounds.",
                badge = "120 HZ MOTION",
                icon = Symbols.Rounded.ViewCarousel,
                colors = listOf(0xFF9D174D.toInt(), 0xFFE11D48.toInt(), 0xFFF97316.toInt()),
                action = { onOpenStudio(ShowcaseRoute.CarouselPhysics) },
            ),
            ShowcaseTile(
                id = "gestures-chat",
                title = "Reorder, Swipe & 1:1 IME",
                subtitle =
                    "1-finger drag-to-reorder with haptics, swipe-to-dismiss, pinch-3D & reverseLayout chat.",
                badge = "TOUCH & IME",
                icon = Symbols.Rounded.Forum,
                colors = listOf(0xFF065F46.toInt(), 0xFF059669.toInt(), 0xFF0EA5E9.toInt()),
                action = { onOpenStudio(ShowcaseRoute.GesturesChat) },
            ),
            ShowcaseTile(
                id = "overlays-tour",
                title = "Sheets, Dialogs & Spotlight",
                subtitle =
                    "Multi-detent draggable sheets, frosted glass dialogs, anchored balloons & spotlight tour.",
                badge = "OVERLAYS",
                icon = Symbols.Rounded.TouchApp,
                colors = listOf(0xFF78350F.toInt(), 0xFFD97706.toInt(), 0xFFEF4444.toInt()),
                action = { onOpenStudio(ShowcaseRoute.OverlaysTour) },
            ),
            ShowcaseTile(
                id = "design-color",
                title = "OKLCH Color, Symbols & Design Systems",
                subtitle =
                    "Live dynamic palette generator, kinetic variable Symbols & Owned vs Lens vs M3.",
                badge = "DESIGN SYSTEMS",
                icon = Symbols.Rounded.Palette,
                colors = listOf(0xFF581C87.toInt(), 0xFF9333EA.toInt(), 0xFF3B82F6.toInt()),
                action = { onSwitchTab(3) },
            ),
            ShowcaseTile(
                id = "data-device",
                title = "Live Weather, WAL & Haptics",
                subtitle =
                    "Open-Meteo HTTPS queries, crash-safe WAL persistence, Undo/FSM, DI scopes & haptics.",
                badge = "DATA & DEVICE",
                icon = Symbols.Rounded.Cloud,
                colors = listOf(0xFF1E293B.toInt(), 0xFF334155.toInt(), 0xFF0284C7.toInt()),
                action = { onOpenStudio(ShowcaseRoute.DataDevice) },
            ),
            ShowcaseTile(
                id = "agent-mixer",
                title = "Agent Mixer Console",
                subtitle =
                    "Stepped & continuous sliders, toggles, tabs, scrolling presets, secret API key & approval sheet.",
                badge = "AGENT BRIDGE",
                icon = Symbols.Rounded.Equalizer,
                colors = listOf(0xFF1E1B4B.toInt(), 0xFF4F46E5.toInt(), 0xFF06B6D4.toInt()),
                action = { onOpenStudio(ShowcaseRoute.AgentMixer) },
            ),
        )

    ScrollCoordination(Modifier.fillMaxSize()) {
        // Pull-to-refresh wrapping the scrolling showcase gallery
        PullToRefreshBase(
            isRefreshing = refreshing.value,
            onRefresh = {
                if (!refreshing.peek()) {
                    haptics.perform(HapticType.Success)
                    refreshing.value = true
                    scope.launch {
                        delay(450L)
                        refreshCount.value = refreshCount.peek() + 1
                        refreshing.value = false
                    }
                }
            },
            modifier = Modifier.fillMaxSize(),
            state = refreshState,
            indicator = { ptrState ->
                Box(
                    Modifier.align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 64.dp)
                        .graphicsLayer {
                            val p = ptrState.distanceFraction.coerceIn(0f, 1.5f)
                            alpha = (p * 1.4f).coerceIn(0f, 1f)
                            translationY = p * 52f
                            scale = (0.7f + 0.3f * p.coerceAtMost(1f))
                            rotation = p * 270f
                        }
                        .size(40.dp)
                        .glass(
                            style = { LensGlass.prominent(Lens.colors.accent) },
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Symbols.Rounded.Refresh, size = 20.dp, tint = 0xFFFFFFFF.toInt())
                }
            },
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 112.dp),
            ) {
                item(key = "top-inset-spacer") {
                    Spacer(Modifier.statusBarsPadding().height(118.dp))
                }
                if (refreshCount.value > 0) {
                    item(key = "refreshed-pill") {
                        Box(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Box(
                                Modifier.background(Lens.colors.card, RoundedCornerShape(999.dp))
                                    .border(1.dp, Lens.colors.border, RoundedCornerShape(999.dp))
                                    .padding(horizontal = 12.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    "Pull-to-Refresh triggered ${refreshCount.value}×",
                                    style = Lens.typography.caption1,
                                    color = Lens.colors.accent,
                                )
                            }
                        }
                    }
                }

                items(tiles, key = { it.id }) { tile ->
                    val shape = RoundedCornerShape(26.dp)
                    Box(
                        Modifier.fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 7.dp)
                            .clip(shape)
                            .background(Brush.linearGradient(tile.colors), shape)
                            .border(1.dp, 0x2EFFFFFF, shape)
                            .then(
                                if (tile.id == "parallax-scroll") {
                                    Modifier.sharedContainer(
                                        "studio-parallax",
                                        cornerRadius = 26.dp,
                                    )
                                } else {
                                    Modifier
                                }
                            )
                            .clickable {
                                haptics.perform(HapticType.Light)
                                tile.action()
                            }
                            .padding(20.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    Modifier.background(0x33000000, RoundedCornerShape(999.dp))
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    Text(
                                        tile.badge,
                                        style =
                                            TextStyle(
                                                fontSizeSp = 10f,
                                                fontWeight = FontWeight.Bold,
                                            ),
                                        color = 0xFFFFFFFF.toInt(),
                                    )
                                }
                                Box(
                                    Modifier.size(36.dp).background(0x28FFFFFF, CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(tile.icon, size = 18.dp, tint = 0xFFFFFFFF.toInt())
                                }
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    tile.title,
                                    style =
                                        TextStyle(fontSizeSp = 22f, fontWeight = FontWeight.Bold),
                                    color = 0xFFFFFFFF.toInt(),
                                )
                                Text(
                                    tile.subtitle,
                                    style = TextStyle(fontSizeSp = 13f, lineHeightSp = 18f),
                                    color = 0xD9FFFFFF.toInt(),
                                )
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "Open Studio",
                                    style =
                                        TextStyle(
                                            fontSizeSp = 13f,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                    color = 0xFFFFFFFF.toInt(),
                                )
                                Icon(
                                    Symbols.Rounded.ArrowForward,
                                    size = 15.dp,
                                    tint = 0xFFFFFFFF.toInt(),
                                )
                            }
                        }
                    }
                }
            }
        }

        // Pure Floating Liquid Glass Top Chrome — ZERO full-width bar background!
        // Large title collapses away cleanly; compact title & theme toggle float in rounded glass
        // pills.
        Box(
            Modifier.align(Alignment.TopCenter)
                .fillMaxWidth()
                .collapsible(
                    behavior = topBehavior,
                    edge = Edge.Top,
                    mode = CollapseMode.Shrink,
                    minHeight = 60.dp,
                    keepInsets = WindowInsetsType.StatusBars,
                )
                .statusBarsPadding()
                .height(114.dp)
                .padding(horizontal = 16.dp)
        ) {
            // Top floating glass pills row (pinned at top when collapsed; zero bar background!)
            Row(
                Modifier.align(Alignment.TopStart).fillMaxWidth().height(60.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    Modifier.height(44.dp)
                        .graphicsLayer {
                            val f = topBehavior.collapsedFraction
                            alpha = ((f - 0.45f) / 0.55f).coerceIn(0f, 1f)
                            translationY = (1f - f) * 8f
                        }
                        .glass(style = { Lens.glass.chrome }, shape = FloatingPillShape)
                        .padding(start = 10.dp, end = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        source = R.drawable.crow_mark,
                        contentDescription = "Crow logo",
                        modifier = Modifier.size(24.dp).clip(CircleShape),
                    )
                    Text(
                        "Crow Showcase",
                        style = Lens.typography.headline.copy(fontWeight = FontWeight.SemiBold),
                        color = Lens.colors.foreground,
                    )
                }

                Box(
                    Modifier.size(44.dp)
                        .glass(style = { Lens.glass.chrome }, shape = CircleShape)
                        .clickable {
                            haptics.perform(HapticType.Selection)
                            store.darkTheme.value = !store.darkTheme.peek()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (store.darkTheme.value) Symbols.Rounded.LightMode
                        else Symbols.Rounded.DarkMode,
                        size = 19.dp,
                        tint = Lens.colors.foreground,
                        contentDescription = "Toggle theme",
                    )
                }
            }

            // Large hero title + official Crow mark that collapses cleanly as you scroll down
            Row(
                Modifier.align(Alignment.BottomStart)
                    .padding(start = 4.dp, bottom = 10.dp)
                    .graphicsLayer {
                        val f = topBehavior.collapsedFraction
                        alpha = (1f - f * 1.4f).coerceIn(0f, 1f)
                        translationY = -f * 18f
                        scale = 1f - f * 0.12f
                    },
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    source = R.drawable.crow_mark,
                    contentDescription = "Crow logo",
                    // The splash icon flies into this mark on launch (SPLASH.md §3).
                    modifier = Modifier.size(46.dp).clip(CircleShape).splashTarget(),
                )
                Column {
                    Text(
                        "Crow Showcase",
                        style = TextStyle(fontSizeSp = 30f, fontWeight = FontWeight.Bold),
                        color = Lens.colors.foreground,
                    )
                    Text(
                        "120 Hz Android-Native · Pull to refresh",
                        style = Lens.typography.footnote,
                        color = Lens.colors.mutedForeground,
                    )
                }
            }
        }
    }
}
