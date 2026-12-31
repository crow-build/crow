package crow.ui

import android.view.KeyEvent
import crow.motion.Animatable
import crow.motion.Spring
import crow.motion.bindToOwner
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.isLiveProp
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Normalizes [value] into `[0f, 1f]` over [valueRange], returning `0f` for degenerate ranges or
 * `NaN`.
 */
internal fun sliderFraction(value: Float, valueRange: ClosedFloatingPointRange<Float>): Float {
    val span = valueRange.endInclusive - valueRange.start
    if (span <= 0f || value.isNaN()) return 0f
    return ((value - valueRange.start) / span).coerceIn(0f, 1f)
}

/**
 * Clamps [value] into [valueRange] and, when [steps] > 0, snaps it to the nearest discrete stop.
 *
 * [steps] is the number of intermediate stops strictly between `valueRange.start` and
 * `valueRange.endInclusive` (matching Compose's `Slider`), yielding `steps + 1` equal intervals.
 */
internal fun snapSliderValue(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
): Float {
    val clamped =
        if (value.isNaN()) valueRange.start
        else value.coerceIn(valueRange.start, valueRange.endInclusive)
    if (steps <= 0) return clamped
    val span = valueRange.endInclusive - valueRange.start
    if (span <= 0f) return valueRange.start
    val intervals = steps + 1
    val index =
        (((clamped - valueRange.start) / span) * intervals).roundToInt().coerceIn(0, intervals)
    return if (index == intervals) valueRange.endInclusive
    else valueRange.start + (span * index) / intervals
}

/**
 * Value delta for one discrete step when [steps] > 0, or 1/20 of [valueRange] for a continuous
 * slider (used for keyboard arrows and TalkBack swipe increments).
 */
internal fun sliderStepIncrement(
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
): Float {
    val span = valueRange.endInclusive - valueRange.start
    if (span <= 0f) return 0f
    return if (steps > 0) span / (steps + 1) else span / 20f
}

/**
 * Semantic step size reported in `rangeSemantics`: the exact discrete interval when [steps] > 0, or
 * `0f` for a continuous slider so consumers know arbitrary values are valid without snapping.
 */
internal fun sliderSemanticStep(
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
): Float {
    if (steps <= 0) return 0f
    val span = valueRange.endInclusive - valueRange.start
    return if (span <= 0f) 0f else span / (steps + 1)
}

/**
 * What a slider shows on the way to its value: a jump (a touch on the track, the next stop, a change
 * from the app) glides there on [spring], while a finger or a flick is followed exactly. The value
 * itself is never late, only the picture of it.
 */
private class SliderGlide(private val spring: Spring, private val fraction: () -> Float) {
    /** How far the picture still is from the value. */
    private val behind = Animatable(0f, threshold = 0.0004f).bindToOwner()

    /** Set while the value moves in steps too small to see, so nothing has to be smoothed. */
    var follows = false

    init {
        renderEffect(fraction) { next, last ->
            if (last != null && !follows && next != last) {
                behind.snapTo(behind.peek() + last - next, behind.velocity)
                behind.animateTo(0f, spring)
            }
        }
    }

    val shown: Float
        get() = (fraction() + behind.value).coerceIn(0f, 1f)
}

/** How long a flick carries a slider's value on, in seconds of its speed at release. */
private const val FlickSeconds = 0.11f

/** Slower than this (dp/s) at release, the value stays where the finger left it. */
private const val FlickSpeed = 250f

