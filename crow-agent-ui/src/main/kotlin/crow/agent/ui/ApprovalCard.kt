package crow.agent.ui

import crow.agent.AgentEvent
import crow.agent.AlwaysAskCategory
import crow.agent.ApprovalKind
import crow.agent.GrantDuration
import crow.agent.Provenance
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.untrack
import crow.style.Interaction
import crow.style.Style
import crow.style.contentColor
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.Dp
import crow.ui.FlowRow
import crow.ui.LiveRegion
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.Unspecified
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.semantics

/** Resolution state of a deferred agent approval request (`RAVEN.md` §§2, 5). */
public enum class ApprovalDecision {
    /** Awaiting the person's decision; approve/deny/edit callbacks are active. */
    Pending,

    /** Approved by the person; actions are locked in the resolved state. */
    Approved,

    /** Denied by the person; actions are locked in the resolved state. */
    Denied,
}

/** Spoken TalkBack label for [this] approval decision. */
public fun ApprovalDecision.defaultAccessibilityLabel(): String =
    when (this) {
        ApprovalDecision.Pending -> "Approval required"
        ApprovalDecision.Approved -> "Approved"
        ApprovalDecision.Denied -> "Denied"
    }

/**
 * How the person confirms a pending approval (`RAVEN-R7.md` §5). Anything but [Tap] accepts Once
 * only: grant durations are never offered.
 */
public enum class ApprovalConfirmation {
    /** A plain tap approves. */
    Tap,

    /** The approve button opens the biometric prompt (the screen lock may answer it too). */
    Biometrics,

    /** The approve button opens the screen-lock confirmation (no strong biometric enrolled). */
    ScreenLock,

    /** Nothing can confirm the person: approving is impossible until a screen lock is set. */
    NoScreenLock,
}

/** Default approve-button label for [this] confirmation. */
public fun ApprovalConfirmation.defaultApproveLabel(): String =
    when (this) {
        ApprovalConfirmation.Tap -> "Approve"
        ApprovalConfirmation.Biometrics -> "Confirm with biometrics"
        ApprovalConfirmation.ScreenLock -> "Confirm with screen lock"
        ApprovalConfirmation.NoScreenLock -> "Set a screen lock"
    }

/** Short badge label naming why [this] category always asks (`RAVEN-R7.md` §5). */
public fun AlwaysAskCategory.defaultLabel(): String =
    when (this) {
        AlwaysAskCategory.Money -> "Money"
        AlwaysAskCategory.ActingAsPerson -> "Acts as you"
        AlwaysAskCategory.Irreversible -> "Can't be undone"
        AlwaysAskCategory.Credentials -> "Credentials"
        AlwaysAskCategory.OpensApp -> "Opens an app"
    }

/** Default button and TalkBack label for [this] capability grant duration (`RAVEN-R7.md` §2). */
public fun GrantDuration.defaultLabel(): String =
    when (this) {
        GrantDuration.Once -> "Once"
        GrantDuration.ForThisTask -> "For this task"
        GrantDuration.Always -> "Always"
    }

/** Maps a `crow-agent` [AgentEvent.ApprovalRequested.tainted] flag to [Provenance]. */
public fun AgentEvent.ApprovalRequested.provenance(): Provenance =
    if (tainted) Provenance.Untrusted else Provenance.Trusted

/**
 * Guarded action callbacks passed into [ApprovalCardBase]'s `actionsSlot`.
 *
 * Each callback verifies the card is still pending and enabled before forwarding to the caller's
 * handler, preventing duplicate invocations after resolution. [approveWithDuration] also clamps
 * non-[GrantDuration.Once] durations to [GrantDuration.Once] whenever the card is not a clean
 * ([Provenance.Trusted]) [ApprovalKind.ScopeGrant] confirmed with [ApprovalConfirmation.Tap]. Under
 * [ApprovalConfirmation.NoScreenLock], [approve] and [approveWithDuration] do nothing.
 */
