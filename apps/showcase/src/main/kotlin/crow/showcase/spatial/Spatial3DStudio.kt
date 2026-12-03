package crow.showcase.spatial

import crow.lens.Lens
import crow.lens.LensGlass
import crow.runtime.BackDispatcher
import crow.runtime.BackStack
import crow.runtime.DisplayCorners
import crow.runtime.LocalBack
import crow.runtime.NavHost
import crow.runtime.NavTransition
import crow.runtime.Once
import crow.runtime.Ui
import crow.showcase.chrome.FloatingPillShape
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Add
import crow.symbols.rounded.Refresh
import crow.symbols.rounded.Remove
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Brush
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.Cube3DTransition
import crow.ui.CupertinoSlideTransition
import crow.ui.DepthZoomTransition
import crow.ui.FontWeight
import crow.ui.GestureZone
import crow.ui.HapticType
import crow.ui.HorizontalScroll
import crow.ui.Icon
import crow.ui.MaterialPredictiveTransition
import crow.ui.Modifier
import crow.ui.NavGesture
import crow.ui.Orientation
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.StackedCardsTransition
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.align
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.hapticFeedback
import crow.ui.interactiveNavGesture
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.size
import crow.ui.statusBarsPadding

private data class SpatialCardSpec(
    val index: Int,
    val title: String,
    val subtitle: String,
    val tag: String,
    val colors: List<Int>,
)

private val SpatialDeckCards =
    listOf(
        SpatialCardSpec(
            index = 1,
            title = "RenderNode",
            subtitle = "Zero-recomposition GPU layers driven directly by signals.",
            tag = "CARD 01",
            colors = listOf(0xFF1E1B4B.toInt(), 0xFF4338CA.toInt(), 0xFF7C3AED.toInt()),
        ),
        SpatialCardSpec(
            index = 2,
            title = "3D Depth Stack",
            subtitle =
                "3 visible cards scaling, morphing corners & un-dimming 1:1 under your finger.",
            tag = "CARD 02",
            colors = listOf(0xFF881337.toInt(), 0xFFE11D48.toInt(), 0xFFF97316.toInt()),
        ),
        SpatialCardSpec(
            index = 3,
            title = "Perspective Cube",
            subtitle = "True 3D rotationY with hardware cameraDistance hinged at the edge.",
            tag = "CARD 03",
            colors = listOf(0xFF064E3B.toInt(), 0xFF059669.toInt(), 0xFF06B6D4.toInt()),
        ),
        SpatialCardSpec(
            index = 4,
            title = "Spatial Z-Zoom",
            subtitle = "visionOS-inspired Z-axis depth zoom with velocity-projected spring settle.",
            tag = "CARD 04",
            colors = listOf(0xFF78350F.toInt(), 0xFFD97706.toInt(), 0xFFEC4899.toInt()),
        ),
        SpatialCardSpec(
            index = 5,
            title = "120 Hz Springs",
            subtitle =
                "Interrupt mid-flight — finger velocity hands off directly into the settle spring.",
            tag = "CARD 05",
            colors = listOf(0xFF0C4A6E.toInt(), 0xFF0284C7.toInt(), 0xFF6366F1.toInt()),
        ),
    )

private data class SpatialMode(
    val id: Int,
    val label: String,
    val gestureHint: String,
)

private val SpatialModes =
    listOf(
        SpatialMode(0, "3D Stack", "Drag DOWN anywhere on the card"),
        SpatialMode(1, "3D Cube", "Swipe RIGHT anywhere on the card"),
        SpatialMode(2, "Depth Zoom", "Drag DOWN anywhere on the card"),
        SpatialMode(3, "Cupertino", "Swipe RIGHT anywhere on the card"),
        SpatialMode(4, "Material", "Swipe RIGHT anywhere on the card"),
    )

/**
 * Full-bleed interactive **3D Stack & Spatial Navigation Studio**.
 *
 * Every transition uses `GestureZone.FullScreen` inside the card stage so 1-finger dragging works
 * cleanly anywhere on the card without conflicting with Android's OS edge back gesture, and card
 * corners match the hardware outline with clean bottom clearance above the action bar.
 */
