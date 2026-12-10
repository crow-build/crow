package crow.agent.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.style.Interaction
import crow.style.Style
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.Dp
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.VisibilityTransition
import crow.ui.dp
import crow.ui.fillMaxWidth

/**
 * Unstyled tool-call trace row built on [TraceRowBase] (modeled after shadcn AI Elements `Tool`).
 *
 * Displays [toolName] (shimmering while [status] is [TraceStatus.Running]), an optional
 * [description] (for example queue position, target summary, or elapsed time), and a collapsible
 * detail section revealing [arguments] and [result] once either is non-empty.
 *
 * @param toolName Live tool display name or identifier (for example `"search"`, `"Generating image"`).
 * @param status Live [TraceStatus] (`Running`, `Completed`, or `Error`).
 * @param modifier Outer layout modifier (`@Once`).
 * @param description Optional live short summary rendered beside [toolName].
 * @param arguments Optional live serialized tool input / arguments shown when expanded.
 * @param result Optional live tool output or error payload shown when expanded.
 * @param state Reactive [TraceState] controlling expansion and user-override memory (`@Once`).
 * @param triggerStyle Optional [Style] applied to the header row (`@Once`).
 * @param interaction Interaction state shared with [triggerStyle] (`@Once`).
 * @param headerSpacing Horizontal gap between header slots (`@Once`).
 * @param detailsSpacing Vertical gap between header and expanded detail block (`@Once`).
 * @param transition Enter/exit animation for the expanded detail block (`@Once`).
 * @param icon Optional leading status icon slot (`@Once`).
 * @param titleContent Optional custom title slot receiving live `(title, shimmering)` (`@Once`).
 * @param descriptionContent Optional custom description slot (`@Once`).
 * @param chevron Optional trailing chevron slot shown once details exist (`@Once`).
 * @param details Optional custom detail slot receiving live `(arguments, result)` (`@Once`). When
 *   omitted, renders unstyled [Text] blocks for non-empty [arguments] and [result].
 */
@Ui
public fun ToolCallRowBase(
    toolName: String,
    status: TraceStatus,
    @Once modifier: Modifier = Modifier,
    description: String? = null,
    arguments: String? = null,
    result: String? = null,
    @Once state: TraceState = TraceState(),
    @Once triggerStyle: Style = Style.None,
    @Once interaction: Interaction = Interaction(),
    @Once headerSpacing: Dp = 6.dp,
    @Once detailsSpacing: Dp = 6.dp,
    @Once transition: VisibilityTransition = VisibilityTransition.ExpandVertically,
    @Once icon: (@Ui (status: TraceStatus) -> Unit)? = null,
    @Once titleContent: (@Ui (title: String, shimmering: Boolean) -> Unit)? = null,
    @Once descriptionContent: (@Ui (description: String) -> Unit)? = null,
    @Once chevron: (@Ui (expanded: Boolean) -> Unit)? = null,
    @Once details: (@Ui (arguments: String?, result: String?) -> Unit)? = null,
) {
    val hasAnyDetails by { !arguments.isNullOrEmpty() || !result.isNullOrEmpty() }

    TraceRowBase(
        title = toolName,
        status = status,
        modifier = modifier,
        description = description,
        hasDetails = hasAnyDetails,
        state = state,
        triggerStyle = triggerStyle,
        interaction = interaction,
        headerSpacing = headerSpacing,
        detailsSpacing = detailsSpacing,
        transition = transition,
        icon = icon,
        titleContent = titleContent,
        descriptionContent = descriptionContent,
        chevron = chevron,
        details = {
            if (details != null) {
                details(arguments, result)
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (!arguments.isNullOrEmpty()) {
                        Text(text = arguments.orEmpty())
                    }
                    if (!result.isNullOrEmpty()) {
                        Text(text = result.orEmpty())
                    }
                }
            }
        },
    )
}
