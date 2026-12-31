package crow.agent.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.renderEffect
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.style.Style
import crow.ui.Dp
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.VisibilityTransition
import crow.ui.dp

/**
 * Formats the reasoning trace row title (`CHAT-V1.md` §3):
 * - While [isStreaming] is `true`: returns [runningTitle] (`"Thinking"`).
 * - Once finished after a second or more: returns `"Thought for 12s"`, or `"Thought for 2m 5s"`.
 * - Once finished sooner, or without a measured duration: returns [completedTitle] (`"Thought"`).
 */
public fun formatReasoningTitle(
    isStreaming: Boolean,
    durationSeconds: Int? = null,
    runningTitle: String = "Thinking",
    completedTitle: String = "Thought",
): String =
    when {
        isStreaming -> runningTitle
        durationSeconds == null || durationSeconds < 1 -> completedTitle
        durationSeconds < 60 -> "Thought for ${durationSeconds}s"
        durationSeconds % 60 == 0 -> "Thought for ${durationSeconds / 60}m"
        else -> "Thought for ${durationSeconds / 60}m ${durationSeconds % 60}s"
    }

/**
 * Unstyled reasoning / thinking disclosure built on [TraceRowBase] (`CHAT-V1.md` §3).
 *
 * Implements the exact shadcn AI Elements reasoning lifecycle:
 * 1. Before any [reasoning] text arrives while [isStreaming] is `true`, displays [runningTitle]
 *    (`"Thinking"`) with shimmering glyphs and no chevron.
 * 2. Once [reasoning] text arrives while [isStreaming] is `true`, automatically expands to stream
 *    the reasoning text and reveals the disclosure chevron.
 * 3. When [isStreaming] becomes `false` (the answer begins or the turn ends), updates the title to
 *    `"Thought for Ns"` (using explicit [durationSeconds] or elapsed wall-clock seconds measured
 *    via [clock]) and automatically collapses.
 * 4. Once the person manually taps the row (`[TraceState.toggle]` / `expand` / `collapse`), their
 *    choice wins over subsequent automatic open and close transitions.
 *
 * @param reasoning Live accumulated reasoning text.
 * @param isStreaming Live flag indicating whether reasoning is currently streaming.
 * @param modifier Outer layout modifier (`@Once`).
 * @param durationSeconds Optional explicit measured reasoning duration in seconds (live). When
 *   `null`, duration is measured automatically via [clock] if the block transitioned out of
 *   [isStreaming].
 * @param isError Live flag marking the trace row as [TraceStatus.Error] once not streaming.
 * @param state Reactive [TraceState] controlling expansion and user-override memory (`@Once`).
 * @param triggerStyle Optional [Style] applied to the header row (`@Once`).
 * @param interaction Interaction state shared with [triggerStyle] (`@Once`).
 * @param headerSpacing Horizontal gap between header slots (`@Once`).
 * @param detailsSpacing Vertical gap between header and reasoning content (`@Once`).
 * @param transition Enter/exit animation for the reasoning body (`@Once`).
 * @param runningTitle Label shown while [isStreaming] is `true` (`@Once`).
 * @param completedTitle Fallback label shown when finished without a measured duration (`@Once`).
 * @param clock Monotonic/epoch clock in milliseconds used for automatic duration measurement (`@Once`).
 * @param icon Optional leading status icon slot (`@Once`).
 * @param titleContent Optional custom title slot receiving live `(title, shimmering)` (`@Once`).
 * @param chevron Optional trailing chevron slot shown once [reasoning] is non-empty (`@Once`).
 * @param content Body slot rendering the live [reasoning] text when expanded.
 */
@Ui
public fun ReasoningBlockBase(
    reasoning: String,
    isStreaming: Boolean,
    @Once modifier: Modifier = Modifier,
    durationSeconds: Int? = null,
    isError: Boolean = false,
    @Once state: TraceState = TraceState(),
    @Once triggerStyle: Style = Style.None,
    @Once interaction: Interaction = Interaction(),
    @Once headerSpacing: Dp = 6.dp,
    @Once detailsSpacing: Dp = 6.dp,
    @Once transition: VisibilityTransition = VisibilityTransition.ExpandVertically,
    @Once runningTitle: String = "Thinking",
    @Once completedTitle: String = "Thought",
    @Once clock: () -> Long = System::currentTimeMillis,
    @Once icon: (@Ui (status: TraceStatus) -> Unit)? = null,
    @Once titleContent: (@Ui (title: String, shimmering: Boolean) -> Unit)? = null,
    @Once chevron: (@Ui (expanded: Boolean) -> Unit)? = null,
    content: @Ui (reasoning: String) -> Unit = { text -> Text(text) },
) {
    val hasText by { reasoning.isNotEmpty() }
    val status by {
        when {
            isStreaming -> TraceStatus.Running
            isError -> TraceStatus.Error
            else -> TraceStatus.Completed
        }
    }

    val measuredDuration = signal<Int?>(null)
    var startedAtMs: Long? = if (untrack { isStreaming }) clock() else null

    renderEffect({ isStreaming }) { streaming, prev ->
        if (streaming) {
            if (startedAtMs == null || prev == false) {
                startedAtMs = clock()
            }
            if (prev == false) {
                measuredDuration.value = null
            }
        } else if (prev == true) {
            val started = startedAtMs
            startedAtMs = null
            if (started != null) {
                measuredDuration.value = ((clock() - started) / 1000L).toInt().coerceAtLeast(0)
            }
        }
    }

    // Auto-open when reasoning text arrives while streaming; auto-close when streaming ends,
    // unless the user has manually toggled the row.
    renderEffect({ (if (isStreaming) 2 else 0) or (if (hasText) 1 else 0) }) { packed, prev ->
        val streamingNow = (packed and 2) != 0
        val hasTextNow = (packed and 1) != 0
        val wasStreaming = prev != null && (prev and 2) != 0
        if (streamingNow && hasTextNow) {
            state.autoExpand()
        } else if (!streamingNow && wasStreaming) {
            state.autoCollapse()
        }
    }

    val effectiveDuration by { durationSeconds ?: measuredDuration.value }
    val title by {
        formatReasoningTitle(
            isStreaming = isStreaming,
            durationSeconds = effectiveDuration,
            runningTitle = runningTitle,
            completedTitle = completedTitle,
        )
    }

    TraceRowBase(
        title = title,
        status = status,
        modifier = modifier,
        hasDetails = hasText,
        state = state,
        triggerStyle = triggerStyle,
        interaction = interaction,
        headerSpacing = headerSpacing,
        detailsSpacing = detailsSpacing,
        transition = transition,
        icon = icon,
        titleContent = titleContent,
        chevron = chevron,
        details = { content(reasoning) },
    )
}