public class ApprovalActions
internal constructor(
    /** Invokes the approval callback while the card is pending and enabled. */
    public val approve: () -> Unit,
    /** Invokes the denial callback while the card is pending and enabled. */
    public val deny: () -> Unit,
    /** Optional edit callback invoked while the card is pending and enabled. */
    public val edit: (() -> Unit)?,
    /**
     * Invokes the duration-aware approval callback while the card is pending and enabled, falling
     * back to [approve] when `onApproveWithDuration` was not provided.
     */
    public val approveWithDuration: (GrantDuration) -> Unit,
    /**
     * Opens the screen-lock settings while the card is pending in
     * [ApprovalConfirmation.NoScreenLock] (does nothing otherwise), or `null` when no
     * `onSetScreenLock` was given.
     */
    public val setScreenLock: (() -> Unit)? = null,
    /**
     * Requests the missing Android OS permission or opens system Settings while the card is
     * pending with [ApprovalKind.PhonePoolMissing] (does nothing otherwise), or `null` when no
     * `onGrantOsPermission` was given (`RAVEN-R8.md` §6.2).
     */
    public val grantOsPermission: (() -> Unit)? = null,
)

/**
 * Unstyled deferred approval prompt card for `crow-agent` approval requests (`RAVEN.md` §§2, 4, 5).
 *
 * Displays an action [title] and [actionSummary], surfaces [provenance] (including untrusted-source
 * warnings when an action was influenced by external data), and wires [onApprove], [onDeny], and
 * optional [onEdit] callbacks that are automatically guarded and disabled whenever [enabled] is
 * `false` or [decision] is no longer [ApprovalDecision.Pending].
 *
 * Exposes polite TalkBack [LiveRegion] announcements and live `stateDescription` reflecting both
 * the [decision] and untrusted provenance.
 *
 * @param title Live headline naming the requested action or tool (for example `"Send email"`).
 * @param actionSummary Live human-readable summary of what will execute.
 * @param onApprove Invoked when the person approves a pending request (`@Once`).
 * @param onDeny Invoked when the person denies a pending request (`@Once`).
 * @param modifier Outer layout modifier (`@Once`).
 * @param decision Live [ApprovalDecision]; non-pending states disable actions automatically.
 * @param provenance Live [Provenance] of the request inputs; [Provenance.Untrusted] highlights
 *   tainted external input.
 * @param enabled Live enablement flag; when `false`, actions are disabled even while [ApprovalDecision.Pending].
 * @param onEdit Optional callback to edit parameters or scope before approving (`@Once`).
 * @param style Optional [Style] applied to the outer card container (`@Once`).
 * @param interaction Interaction state shared with [style] (`@Once`).
 * @param spacing Vertical gap between header, summary, details, and action slots (`@Once`).
 * @param headerSlot Optional custom header slot receiving live `(title, provenance, decision)` (`@Once`).
 * @param provenanceBadge Optional badge slot rendered for [provenance] when [headerSlot] is omitted (`@Once`).
 * @param summarySlot Optional custom summary slot receiving live [actionSummary] (`@Once`).
 * @param details Optional detail content slot (for example formatted tool arguments; `@Once`).
 * @param actionsSlot Optional custom action bar slot receiving live `enabled`, live
 *   `decision`, and guarded [ApprovalActions] (`@Once`). When omitted, renders unstyled
 *   [ButtonBase] controls for Approve (or [grantDurations] for a clean [ApprovalKind.ScopeGrant]),
 *   Deny, and optional Edit.
 * @param kind Live [ApprovalKind] classifying why the agent paused (`RAVEN-R7.md` §§2, 4).
 *   Multi-duration choices (`Once` / `For this task` / `Always`) are offered **only** when [kind]
 *   is [ApprovalKind.ScopeGrant] and [provenance] is [Provenance.Trusted].
 * @param grantDurations Live list of [GrantDuration] buttons to show for a clean
 *   [ApprovalKind.ScopeGrant]. Ignored when [kind] is not [ApprovalKind.ScopeGrant] or
 *   [provenance] is [Provenance.Untrusted].
 * @param onApproveWithDuration Optional duration-aware approval callback (`@Once`). When omitted,
 *   duration approvals fall back to [onApprove].
 * @param confirmation Live [ApprovalConfirmation] (`RAVEN-R7.md` §5). Anything but
 *   [ApprovalConfirmation.Tap] hides [grantDurations] and approves Once only; the approve button is
 *   labeled for the prompt it opens ([onApprove] should show it). Under
 *   [ApprovalConfirmation.NoScreenLock] approving is impossible and the default actions offer
 *   [onSetScreenLock] and Deny.
 * @param onSetScreenLock Opens Android's screen-lock settings (`@Once`), for
 *   [ApprovalConfirmation.NoScreenLock].
 * @param alwaysAskCategory Live [AlwaysAskCategory] naming why this request always asks, or `null`
 *   (`RAVEN-R7.md` §5). Shown in the default header and spoken in TalkBack `stateDescription`.
 * @param onGrantOsPermission Requests missing OS permissions or opens App Settings (`@Once`) when
 *   [kind] is [ApprovalKind.PhonePoolMissing] (`RAVEN-R8.md` §6.2). When non-null and [kind] is
 *   [ApprovalKind.PhonePoolMissing], the primary action shows [grantOsPermissionLabel] instead of
 *   Approve (and hides [grantDurations]); Deny stays.
 * @param grantOsPermissionLabel Live label for the [ApprovalKind.PhonePoolMissing] primary action
 *   (for example `"Grant permission"` or `"Open app settings"`).
 */
