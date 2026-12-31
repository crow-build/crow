package crow.raven.safety

import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.lens.Lens
import crow.lens.SelectRow
import crow.runtime.Once
import crow.runtime.Ui
import crow.symbols.Symbols
import crow.symbols.rounded.Apps
import crow.symbols.rounded.CalendarMonth
import crow.symbols.rounded.Contacts
import crow.symbols.rounded.Description
import crow.symbols.rounded.EditNote
import crow.symbols.rounded.Image
import crow.symbols.rounded.LocationOn
import crow.symbols.rounded.Lock
import crow.symbols.rounded.Notifications
import crow.symbols.rounded.Shield
import crow.symbols.rounded.Terminal
import crow.symbols.rounded.TextFields
import crow.symbols.rounded.Timer
import crow.symbols.rounded.TravelExplore
import crow.ui.Icon
import crow.ui.Symbol
import crow.ui.dp

/**
 * What one raven may do with one [capability]: allow it, make it ask first, or turn it off. All
 * three are always there to pick, so a permission that was changed can be changed back.
 */
@Ui
internal fun CapabilityRow(
    @Once capability: Capability,
    state: CapabilityGrantState,
    @Once onChange: (CapabilityGrantState) -> Unit,
    title: String = CapabilityMeta.label(capability),
    subtitle: String? = null,
    enabled: Boolean = true,
    @Once leading: @Ui () -> Unit = { CapabilityIcon(capability) },
    @Once divider: Boolean = true,
) {
    val choices = CapabilityMeta.choices(capability)
    SelectRow(
        title = title,
        items = choices.map(CapabilityMeta::choiceLabel),
        selected = CapabilityMeta.choiceIndex(capability, state),
        onSelect = { index -> onChange(choices[index]) },
        subtitle = subtitle,
        enabled = enabled,
        leading = leading,
        divider = divider,
    )
}

@Ui
internal fun CapabilityIcon(@Once capability: Capability) {
    Icon(capability.symbol, size = 22.dp, tint = Lens.colors.mutedForeground, contentDescription = null)
}

private val Capability.symbol: Symbol
    get() =
        when (this) {
            Capability.WorkspaceRead -> Symbols.Rounded.Description
            Capability.WorkspaceWrite -> Symbols.Rounded.EditNote
            Capability.WorkspaceShell -> Symbols.Rounded.Terminal
            Capability.Timers -> Symbols.Rounded.Timer
            Capability.Intents -> Symbols.Rounded.Apps
            Capability.NotificationListener -> Symbols.Rounded.Notifications
            Capability.ScreenContext -> Symbols.Rounded.TextFields
            Capability.Location -> Symbols.Rounded.LocationOn
            Capability.Contacts -> Symbols.Rounded.Contacts
            Capability.Calendar -> Symbols.Rounded.CalendarMonth
            Capability.WebSearch -> Symbols.Rounded.TravelExplore
            Capability.ImageGeneration -> Symbols.Rounded.Image
            Capability.Vault -> Symbols.Rounded.Lock
            else -> Symbols.Rounded.Shield
        }
