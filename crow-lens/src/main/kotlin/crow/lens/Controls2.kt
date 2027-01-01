package crow.lens

import crow.color.withAlpha
import crow.motion.Spring
import crow.motion.animateFloat
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.flush
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.style.Interaction
import crow.style.Style
import crow.style.style
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Canvas
import crow.ui.CheckboxBase
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.ContinuousCornerShape
import crow.ui.Dp
import crow.ui.DrawScope
import crow.ui.LocalContentColor
import crow.ui.Modifier
import crow.ui.RadioButtonBase
import crow.ui.RangeSliderBase
import crow.ui.Role
import crow.ui.Row
import crow.ui.SliderBase
import crow.ui.Stroke
import crow.ui.StrokeCap
import crow.ui.Text
import crow.ui.UiThread
import crow.ui.Unspecified
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.contentDescription
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.drawWithContent
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.layoutDirection
import crow.ui.loopingPhase
import crow.ui.minimumTouchTarget
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.rangeSemantics
import crow.ui.semantics
import crow.ui.size
import crow.ui.weight
import crow.ui.width
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.time.Duration.Companion.milliseconds

private val CheckboxCornerRadius: Dp = 4.dp
private val SliderTrackHeight: Dp = 6.dp

/** How a slider's thumb gets to a value it wasn't dragged to. */
private val SliderGlideSpring = Spring(300.milliseconds)
private val SliderTouchHeight: Dp = 36.dp
private val IndeterminateBarPeriod = 1500.milliseconds
private val SpinnerCyclePeriod = 800.milliseconds
private const val REDUCED_MOTION_PROGRESS_PHASE: Float = 0.35f
private const val STEPPER_INITIAL_DELAY_MS: Long = 400L
private const val STEPPER_REPEAT_INTERVAL_MS: Long = 80L

// --- Slider ---------------------------------------------------------------------------------

/**
 * Lens slider over core's [SliderBase]: a 6 dp capsule track filled with [LensColors.accent] on
 * [LensColors.fill] and a white thumb that lifts into a clear Liquid Glass lens while it's held (as
 * a [Switch]'s does), stretches with its speed and runs up on itself as it stops. A touch elsewhere
 * on the track brings the thumb gliding, and a flick carries it on. Tick marks along the track when
 * [steps] > 0, and optional [leading] / [trailing] icon slots.
 *
 * The active track fill and tick marks draw in a tracked `drawBehind` block and the thumb moves in
 * the layer phase via [SliderBase], so dragging triggers zero re-measures.
 */