@Ui
public fun ApprovalCardBase(
    title: String,
    actionSummary: String,
    @Once onApprove: () -> Unit,
    @Once onDeny: () -> Unit,
    @Once modifier: Modifier = Modifier,
    decision: ApprovalDecision = ApprovalDecision.Pending,
    provenance: Provenance = Provenance.Trusted,
    enabled: Boolean = true,
    @Once onEdit: (() -> Unit)? = null,
    @Once style: Style = Style.None,
    @Once interaction: Interaction = Interaction(),
    @Once spacing: Dp = 10.dp,
    @Once headerSlot: (@Ui (title: String, provenance: Provenance, decision: ApprovalDecision) -> Unit)? =
        null,
    @Once provenanceBadge: (@Ui (provenance: Provenance) -> Unit)? = null,
    @Once summarySlot: (@Ui (summary: String) -> Unit)? = null,
    @Once details: (@Ui () -> Unit)? = null,
    @Once
    actionsSlot:
        (@Ui (
            enabled: Boolean,
            decision: ApprovalDecision,
            actions: @Once ApprovalActions,
        ) -> Unit)? =
        null,
    kind: ApprovalKind = ApprovalKind.Action,
    grantDurations: List<GrantDuration> = emptyList(),
    @Once onApproveWithDuration: ((GrantDuration) -> Unit)? = null,
    confirmation: ApprovalConfirmation = ApprovalConfirmation.Tap,
    @Once onSetScreenLock: (() -> Unit)? = null,
    alwaysAskCategory: AlwaysAskCategory? = null,
    @Once onGrantOsPermission: (() -> Unit)? = null,
    grantOsPermissionLabel: String = "Grant permission",
) {
    val actionsEnabled by { enabled && decision == ApprovalDecision.Pending }
    val useOsGrant by { kind == ApprovalKind.PhonePoolMissing && onGrantOsPermission != null }
    val canApprove by { confirmation != ApprovalConfirmation.NoScreenLock }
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

    val safeApprove: () -> Unit = {
        if (untrack { actionsEnabled && canApprove }) {
            onApprove()
        }
    }
    val safeApproveWithDuration: (GrantDuration) -> Unit = { duration ->
        if (untrack { actionsEnabled && canApprove }) {
            val allowed =
                if (
                    untrack {
                        kind == ApprovalKind.ScopeGrant &&
                            provenance == Provenance.Trusted &&
                            confirmation == ApprovalConfirmation.Tap
                    }
                ) {
                    duration
                } else {
                    GrantDuration.Once
                }
            if (onApproveWithDuration != null) {
                onApproveWithDuration(allowed)
            } else {
                onApprove()
            }
        }
    }
    val safeDeny: () -> Unit = {
        if (untrack { actionsEnabled }) {
            onDeny()
        }
    }
    val safeSetScreenLock: (() -> Unit)? =
        if (onSetScreenLock != null) {
            {
                if (untrack { actionsEnabled && confirmation == ApprovalConfirmation.NoScreenLock }) {
                    onSetScreenLock()
                }
            }
        } else {
            null
        }
    val safeGrantOsPermission: (() -> Unit)? =
        if (onGrantOsPermission != null) {
            {
                if (untrack { actionsEnabled && kind == ApprovalKind.PhonePoolMissing }) {
                    onGrantOsPermission()
                }
            }
        } else {
            null
        }
    val safeEdit: (() -> Unit)? =
        if (onEdit != null) {
            {
                if (untrack { actionsEnabled }) {
                    onEdit()
                }
            }
        } else {
            null
        }

    val styleContentColor = style.contentColor(interaction)
    val parentContentColor = LocalContentColor.current
    val contentColor =
        if (parentContentColor == null) {
            styleContentColor
        } else {
            derived {
                val c = styleContentColor.value
                if (c != Unspecified) c else parentContentColor.value
            }
        }

    LocalContentColor(contentColor) {
        Column(
            modifier =
                modifier
                    .fillMaxWidth()
                    .style(style, interaction)
                    .semantics {
                        liveRegion = LiveRegion.Polite
                        stateDescription {
                            buildString {
                                append(decision.defaultAccessibilityLabel())
                                if (decision == ApprovalDecision.Pending) {
                                    if (provenance == Provenance.Untrusted) append(", untrusted source")
                                    if (alwaysAskCategory != null) {
                                        append(", ").append(alwaysAskCategory.defaultLabel().lowercase())
                                    }
                                    if (useOsGrant) {
                                        append(", device permission required")
                                    } else {
                                        when (confirmation) {
                                            ApprovalConfirmation.Tap -> Unit
                                            ApprovalConfirmation.Biometrics,
                                            ApprovalConfirmation.ScreenLock ->
                                                append(", ").append(confirmation.defaultApproveLabel().lowercase())
                                            ApprovalConfirmation.NoScreenLock -> append(", needs a screen lock")
                                        }
                                    }
                                }
                            }
                        }
                    },
            verticalArrangement = Arrangement.spacedBy(spacing),
        ) {
            if (headerSlot != null) {
                headerSlot(title, provenance, decision)
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = title)
                    if (alwaysAskCategory != null) {
                        Text(text = alwaysAskCategory.defaultLabel())
                    }
                    if (provenanceBadge != null) {
                        provenanceBadge(provenance)
                    } else if (provenance == Provenance.Untrusted) {
                        Text(text = "Untrusted")
                    }
                }
            }

            if (summarySlot != null) {
                summarySlot(actionSummary)
            } else {
                Text(text = actionSummary)
            }

            if (details != null) {
                details()
            }

            val guardedActions =
                ApprovalActions(
                    safeApprove,
                    safeDeny,
                    safeEdit,
                    safeApproveWithDuration,
                    setScreenLock = safeSetScreenLock,
                    grantOsPermission = safeGrantOsPermission,
                )
            if (actionsSlot != null) {
                actionsSlot(actionsEnabled, decision, guardedActions)
            } else {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (useOsGrant && safeGrantOsPermission != null) {
                        ButtonBase(
                            onClick = safeGrantOsPermission,
                            enabled = actionsEnabled,
                            modifier = Modifier.contentDescription(grantOsPermissionLabel),
                        ) {
                            Text(grantOsPermissionLabel)
                        }
                    } else if (effectiveDurations.isNotEmpty()) {
                        For(effectiveDurations, key = { it }) { duration ->
                            ButtonBase(
                                onClick = { safeApproveWithDuration(duration) },
                                enabled = actionsEnabled,
                                modifier = Modifier.contentDescription(duration.defaultLabel()),
                            ) {
                                Text(duration.defaultLabel())
                            }
                        }
                    } else if (canApprove) {
                        ButtonBase(
                            onClick = safeApprove,
                            enabled = actionsEnabled,
                            modifier = Modifier.contentDescription(confirmation.defaultApproveLabel()),
                        ) {
                            Text(confirmation.defaultApproveLabel())
                        }
                    } else if (safeSetScreenLock != null) {
                        ButtonBase(
                            onClick = safeSetScreenLock,
                            enabled = actionsEnabled,
                            modifier = Modifier.contentDescription(confirmation.defaultApproveLabel()),
                        ) {
                            Text(confirmation.defaultApproveLabel())
                        }
                    }
                    ButtonBase(
                        onClick = safeDeny,
                        enabled = actionsEnabled,
                        modifier = Modifier.contentDescription("Deny"),
                    ) {
                        Text("Deny")
                    }
                    if (safeEdit != null) {
                        ButtonBase(
                            onClick = safeEdit,
                            enabled = actionsEnabled,
                            modifier = Modifier.contentDescription("Edit"),
                        ) {
                            Text("Edit")
                        }
                    }
                }
            }
        }
    }
}
