package crow.lens

import crow.motion.animateFloat
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.style.Interaction
import crow.style.style
import crow.symbols.Symbols
import crow.symbols.rounded.KeyboardArrowDown
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.DisclosureBase
import crow.ui.DisclosureState
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.VisibilityTransition
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.padding
import crow.ui.weight

internal class AccordionCoordinator(private val single: Boolean) {
    private val items = ArrayList<DisclosureState>()

    fun register(state: DisclosureState) {
        if (state !in items) items.add(state)
    }

    fun unregister(state: DisclosureState) {
        items.remove(state)
    }

    fun onExpanded(expanded: DisclosureState) {
        if (!single) return
        for (other in items) {
            if (other !== expanded && other.isExpanded) {
                other.collapse()
            }
        }
    }
}

private val LocalAccordionCoordinator: Context<AccordionCoordinator?> = contextOf(null)

/**
 * Restrained shadcn-style accordion container grouping [AccordionItem] sections inside a
 * hairline-bordered Zinc surface card.
 *
 * When [single] is `true`, expanding one [AccordionItem] automatically collapses any other expanded
 * sibling inside this [Accordion].
 */
@Ui
public fun Accordion(
    @Once modifier: Modifier = Modifier,
    @Once single: Boolean = false,
    content: @Ui () -> Unit,
) {
    val coordinator = AccordionCoordinator(single = single)
    val shape = ContinuousCornerShape(LensRadius.lg)
    LocalAccordionCoordinator(coordinator) {
        Column(
            modifier
                .fillMaxWidth()
                .background(Lens.colors.card, shape)
                .border(1.dp, Lens.colors.border, shape)
                .clip(shape)
        ) {
            content()
        }
    }
}

/**
 * Collapsible section inside an [Accordion] (or standalone), built strictly on core's headless
 * [DisclosureBase].
 *
 * Exposes TalkBack `"Expanded"` / `"Collapsed"` state descriptions and expand/collapse actions from
 * core, while rotating the trailing chevron strictly in the hardware layer phase.
 */
@Ui
public fun AccordionItem(
    title: String,
    @Once modifier: Modifier = Modifier,
    @Once state: DisclosureState = DisclosureState(),
    @Once divider: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    val coordinator = LocalAccordionCoordinator.current
    if (coordinator != null) {
        coordinator.register(state)
        renderEffect({ state.isExpanded }) { expanded, prev ->
            if (expanded && prev != true) {
                coordinator.onExpanded(state)
            }
        }
        onCleanup { coordinator.unregister(state) }
    }

    val triggerStyle = style {
        contentColor { Lens.colors.foreground }
        pressed { background { Lens.colors.tertiaryFill } }
    }

    Column(modifier.fillMaxWidth()) {
        DisclosureBase(
            state = state,
            modifier = Modifier.fillMaxWidth(),
            triggerStyle = triggerStyle,
            interaction = interaction,
            transition = VisibilityTransition.ExpandVertically,
            trigger = { expanded ->
                val rotationDeg = animateFloat(LensMotion.snappy) { if (expanded) 180f else 0f }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title,
                        style = Lens.typography.headline.copy(fontWeight = FontWeight.Medium),
                        modifier = Modifier.weight(1f),
                    )
                    Box(Modifier.graphicsLayer { rotation = rotationDeg.value }) {
                        Icon(
                            Symbols.Rounded.KeyboardArrowDown,
                            size = 20.dp,
                            tint = Lens.colors.mutedForeground,
                        )
                    }
                }
            },
            content = {
                Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp)) {
                    LocalContentColor(derived { Lens.colors.mutedForeground }) {
                        content()
                    }
                }
            },
        )
        if (divider) {
            Box(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(0.5f.dp)
                    .background(Lens.colors.separator)
            )
        }
    }
}
