package crow.lens

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.symbols.Symbols
import crow.symbols.rounded.ChevronRight
import crow.symbols.rounded.UnfoldMore
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.Dp
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.LazyColumn
import crow.ui.LazyListScope
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Row
import crow.ui.Stroke
import crow.ui.SwitchBase
import crow.ui.Symbol
import crow.ui.SymbolStyle
import crow.ui.Text
import crow.ui.anchor
import crow.ui.background
import crow.ui.border
import crow.ui.clearAndSetSemantics
import crow.ui.clickable
import crow.ui.clip
import crow.ui.dp
import crow.ui.drawWithContent
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.weight
import crow.ui.widthIn

/**
 * An inset grouped list section: an optional [header], rows inside a hairline-bordered card
 * surface, and an optional [footer]. Place [ListRow]s inside [content]. For a long list, see
 * [listGroup].
 */
@Ui
public fun ListGroup(
    @Once modifier: Modifier = Modifier,
    @Once header: String? = null,
    @Once footer: String? = null,
    content: @Ui () -> Unit,
) {
    val shape = ContinuousCornerShape(LensRadius.lg)
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        if (header != null) GroupHeader(header)
        Column(
            Modifier.fillMaxWidth()
                .background(Lens.colors.secondaryGroupedBackground, shape)
                .border(1.dp, Lens.colors.border, shape)
                .clip(shape)
        ) {
            content()
        }
        if (footer != null) GroupFooter(footer)
    }
}

/**
 * A [ListGroup] for a list too long to build at once: the same card, [header] and [footer] around
 * one row for each of [items], of which a [LazyColumn] builds those on screen. The rows are a
 * [ListRow], a [SwitchRow] and so on, as in any group; the last one's divider falls under the
 * card's edge. [key] identifies an item within the whole list, so rows keep their state when it
 * changes.
 *
 * ```kotlin
 * LazyColumn(Modifier.fillMaxSize()) {
 *     listGroup(apps, key = { it.id }, header = "Apps") { app -> ListRow(app.name) }
 * }
 * ```
 */
public fun <T> LazyListScope.listGroup(
    items: List<T>,
    key: (item: T) -> Any,
    header: String? = null,
    footer: String? = null,
    row: @Ui (item: T) -> Unit,
) {
    if (header != null) {
        item(key = GroupEdgeKey(header, true)) {
            Box(Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp)) { GroupHeader(header) }
        }
    }
    items(
        items.mapIndexed { i, item -> GroupedItem(item, i == 0, i == items.lastIndex) },
        key = { key(it.item) },
    ) { grouped ->
        Box(
            Modifier.fillMaxWidth()
                .padding(horizontal = 16.dp)
                .groupedRow(first = { grouped.first }, last = { grouped.last })
        ) {
            row(grouped.item)
        }
    }
    item(key = GroupEdgeKey(header ?: footer, false)) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
            if (footer != null) GroupFooter(footer)
        }
    }
}

private data class GroupedItem<T>(val item: T, val first: Boolean, val last: Boolean)

/** Named by the group's text, so a header stays where it is while groups come and go around it. */
private data class GroupEdgeKey(val name: String?, val top: Boolean)

/** One row's part of a group's card: its sides, and its rounded top or bottom at the ends. */
private fun Modifier.groupedRow(first: () -> Boolean, last: () -> Boolean): Modifier {
    val colors = Lens.colors
    return drawWithContent {
        val radius = LensRadius.lg.toPx()
        val line = 1.dp.toPx()
        // Past the ends that go on in the next row, the card is drawn outside this one and cut off.
        val top = if (first()) 0f else -2 * radius
        val bottom = if (last()) height else height + 2 * radius
        clipRect {
            clipRoundRect(radius, top = top, bottom = bottom) {
                drawRect(colors.secondaryGroupedBackground)
                drawContent()
            }
            drawRoundRect(
                colors.border,
                cornerRadius = radius - line / 2,
                left = line / 2,
                top = top + line / 2,
                right = width - line / 2,
                bottom = bottom - line / 2,
                style = Stroke(line),
                continuous = true,
            )
        }
    }
}

@Ui
private fun GroupHeader(@Once text: String) {
    LocalContentColor(derived { Lens.colors.secondaryLabel }) {
        Text(
            text,
            style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
            modifier = Modifier.padding(start = 16.dp, bottom = 8.dp, end = 16.dp),
        )
    }
}

@Ui
private fun GroupFooter(@Once text: String) {
    LocalContentColor(derived { Lens.colors.secondaryLabel }) {
        Text(
            text,
            style = Lens.typography.footnote,
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp),
        )
    }
}

