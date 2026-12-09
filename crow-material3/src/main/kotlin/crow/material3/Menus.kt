package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.IntrinsicSize
import crow.ui.LocalContentColor
import crow.ui.LocalIndication
import crow.ui.LocalOverlay
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.OverlayProperties
import crow.ui.PaddingValues
import crow.ui.PaneKind
import crow.ui.PopupAlignment
import crow.ui.PopupBase
import crow.ui.PopupSide
import crow.ui.Row
import crow.ui.RovingFocusState
import crow.ui.RovingOrientation
import crow.ui.Shape
import crow.ui.TypeaheadState
import crow.ui.Unspecified
import crow.ui.clickable
import crow.ui.defaultMinSize
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.heightIn
import crow.ui.indication
import crow.ui.interaction
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.rovingFocus
import crow.ui.rovingItem
import crow.ui.semantics
import crow.ui.weight
import crow.ui.width
import crow.ui.widthIn

/**
 * Colors used by [DropdownMenuItem] in enabled and disabled states.
 *
 * Any role left as [Unspecified] resolves reactively from [MaterialTheme.colorScheme] (`onSurface`
 * for label text, `onSurfaceVariant` for leading and trailing icons, and `onSurface` at 38% alpha
 * when disabled), so switching light/dark themes while a menu is open recolors items in place
 * without remounting.
 *
 * @param textColor Label text ARGB color when enabled (`onSurface` when [Unspecified]).
 * @param leadingIconColor Leading icon ARGB color when enabled (`onSurfaceVariant` when
 *   [Unspecified]).
 * @param trailingIconColor Trailing icon ARGB color when enabled (`onSurfaceVariant` when
 *   [Unspecified]).
 * @param disabledTextColor Label text ARGB color when disabled (`onSurface` at 38% when
 *   [Unspecified]).
 * @param disabledLeadingIconColor Leading icon ARGB color when disabled (`onSurface` at 38% when
 *   [Unspecified]).
 * @param disabledTrailingIconColor Trailing icon ARGB color when disabled (`onSurface` at 38% when
 *   [Unspecified]).
 */
public class MenuItemColors(
    public val textColor: Int = Unspecified,
    public val leadingIconColor: Int = Unspecified,
    public val trailingIconColor: Int = Unspecified,
    public val disabledTextColor: Int = Unspecified,
    public val disabledLeadingIconColor: Int = Unspecified,
    public val disabledTrailingIconColor: Int = Unspecified,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MenuItemColors) return false
        return textColor == other.textColor &&
            leadingIconColor == other.leadingIconColor &&
            trailingIconColor == other.trailingIconColor &&
            disabledTextColor == other.disabledTextColor &&
            disabledLeadingIconColor == other.disabledLeadingIconColor &&
            disabledTrailingIconColor == other.disabledTrailingIconColor
    }

    override fun hashCode(): Int {
        var result = textColor
        result = 31 * result + leadingIconColor
        result = 31 * result + trailingIconColor
        result = 31 * result + disabledTextColor
        result = 31 * result + disabledLeadingIconColor
        result = 31 * result + disabledTrailingIconColor
        return result
    }
}

/**
 * Default tokens for Material 3 menus ([DropdownMenu] and [DropdownMenuItem]).
 *
 * Color and shape properties read from [MaterialTheme]; read color properties inside a tracked
 * scope so theme switches recolor an open menu in place without remounting.
 */
public object MenuDefaults {
    /** Minimum width of a Material 3 dropdown menu container (112 dp). */
    public val MinWidth: Dp = 112.dp

    /** Maximum width of a Material 3 dropdown menu container (280 dp). */
    public val MaxWidth: Dp = 280.dp

    /** Minimum height of a Material 3 [DropdownMenuItem] (48 dp touch target). */
    public val ItemMinHeight: Dp = 48.dp

    /** Vertical padding at the top and bottom inside a [DropdownMenu] container (8 dp). */
    public val VerticalPadding: Dp = 8.dp

    /**
     * Default tonal elevation for a dropdown menu (0 dp; [containerColor] already uses
     * `surfaceContainer`).
     */
    public val TonalElevation: Dp = 0.dp

    /** Default shadow elevation for a dropdown menu container (3 dp, M3 level 2). */
    public val ShadowElevation: Dp = 3.dp

