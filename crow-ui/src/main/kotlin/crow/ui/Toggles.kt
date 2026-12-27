package crow.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.isLiveProp
import crow.signals.Context
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.renderEffect
import crow.signals.untrack
import crow.style.Interaction
import crow.style.Style
import crow.style.contentColor
import crow.style.style
import crow.ui.node.LNode
import crow.ui.node.notifyAccessibilityChange
import crow.ui.node.rangeBoundsInfo
import crow.ui.node.setRangeAdjust
import crow.ui.node.setRangeBoundsAdjust

/**
 * Unstyled toggle (RFC §13.1): provides checked/selected state wiring, click handling, focus,
 * [LocalIndication] feedback, and semantics with no visual chrome of its own; appearance comes from
 * [style].
 *
 * Tapping invokes [onCheckedChange] on the UI thread with `!checked` (the caller owns the state).
 * [checked] drives [Interaction.SELECTED] so [style]'s `selected { }` block and descendant nodes
 * sharing [interaction] (such as a switch's thumb) update in place. [role] configures the
 * accessibility role ([Role.Switch], [Role.Checkbox], [Role.RadioButton], or [Role.Tab], which
 * announces *selected* rather than *checked*). Like [ButtonBase], the style's resolved content
 * color and base text style cascade into [content] via [LocalContentColor] and [LocalTextStyle].
 *
 * [checked] and [enabled] are live; [onCheckedChange], [modifier], [style], [interaction], and
 * [role] are `@Once`. Prefer [SwitchBase], [CheckboxBase], and [RadioButtonBase] when you want the
 * standard role pre-configured. Must be called on the UI thread inside a `@Ui` scope.
 */
@Ui
public fun ToggleBase(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once style: Style = Style.None,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    @Once role: Int = Role.Switch,
    content: @Ui () -> Unit = {},
) {
    fun setEnabled(on: Boolean) {
        interaction.set(Interaction.DISABLED, !on)
        if (!on) {
            interaction.set(Interaction.PRESSED, false)
            interaction.set(Interaction.HOVERED, false)
        }
    }
    setEnabled(untrack { enabled })
    if (isLiveProp(enabled))
        renderEffect({ enabled }) { on, prev -> if (prev != null) setEnabled(on) }
    val initialChecked = untrack { checked }
    interaction.set(Interaction.SELECTED, initialChecked)
    val checkedIsLive = isLiveProp(checked)
    if (checkedIsLive)
        renderEffect({ checked }) { on, prev ->
            if (prev != null) interaction.set(Interaction.SELECTED, on)
        }
    val styleContentColor = style.contentColor(interaction)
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
    val textStyle = style.textStyle
    val defaultIndication = LocalIndication.current
    val tab = role == LNode.ROLE_TAB
    LocalContentColor(contentColor) {
        Box(
            modifier
                .interaction(interaction)
                .clickable { if (!interaction.has(Interaction.DISABLED)) onCheckedChange(!checked) }
                .semantics {
                    this.role = role
                    if (checkedIsLive) {
                        if (tab) selected { checked } else checked { checked }
                    } else {
                        if (tab) selected = initialChecked else this.checked = initialChecked
                    }
                }
                .let {
                    if (defaultIndication != null)
                        it.defaultIndication(interaction, defaultIndication)
                    else it
                }
                .style(style, interaction),
            contentAlignment = Alignment.Center,
        ) {
            if (textStyle != null) LocalTextStyle(textStyle) { content() } else content()
        }
    }
}

/**
 * An unstyled switch: [ToggleBase] with the switch role. The look (track, thumb) comes from styles.
 */
@Ui
public fun SwitchBase(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once style: Style = Style.None,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit = {},
) {
    ToggleBase(checked, onCheckedChange, modifier, style, enabled, interaction, LNode.ROLE_SWITCH) {
        content()
    }
}

/** An unstyled checkbox: [ToggleBase] with the checkbox role. */
@Ui
public fun CheckboxBase(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once style: Style = Style.None,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit = {},
) {
    ToggleBase(
        checked,
        onCheckedChange,
        modifier,
        style,
        enabled,
        interaction,
        LNode.ROLE_CHECKBOX,
    ) {
        content()
    }
}

private val LocalRadioGroupRoving: Context<RovingFocusState<Any>?> = contextOf(null)

