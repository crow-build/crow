package crow.guide

import crow.router.Route
import crow.router.Router
import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.onBack
import crow.signals.derived
import crow.signals.getValue
import crow.signals.isTransitionPending
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Arrangement
import crow.ui.BalloonArrow
import crow.ui.BalloonBase
import crow.ui.BalloonScope
import crow.ui.BalloonState
import crow.ui.Box
import crow.ui.Column
import crow.ui.Dp
import crow.ui.FocusPolicy
import crow.ui.FontWeight
import crow.ui.Modifier
import crow.ui.Overlay
import crow.ui.OverlayPlacement
import crow.ui.OverlayProperties
import crow.ui.OverlayTier
import crow.ui.PopupAlignment
import crow.ui.PopupSide
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SpotlightScrim
import crow.ui.SpotlightShape
import crow.ui.SpotlightTarget
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.UiThread
import crow.ui.anchor
import crow.ui.background
import crow.ui.balloonBackground
import crow.ui.clickable
import crow.ui.dp
import crow.ui.padding
import crow.ui.widthIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How pointer input interacts with the highlighted target during a [TourStep] (GUIDES.md §8). */
public enum class TourInteraction {
    /**
     * Modal scrim blocks all interaction outside the tour card; user advances via tour controls.
     */
    Block,

    /** Tapping the highlighted target cutout advances the tour to the next step. */
    AdvanceOnTarget,

    /**
     * Taps outside the cutout are blocked, while taps inside the cutout reach the live target
     * below.
     */
    PassThrough,
}

/**
 * Reason a [TourStep] was automatically skipped so the user is never stranded (GUIDES.md §7 & §8).
 */
public enum class StepSkipReason {
    /** The target anchor did not mount within [TourStep.targetTimeoutMs] after loading settled. */
    TargetMissingTimeout,

    /** The step specifies a `route`, but no [Router] was supplied to the [TourController]. */
    RouteUnavailable,

    /** The step's `prepare` coroutine threw an exception. */
    PrepareFailed,
}

/**
 * Declarative definition of one step in a [Tour] (GUIDES.md §4 & §8).
 *
 * @param id Unique key matching a node tagged with [Modifier.tourTarget].
 * @param title Short heading announced by TalkBack and shown on the step card.
 * @param body Supporting explanation for this step.
 * @param shape Cutout geometry drawn by [SpotlightScrim] (morphs smoothly between steps).
 * @param padding Extra space around the target bounds in the spotlight cutout.
 * @param cornerRadius Corner radius used when `shape` is [SpotlightShape.RoundedRect].
 * @param side Preferred balloon placement side relative to the target anchor.
 * @param alignment Alignment of the balloon along the target's edge.
 * @param interaction Pointer interaction policy for the highlighted target.
 * @param route Optional [Route] to navigate to before awaiting the target (cross-route tours).
 * @param prepare Optional suspending setup hook (for example, scrolling a `LazyColumn` to the
 *   target's index or preloading data) executed before awaiting target attachment.
 * @param targetTimeoutMs Maximum milliseconds to wait for the target anchor after route/transition
 *   loading has settled before skipping the step with [StepSkipReason.TargetMissingTimeout].
 */
public class TourStep(
    public val id: Any,
    public val title: String,
    public val body: String = "",
    public val shape: SpotlightShape = SpotlightShape.RoundedRect,
    public val padding: Dp = 8.dp,
    public val cornerRadius: Dp = 14.dp,
    public val side: PopupSide = PopupSide.Below,
    public val alignment: PopupAlignment = PopupAlignment.Center,
    public val interaction: TourInteraction = TourInteraction.Block,
    public val route: Route? = null,
    public val prepare: (suspend () -> Unit)? = null,
    public val targetTimeoutMs: Long = 3_000L,
)

/**
 * Ordered sequence of [TourStep]s forming a guided coach-mark tour (GUIDES.md §4 & §8).
 *
 * @param id Stable persisted identifier used by [TipCenter] to remember completion and resume step.
 * @param steps Ordered list of steps (must not be empty).
 * @param rules Optional eligibility rules evaluated by [TourController.startIfNeeded].
 */
public class Tour(
    public val id: String,
    public val steps: List<TourStep>,
    public val rules: List<TipRule> = emptyList(),
) {
    init {
        require(id.isNotBlank()) { "Tour id must not be blank" }
        require(steps.isNotEmpty()) { "Tour '$id' must declare at least one step" }
    }
}

/** DSL builder for constructing a [Tour]. */
public class TourBuilder internal constructor() {
    private val steps = ArrayList<TourStep>()

