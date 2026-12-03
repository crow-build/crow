package crow.showcase.parallax

import crow.lens.Lens
import crow.lens.LensGlass
import crow.lens.SegmentedControl
import crow.runtime.Once
import crow.runtime.Ui
import crow.showcase.chrome.FloatingGlassBackPill
import crow.signals.currentCoroutineScope
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Refresh
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Brush
import crow.ui.CircleShape
import crow.ui.CollapseMode
import crow.ui.Collapsible
import crow.ui.Column
import crow.ui.Edge
import crow.ui.FloatingCollapsible
import crow.ui.FontWeight
import crow.ui.HapticType
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.PullToRefreshBase
import crow.ui.PullToRefreshState
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScrollBehavior
import crow.ui.ScrollCoordination
import crow.ui.Spacer
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.WindowInsetsType
import crow.ui.align
import crow.ui.background
import crow.ui.border
import crow.ui.collapsible
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.hapticFeedback
import crow.ui.height
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.weight
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class ScrollBeat(
    val number: String,
    val title: String,
    val body: String,
    val tint: Int,
)

private val ScrollBeats =
    listOf(
        ScrollBeat(
            "01",
            "Integrated Parallax Hero",
            "The full-bleed hero artwork IS the collapsible top bar — shrinking smoothly in RenderNode layers with zero relayout per frame.",
            0xFF6366F1.toInt(),
        ),
        ScrollBeat(
            "02",
            "Multi-Plane Depth Speeds",
            "Cosmos gradient shifts at 0.28×, aurora orb drifts at 0.48×, and horizon ring glides at 0.72× as the bar collapses.",
            0xFF8B5CF6.toInt(),
        ),
        ScrollBeat(
            "03",
            "No TopBar Blur Rectangle",
            "Liquid Glass stays exclusively on floating interactive pills (back button & refresh orb) — never a muddy blurred rectangle behind the top bar.",
            0xFF0EA5E9.toInt(),
        ),
        ScrollBeat(
            "04",
            "Collapsible vs Floating",
            "Switch modes in the bottom dock at any scroll depth: Collapsible pins at 56 dp, while FloatingCollapsible glides off-screen and returns on any upward scroll.",
            0xFF10B981.toInt(),
        ),
        ScrollBeat(
            "05",
            "Velocity-Aware Settle",
            "Release mid-collapse and ScrollCoordinator snaps cleanly to expanded or collapsed carrying your flick direction.",
            0xFFF59E0B.toInt(),
        ),
        ScrollBeat(
            "06",
            "Pull-to-Refresh Handoff",
            "Pull down past the top of the expanded hero to trigger PullToRefreshBase with resistance physics and haptic confirmation.",
            0xFFEC4899.toInt(),
        ),
        ScrollBeat(
            "07",
            "Layer-Phase Signals",
            "collapsedFraction, floatedFraction, and collapseOffset drive every transform on the UI layer lane with zero tree recomposition.",
            0xFF3B82F6.toInt(),
        ),
        ScrollBeat(
            "08",
            "Hardware Status Bar Continuity",
            "keepInsets = WindowInsetsType.StatusBars ensures the status bar strip never collapses away while the artwork bleeds full-screen beneath it.",
            0xFF14B8A6.toInt(),
        ),
    )

/**
 * Full-bleed **Integrated Collapsing Parallax Hero TopBar & Pull-to-Refresh Studio**.
 *
 * - The full-bleed multi-plane parallax hero artwork IS the single collapsing top bar
 *   (`ScrollCoordination` + `Modifier.collapsible(..., CollapseMode.Shrink, minHeight = 56.dp)`).
 * - Zero blur rectangle behind the top bar: only floating interactive pills use Liquid Glass.
 * - Mode switcher (`Collapsible` vs `FloatingCollapsible`) lives in a persistent bottom dock
 *   outside the `when` branch so its sliding `SegmentedControl` indicator never disappears.
 */
