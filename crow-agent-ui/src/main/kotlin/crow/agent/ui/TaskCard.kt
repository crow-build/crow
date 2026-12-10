package crow.agent.ui

import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.renderEffect
import crow.style.Interaction
import crow.style.Style
import crow.style.contentColor
import crow.style.style
import crow.ui.Alignment
import crow.ui.AnimatedVisibility
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.LocalContentColor
import crow.ui.LocalIndication
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.Unspecified
import crow.ui.VisibilityTransition
import crow.ui.clickable
import crow.ui.defaultIndication
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.interaction
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.semantics
import crow.ui.shimmer
import crow.ui.weight

/** Lifecycle status of an ongoing or completed multi-step agent task (`RAVEN.md` §3). */
public enum class TaskStatus {
    /** Queued and awaiting execution. */
    Pending,

    /** Actively running steps. */
    Running,

    /** Paused awaiting person approval or input. */
    Paused,

    /** Completed all steps cleanly. */
    Completed,

    /** Terminated with an error. */
    Failed,

    /** Cancelled before completion. */
    Cancelled,
}

/** Spoken TalkBack label for [this] task status. */
public fun TaskStatus.defaultAccessibilityLabel(): String =
    when (this) {
        TaskStatus.Pending -> "Pending"
        TaskStatus.Running -> "Running"
        TaskStatus.Paused -> "Paused"
        TaskStatus.Completed -> "Completed"
        TaskStatus.Failed -> "Failed"
        TaskStatus.Cancelled -> "Cancelled"
    }

/**
 * Single tracked step rendered inside a [TaskCardBase].
 *
 * @property id Stable unique identifier used by [For] to preserve per-step node identity.
 * @property label Human-readable step title.
 * @property status Execution status of this step.
 * @property detail Optional secondary detail (duration, output summary, or failure reason).
 */
public data class TaskStep(
    public val id: String,
    public val label: String,
    public val status: TraceStatus,
    public val detail: String? = null,
)

/**
 * Unstyled collapsible job/task card for ongoing or completed agent tasks (`RAVEN.md` §3).
 *
 * Combines a clickable header (status icon, shimmering title while [TaskStatus.Running], optional
 * [summary], and trailing chevron when steps or [details] exist), an optional [progressContent]
 * slot, and a collapsible body rendering [steps] via [For] plus optional [details].
 *
 * @param title Live task title.
 * @param status Live [TaskStatus] of the task.
 * @param modifier Outer layout modifier (`@Once`).
 * @param summary Optional live summary line (for example `"2 of 4 steps"`).
 * @param progress Optional live determinate completion fraction in `0f..1f`.
 * @param steps Live list of [TaskStep] items rendered when expanded.
 * @param state Reactive [TraceState] managing expansion and user-override state (`@Once`).
 * @param containerStyle Optional [Style] applied to the card container (`@Once`).
 * @param headerStyle Optional [Style] applied to the clickable header (`@Once`).
 * @param interaction Interaction state shared with [headerStyle] (`@Once`).
 * @param spacing Vertical gap between header, progress, and collapsible content (`@Once`).
 * @param transition Enter/exit animation for the collapsible body (`@Once`).
 * @param statusIcon Optional leading status icon slot (`@Once`).
 * @param titleContent Optional custom title slot receiving live `(title, shimmering)` (`@Once`).
 * @param summaryContent Optional custom summary slot (`@Once`).
 * @param progressContent Optional progress slot shown when [progress] is non-null or [status] is [TaskStatus.Running] (`@Once`).
 * @param chevron Optional trailing chevron slot shown when expandable (`@Once`).
 * @param stepContent Optional custom renderer for each [TaskStep] (`@Once`).
 * @param details Optional additional detail content rendered beneath [steps] (`@Once`).
 */
