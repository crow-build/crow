package crow.raven.safety

import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.ScopeMode
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensGlass
import crow.lens.LensRadius
import crow.lens.Switch
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Signal
import crow.signals.effect
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.Modifier
import crow.ui.OverlayPhase
import crow.ui.OverlayProperties
import crow.ui.OverlayScope
import crow.ui.PaneKind
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.Text
import crow.ui.background
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.heightIn
import crow.ui.padding
import crow.ui.verticalScroll
import crow.ui.weight
import crow.ui.width

/**
 * One-card scope confirmation shown when creating a raven in `RavenEditorScreen` (`RAVEN-R7.md`
 * §2): summarizes what the raven will use, lets the person toggle individual active R7
 * capabilities right on the card via **`[Edit scopes]`**, and creates the raven on **`[Create]`**.
 */
@Ui
internal fun ScopeConfirmCard(
    open: Boolean,
    ravenName: String,
    mode: ScopeMode,
    @Once scopes: Signal<Map<Capability, CapabilityGrantState>>,
    creating: Boolean,
    @Once onDismiss: () -> Unit,
    @Once onConfirm: () -> Unit,
) {
    val editing = signal(false)
    effect({ open }) { isOpen, _ ->
        if (!isOpen) editing.value = false
    }

    DialogBase(
        open = open,
        onDismissRequest = { if (!creating) onDismiss() },
        properties =
            OverlayProperties(
                paneTitle = "Confirm raven permissions",
                paneKind = PaneKind.Dialog,
            ),
        transition = { overlay -> scopeCardTransition(overlay) },
    ) {
        val displayName by { ravenName.trim().ifEmpty { "New raven" } }
        Column(
            Modifier.width(332.dp)
                .glass(
                    style = { if (Lens.colors.dark) LensGlass.PanelDark else LensGlass.Panel },
                    shape = RoundedCornerShape(LensRadius.xxl),
                )
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Create $displayName?",
                style = Lens.typography.headline,
                color = Lens.colors.foreground,
            )
            Text(
                text = CapabilityMeta.formatCreationSummary(displayName, scopes.value, mode),
                style = Lens.typography.subheadline,
                color = Lens.colors.mutedForeground,
            )

            if (editing.value) {
                Box(Modifier.fillMaxWidth().height(0.5f.dp).background(Lens.colors.separator))
                Column(
                    Modifier.fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(ScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    for (info in CapabilityMeta.active) {
                        val state by { scopes.value[info.capability] ?: CapabilityGrantState.Ask }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = info.label,
                                        style = Lens.typography.subheadline,
                                        color = Lens.colors.foreground,
                                    )
                                    if (info.isAlwaysAsk) {
                                        Badge(
                                            text = "Always asks",
                                            variant = BadgeVariant.Secondary,
                                        )
                                    }
                                }
                                Text(
                                    text = CapabilityMeta.stateSubtitle(info.capability, state),
                                    style = Lens.typography.caption1,
                                    color = Lens.colors.mutedForeground,
                                )
                            }
                            Switch(
                                checked = state == CapabilityGrantState.Allowed,
                                enabled = !creating,
                                onCheckedChange = { allow ->
                                    val next =
                                        if (allow) CapabilityGrantState.Allowed
                                        else CapabilityGrantState.Denied
                                    scopes.value = scopes.peek() + (info.capability to next)
                                },
                                modifier =
                                    Modifier.contentDescription(
                                        CapabilityMeta.switchLabel(displayName, info.capability)
                                    ),
                            )
                        }
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = { editing.value = !editing.value },
                    variant = ButtonVariant.Outline,
                    size = ButtonSize.Md,
                    enabled = !creating,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (editing.value) "Hide scopes" else "Edit scopes")
                }
                Button(
                    onClick = onConfirm,
                    variant = ButtonVariant.Default,
                    size = ButtonSize.Md,
                    enabled = !creating,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Create")
                }
            }
        }
    }
}

private fun scopeCardTransition(overlay: OverlayScope): Modifier = Modifier.graphicsLayer {
    val p = overlay.progress.value.coerceIn(0f, 1f)
    alpha = p
    scale = if (p >= 0.99f || overlay.phase.value == OverlayPhase.Exiting) 1f else 1.06f - 0.06f * p
}
