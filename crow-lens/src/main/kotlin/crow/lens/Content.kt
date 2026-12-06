package crow.lens

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.symbols.Symbols
import crow.symbols.rounded.ChevronRight
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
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
import crow.ui.padding
import crow.ui.size
import crow.ui.weight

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
                    style = Lens.typography.footnote,
                    modifier = Modifier.padding(start = 12.dp, bottom = 6.dp),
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
                    modifier = Modifier.padding(start = 12.dp, top = 6.dp, end = 12.dp),
                )
            }
        }
    }
}

/**
 * A row in a [ListGroup]: [title], an optional [subtitle], a [leading] slot (an icon tile) and a
 * [trailing] slot (a value, a switch; a chevron by default when the row is tappable). [divider]
 * draws the inset hairline under it (leave it off for the last row).
 */
@Ui
public fun ListRow(
    title: String,
    @Once modifier: Modifier = Modifier,
    @Once subtitle: String? = null,
    @Once onClick: (() -> Unit)? = null,
    @Once leading: (@Ui () -> Unit)? = null,
    @Once trailing: (@Ui () -> Unit)? = null,
    @Once divider: Boolean = true,
) {
    val tappable = if (onClick != null) modifier.clickable { onClick() } else modifier
    Column(tappable.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = if (subtitle == null) 12.dp else 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leading != null) Box(Modifier.padding(end = 12.dp)) { leading() }
            Column(Modifier.weight(1f)) {
                Text(title, style = Lens.typography.body)
                if (subtitle != null) {
                    LocalContentColor(derived { Lens.colors.secondaryLabel }) {
                        Text(subtitle, style = Lens.typography.subheadline)
                    }
                }
            }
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
        if (divider)
            Box(
                Modifier.fillMaxWidth()
                    .padding(start = if (leading != null) 58.dp else 16.dp)
                    .height(0.5f.dp)
                    .background(Lens.colors.separator)
            )
    }
}

/** A rounded neutral-tinted icon tile for a [ListRow]'s leading slot. */
@Ui
public fun IconTile(@Once icon: Symbol, color: Int) {
    Box(
        Modifier.size(30.dp)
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
