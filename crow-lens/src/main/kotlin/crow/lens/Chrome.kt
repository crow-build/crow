package crow.lens

import crow.motion.animateFloat
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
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
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.Orientation
import crow.ui.Row
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.Symbol
import crow.ui.SymbolEffect
import crow.ui.SymbolStyle
import crow.ui.Text
import crow.ui.ToggleBase
import crow.ui.TypeaheadState
import crow.ui.background
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.draggable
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
import crow.ui.size
import crow.ui.weight
import crow.ui.width
import kotlin.math.roundToInt
import kotlin.math.tanh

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
 */
@Ui
public fun TabBar(
    @Once items: List<TabItem>,
    selected: Int,
    @Once onSelect: (Int) -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once action: (@Ui () -> Unit)? = null,
    @Once navigationBarInsets: Boolean = true,
) {
    var width by signal(0)
    var dragging by signal(false)
    var dragIndex by signal(0f)
    var rawIndex = 0f
    val density = displayDensity()
    val dir = layoutDirection()
    val n = items.size.coerceAtLeast(1)
    val maxIdx = (n - 1).toFloat()
    val at by
        animateFloat(LensMotion.snappy) {
            if (dragging) dragIndex.coerceIn(0f, maxIdx) else selected.toFloat()
        }
    val activeTab = derived {
        if (dragging) dragIndex.roundToInt().coerceIn(0, n - 1) else selected
    }
    fun rubberBand(v: Float): Float =
        when {
            v < 0f -> -0.18f * tanh(-v * 2.5f)
            v > maxIdx -> maxIdx + 0.18f * tanh((v - maxIdx) * 2.5f)
            else -> v
        }
    val dragState = DraggableState { deltaPx ->
        val segW = ((width - 8f * density) / n).coerceAtLeast(1f)
        val sign = if (dir.value == LayoutDirection.Rtl) -1f else 1f
        rawIndex += (deltaPx * sign) / segW
        dragIndex = rubberBand(rawIndex)
    }
    val tone = chromeTone()
    val actionTone = chromeTone()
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
        // Keep the action orb as a crisp separate circle (12 dp gap > 6 dp * 1.5 smooth-union
        // radius) at rest, subtly kissing only when pulled together under a finger.
        GlassGroup(
            style = { Lens.glass.chrome },
            modifier = Modifier.fillMaxWidth(),
            spacing = 6.dp,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.weight(1f)
                        .height(62.dp)
                        .glass(
                            { Lens.glass.chrome },
                            shape = LensShape.Capsule,
                            tone = tone,
                        )
                        .onSizeChanged { w, _ -> width = w }
                        .draggable(
                            state = dragState,
                            orientation = Orientation.Horizontal,
                            startDragImmediately = false,
                            onDragStarted = { started ->
                                val segW = ((width - 8f * density) / n).coerceAtLeast(1f)
                                val localX =
                                    if (dir.value == LayoutDirection.Rtl) {
                                        (width - 4f * density) - started.x
                                    } else {
                                        started.x - 4f * density
                                    }
                                rawIndex = (localX / segW - 0.5f).coerceIn(0f, maxIdx)
                                dragIndex = rawIndex
                                dragging = true
                            },
                            onDragStopped = {
                                val target = rawIndex.roundToInt().coerceIn(0, n - 1)
                                dragging = false
                                if (target != untrack { selected }) onSelect(target)
                            },
                        )
                        .padding(4.dp)
                ) {
                    Box(
                        Modifier.height(54.dp)
                            .width { ((width / density - 8f) / n).coerceAtLeast(0f).dp }
                            .offset {
                                val sign = if (dir.value == LayoutDirection.Rtl) -1f else 1f
                                Offset(at * (width - 8f * density) / n * sign, 0f)
                            }
                            .graphicsLayer { alpha = if (dragging) 0f else 1f }
                            .background(Lens.colors.tertiaryFill, LensShape.Capsule)
                    )
                    Row(
                        Modifier.fillMaxWidth().height(54.dp).rovingFocus(roving),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for ((i, item) in items.withIndex()) {
                            var bounceCount by signal(0)
                            renderEffect({ selected == i }) { isSelected, prev ->
                                if (isSelected && prev == false) bounceCount++
                            }
                            ToggleBase(
                                checked = activeTab.value == i,
                                onCheckedChange = { onSelect(i) },
                                modifier =
                                    Modifier.weight(1f)
                                        .height(54.dp)
                                        .rovingItem(
                                            state = roving,
                                            key = i,
                                            label = { item.label },
                                        ),
                                role = LNode.ROLE_TAB,
                            ) {
                                Column(Modifier.fillMaxWidth().height(54.dp)) {
                                    LocalContentColor(
                                        derived {
                                            if (activeTab.value == i) Lens.colors.accent
                                            else onGlass(tone)
                                        }
                                    ) {
                                        Box(
                                            Modifier.fillMaxWidth().padding(top = 6.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            // Selecting a tab fills its symbol and bolds it on
                                            // springs (with the variable fonts), and bounces only
                                            // the newly selected tab.
                                            Icon(
                                                item.icon,
                                                size = 26.dp,
                                                style =
                                                    if (activeTab.value == i) SelectedTab
                                                    else SymbolStyle.Regular,
                                                effect = SymbolEffect.Bounce,
                                                trigger = bounceCount,
                                            )
                                        }
                                        Box(
                                            Modifier.fillMaxWidth(),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                item.label,
                                                style =
                                                    Lens.typography.caption2.copy(
                                                        fontWeight = crow.ui.FontWeight.Medium
                                                    ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (action != null) {
                    Box(
                        Modifier.padding(start = 12.dp)
                            .size(62.dp)
                            .glass({ Lens.glass.chrome }, shape = CircleShape, tone = actionTone),
                        contentAlignment = Alignment.Center,
                    ) {
                        LocalContentColor(derived { onGlass(actionTone) }) { action() }
                    }
                }
            }
        }
        // While dragging across tabs: clear refractive Liquid Glass lens (outside GlassGroup,
        // blur = 0 dp) gliding smoothly over the tab icons & labels.
        if (dragging) {
            Box(
                Modifier.padding(start = 4.dp, top = 2.dp)
                    .height(58.dp)
                    .width { ((width / density - 8f) / n + 8f).coerceAtLeast(0f).dp }
                    .offset {
                        val sign = if (dir.value == LayoutDirection.Rtl) -1f else 1f
                        Offset((dragIndex * (width - 8f * density) / n - 4f * density) * sign, 0f)
                    }
                    .glass(
                        LensGlass.Lens.copy(interactive = false, tint = 0x10FFFFFF),
                        LensShape.Capsule,
                    )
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