@Ui
public fun Slider(
    value: Float,
    @Once onValueChange: (Float) -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    @Once steps: Int = 0,
    @Once onValueChangeFinished: (() -> Unit)? = null,
    @Once interaction: Interaction = Interaction(),
    @Once leading: (@Ui () -> Unit)? = null,
    @Once trailing: (@Ui () -> Unit)? = null,
) {
    val iconColor = derived {
        if (enabled) Lens.colors.secondaryLabel else Lens.colors.secondaryLabel.withAlpha(0.4f)
    }

    var trackPx by signal(0)
    // Where the thumb is, also while it glides: the track slot is given it.
    var shown: () -> Float = { 0f }

    @Ui
    fun sliderBody(bodyModifier: Modifier) {
        SliderBase(
            value = value,
            onValueChange = onValueChange,
            modifier =
                bodyModifier
                    .height(SliderTouchHeight)
                    .minimumTouchTarget()
                    .onSizeChanged { w, _ -> trackPx = w }
                    .graphicsLayer { alpha = if (enabled) 1f else 0.4f },
            enabled = enabled,
            valueRange = valueRange,
            steps = steps,
            onValueChangeFinished = onValueChangeFinished,
            interaction = interaction,
            glide = SliderGlideSpring,
            track = { fraction ->
                shown = fraction
                Box(
                    Modifier.fillMaxWidth()
                        .height(SliderTrackHeight)
                        .clip(LensShape.Capsule)
                        .drawBehind {
                            val radius = height * 0.5f
                            val thumbRadius = LiquidThumb.Width.dp.toPx() * 0.5f
                            val travel = (width - thumbRadius * 2f).coerceAtLeast(0f)
                            val f = fraction()
                            val rtl = isRtl
                            val edge = sliderFillEdge(f, width, thumbRadius)
                            val activeLeft = if (rtl) width - edge else 0f
                            val activeRight = if (rtl) width else edge

                            drawRoundRect(Lens.colors.fill, cornerRadius = radius)
                            if (activeRight > activeLeft) {
                                drawRoundRect(
                                    color = Lens.colors.accent,
                                    cornerRadius = radius,
                                    left = activeLeft,
                                    top = 0f,
                                    right = activeRight,
                                    bottom = height,
                                )
                            }
                            if (steps > 0 && travel > 0f) {
                                val intervals = steps + 1
                                val tickRadius = height * 0.32f
                                val cy = height * 0.5f
                                val activeTick = Lens.colors.onAccent.withAlpha(0.7f)
                                val inactiveTick = Lens.colors.tertiaryLabel
                                for (i in 1..steps) {
                                    val stopFraction = i.toFloat() / intervals
                                    val cx =
                                        if (rtl) width - thumbRadius - stopFraction * travel
                                        else thumbRadius + stopFraction * travel
                                    val tickColor =
                                        if (cx in activeLeft..activeRight) activeTick
                                        else inactiveTick
                                    drawCircle(
                                        tickColor,
                                        radius = tickRadius,
                                        centerX = cx,
                                        centerY = cy,
                                    )
                                }
                            }
                        }
                )
            },
            thumb = { LensSliderThumb(interaction, { trackPx }, shown) },
        )
    }

    if (leading == null && trailing == null) {
        sliderBody(modifier)
    } else {
        Row(
            modifier,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leading != null) {
                LocalContentColor(iconColor) { leading() }
            }
            sliderBody(Modifier.weight(1f))
            if (trailing != null) {
                LocalContentColor(iconColor) { trailing() }
            }
        }
    }
}

/**
 * Where a slider's fill ends, from its start, with the thumb at [fraction]: under the thumb's
 * center, and running out to the track's ends with it. A held thumb is clear glass, so at the
 * lowest value a fill up to its center would show through as if there were some.
 */
internal fun sliderFillEdge(fraction: Float, width: Float, thumbRadius: Float): Float {
    val travel = (width - thumbRadius * 2f).coerceAtLeast(0f)
    val before = fraction.coerceIn(0f, 1f) * travel
    val after = travel - before
    return before + minOf(before, thumbRadius) + thumbRadius - minOf(after, thumbRadius)
}

/** One thumb of a slider [width] px wide, at [fraction] of it. */
@Ui
private fun LensSliderThumb(
    @Once interaction: Interaction,
    @Once width: () -> Int,
    @Once fraction: () -> Float,
) {
    val density = displayDensity()
    val thumb =
        LiquidThumb(
            density,
            held = { interaction.has(Interaction.DRAGGED) },
            at = {
                val travel = width() - LiquidThumb.Width * density
                if (travel > 0f) fraction() * travel else Float.NaN
            },
        )
    LiquidThumbLook(
        thumb,
        Modifier.drawWithContent {
            drawContent()
            if (interaction.has(Interaction.FOCUS_VISIBLE)) {
                val line = 2.dp.toPx()
                val gap = line * 1.5f
                drawRoundRect(
                    Lens.colors.ring,
                    cornerRadius = height / 2f + gap,
                    left = -gap,
                    top = -gap,
                    right = this.width + gap,
                    bottom = height + gap,
                    style = Stroke(line),
                )
            }
        },
    )
}

