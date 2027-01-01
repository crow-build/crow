package crow.ui

import crow.motion.Spring
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Lane
import crow.signals.Read
import crow.signals.derived
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.style.Interaction
import crow.style.Style
import crow.style.contentColor
import crow.style.style

// --- Headless SwipeToDismiss / Swipe Actions ------------------------------------------------

/** Settled anchor value for [SwipeToDismissState] and [SwipeToDismissBase]. */
public enum class SwipeToDismissValue {
    /** Resting at center (`0 px` offset). */
    Settled,
    /** Swiped toward the end edge (right in LTR, left in RTL). */
    StartToEnd,
    /** Swiped toward the start edge (left in LTR, right in RTL). */
    EndToStart,
}

/**
 * Reactive controller for [SwipeToDismissBase] built directly on Crow's [AnchoredDraggableState].
 *
 * Exposes live [currentValue], [targetValue], [offset], and [progress] signals so background action
 * icons (archive, reply, delete) animate in the layer phase with zero relayout.
 */
public class SwipeToDismissState(
    initialValue: SwipeToDismissValue = SwipeToDismissValue.Settled,
    public val confirmValueChange: (SwipeToDismissValue) -> Boolean = { true },
    positionalThreshold: (totalDistance: Float) -> Float = { it * 0.4f },
    velocityThreshold: () -> Float = { AnchoredDraggableState.DEFAULT_VELOCITY_THRESHOLD_PX },
    spring: Spring = Spring.Snappy,
) {
    /** Underlying [AnchoredDraggableState] driving drag physics and settle springs. */
    public val anchoredState: AnchoredDraggableState<SwipeToDismissValue> =
        AnchoredDraggableState(
            initialValue = initialValue,
            positionalThreshold = positionalThreshold,
            velocityThreshold = velocityThreshold,
            spring = spring,
            elastic = true,
            confirmValueChange = confirmValueChange,
        )

    /** Currently settled swipe value. Tracked. */
    public val currentValue: SwipeToDismissValue
        get() = anchoredState.currentValue

    /** Value the swipe will settle to if released now. Tracked. */
    public val targetValue: SwipeToDismissValue
        get() = anchoredState.targetValue

    /** Current horizontal translation in pixels (`0f` at rest). Tracked (`Lane.Immediate`). */
    public val offset: Float
        get() = anchoredState.offset.let { if (it.isNaN()) 0f else it }

    /** Normalized drag progress in `0f..1f` away from [SwipeToDismissValue.Settled]. Tracked. */
    public val progress: Float
        get() {
            val o = anchoredState.offset
            if (o.isNaN() || o == 0f) return 0f
            val anchors = anchoredState.anchors
            val edge = if (o > 0f) anchors.maxAnchor() else anchors.minAnchor()
            if (edge.isNaN() || edge == 0f) return 0f
            return (kotlin.math.abs(o) / kotlin.math.abs(edge)).coerceIn(0f, 1f)
        }

    /** Programmatically animates back to [SwipeToDismissValue.Settled]. */
    public fun reset() {
        if (anchoredState.anchors.hasAnchorFor(SwipeToDismissValue.Settled)) {
            anchoredState.animateTo(SwipeToDismissValue.Settled)
        }
    }

    /**
     * Programmatically animates to [direction] if [confirmValueChange] allows it. Returns `true`
     * when the transition was accepted and started, or `false` if vetoed or unanchored.
     */
    public fun dismiss(direction: SwipeToDismissValue): Boolean {
        if (!anchoredState.anchors.hasAnchorFor(direction)) return false
        if (!confirmValueChange(direction)) return false
        anchoredState.animateTo(direction)
        return true
    }

    internal fun stop() {
        val cur = anchoredState.currentValue
        if (anchoredState.anchors.hasAnchorFor(cur)) {
            anchoredState.snapTo(cur)
        }
    }
}

/**
 * Headless swipe-to-dismiss / swipe-action row built on [Modifier.anchoredDraggable].
 *
 * Updates horizontal translation strictly in the layer phase (`Modifier.graphicsLayer`), supports
 * independent start-to-end and end-to-start enabling, and exposes TalkBack custom actions so swipe
 * actions remain accessible without touch drags.
 */
