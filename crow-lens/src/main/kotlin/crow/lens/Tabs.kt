package crow.lens

import crow.motion.animateFloat
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.Lane
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.externalSignal
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.style.style
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.Role
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.SelectableItemBase
import crow.ui.SelectionGroupState
import crow.ui.Text
import crow.ui.TypeaheadState
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.layoutDirection
import crow.ui.minimumTouchTarget
import crow.ui.offset
import crow.ui.onPlaced
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.rovingFocus
import crow.ui.rovingItem
import crow.ui.semanticsRole
import crow.ui.weight
import crow.ui.width

internal class TabsContext(
    val state: SelectionGroupState<String>,
    val onValueChange: ((String) -> Unit)? = null,
)

internal class TabListTracker(
    val roving: RovingFocusState<String>,
) {
    private val boundsSignal =
        externalSignal<Map<String, Pair<Int, Int>>>(emptyMap(), lane = Lane.Immediate)

    val bounds: Map<String, Pair<Int, Int>>
        get() = boundsSignal.value

    fun reportTab(value: String, x: Int, width: Int) {
        val current = boundsSignal.peek()
        val entry = x to width
        if (current[value] != entry) {
            boundsSignal.value = current + (value to entry)
        }
    }

    fun removeTab(value: String) {
        val current = boundsSignal.peek()
        if (value in current) {
            boundsSignal.value = current - value
        }
    }
}

private val LocalTabsContext: Context<TabsContext?> = contextOf(null)
private val LocalTabListTracker: Context<TabListTracker?> = contextOf(null)

/**
 * Controlled shadcn-style tabs root built on core's [SelectionGroupState].
 *
 * Pair with [TabList], [TabTrigger], and [TabContent] inside [content]. Toggling tabs updates only
 * the affected trigger styles, the layer-phase sliding indicator, and the active [TabContent].
 */
@Ui
public fun Tabs(
    @Once state: SelectionGroupState<String>,
    @Once modifier: Modifier = Modifier,
    @Once onValueChange: ((String) -> Unit)? = null,
    content: @Ui () -> Unit,
) {
    LocalTabsContext(TabsContext(state, onValueChange)) {
        Column(modifier.fillMaxWidth()) {
            content()
        }
    }
}

/** Uncontrolled convenience [Tabs] root initialized to [defaultValue]. */
@Ui
public fun Tabs(
    @Once defaultValue: String,
    @Once modifier: Modifier = Modifier,
    @Once onValueChange: ((String) -> Unit)? = null,
    content: @Ui () -> Unit,
) {
    val state = SelectionGroupState.single(defaultValue, allowEmpty = false)
    Tabs(
        state = state,
        modifier = modifier,
        onValueChange = onValueChange,
        content = content,
    )
}

/**
 * Horizontal pill rail holding [TabTrigger] items inside [Tabs], with a tactile Liquid Glass
 * sliding indicator that glides smoothly on [LensMotion.snappy] between selected tabs.
 */