    /** Appends a [TourStep] to this tour. */
    public fun step(
        id: Any,
        title: String,
        body: String = "",
        shape: SpotlightShape = SpotlightShape.RoundedRect,
        padding: Dp = 8.dp,
        cornerRadius: Dp = 14.dp,
        side: PopupSide = PopupSide.Below,
        alignment: PopupAlignment = PopupAlignment.Center,
        interaction: TourInteraction = TourInteraction.Block,
        route: Route? = null,
        prepare: (suspend () -> Unit)? = null,
        targetTimeoutMs: Long = 3_000L,
    ) {
        steps +=
            TourStep(
                id = id,
                title = title,
                body = body,
                shape = shape,
                padding = padding,
                cornerRadius = cornerRadius,
                side = side,
                alignment = alignment,
                interaction = interaction,
                route = route,
                prepare = prepare,
                targetTimeoutMs = targetTimeoutMs,
            )
    }

    internal fun build(id: String, rules: List<TipRule>): Tour = Tour(id, steps.toList(), rules)
}

/** Builds a [Tour] with [TourBuilder]. */
public fun tour(
    id: String,
    rules: List<TipRule> = emptyList(),
    block: TourBuilder.() -> Unit,
): Tour = TourBuilder().apply(block).build(id, rules)

/**
 * Runtime state and orchestration controller for a [Tour] (GUIDES.md §4 & §8).
 *
 * Manages step progression, target anchor registration ([Modifier.tourTarget]), cross-route
 * navigation via `router`, suspending `prepare` hooks, loading-aware target waits (pausing the
 * timeout while `isRouteLoading` or `isTransitionPending` is `true`), bring-into-view scrolling,
 * persistence via `tipCenter`, and analytics callbacks.
 *
 * **Threading:** Confined to the UI/graph thread.
 *
 * @param tour The [Tour] specification to run.
 * @param tipCenter Persistence and rule coordinator (defaults to a local in-memory [TipCenter]).
 * @param router Optional [Router] used to navigate when a [TourStep] declares a `route`.
 * @param isRouteLoading Optional reactive/polled check returning `true` while the destination route
 *   is still loading, pausing target timeout countdowns so slow networks never skip steps.
 * @param dispatcher Coroutine dispatcher for `prepare` and target-await loops (defaults to the
 *   Android main looper dispatcher; pass an unconfined or test dispatcher in JVM/Robolectric
 *   tests).
 * @param pollIntervalMs Polling interval while awaiting target mount or loading settlement.
 * @param onStep Analytics callback invoked when a step becomes active and ready.
 * @param onStepSkipped Analytics callback invoked whenever a step is automatically skipped.
 * @param onFinish Analytics callback invoked when the tour completes normally.
 * @param onSkip Analytics callback invoked when the user skips or backs out of the tour.
 */