@Ui
internal fun ParallaxScrollStudio(@Once onBack: () -> Unit) {
    val haptics = hapticFeedback()
    val barMode = signal(0) // 0 = Collapsible, 1 = FloatingCollapsible

    Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
        when {
            barMode.value == 0 ->
                IntegratedParallaxViewport(
                    behavior = Collapsible(),
                    modeLabel = "Collapsible (pins at 56 dp)",
                    onBack = onBack,
                )
            else ->
                IntegratedParallaxViewport(
                    behavior = FloatingCollapsible(),
                    modeLabel = "FloatingCollapsible (hides & returns)",
                    onBack = onBack,
                )
        }

        // Persistent mode switcher dock outside the `when` branch — SegmentedControl stays mounted
        // and slides its pill smoothly at 120 Hz every time without ever losing its indicator!
        Box(
            Modifier.align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 14.dp)
        ) {
            SegmentedControl(
                items = listOf("Collapsible", "FloatingCollapsible"),
                selected = barMode.value,
                onSelect = { next ->
                    haptics.perform(HapticType.Selection)
                    barMode.value = next
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Ui
private fun IntegratedParallaxViewport(
    @Once behavior: ScrollBehavior,
    @Once modeLabel: String,
    @Once onBack: () -> Unit,
) {
    val haptics = hapticFeedback()
    val scope = currentCoroutineScope()
    val ptrState = PullToRefreshState()
    val refreshing = signal(false)
    val refreshCount = signal(0)

    ScrollCoordination(Modifier.fillMaxSize()) {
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
            state = ptrState,
            indicator = { st ->
                Box(
                    Modifier.align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 64.dp)
                        .graphicsLayer {
                            val p = st.distanceFraction.coerceIn(0f, 1.5f)
                            alpha = (p * 1.4f).coerceIn(0f, 1f)
                            translationY = p * 54f
                            scale = (0.7f + 0.3f * p.coerceAtMost(1f))
                            rotation = p * 270f
                        }
                        .size(42.dp)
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
                contentPadding = PaddingValues(bottom = 104.dp),
            ) {
                // Exact top inset equal to the expanded integrated parallax hero height
                item(key = "hero-spacer") {
                    Spacer(Modifier.statusBarsPadding().height(272.dp))
                }

                // Live telemetry strip directly underneath the hero edge
                item(key = "telemetry") {
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val chipShape = RoundedCornerShape(16.dp)
                        Column(
                            Modifier.weight(1f)
                                .background(Lens.colors.card, chipShape)
                                .border(1.dp, Lens.colors.border, chipShape)
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                "COLLAPSED",
                                style = TextStyle(fontSizeSp = 10f, fontWeight = FontWeight.Bold),
                                color = Lens.colors.mutedForeground,
                            )
                            Text(
                                "${(behavior.collapsedFraction * 100).toInt()}%",
                                style = TextStyle(fontSizeSp = 22f, fontWeight = FontWeight.Bold),
                                color = Lens.colors.accent,
                            )
                        }
                        Column(
                            Modifier.weight(1f)
                                .background(Lens.colors.card, chipShape)
                                .border(1.dp, Lens.colors.border, chipShape)
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                "FLOATED",
                                style = TextStyle(fontSizeSp = 10f, fontWeight = FontWeight.Bold),
                                color = Lens.colors.mutedForeground,
                            )
                            Text(
                                "${(behavior.floatedFraction * 100).toInt()}%",
                                style = TextStyle(fontSizeSp = 22f, fontWeight = FontWeight.Bold),
                                color = Lens.colors.foreground,
                            )
                        }
                        Column(
                            Modifier.weight(1f)
                                .background(Lens.colors.card, chipShape)
                                .border(1.dp, Lens.colors.border, chipShape)
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                "REFRESHED",
                                style = TextStyle(fontSizeSp = 10f, fontWeight = FontWeight.Bold),
                                color = Lens.colors.mutedForeground,
                            )
                            Text(
                                "${refreshCount.value}×",
                                style = TextStyle(fontSizeSp = 22f, fontWeight = FontWeight.Bold),
                                color = Lens.colors.foreground,
                            )
                        }
                    }
                }

                items(ScrollBeats, key = { it.number }) { beat ->
                    val cardShape = RoundedCornerShape(22.dp)
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                            .background(Lens.colors.card, cardShape)
                            .border(1.dp, Lens.colors.border, cardShape)
                            .padding(18.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Box(
                            Modifier.size(38.dp).background(beat.tint, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                beat.number,
                                style = TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.Bold),
                                color = 0xFFFFFFFF.toInt(),
                            )
                        }
                        Column(
                            Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                beat.title,
                                style = Lens.typography.headline,
                                color = Lens.colors.foreground,
                            )
                            Text(
                                beat.body,
                                style = Lens.typography.footnote,
                                color = Lens.colors.mutedForeground,
                            )
                        }
                    }
                }
            }
        }

        // ONE INTEGRATED FULL-BLEED COLLAPSING PARALLAX HERO + FLOATING ROUNDED LIQUID GLASS PILLS
        // Zero solid bar background, zero blur rectangle — the parallax hero collapses away cleanly
        // while the rounded glass [← Parallax Header] & [%] pills float over scrolling cards!
        Box(
            Modifier.align(Alignment.TopCenter)
                .fillMaxWidth()
                .collapsible(
                    behavior = behavior,
                    edge = Edge.Top,
                    mode = CollapseMode.Shrink,
                    minHeight = 64.dp,
                    keepInsets = WindowInsetsType.StatusBars,
                )
        ) {
            // Collapsing parallax hero artwork — fades cleanly out as it reaches 100% collapse so
            // NO solid bar rectangle sits behind the floating glass pills!
            Box(
                Modifier.fillMaxWidth()
                    .statusBarsPadding()
                    .height(272.dp)
                    .graphicsLayer {
                        val f = behavior.collapsedFraction
                        alpha = (1f - ((f - 0.65f) / 0.35f).coerceIn(0f, 1f))
                    }
                    .background(
                        Brush.linearGradient(
                            listOf(0xFF090D1A.toInt(), 0xFF1E1B4B.toInt(), 0xFF0E7490.toInt())
                        )
                    )
            ) {
                // Plane 1: Distant luminous aurora orb — moves at 0.42× collapse offset
                Box(
                    Modifier.align(Alignment.TopEnd)
                        .padding(top = 12.dp, end = 20.dp)
                        .size(190.dp)
                        .graphicsLayer {
                            val off = behavior.collapseOffset
                            val f = behavior.collapsedFraction
                            translationY = -off * 0.42f
                            translationX = off * 0.12f
                            scale = 1f - f * 0.22f
                            alpha = (1f - f * 1.15f).coerceIn(0f, 1f)
                        }
                        .background(
                            Brush.linearGradient(listOf(Lens.colors.accent, 0xFFEC4899.toInt())),
                            CircleShape,
                        )
                )

                // Plane 2: Mid-ground horizon lens arc — moves faster (0.72×) for optical parallax
                Box(
                    Modifier.align(Alignment.BottomStart)
                        .padding(start = 18.dp, bottom = 30.dp)
                        .size(240.dp, 124.dp)
                        .graphicsLayer {
                            val off = behavior.collapseOffset
                            val f = behavior.collapsedFraction
                            translationY = -off * 0.72f
                            translationX = -off * 0.08f
                            alpha = (1f - f * 1.35f).coerceIn(0f, 1f)
                        }
                        .background(0x3006B6D4, RoundedCornerShape(999.dp))
                        .border(1.dp, 0x4DFFFFFF, RoundedCornerShape(999.dp))
                )

                // Expanded hero typography riding smoothly up & fading out as the hero collapses
                Column(
                    Modifier.align(Alignment.BottomStart)
                        .padding(start = 20.dp, end = 20.dp, bottom = 22.dp)
                        .graphicsLayer {
                            val off = behavior.collapseOffset
                            val f = behavior.collapsedFraction
                            translationY = -off * 0.25f
                            alpha = (1f - f * 1.55f).coerceIn(0f, 1f)
                            scale = 1f - f * 0.10f
                        },
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        modeLabel.uppercase(),
                        style = TextStyle(fontSizeSp = 10f, fontWeight = FontWeight.Bold),
                        color = 0xCCFFFFFF.toInt(),
                    )
                    Text(
                        "Parallax Header",
                        style =
                            TextStyle(
                                fontSizeSp = 34f,
                                fontWeight = FontWeight.Bold,
                                lineHeightSp = 38f,
                            ),
                        color = 0xFFFFFFFF.toInt(),
                    )
                    Text(
                        "Scroll up to collapse smoothly · Pull down to refresh",
                        style = TextStyle(fontSizeSp = 13f),
                        color = 0xD9FFFFFF.toInt(),
                    )
                }
            }

            // Floating rounded Liquid Glass pills (Back + Title pill on left, % badge pill on
            // right) — always floating, ZERO bar background behind them!
            Row(
                Modifier.align(Alignment.TopStart)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .height(64.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                FloatingGlassBackPill(
                    title = "Parallax Header",
                    onBack = onBack,
                    forceLightForeground = true,
                )

                Box(
                    Modifier.size(44.dp).glass(style = { LensGlass.Chrome }, shape = CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "${(behavior.collapsedFraction * 100).toInt()}%",
                        style = TextStyle(fontSizeSp = 12f, fontWeight = FontWeight.Bold),
                        color = 0xFFFFFFFF.toInt(),
                    )
                }
            }
        }
    }
}