/**
 * Lens range slider over core's [RangeSliderBase]: a 6 dp capsule track highlighted with
 * [LensColors.accent] between two thumbs on [LensColors.fill], each lifting into a clear Liquid
 * Glass lens while it's dragged, as a [Slider]'s does, optional tick marks along the track when
 * [steps] > 0, keyboard focus rings, and optional [leading] / [trailing] icon slots.
 *
 * The active track highlight and tick marks draw in a tracked `drawBehind` block and both thumbs
 * move in the layer phase via [RangeSliderBase], so dragging triggers zero re-measures once
 * engaged.
 *
 * @param value Current `[start, endInclusive]` range (live, caller-owned state).
 * @param onValueChange Called on the UI thread with the updated clamped/snapped range (`@Once`).
 * @param modifier Layout and sizing modifier for the slider (`@Once`).
 * @param enabled Whether interaction is active (live).
 * @param valueRange Inclusive `[start, endInclusive]` bounds (`@Once`).
 * @param steps Number of intermediate discrete stops strictly between endpoints (`0` for
 *   continuous; `@Once`).
 * @param onValueChangeFinished Optional callback invoked when a drag or key/a11y step finishes
 *   (`@Once`).
 * @param startInteraction Shared interaction state observed for the start thumb (`@Once`).
 * @param endInteraction Shared interaction state observed for the end thumb (`@Once`).
 * @param leading Optional leading slot placed before the slider (`@Once`).
 * @param trailing Optional trailing slot placed after the slider (`@Once`).
 * @param startContentDescription Accessibility label for the start thumb, or `null` to omit
 *   (`@Once`).
 * @param endContentDescription Accessibility label for the end thumb, or `null` to omit (`@Once`).
 */
@Ui
public fun RangeSlider(
    value: ClosedFloatingPointRange<Float>,
    @Once onValueChange: (ClosedFloatingPointRange<Float>) -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    @Once steps: Int = 0,
    @Once onValueChangeFinished: (() -> Unit)? = null,
    @Once startInteraction: Interaction = Interaction(),
    @Once endInteraction: Interaction = Interaction(),
    @Once leading: (@Ui () -> Unit)? = null,
    @Once trailing: (@Ui () -> Unit)? = null,
    @Once startContentDescription: String? = "Range start",
    @Once endContentDescription: String? = "Range end",
) {
    val iconColor = derived {
        if (enabled) Lens.colors.secondaryLabel else Lens.colors.secondaryLabel.withAlpha(0.4f)
    }

    var trackPx by signal(0)
    // Where the thumbs are, also while they glide: the track slot is given it.
    var shownStart: () -> Float = { 0f }
    var shownEnd: () -> Float = { 0f }

    @Ui
    fun sliderBody(bodyModifier: Modifier) {
        RangeSliderBase(
            value = value,
            onValueChange = onValueChange,
            modifier =
                bodyModifier
                    .height(SliderTouchHeight)
                    .minimumTouchTarget()
                    .onSizeChanged { w, _ -> trackPx = w }
                    .graphicsLayer { alpha = if (enabled) 1f else 0.4f },
            enabled = enabled,
            valueRange = valueRange,
            steps = steps,
            onValueChangeFinished = onValueChangeFinished,
            startInteraction = startInteraction,
            endInteraction = endInteraction,
            startContentDescription = startContentDescription,
            endContentDescription = endContentDescription,
            glide = SliderGlideSpring,
            track = { startFraction, endFraction ->
                shownStart = startFraction
                shownEnd = endFraction
                Box(
                    Modifier.fillMaxWidth()
                        .height(SliderTrackHeight)
                        .clip(LensShape.Capsule)
                        .drawBehind {
                            val radius = height * 0.5f
                            val thumbRadius = LiquidThumb.Width.dp.toPx() * 0.5f
                            val travel = (width - thumbRadius * 2f).coerceAtLeast(0f)
                            val sf = startFraction().coerceIn(0f, 1f)
                            val ef = endFraction().coerceIn(sf, 1f)
                            val rtl = isRtl
                            val startEdge = sliderFillEdge(sf, width, thumbRadius)
                            val endEdge = sliderFillEdge(ef, width, thumbRadius)
                            val activeLeft = if (rtl) width - endEdge else startEdge
                            val activeRight = if (rtl) width - startEdge else endEdge

                            drawRoundRect(Lens.colors.fill, cornerRadius = radius)
                            if (activeRight > activeLeft) {
                                drawRoundRect(
                                    color = Lens.colors.accent,
                                    cornerRadius = radius,
                                    left = activeLeft,
                                    top = 0f,
                                    right = activeRight,
                                    bottom = height,
                                )
                            }
                            if (steps > 0 && travel > 0f) {
                                val intervals = steps + 1
                                val tickRadius = height * 0.32f
                                val cy = height * 0.5f
                                val activeTick = Lens.colors.onAccent.withAlpha(0.7f)
                                val inactiveTick = Lens.colors.tertiaryLabel
                                for (i in 1..steps) {
                                    val stopFraction = i.toFloat() / intervals
                                    val cx =
                                        if (rtl) width - thumbRadius - stopFraction * travel
                                        else thumbRadius + stopFraction * travel
                                    val tickColor =
                                        if (cx in activeLeft..activeRight) activeTick
                                        else inactiveTick
                                    drawCircle(
                                        tickColor,
                                        radius = tickRadius,
                                        centerX = cx,
                                        centerY = cy,
                                    )
                                }
                            }
                        }
                )
            },
            startThumb = { LensSliderThumb(startInteraction, { trackPx }, shownStart) },
            endThumb = { LensSliderThumb(endInteraction, { trackPx }, shownEnd) },
        )
    }

    if (leading == null && trailing == null) {
        sliderBody(modifier)
    } else {
        Row(
            modifier,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leading != null) {
                LocalContentColor(iconColor) { leading() }
            }
            sliderBody(Modifier.weight(1f))
            if (trailing != null) {
                LocalContentColor(iconColor) { trailing() }
            }
        }
    }
}