@Ui
public fun TaskCardBase(
    title: String,
    status: TaskStatus,
    @Once modifier: Modifier = Modifier,
    summary: String? = null,
    progress: Float? = null,
    steps: List<TaskStep> = emptyList(),
    @Once state: TraceState = TraceState(),
    @Once containerStyle: Style = Style.None,
    @Once headerStyle: Style = Style.None,
    @Once interaction: Interaction = Interaction(),
    @Once spacing: Dp = 8.dp,
    @Once transition: VisibilityTransition = VisibilityTransition.ExpandVertically,
    @Once statusIcon: (@Ui (status: TaskStatus) -> Unit)? = null,
    @Once titleContent: (@Ui (title: String, shimmering: Boolean) -> Unit)? = null,
    @Once summaryContent: (@Ui (summary: String) -> Unit)? = null,
    @Once progressContent: (@Ui (progress: Float?, status: TaskStatus) -> Unit)? = null,
    @Once chevron: (@Ui (expanded: Boolean) -> Unit)? = null,
    @Once stepContent: (@Ui (step: TaskStep) -> Unit)? = null,
    @Once details: (@Ui () -> Unit)? = null,
) {
    val shimmering by { status == TaskStatus.Running }
    val canExpand by { steps.isNotEmpty() || details != null }

    val styleContentColor = containerStyle.contentColor(interaction)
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
    val defaultIndication = LocalIndication.current

    renderEffect({ canExpand && state.isExpanded }) { expanded, _ ->
        interaction.set(Interaction.SELECTED, expanded)
    }

    val expandableHeaderModifier =
        Modifier.fillMaxWidth()
            .minimumTouchTarget()
            .interaction(interaction)
            .clickable { state.toggle() }
            .let { base ->
                if (defaultIndication != null) {
                    base.defaultIndication(interaction, defaultIndication)
                } else {
                    base
                }
            }
            .style(headerStyle, interaction)
            .semantics {
                expanded { state.isExpanded }
                stateDescription {
                    "${status.defaultAccessibilityLabel()}, ${if (state.isExpanded) "Expanded" else "Collapsed"}"
                }
                expand(available = { !state.isExpanded }) {
                    state.expand()
                    true
                }
                collapse(available = { state.isExpanded }) {
                    state.collapse()
                    true
                }
            }

    val staticHeaderModifier =
        Modifier.fillMaxWidth()
            .style(headerStyle)
            .semantics {
                stateDescription { status.defaultAccessibilityLabel() }
            }

    LocalContentColor(contentColor) {
        Column(modifier = modifier.fillMaxWidth().style(containerStyle, interaction)) {
            @Ui
            fun headerBody(showChevron: Boolean) {
                if (statusIcon != null) {
                    statusIcon(status)
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (titleContent != null) {
                        titleContent(title, shimmering)
                    } else {
                        Text(
                            text = title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.shimmer(enabled = shimmering),
                        )
                    }
                    if (!summary.isNullOrEmpty()) {
                        val s by { summary.orEmpty() }
                        if (summaryContent != null) {
                            summaryContent(s)
                        } else {
                            Text(
                                text = s,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (showChevron && chevron != null) {
                    chevron(state.isExpanded)
                }
            }

            if (canExpand) {
                Row(
                    modifier = expandableHeaderModifier,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    headerBody(showChevron = true)
                }
            } else {
                Row(
                    modifier = staticHeaderModifier,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    headerBody(showChevron = false)
                }
            }

            if (progressContent != null && (progress != null || status == TaskStatus.Running)) {
                if (spacing.value > 0f) {
                    Box(Modifier.fillMaxWidth().padding(top = spacing)) {
                        progressContent(progress, status)
                    }
                } else {
                    progressContent(progress, status)
                }
            }

            AnimatedVisibility(visible = canExpand && state.isExpanded, transition = transition) {
                Column(
                    modifier =
                        if (spacing.value > 0f) Modifier.fillMaxWidth().padding(top = spacing)
                        else Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (steps.isNotEmpty()) {
                        For(each = steps, key = { it.id }) { step ->
                            if (stepContent != null) {
                                stepContent(step)
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = step.label,
                                        modifier =
                                            Modifier.shimmer(
                                                enabled = step.status == TraceStatus.Running
                                            ),
                                    )
                                    if (!step.detail.isNullOrEmpty()) {
                                        Text(text = step.detail.orEmpty())
                                    }
                                }
                            }
                        }
                    }
                    if (details != null) {
                        details()
                    }
                }
            }
        }
    }
}