@Ui
internal fun Spatial3DStudio() {
    val haptics = hapticFeedback()
    val density = displayDensity()
    val modeIdx = signal(0) // 0=3D Stack, 1=3D Cube, 2=Depth Zoom, 3=Cupertino, 4=Material
    val deckStack =
        BackStack(0).apply {
            push(1)
            push(2)
        }
    val localBack = BackDispatcher()
    val depthCount by { deckStack.entries.size }
    val activeMode by { SpatialModes[modeIdx.value] }

    val horizontalFullGesture =
        NavGesture.Drag(
            orientation = Orientation.Horizontal,
            zone = GestureZone.FullScreen,
            cooperateWithScroll = true,
        )
    val cardCorners = { DisplayCorners.uniform(28f * density) }

    Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
        // Full-bleed 3D spatial deck driven 1:1 by local 1-finger gesture + live mode switcher.
        when {
            modeIdx.value == 0 ->
                SpatialDeckStage(
                    transition =
                        StackedCardsTransition(
                            visibleDepth = 3,
                            cardCornerDp = 28f,
                            stepOffsetDp = 16f,
                            stepScale = 0.06f,
                            displayCorners = cardCorners,
                        ),
                    deckStack = deckStack,
                    localBack = localBack,
                    depthCount = depthCount,
                    gestureHint = activeMode.gestureHint,
                    extraBottomDp = 36,
                )
            modeIdx.value == 1 ->
                SpatialDeckStage(
                    transition =
                        Cube3DTransition(
                            cameraDistance = 12f,
                            gesture = horizontalFullGesture,
                        ),
                    deckStack = deckStack,
                    localBack = localBack,
                    depthCount = depthCount,
                    gestureHint = activeMode.gestureHint,
                    extraBottomDp = 0,
                )
            modeIdx.value == 2 ->
                SpatialDeckStage(
                    transition = DepthZoomTransition(visibleDepth = 3),
                    deckStack = deckStack,
                    localBack = localBack,
                    depthCount = depthCount,
                    gestureHint = activeMode.gestureHint,
                    extraBottomDp = 0,
                )
            modeIdx.value == 3 ->
                SpatialDeckStage(
                    transition = CupertinoSlideTransition(gesture = horizontalFullGesture),
                    deckStack = deckStack,
                    localBack = localBack,
                    depthCount = depthCount,
                    gestureHint = activeMode.gestureHint,
                    extraBottomDp = 0,
                )
            else ->
                SpatialDeckStage(
                    transition =
                        MaterialPredictiveTransition(
                            cornerRadiusDp = 28f,
                            gesture = horizontalFullGesture,
                            displayCorners = cardCorners,
                        ),
                    deckStack = deckStack,
                    localBack = localBack,
                    depthCount = depthCount,
                    gestureHint = activeMode.gestureHint,
                    extraBottomDp = 0,
                )
        }

        // Top floating reactive Liquid Glass mode strip (live accent recoloring!)
        Box(
            Modifier.align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 10.dp, start = 14.dp, end = 14.dp)
        ) {
            HorizontalScroll(Modifier.fillMaxWidth()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (mode in SpatialModes) {
                        val selected by { modeIdx.value == mode.id }
                        val pillShape = FloatingPillShape
                        Box(
                            Modifier.glass(
                                    style = {
                                        if (selected) LensGlass.prominent(Lens.colors.accent)
                                        else LensGlass.Control
                                    },
                                    shape = pillShape,
                                )
                                .clickable {
                                    haptics.perform(HapticType.Selection)
                                    modeIdx.value = mode.id
                                }
                                .padding(horizontal = 14.dp, vertical = 9.dp)
                        ) {
                            Text(
                                mode.label,
                                style =
                                    TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.SemiBold),
                                color =
                                    if (selected) 0xFFFFFFFF.toInt() else Lens.colors.foreground,
                            )
                        }
                    }
                }
            }
        }

        // Floating reactive Liquid Glass Deck Action Bar (cleanly above floating bottom TabBar)
        Box(
            Modifier.align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 86.dp, start = 20.dp, end = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val pillShape = FloatingPillShape
                Box(
                    Modifier.glass(
                            style = { LensGlass.prominent(Lens.colors.accent) },
                            shape = pillShape,
                        )
                        .clickable {
                            haptics.perform(HapticType.Light)
                            val next = (deckStack.top.route + 1) % SpatialDeckCards.size
                            deckStack.push(next)
                        }
                        .padding(horizontal = 18.dp, vertical = 12.dp)
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Symbols.Rounded.Add, size = 18.dp, tint = 0xFFFFFFFF.toInt())
                        Text(
                            "Push Card",
                            style = TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.SemiBold),
                            color = 0xFFFFFFFF.toInt(),
                        )
                    }
                }

                Box(
                    Modifier.glass(style = { LensGlass.Control }, shape = pillShape)
                        .clickable {
                            if (deckStack.canPop) {
                                haptics.perform(HapticType.Light)
                                deckStack.pop()
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Symbols.Rounded.Remove, size = 18.dp, tint = Lens.colors.foreground)
                        Text(
                            "Pop ($depthCount)",
                            style = TextStyle(fontSizeSp = 14f, fontWeight = FontWeight.Medium),
                            color = Lens.colors.foreground,
                        )
                    }
                }

                Box(
                    Modifier.size(44.dp)
                        .glass(style = { LensGlass.Control }, shape = CircleShape)
                        .clickable {
                            haptics.perform(HapticType.Selection)
                            while (deckStack.canPop) deckStack.pop()
                            deckStack.push(1)
                            deckStack.push(2)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Symbols.Rounded.Refresh,
                        size = 18.dp,
                        tint = Lens.colors.foreground,
                        contentDescription = "Reset stack",
                    )
                }
            }
        }
    }
}