// --- Stepper --------------------------------------------------------------------------------

/**
 * Lens `−` / `+` stepper: a 96 × 36 dp neutral capsule split by a hairline separator. Tapping steps
 * [value] by [step] within [range]; holding either half repeats after 400 ms and every 80 ms
 * thereafter until released, disabled, or [range]'s bound is reached.
 */
@Ui
public fun Stepper(
    value: Int,
    @Once onValueChange: (Int) -> Unit,
    @Once range: IntRange = 0..100,
    @Once step: Int = 1,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
) {
    require(step > 0) { "Stepper step must be > 0, was $step" }

    val minusInteraction = Interaction()
    val plusInteraction = Interaction()

    renderEffect({
        var bits = 0
        if (!enabled) bits = bits or Interaction.DISABLED
        if (minusInteraction.has(Interaction.PRESSED) || plusInteraction.has(Interaction.PRESSED))
            bits = bits or Interaction.PRESSED
        if (minusInteraction.has(Interaction.FOCUSED) || plusInteraction.has(Interaction.FOCUSED))
            bits = bits or Interaction.FOCUSED
        if (
            minusInteraction.has(Interaction.FOCUS_VISIBLE) ||
                plusInteraction.has(Interaction.FOCUS_VISIBLE)
        )
            bits = bits or Interaction.FOCUS_VISIBLE
        if (minusInteraction.has(Interaction.HOVERED) || plusInteraction.has(Interaction.HOVERED))
            bits = bits or Interaction.HOVERED
        bits
    }) { bits, _ ->
        interaction.set(Interaction.DISABLED, bits and Interaction.DISABLED != 0)
        interaction.set(Interaction.PRESSED, bits and Interaction.PRESSED != 0)
        interaction.set(Interaction.FOCUSED, bits and Interaction.FOCUSED != 0)
        interaction.set(Interaction.FOCUS_VISIBLE, bits and Interaction.FOCUS_VISIBLE != 0)
        interaction.set(Interaction.HOVERED, bits and Interaction.HOVERED != 0)
    }

    val halfStyle = style {
        contentColor { Lens.colors.label }
        pressed { background { Lens.colors.tertiaryFill } }
        disabled { alpha(0.35f) }
    }

    @Ui
    fun StepperHalf(
        symbol: String,
        description: String,
        delta: Int,
        halfEnabled: Boolean,
        @Once interaction: Interaction,
    ) {
        var repeated = false
        var repeating = false
        var cancelRepeatHandle: (() -> Unit)? = null

        fun cancelRepeat() {
            cancelRepeatHandle?.invoke()
            cancelRepeatHandle = null
        }

        fun scheduleRepeat(delayMs: Long) {
            cancelRepeat()
            cancelRepeatHandle =
                UiThread.postDelayed(delayMs) {
                    cancelRepeatHandle = null
                    if (
                        !repeating ||
                            !interaction.has(Interaction.PRESSED) ||
                            interaction.has(Interaction.DISABLED)
                    ) {
                        repeating = false
                        return@postDelayed
                    }
                    val current = untrack { value }
                    val next = (current + delta).coerceIn(range.first, range.last)
                    if (next != current) {
                        repeated = true
                        onValueChange(next)
                        flush()
                        val canContinue = if (delta < 0) next > range.first else next < range.last
                        if (canContinue) {
                            scheduleRepeat(STEPPER_REPEAT_INTERVAL_MS)
                        } else {
                            repeating = false
                        }
                    } else {
                        repeating = false
                    }
                }
        }

        renderEffect({ interaction.has(Interaction.PRESSED) }) { pressed, _ ->
            cancelRepeat()
            if (pressed && !interaction.has(Interaction.DISABLED)) {
                repeated = false
                repeating = true
                scheduleRepeat(STEPPER_INITIAL_DELAY_MS)
            } else {
                repeating = false
            }
        }
        onCleanup {
            repeating = false
            cancelRepeat()
        }

        ButtonBase(
            onClick = {
                cancelRepeat()
                repeating = false
                if (!repeated) {
                    val current = untrack { value }
                    val next = (current + delta).coerceIn(range.first, range.last)
                    if (next != current) onValueChange(next)
                }
                repeated = false
            },
            modifier =
                Modifier.weight(1f)
                    .height(36.dp)
                    .minimumTouchTarget()
                    .contentDescription(description),
            style = halfStyle,
            enabled = halfEnabled,
            interaction = interaction,
        ) {
            Text(symbol, style = Lens.typography.title3)
        }
    }

    Row(
        modifier
            .width(96.dp)
            .height(36.dp)
            .clip(LensShape.Capsule)
            .background(Lens.colors.tertiaryFill),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StepperHalf(
            symbol = "−",
            description = "Decrease",
            delta = -step,
            halfEnabled = enabled && value > range.first,
            interaction = minusInteraction,
        )
        Box(Modifier.width(1.dp).height(18.dp).background(Lens.colors.separator))
        StepperHalf(
            symbol = "+",
            description = "Increase",
            delta = step,
            halfEnabled = enabled && value < range.last,
            interaction = plusInteraction,
        )
    }
}

