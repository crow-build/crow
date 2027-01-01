package crow.lens

import crow.motion.Spring
import crow.motion.animateFloat
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.untrack
import crow.style.Interaction
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.DraggableState
import crow.ui.GlassGroup
import crow.ui.GlassTone
import crow.ui.Icon
import crow.ui.LocalContentColor
import crow.ui.LocalScrollCoordinator
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.Orientation
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.Row
import crow.ui.Symbol
import crow.ui.SymbolStyle
import crow.ui.Text
import crow.ui.ToggleBase
import crow.ui.TypeaheadState
import crow.ui.clearAndSetSemantics
import crow.ui.clipInsets
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.draggable
import crow.ui.drawBehind
import crow.ui.drawThroughGlass
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.layoutDirection
import crow.ui.minimumTouchTarget
import crow.ui.navigationBarsPadding
import crow.ui.node.LNode
import crow.ui.offset
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.rovingFocus
import crow.ui.rovingItem
import crow.ui.semantics
import crow.ui.size
import crow.ui.weight
import crow.ui.width
import kotlin.time.Duration.Companion.milliseconds

private val SelectedTab = SymbolStyle(weight = 600f, fill = 1f)
private val LocalLensToolbarRoving: Context<RovingFocusState<Any>?> = contextOf(null)

/** One destination in a [TabBar]: a symbol and a label. */
public class TabItem(public val label: String, public val icon: Symbol)

/**
 * Floating tactile Liquid Glass tab bar: a capsule of [items] with a sliding selection pill and an
 * optional round floating [action] beside it (such as search or compose) that subtly merges inside
 * the shared [GlassGroup] when touched.
 *
 * It floats on its own: 16 dp from the sides and 10 dp above the navigation bar, so
 * `LensScaffold(bottomBar = { TabBar(...) })` is right on an edge-to-edge phone with no padding
 * from the app, and the scaffold's content padding ends above it. Turn [navigationBarInsets] off
 * when something around the bar already keeps it clear of the navigation bar.
 *
 * With [minimizeOnScroll] the bar makes room while the content under it is read: it draws in to a
 * circle with the selected tab's symbol, and opens again when the content is scrolled back or the
 * circle is tapped. It follows the scrolling of the scaffold (or [crow.ui.ScrollCoordination]) it
 * is in.
 */
