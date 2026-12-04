package crow.lens.agent

import crow.agent.Provenance
import crow.agent.ui.ApprovalCardBase
import crow.agent.ui.ApprovalDecision
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Lens
import crow.lens.LensRadius
import crow.runtime.Once
import crow.runtime.Ui
import crow.style.Interaction
import crow.symbols.Symbols
import crow.symbols.rounded.Cancel
import crow.symbols.rounded.CheckCircle
import crow.symbols.rounded.Edit
import crow.symbols.rounded.GppMaybe
import crow.symbols.rounded.Shield
import crow.ui.Alignment
import crow.ui.Arrangement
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

/**
 * Lens-styled deferred approval card built on core's [ApprovalCardBase] (`RAVEN.md` §§2, 4, 5).
 *
 * Renders a restrained hairline-bordered Zinc card that shifts its border and leading shield glyph
 * to warning orange with an `"Untrusted source"` [Badge] whenever [provenance] is
 * [Provenance.Untrusted] and [decision] is [ApprovalDecision.Pending]. Once resolved
 * ([ApprovalDecision.Approved] or [ApprovalDecision.Denied]), action buttons are replaced by a
 * concise status line and callbacks are locked.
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
    @Once interaction: Interaction = Interaction(),
    @Once details: (@Ui () -> Unit)? = null,
) {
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
        interaction = interaction,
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
                            prov == Provenance.Untrusted -> Lens.colors.orange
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
                    Badge(text = "Untrusted source", variant = BadgeVariant.Destructive)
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
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = actions.approve,
                        variant = ButtonVariant.Default,
                        size = ButtonSize.Sm,
                        enabled = actionsEnabled,
                    ) {
                        Text(approveLabel)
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
    )
}