// --- ProgressBar ----------------------------------------------------------------------------

/** Clamps a progress value to `0f..1f`, mapping `NaN` to `0f`. */
internal fun clampLensProgress(value: Float): Float =
    if (value.isNaN()) 0f else value.coerceIn(0f, 1f)

/** Smooth cubic ease-in-out window over `[start, end]`. */
private fun lensSmoothWindow(phase: Float, start: Float, end: Float): Float {
    val t = ((phase - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * Determinate Lens progress bar: a 4 dp capsule track in [LensColors.fill] filled with
 * [LensColors.accent] according to [progress] (`0f..1f`).
 *
 * [progress] is read inside `Modifier.graphicsLayer` and `Modifier.rangeSemantics`, so animating
 * progress stays in the layer phase with zero re-measures or draw re-recordings.
 */
@Ui
public fun ProgressBar(
    @Once progress: () -> Float,
    @Once modifier: Modifier = Modifier,
    color: Int = Unspecified,
    trackColor: Int = Unspecified,
) {
    val dir = layoutDirection()
    var trackWidthPx by signal(0f)
    Box(modifier) {
        Box(
            Modifier.fillMaxWidth()
                .height(4.dp)
                .clip(LensShape.Capsule)
                .background(
                    if (trackColor == Unspecified) Lens.colors.fill else trackColor,
                    LensShape.Capsule,
                )
                .onSizeChanged { w, _ -> trackWidthPx = w.toFloat() }
                .rangeSemantics(min = 0f, max = 1f) { clampLensProgress(progress()) }
        ) {
            Box(
                Modifier.fillMaxSize()
                    .graphicsLayer {
                        val p = clampLensProgress(progress())
                        val tx = (p * 0.5f - 0.5f) * trackWidthPx
                        scaleX = p
                        translationX = if (dir.value == LayoutDirection.Rtl) -tx else tx
                        alpha = if (p <= 0f) 0f else 1f
                    }
                    .background(
                        if (color == Unspecified) Lens.colors.accent else color,
                        LensShape.Capsule,
                    )
            )
        }
    }
}

/**
 * Indeterminate Lens progress bar: a 4 dp capsule track in [LensColors.fill] with a sweeping
 * [LensColors.accent] bar driven in the layer phase by a single `crow-motion`
 * [crow.motion.Animatable]. Exposes [Role.ProgressIndicator] without a `RangeInfo`.
 */
@Ui
public fun ProgressBar(
    @Once modifier: Modifier = Modifier,
    color: Int = Unspecified,
    trackColor: Int = Unspecified,
) {
    val dir = layoutDirection()
    var trackWidthPx by signal(0f)
    val phase =
        loopingPhase(
            period = IndeterminateBarPeriod,
            reducedMotionPhase = REDUCED_MOTION_PROGRESS_PHASE,
        )

    Box(modifier) {
        Box(
            Modifier.fillMaxWidth()
                .height(4.dp)
                .clip(LensShape.Capsule)
                .background(
                    if (trackColor == Unspecified) Lens.colors.fill else trackColor,
                    LensShape.Capsule,
                )
                .onSizeChanged { w, _ -> trackWidthPx = w.toFloat() }
                .semantics { role = Role.ProgressIndicator }
        ) {
            Box(
                Modifier.fillMaxSize()
                    .graphicsLayer {
                        val p = phase.value
                        val tail = lensSmoothWindow(p, 0.25f, 1.0f)
                        val head = lensSmoothWindow(p, 0.0f, 0.72f)
                        val s = (head - tail).coerceIn(0f, 1f)
                        val tx = ((tail + head) * 0.5f - 0.5f) * trackWidthPx
                        scaleX = s
                        translationX = if (dir.value == LayoutDirection.Rtl) -tx else tx
                        alpha = if (s <= 0f) 0f else 1f
                    }
                    .background(
                        if (color == Unspecified) Lens.colors.accent else color,
                        LensShape.Capsule,
                    )
            )
        }
    }
}

// --- ActivityIndicator ----------------------------------------------------------------------

/**
 * Stepped 8-spoke activity spinner, animated entirely in the hardware layer phase.
 *
 * The 8 rounded-cap spokes, fading around the ring, are recorded once (re-recording only on size or
 * theme color change); the ring steps one spoke at a time via layer rotation so ticking triggers
 * zero re-measures and zero draw re-recordings.
 */
@Ui
public fun ActivityIndicator(
    @Once modifier: Modifier = Modifier,
    @Once size: Dp = 20.dp,
    color: Int = Unspecified,
) {
    val phase = loopingPhase(period = SpinnerCyclePeriod, reducedMotionPhase = 0f)

    Canvas(
        modifier
            .size(size)
            .semantics { role = Role.ProgressIndicator }
            .graphicsLayer {
                rotation = (floor(phase.value * 8f).toInt() % 8) * 45f
            }
    ) {
        // Spoke 0 is the head; the ones behind it (counter-clockwise) fade.
        drawSpokes(if (color == Unspecified) Lens.colors.secondaryLabel else color) { spoke ->
            0.15f + 0.85f * (1f - ((SpinnerSpokes - spoke) % SpinnerSpokes) / 7f)
        }
    }
}

internal const val SpinnerSpokes: Int = 8

/**
 * The ring of [ActivityIndicator], clockwise from the top, each spoke as strong as [alphaOf] it.
 */
internal inline fun DrawScope.drawSpokes(color: Int, alphaOf: (spoke: Int) -> Float) {
    val rOuter = minOf(width, height) * 0.44f
    val rInner = rOuter * 0.48f
    val strokeWidth = (minOf(width, height) * 0.11f).coerceAtLeast(1.5f)
    for (i in 0 until SpinnerSpokes) {
        val a = ((color ushr 24) * alphaOf(i)).toInt().coerceIn(0, 255)
        if (a == 0) continue
        val angleRad = (-90.0 + i * 360.0 / SpinnerSpokes) * (PI / 180.0)
        val cosA = cos(angleRad).toFloat()
        val sinA = sin(angleRad).toFloat()
        drawLine(
            color = (color and 0x00FFFFFF) or (a shl 24),
            startX = centerX + cosA * rInner,
            startY = centerY + sinA * rInner,
            endX = centerX + cosA * rOuter,
            endY = centerY + sinA * rOuter,
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
        )
    }
}

// --- Checkbox (shadcn look on ToggleBase) ---------------------------------------------------

internal val LensDisabledFadeStyle: Style = style {
    disabled { alpha(0.4f) }
}

private val LensCheckboxBoxStyle: Style = style {
    shape(ContinuousCornerShape(CheckboxCornerRadius))
    background(0)
    border(1.5f.dp) { Lens.colors.gray } // 3:1 on every surface, so an empty control is seen
    selected {
        background { Lens.colors.primary }
        border(1.5f.dp) { Lens.colors.primary }
    }
}

/**
 * shadcn-styled checkbox over core's [CheckboxBase] (`ToggleBase` with [Role.Checkbox]): an 18 dp
 * rounded-4 dp box with a `border` outline that fills with [LensColors.primary] and draws an
 * animated [LensColors.primaryForeground] checkmark when checked.
 *
 * When [label] is provided, the label sits beside the box inside the same clickable target and
 * merges into the checkbox's accessibility node.
 */
@Ui
public fun Checkbox(
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once label: String? = null,
    @Once interaction: Interaction = Interaction(),
) {
    val progress = animateFloat(LensMotion.snappy) { if (checked) 1f else 0f }

    @Ui
    fun indicator() {
        Box(
            Modifier.size(18.dp).style(LensCheckboxBoxStyle, interaction).drawBehind {
                val p = progress.value
                if (p > 0f && !p.isNaN() && width > 0f && height > 0f) {
                    val f = p.coerceIn(0f, 1f)
                    val x0 = width * 0.22f
                    val y0 = height * 0.52f
                    val x1 = width * 0.42f
                    val y1 = height * 0.72f
                    val x2 = width * 0.78f
                    val y2 = height * 0.30f
                    val len1 = hypot(x1 - x0, y1 - y0)
                    val len2 = hypot(x2 - x1, y2 - y1)
                    val total = len1 + len2
                    if (total > 0f) {
                        val dist = f * total
                        val sw = 2.dp.toPx()
                        val col = Lens.colors.primaryForeground
                        val t1 = (dist / len1).coerceIn(0f, 1f)
                        drawLine(
                            col,
                            x0,
                            y0,
                            x0 + (x1 - x0) * t1,
                            y0 + (y1 - y0) * t1,
                            sw,
                            StrokeCap.Round,
                        )
                        if (dist > len1 && len2 > 0f) {
                            val t2 = ((dist - len1) / len2).coerceIn(0f, 1f)
                            drawLine(
                                col,
                                x1,
                                y1,
                                x1 + (x2 - x1) * t2,
                                y1 + (y2 - y1) * t2,
                                sw,
                                StrokeCap.Round,
                            )
                        }
                    }
                }
            }
        )
    }

    if (label == null) {
        CheckboxBase(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = modifier.size(36.dp).minimumTouchTarget(),
            style = LensDisabledFadeStyle,
            enabled = enabled,
            interaction = interaction,
        ) {
            indicator()
        }
    } else {
        CheckboxBase(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = modifier.padding(vertical = 6.dp).minimumTouchTarget(),
            style = LensDisabledFadeStyle,
            enabled = enabled,
            interaction = interaction,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                indicator()
                Text(label, style = Lens.typography.body)
            }
        }
    }
}

// --- RadioGroup & RadioItem (shadcn look on ToggleBase) -------------------------------------

private val LensRadioRingStyle: Style = style {
    shape(CircleShape)
    border(1.5f.dp) { Lens.colors.gray } // 3:1 on every surface, so an empty control is seen
    selected { border(1.5f.dp) { Lens.colors.primary } }
}

private val LensRadioDotStyle: Style = style {
    shape(CircleShape)
    background { Lens.colors.primary }
    scale(0f)
    alpha(0f)
    selected {
        scale(1f)
        alpha(1f)
    }
}

/**
 * A vertical group of mutually exclusive [RadioItem]s, wrapping core's [crow.ui.RadioGroup]
 * ([Role.RadioGroup]) with Lens spacing. Exclusivity is owned by the caller's state.
 */
@Ui
public fun RadioGroup(
    @Once modifier: Modifier = Modifier,
    content: @Ui () -> Unit,
) {
    crow.ui.RadioGroup(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

/**
 * shadcn-styled radio item over core's [RadioButtonBase] (`ToggleBase` with [Role.RadioButton]): an
 * 18 dp circular ring (`border`, turning `primary` when [selected]) with an 8 dp `primary` inner
 * dot that springs in when [selected]. Place options inside [RadioGroup].
 *
 * A [description] explains the option in smaller text under its [label], inside the same target.
 */
@Ui
public fun RadioItem(
    selected: Boolean,
    @Once onClick: () -> Unit,
    @Once label: String? = null,
    @Once modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @Once interaction: Interaction = Interaction(),
    description: String? = null,
) {
    @Ui
    fun ring() {
        Box(
            Modifier.size(18.dp).style(LensRadioRingStyle, interaction),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(8.dp).style(LensRadioDotStyle, interaction))
        }
    }

    if (label == null) {
        RadioButtonBase(
            selected = selected,
            onClick = onClick,
            modifier = modifier.size(36.dp).minimumTouchTarget(),
            style = LensDisabledFadeStyle,
            enabled = enabled,
            interaction = interaction,
        ) {
            ring()
        }
    } else {
        RadioButtonBase(
            selected = selected,
            onClick = onClick,
            modifier = modifier.padding(vertical = 6.dp).minimumTouchTarget(),
            style = LensDisabledFadeStyle,
            enabled = enabled,
            interaction = interaction,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ring()
                Column {
                    Text(label, style = Lens.typography.body)
                    if (description != null)
                        Text(
                            description.orEmpty(),
                            style = Lens.typography.footnote,
                            color = Lens.colors.secondaryLabel,
                        )
                }
            }
        }
    }
}