@Ui
public fun SwipeToDismissBase(
    @Once state: SwipeToDismissState = SwipeToDismissState(),
    @Once modifier: Modifier = Modifier,
    @Once enableDismissFromStartToEnd: Boolean = true,
    @Once enableDismissFromEndToStart: Boolean = true,
    @Once dismissLabel: String = "Dismiss",
    @Once onDismissed: ((SwipeToDismissValue) -> Unit)? = null,
    backgroundContent: @Ui (state: SwipeToDismissState) -> Unit = {},
    content: @Ui () -> Unit,
) {
    renderEffect({ state.currentValue }) { value, prev ->
        if (prev != null && value != SwipeToDismissValue.Settled && prev != value) {
            onDismissed?.invoke(value)
        }
    }
    onCleanup { state.stop() }

    val density = displayDensity()
    val dir = layoutDirection()
    val contentHeightPx = externalSignal(0, lane = Lane.Immediate)
    val widthPx = externalSignal(0, lane = Lane.Immediate)

    renderEffect({
        (widthPx.value shl 1) or (if (dir.value == crow.runtime.LayoutDirection.Rtl) 1 else 0)
    }) { packed, _ ->
        val width = packed ushr 1
        if (width <= 0) return@renderEffect
        val rtl = (packed and 1) != 0
        val w = width.toFloat()
        val startToEndOffset = if (rtl) -w else w
        val endToStartOffset = if (rtl) w else -w
        val anchors = DraggableAnchors {
            SwipeToDismissValue.Settled at 0f
            if (enableDismissFromStartToEnd) SwipeToDismissValue.StartToEnd at startToEndOffset
            if (enableDismissFromEndToStart) SwipeToDismissValue.EndToStart at endToStartOffset
        }
        state.anchoredState.updateAnchors(anchors)
    }

    val a11yModifier =
        if (enableDismissFromStartToEnd || enableDismissFromEndToStart) {
            val defaultDir =
                if (enableDismissFromEndToStart) SwipeToDismissValue.EndToStart
                else SwipeToDismissValue.StartToEnd
            Modifier.semantics {
                action(dismissLabel) { state.dismiss(defaultDir) }
            }
        } else {
            Modifier
        }

    Box(
        modifier =
            modifier.then(a11yModifier).onSizeChanged { width, _ ->
                if (width > 0 && widthPx.peek() != width) widthPx.value = width
            }
    ) {
        Box(Modifier.fillMaxWidth().height { (contentHeightPx.value / density).dp }) {
            backgroundContent(state)
        }
        Box(
            Modifier.fillMaxWidth()
                .onSizeChanged { _, h ->
                    if (h > 0 && contentHeightPx.peek() != h) contentHeightPx.value = h
                }
                .anchoredDraggable(
                    state = state.anchoredState,
                    orientation = Orientation.Horizontal,
                    enabled = enableDismissFromStartToEnd || enableDismissFromEndToStart,
                )
        ) {
            content()
        }
    }
}

// --- Headless Selection Group (Tabs, Segmented Controls, Filter Chips, Radio Groups) --------

/**
 * Headless reactive selection controller supporting both single-selection and multi-selection
 * groups (tabs, segmented controls, filter chips, radio groups, list selection).
 *
 * All reads are tracked fine-grained signals so toggling one item updates only the two affected
 * items with zero recomposition of sibling items.
 */
public class SelectionGroupState<T>(
    initialSelection: Set<T> = emptySet(),
    public val multiSelect: Boolean = false,
    public val allowEmpty: Boolean = true,
) {
    private val selectedSignal =
        externalSignal(
            if (!multiSelect && initialSelection.size > 1) setOf(initialSelection.first())
            else initialSelection,
            lane = Lane.Immediate,
        )

    /** Currently selected items. Tracked. */
    public val selected: Read<Set<T>>
        get() = selectedSignal

    /**
     * First selected item (primary selection in single-select mode), or `null` if empty. Tracked.
     */
    public val selectedItem: Read<T?> = derived { selectedSignal.value.firstOrNull() }

    /** Returns `true` when [item] is currently selected. Tracked. */
    public fun isSelected(item: T): Boolean = item in selectedSignal.value

    /** Selects [item] (replacing the previous selection when [multiSelect] is `false`). */
    public fun select(item: T) {
        val current = selectedSignal.peek()
        if (multiSelect) {
            if (item !in current) selectedSignal.value = current + item
        } else {
            if (current.size != 1 || item !in current) selectedSignal.value = setOf(item)
        }
    }

    /** Toggles [item]'s membership in [selected], honoring [multiSelect] and [allowEmpty]. */
    public fun toggle(item: T) {
        val current = selectedSignal.peek()
        if (item in current) {
            if (allowEmpty || current.size > 1) {
                selectedSignal.value = current - item
            }
        } else {
            selectedSignal.value = if (multiSelect) current + item else setOf(item)
        }
    }

    /** Clears all selections (when [allowEmpty] is `true`). */
    public fun clear() {
        if (allowEmpty && selectedSignal.peek().isNotEmpty()) {
            selectedSignal.value = emptySet()
        }
    }

    public companion object {
        /** Creates a single-select [SelectionGroupState] initialized to [initial]. */
        public fun <T> single(initial: T, allowEmpty: Boolean = false): SelectionGroupState<T> =
            SelectionGroupState(setOf(initial), multiSelect = false, allowEmpty = allowEmpty)
    }
}

