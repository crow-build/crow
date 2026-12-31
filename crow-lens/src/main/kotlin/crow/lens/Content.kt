package crow.lens

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.style.Interaction
import crow.symbols.Symbols
import crow.symbols.rounded.ChevronRight
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SwitchBase
import crow.ui.Symbol
import crow.ui.SymbolStyle
import crow.ui.Text
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.size
import crow.ui.weight
import crow.ui.widthIn

/**
 * An inset grouped list section: an optional [header], rows inside a hairline-bordered card
 * surface, and an optional [footer]. Place [ListRow]s inside [content].
 */
@Ui
public fun ListGroup(
    @Once modifier: Modifier = Modifier,
    @Once header: String? = null,
    @Once footer: String? = null,
    content: @Ui () -> Unit,
) {
    val shape = RoundedCornerShape(LensRadius.lg)
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        if (header != null) {
            LocalContentColor(derived { Lens.colors.secondaryLabel }) {
                Text(
                    header,
                    style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
                    modifier = Modifier.padding(start = 16.dp, bottom = 8.dp, end = 16.dp),
                )
            }
        }
        Column(
            Modifier.fillMaxWidth()
                .background(Lens.colors.secondaryGroupedBackground, shape)
                .border(1.dp, Lens.colors.border, shape)
                .clip(shape)
        ) {
            content()
        }
        if (footer != null) {
            LocalContentColor(derived { Lens.colors.secondaryLabel }) {
                Text(
                    footer,
                    style = Lens.typography.footnote,
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp),
                )
            }
        }
    }
}

/**
 * A row in a [ListGroup]: [title], an optional [subtitle], a [leading] slot (an icon tile) and a
 * [trailing] slot (a value; a chevron by default when the row is tappable). [divider] draws the
 * inset hairline under it (leave it off for the last row). [title] and [subtitle] are live. For an
 * on/off setting use [SwitchRow].
 */
@Ui
public fun ListRow(
    title: String,
    @Once modifier: Modifier = Modifier,
    subtitle: String? = null,
    @Once onClick: (() -> Unit)? = null,
    @Once leading: (@Ui () -> Unit)? = null,
    @Once trailing: (@Ui () -> Unit)? = null,
    @Once divider: Boolean = true,
) {
    val tappable = if (onClick != null) modifier.clickable { onClick() } else modifier
    Column(tappable.fillMaxWidth()) {
        RowContent(title, subtitle, leading) {
            LocalContentColor(derived { Lens.colors.secondaryLabel }) {
                if (trailing != null) trailing()
                else if (onClick != null)
                    Icon(
                        Symbols.Rounded.ChevronRight,
                        size = 22.dp,
                        tint = Lens.colors.tertiaryLabel,
                    )
            }
        }
        if (divider) RowDivider(inset = leading != null)
    }
}

/**
 * A setting in a [ListGroup] that is on or off: a [title], an optional [subtitle] and a [Switch].
 * The whole row is the switch, so it can be tapped anywhere and a screen reader reads its text with
 * its state. Prefer it to a [ListRow] with a [Switch] in the trailing slot, which leaves the switch
 * without a name and most of the row dead to touch.
 *
 * The caller owns the state: [onCheckedChange] gets the new value. [title], [subtitle], [checked]
 * and [enabled] are live.
 */
@Ui
public fun SwitchRow(
    title: String,
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
    @Once leading: (@Ui () -> Unit)? = null,
    @Once divider: Boolean = true,
    @Once interaction: Interaction = Interaction(),
) {
    Column(modifier.fillMaxWidth()) {
        SwitchBase(
            checked,
            onCheckedChange,
            Modifier.fillMaxWidth().minimumTouchTarget(),
            style = LensDisabledFadeStyle,
            enabled = enabled,
            interaction = interaction,
        ) {
            RowContent(title, subtitle, leading) {
                Box(Modifier.padding(start = 12.dp)) { SwitchLook(checked, interaction) }
            }
        }
        if (divider) RowDivider(inset = leading != null)
    }
}

/** How wide a row's leading slot is at least: an [IconTile]. */
private val LeadingWidth = 30.dp

