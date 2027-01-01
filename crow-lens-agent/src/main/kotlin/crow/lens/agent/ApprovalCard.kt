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
import crow.ui.ContinuousCornerShape
import crow.ui.FlowRow
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Symbol
import crow.ui.Text
import crow.ui.background
import crow.ui.border
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import crow.ui.weight

private val ApprovalCardShape = ContinuousCornerShape(LensRadius.lg)
private val UntrustedBadgeShape = ContinuousCornerShape(LensRadius.xs)

/**
 * Lens-styled deferred approval card built on core's [ApprovalCardBase] (`RAVEN.md` §§2, 4, 5;
 * `RAVEN-R7.md` §§2, 5).
 *
 * Renders a restrained hairline-bordered Zinc card. When [provenance] is [Provenance.Untrusted] and
 * [decision] is [ApprovalDecision.Pending], the card highlights its border, leading
 * [Symbols.Rounded.GppMaybe] shield, and `"Outside content"` badge in warning orange. When
 * [alwaysAskCategory] is set, displays its badge (`Money`, `Acts as you`, `Can't be undone`,
 * `Credentials`).
 *
 * For a clean ([Provenance.Trusted]) [ApprovalKind.ScopeGrant] confirmed with
 * [ApprovalConfirmation.Tap] and non-empty [grantDurations], renders duration choices (`Once`, `For
 * this task`, `Always`) alongside Deny; every other [kind], tainted request, or non-tap
 * [confirmation] hides duration choices. Under [ApprovalConfirmation.Biometrics] or
 * [ApprovalConfirmation.ScreenLock], the approve control carries a biometric/lock icon and labels
 * the prompt it opens; under [ApprovalConfirmation.NoScreenLock], approving is hidden and the card
 * explains that a screen lock must be set in Android Settings (offering [onSetScreenLock] and Deny,
 * never downgrading to a plain tap). Once resolved ([ApprovalDecision.Approved] or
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
                        decision == ApprovalDecision.Pending && provenance == Provenance.Untrusted
                    ) {
                        Lens.colors.orange
                    } else {
                        Lens.colors.border
                    },
                shape = ApprovalCardShape,
            )
            .padding(16.dp)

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
        spacing = 12.dp,
        headerSlot = { headline, prov, dec ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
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
                        size = 22.dp,
                        tint =
                            when {
                                (prov == Provenance.Untrusted ||
                                    (!useOsGrant &&
                                        confirmation == ApprovalConfirmation.NoScreenLock)) &&
                                    dec == ApprovalDecision.Pending -> Lens.colors.orange
                                dec == ApprovalDecision.Approved -> Lens.colors.green
                                dec == ApprovalDecision.Denied -> Lens.colors.mutedForeground
                                else -> Lens.colors.accent
                            },
                        contentDescription = null,
                    )
                    Text(
                        text = headline,
                        style = Lens.typography.headline,
                        color = Lens.colors.foreground,
                        modifier = Modifier.weight(1f),
                    )
                }
                // On a line of their own, so a long title keeps the whole width.
                if (prov == Provenance.Untrusted || alwaysAskCategory != null) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (alwaysAskCategory != null) {
                            CategoryBadge(
                                label = alwaysAskCategory.defaultLabel(),
                                pending = dec == ApprovalDecision.Pending,
                            )
                        }
                        if (prov == Provenance.Untrusted) {
                            OutsideContentBadge(pending = dec == ApprovalDecision.Pending)
                        }
                    }
                }
            }
        },
        summarySlot = { summary ->
            Text(
                text = summary,
                style = Lens.typography.body,
                color = Lens.colors.foreground,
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
                            style = Lens.typography.footnote,
                            color = Lens.colors.orange,
                        )
                    }
                    val grantOsCb = actions.grantOsPermission
                    if (useOsGrant && grantOsCb != null) {
                        AnswerButton(grantOsPermissionLabel, grantOsCb, actionsEnabled)
                        DenyButton(denyLabel, actions.deny, actionsEnabled)
                    } else if (effectiveDurations.isNotEmpty()) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            For(effectiveDurations, key = { it }) { duration ->
                                Button(
                                    onClick = { actions.approveWithDuration(duration) },
                                    variant =
                                        if (duration == GrantDuration.Once) ButtonVariant.Default
                                        else ButtonVariant.Secondary,
                                    enabled = actionsEnabled,
                                ) {
                                    Text(duration.defaultLabel())
                                }
                            }
                            Button(
                                onClick = actions.deny,
                                variant = ButtonVariant.Outline,
                                enabled = actionsEnabled,
                            ) {
                                Text(denyLabel)
                            }
                        }
                    } else if (confirmation == ApprovalConfirmation.Tap) {
                        // Side by side, the approving one last, as in a dialog.
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            DenyButton(denyLabel, actions.deny, actionsEnabled, Modifier.weight(1f))
                            AnswerButton(
                                approveLabel,
                                actions.approve,
                                actionsEnabled,
                                Modifier.weight(1f),
                            )
                        }
                    } else {
                        // The label names the prompt that opens, too long to share a line.
                        if (confirmation == ApprovalConfirmation.NoScreenLock) {
                            val setLockCb = actions.setScreenLock
                            if (setLockCb != null) {
                                AnswerButton(
                                    confirmation.defaultApproveLabel(),
                                    setLockCb,
                                    actionsEnabled,
                                    symbol = Symbols.Rounded.Lock,
                                )
                            }
                        } else {
                            AnswerButton(
                                confirmation.defaultApproveLabel(),
                                actions.approve,
                                actionsEnabled,
                                symbol =
                                    if (confirmation == ApprovalConfirmation.Biometrics) {
                                        Symbols.Rounded.Fingerprint
                                    } else {
                                        Symbols.Rounded.Lock
                                    },
                            )
                        }
                        DenyButton(denyLabel, actions.deny, actionsEnabled)
                    }
                    val editCb = actions.edit
                    if (editCb != null) {
                        Button(
                            onClick = editCb,
                            variant = ButtonVariant.Ghost,
                            enabled = actionsEnabled,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Symbols.Rounded.Edit, size = 18.dp, contentDescription = null)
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
                        size = 20.dp,
                        tint =
                            if (dec == ApprovalDecision.Approved) Lens.colors.green
                            else Lens.colors.mutedForeground,
                        contentDescription = null,
                    )
                    Text(
                        text = if (dec == ApprovalDecision.Approved) "Approved" else "Denied",
                        style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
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

/** The button that says yes. */
@Ui
private fun AnswerButton(
    label: String,
    @Once onClick: () -> Unit,
    enabled: Boolean,
    @Once modifier: Modifier = Modifier.fillMaxWidth(),
    symbol: Symbol? = null,
) {
    Button(onClick = onClick, enabled = enabled, modifier = modifier) {
        if (symbol != null) Icon(symbol, size = 20.dp, contentDescription = null)
        Text(label)
    }
}

@Ui
private fun DenyButton(
    @Once label: String,
    @Once onClick: () -> Unit,
    enabled: Boolean,
    @Once modifier: Modifier = Modifier.fillMaxWidth(),
) {
    Button(
        onClick = onClick,
        variant = ButtonVariant.Outline,
        enabled = enabled,
        modifier = modifier,
    ) {
        Text(label)
    }
}

@Ui
private fun OutsideContentBadge(pending: Boolean) {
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
                text = "Outside content",
                style = Lens.typography.caption1.copy(fontWeight = FontWeight.SemiBold),
                color = Lens.colors.orange,
            )
        }
    } else {
        Badge(text = "Outside content", variant = BadgeVariant.Outline)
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