@Ui
private fun SpatialDeckStage(
    @Once transition: NavTransition,
    @Once deckStack: BackStack<Int>,
    @Once localBack: BackDispatcher,
    depthCount: Int,
    gestureHint: String,
    @Once extraBottomDp: Int,
) {
    LocalBack(localBack) {
        Box(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(top = 64.dp, bottom = (154 + extraBottomDp).dp, start = 16.dp, end = 16.dp)
                .interactiveNavGesture(transition, localBack)
        ) {
            NavHost(
                stack = deckStack,
                keepAlive = 5,
                transition = transition,
            ) { cardIdx ->
                val spec = SpatialDeckCards[cardIdx % SpatialDeckCards.size]
                val cardShape = RoundedCornerShape(28.dp)
                Box(
                    Modifier.fillMaxSize()
                        .clip(cardShape)
                        .background(Brush.linearGradient(spec.colors), cardShape)
                        .border(1.dp, 0x33FFFFFF, cardShape)
                        .padding(24.dp)
                ) {
                    Column(
                        Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier.background(0x33000000, RoundedCornerShape(999.dp))
                                    .border(1.dp, 0x44FFFFFF, RoundedCornerShape(999.dp))
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    "${spec.tag}  ·  DEPTH $depthCount",
                                    style =
                                        TextStyle(fontSizeSp = 11f, fontWeight = FontWeight.Bold),
                                    color = 0xFFFFFFFF.toInt(),
                                )
                            }
                            Text(
                                "0${spec.index}",
                                style = TextStyle(fontSizeSp = 44f, fontWeight = FontWeight.Bold),
                                color = 0x55FFFFFF,
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                spec.title,
                                style =
                                    TextStyle(
                                        fontSizeSp = 34f,
                                        fontWeight = FontWeight.Bold,
                                        lineHeightSp = 38f,
                                    ),
                                color = 0xFFFFFFFF.toInt(),
                            )
                            Text(
                                spec.subtitle,
                                style = TextStyle(fontSizeSp = 15f, lineHeightSp = 22f),
                                color = 0xE6FFFFFF.toInt(),
                            )
                        }

                        Text(
                            gestureHint,
                            style = TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.SemiBold),
                            color = 0xCCFFFFFF.toInt(),
                        )
                    }
                }
            }
        }
    }
}
