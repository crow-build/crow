package crow.raven.safety

import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.SwitchRow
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
 * The assistant group on Settings' Digital assistant page (`RAVEN-R8.md` §4.2–4.3, decision
 * 10C):
 * - `"Digital assistant"` row reflecting `permissions.special(SpecialAccess.AssistantRole)`
 *   (`On`/`Off`) and opening Android's Digital assistant settings.
 * - `"Include screen text"` switch persisted in [ChatSettings.includeScreenText]
 *   (default OFF).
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
                            "Your phone's assistant gesture opens Raven"
                        } else {
                            "Choose Raven in Android's settings to open it with your assistant gesture"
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
        SwitchRow(
            title = "Include screen text",
            subtitle = "Attach the text on your screen when you open Raven this way. You can remove it before you send.",
            checked = settings.includeScreenText.value,
            onCheckedChange = { settings.includeScreenText.value = it },
            divider = false,
        )
    }
}