@Ui
public fun TabList(
    @Once modifier: Modifier = Modifier,
    @Once glassIndicator: Boolean = true,
    content: @Ui () -> Unit,
) {
    val tabs =
        requireNotNull(LocalTabsContext.current) { "TabList must be placed inside Tabs { ... }" }
    val roving =
        RovingFocusState<String>(
            orientation = RovingOrientation.Horizontal,
            loop = true,
            remember = false,
            selectionFollowsFocus = true,
            preferredKey = { untrack { tabs.state.selectedItem.value } },
            typeahead = TypeaheadState(),
        )
    val tracker = TabListTracker(roving)
    val density = displayDensity()
    val dir = layoutDirection()
    var rowWidthPx by signal(0)
    val trackShape = RoundedCornerShape(LensRadius.md)
    val pillShape = TabPillShape

    val activeRect = derived {
        val key = tabs.state.selectedItem.value ?: return@derived null
        val entry = tracker.bounds[key] ?: return@derived null
        entry.first.coerceAtLeast(0) to entry.second
    }

    val indicatorX =
        animateFloat(LensMotion.snappy) {
            activeRect.value?.first?.toFloat() ?: 0f
        }
    val indicatorWidth =
        animateFloat(LensMotion.snappy) {
            activeRect.value?.second?.toFloat() ?: 0f
        }

    Box(
        modifier
            .fillMaxWidth()
            .background(Lens.colors.secondaryBackground, trackShape)
            .border(1.dp, Lens.colors.border, trackShape)
            .padding(4.dp)
    ) {
        // Tactile sliding selection pill beneath the tab triggers.
        val hasMeasured = derived { (activeRect.value?.second ?: 0) > 0 }
        Box(
            Modifier.height(34.dp)
                .width { (indicatorWidth.value / density).coerceAtLeast(0f).dp }
                .offset {
                    val x =
                        if (dir.value == LayoutDirection.Rtl) {
                            indicatorX.value - (rowWidthPx - indicatorWidth.value)
                        } else {
                            indicatorX.value
                        }
                    Offset(x, 0f)
                }
                .graphicsLayer { alpha = if (hasMeasured.value) 1f else 0f }
        ) {
            if (glassIndicator) {
                Box(
                    Modifier.fillMaxWidth()
                        .height(34.dp)
                        .glass({ Lens.glass.control.copy(interactive = false) }, pillShape)
                        .border(0.5f.dp, Lens.colors.border, pillShape)
                )
            } else {
                Box(
                    Modifier.fillMaxWidth()
                        .height(34.dp)
                        .background(Lens.colors.card, pillShape)
                        .border(1.dp, Lens.colors.border, pillShape)
                )
            }
        }

        LocalTabListTracker(tracker) {
            Row(
                Modifier.fillMaxWidth()
                    .height(34.dp)
                    .semanticsRole(Role.TabList)
                    .rovingFocus(roving)
                    .onSizeChanged { w, _ -> rowWidthPx = w },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                content()
            }
        }
    }
}

/**
 * Selectable tab button inside a [TabList], built directly on core's headless [SelectableItemBase]
 * (`LNode.ROLE_TAB` semantics, focus, disabled state, and `Interaction.SELECTED`).
 */
@Ui
public fun TabTrigger(
    @Once value: String,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit,
) {
    val tabs =
        requireNotNull(LocalTabsContext.current) { "TabTrigger must be placed inside Tabs { ... }" }
    val tracker = LocalTabListTracker.current
    if (tracker != null) {
        onCleanup { tracker.removeTab(value) }
    }

    val triggerStyle = style {
        shape(TabPillShape)
        padding(horizontal = 12.dp)
        contentColor { Lens.colors.mutedForeground }
        textStyle(Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium))
        selected {
            contentColor { Lens.colors.foreground }
        }
        disabled {
            alpha(0.4f)
        }
    }

    val rovingModifier =
        if (tracker != null) {
            modifier.rovingItem(
                state = tracker.roving,
                key = value,
                onActivate = {
                    if (!untrack { tabs.state.isSelected(value) }) {
                        tabs.state.select(value)
                        tabs.onValueChange?.invoke(value)
                    }
                },
            )
        } else {
            modifier
        }

    SelectableItemBase(
        item = value,
        state = tabs.state,
        modifier =
            rovingModifier
                .weight(1f)
                .height(34.dp)
                .minimumTouchTarget()
                .clip(TabPillShape)
                .onPlaced { x, _, w, _ -> tracker?.reportTab(value, x, w) },
        style = triggerStyle,
        enabled = enabled,
        interaction = interaction,
        role = Role.Tab,
        onSelect = tabs.onValueChange,
        content = content,
    )
}

/** Convenience [TabTrigger] rendering a plain text [label]. */
@Ui
public fun TabTrigger(
    @Once value: String,
    label: String,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
) {
    TabTrigger(
        value = value,
        modifier = modifier,
        enabled = enabled,
        interaction = interaction,
    ) {
        Text(label)
    }
}

/**
 * Content panel paired with a [TabTrigger] of matching [value] inside [Tabs].
 *
 * Unmounts cleanly when another tab is active so inactive tabs hold zero active subscriptions.
 */
@Ui
public fun TabContent(
    @Once value: String,
    @Once modifier: Modifier = Modifier,
    content: @Ui () -> Unit,
) {
    val tabs =
        requireNotNull(LocalTabsContext.current) { "TabContent must be placed inside Tabs { ... }" }
    if (tabs.state.isSelected(value)) {
        Box(modifier.fillMaxWidth().padding(top = 12.dp)) {
            content()
        }
    }
}

/** The selected tab's pill: concentric with the [LensRadius.md] track it sits 4 dp inside. */
private val TabPillShape = RoundedCornerShape(LensRadius.concentric(LensRadius.md, 4.dp))