/**
 * A headless radio button: tapping calls [onClick] (it selects; it never deselects itself: the
 * group's state does that), and [selected] shows through [Interaction.SELECTED].
 *
 * When placed inside [RadioGroup], automatically joins its roving focus group (one Tab stop on the
 * selected option, arrow/D-pad navigation with selection following focus, and typeahead).
 */
@Ui
public fun RadioButtonBase(
    selected: Boolean,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once style: Style = Style.None,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    content: @Ui () -> Unit = {},
) {
    val radioGroupRoving = LocalRadioGroupRoving.current
    val resolvedModifier =
        if (radioGroupRoving != null) {
            val itemKey = Any()
            modifier.rovingItem(
                state = radioGroupRoving,
                key = itemKey,
                preferred = { untrack { selected } },
                onActivate = { if (!untrack { selected }) onClick() },
            )
        } else {
            modifier
        }
    ToggleBase(
        selected,
        { onClick() },
        resolvedModifier,
        style,
        enabled,
        interaction,
        LNode.ROLE_RADIO,
    ) {
        content()
    }
}

/**
 * A headless radio group: a column of [RadioButtonBase]s that accessibility services announce as
 * one group and keyboard/D-pad users navigate as a single Tab stop (all four arrows wrap and skip
 * disabled options, horizontal arrows mirror in RTL, selection follows focus, and typeahead jumps
 * by label). Exclusivity is the caller's state (`selected = option == choice`), as in Compose.
 */
@Ui
public fun RadioGroup(@Once modifier: Modifier = Modifier, content: @Ui () -> Unit) {
    val roving =
        RovingFocusState<Any>(
            orientation = RovingOrientation.Both,
            loop = true,
            remember = false,
            selectionFollowsFocus = true,
            typeahead = TypeaheadState(),
        )
    LocalRadioGroupRoving(roving) {
        Column(modifier.semanticsRole(LNode.ROLE_RADIO_GROUP).rovingFocus(roving)) { content() }
    }
}

/** Sets a node's semantics role without making it clickable (a group, a progress indicator). */
internal class RoleModifier(outer: Modifier, private val role: Int) : Modifier(outer) {
    override val isSemanticsLink: Boolean
        get() = true

    override fun applySelf(node: LNode, env: UiEnv) {
        node.role = role
    }
}

/**
 * Assigns an accessibility [role] (a [Role], such as [Role.RadioGroup] or [Role.ProgressIndicator];
 * RFC §8.8) to this node without making it interactive. Read once at mount.
 */
public fun Modifier.semanticsRole(role: Int): Modifier = RoleModifier(this, role)

/**
 * Exposes a numeric value within `[min, max]` (such as progress or a slider level) to accessibility
 * services (RFC §8.8). [current] is tracked in a semantics-phase render effect scoped to the node's
 * owner; [min], [max], and [step] are read once at mount.
 *
 * When [onSetValue] is non-null, the control is exposed as adjustable ([LNode.ROLE_SLIDER] if no
 * role is already set): TalkBack vertical swipes and volume keys step it by [step] (1/20 of the
 * range when `0f`), and Switch Access / Voice Access can set values directly. [onSetValue] runs on
 * the UI thread with the requested value already clamped to `[min, max]` (snap to discrete stops
 * yourself). When [onSetValue] is `null`, defaults to [LNode.ROLE_PROGRESS] if no role is set.
 */
public fun Modifier.rangeSemantics(
    min: Float = 0f,
    max: Float = 1f,
    step: Float = 0f,
    onSetValue: ((Float) -> Unit)? = null,
    current: () -> Float,
): Modifier = RangeModifier(this, min, max, step, onSetValue, current)

/**
 * Exposes a numeric value within a live `[min, max]` range (such as either thumb of a
 * [RangeSliderBase], whose upper or lower bound tracks the opposite thumb) to accessibility
 * services (RFC §8.8).
 *
 * Both [range] and [current] are tracked in a semantics-phase render effect scoped to the node's
 * owner, updating the node's accessibility bounds and current value in place whenever either
 * changes. [step] is read once at mount.
 *
 * When [onSetValue] is non-null, the control is exposed as adjustable ([LNode.ROLE_SLIDER] if no
 * role is already set): TalkBack vertical swipes and volume keys step it by [step] (1/20 of the
 * current span when `0f`), and Switch Access / Voice Access can set values directly. [onSetValue]
 * runs on the UI thread with the requested value already clamped to the live range (snap to
 * discrete stops yourself). When [onSetValue] is `null`, defaults to [LNode.ROLE_PROGRESS] if no
 * role is set.
 */
