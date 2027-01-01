package crow.raven.safety

import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.ScopeMode
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensGlass
import crow.lens.LensRadius
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Signal
import crow.signals.effect
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.DialogBase
import crow.ui.Modifier
import crow.ui.OverlayPhase
import crow.ui.OverlayProperties
import crow.ui.OverlayScope
import crow.ui.PaneKind
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.Text
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.heightIn
import crow.ui.padding
import crow.ui.verticalScroll
import crow.ui.weight
import crow.ui.width

/**
 * One-card scope confirmation shown when creating a raven in `RavenEditorScreen` (`RAVEN-R7.md`
 * §2): summarizes what the raven will use, lets the person change each permission right on the card
 * via **`[Permissions]`**, and creates the raven on **`[Create]`**.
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
                    shape = ContinuousCornerShape(LensRadius.xxl),
                )
                .padding(vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Create $displayName?",
                modifier = Modifier.padding(horizontal = 18.dp),
                style = Lens.typography.headline,
                color = Lens.colors.foreground,
            )
            Text(
                text = CapabilityMeta.formatCreationSummary(displayName, scopes.value, mode),
                modifier = Modifier.padding(horizontal = 18.dp),
                style = Lens.typography.subheadline,
                color = Lens.colors.mutedForeground,
            )

            if (editing.value) {
                // Rows bring their own side padding, so they reach the card's edges.
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(ScrollState())
                ) {
                    for ((index, info) in CapabilityMeta.active.withIndex()) {
                        CapabilityRow(
                            capability = info.capability,
                            state = scopes.value[info.capability] ?: CapabilityGrantState.Ask,
                            onChange = { next ->
                                scopes.value = scopes.peek() + (info.capability to next)
                            },
                            enabled = !creating,
                            divider = index < CapabilityMeta.active.lastIndex,
                        )
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 4.dp),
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
                    Text(if (editing.value) "Show less" else "Permissions")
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
