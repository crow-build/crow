package crow.agent.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Lane
import crow.signals.derived
import crow.signals.externalSignal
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
import crow.ui.LocalTextStyle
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

/** Execution lifecycle of a single agent trace step (reasoning, tool call, image generation). */
public enum class TraceStatus {
    /** Step is actively running; titles shimmer and a progress indicator is shown. */
    Running,

    /** Step finished successfully. */
    Completed,

    /** Step finished with an error or refusal. */
    Error,
}

/** Spoken TalkBack label for [this] trace status. */
public fun TraceStatus.defaultAccessibilityLabel(): String =
    when (this) {
        TraceStatus.Running -> "Running"
        TraceStatus.Completed -> "Completed"
        TraceStatus.Error -> "Error"
    }

/**
 * Reactive disclosure state for [TraceRowBase], [ReasoningBlockBase], [ToolCallRowBase], and
 * [TaskCardBase].
 *
 * Tracks both [isExpanded] and [isUserOverridden] on the immediate signal lane so manual taps
 * always override automatic open/close transitions (`CHAT-V1.md` §3): once a person calls
 * [expand], [collapse], or [toggle], subsequent [autoExpand] and [autoCollapse] calls become
 * no-ops until [resetUserOverride] is invoked.
 */
public class TraceState(initialExpanded: Boolean = false) {
    private val expandedSignal = externalSignal(initialExpanded, lane = Lane.Immediate)
    private val userOverriddenSignal = externalSignal(false, lane = Lane.Immediate)

    /** Whether the detail section is currently expanded. Tracked. */
    public val isExpanded: Boolean
        get() = expandedSignal.value

    /**
     * `true` once the user has manually toggled, expanded, or collapsed this trace.
     * While `true`, [autoExpand] and [autoCollapse] are ignored. Tracked.
     */
    public val isUserOverridden: Boolean
        get() = userOverriddenSignal.value

    /** Expands the trace as a user action, setting [isUserOverridden] to `true`. */
    public fun expand() {
        userOverriddenSignal.value = true
        expandedSignal.value = true
    }

    /** Collapses the trace as a user action, setting [isUserOverridden] to `true`. */
    public fun collapse() {
        userOverriddenSignal.value = true
        expandedSignal.value = false
    }

    /** Toggles expansion as a user action, setting [isUserOverridden] to `true`. */
    public fun toggle() {
        userOverriddenSignal.value = true
        expandedSignal.value = !expandedSignal.peek()
    }

    /**
     * Programmatically expands the trace (for example when reasoning tokens begin streaming).
     * Ignored when [isUserOverridden] is `true`.
     */
    public fun autoExpand() {
        if (!userOverriddenSignal.peek()) {
            expandedSignal.value = true
        }
    }

    /**
     * Programmatically collapses the trace (for example when the final answer begins streaming).
     * Ignored when [isUserOverridden] is `true`.
     */
    public fun autoCollapse() {
        if (!userOverriddenSignal.peek()) {
            expandedSignal.value = false
        }
    }

    /** Clears [isUserOverridden] so future automatic open/close transitions apply again. */
    public fun resetUserOverride() {
        userOverriddenSignal.value = false
    }
}

