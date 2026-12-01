package crow.material3

import crow.color.withAlpha
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.derived
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.LocalContentColor
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Unspecified
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.heightIn
import crow.ui.padding
import crow.ui.semantics
import crow.ui.weight

/** Default measurements for [ListItem] from the Material 3 specification. */
public object ListItemDefaults {
    /** Minimum height of a one-line list item (headline only). */
    public val OneLineHeight: Dp = 56.dp

    /** Minimum height of a two-line list item (headline plus supporting or overline). */
    public val TwoLineHeight: Dp = 72.dp

    /**
     * Minimum height of a three-line list item (headline plus overline and supporting, or
     * multi-line supporting).
     */
    public val ThreeLineHeight: Dp = 88.dp

    /** Default tonal and shadow elevation of a list item. */
    public val Elevation: Dp = 0.dp

    /**
     * Returns the Material 3 minimum height for a list item given which text slots are present.
     * Pass [threeLine] when [hasSupporting] wraps to two lines without an overline.
     */
    public fun minHeight(
        hasOverline: Boolean,
        hasSupporting: Boolean,
        threeLine: Boolean = false,
    ): Dp =
        when {
            threeLine || (hasOverline && hasSupporting) -> ThreeLineHeight
            hasOverline || hasSupporting -> TwoLineHeight
            else -> OneLineHeight
        }

    /**
     * Returns the Material 3 vertical padding for a list item: 12 dp for three-line items, 8 dp for
     * one- and two-line items.
     */
    public fun verticalPadding(
        hasOverline: Boolean,
        hasSupporting: Boolean,
        threeLine: Boolean = false,
    ): Dp = if (threeLine || (hasOverline && hasSupporting)) 12.dp else 8.dp
}

/**
 * A Material 3 list item: a single full-width row with a [headlineContent] and optional
 * [overlineContent], [supportingContent], [leadingContent], and [trailingContent] slots.
 *
 * Follows Material 3 minimum heights ([ListItemDefaults.OneLineHeight] 56 dp,
 * [ListItemDefaults.TwoLineHeight] 72 dp, [ListItemDefaults.ThreeLineHeight] 88 dp) while still
 * growing when text wraps or font scaling is large. Each slot receives its Material 3 text style
 * from [MaterialTheme.typography] (`bodyLarge` headline, `bodyMedium` supporting, `labelMedium`
 * overline and trailing) and reactive [LocalContentColor] (`onSurface` for the headline,
 * `onSurfaceVariant` for secondary slots).
 *
 * Merges descendant semantics (`semantics(mergeDescendants = true)`) so screen readers announce the
 * item's text slots together as a single node.
 *
 * Pass [threeLine] = `true` when [supportingContent] spans two lines without an [overlineContent]
 * so the item gets the three-line 88 dp minimum height and 12 dp vertical padding.
 *
 * @param headlineContent Primary text slot.
 * @param modifier Modifier applied to the outer [Surface] (`@Once`).
 * @param overlineContent Optional small label above [headlineContent].
 * @param supportingContent Optional secondary text below [headlineContent].
 * @param leadingContent Optional leading visual (icon, avatar, thumbnail, or checkbox).
 * @param trailingContent Optional trailing metadata or control.
 * @param containerColor Container ARGB color, or [Unspecified] for
 *   `MaterialTheme.colorScheme.surface` (live).
 * @param tonalElevation Tonal elevation passed to [Surface] (`@Once`).
 * @param shadowElevation Shadow elevation passed to [Surface] (`@Once`).
 * @param threeLine Forces three-line minimum height and vertical padding when `true` (`@Once`).
 */
@Ui
public fun ListItem(
    headlineContent: @Ui () -> Unit,
    @Once modifier: Modifier = Modifier,
    overlineContent: (@Ui () -> Unit)? = null,
    supportingContent: (@Ui () -> Unit)? = null,
    leadingContent: (@Ui () -> Unit)? = null,
    trailingContent: (@Ui () -> Unit)? = null,
    containerColor: Int = Unspecified,
    @Once tonalElevation: Dp = ListItemDefaults.Elevation,
    @Once shadowElevation: Dp = ListItemDefaults.Elevation,
    @Once threeLine: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val hasOverline = overlineContent != null
    val hasSupporting = supportingContent != null
    val hasLeading = leadingContent != null
    val hasTrailing = trailingContent != null
    val minHeight = ListItemDefaults.minHeight(hasOverline, hasSupporting, threeLine)
    val verticalPad = ListItemDefaults.verticalPadding(hasOverline, hasSupporting, threeLine)

    val headlineColor: Read<Int> = derived {
        if (containerColor != Unspecified) {
            val matched = scheme.contentColorFor(containerColor)
            if (matched != Unspecified) matched else scheme.onSurface
        } else {
            scheme.onSurface
        }
    }
    val variantColor: Read<Int> = derived {
        val h = headlineColor.value
        if (h == scheme.onSurface) scheme.onSurfaceVariant else h.withAlpha(0.8f)
    }

    Surface(
        modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        color = containerColor,
        tonalElevation = tonalElevation,
        shadowElevation = shadowElevation,
    ) {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = minHeight)
                .padding(horizontal = 16.dp, vertical = verticalPad),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hasLeading) {
                Box(Modifier.padding(end = 16.dp)) {
                    LocalContentColor(variantColor) { leadingContent() }
                }
            }

            Column(Modifier.weight(1f)) {
                if (hasOverline) {
                    LocalContentColor(variantColor) {
                        LocalTextStyle(typography.labelMedium) { overlineContent() }
                    }
                }
                LocalContentColor(headlineColor) {
                    LocalTextStyle(typography.bodyLarge) { headlineContent() }
                }
                if (hasSupporting) {
                    LocalContentColor(variantColor) {
                        LocalTextStyle(typography.bodyMedium) { supportingContent() }
                    }
                }
            }

            if (hasTrailing) {
                Box(Modifier.padding(start = 16.dp)) {
                    LocalContentColor(variantColor) {
                        LocalTextStyle(typography.labelMedium) { trailingContent() }
                    }
                }
            }
        }
    }
}
