package crow.ui

import crow.ui.node.LNode

/**
 * What TalkBack announces a node as, for `role` parameters ([ToggleBase], [SelectableItemBase]) and
 * [Modifier.semanticsRole]: `ToggleBase(checked, onCheckedChange, role = Role.Tab)` is a tab.
 *
 * Components set their own role (a [ButtonBase] is a button, a [SwitchBase] a switch); pass one
 * when a behavior plays a different part than its default, such as a toggle that is a tab.
 */
public object Role {
    /** No role: TalkBack reads the content only. */
    public const val None: Int = LNode.ROLE_NONE

    /** A button: "double-tap to activate". */
    public const val Button: Int = LNode.ROLE_BUTTON

    /** A checkbox, announced with its checked state. */
    public const val Checkbox: Int = LNode.ROLE_CHECKBOX

    /** A switch, announced with its on/off state. */
    public const val Switch: Int = LNode.ROLE_SWITCH

    /** One choice of a [RadioGroup]. */
    public const val RadioButton: Int = LNode.ROLE_RADIO

    /** A tab, announced as selected when it is the current one. */
    public const val Tab: Int = LNode.ROLE_TAB

    /** The container of [RadioButton]s. */
    public const val RadioGroup: Int = LNode.ROLE_RADIO_GROUP

    /** A progress bar or spinner (see [Modifier.rangeSemantics]). */
    public const val ProgressIndicator: Int = LNode.ROLE_PROGRESS

    /** An adjustable value (see [Modifier.rangeSemantics] with `onSetValue`). */
    public const val Slider: Int = LNode.ROLE_SLIDER

    /** A navigation link, as [Link] is. */
    public const val Link: Int = LNode.ROLE_LINK

    /** The container of [Tab]s, announced as a single-selection tab list collection. */
    public const val TabList: Int = LNode.ROLE_TAB_LIST

    /** A swipeable page container (`HorizontalPager`, `VerticalPager`). */
    public const val Pager: Int = LNode.ROLE_PAGER

    /** A two-thumb range slider (`RangeSliderBase`) with an atomic start..end value. */
    public const val RangeSlider: Int = LNode.ROLE_RANGE_SLIDER
}
