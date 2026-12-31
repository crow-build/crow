package crow.raven.safety

import crow.agent.ScopeMode
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListRow
import crow.lens.SegmentedControl
import crow.lens.SwitchRow
import crow.raven.data.ChatSettings
import crow.raven.ravens.Ravens
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.signal
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding

/**
 * Safety & permissions section inside `SettingsScreen` (`RAVEN-R7.md` §§2–3):
 * - Entry row to `"Who can do what"` (`PermissionsMatrixScreen`).
 * - Persisted Simple / Strict default policy for newly created ravens (`ChatSettings.scopeMode`).
 * - One-tap `"Make my other ravens ask first"` (keeps the primary raven untouched, per
 *   [ReactiveScopeStore.resetAllSpecialistsToAskAsync]).
 */
@Ui
internal fun SafetySettingsSection(
    @Once settings: ChatSettings,
    @Once ravens: Ravens,
    @Once reactiveScopes: ReactiveScopeStore,
    @Once onOpenPermissions: () -> Unit,
    @Once onOpenVault: () -> Unit = {},
    @Once onOpenNotificationAccess: () -> Unit = {},
) {
    val resetFeedback = signal<String?>(null)
    val resetting = signal(false)

    ListGroup(
        header = "Ravens",
        footer =
            "Simple starts a new raven with sensible permissions. Strict makes it ask for each one. " +
                "Ravens you already have don't change.",
    ) {
        ListRow(
            title = "Who can do what",
            subtitle = "Review and revoke each raven's permissions",
            onClick = onOpenPermissions,
        )
        ListRow(
            title = "Vault",
            subtitle = "Encrypted logins, cards, addresses, and notes",
            onClick = onOpenVault,
        )
        ListRow(
            title = "Notification access",
            subtitle = "Choose which apps ravens may read notifications from",
            onClick = onOpenNotificationAccess,
        )
        SwitchRow(
            title = "Hide 2FA codes and money amounts",
            subtitle = "In outside text, before a model reads it. Web search results keep their prices.",
            checked = settings.hideSensitive.value,
            onCheckedChange = { settings.hideSensitive.value = it },
        )
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("New raven permissions", style = Lens.typography.subheadline)
            SegmentedControl(
                items = listOf("Simple", "Strict"),
                selected = if (settings.scopeMode.value == ScopeMode.Strict) 1 else 0,
                onSelect = { idx ->
                    settings.scopeMode.value = if (idx == 1) ScopeMode.Strict else ScopeMode.Simple
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Box(Modifier.fillMaxWidth().height(0.5f.dp).background(Lens.colors.separator))
            Button(
                onClick = {
                    if (resetting.peek()) return@Button
                    resetting.value = true
                    reactiveScopes.resetAllSpecialistsToAskAsync(ravens.list.peek()) { count ->
                        resetting.value = false
                        resetFeedback.value =
                            when (count) {
                                0 -> "You have no other ravens."
                                1 -> "1 raven now asks first. Your main raven didn't change."
                                else -> "$count ravens now ask first. Your main raven didn't change."
                            }
                    }
                },
                variant = ButtonVariant.Outline,
                size = ButtonSize.Sm,
                enabled = !resetting.value,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Make my other ravens ask first")
            }
            if (resetFeedback.value != null) {
                Text(
                    text = resetFeedback.value.orEmpty(),
                    style = Lens.typography.footnote,
                    color = Lens.colors.mutedForeground,
                )
            }
        }
    }
}