@Ui
public fun TabBar(
    @Once items: List<TabItem>,
    selected: Int,
    @Once onSelect: (Int) -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once action: (@Ui () -> Unit)? = null,
    @Once navigationBarInsets: Boolean = true,
    @Once minimizeOnScroll: Boolean = false,
) {
    val density = displayDensity()
    val dir = layoutDirection()
    val scrolling = if (minimizeOnScroll) LocalScrollCoordinator.current else null
    val n = items.size.coerceAtLeast(1)
    val lens = GlidingLens(n, density, TabBarLens) { selected.coerceIn(0, n - 1) }
    val rtl = { dir.value == LayoutDirection.Rtl }
    val dragState = DraggableState { delta -> lens.drag(if (rtl()) -delta else delta) }
    val tone = chromeTone()
    val actionTone = chromeTone()
    // 0 for the whole bar, 1 for the circle; a bar in use stays.
    val small by
        animateFloat(MinimizeSpring, threshold = 0.0005f) {
            if (scrolling != null && scrolling.isReading && !lens.isUp) 1f else 0f
        }
    val minimized by derived { small > 0.5f }
    val miniSize = MiniBarSize * density
    val drop = (TabBarHeight - MiniBarSize) / 2f * density // both sizes stand on one line
    fun between(from: Float, to: Float) = from + (to - from) * small
    val roving =
        RovingFocusState<Int>(
            orientation = RovingOrientation.Horizontal,
            loop = true,
            remember = false,
            selectionFollowsFocus = false,
            preferredKey = { untrack { selected } },
            typeahead = TypeaheadState(),
        )
    Box(
        modifier
            .fillMaxWidth()
            .let { if (navigationBarInsets) it.navigationBarsPadding() else it }
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        // The action orb is a separate circle at rest; the bar, swelling while it's held, just
        // reaches it and the two melt together at that point.
        GlassGroup(
            style = { Lens.glass.chrome },
            modifier = Modifier.fillMaxWidth(),
            spacing = 3.dp,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.weight(1f)
                        .height(TabBarHeight.dp)
                        .glass(
                            { Lens.glass.chrome },
                            shape = LensShape.Capsule,
                            tone = tone,
                            morph = {
                                val w = lens.width.toFloat()
                                if (small == 0f || w <= 0f) {
                                    scaleX = lens.swell
                                    scaleY = lens.swell
                                } else {
                                    val shown = between(w, miniSize)
                                    scaleX = shown / w
                                    scaleY = between(1f, MiniBarSize / TabBarHeight)
                                    translationX = (w - shown) / 2f * if (rtl()) 1f else -1f
                                    translationY = drop * small
                                }
                            },
                        )
                        .onSizeChanged { w, _ -> lens.width = w }
                ) {
                    Box(
                        Modifier.fillMaxWidth()
                            .height(TabBarHeight.dp)
                            // What is beside the circle is the content's again, to see and to
                            // touch.
                            .clipInsets {
                                if (small > 0f) {
                                    val cut = lens.width - between(lens.width.toFloat(), miniSize)
                                    if (rtl()) left = cut else right = cut
                                }
                            }
                            .semantics { hidden { minimized } }
                            .draggable(
                                state = dragState,
                                orientation = Orientation.Horizontal,
                                startDragImmediately = false,
                                onDragStarted = { at ->
                                    lens.startDrag(if (rtl()) lens.width - at.x else at.x)
                                },
                                onDragStopped = { velocity ->
                                    val target = lens.endDrag(if (rtl()) -velocity else velocity)
                                    if (target != untrack { selected }) onSelect(target)
                                },
                            )
                    ) {
                        Box(
                            Modifier.fillMaxWidth().height(TabBarHeight.dp).graphicsLayer {
                                scaleX = lens.swell
                                scaleY = lens.swell
                                alpha = (1f - small * 2.5f).coerceIn(0f, 1f)
                            }
                        ) {
                            // The pill, fading as it lifts into the lens.
                            Box(
                                Modifier.fillMaxWidth().height(TabBarHeight.dp).drawBehind {
                                    val fill = if (Lens.colors.dark) 0x4D000000 else 0x21000000
                                    val shown = if (GlidingLens.SeesThrough) 1f - lens.lift else 1f
                                    if (shown <= 0f) return@drawBehind
                                    val color = GlidingLens.fade(fill, shown.coerceAtMost(1f))
                                    with(lens) {
                                        inLens { l, t, r, b, radius ->
                                            drawRoundRect(color, radius, l, t, r, b)
                                        }
                                    }
                                }
                            )
                            Row(
                                Modifier.fillMaxWidth()
                                    .height(TabBarHeight.dp)
                                    .drawThroughGlass { through ->
                                        if (through) return@drawThroughGlass
                                        if (lens.isUp) drawContent()
                                        else
                                            with(lens) {
                                                inLens { l, t, r, b, radius ->
                                                    clipRoundRect(
                                                        radius,
                                                        l,
                                                        t,
                                                        r,
                                                        b,
                                                        outside = true,
                                                    ) {
                                                        drawContent()
                                                    }
                                                }
                                            }
                                    }
                                    .padding(horizontal = TabRowInset.dp)
                                    .rovingFocus(roving),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                for ((i, item) in items.withIndex()) {
                                    val interaction = Interaction()
                                    renderEffect({ interaction.has(Interaction.PRESSED) }) { down, _
                                        ->
                                        if (down) lens.pressed = i
                                        else if (untrack { lens.pressed } == i) lens.pressed = -1
                                    }
                                    ToggleBase(
                                        checked = selected == i,
                                        onCheckedChange = { onSelect(i) },
                                        modifier =
                                            Modifier.weight(1f)
                                                .height(TabBarLens.pillHeight.dp)
                                                .rovingItem(
                                                    state = roving,
                                                    key = i,
                                                    label = { item.label },
                                                ),
                                        interaction = interaction,
                                        role = LNode.ROLE_TAB,
                                    ) {
                                        LocalContentColor(derived { onGlass(tone) }) {
                                            TabFace(item) { small > 0f && selected == i }
                                        }
                                    }
                                }
                            }
                            // The same tabs in the accent color: on screen only inside the resting
                            // pill,
                            // and all the lens sees, a little enlarged.
                            Row(
                                Modifier.fillMaxWidth()
                                    .height(TabBarHeight.dp)
                                    .clearAndSetSemantics {}
                                    .drawThroughGlass { through ->
                                        if (through) {
                                            // Dark glass lights the symbols up; on light glass that
                                            // would wash them out.
                                            if (Lens.colors.dark) drawContentAsLight()
                                            else drawContent()
                                        } else if (!lens.isUp)
                                            with(lens) {
                                                inLens { l, t, r, b, radius ->
                                                    clipRoundRect(radius, l, t, r, b) {
                                                        drawContent()
                                                    }
                                                }
                                            }
                                    }
                                    .padding(horizontal = TabRowInset.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                LocalContentColor(derived { Lens.colors.accent }) {
                                    for ((i, item) in items.withIndex()) {
                                        Box(
                                            Modifier.weight(1f)
                                                .height(TabBarLens.pillHeight.dp)
                                                .graphicsLayer {
                                                    scaleX = 1f + GlidingLens.Zoom * lens.lift
                                                    scaleY = 1f + GlidingLens.Zoom * lens.lift
                                                }
                                        ) {
                                            TabFace(item) { small > 0f && selected == i }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (action != null) {
                    val orb = Modifier.padding(start = 8.dp).size(TabBarHeight.dp)
                    Box(
                        if (scrolling == null)
                            orb.glass({ Lens.glass.chrome }, CircleShape, tone = actionTone)
                        else
                            orb.glass(
                                { Lens.glass.chrome },
                                CircleShape,
                                tone = actionTone,
                                morph = {
                                    scaleX = between(1f, MiniBarSize / TabBarHeight)
                                    scaleY = scaleX
                                    translationY = drop * small
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.graphicsLayer { translationY = drop * small },
                            contentAlignment = Alignment.Center,
                        ) {
                            LocalContentColor(derived { onGlass(actionTone) }) { action() }
                        }
                    }
                }
            }
        }
        if (scrolling != null)
            MiniBar(items, { selected }, { small }, lens, rtl, scrolling::showBars)
        // The lens. At rest it's invisible, which costs nothing, and ready for the next touch.
        Box(
            Modifier.height(TabBarHeight.dp)
                .width { (lens.lensWidth / density).dp }
                .offset {
                    val x = lens.shownCenter - lens.lensWidth / 2f
                    Offset(if (rtl()) -x else x, 0f)
                }
                .graphicsLayer { alpha = if (lens.isUp) 1f else 0f }
                .glass(
                    lens::style,
                    LensShape.Capsule,
                    morph = {
                        scaleX = lens.shownWidth / lens.lensWidth.coerceAtLeast(1f)
                        scaleY = lens.shownHeight / (TabBarHeight * density) // taller than the bar
                    },
                )
        )
    }
}

private const val TabBarHeight = 62f

/** The circle a minimized bar is. */
private const val MiniBarSize = 48f
private const val MiniSymbol = 27f
private val MinimizeSpring = Spring(420.milliseconds, bounce = 0.16f)

/**
 * The minimized [TabBar]'s inside: the selected tab's symbol, on its way between its place in the
 * bar and the circle, and a button to open the bar with.
 */
@Ui
private fun MiniBar(
    @Once items: List<TabItem>,
    @Once selected: () -> Int,
    @Once small: () -> Float,
    @Once lens: GlidingLens,
    @Once rtl: () -> Boolean,
    @Once onOpen: () -> Unit,
) {
    val density = displayDensity()
    val there by derived { small() > 0f }
    val open by derived { small() < 0.5f }
    if (!there) return
    Box(
        Modifier.size(32.dp)
            .offset {
                val half = 16f * density
                val x = lens.center + (MiniBarSize / 2f * density - lens.center) * small()
                // From the symbol's place over its label to the middle of the circle.
                val y = 23f + (TabBarHeight - MiniBarSize / 2f - 23f) * small()
                Offset(if (rtl()) half - x else x - half, y * density - half)
            }
            .graphicsLayer {
                val scale = 1f + (MiniSymbol / 32f - 1f) * small()
                scaleX = scale
                scaleY = scale
            }
            .clearAndSetSemantics {}
    ) {
        Icon(
            items[selected().coerceIn(0, items.lastIndex)].icon,
            size = 32.dp,
            tint = Lens.colors.accent,
            style = SelectedTab,
        )
    }
    if (!open)
        ButtonBase(
            onClick = onOpen,
            modifier =
                Modifier.padding(top = (TabBarHeight - MiniBarSize).dp)
                    .size(MiniBarSize.dp)
                    .semantics {
                        contentDescription { items[selected().coerceIn(0, items.lastIndex)].label }
                    },
        ) {}
}

/** The pill's room at the bar's ends, less how far it reaches over an item's edges. */
private const val TabRowInset = 7.67f

/** [away] while the symbol is drawn somewhere else, on its way to or from the minimized bar. */
@Ui
private fun TabFace(@Once item: TabItem, @Once away: () -> Boolean) {
    Column(Modifier.fillMaxWidth().height(TabBarLens.pillHeight.dp)) {
        Box(
            Modifier.fillMaxWidth().padding(top = 3.dp).graphicsLayer {
                alpha = if (away()) 0f else 1f
            },
            contentAlignment = Alignment.Center,
        ) {
            Icon(item.icon, size = 32.dp, style = SelectedTab)
        }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(
                item.label,
                style = Lens.typography.caption2.copy(fontWeight = crow.ui.FontWeight.Medium),
            )
        }
    }
}

/**
 * A floating toolbar of tactile glass actions inside a shared [GlassGroup]. Put [ToolbarButton]s
 * and spacers in [content].
 */
@Ui
public fun Toolbar(@Once modifier: Modifier = Modifier, content: @Ui () -> Unit) {
    val roving =
        RovingFocusState<Any>(
            orientation = RovingOrientation.Horizontal,
            loop = true,
            remember = true,
            selectionFollowsFocus = false,
            typeahead = null,
        )
    GlassGroup(style = { Lens.glass.chrome }, modifier = modifier, spacing = 5.dp) {
        LocalLensToolbarRoving(roving) {
            Row(
                modifier = Modifier.rovingFocus(roving),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                content()
            }
        }
    }
}

/**
 * A round glass button for a [Toolbar] (or anywhere): 44 dp, swelling under the finger when
 * enabled, built on core's headless [ButtonBase] for press/focus indication and disabled state.
 */
@Ui
public fun ToolbarButton(
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    val tone = chromeTone()
    val toolbarRoving = LocalLensToolbarRoving.current
    val buttonStyle = style {
        shape(CircleShape)
        contentColor { onGlass(tone) }
        focusVisible { border(2.dp) { Lens.colors.ring } }
        disabled { alpha(0.38f) }
    }
    val rovingModifier =
        if (toolbarRoving != null) {
            modifier.rovingItem(state = toolbarRoving, key = Any())
        } else {
            modifier
        }
    ButtonBase(
        onClick = onClick,
        modifier =
            rovingModifier
                .size(44.dp)
                .minimumTouchTarget()
                .glass(
                    style = {
                        val base = Lens.glass.chrome
                        if (enabled) base else base.copy(interactive = false)
                    },
                    shape = CircleShape,
                    tone = tone,
                ),
        style = buttonStyle,
        enabled = enabled,
        interaction = interaction,
    ) {
        content()
    }
}

/**
 * A glass label for a [Toolbar]: a title or a status between buttons, shaped like a text [Button].
 */
@Ui
public fun ToolbarTitle(text: String, @Once modifier: Modifier = Modifier) {
    val tone = chromeTone()
    Box(
        modifier
            .height(44.dp)
            .glass({ Lens.glass.chrome }, ButtonSize.Md.shape, tone = tone)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        LocalContentColor(derived { onGlass(tone) }) {
            Text(text, style = Lens.typography.headline)
        }
    }
}

/**
 * Foreground ink on chrome glass: uses [LensColors.label] when it matches [tone], else crisp
 * contrast ink.
 */
internal fun onGlass(tone: GlassTone): Int {
    val darkContent = tone.prefersDarkContent.value
    return when {
        darkContent == !Lens.colors.dark -> Lens.colors.label
        darkContent -> 0xE6000000.toInt()
        else -> 0xFFFFFFFF.toInt()
    }
}

/**
 * A tone for chrome glass, starting from the theme (light glass in a light theme) until it's
 * sampled.
 */
@Ui
internal fun chromeTone(): GlassTone = GlassTone(if (untrack { Lens.colors.dark }) 0.15f else 0.9f)