/** What [ListRow] and [SwitchRow] share: the text beside its slots, tighter with two lines. */
@Ui
private fun RowContent(
    title: String,
    subtitle: String?,
    @Once leading: (@Ui () -> Unit)?,
    @Once trailing: @Ui () -> Unit,
) {
    val padding =
        object : PaddingValues {
            override val start = 16.dp
            override val end = 16.dp
            override val top: Dp
                get() = if (subtitle == null) 12.dp else 9.dp

            override val bottom: Dp
                get() = top
        }
    Row(Modifier.fillMaxWidth().padding(padding), verticalAlignment = Alignment.CenterVertically) {
        if (leading != null) {
            // At least an IconTile wide, so the text of a row with a small icon lines up with its
            // neighbours' and with the divider.
            Box(
                Modifier.padding(end = 12.dp).widthIn(min = LeadingWidth),
                contentAlignment = Alignment.Center,
            ) {
                leading()
            }
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = Lens.typography.body)
            if (subtitle != null) {
                LocalContentColor(derived { Lens.colors.secondaryLabel }) {
                    Text(subtitle.orEmpty(), style = Lens.typography.subheadline)
                }
            }
        }
        trailing()
    }
}

/** The hairline under a row, starting where its text does. */
@Ui
private fun RowDivider(@Once inset: Boolean) {
    Box(
        Modifier.fillMaxWidth()
            .padding(start = if (inset) 16.dp + LeadingWidth + 12.dp else 16.dp)
            .height(0.5f.dp)
            .background(Lens.colors.separator)
    )
}

/** A rounded neutral-tinted icon tile for a [ListRow]'s leading slot. */
@Ui
public fun IconTile(@Once icon: Symbol, color: Int) {
    Box(
        Modifier.size(LeadingWidth)
            .background(color, RoundedCornerShape(LensRadius.concentric(LensRadius.sm, 0.dp))),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, size = 20.dp, tint = 0xFFFFFFFF.toInt(), style = SymbolStyle.Medium)
    }
}

/**
 * Restrained shadcn-style surface card with a crisp 1 dp hairline border, designed to hold
 * [CardTitle], [CardDescription], and custom body content.
 */
@Ui
public fun Card(@Once modifier: Modifier = Modifier, content: @Ui () -> Unit) {
    val shape = RoundedCornerShape(LensRadius.lg)
    Column(
        modifier
            .fillMaxWidth()
            .background(Lens.colors.card, shape)
            .border(1.dp, Lens.colors.border, shape)
            .padding(20.dp)
    ) {
        content()
    }
}

@Ui
public fun CardTitle(text: String) {
    Text(text, style = Lens.typography.title3)
}

@Ui
public fun CardDescription(text: String) {
    LocalContentColor(derived { Lens.colors.secondaryLabel }) {
        Text(text, style = Lens.typography.subheadline, modifier = Modifier.padding(top = 4.dp))
    }
}

/** How a [Badge] looks (shadcn/ui's variants). */
public enum class BadgeVariant {
    Default,
    Secondary,
    Outline,
    Destructive,
}

/** A small label: a count, a status. Rounded corners like shadcn's `rounded-md`, not a pill. */
@Ui
public fun Badge(
    text: String,
    @Once variant: BadgeVariant = BadgeVariant.Default,
    @Once modifier: Modifier = Modifier,
) {
    val shape = BadgeShape
    val box =
        when (variant) {
            BadgeVariant.Default -> modifier.background(Lens.colors.accent, shape)
            BadgeVariant.Secondary -> modifier.background(Lens.colors.secondaryFill, shape)
            BadgeVariant.Outline -> modifier.border(1.dp, Lens.colors.separator, shape)
            BadgeVariant.Destructive -> modifier.background(Lens.colors.red, shape)
        }
    Box(box.padding(horizontal = 10.dp, vertical = 3.dp), contentAlignment = Alignment.Center) {
        LocalContentColor(
            derived {
                when (variant) {
                    BadgeVariant.Default -> Lens.colors.onAccent
                    BadgeVariant.Destructive -> 0xFFFFFFFF.toInt()
                    else -> Lens.colors.label
                }
            }
        ) {
            Text(
                text,
                style = Lens.typography.caption1.copy(fontWeight = crow.ui.FontWeight.SemiBold),
            )
        }
    }
}

/** [Badge]'s corners: shadcn's `rounded-md`. */
internal val BadgeShape = RoundedCornerShape(LensRadius.xs)
