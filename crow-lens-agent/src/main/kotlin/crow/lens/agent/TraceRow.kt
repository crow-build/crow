package crow.lens.agent

import crow.agent.ui.ReasoningBlockBase
import crow.agent.ui.ToolCallRowBase
import crow.agent.ui.TraceRowBase
import crow.agent.ui.TraceState
import crow.agent.ui.TraceStatus
import crow.lens.ActivityIndicator
import crow.lens.Lens
import crow.lens.LensMotion
import crow.lens.LensRadius
import crow.motion.animateFloat
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.style.Interaction
import crow.style.Style
import crow.style.style
import crow.symbols.Symbols
import crow.symbols.rounded.Check
import crow.symbols.rounded.Error
import crow.symbols.rounded.KeyboardArrowDown
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.Icon
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.SpanStyle
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.VisibilityTransition
import crow.ui.background
import crow.ui.border
import crow.ui.buildAnnotatedText
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.padding
import crow.ui.shimmer
import crow.ui.weight

private val TraceTriggerStyle: Style = style {
    shape(RoundedCornerShape(LensRadius.sm))
    padding(vertical = 4.dp)
    pressed { background { Lens.colors.tertiaryFill } }
}

private val ToolDetailShape = RoundedCornerShape(LensRadius.md)

@Ui
internal fun LensTraceStatusIcon(status: TraceStatus) {
    when (status) {
        TraceStatus.Running ->
            ActivityIndicator(size = 16.dp, color = Lens.colors.mutedForeground)
        TraceStatus.Completed ->
            Icon(
                symbol = Symbols.Rounded.Check,
                size = 16.dp,
                tint = Lens.colors.mutedForeground,
                contentDescription = null,
            )
        TraceStatus.Error ->
            Icon(
                symbol = Symbols.Rounded.Error,
                size = 16.dp,
                tint = Lens.colors.destructive,
                contentDescription = null,
            )
    }
}

@Ui
internal fun LensTraceChevron(expanded: Boolean) {
    val rotationDeg = animateFloat(LensMotion.snappy) { if (expanded) 180f else 0f }
    Box(Modifier.graphicsLayer { rotation = rotationDeg.value }) {
        Icon(
            symbol = Symbols.Rounded.KeyboardArrowDown,
            size = 18.dp,
            tint = Lens.colors.mutedForeground,
            contentDescription = null,
        )
    }
}

/**
 * Lens-styled trace row built on core's [TraceRowBase] (`CHAT-V1.md` §3).
 *
 * Shows a spinning [ActivityIndicator] and shimmering title while [TraceStatus.Running], a check
 * icon (or destructive error icon) and plain title when finished, an optional muted [description],
 * a layer-rotated chevron once [hasDetails] is `true`, and an RTL-aware full-height hairline rail
 * alongside expanded [details].
 */
@Ui
public fun TraceRow(
    title: String,
    status: TraceStatus,
    @Once modifier: Modifier = Modifier,
    description: String? = null,
    hasDetails: Boolean = false,
    @Once state: TraceState = TraceState(),
    @Once interaction: Interaction = Interaction(),
    @Once transition: VisibilityTransition = VisibilityTransition.ExpandVertically,
    @Once icon: (@Ui (status: TraceStatus) -> Unit)? = null,
    @Once details: (@Ui () -> Unit)? = null,
) {
    TraceRowBase(
        title = title,
        status = status,
        modifier = modifier,
        description = description,
        hasDetails = hasDetails,
        state = state,
        triggerStyle = TraceTriggerStyle,
        interaction = interaction,
        headerSpacing = 6.dp,
        detailsSpacing = 6.dp,
        transition = transition,
        icon = { s ->
            if (icon != null) icon(s) else LensTraceStatusIcon(s)
        },
        titleContent = { text, shimmering ->
            Text(
                text = text,
                style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
                color =
                    if (status == TraceStatus.Error) Lens.colors.destructive
                    else Lens.colors.mutedForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).shimmer(enabled = shimmering),
            )
        },
        descriptionContent = { desc ->
            Text(
                text = desc,
                style = Lens.typography.subheadline,
                color = Lens.colors.mutedForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        chevron = { expanded -> LensTraceChevron(expanded) },
        details =
            if (details != null) {
                {
                    Box(
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(start = 7.dp)
                                .drawBehind {
                                    val railW = 2.dp.toPx()
                                    val x = if (isRtl) width - railW else 0f
                                    drawRect(
                                        color = Lens.colors.border,
                                        left = x,
                                        top = 0f,
                                        right = x + railW,
                                        bottom = height,
                                    )
                                }
                                .padding(start = 12.dp, bottom = 2.dp)
                    ) {
                        LocalContentColor(derived { Lens.colors.mutedForeground }) {
                            details()
                        }
                    }
                }
            } else {
                null
            },
    )
}

/**
 * Lens-styled reasoning / thinking disclosure built on core's [ReasoningBlockBase] (`CHAT-V1.md` §3).
 *
 * Displays shimmering `"Thinking"` with a spinning [ActivityIndicator] and no chevron until
 * reasoning tokens arrive, auto-opens to stream muted reasoning text inside a rounded
 * hairline-bordered Zinc surface card, then updates to `"Thought for Ns"` with a check icon and
 * auto-closes when answering starts unless the user tapped the row manually.
 */
@Ui
public fun ReasoningBlock(
    reasoning: String,
    isStreaming: Boolean,
    @Once modifier: Modifier = Modifier,
    durationSeconds: Int? = null,
    isError: Boolean = false,
    @Once state: TraceState = TraceState(),
    @Once interaction: Interaction = Interaction(),
    @Once transition: VisibilityTransition = VisibilityTransition.ExpandVertically,
    @Once runningTitle: String = "Thinking",
    @Once completedTitle: String = "Thought",
    @Once clock: () -> Long = System::currentTimeMillis,
) {
    ReasoningBlockBase(
        reasoning = reasoning,
        isStreaming = isStreaming,
        modifier = modifier,
        durationSeconds = durationSeconds,
        isError = isError,
        state = state,
        triggerStyle = TraceTriggerStyle,
        interaction = interaction,
        headerSpacing = 6.dp,
        detailsSpacing = 6.dp,
        transition = transition,
        runningTitle = runningTitle,
        completedTitle = completedTitle,
        clock = clock,
        icon = { s -> LensTraceStatusIcon(s) },
        titleContent = { text, shimmering ->
            Text(
                text = text,
                style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
                color =
                    if (!isStreaming && isError) Lens.colors.destructive
                    else Lens.colors.mutedForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).shimmer(enabled = shimmering),
            )
        },
        chevron = { expanded -> LensTraceChevron(expanded) },
        content = { text ->
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(Lens.colors.secondaryBackground, ToolDetailShape)
                        .border(1.dp, Lens.colors.border, ToolDetailShape)
                        .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(
                    text = text,
                    style = Lens.typography.footnote,
                    color = Lens.colors.mutedForeground,
                )
            }
        },
    )
}