    /** Default content padding inside a [DropdownMenuItem] (12 dp horizontal, 0 dp vertical). */
    public val DropdownMenuItemContentPadding: PaddingValues =
        PaddingValues(horizontal = 12.dp, vertical = 0.dp)

    /** Default accessibility pane title announced by TalkBack when a [DropdownMenu] opens. */
    public const val PaneTitle: String = "Menu"

    /** Default menu shape (`MaterialTheme.shapes.extraSmall`, 4 dp rounded corners). */
    public val shape: Shape
        get() = MaterialTheme.shapes.extraSmall

    /**
     * Default menu container color (`surfaceContainer`). Read inside a tracked scope to follow
     * theme switches.
     */
    public val containerColor: Int
        get() = MaterialTheme.colorScheme.surfaceContainer

    /**
     * Creates a [MenuItemColors] overriding any subset of roles. Unspecified roles resolve
     * reactively from [MaterialTheme.colorScheme] (`onSurface` for text, `onSurfaceVariant` for
     * leading and trailing icons, and `onSurface` at 38% opacity when disabled).
     */
    public fun itemColors(
        textColor: Int = Unspecified,
        leadingIconColor: Int = Unspecified,
        trailingIconColor: Int = Unspecified,
        disabledTextColor: Int = Unspecified,
        disabledLeadingIconColor: Int = Unspecified,
        disabledTrailingIconColor: Int = Unspecified,
    ): MenuItemColors =
        MenuItemColors(
            textColor = textColor,
            leadingIconColor = leadingIconColor,
            trailingIconColor = trailingIconColor,
            disabledTextColor = disabledTextColor,
            disabledLeadingIconColor = disabledLeadingIconColor,
            disabledTrailingIconColor = disabledTrailingIconColor,
        )
}

private val LocalDropdownMenuRoving: Context<RovingFocusState<Any>?> = contextOf(null)

/**
 * A Material 3 dropdown menu built on core's [PopupBase] (rendered in the host view's overlay
 * layer), anchored beside [anchor].
 *
 * Use this for contextual overflow actions or option menus triggered from a button or icon attached
 * via `Modifier.anchor(anchor)`. The menu is modal for touch and accessibility without a scrim
 * (taps outside dismiss it without activating content behind, and Back / Escape dismiss it), flips
 * automatically to the opposite side when near a screen edge, and grows from the edge it opened at
 * using [crow.ui.OverlayScope.placement]'s `originX`/`originY` purely in the layer phase.
 *
 * The menu wraps its items between [MenuDefaults.MinWidth] (112 dp) and [MenuDefaults.MaxWidth]
 * (280 dp) via `Modifier.width(IntrinsicSize.Max)`, so every [DropdownMenuItem] fills the exact
 * width of the widest item (keeping touch targets, state layers, ripples, and trailing icons
 * aligned to the menu's edges).
 *
 * Keep the call mounted and drive [expanded] with a reactive signal so the enter/exit spring
 * animates smoothly and mid-exit reopens reverse cleanly:
 * ```kotlin
 * val more = AnchorRef()
 * var expanded by signal(false)
 * FilledTonalButton(onClick = { expanded = true }, modifier = Modifier.anchor(more)) {
 *     Text("More")
 * }
 * DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, anchor = more) {
 *     DropdownMenuItem(text = { Text("Rename") }, onClick = { expanded = false })
 *     DropdownMenuItem(text = { Text("Delete") }, onClick = { expanded = false })
 * }
 * ```
 *
 * @param expanded Whether the menu is currently open (live).
 * @param onDismissRequest Invoked when the user taps outside or presses Back/Escape (`@Once`).
 * @param anchor [AnchorRef] attached to the trigger node via `Modifier.anchor(anchor)` (`@Once`).
 * @param modifier Modifier applied to the menu [Surface] (`@Once`).
 * @param side Preferred side of [anchor] on which to open; flips automatically if constrained
 *   (`@Once`).
 * @param alignment Cross-axis alignment relative to [anchor] (`@Once`).
 * @param gap Spacing between [anchor] and the menu container (`@Once`).
 * @param shape Menu container shape; defaults to [MenuDefaults.shape] (`@Once`).
 * @param containerColor Container ARGB color, or [Unspecified] for `surfaceContainer` (live).
 * @param tonalElevation Tonal elevation passed to [Surface] (applies only when container color
 *   resolves to `surface`) (`@Once`).
 * @param shadowElevation Shadow elevation of the menu surface (`@Once`).
 * @param properties Overlay modality, dismissal, and accessibility pane-title configuration
 *   (`@Once`).
 * @param content Menu items (typically [DropdownMenuItem]s and [HorizontalDivider]s) (`@Once`).
 */