/**
 * Headless horizontal slider (RFC §13.1): maps pointer drags across its width to [valueRange]
 * (snapping to [steps] intermediate stops when `steps > 0`), positions [thumb] in the layer phase
 * via [Modifier.offset] so dragging causes zero re-measures, and exposes [value] as an adjustable
 * accessibility range via [Modifier.rangeSemantics].
 *
 * A touch on the track jumps the thumb to the finger (inside a vertical scroll container, on tap or
 * once horizontal touch slop is crossed so vertical scrolling still works). The slider is
 * keyboard-focusable: arrow keys step by one increment, Page Up/Down move 10%, and Home/End jump to
 * the endpoints. TalkBack reads it as a slider and adjusts it with vertical swipes; Switch Access
 * and Voice Access set it directly. Keyboard and accessibility adjustments invoke [onValueChange]
 * followed by [onValueChangeFinished].
 *
 * Has no visual appearance of its own: design systems supply [track] (receiving a tracked
 * `fraction` reader in `0f..1f` so progress fills stay in the draw or layer phase) and [thumb], and
 * observe [interaction] ([Interaction.DRAGGED], [Interaction.FOCUSED], [Interaction.FOCUS_VISIBLE],
 * [Interaction.DISABLED]) to style states.
 *
 * [value] and [enabled] are live; all other parameters are `@Once` and captured at mount. Must be
 * called on the UI thread inside a `@Ui` scope. Throws [IllegalArgumentException] if [steps] < 0.
 *
 * @param value Current slider value (caller-owned live state).
 * @param onValueChange Called on the UI thread with the clamped (and snapped, when [steps] > 0)
 *   value as the user drags or steps the slider.
 * @param modifier Layout and sizing modifier for the slider's interactive bounds.
 * @param enabled Live flag controlling pointer, keyboard, and accessibility interaction; disabled
 *   sliders set [Interaction.DISABLED] and clear [Interaction.DRAGGED].
 * @param valueRange Inclusive `[start, endInclusive]` range of valid values (`@Once`).
 * @param steps Number of intermediate discrete stops strictly between the endpoints (`0` for
 *   continuous; `@Once`). Must be `>= 0`.
 * @param onValueChangeFinished Optional callback invoked on the UI thread when a drag finishes, is
 *   cancelled, or a discrete keyboard/accessibility step occurs.
 * @param interaction Shared interaction state updated with press, hover, focus, drag, and disabled
 *   flags (`@Once`).
 * @param glide Gives the thumb weight (`@Once`). A jump of the value (a touch on the track, the next
 *   of the [steps], a change from the app) glides on this spring instead of being shown at once, and
 *   letting go in a flick carries a continuous value on a little. A finger is followed exactly either
 *   way. `null` (the default) shows every value at once.
 * @param track Visual track slot; receives a tracked `() -> Float` fraction in `0f..1f`: where the
 *   thumb is, also while it glides.
 * @param thumb Visual thumb slot; positioned horizontally in the layer phase over `[0, width -
 *   thumbWidth]`.
 */
