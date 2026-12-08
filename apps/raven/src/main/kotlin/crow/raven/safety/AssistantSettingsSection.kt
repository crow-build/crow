package crow.raven.safety

import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.Switch
import crow.raven.data.ChatSettings
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.symbols.Symbols
import crow.symbols.rounded.ChevronRight
import crow.system.SpecialAccess
import crow.system.permissions
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Role
import crow.ui.Row
import crow.ui.Text
import crow.ui.background
import crow.ui.clickable
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.semantics
import crow.ui.weight

/** Privacy footer for the Assistant settings group (`RAVEN-R8.md` §4.3, decision 10C). */
internal const val ASSISTANT_PRIVACY_FOOTER: String =
    "Text from secure screens and password, card, or PIN fields is never read, and screenshots are never taken."

/**
 * Dedicated **ASSISTANT** settings group inside `SettingsScreen` (`RAVEN-R8.md` §4.2–4.3, decision
 * 10C):
 * - `"Digital assistant"` row reflecting `permissions.special(SpecialAccess.AssistantRole)`
 *   (`On`/`Off`) and opening Android's Digital assistant settings.
 * - `"Include screen text when invoked"` switch persisted in [ChatSettings.includeScreenText]
 *   (default OFF).
 *
 * Kept in its own `ListGroup` below `SAFETY & PERMISSIONS` so [ASSISTANT_PRIVACY_FOOTER] sits
 * directly under the two assistant controls instead of sharing the Simple/Strict scope footer.
 */
@Ui
internal fun AssistantSettingsSection(
    @Once settings: ChatSettings,
) {
    val permissions = LocalProcessHost.current?.permissions
    val isDefaultAssistant by {
        permissions?.special(SpecialAccess.AssistantRole)?.value == true
    }

    ListGroup(
        header = "ASSISTANT",
        footer = ASSISTANT_PRIVACY_FOOTER,
    ) {
        Row(
            Modifier.fillMaxWidth()
                .minimumTouchTarget()
                .clickable {
                    permissions?.openSettings(SpecialAccess.AssistantRole)
                }
                .semantics {
                    role = Role.Button
                    contentDescription = "Digital assistant"
                    stateDescription {
                        if (isDefaultAssistant) "On, opens Settings" else "Off, opens Settings"
                    }
                }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Digital assistant",
                    style = Lens.typography.body,
                    color = Lens.colors.foreground,
                )
                Text(
                    text =
                        if (isDefaultAssistant) {
                            "On · Tap to manage in Android Settings"
                        } else {
                            "Off · Tap to choose Raven in Android Settings"
                        },
                    style = Lens.typography.subheadline,
                    color = Lens.colors.mutedForeground,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isDefaultAssistant) {
                    Badge(text = "On", variant = BadgeVariant.Default)
                } else {
                    Badge(text = "Off", variant = BadgeVariant.Secondary)
                }
                Icon(
                    symbol = Symbols.Rounded.ChevronRight,
                    size = 20.dp,
                    tint = Lens.colors.mutedForeground,
                    contentDescription = null,
                )
            }
        }
        Box(
            Modifier.fillMaxWidth()
                .padding(start = 16.dp)
                .height(0.5f.dp)
                .background(Lens.colors.separator)
        )
        ListRow(
            title = "Include screen text when invoked",
            subtitle = "Attach visible text from the current screen as a dismissible tag",
            divider = false,
            trailing = {
                Switch(
                    modifier = Modifier.contentDescription("Include screen text when invoked"),
                    checked = settings.includeScreenText.value,
                    onCheckedChange = { settings.includeScreenText.value = it },
                )
            },
        )
    }
}