public fun Modifier.rangeSemantics(
    range: () -> ClosedFloatingPointRange<Float>,
    step: Float = 0f,
    onSetValue: ((Float) -> Unit)? = null,
    current: () -> Float,
): Modifier = DynamicRangeModifier(this, range, step, onSetValue, current)

internal class RangeModifier(
    outer: Modifier,
    private val min: Float,
    private val max: Float,
    private val step: Float,
    private val onSetValue: ((Float) -> Unit)?,
    private val current: () -> Float,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        if (node.role == LNode.ROLE_NONE)
            node.role = if (onSetValue != null) LNode.ROLE_SLIDER else LNode.ROLE_PROGRESS
        if (onSetValue != null) node.setRangeAdjust(step, onSetValue)
        val range =
            FloatArray(3).also {
                it[1] = min
                it[2] = max
            }
        renderEffect({ current() }) { v, _ ->
            range[0] = v
            if (node.rangeInfo !== range) node.rangeInfo = range
            else node.notifyAccessibilityChange()
        }
    }
}

/**
 * Exposes a two-endpoint numeric range (`start..endInclusive`) within `[min, max]` (such as
 * [RangeSliderBase]) to accessibility services and agent bridges, allowing atomic updates where
 * [onSetRange] fires once with the final range rather than moving one thumb at a time.
 *
 * [current] is tracked in a semantics-phase render effect; [min], [max], [step], and [onSetRange]
 * are read once at mount. Sets [Role.RangeSlider] if no role is already assigned.
 */
public fun Modifier.rangeSliderSemantics(
    min: Float = 0f,
    max: Float = 1f,
    step: Float = 0f,
    onSetRange: ((ClosedFloatingPointRange<Float>) -> Unit)? = null,
    current: () -> ClosedFloatingPointRange<Float>,
): Modifier = RangeSliderModifier(this, min, max, step, onSetRange, current)

internal class RangeSliderModifier(
    outer: Modifier,
    private val min: Float,
    private val max: Float,
    private val step: Float,
    private val onSetRange: ((ClosedFloatingPointRange<Float>) -> Unit)?,
    private val current: () -> ClosedFloatingPointRange<Float>,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        if (node.role == LNode.ROLE_NONE) node.role = LNode.ROLE_RANGE_SLIDER
        if (onSetRange != null) {
            node.setRangeBoundsAdjust(step) { start, end -> onSetRange(start..end) }
        }
        val bounds =
            FloatArray(4).also {
                it[2] = min
                it[3] = max
            }
        var prevStart = Float.NaN
        var prevEnd = Float.NaN
        var version = 0
        renderEffect({
            val r = current()
            val s = r.start.coerceIn(min, max)
            val e = r.endInclusive.coerceIn(s, max)
            if (s != prevStart || e != prevEnd) {
                prevStart = s
                prevEnd = e
                bounds[0] = s
                bounds[1] = e
                version++
            }
            version
        }) { v, prev ->
            if (prev == null || v != prev) {
                if (node.rangeBoundsInfo !== bounds) node.rangeBoundsInfo = bounds
                else node.notifyAccessibilityChange()
            }
        }
    }
}

internal class DynamicRangeModifier(
    outer: Modifier,
    private val range: () -> ClosedFloatingPointRange<Float>,
    private val step: Float,
    private val onSetValue: ((Float) -> Unit)?,
    private val current: () -> Float,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        if (node.role == LNode.ROLE_NONE)
            node.role = if (onSetValue != null) LNode.ROLE_SLIDER else LNode.ROLE_PROGRESS
        if (onSetValue != null) node.setRangeAdjust(step, onSetValue)
        val info = FloatArray(3)
        var prevCur = Float.NaN
        var prevMin = Float.NaN
        var prevMax = Float.NaN
        var version = 0
        renderEffect({
            val r = range()
            val min = r.start
            val max = r.endInclusive.coerceAtLeast(min)
            val cur = current().coerceIn(min, max)
            if (cur != prevCur || min != prevMin || max != prevMax) {
                prevCur = cur
                prevMin = min
                prevMax = max
                info[0] = cur
                info[1] = min
                info[2] = max
                version++
            }
            version
        }) { v, prev ->
            if (prev == null || v != prev) {
                if (node.rangeInfo !== info) node.rangeInfo = info
                else node.notifyAccessibilityChange()
            }
        }
    }
}