/**
 * A row in a [ListGroup]: [title], an optional [subtitle], a [leading] slot (an icon tile) and a
 * [trailing] slot (a value; a chevron by default when the row is tappable). [divider] draws the
 * inset hairline under it (leave it off for the last row). [title] and [subtitle] are live. For an
 * on/off setting use [SwitchRow], for one of a few choices [SelectRow].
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
        // A button there has its own room around its icon or label: it mustn't stretch the row.
        RowContent(title, subtitle, leading, trailingInset = 4.dp) {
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
                Box(Modifier.padding(start = 12.dp)) {
                    SwitchLook(checked, onCheckedChange, interaction)
                }
            }
        }
        if (divider) RowDivider(inset = leading != null)
    }
}

/**
 * A setting in a [ListGroup] with a few fixed choices: a [title], an optional [subtitle] and the
 * current choice, which opens a [Menu] of all of them. Use it where a [SwitchRow] would hide a
 * third state, and where a [SegmentedControl] has no room: a list of settings that share the same
 * choices. The whole row opens the menu, and a screen reader reads its text with its choice.
 *
 * The caller owns the state: [onSelect] gets the index in [items] that was picked, also when it is
 * the current one. [title], [subtitle], [items], [selected] and [enabled] are live.
 */
@Ui
public fun SelectRow(
    title: String,
    items: List<String>,
    selected: Int,
    @Once onSelect: (Int) -> Unit,
    @Once modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
    @Once leading: (@Ui () -> Unit)? = null,
    @Once divider: Boolean = true,
    @Once interaction: Interaction = Interaction(),
) {
    val open = signal(false)
    val anchor = AnchorRef()
    Column(modifier.fillMaxWidth()) {
        ButtonBase(
            onClick = { open.value = true },
            modifier =
                Modifier.fillMaxWidth().minimumTouchTarget().semantics {
                    stateDescription { items.getOrNull(selected).orEmpty() }
                },
            style = LensDisabledFadeStyle,
            enabled = enabled,
            interaction = interaction,
        ) {
            RowContent(title, subtitle, leading) {
                LocalContentColor(derived { Lens.colors.secondaryLabel }) {
                    Row(
                        Modifier.padding(start = 12.dp).anchor(anchor).clearAndSetSemantics {},
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            items.getOrNull(selected).orEmpty(),
                            style = Lens.typography.body,
                            maxLines = 1,
                        )
                        Icon(
                            Symbols.Rounded.UnfoldMore,
                            size = 20.dp,
                            tint = Lens.colors.tertiaryLabel,
                            modifier = Modifier.padding(start = 2.dp),
                        )
                    }
                }
            }
        }
        if (divider) RowDivider(inset = leading != null)
    }
    Menu(open.value, anchor, onDismissRequest = { open.value = false }) {
        // Made anew each time the menu opens, so it always lists the current items.
        for ((index, item) in untrack { items }.withIndex()) {
            val current = untrack { selected } == index
            MenuItem(
                item,
                onClick = {
                    open.value = false
                    onSelect(index)
                },
                selected = current,
            )
        }
    }
}

/** How wide a row's leading slot is at least: an [IconTile]. */
private val LeadingWidth = 30.dp

/**
 * What [ListRow], [SwitchRow] and [SelectRow] share: the text beside its slots, tighter with two
 * lines. [trailing] is centered in the row and needs only [trailingInset] above and below it.
 */
@Ui
private fun RowContent(
    title: String,
    subtitle: String?,
    @Once leading: (@Ui () -> Unit)?,
    @Once trailingInset: Dp = 12.dp,
    @Once trailing: @Ui () -> Unit,
) {
    val padding =
        object : PaddingValues {
            override val start = 0.dp
            override val end = 0.dp
            override val top: Dp
                get() = if (subtitle == null) 14.dp else 9.dp

            override val bottom: Dp
                get() = top
        }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            // At least an IconTile wide, so the text of a row with a small icon lines up with its
            // neighbours' and with the divider.
            Box(
                Modifier.padding(padding).padding(end = 12.dp).widthIn(min = LeadingWidth),
                contentAlignment = Alignment.Center,
            ) {
                leading()
            }
        }
        Column(Modifier.weight(1f).padding(padding)) {
            Text(title, style = Lens.typography.body)
            if (subtitle != null) {
                LocalContentColor(derived { Lens.colors.secondaryLabel }) {
                    Text(subtitle.orEmpty(), style = Lens.typography.subheadline)
                }
            }
        }
        Box(Modifier.padding(vertical = trailingInset)) { trailing() }
    }
}

/** The hairline under a row, from where its text starts to the same inset at the other end. */
@Ui
private fun RowDivider(@Once inset: Boolean) {
    Box(
        Modifier.fillMaxWidth()
            .padding(start = if (inset) 16.dp + LeadingWidth + 12.dp else 16.dp, end = 16.dp)
            .height(0.5f.dp)
            .background(Lens.colors.separator)
    )
}

/** A rounded neutral-tinted icon tile for a [ListRow]'s leading slot. */
@Ui
public fun IconTile(@Once icon: Symbol, color: Int) {
    Box(
        Modifier.size(LeadingWidth)
            .background(color, ContinuousCornerShape(LensRadius.concentric(LensRadius.sm, 0.dp))),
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
    val shape = ContinuousCornerShape(LensRadius.lg)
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
internal val BadgeShape = ContinuousCornerShape(LensRadius.xs)
