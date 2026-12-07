package crow.lens.agent

import crow.agent.ApprovalKind
import crow.agent.GrantDuration
import crow.agent.Provenance
import crow.agent.ui.ApprovalCardBase
import crow.agent.ui.ApprovalDecision
import crow.agent.ui.defaultLabel
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensRadius
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.symbols.Symbols
import crow.symbols.rounded.Cancel
import crow.symbols.rounded.CheckCircle
import crow.symbols.rounded.Edit
import crow.symbols.rounded.GppMaybe
import crow.symbols.rounded.Shield
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.FlowRow
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.background
import crow.ui.border
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.weight

private val ApprovalCardShape = RoundedCornerShape(LensRadius.lg)
private val UntrustedBadgeShape = RoundedCornerShape(LensRadius.xs)

/**
 * Lens-styled deferred approval card built on core's [ApprovalCardBase] (`RAVEN.md` §§2, 4, 5;
 * `RAVEN-R7.md` §2).
 *
 * Renders a restrained hairline-bordered Zinc card. When [provenance] is [Provenance.Untrusted]
 * and [decision] is [ApprovalDecision.Pending], the card highlights its border, leading
 * [Symbols.Rounded.GppMaybe] shield, and `"Untrusted source"` badge in warning orange. For a clean
 * ([Provenance.Trusted]) [ApprovalKind.ScopeGrant] with non-empty [grantDurations], renders
 * duration choices (`Once`, `For this task`, `Always`) alongside Deny; every other [kind] or
 * tainted request shows only the single-use [approveLabel] and [denyLabel] controls. Once resolved
 * ([ApprovalDecision.Approved] or [ApprovalDecision.Denied]), the border returns to the neutral
 * hairline, any untrusted badge switches to a subtle outline badge for auditability, and action
 * buttons are replaced by a locked resolved status row.
 */
@Ui
public fun ApprovalCard(
    title: String,
    actionSummary: String,
    @Once onApprove: () -> Unit,
    @Once onDeny: () -> Unit,
    @Once modifier: Modifier = Modifier,
    decision: ApprovalDecision = ApprovalDecision.Pending,
    provenance: Provenance = Provenance.Trusted,
    enabled: Boolean = true,
    @Once onEdit: (() -> Unit)? = null,
    @Once approveLabel: String = "Approve",
    @Once denyLabel: String = "Deny",
    @Once editLabel: String = "Edit",
    @Once details: (@Ui () -> Unit)? = null,
    kind: ApprovalKind = ApprovalKind.Action,
    grantDurations: List<GrantDuration> = emptyList(),
    @Once onApproveWithDuration: ((GrantDuration) -> Unit)? = null,
) {
    val effectiveDurations by {
        if (kind == ApprovalKind.ScopeGrant && provenance == Provenance.Trusted) {
            grantDurations
        } else {
            emptyList()
        }
    }
    val cardModifier =
        modifier
            .fillMaxWidth()
            .background(Lens.colors.card, ApprovalCardShape)
            .border(
                width = 1.dp,
                color =
                    if (
                        decision == ApprovalDecision.Pending &&
                            provenance == Provenance.Untrusted
                    ) {
                        Lens.colors.orange
                    } else {
                        Lens.colors.border
                    },
                shape = ApprovalCardShape,
            )
            .padding(14.dp)

    ApprovalCardBase(
        title = title,
        actionSummary = actionSummary,
        onApprove = onApprove,
        onDeny = onDeny,
        modifier = cardModifier,
        decision = decision,
        provenance = provenance,
        enabled = enabled,
        onEdit = onEdit,
        spacing = 10.dp,
        headerSlot = { headline, prov, dec ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    symbol =
                        if (prov == Provenance.Untrusted) Symbols.Rounded.GppMaybe
                        else Symbols.Rounded.Shield,
                    size = 18.dp,
                    tint =
                        when {
                            prov == Provenance.Untrusted && dec == ApprovalDecision.Pending ->
                                Lens.colors.orange
                            dec == ApprovalDecision.Approved -> Lens.colors.green
                            dec == ApprovalDecision.Denied -> Lens.colors.mutedForeground
                            else -> Lens.colors.accent
                        },
                    contentDescription = null,
                )
                Text(
                    text = headline,
                    style = Lens.typography.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = Lens.colors.foreground,
                    modifier = Modifier.weight(1f),
                )
                if (prov == Provenance.Untrusted) {
                    if (dec == ApprovalDecision.Pending) {
                        Box(
                            modifier =
                                Modifier.background(
                                        (Lens.colors.orange and 0x00FFFFFF) or 0x1F000000,
                                        UntrustedBadgeShape,
                                    )
                                    .border(1.dp, Lens.colors.orange, UntrustedBadgeShape)
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Untrusted source",
                                style =
                                    Lens.typography.caption1.copy(fontWeight = FontWeight.SemiBold),
                                color = Lens.colors.orange,
                            )
                        }
                    } else {
                        Badge(text = "Untrusted source", variant = BadgeVariant.Outline)
                    }
                }
            }
        },
        summarySlot = { summary ->
            Text(
                text = summary,
                style = Lens.typography.footnote,
                color = Lens.colors.mutedForeground,
            )
        },
        details = details,
        actionsSlot = { actionsEnabled, dec, actions ->
            if (dec == ApprovalDecision.Pending) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (effectiveDurations.isNotEmpty()) {
                        For(effectiveDurations, key = { it }) { duration ->
                            Button(
                                onClick = { actions.approveWithDuration(duration) },
                                variant =
                                    when (duration) {
                                        GrantDuration.Once -> ButtonVariant.Default
                                        GrantDuration.ForThisTask -> ButtonVariant.Secondary
                                        GrantDuration.Always -> ButtonVariant.Outline
                                    },
                                size = ButtonSize.Sm,
                                enabled = actionsEnabled,
                            ) {
                                Text(duration.defaultLabel())
                            }
                        }
                    } else {
                        Button(
                            onClick = actions.approve,
                            variant = ButtonVariant.Default,
                            size = ButtonSize.Sm,
                            enabled = actionsEnabled,
                        ) {
                            Text(approveLabel)
                        }
                    }
                    Button(
                        onClick = actions.deny,
                        variant = ButtonVariant.Outline,
                        size = ButtonSize.Sm,
                        enabled = actionsEnabled,
                    ) {
                        Text(denyLabel)
                    }
                    val editCb = actions.edit
                    if (editCb != null) {
                        Button(
                            onClick = editCb,
                            variant = ButtonVariant.Ghost,
                            size = ButtonSize.Sm,
                            enabled = actionsEnabled,
                        ) {
                            Icon(Symbols.Rounded.Edit, size = 14.dp, contentDescription = null)
                            Text(editLabel)
                        }
                    }
                }
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        symbol =
                            if (dec == ApprovalDecision.Approved) Symbols.Rounded.CheckCircle
                            else Symbols.Rounded.Cancel,
                        size = 16.dp,
                        tint =
                            if (dec == ApprovalDecision.Approved) Lens.colors.green
                            else Lens.colors.mutedForeground,
                        contentDescription = null,
                    )
                    Text(
                        text = if (dec == ApprovalDecision.Approved) "Approved" else "Denied",
                        style = Lens.typography.caption1.copy(fontWeight = FontWeight.Medium),
                        color =
                            if (dec == ApprovalDecision.Approved) Lens.colors.green
                            else Lens.colors.mutedForeground,
                    )
                }
            }
        },
        kind = kind,
        grantDurations = grantDurations,
        onApproveWithDuration = onApproveWithDuration,
    )
}
