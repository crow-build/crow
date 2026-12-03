package crow.showcase.carousel

import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.SegmentedControl
import crow.lens.Slider
import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.Once
import crow.runtime.Ui
import crow.showcase.chrome.FloatingGlassBackPill
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.AnimatedFor
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Brush
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.Draggable2DState
import crow.ui.FontWeight
import crow.ui.HapticType
import crow.ui.HorizontalPager
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.PaddingValues
import crow.ui.PagerState
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.VerticalScroll
import crow.ui.VisibilityTransition
import crow.ui.align
import crow.ui.animateBounds
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.draggable2D
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.hapticFeedback
import crow.ui.height
import crow.ui.navigationBarsPadding
import crow.ui.offset
import crow.ui.padding
import crow.ui.size
import crow.ui.statusBarsPadding
import crow.ui.weight
import crow.ui.width
import kotlin.time.Duration.Companion.milliseconds

private data class PagerCard(
    val title: String,
    val subtitle: String,
    val colors: List<Int>,
)

private val CarouselCards =
    listOf(
        PagerCard(
            "3D Tilt",
            "Swipe horizontally — hardware rotationY & perspective.",
            listOf(0xFF4F46E5.toInt(), 0xFF9333EA.toInt()),
        ),
        PagerCard(
            "Depth Deck",
            "Cards recede into Z-space with zero layout passes.",
            listOf(0xFFDB2777.toInt(), 0xFFF97316.toInt()),
        ),
        PagerCard(
            "Parallax",
            "Inner layers glide at different speeds on the GPU.",
            listOf(0xFF0D9488.toInt(), 0xFF0284C7.toInt()),
        ),
        PagerCard(
            "120 Hz Lock",
            "1:1 finger coupling with zero recomposition overhead.",
            listOf(0xFFD97706.toInt(), 0xFFE11D48.toInt()),
        ),
    )