/**
 * Lens-styled tool-call trace row built on core's [ToolCallRowBase] (`CHAT-V1.md` §3).
 *
 * Shows the tool name (shimmering with a spinner while [TraceStatus.Running]), optional concise
 * [description], and a collapsible hairline-bordered Zinc detail block formatting [arguments] and
 * [result] in monospace typography.
 */
@Ui
public fun ToolCallRow(
    toolName: String,
    status: TraceStatus,
    @Once modifier: Modifier = Modifier,
    description: String? = null,
    arguments: String? = null,
    result: String? = null,
    @Once state: TraceState = TraceState(),
    @Once interaction: Interaction = Interaction(),
    @Once transition: VisibilityTransition = VisibilityTransition.ExpandVertically,
    @Once icon: (@Ui (status: TraceStatus) -> Unit)? = null,
) {
    ToolCallRowBase(
        toolName = toolName,
        status = status,
        modifier = modifier,
        description = description,
        arguments = arguments,
        result = result,
        state = state,
        triggerStyle = TraceTriggerStyle,
        interaction = interaction,
        headerSpacing = 6.dp,
        detailsSpacing = 6.dp,
        transition = transition,
        icon = { s ->
            if (icon != null) icon(s) else LensTraceStatusIcon(s)
        },
        titleContent = { text, shimmering ->
            Text(
                text = text,
                style = Lens.typography.subheadline.copy(fontWeight = FontWeight.Medium),
                color =
                    if (status == TraceStatus.Error) Lens.colors.destructive
                    else Lens.colors.mutedForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).shimmer(enabled = shimmering),
            )
        },
        descriptionContent = { desc ->
            Text(
                text = desc,
                style = Lens.typography.subheadline,
                color = Lens.colors.mutedForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        chevron = { expanded -> LensTraceChevron(expanded) },
        details = { args, res ->
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(Lens.colors.secondaryBackground, ToolDetailShape)
                        .border(1.dp, Lens.colors.border, ToolDetailShape)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!args.isNullOrEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = "Arguments",
                            style =
                                Lens.typography.caption2.copy(fontWeight = FontWeight.SemiBold),
                            color = Lens.colors.mutedForeground,
                        )
                        Text(
                            text =
                                buildAnnotatedText {
                                    withStyle(SpanStyle(monospace = true)) {
                                        append(args.orEmpty())
                                    }
                                },
                            style = Lens.typography.caption1,
                            color = Lens.colors.mutedForeground,
                        )
                    }
                }
                if (!res.isNullOrEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = if (status == TraceStatus.Error) "Error" else "Result",
                            style =
                                Lens.typography.caption2.copy(fontWeight = FontWeight.SemiBold),
                            color =
                                if (status == TraceStatus.Error) Lens.colors.destructive
                                else Lens.colors.mutedForeground,
                        )
                        Text(
                            text =
                                buildAnnotatedText {
                                    withStyle(SpanStyle(monospace = true)) {
                                        append(res.orEmpty())
                                    }
                                },
                            style = Lens.typography.caption1,
                            color =
                                if (status == TraceStatus.Error) Lens.colors.destructive
                                else Lens.colors.foreground,
                        )
                    }
                }
            }
        },
    )
}