/**
 * Headless selectable item inside a [SelectionGroupState] (for custom tabs, segmented buttons,
 * filter chips, or radio rows).
 *
 * Automatically binds [Interaction.SELECTED], [LocalContentColor], [LocalTextStyle],
 * [LocalIndication], and TalkBack selection semantics ([role], defaulting to [Role.Tab]).
 */
@Ui
public fun <T> SelectableItemBase(
    @Once item: T,
    @Once state: SelectionGroupState<T>,
    @Once modifier: Modifier = Modifier,
    @Once style: Style = Style.None,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    @Once role: Int = Role.Tab,
    @Once onSelect: ((T) -> Unit)? = null,
    content: @Ui () -> Unit,
) {
    ToggleBase(
        checked = state.isSelected(item),
        onCheckedChange = {
            val wasSelected = item in state.selected.peek()
            state.toggle(item)
            if (!wasSelected && item in state.selected.peek()) {
                onSelect?.invoke(item)
            }
        },
        modifier = modifier,
        style = style,
        enabled = enabled,
        interaction = interaction,
        role = role,
        content = content,
    )
}

// --- Headless Disclosure / Accordion --------------------------------------------------------

/** Reactive controller for a headless collapsible [DisclosureBase] / accordion section. */
public class DisclosureState(initialExpanded: Boolean = false) {
    private val expandedSignal = externalSignal(initialExpanded, lane = Lane.Immediate)

    /** Whether the disclosure content is currently expanded. Tracked. */
    public val isExpanded: Boolean
        get() = expandedSignal.value

    /** Expands the disclosure. */
    public fun expand() {
        expandedSignal.value = true
    }

    /** Collapses the disclosure. */
    public fun collapse() {
        expandedSignal.value = false
    }

    /** Toggles between expanded and collapsed states. */
    public fun toggle() {
        expandedSignal.value = !expandedSignal.peek()
    }
}

/**
 * Headless disclosure / accordion primitive wiring a clickable [trigger] (with TalkBack
 * `"Expanded"` / `"Collapsed"` state description and [Interaction.SELECTED]) to collapsible
 * [content] animated via [AnimatedVisibility].
 */
@Ui
public fun DisclosureBase(
    @Once state: DisclosureState = DisclosureState(),
    @Once modifier: Modifier = Modifier,
    @Once triggerStyle: Style = Style.None,
    @Once interaction: Interaction = Interaction(),
    @Once transition: VisibilityTransition = VisibilityTransition.ExpandVertically,
    trigger: @Ui (expanded: Boolean) -> Unit,
    content: @Ui () -> Unit,
) {
    val styleContentColor = triggerStyle.contentColor(interaction)
    val parentContentColor = LocalContentColor.current
    val contentColor =
        if (parentContentColor == null) {
            styleContentColor
        } else {
            derived {
                val c = styleContentColor.value
                if (c != Unspecified) c else parentContentColor.value
            }
        }
    val defaultIndication = LocalIndication.current

    Column(modifier) {
        LocalContentColor(contentColor) {
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .interaction(interaction)
                        .let {
                            if (defaultIndication != null)
                                it.defaultIndication(interaction, defaultIndication)
                            else it
                        }
                        .style(triggerStyle, interaction)
                        .clickable { state.toggle() }
                        .semantics {
                            expanded { state.isExpanded }
                            stateDescription { if (state.isExpanded) "Expanded" else "Collapsed" }
                            expand(available = { !state.isExpanded }) {
                                state.expand()
                                true
                            }
                            collapse(available = { state.isExpanded }) {
                                state.collapse()
                                true
                            }
                        }
            ) {
                renderEffect({ state.isExpanded }) { expanded, _ ->
                    interaction.set(Interaction.SELECTED, expanded)
                }
                trigger(state.isExpanded)
            }
        }
        AnimatedVisibility(visible = state.isExpanded, transition = transition) {
            content()
        }
    }
}