/** Full-bleed **3D Pager Carousel, Finger-Throwable Spring Puck & Morphing Bento Grid Studio**. */
@Ui
internal fun CarouselPhysicsStudio(@Once onBack: () -> Unit) {
    val haptics = hapticFeedback()
    val pagerEffect = signal(0) // 0=3D Tilt, 1=Depth, 2=Scale, 3=Parallax
    val pagerState = PagerState(initialPage = 0, pageCount = CarouselCards.size)

    // 1-finger throwable 120 Hz spring puck (snaps back carrying finger release velocity!)
    val springDuration = signal(420f)
    val springBounce = signal(0.35f)
    val puckX = Animatable(0f)
    val puckY = Animatable(0f)
    onCleanup {
        puckX.snapTo(puckX.target)
        puckY.snapTo(puckY.target)
    }
    val puckDrag = Draggable2DState { delta ->
        puckX.snapTo((puckX.peek() + delta.x).coerceIn(-280f, 280f))
        puckY.snapTo((puckY.peek() + delta.y).coerceIn(-120f, 120f))
    }

    // Morphing animateBounds bento grid + AnimatedFor fluid stack
    val expandedTile = signal(0)
    val items = signal(listOf("Crow Core", "Liquid Glass", "3D Stack"))
    val nextId = signal(4)

    Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
        VerticalScroll(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxWidth()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(top = 68.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                // 1. 3D HorizontalPager Carousel
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    SegmentedControl(
                        items = listOf("3D Tilt", "Depth", "Scale", "Parallax"),
                        selected = pagerEffect.value,
                        onSelect = {
                            haptics.perform(HapticType.Selection)
                            pagerEffect.value = it
                        },
                    )
                }

                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxWidth().height(220.dp),
                    contentPadding = PaddingValues(horizontal = 28.dp),
                    pageSpacing = 12.dp,
                ) { page ->
                    val card = CarouselCards[page]
                    val cardShape = RoundedCornerShape(26.dp)
                    when {
                        pagerEffect.value == 0 ->
                            Box(
                                Modifier.fillMaxSize()
                                    .pagerTilt()
                                    .background(Brush.linearGradient(card.colors), cardShape)
                                    .border(1.dp, 0x33FFFFFF, cardShape)
                                    .clip(cardShape)
                                    .padding(22.dp)
                            ) {
                                CarouselCardBody(card, page, Modifier.pagerParallax(0.15f))
                            }
                        pagerEffect.value == 1 ->
                            Box(
                                Modifier.fillMaxSize()
                                    .pagerDepth()
                                    .background(Brush.linearGradient(card.colors), cardShape)
                                    .border(1.dp, 0x33FFFFFF, cardShape)
                                    .clip(cardShape)
                                    .padding(22.dp)
                            ) {
                                CarouselCardBody(card, page, Modifier.pagerParallax(0.15f))
                            }
                        pagerEffect.value == 2 ->
                            Box(
                                Modifier.fillMaxSize()
                                    .pagerScale()
                                    .background(Brush.linearGradient(card.colors), cardShape)
                                    .border(1.dp, 0x33FFFFFF, cardShape)
                                    .clip(cardShape)
                                    .padding(22.dp)
                            ) {
                                CarouselCardBody(card, page, Modifier.pagerParallax(0.15f))
                            }
                        else ->
                            Box(
                                Modifier.fillMaxSize()
                                    .pagerScale(0.92f)
                                    .background(Brush.linearGradient(card.colors), cardShape)
                                    .border(1.dp, 0x33FFFFFF, cardShape)
                                    .clip(cardShape)
                                    .padding(22.dp)
                            ) {
                                CarouselCardBody(card, page, Modifier.pagerParallax(0.45f))
                            }
                    }
                }

                // 2. Finger-Draggable 120 Hz Spring Puck
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Spring Physics Sandbox", style = Lens.typography.headline)
                        Button(
                            onClick = {
                                haptics.perform(HapticType.Light)
                                val sp =
                                    Spring(
                                        springDuration.peek().toInt().milliseconds,
                                        springBounce.peek(),
                                    )
                                puckX.animateTo(0f, sp)
                                puckY.animateTo(0f, sp)
                            },
                            size = ButtonSize.Sm,
                            variant = ButtonVariant.Secondary,
                        ) {
                            Text("Snap Spring")
                        }
                    }

                    val arenaShape = RoundedCornerShape(24.dp)
                    Box(
                        Modifier.fillMaxWidth()
                            .height(170.dp)
                            .background(Lens.colors.card, arenaShape)
                            .border(1.dp, Lens.colors.border, arenaShape)
                            .clip(arenaShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.offset { Offset(puckX.value, puckY.value) }
                                .size(78.dp)
                                .graphicsLayer {
                                    rotationY = (puckX.value * 0.08f).coerceIn(-25f, 25f)
                                    rotationX = (-puckY.value * 0.12f).coerceIn(-25f, 25f)
                                }
                                .background(
                                    Brush.linearGradient(
                                        listOf(Lens.colors.accent, 0xFFEC4899.toInt())
                                    ),
                                    CircleShape,
                                )
                                .draggable2D(
                                    state = puckDrag,
                                    onDragStopped = { vel ->
                                        haptics.perform(HapticType.Light)
                                        val sp =
                                            Spring(
                                                springDuration.peek().toInt().milliseconds,
                                                springBounce.peek(),
                                            )
                                        puckX.snapTo(puckX.peek(), velocity = vel.x)
                                        puckY.snapTo(puckY.peek(), velocity = vel.y)
                                        puckX.animateTo(0f, sp)
                                        puckY.animateTo(0f, sp)
                                    },
                                )
                                .clickable {
                                    haptics.perform(HapticType.Medium)
                                    val sp =
                                        Spring(
                                            springDuration.peek().toInt().milliseconds,
                                            springBounce.peek(),
                                        )
                                    val target = if (puckX.peek() > 40f) -140f else 140f
                                    puckX.animateTo(target, sp)
                                    puckY.animateTo(0f, sp)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "Throw Me",
                                style = TextStyle(fontSizeSp = 12f, fontWeight = FontWeight.Bold),
                                color = 0xFFFFFFFF.toInt(),
                            )
                        }
                    }

                    Text(
                        "Duration: ${springDuration.value.toInt()} ms · Bounce: ${"%.2f".format(springBounce.value)}",
                        style = Lens.typography.caption1,
                        color = Lens.colors.mutedForeground,
                    )
                    Slider(
                        value = springDuration.value,
                        onValueChange = { springDuration.value = it },
                        valueRange = 180f..800f,
                    )
                    Slider(
                        value = springBounce.value,
                        onValueChange = { springBounce.value = it },
                        valueRange = 0f..0.55f,
                    )
                }

                // 3. Morphing animateBounds Bento + AnimatedFor List
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Morphing Bounds & AnimatedFor", style = Lens.typography.headline)
                    Row(
                        Modifier.fillMaxWidth().height(92.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        for (i in 0..2) {
                            val active by { expandedTile.value == i }
                            val shape = RoundedCornerShape(18.dp)
                            Box(
                                Modifier.width { if (active) 168.dp else 76.dp }
                                    .height(92.dp)
                                    .animateBounds()
                                    .background(
                                        if (active) Lens.colors.accent else Lens.colors.card,
                                        shape,
                                    )
                                    .border(
                                        1.dp,
                                        if (active) Lens.colors.accent else Lens.colors.border,
                                        shape,
                                    )
                                    .clip(shape)
                                    .clickable {
                                        haptics.perform(HapticType.Selection)
                                        expandedTile.value = i
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    listOf("Fast", "Fluid", "120 Hz")[i],
                                    style =
                                        Lens.typography.subheadline.copy(
                                            fontWeight = FontWeight.SemiBold
                                        ),
                                    color =
                                        if (active) Lens.colors.onAccent
                                        else Lens.colors.foreground,
                                )
                            }
                        }
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                val id = nextId.peek()
                                nextId.value = id + 1
                                items.value = (listOf("Layer #$id") + items.peek()).take(5)
                            },
                            size = ButtonSize.Sm,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("+ Add")
                        }
                        Button(
                            onClick = { items.value = items.peek().reversed() },
                            variant = ButtonVariant.Secondary,
                            size = ButtonSize.Sm,
                        ) {
                            Text("Shuffle")
                        }
                        Button(
                            onClick = {
                                val cur = items.peek()
                                if (cur.isNotEmpty()) items.value = cur.dropLast(1)
                            },
                            variant = ButtonVariant.Outline,
                            size = ButtonSize.Sm,
                        ) {
                            Text("Pop")
                        }
                    }

                    Column(
                        Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AnimatedFor(
                            items.value,
                            key = { it },
                            transition = VisibilityTransition.Pop,
                        ) { label ->
                            val rShape = RoundedCornerShape(14.dp)
                            Row(
                                Modifier.fillMaxWidth()
                                    .animateBounds()
                                    .background(Lens.colors.card, rShape)
                                    .border(1.dp, Lens.colors.border, rShape)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    label,
                                    style =
                                        Lens.typography.subheadline.copy(
                                            fontWeight = FontWeight.Medium
                                        ),
                                )
                                Badge("120 Hz", variant = BadgeVariant.Outline)
                            }
                        }
                    }
                }
            }
        }

        FloatingGlassBackPill(
            title = "3D Carousel & Physics",
            onBack = onBack,
            modifier =
                Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

@Ui
private fun CarouselCardBody(@Once card: PagerCard, @Once page: Int, @Once parallaxMod: Modifier) {
    Column(
        Modifier.fillMaxSize().then(parallaxMod),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Badge("0${page + 1} / 0${CarouselCards.size}", variant = BadgeVariant.Secondary)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                card.title,
                style = TextStyle(fontSizeSp = 28f, fontWeight = FontWeight.Bold),
                color = 0xFFFFFFFF.toInt(),
            )
            Text(card.subtitle, style = TextStyle(fontSizeSp = 14f), color = 0xD9FFFFFF.toInt())
        }
    }
}