@Ui
public fun DropdownMenu(
    expanded: Boolean,
    @Once onDismissRequest: () -> Unit,
    @Once anchor: AnchorRef,
    @Once modifier: Modifier = Modifier,
    @Once side: PopupSide = PopupSide.Below,
    @Once alignment: PopupAlignment = PopupAlignment.Start,
    @Once gap: Dp = 0.dp,
    @Once shape: Shape = MenuDefaults.shape,
    containerColor: Int = Unspecified,
    @Once tonalElevation: Dp = MenuDefaults.TonalElevation,
    @Once shadowElevation: Dp = MenuDefaults.ShadowElevation,
    @Once
    properties: OverlayProperties =
        OverlayProperties(
            modal = true,
            consumeOutsideTaps = true,
            paneTitle = MenuDefaults.PaneTitle,
            paneKind = PaneKind.Menu,
        ),
    @Once content: @Ui () -> Unit,
) {
    PopupBase(
        open = expanded,
        anchor = anchor,
        onDismissRequest = onDismissRequest,
        side = side,
        alignment = alignment,
        gap = gap,
        properties = properties,
        transition = {
            Modifier
        }, // Draws its own motion from the overlay's progress below, so no default transition
           // stacks on it.
    ) {
        val scheme = MaterialTheme.colorScheme
        val overlay = LocalOverlay.current
        var menuWidth by signal(0)
        var menuHeight by signal(0)
        val roving =
            RovingFocusState<Any>(
                orientation = RovingOrientation.Vertical,
                loop = true,
                remember = false,
                selectionFollowsFocus = false,
                typeahead = TypeaheadState(),
            )
        if (overlay != null) {
            renderEffect({ overlay.openedFromKeyboard.value }) { fromKb, _ ->
                if (fromKb) roving.focusFirst(fromKeyboard = true)
            }
        }

        Surface(
            modifier =
                modifier
                    .onSizeChanged { w, h ->
                        menuWidth = w
                        menuHeight = h
                    }
                    .graphicsLayer {
                        val p = (overlay?.progress?.value ?: 1f).coerceIn(0f, 1f)
                        val back = (overlay?.backProgress?.value ?: 0f).coerceIn(0f, 1f)
                        val placed = overlay?.placement?.value
                        val originX = placed?.originX ?: 0f
                        val originY = placed?.originY ?: 0f
                        val s = (0.8f + 0.2f * p) * (1f - 0.06f * back)
                        alpha = p * (1f - 0.15f * back)
                        scale = s
                        // LayerScope scales about the node's center; offset so (originX, originY)
                        // stays pinned
                        // to the anchor-facing edge even when the popup flips above or aligns to
                        // the end.
                        translationX = (originX - 0.5f) * menuWidth * (1f - s)
                        translationY = (originY - 0.5f) * menuHeight * (1f - s)
                    },
            shape = shape,
            color = if (containerColor == Unspecified) scheme.surfaceContainer else containerColor,
            tonalElevation = tonalElevation,
            shadowElevation = shadowElevation,
        ) {
            LocalDropdownMenuRoving(roving) {
                Column(
                    Modifier.widthIn(min = MenuDefaults.MinWidth, max = MenuDefaults.MaxWidth)
                        .width(IntrinsicSize.Max)
                        .rovingFocus(roving)
                        .padding(vertical = MenuDefaults.VerticalPadding)
                ) {
                    content()
                }
            }
        }
    }
}