public class TourController(
    public val tour: Tour,
    private val tipCenter: TipCenter = TipCenter(),
    private val router: Router? = null,
    private val isRouteLoading: () -> Boolean = { false },
    dispatcher: CoroutineDispatcher = UiThread.dispatcher,
    private val pollIntervalMs: Long = 16L,
    public var onStep: ((step: TourStep, index: Int) -> Unit)? = null,
    public var onStepSkipped: ((step: TourStep, index: Int, reason: StepSkipReason) -> Unit)? =
        null,
    public var onFinish: (() -> Unit)? = null,
    public var onSkip: ((atIndex: Int) -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var stepJob: Job? = null

    private val anchors = LinkedHashMap<Any, AnchorRef>()
    private val runningSignal = signal(false)
    private val stepIndexSignal = signal(-1)
    private val activeAnchorSignal = signal<AnchorRef?>(null)
    private val stepReadySignal = signal(false)

    /** Reactive flag: `true` while the tour is active. */
    public val isRunning: Boolean
        get() = runningSignal.value

    /** Reactive zero-based index of the current step, or `-1` when not running. */
    public val currentStepIndex: Int
        get() = stepIndexSignal.value

    /** Reactive current [TourStep], or `null` when not running. */
    public val currentStep: TourStep?
        get() {
            val idx = stepIndexSignal.value
            return tour.steps.getOrNull(idx)
        }

    /** Reactive `true` once the current step's route, `prepare`, and target anchor are ready. */
    public val isStepReady: Boolean
        get() = stepReadySignal.value

    /** Reactive active [AnchorRef] for the current step (when ready and attached). */
    public val currentAnchor: AnchorRef?
        get() = activeAnchorSignal.value

    /** Reactive `true` if there is a previous step before the current one. */
    public val hasPrevious: Boolean
        get() = stepIndexSignal.value > 0

    /** Reactive `true` if there is another step after the current one. */
    public val hasNext: Boolean
        get() = stepIndexSignal.value in 0 until tour.steps.lastIndex

    /** Reactive completion fraction in `0f..1f` (`(index + 1) / totalSteps` while running). */
    public val progressFraction: Float
        get() {
            val idx = stepIndexSignal.value
            return if (idx < 0) 0f else (idx + 1).toFloat() / tour.steps.size.toFloat()
        }

    /** Returns the [AnchorRef] registered for [stepId], creating one lazily if needed. */
    public fun anchorFor(stepId: Any): AnchorRef = anchors.getOrPut(stepId) { AnchorRef() }

    /**
     * Starts the tour from [fromStep] (clamped into `0..steps.lastIndex`), cancelling any prior
     * in-flight step preparation.
     */
    public fun start(fromStep: Int = 0) {
        val clamped = fromStep.coerceIn(0, tour.steps.lastIndex)
        runningSignal.value = true
        activateStep(clamped)
    }

    /**
     * Starts the tour only if it has not been completed or skipped in [TipCenter] and all of
     * [Tour.rules] pass. Returns `true` if the tour started.
     */
    public fun startIfNeeded(): Boolean {
        if (!untrack { tipCenter.isTourEligible(tour) }) return false
        val rec = untrack { tipCenter.tourRecord(tour.id) }
        start(rec.lastStepIndex.coerceIn(0, tour.steps.lastIndex))
        return true
    }

    /**
     * Resumes an incomplete tour from its persisted `lastStepIndex` after process death. Returns
     * `true` if the tour resumed, or `false` if already completed or skipped.
     */
    public fun resume(): Boolean {
        val rec = untrack { tipCenter.tourRecord(tour.id) }
        if (rec.completed || rec.skipped) return false
        start(rec.lastStepIndex.coerceIn(0, tour.steps.lastIndex))
        return true
    }

    /** Advances to the next step, or finishes the tour when already on the last step. */
    public fun next() {
        if (!runningSignal.peek()) return
        val nextIndex = stepIndexSignal.peek() + 1
        if (nextIndex >= tour.steps.size) {
            finish()
        } else {
            activateStep(nextIndex)
        }
    }

    /** Moves back to the previous step, or skips/ends the tour if currently on step 0. */
    public fun previous() {
        if (!runningSignal.peek()) return
        val prevIndex = stepIndexSignal.peek() - 1
        if (prevIndex < 0) {
            skip()
        } else {
            activateStep(prevIndex)
        }
    }

    /** Ends the tour early, persisting `skipped = true` and invoking [onSkip]. */
    public fun skip() {
        if (!runningSignal.peek()) return
        val at = stepIndexSignal.peek().coerceAtLeast(0)
        stopInternal()
        tipCenter.updateTourRecord(tour.id) { it.copy(skipped = true, lastStepIndex = at) }
        onSkip?.invoke(at)
    }

    /** Completes the tour, persisting `completed = true` and invoking [onFinish]. */
    public fun finish() {
        if (!runningSignal.peek()) return
        stopInternal()
        tipCenter.updateTourRecord(tour.id) {
            it.copy(completed = true, lastStepIndex = tour.steps.lastIndex)
        }
        onFinish?.invoke()
    }

    /** Stops any active step coroutine and cleans up the controller's scope. */
    public fun dispose() {
        stopInternal()
        scope.cancel()
    }

    private fun stopInternal() {
        stepJob?.cancel()
        stepJob = null
        runningSignal.value = false
        stepIndexSignal.value = -1
        activeAnchorSignal.value = null
        stepReadySignal.value = false
    }

    private fun activateStep(index: Int) {
        stepJob?.cancel()
        val step = tour.steps[index]
        stepIndexSignal.value = index
        stepReadySignal.value = false
        activeAnchorSignal.value = null
        tipCenter.updateTourRecord(tour.id) { it.copy(lastStepIndex = index) }

        // Fast path: same route, no prepare hook, and anchor is already mounted — settle
        // synchronously
        // so headless tests and immediate tours show on the very first frame without coroutine
        // delay.
        val existingAnchor = anchorFor(step.id)
        if (step.route == null && step.prepare == null && untrack { existingAnchor.isAttached }) {
            existingAnchor.bringIntoView()
            activeAnchorSignal.value = existingAnchor
            stepReadySignal.value = true
            onStep?.invoke(step, index)
            return
        }

        stepJob = scope.launch {
            if (step.route != null) {
                val r = router
                if (r == null) {
                    skipMissingStep(step, index, StepSkipReason.RouteUnavailable)
                    return@launch
                }
                if (untrack { r.current } != step.route) {
                    r.navigate(step.route)
                }
            }
            if (step.prepare != null) {
                try {
                    step.prepare.invoke()
                } catch (_: Throwable) {
                    skipMissingStep(step, index, StepSkipReason.PrepareFailed)
                    return@launch
                }
            }
            // Flush any synchronous signal writes made by route navigation or prepare() so newly
            // mounted targets attach before we enter the polling loop.
            crow.signals.flush()

            val anchor = anchorFor(step.id)
            var waitedMs = 0L
            while (!untrack { anchor.isAttached }) {
                val loading = untrack { isRouteLoading() || isTransitionPending }
                if (!loading && waitedMs >= step.targetTimeoutMs) {
                    skipMissingStep(step, index, StepSkipReason.TargetMissingTimeout)
                    return@launch
                }
                delay(pollIntervalMs)
                if (!loading) waitedMs += pollIntervalMs
            }

            anchor.bringIntoView()
            activeAnchorSignal.value = anchor
            stepReadySignal.value = true
            onStep?.invoke(step, index)
        }
    }

    private fun skipMissingStep(step: TourStep, index: Int, reason: StepSkipReason) {
        onStepSkipped?.invoke(step, index, reason)
        if (index + 1 < tour.steps.size) {
            activateStep(index + 1)
        } else {
            finish()
        }
    }
}

/**
 * Registers this node as the spotlight and balloon target for [stepId] in [controller].
 *
 * Uses [Modifier.anchor] under the hood, detaching automatically when the node unmounts.
 */
public fun Modifier.tourTarget(controller: TourController, stepId: Any): Modifier =
    anchor(controller.anchorFor(stepId))

/**
 * Scope passed to a custom [TourHost] card renderer.
 *
 * @param step Current [TourStep].
 * @param index Zero-based step index.
 * @param totalSteps Total number of steps in the tour.
 * @param hasPrevious `true` if a previous step exists.
 * @param hasNext `true` if another step follows.
 * @param next Advances to the next step (or finishes on the last step).
 * @param previous Moves to the previous step (or skips on step 0).
 * @param skip Skips and exits the tour.
 */
public class TourCardScope
internal constructor(
    public val step: TourStep,
    public val index: Int,
    public val totalSteps: Int,
    public val hasPrevious: Boolean,
    public val hasNext: Boolean,
    public val next: () -> Unit,
    public val previous: () -> Unit,
    public val skip: () -> Unit,
)

/**
 * Hosts a running [TourController] inside the window's overlay stack using strict overlay tiers
 * (GUIDES.md §4 & §8):
 * - The [SpotlightScrim] mounts at [OverlayTier.SpotlightOrTour] (always above dialogs and sheets),
 *   morphing its cutout smoothly between steps and enforcing the step's [TourInteraction] policy
 *   (`Block`, `AdvanceOnTarget`, or `PassThrough`).
 * - The step balloon mounts at [OverlayTier.BalloonOrTooltip] (always above the spotlight scrim)
 *   via [BalloonBase], pointing its arrow at the highlighted target.
 * - System back navigates to the previous step (and ends the tour from step 0).
 * - TalkBack announces each step as a modal pane with its title and step counter.
 *
 * @param controller The [TourController] driving this tour (`@Once`).
 * @param scrimColor Dimmed scrim ARGB color around the spotlight cutout (`@Once`).
 * @param surface Design system modifier for the balloon container (`@Once`; defaults to a neutral
 *   dark card).
 * @param cardContent Optional custom card body renderer (`@Once`); defaults to a neutral card with
 *   title, body, step counter, and Previous / Skip / Next controls.
 */
@Ui
public fun TourHost(
    @Once controller: TourController,
    @Once scrimColor: Int = 0xB3000000.toInt(),
    @Once
    surface: (BalloonScope) -> Modifier = { Modifier.balloonBackground(it, 0xFF1C1C1E.toInt()) },
    @Once cardContent: (@Ui TourCardScope.() -> Unit)? = null,
) {
    val spotlightTarget = derived {
        val step = controller.currentStep ?: return@derived null
        val anchor = controller.currentAnchor ?: return@derived null
        SpotlightTarget(
            anchor = anchor,
            shape = step.shape,
            padding = step.padding,
            cornerRadius = step.cornerRadius,
        )
    }

    val isPassThrough = derived {
        controller.currentStep?.interaction == TourInteraction.PassThrough
    }

    val activeSteps = derived {
        if (controller.isRunning && controller.isStepReady) {
            val idx = controller.currentStepIndex
            val step = controller.currentStep
            val anchor = controller.currentAnchor
            if (step != null && anchor != null) listOf(ActiveTourStep(idx, step, anchor))
            else emptyList()
        } else {
            emptyList()
        }
    }

    Overlay(
        open = controller.isRunning,
        onDismissRequest = { controller.skip() },
        properties =
            OverlayProperties(
                modal = false,
                dismissOnBack = false,
                dismissOnOutsideTap = false,
                consumeOutsideTaps = false,
                dismissOnEscape = true,
                focusPolicy = FocusPolicy.None,
                paneTitle = "Guided tour",
                tier = OverlayTier.SpotlightOrTour,
            ),
        placement = OverlayPlacement.Window,
    ) {
        // Registered inside the SpotlightOrTour overlay layer so Back reaches the tour ahead of any
        // open Sheet or Dialog underneath.
        onBack(enabled = { controller.isRunning }) {
            controller.previous()
        }
        SpotlightScrim(
            target = spotlightTarget.value,
            color = scrimColor,
            passThroughCutout = isPassThrough.value,
            onTargetTap = {
                if (
                    untrack { controller.currentStep?.interaction } ==
                        TourInteraction.AdvanceOnTarget
                ) {
                    controller.next()
                }
            },
        )
    }

    For(activeSteps.value, key = { it.index }) { entry ->
        val balloonState = BalloonState(visible = true)
        val total = controller.tour.steps.size
        val cardScope =
            TourCardScope(
                step = entry.step,
                index = entry.index,
                totalSteps = total,
                hasPrevious = entry.index > 0,
                hasNext = entry.index < total - 1,
                next = { controller.next() },
                previous = { controller.previous() },
                skip = { controller.skip() },
            )
        BalloonBase(
            state = balloonState,
            anchor = entry.anchor,
            side = entry.step.side,
            alignment = entry.step.alignment,
            arrow = BalloonArrow(),
            cornerRadius = 14.dp,
            onDismissRequest = { controller.skip() },
            properties =
                OverlayProperties(
                    modal = false,
                    dismissOnBack = false,
                    dismissOnOutsideTap = false,
                    consumeOutsideTaps = false,
                    dismissOnEscape = true,
                    focusPolicy = FocusPolicy.None,
                    paneTitle = "${entry.step.title} (${entry.index + 1} of $total)",
                    tier = OverlayTier.BalloonOrTooltip,
                ),
            surface = surface,
            dismissWhenAnchorHidden = false,
        ) {
            if (cardContent != null) {
                cardScope.cardContent()
            } else {
                DefaultTourCard(cardScope)
            }
        }
    }
}

private class ActiveTourStep(
    val index: Int,
    val step: TourStep,
    val anchor: AnchorRef,
)

@Ui
private fun DefaultTourCard(@Once scope: TourCardScope) {
    Column(
        modifier = Modifier.widthIn(min = 200.dp, max = 300.dp).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = scope.step.title,
                style =
                    TextStyle(
                        fontSizeSp = 16f,
                        fontWeight = FontWeight.SemiBold,
                        color = 0xFFFFFFFF.toInt(),
                    ),
            )
            Text(
                text = "${scope.index + 1}/${scope.totalSteps}",
                style = TextStyle(fontSizeSp = 12f, color = 0xFFB0B0B8.toInt()),
            )
        }
        if (scope.step.body.isNotEmpty()) {
            Text(
                text = scope.step.body,
                style = TextStyle(fontSizeSp = 14f, color = 0xFFE5E5EA.toInt()),
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.clickable { scope.skip() }.padding(horizontal = 8.dp, vertical = 6.dp)) {
                Text("Skip", style = TextStyle(fontSizeSp = 13f, color = 0xFFB0B0B8.toInt()))
            }
            if (scope.hasPrevious) {
                Box(
                    Modifier.clickable { scope.previous() }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    Text("Back", style = TextStyle(fontSizeSp = 13f, color = 0xFFFFFFFF.toInt()))
                }
            }
            Box(
                Modifier.background(0xFFFFFFFF.toInt(), RoundedCornerShape(8.dp))
                    .clickable { scope.next() }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    text = if (scope.hasNext) "Next" else "Done",
                    style =
                        TextStyle(
                            fontSizeSp = 13f,
                            fontWeight = FontWeight.SemiBold,
                            color = 0xFF1C1C1E.toInt(),
                        ),
                )
            }
        }
    }
}
