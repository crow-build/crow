package crow.lens.agent

import crow.agent.AlwaysAskCategory
import crow.agent.ApprovalKind
import crow.agent.GrantDuration
import crow.agent.Provenance
import crow.agent.ui.ApprovalCardBase
import crow.agent.ui.ApprovalConfirmation
import crow.agent.ui.ApprovalDecision
import crow.agent.ui.defaultApproveLabel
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
import crow.symbols.rounded.Fingerprint
import crow.symbols.rounded.GppMaybe
import crow.symbols.rounded.Lock
import crow.symbols.rounded.Shield
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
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
 * `RAVEN-R7.md` §§2, 5).
 *
 * Renders a restrained hairline-bordered Zinc card. When [provenance] is [Provenance.Untrusted]
 * and [decision] is [ApprovalDecision.Pending], the card highlights its border, leading
 * [Symbols.Rounded.GppMaybe] shield, and `"Untrusted source"` badge in warning orange. When
 * [alwaysAskCategory] is set, displays its badge (`Money`, `Acts as you`, `Can't be undone`,
 * `Credentials`).
 *
 * For a clean ([Provenance.Trusted]) [ApprovalKind.ScopeGrant] confirmed with
 * [ApprovalConfirmation.Tap] and non-empty [grantDurations], renders duration choices (`Once`,
 * `For this task`, `Always`) alongside Deny; every other [kind], tainted request, or non-tap
 * [confirmation] hides duration choices. Under [ApprovalConfirmation.Biometrics] or
 * [ApprovalConfirmation.ScreenLock], the approve control carries a biometric/lock icon and labels
 * the prompt it opens; under [ApprovalConfirmation.NoScreenLock], approving is hidden and the card
 * explains that a screen lock must be set in Android Settings (offering [onSetScreenLock] and
 * Deny, never downgrading to a plain tap). Once resolved ([ApprovalDecision.Approved] or
 * [ApprovalDecision.Denied]), the border returns to the neutral hairline, badges switch to subtle
 * outlines for auditability, and action buttons are replaced by a locked resolved status row.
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
    confirmation: ApprovalConfirmation = ApprovalConfirmation.Tap,
    alwaysAskCategory: AlwaysAskCategory? = null,
    @Once onSetScreenLock: (() -> Unit)? = null,
    @Once onGrantOsPermission: (() -> Unit)? = null,
    grantOsPermissionLabel: String = "Grant permission",
) {
    val useOsGrant by { kind == ApprovalKind.PhonePoolMissing && onGrantOsPermission != null }
    val effectiveDurations by {
        if (
            kind == ApprovalKind.ScopeGrant &&
                provenance == Provenance.Trusted &&
                confirmation == ApprovalConfirmation.Tap
        ) {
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
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        symbol =
                            when {
                                prov == Provenance.Untrusted -> Symbols.Rounded.GppMaybe
                                useOsGrant -> Symbols.Rounded.Shield
                                confirmation == ApprovalConfirmation.Biometrics ->
                                    Symbols.Rounded.Fingerprint
                                confirmation == ApprovalConfirmation.ScreenLock ||
                                    confirmation == ApprovalConfirmation.NoScreenLock ->
                                    Symbols.Rounded.Lock
                                else -> Symbols.Rounded.Shield
                            },
                        size = 18.dp,
                        tint =
                            when {
                                (prov == Provenance.Untrusted ||
                                    (!useOsGrant && confirmation == ApprovalConfirmation.NoScreenLock)) &&
                                    dec == ApprovalDecision.Pending -> Lens.colors.orange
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
                    if (prov == Provenance.Untrusted && alwaysAskCategory == null) {
                        UntrustedSourceBadge(pending = dec == ApprovalDecision.Pending)
                    } else if (alwaysAskCategory != null && prov != Provenance.Untrusted) {
                        CategoryBadge(
                            label = alwaysAskCategory.defaultLabel(),
                            pending = dec == ApprovalDecision.Pending,
                        )
                    }
                }
                if (prov == Provenance.Untrusted && alwaysAskCategory != null) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CategoryBadge(
                            label = alwaysAskCategory.defaultLabel(),
                            pending = dec == ApprovalDecision.Pending,
                        )
                        UntrustedSourceBadge(pending = dec == ApprovalDecision.Pending)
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
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!useOsGrant && confirmation == ApprovalConfirmation.NoScreenLock) {
                        Text(
                            text = "Set a screen lock in Android Settings to confirm this action.",
                            style = Lens.typography.caption1,
                            color = Lens.colors.orange,
                        )
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val grantOsCb = actions.grantOsPermission
                        if (useOsGrant && grantOsCb != null) {
                            Button(
                                onClick = grantOsCb,
                                variant = ButtonVariant.Default,
                                size = ButtonSize.Sm,
                                enabled = actionsEnabled,
                            ) {
                                Text(grantOsPermissionLabel)
                            }
                        } else if (effectiveDurations.isNotEmpty()) {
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
                            when (confirmation) {
                                ApprovalConfirmation.Tap ->
                                    Button(
                                        onClick = actions.approve,
                                        variant = ButtonVariant.Default,
                                        size = ButtonSize.Sm,
                                        enabled = actionsEnabled,
                                    ) {
                                        Text(approveLabel)
                                    }
                                ApprovalConfirmation.Biometrics ->
                                    Button(
                                        onClick = actions.approve,
                                        variant = ButtonVariant.Default,
                                        size = ButtonSize.Sm,
                                        enabled = actionsEnabled,
                                    ) {
                                        Icon(
                                            Symbols.Rounded.Fingerprint,
                                            size = 15.dp,
                                            contentDescription = null,
                                        )
                                        Text(confirmation.defaultApproveLabel())
                                    }
                                ApprovalConfirmation.ScreenLock ->
                                    Button(
                                        onClick = actions.approve,
                                        variant = ButtonVariant.Default,
                                        size = ButtonSize.Sm,
                                        enabled = actionsEnabled,
                                    ) {
                                        Icon(
                                            Symbols.Rounded.Lock,
                                            size = 14.dp,
                                            contentDescription = null,
                                        )
                                        Text(confirmation.defaultApproveLabel())
                                    }
                                ApprovalConfirmation.NoScreenLock -> {
                                    val setLockCb = actions.setScreenLock
                                    if (setLockCb != null) {
                                        Button(
                                            onClick = setLockCb,
                                            variant = ButtonVariant.Default,
                                            size = ButtonSize.Sm,
                                            enabled = actionsEnabled,
                                        ) {
                                            Icon(
                                                Symbols.Rounded.Lock,
                                                size = 14.dp,
                                                contentDescription = null,
                                            )
                                            Text(confirmation.defaultApproveLabel())
                                        }
                                    }
                                }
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
        confirmation = confirmation,
        onSetScreenLock = onSetScreenLock,
        alwaysAskCategory = alwaysAskCategory,
        onGrantOsPermission = onGrantOsPermission,
        grantOsPermissionLabel = grantOsPermissionLabel,
    )
}

@Ui
private fun UntrustedSourceBadge(pending: Boolean) {
    if (pending) {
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
                style = Lens.typography.caption1.copy(fontWeight = FontWeight.SemiBold),
                color = Lens.colors.orange,
            )
        }
    } else {
        Badge(text = "Untrusted source", variant = BadgeVariant.Outline)
    }
}

@Ui
private fun CategoryBadge(label: String, pending: Boolean) {
    if (pending) {
        Badge(text = label, variant = BadgeVariant.Secondary)
    } else {
        Badge(text = label, variant = BadgeVariant.Outline)
    }
}