/**
 * A single action row inside a Material 3 [DropdownMenu].
 *
 * Fills the menu's intrinsic width with at least a 48 dp touch target
 * ([MenuDefaults.ItemMinHeight]), renders [text] in `MaterialTheme.typography.labelLarge`
 * (`onSurface`), optional [leadingIcon] and [trailingIcon] in `onSurfaceVariant` (with 12 dp
 * spacing and trailing content aligned to the end edge), merges descendant semantics
 * (`semantics(mergeDescendants = true)`), and draws the theme's [LocalIndication] (Material 3
 * ripple and hover/focus state layers).
 *
 * When [enabled] is `false`, text and icons fade to `onSurface` at 38% alpha, accessibility marks
 * the item disabled, ripples and hover highlights are suppressed, and tapping the item neither
 * invokes [onClick] nor dismisses the menu. Callers that want an enabled item to close the menu set
 * `expanded = false` inside [onClick].
 *
 * @param text Primary item label slot (`@Once`).
 * @param onClick Invoked when an enabled item is tapped (`@Once`).
 * @param modifier Modifier applied to the item row (`@Once`).
 * @param leadingIcon Optional icon before [text] (`@Once`).
 * @param trailingIcon Optional icon or shortcut text after [text] (`@Once`).
 * @param enabled Whether the item accepts clicks (live).
 * @param colors Role color overrides; defaults to [MenuDefaults.itemColors] (`@Once`).
 * @param contentPadding Padding around the item content; defaults to
 *   [MenuDefaults.DropdownMenuItemContentPadding] (`@Once`).
 * @param interaction Interaction state holder (`@Once`).
 */
@Ui
public fun DropdownMenuItem(
    @Once text: @Ui () -> Unit,
    @Once onClick: () -> Unit,
    @Once modifier: Modifier = Modifier,
    @Once leadingIcon: (@Ui () -> Unit)? = null,
    @Once trailingIcon: (@Ui () -> Unit)? = null,
    enabled: Boolean = true,
    @Once colors: MenuItemColors = MenuDefaults.itemColors(),
    @Once contentPadding: PaddingValues = MenuDefaults.DropdownMenuItemContentPadding,
    @Once interaction: Interaction = Interaction(),
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val indication = LocalIndication.current

    fun syncEnabled(on: Boolean) {
        interaction.set(Interaction.DISABLED, !on)
        if (!on) interaction.set(Interaction.PRESSED, false)
    }
    syncEnabled(untrack { enabled })
    renderEffect({ enabled }) { on, prev -> if (prev != null) syncEnabled(on) }

    val resolvedTextColor: Read<Int> = derived {
        if (enabled) {
            if (colors.textColor != Unspecified) colors.textColor else scheme.onSurface
        } else {
            if (colors.disabledTextColor != Unspecified) colors.disabledTextColor
            else scheme.onSurface.withAlpha(0.38f)
        }
    }
    val resolvedLeadingColor: Read<Int> = derived {
        if (enabled) {
            if (colors.leadingIconColor != Unspecified) colors.leadingIconColor
            else scheme.onSurfaceVariant
        } else {
            if (colors.disabledLeadingIconColor != Unspecified) colors.disabledLeadingIconColor
            else scheme.onSurface.withAlpha(0.38f)
        }
    }
    val resolvedTrailingColor: Read<Int> = derived {
        if (enabled) {
            if (colors.trailingIconColor != Unspecified) colors.trailingIconColor
            else scheme.onSurfaceVariant
        } else {
            if (colors.disabledTrailingIconColor != Unspecified) colors.disabledTrailingIconColor
            else scheme.onSurface.withAlpha(0.38f)
        }
    }

    val menuRoving = LocalDropdownMenuRoving.current
    // Provide the resolved text color around the clickable Row so LocalIndication (Material ripple)
    // tints its press, hover, and focus state layers with the item's live foreground color.
    LocalContentColor(resolvedTextColor) {
        Row(
            modifier =
                modifier
                    .fillMaxWidth()
                    .let {
                        if (menuRoving != null) it.rovingItem(state = menuRoving, key = Any())
                        else it
                    }
                    .semantics(mergeDescendants = true) {}
                    .interaction(interaction)
                    .clickable { if (!interaction.has(Interaction.DISABLED)) onClick() }
                    .let { if (indication != null) it.indication(interaction, indication) else it }
                    .heightIn(min = MenuDefaults.ItemMinHeight)
                    .padding(contentPadding),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingIcon != null) {
                Box(
                    Modifier.defaultMinSize(minWidth = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    LocalContentColor(resolvedLeadingColor) {
                        leadingIcon()
                    }
                }
            }
            Box(Modifier.weight(1f)) {
                LocalTextStyle(untrack { typography.labelLarge }) {
                    text()
                }
            }
            if (trailingIcon != null) {
                Box(
                    Modifier.defaultMinSize(minWidth = 24.dp),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    LocalContentColor(resolvedTrailingColor) {
                        LocalTextStyle(untrack { typography.labelLarge }) {
                            trailingIcon()
                        }
                    }
                }
            }
        }
    }
}
