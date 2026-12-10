package crow.lens.agent

import crow.agent.ui.TaskCardBase
import crow.agent.ui.TaskStatus
import crow.agent.ui.TaskStep
import crow.agent.ui.TraceState
import crow.agent.ui.TraceStatus
import crow.lens.ActivityIndicator
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.ProgressBar
import crow.runtime.Once
import crow.runtime.Ui
import crow.style.Interaction
import crow.style.Style
import crow.style.style
import crow.symbols.Symbols
import crow.symbols.rounded.Cancel
import crow.symbols.rounded.CheckCircle
import crow.symbols.rounded.Error
import crow.symbols.rounded.Pause
import crow.symbols.rounded.Schedule
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.VisibilityTransition
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.shimmer
import crow.ui.weight

private val TaskCardContainerStyle: Style = style {
    shape(RoundedCornerShape(LensRadius.lg))
    background { Lens.colors.card }
    border(1.dp) { Lens.colors.border }
    padding(horizontal = 14.dp, vertical = 12.dp)
}

private val TaskCardHeaderStyle: Style = style {
    shape(RoundedCornerShape(LensRadius.sm))
    pressed { background { Lens.colors.tertiaryFill } }
}

/**
 * Lens-styled collapsible agent task card built on core's [TaskCardBase] (`RAVEN.md` §3).
 *
 * Uses a hairline-bordered Zinc surface card with a live status icon (spinning [ActivityIndicator]
 * while running), shimmering title while [TaskStatus.Running], optional [ProgressBar], and
 * collapsible step list.
 */
@Ui
public fun TaskCard(
    title: String,
    status: TaskStatus,
    @Once modifier: Modifier = Modifier,
    summary: String? = null,
    progress: Float? = null,
    steps: List<TaskStep> = emptyList(),
    @Once state: TraceState = TraceState(),
    @Once interaction: Interaction = Interaction(),
    @Once transition: VisibilityTransition = VisibilityTransition.ExpandVertically,
    @Once details: (@Ui () -> Unit)? = null,
) {
    TaskCardBase(
        title = title,
        status = status,
        modifier = modifier,
        summary = summary,
        progress = progress,
        steps = steps,
        state = state,
        containerStyle = TaskCardContainerStyle,
        headerStyle = TaskCardHeaderStyle,
        interaction = interaction,
        spacing = 10.dp,
        transition = transition,
        statusIcon = { s ->
            when (s) {
                TaskStatus.Pending ->
                    Icon(
                        symbol = Symbols.Rounded.Schedule,
                        size = 18.dp,
                        tint = Lens.colors.mutedForeground,
                        contentDescription = null,
                    )
                TaskStatus.Running ->
                    ActivityIndicator(size = 18.dp, color = Lens.colors.accent)
                TaskStatus.Paused ->
                    Icon(
                        symbol = Symbols.Rounded.Pause,
                        size = 18.dp,
                        tint = Lens.colors.orange,
                        contentDescription = null,
                    )
                TaskStatus.Completed ->
                    Icon(
                        symbol = Symbols.Rounded.CheckCircle,
                        size = 18.dp,
                        tint = Lens.colors.green,
                        contentDescription = null,
                    )
                TaskStatus.Failed ->
                    Icon(
                        symbol = Symbols.Rounded.Error,
                        size = 18.dp,
                        tint = Lens.colors.destructive,
                        contentDescription = null,
                    )
                TaskStatus.Cancelled ->
                    Icon(
                        symbol = Symbols.Rounded.Cancel,
                        size = 18.dp,
                        tint = Lens.colors.mutedForeground,
                        contentDescription = null,
                    )
            }
        },
        titleContent = { text, shimmering ->
            Text(
                text = text,
                style = Lens.typography.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = Lens.colors.foreground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.shimmer(enabled = shimmering),
            )
        },
        summaryContent = { s ->
            Text(
                text = s,
                style = Lens.typography.caption1,
                color = Lens.colors.mutedForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        progressContent = { p, s ->
            if (p != null) {
                ProgressBar(progress = { progress ?: 0f }, modifier = Modifier.fillMaxWidth())
            } else if (s == TaskStatus.Running) {
                ProgressBar(modifier = Modifier.fillMaxWidth())
            }
        },
        chevron = { expanded -> LensTraceChevron(expanded) },
        stepContent = { step ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LensTraceStatusIcon(step.status)
                Text(
                    text = step.label,
                    style = Lens.typography.footnote,
                    color =
                        if (step.status == TraceStatus.Error) Lens.colors.destructive
                        else Lens.colors.foreground,
                    modifier =
                        Modifier.weight(1f).shimmer(enabled = step.status == TraceStatus.Running),
                )
                if (!step.detail.isNullOrEmpty()) {
                    Text(
                        text = step.detail.orEmpty(),
                        style = Lens.typography.caption1,
                        color = Lens.colors.mutedForeground,
                    )
                }
            }
        },
        details =
            if (details != null) {
                {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(Lens.colors.border))
                        details()
                    }
                }
            } else {
                null
            },
    )
}
