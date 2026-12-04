package crow.agent.ui

import crow.agent.AgentEvent
import crow.agent.Provenance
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

/** Maps a `crow-agent` [AgentEvent.ApprovalRequested.tainted] flag to [Provenance]. */
public fun AgentEvent.ApprovalRequested.provenance(): Provenance =
    if (tainted) Provenance.Untrusted else Provenance.Trusted

/**
 * Guarded action callbacks passed into [ApprovalCardBase]'s `actionsSlot`.
 *
 * Each callback verifies the card is still pending and enabled before forwarding to the caller's
 * handler, preventing duplicate invocations after resolution.
 */
public class ApprovalActions
internal constructor(
    /** Invokes the approval callback while the card is pending and enabled. */
    public val approve: () -> Unit,
    /** Invokes the denial callback while the card is pending and enabled. */
    public val deny: () -> Unit,
    /** Optional edit callback invoked while the card is pending and enabled. */
    public val edit: (() -> Unit)?,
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
 *   [ButtonBase] controls for Approve, Deny, and optional Edit.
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
) {
    val actionsEnabled by { enabled && decision == ApprovalDecision.Pending }

    val safeApprove: () -> Unit = {
        if (untrack { actionsEnabled }) {
            onApprove()
        }
    }
    val safeDeny: () -> Unit = {
        if (untrack { actionsEnabled }) {
            onDeny()
        }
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
                            val base = decision.defaultAccessibilityLabel()
                            if (
                                decision == ApprovalDecision.Pending &&
                                    provenance == Provenance.Untrusted
                            ) {
                                "$base, untrusted source"
                            } else {
                                base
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

            val guardedActions = ApprovalActions(safeApprove, safeDeny, safeEdit)
            if (actionsSlot != null) {
                actionsSlot(actionsEnabled, decision, guardedActions)
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ButtonBase(
                        onClick = safeApprove,
                        enabled = actionsEnabled,
                        modifier = Modifier.contentDescription("Approve"),
                    ) {
                        Text("Approve")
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