/**
 * Unstyled shared trace row behavior for reasoning blocks, tool calls, and image generation steps
 * (`CHAT-V1.md` §3).
 *
 * Lays out a single header row (`icon`, `title`, optional `description`, and trailing `chevron`
 * once [hasDetails] is `true`) above an optional collapsible [details] region animated via
 * [AnimatedVisibility]. While [status] is [TraceStatus.Running], the default title applies
 * [Modifier.shimmer] (which automatically stops when [status] leaves [TraceStatus.Running] or when
 * reduced motion / zero animator duration scale is active).
 *
 * Non-expandable headers (before [hasDetails] becomes `true` or when [details] is `null`) do not
 * advertise click or expand actions to TalkBack. Once [hasDetails] becomes `true`, the header
 * gains a 48 dp minimum touch target, click disclosure, and TalkBack `expanded` / `expand` /
 * `collapse` semantics. Title and description text are constrained with `weight(1f, fill = false)`
 * so long labels never push the trailing chevron off-screen.
 *
 * @param title Live trace title (for example `"Thinking"`, `"Thought for 12s"`, `"search"`).
 * @param status Live [TraceStatus] controlling shimmer and icon state.
 * @param modifier Outer layout modifier (`@Once`).
 * @param description Optional live secondary text beside [title] (e.g. queue position or elapsed time).
 * @param hasDetails Live flag controlling whether [chevron] is visible and [details] can open.
 * @param state Reactive [TraceState] controlling expansion and user-override memory (`@Once`).
 * @param triggerStyle Optional [Style] applied to the header trigger row (`@Once`).
 * @param interaction Interaction state shared with [triggerStyle] (`@Once`).
 * @param headerSpacing Horizontal gap between header slots (`@Once`).
 * @param detailsSpacing Vertical gap between header and expanded [details] (`@Once`).
 * @param transition Enter/exit animation for [details] (`@Once`).
 * @param icon Optional leading status icon slot (`@Once`).
 * @param titleContent Optional custom title slot receiving live `(title, shimmering)` (`@Once`).
 *   When omitted, renders [Text] with `Modifier.shimmer(enabled = shimmering)`.
 * @param descriptionContent Optional custom description slot receiving live non-null description (`@Once`).
 * @param chevron Optional trailing chevron slot rendered only when [details] is non-null and [hasDetails] is `true` (`@Once`).
 * @param details Optional collapsible detail body (`@Once`).
 */
@Ui
public fun TraceRowBase(
    title: String,
    status: TraceStatus,
    @Once modifier: Modifier = Modifier,
    description: String? = null,
    hasDetails: Boolean = false,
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
    @Once details: (@Ui () -> Unit)? = null,
) {
    val shimmering by { status == TraceStatus.Running }
    val canExpand by { details != null && hasDetails }

    val styleContentColor = triggerStyle.contentColor(interaction)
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
    val textStyle = triggerStyle.textStyle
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
            .style(triggerStyle, interaction)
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
            .style(triggerStyle)
            .semantics {
                stateDescription { status.defaultAccessibilityLabel() }
            }

    Column(modifier = modifier.fillMaxWidth()) {
        LocalContentColor(contentColor) {
            @Ui
            fun headerBody(showChevron: Boolean) {
                if (icon != null) {
                    icon(status)
                }
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    horizontalArrangement = Arrangement.spacedBy(headerSpacing),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (titleContent != null) {
                        titleContent(title, shimmering)
                    } else {
                        Text(
                            text = title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false).shimmer(enabled = shimmering),
                        )
                    }
                    if (!description.isNullOrEmpty()) {
                        val desc by { description.orEmpty() }
                        if (descriptionContent != null) {
                            descriptionContent(desc)
                        } else {
                            Text(
                                text = desc,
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

            @Ui
            fun headerRow() {
                if (canExpand) {
                    Row(
                        modifier = expandableHeaderModifier,
                        horizontalArrangement = Arrangement.spacedBy(headerSpacing),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        headerBody(showChevron = true)
                    }
                } else {
                    Row(
                        modifier = staticHeaderModifier,
                        horizontalArrangement = Arrangement.spacedBy(headerSpacing),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        headerBody(showChevron = false)
                    }
                }
            }
            if (textStyle != null) {
                LocalTextStyle(textStyle) { headerRow() }
            } else {
                headerRow()
            }
        }
        if (details != null) {
            AnimatedVisibility(visible = canExpand && state.isExpanded, transition = transition) {
                if (detailsSpacing.value > 0f) {
                    Box(Modifier.fillMaxWidth().padding(top = detailsSpacing)) { details() }
                } else {
                    details()
                }
            }
        }
    }
}