@Ui
public fun SliderBase(
    value: Float,
    @Once onValueChange: (Float) -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    @Once steps: Int = 0,
    @Once onValueChangeFinished: (() -> Unit)? = null,
    @Once interaction: Interaction = Interaction(),
    @Once glide: Spring? = null,
    track: @Ui (fraction: () -> Float) -> Unit,
    thumb: @Ui () -> Unit,
) {
    require(steps >= 0) { "SliderBase steps must be >= 0, was $steps" }

    var trackWidthPx by signal(0f)
    var thumbWidthPx by signal(0f)
    var isRtl by signal(false)
    var layoutScope: ModifierScope? = null

    // Accumulated continuous value while dragging so small per-move deltas cross discrete step
    // thresholds instead of snapping back to the current stop on every MOVE event.
    var rawDragValue = untrack { value }.coerceIn(valueRange.start, valueRange.endInclusive)
    var lastReported = rawDragValue
    var activeDrag = false

    // A flick, after the finger has left: a fraction of the range.
    val coast = Animatable(0f, threshold = 0.0004f).bindToOwner()
    var coasting = false

    fun stopCoasting() {
        if (!coasting) return
        coasting = false
        coast.snapTo(coast.peek())
    }

    fun setEnabled(on: Boolean) {
        interaction.set(Interaction.DISABLED, !on)
        if (!on) {
            stopCoasting()
            interaction.set(Interaction.DRAGGED, false)
            activeDrag = false
        }
    }
    val initialEnabled = untrack { enabled }
    setEnabled(initialEnabled)
    val enabledIsLive = isLiveProp(enabled)
    if (enabledIsLive) {
        renderEffect({ enabled }) { on, prev -> if (prev != null) setEnabled(on) }
    }

    fun currentRtl(): Boolean = layoutScope?.isRtl ?: untrack { isRtl }

    val valueFraction: () -> Float = { sliderFraction(value, valueRange) }
    val gliding = glide?.let { SliderGlide(it, valueFraction) }
    val fraction: () -> Float = if (gliding != null) ({ gliding.shown }) else valueFraction

    fun report(raw: Float) {
        rawDragValue = raw.coerceIn(valueRange.start, valueRange.endInclusive)
        val next = snapSliderValue(rawDragValue, valueRange, steps)
        if (next != lastReported) {
            lastReported = next
            onValueChange(next)
        }
    }
    if (glide != null) {
        renderEffect({ coast.value }) { at, _ ->
            if (coasting)
                report(valueRange.start + at * (valueRange.endInclusive - valueRange.start))
        }
    }

    val dragState = DraggableState { deltaPx ->
        if (interaction.has(Interaction.DISABLED)) return@DraggableState
        val span = valueRange.endInclusive - valueRange.start
        val travel = trackWidthPx - thumbWidthPx
        if (span <= 0f || travel <= 0f) return@DraggableState
        if (!activeDrag) {
            rawDragValue = untrack { value }.coerceIn(valueRange.start, valueRange.endInclusive)
            lastReported = rawDragValue
            activeDrag = true
        }
        val signedDelta = if (currentRtl()) -deltaPx else deltaPx
        gliding?.follows = steps == 0
        report(rawDragValue + (signedDelta / travel) * span)
    }

    // Keys, TalkBack and Switch Access move it in steps, each one a finished change.
    fun setFromOutside(target: Float) {
        if (interaction.has(Interaction.DISABLED)) return
        stopCoasting()
        gliding?.follows = false
        val next = snapSliderValue(target, valueRange, steps)
        if (next != untrack { value }) {
            onValueChange(next)
            onValueChangeFinished?.invoke()
        }
    }
    val increment = sliderStepIncrement(valueRange, steps)
    val semanticStep = sliderSemanticStep(valueRange, steps)

    Box(
        modifier
            .interaction(interaction)
            .custom {
                layoutScope = this
                isRtl = this.isRtl
                onPlaced { _, _, w, _ ->
                    trackWidthPx = w.toFloat()
                    isRtl = this.isRtl
                }
            }
            .draggable(
                state = dragState,
                orientation = Orientation.Horizontal,
                enabled = enabledIsLive || initialEnabled,
                interaction = interaction,
                // The thumb jumps to the finger (in a list, on a tap or once the drag starts).
                startDragImmediately = true,
                onDragStarted = { at ->
                    if (!interaction.has(Interaction.DISABLED)) {
                        stopCoasting()
                        gliding?.follows = false
                        val travel = trackWidthPx - thumbWidthPx
                        val span = valueRange.endInclusive - valueRange.start
                        rawDragValue =
                            if (travel > 0f && span > 0f) {
                                val directedX = if (currentRtl()) trackWidthPx - at.x else at.x
                                val f = ((directedX - thumbWidthPx / 2f) / travel).coerceIn(0f, 1f)
                                valueRange.start + f * span
                            } else {
                                untrack { value }
                                    .coerceIn(valueRange.start, valueRange.endInclusive)
                            }
                        activeDrag = true
                        val next = snapSliderValue(rawDragValue, valueRange, steps)
                        lastReported = untrack { value }
                        if (next != lastReported) {
                            lastReported = next
                            onValueChange(next)
                        }
                    }
                },
                onDragStopped = { velocity ->
                    if (activeDrag) {
                        activeDrag = false
                        val travel = trackWidthPx - thumbWidthPx
                        val density = layoutScope?.density ?: 1f
                        val flicked = abs(velocity) > FlickSpeed * density && travel > 0f
                        val at = sliderFraction(rawDragValue, valueRange)
                        val speed = (if (currentRtl()) -velocity else velocity) / travel
                        val to = (at + speed * FlickSeconds).coerceIn(0f, 1f)
                        if (glide != null && steps == 0 && flicked && to != at) {
                            coast.snapTo(at, speed)
                            coasting = true
                            gliding?.follows = true
                            coast.animateTo(to, glide) { landed ->
                                if (landed) {
                                    // The last frame, which the effect above hasn't seen yet.
                                    val span = valueRange.endInclusive - valueRange.start
                                    if (coasting) report(valueRange.start + to * span)
                                    onValueChangeFinished?.invoke()
                                }
                                coasting = false
                                gliding?.follows = false
                            }
                        } else {
                            gliding?.follows = false
                            onValueChangeFinished?.invoke()
                        }
                    }
                },
            )
            .focusable(enabled = enabledIsLive || initialEnabled, interaction = interaction)
            .onKeyEvent { e ->
                if (e.action != KeyEvent.ACTION_DOWN || interaction.has(Interaction.DISABLED))
                    return@onKeyEvent false
                val current = untrack { value }
                val page = (valueRange.endInclusive - valueRange.start) / 10f
                val rtl = currentRtl()
                val target =
                    when (e.keyCode) {
                        KeyCodes.DPAD_RIGHT -> if (rtl) current - increment else current + increment
                        KeyCodes.DPAD_LEFT -> if (rtl) current + increment else current - increment
                        KeyCodes.DPAD_UP -> current + increment
                        KeyCodes.DPAD_DOWN -> current - increment
                        KeyCodes.PAGE_UP -> current + maxOf(page, increment)
                        KeyCodes.PAGE_DOWN -> current - maxOf(page, increment)
                        KeyCodes.MOVE_HOME -> valueRange.start
                        KeyCodes.MOVE_END -> valueRange.endInclusive
                        else -> return@onKeyEvent false
                    }
                setFromOutside(target)
                true
            }
            .rangeSemantics(
                min = valueRange.start,
                max = valueRange.endInclusive,
                step = semanticStep,
                onSetValue = ::setFromOutside,
            ) {
                value.coerceIn(valueRange.start, valueRange.endInclusive)
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        track(fraction)
        Box(
            Modifier.onSizeChanged { w, _ -> thumbWidthPx = w.toFloat() }
                .offset {
                    val travel = (trackWidthPx - thumbWidthPx).coerceAtLeast(0f)
                    val x = fraction() * travel
                    Offset(if (isRtl) -x else x, 0f)
                }
        ) {
            thumb()
        }
    }
}

/**
 * Clamps and optionally snaps a `[start, endInclusive]` slider range inside [valueRange], ensuring
 * `start <= endInclusive`.
 */
internal fun snapRangeSliderValue(
    start: Float,
    end: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
): ClosedFloatingPointRange<Float> {
    val s = snapSliderValue(start, valueRange, steps)
    val e = snapSliderValue(end, valueRange, steps)
    return if (s <= e) s..e else e..s
}

/**
 * Headless two-thumb horizontal range slider (RFC §13.1): maps pointer drags across its width to
 * the nearer of the two thumbs inside [valueRange] (snapping to [steps] intermediate stops when
 * `steps > 0`, never allowing the thumbs to cross), positions [startThumb] and [endThumb] in the
 * layer phase via [Modifier.offset] for zero re-measures during drag, and exposes each thumb as an
 * independently focusable, keyboard-steppable, TalkBack-adjustable range control.
 *
 * [value] and [enabled] are live; all other parameters are `@Once` and captured at mount. Must be
 * called on the UI thread inside a `@Ui` scope. Throws [IllegalArgumentException] if [steps] < 0.
 *
 * @param value Current `[start, endInclusive]` range (caller-owned live state).
 * @param onValueChange Called on the UI thread with the updated clamped/snapped range as either
 *   thumb moves.
 * @param modifier Layout and sizing modifier for the slider's interactive bounds.
 * @param enabled Live flag controlling pointer, keyboard, and accessibility interaction.
 * @param valueRange Inclusive bounds `[start, endInclusive]` for both thumbs (`@Once`).
 * @param steps Number of intermediate discrete stops strictly between endpoints (`0` for
 *   continuous; `@Once`). Must be `>= 0`.
 * @param onValueChangeFinished Optional callback invoked on the UI thread when a drag finishes or a
 *   keyboard/accessibility adjustment completes.
 * @param startInteraction Shared [Interaction] updated for the start thumb (`@Once`).
 * @param endInteraction Shared [Interaction] updated for the end thumb (`@Once`).
 * @param startContentDescription Accessibility label for the start thumb, or `null` to omit
 *   (`@Once`).
 * @param endContentDescription Accessibility label for the end thumb, or `null` to omit (`@Once`).
 * @param glide Lets a jump of either value glide on this spring, as in [SliderBase] (`@Once`).
 * @param track Visual track slot receiving tracked `startFraction` and `endFraction` readers in
 *   `0f..1f`.
 * @param startThumb Visual start thumb slot.
 * @param endThumb Visual end thumb slot.
 */
@Ui
public fun RangeSliderBase(
    value: ClosedFloatingPointRange<Float>,
    @Once onValueChange: (ClosedFloatingPointRange<Float>) -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    @Once steps: Int = 0,
    @Once onValueChangeFinished: (() -> Unit)? = null,
    @Once startInteraction: Interaction = Interaction(),
    @Once endInteraction: Interaction = Interaction(),
    @Once startContentDescription: String? = "Range start",
    @Once endContentDescription: String? = "Range end",
    @Once glide: Spring? = null,
    track: @Ui (startFraction: () -> Float, endFraction: () -> Float) -> Unit,
    startThumb: @Ui () -> Unit,
    endThumb: @Ui () -> Unit,
) {
    require(steps >= 0) { "RangeSliderBase steps must be >= 0, was $steps" }

    var trackWidthPx by signal(0f)
    var startThumbWidthPx by signal(0f)
    var endThumbWidthPx by signal(0f)
    var isRtl by signal(false)
    var layoutScope: ModifierScope? = null
    var densityPx = 1f

    // Active thumb during a drag: -1 = none/pending, 0 = start, 1 = end.
    var activeThumb = -1
    var pendingDrag = false
    var rawDragValue = 0f
    var lastReportedStart = untrack {
        value.start
    }.coerceIn(valueRange.start, valueRange.endInclusive)
    var lastReportedEnd = untrack {
        value.endInclusive
    }.coerceIn(lastReportedStart, valueRange.endInclusive)

    fun setEnabled(on: Boolean) {
        startInteraction.set(Interaction.DISABLED, !on)
        endInteraction.set(Interaction.DISABLED, !on)
        if (!on) {
            startInteraction.set(Interaction.DRAGGED, false)
            endInteraction.set(Interaction.DRAGGED, false)
            activeThumb = -1
            pendingDrag = false
        }
    }
    val initialEnabled = untrack { enabled }
    setEnabled(initialEnabled)
    val enabledIsLive = isLiveProp(enabled)
    if (enabledIsLive) {
        renderEffect({ enabled }) { on, prev -> if (prev != null) setEnabled(on) }
    }

    fun currentRtl(): Boolean = layoutScope?.isRtl ?: untrack { isRtl }

    val startValue: () -> Float = { sliderFraction(value.start, valueRange) }
    val endValue: () -> Float = { sliderFraction(value.endInclusive, valueRange) }
    val startGlide = glide?.let { SliderGlide(it, startValue) }
    val endGlide = glide?.let { SliderGlide(it, endValue) }
    val startFraction: () -> Float = if (startGlide != null) ({ startGlide.shown }) else startValue
    val endFraction: () -> Float = if (endGlide != null) ({ endGlide.shown }) else endValue

    fun follow(finger: Boolean) {
        startGlide?.follows = finger
        endGlide?.follows = finger
    }
    val increment = sliderStepIncrement(valueRange, steps)
    val semanticStep = sliderSemanticStep(valueRange, steps)

    fun currentClamped(): Pair<Float, Float> {
        val cur = untrack { value }
        val s = cur.start.coerceIn(valueRange.start, valueRange.endInclusive)
        val e = cur.endInclusive.coerceIn(s, valueRange.endInclusive)
        return s to e
    }

    fun emitRange(nextStart: Float, nextEnd: Float, finished: Boolean) {
        val clampedStart = nextStart.coerceIn(valueRange.start, valueRange.endInclusive)
        val clampedEnd = nextEnd.coerceIn(clampedStart, valueRange.endInclusive)
        val (curStart, curEnd) = currentClamped()
        if (clampedStart != curStart || clampedEnd != curEnd) {
            lastReportedStart = clampedStart
            lastReportedEnd = clampedEnd
            onValueChange(clampedStart..clampedEnd)
            if (finished) onValueChangeFinished?.invoke()
        }
    }

    fun setRangeFromOutside(target: ClosedFloatingPointRange<Float>) {
        if (startInteraction.has(Interaction.DISABLED) || endInteraction.has(Interaction.DISABLED))
            return
        if (target.start > target.endInclusive) return
        val snappedStart = snapSliderValue(target.start, valueRange, steps)
        val snappedEnd = snapSliderValue(target.endInclusive, valueRange, steps)
        if (snappedStart > snappedEnd) return
        emitRange(snappedStart, snappedEnd, finished = true)
    }

    fun moveStartFromOutside(target: Float) {
        if (startInteraction.has(Interaction.DISABLED)) return
        val (_, curEnd) = currentClamped()
        val snapped = snapSliderValue(target, valueRange, steps).coerceAtMost(curEnd)
        emitRange(snapped, curEnd, finished = true)
    }

    fun moveEndFromOutside(target: Float) {
        if (endInteraction.has(Interaction.DISABLED)) return
        val (curStart, _) = currentClamped()
        val snapped = snapSliderValue(target, valueRange, steps).coerceAtLeast(curStart)
        emitRange(curStart, snapped, finished = true)
    }

    val dragState = DraggableState { deltaPx ->
        if (startInteraction.has(Interaction.DISABLED) || deltaPx == 0f) return@DraggableState
        val span = valueRange.endInclusive - valueRange.start
        if (span <= 0f) return@DraggableState
        val signedDelta = if (currentRtl()) -deltaPx else deltaPx
        val (curStart, curEnd) = currentClamped()

        if (activeThumb < 0) {
            if (!pendingDrag) return@DraggableState
            // Resolve coincident-thumb tie on the first non-zero horizontal delta that can move.
            activeThumb =
                when {
                    signedDelta < 0f && curStart > valueRange.start -> 0
                    signedDelta > 0f && curEnd < valueRange.endInclusive -> 1
                    else -> return@DraggableState
                }
            pendingDrag = false
            rawDragValue = if (activeThumb == 0) curStart else curEnd
            lastReportedStart = curStart
            lastReportedEnd = curEnd
            startInteraction.set(Interaction.DRAGGED, activeThumb == 0)
            endInteraction.set(Interaction.DRAGGED, activeThumb == 1)
        }

        val thumbW = if (activeThumb == 0) startThumbWidthPx else endThumbWidthPx
        val travel = trackWidthPx - thumbW
        if (travel <= 0f) return@DraggableState
        rawDragValue =
            (rawDragValue + (signedDelta / travel) * span).coerceIn(
                valueRange.start,
                valueRange.endInclusive,
            )
        follow(steps == 0)
        val snapped = snapSliderValue(rawDragValue, valueRange, steps)
        if (activeThumb == 0) {
            val nextStart = snapped.coerceAtMost(curEnd)
            if (nextStart != lastReportedStart || curEnd != lastReportedEnd) {
                lastReportedStart = nextStart
                lastReportedEnd = curEnd
                onValueChange(nextStart..curEnd)
            }
        } else {
            val nextEnd = snapped.coerceAtLeast(curStart)
            if (curStart != lastReportedStart || nextEnd != lastReportedEnd) {
                lastReportedStart = curStart
                lastReportedEnd = nextEnd
                onValueChange(curStart..nextEnd)
            }
        }
    }

    Box(
        modifier
            .custom {
                layoutScope = this
                densityPx = density
                isRtl = this.isRtl
                onPlaced { _, _, w, _ ->
                    trackWidthPx = w.toFloat()
                    isRtl = this.isRtl
                }
            }
            .draggable(
                state = dragState,
                orientation = Orientation.Horizontal,
                enabled = enabledIsLive || initialEnabled,
                startDragImmediately = true,
                onDragStarted = { at ->
                    if (!startInteraction.has(Interaction.DISABLED)) {
                        follow(false)
                        val (curStart, curEnd) = currentClamped()
                        val span = valueRange.endInclusive - valueRange.start
                        val avgThumb =
                            if (startThumbWidthPx > 0f || endThumbWidthPx > 0f) {
                                (startThumbWidthPx + endThumbWidthPx) * 0.5f
                            } else {
                                0f
                            }
                        val travel = trackWidthPx - avgThumb
                        val touchValue =
                            if (travel > 0f && span > 0f) {
                                val directedX = if (currentRtl()) trackWidthPx - at.x else at.x
                                val f = ((directedX - avgThumb / 2f) / travel).coerceIn(0f, 1f)
                                valueRange.start + f * span
                            } else {
                                curStart
                            }
                        val slopPx = maxOf(avgThumb * 0.5f, 8f * densityPx)
                        val touchEps =
                            if (travel > 0f && span > 0f) (slopPx / travel) * span else 1e-5f
                        val coincidentEps =
                            if (travel > 0f && span > 0f) {
                                maxOf(1e-5f * span, (2f * densityPx / travel) * span)
                            } else {
                                maxOf(1e-5f * span, 1e-6f)
                            }
                        val thumbsCoincident = abs(curEnd - curStart) <= coincidentEps
                        val distStart = abs(touchValue - curStart)
                        val distEnd = abs(touchValue - curEnd)

                        lastReportedStart = curStart
                        lastReportedEnd = curEnd

                        if (
                            thumbsCoincident &&
                                touchValue >= curStart - touchEps &&
                                touchValue <= curEnd + touchEps
                        ) {
                            // Touch landed directly on coincident thumbs: defer selection until
                            // the first non-zero horizontal drag delta so edge positions never
                            // deadlock.
                            activeThumb = -1
                            pendingDrag = true
                            rawDragValue = curStart
                            startInteraction.set(Interaction.DRAGGED, false)
                            endInteraction.set(Interaction.DRAGGED, false)
                        } else {
                            pendingDrag = false
                            activeThumb =
                                when {
                                    thumbsCoincident &&
                                        touchValue < curStart &&
                                        curStart > valueRange.start -> 0
                                    thumbsCoincident &&
                                        touchValue > curEnd &&
                                        curEnd < valueRange.endInclusive -> 1
                                    thumbsCoincident -> -1
                                    distStart < distEnd -> 0
                                    distEnd < distStart -> 1
                                    touchValue <= curStart -> 0
                                    else -> 1
                                }
                            if (activeThumb < 0) {
                                pendingDrag = true
                                rawDragValue = curStart
                                startInteraction.set(Interaction.DRAGGED, false)
                                endInteraction.set(Interaction.DRAGGED, false)
                            } else {
                                startInteraction.set(Interaction.DRAGGED, activeThumb == 0)
                                endInteraction.set(Interaction.DRAGGED, activeThumb == 1)
                                rawDragValue = touchValue
                                val snapped = snapSliderValue(touchValue, valueRange, steps)
                                if (activeThumb == 0) {
                                    val nextStart = snapped.coerceAtMost(curEnd)
                                    if (nextStart != curStart) {
                                        lastReportedStart = nextStart
                                        onValueChange(nextStart..curEnd)
                                    }
                                } else {
                                    val nextEnd = snapped.coerceAtLeast(curStart)
                                    if (nextEnd != curEnd) {
                                        lastReportedEnd = nextEnd
                                        onValueChange(curStart..nextEnd)
                                    }
                                }
                            }
                        }
                    }
                },
                onDragStopped = {
                    val wasActive = activeThumb >= 0
                    follow(false)
                    activeThumb = -1
                    pendingDrag = false
                    startInteraction.set(Interaction.DRAGGED, false)
                    endInteraction.set(Interaction.DRAGGED, false)
                    if (wasActive) {
                        onValueChangeFinished?.invoke()
                    }
                },
            )
            .rangeSliderSemantics(
                min = valueRange.start,
                max = valueRange.endInclusive,
                step = semanticStep,
                onSetRange = ::setRangeFromOutside,
            ) {
                val cur = value
                val s = cur.start.coerceIn(valueRange.start, valueRange.endInclusive)
                val e = cur.endInclusive.coerceIn(s, valueRange.endInclusive)
                s..e
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        track(startFraction, endFraction)
        Box(
            Modifier.interaction(startInteraction)
                .onSizeChanged { w, _ -> startThumbWidthPx = w.toFloat() }
                .offset {
                    val travel = (trackWidthPx - startThumbWidthPx).coerceAtLeast(0f)
                    val x = startFraction() * travel
                    Offset(if (isRtl) -x else x, 0f)
                }
                .focusable(
                    enabled = enabledIsLive || initialEnabled,
                    interaction = startInteraction,
                )
                .onKeyEvent { e ->
                    if (
                        e.action != KeyEvent.ACTION_DOWN ||
                            startInteraction.has(Interaction.DISABLED)
                    )
                        return@onKeyEvent false
                    val (curStart, curEnd) = currentClamped()
                    val page = (valueRange.endInclusive - valueRange.start) / 10f
                    val rtl = currentRtl()
                    val target =
                        when (e.keyCode) {
                            KeyCodes.DPAD_RIGHT ->
                                if (rtl) curStart - increment else curStart + increment
                            KeyCodes.DPAD_LEFT ->
                                if (rtl) curStart + increment else curStart - increment
                            KeyCodes.DPAD_UP -> curStart + increment
                            KeyCodes.DPAD_DOWN -> curStart - increment
                            KeyCodes.PAGE_UP -> curStart + maxOf(page, increment)
                            KeyCodes.PAGE_DOWN -> curStart - maxOf(page, increment)
                            KeyCodes.MOVE_HOME -> valueRange.start
                            KeyCodes.MOVE_END -> curEnd
                            else -> return@onKeyEvent false
                        }
                    moveStartFromOutside(target)
                    true
                }
                .rangeSemantics(
                    range = {
                        val end =
                            value.endInclusive.coerceIn(valueRange.start, valueRange.endInclusive)
                        valueRange.start..end
                    },
                    step = semanticStep,
                    onSetValue = ::moveStartFromOutside,
                ) {
                    val cur = value
                    val end = cur.endInclusive.coerceIn(valueRange.start, valueRange.endInclusive)
                    cur.start.coerceIn(valueRange.start, end)
                }
                .let {
                    if (startContentDescription != null)
                        it.semantics { contentDescription = startContentDescription }
                    else it
                }
        ) {
            startThumb()
        }
        Box(
            Modifier.interaction(endInteraction)
                .onSizeChanged { w, _ -> endThumbWidthPx = w.toFloat() }
                .offset {
                    val travel = (trackWidthPx - endThumbWidthPx).coerceAtLeast(0f)
                    val x = endFraction() * travel
                    Offset(if (isRtl) -x else x, 0f)
                }
                .focusable(enabled = enabledIsLive || initialEnabled, interaction = endInteraction)
                .onKeyEvent { e ->
                    if (
                        e.action != KeyEvent.ACTION_DOWN || endInteraction.has(Interaction.DISABLED)
                    )
                        return@onKeyEvent false
                    val (curStart, curEnd) = currentClamped()
                    val page = (valueRange.endInclusive - valueRange.start) / 10f
                    val rtl = currentRtl()
                    val target =
                        when (e.keyCode) {
                            KeyCodes.DPAD_RIGHT ->
                                if (rtl) curEnd - increment else curEnd + increment
                            KeyCodes.DPAD_LEFT ->
                                if (rtl) curEnd + increment else curEnd - increment
                            KeyCodes.DPAD_UP -> curEnd + increment
                            KeyCodes.DPAD_DOWN -> curEnd - increment
                            KeyCodes.PAGE_UP -> curEnd + maxOf(page, increment)
                            KeyCodes.PAGE_DOWN -> curEnd - maxOf(page, increment)
                            KeyCodes.MOVE_HOME -> curStart
                            KeyCodes.MOVE_END -> valueRange.endInclusive
                            else -> return@onKeyEvent false
                        }
                    moveEndFromOutside(target)
                    true
                }
                .rangeSemantics(
                    range = {
                        val start = value.start.coerceIn(valueRange.start, valueRange.endInclusive)
                        start..valueRange.endInclusive
                    },
                    step = semanticStep,
                    onSetValue = ::moveEndFromOutside,
                ) {
                    val cur = value
                    val start = cur.start.coerceIn(valueRange.start, valueRange.endInclusive)
                    cur.endInclusive.coerceIn(start, valueRange.endInclusive)
                }
                .let {
                    if (endContentDescription != null)
                        it.semantics { contentDescription = endContentDescription }
                    else it
                }
        ) {
            endThumb()
        }
    }
}
