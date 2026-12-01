package crow.material3

import crow.color.withAlpha
import crow.motion.animateFloat
import crow.runtime.Once
import crow.runtime.Ui
import crow.style.Interaction
import crow.style.LocalMotionScheme
import crow.ui.Alignment
import crow.ui.AnchorRef
import crow.ui.Box
import crow.ui.Dp
import crow.ui.DrawPath
import crow.ui.FocusPolicy
import crow.ui.LocalOverlay
import crow.ui.Modifier
import crow.ui.OverlayProperties
import crow.ui.PopupAlignment
import crow.ui.PopupBase
import crow.ui.PopupSide
import crow.ui.RangeSliderBase
import crow.ui.RoundedCornerShape
import crow.ui.Shape
import crow.ui.SliderBase
import crow.ui.Text
import crow.ui.Unspecified
import crow.ui.anchor
import crow.ui.background
import crow.ui.defaultMinSize
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.minimumTouchTarget
import crow.ui.padding
import crow.ui.size

private val PillShape: Shape = RoundedCornerShape(999.dp)

private val ValueLabelOverlayProperties: OverlayProperties =
    OverlayProperties(
        modal = false,
        dismissOnBack = false,
        dismissOnOutsideTap = false,
        consumeOutsideTaps = false,
        dismissOnEscape = false,
        focusPolicy = FocusPolicy.None,
        tier = crow.ui.OverlayTier.BalloonOrTooltip,
    )

/**
 * Color overrides for a Material 3 [Slider].
 *
 * Any property left as [Unspecified] resolves live from [MaterialTheme.colorScheme] inside tracked
 * draw scopes, so theme switches (light/dark, dynamic color) recolor the slider in place without
 * remounting. Use [SliderDefaults.colors] to construct an instance with selective overrides.
 *
 * @param thumbColor Handle ARGB color when enabled (`primary` when [Unspecified]).
 * @param activeTrackColor Active track ARGB color when enabled (`primary` when [Unspecified]).
 * @param activeTickColor Stop indicator ARGB color on the active track when enabled
 *   (`secondaryContainer` when [Unspecified]).
 * @param inactiveTrackColor Inactive track ARGB color when enabled (`secondaryContainer` when
 *   [Unspecified]).
 * @param inactiveTickColor Stop indicator ARGB color on the inactive track when enabled (`primary`
 *   when [Unspecified]).
 * @param disabledThumbColor Handle ARGB color when disabled (`onSurface` at 38% when
 *   [Unspecified]).
 * @param disabledActiveTrackColor Active track ARGB color when disabled (`onSurface` at 38% when
 *   [Unspecified]).
 * @param disabledActiveTickColor Stop indicator ARGB color on the active track when disabled
 *   (`inverseOnSurface` at 38% when [Unspecified]).
 * @param disabledInactiveTrackColor Inactive track ARGB color when disabled (`onSurface` at 12%
 *   when [Unspecified]).
 * @param disabledInactiveTickColor Stop indicator ARGB color on the inactive track when disabled
 *   (`onSurface` at 38% when [Unspecified]).
 */
public class SliderColors(
    public val thumbColor: Int = Unspecified,
    public val activeTrackColor: Int = Unspecified,
    public val activeTickColor: Int = Unspecified,
    public val inactiveTrackColor: Int = Unspecified,
    public val inactiveTickColor: Int = Unspecified,
    public val disabledThumbColor: Int = Unspecified,
    public val disabledActiveTrackColor: Int = Unspecified,
    public val disabledActiveTickColor: Int = Unspecified,
    public val disabledInactiveTrackColor: Int = Unspecified,
    public val disabledInactiveTickColor: Int = Unspecified,
) {
    /** Returns a copy of these colors, overriding only the supplied values. */
    public fun copy(
        thumbColor: Int = this.thumbColor,
        activeTrackColor: Int = this.activeTrackColor,
        activeTickColor: Int = this.activeTickColor,
        inactiveTrackColor: Int = this.inactiveTrackColor,
        inactiveTickColor: Int = this.inactiveTickColor,
        disabledThumbColor: Int = this.disabledThumbColor,
        disabledActiveTrackColor: Int = this.disabledActiveTrackColor,
        disabledActiveTickColor: Int = this.disabledActiveTickColor,
        disabledInactiveTrackColor: Int = this.disabledInactiveTrackColor,
        disabledInactiveTickColor: Int = this.disabledInactiveTickColor,
    ): SliderColors =
        SliderColors(
            thumbColor = thumbColor,
            activeTrackColor = activeTrackColor,
            activeTickColor = activeTickColor,
            inactiveTrackColor = inactiveTrackColor,
            inactiveTickColor = inactiveTickColor,
            disabledThumbColor = disabledThumbColor,
            disabledActiveTrackColor = disabledActiveTrackColor,
            disabledActiveTickColor = disabledActiveTickColor,
            disabledInactiveTrackColor = disabledInactiveTrackColor,
            disabledInactiveTickColor = disabledInactiveTickColor,
        )

    internal fun resolveThumbColor(scheme: ColorScheme, enabled: Boolean): Int =
        if (enabled) {
            if (thumbColor == Unspecified) scheme.primary else thumbColor
        } else {
            if (disabledThumbColor == Unspecified)
                scheme.onSurface.withAlpha(DISABLED_CONTENT_ALPHA)
            else disabledThumbColor
        }

    internal fun resolveActiveTrackColor(scheme: ColorScheme, enabled: Boolean): Int =
        if (enabled) {
            if (activeTrackColor == Unspecified) scheme.primary else activeTrackColor
        } else {
            if (disabledActiveTrackColor == Unspecified)
                scheme.onSurface.withAlpha(DISABLED_CONTENT_ALPHA)
            else disabledActiveTrackColor
        }

    internal fun resolveInactiveTrackColor(scheme: ColorScheme, enabled: Boolean): Int =
        if (enabled) {
            if (inactiveTrackColor == Unspecified) scheme.secondaryContainer else inactiveTrackColor
        } else {
            if (disabledInactiveTrackColor == Unspecified)
                scheme.onSurface.withAlpha(DISABLED_TRACK_ALPHA)
            else disabledInactiveTrackColor
        }

    internal fun resolveActiveTickColor(scheme: ColorScheme, enabled: Boolean): Int =
        if (enabled) {
            if (activeTickColor == Unspecified) scheme.secondaryContainer else activeTickColor
        } else {
            if (disabledActiveTickColor == Unspecified)
                scheme.inverseOnSurface.withAlpha(DISABLED_CONTENT_ALPHA)
            else disabledActiveTickColor
        }

    internal fun resolveInactiveTickColor(scheme: ColorScheme, enabled: Boolean): Int =
        if (enabled) {
            if (inactiveTickColor == Unspecified) scheme.primary else inactiveTickColor
        } else {
            if (disabledInactiveTickColor == Unspecified)
                scheme.onSurface.withAlpha(DISABLED_CONTENT_ALPHA)
            else disabledInactiveTickColor
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SliderColors) return false
        return thumbColor == other.thumbColor &&
            activeTrackColor == other.activeTrackColor &&
            activeTickColor == other.activeTickColor &&
            inactiveTrackColor == other.inactiveTrackColor &&
            inactiveTickColor == other.inactiveTickColor &&
            disabledThumbColor == other.disabledThumbColor &&
            disabledActiveTrackColor == other.disabledActiveTrackColor &&
            disabledActiveTickColor == other.disabledActiveTickColor &&
            disabledInactiveTrackColor == other.disabledInactiveTrackColor &&
            disabledInactiveTickColor == other.disabledInactiveTickColor
    }

    override fun hashCode(): Int {
        var result = thumbColor
        result = 31 * result + activeTrackColor
        result = 31 * result + activeTickColor
        result = 31 * result + inactiveTrackColor
        result = 31 * result + inactiveTickColor
        result = 31 * result + disabledThumbColor
        result = 31 * result + disabledActiveTrackColor
        result = 31 * result + disabledActiveTickColor
        result = 31 * result + disabledInactiveTrackColor
        result = 31 * result + disabledInactiveTickColor
        return result
    }

    private companion object {
        const val DISABLED_CONTENT_ALPHA: Float = 0.38f
        const val DISABLED_TRACK_ALPHA: Float = 0.12f
    }
}

/**
 * Default measurements and color factory for Material 3's 2024 [Slider].
 *
 * All dimensions match the updated Material 3 slider specification: a 16 dp track with pill ends
 * and 2 dp inner corners flanking a 6 dp gap on each side of a 4 × 44 dp handle that narrows to 2
 * dp while pressed or dragged, with 4 dp stop indicator dots and an `inverseSurface` value label
 * bubble above the handle.
 */
public object SliderDefaults {
    /** Height of the active and inactive track segments (Material 3 2024 spec: 16 dp). */
    public val TrackHeight: Dp = 16.dp

    /** Corner radius of the track edges facing the handle gap (Material 3 2024 spec: 2 dp). */
    public val TrackInsideCornerSize: Dp = 2.dp

    /** Resting width of the vertical handle (Material 3 2024 spec: 4 dp). */
    public val ThumbWidth: Dp = 4.dp

    /** Narrowed handle width while pressed or dragged (Material 3 2024 spec: 2 dp). */
    public val ThumbPressedWidth: Dp = 2.dp

    /** Height of the vertical handle and minimum slider height (Material 3 2024 spec: 44 dp). */
    public val ThumbHeight: Dp = 44.dp

    /** Clear gap cut out of the track on each side of the handle (Material 3 2024 spec: 6 dp). */
    public val ThumbTrackGapSize: Dp = 6.dp

    /**
     * Diameter of stop indicator dots at each step and at the track's end (Material 3 2024 spec: 4
     * dp).
     */
    public val StopIndicatorSize: Dp = 4.dp

    /** Minimum width and height of the value label bubble (Material 3 2024 spec: 28 dp). */
    public val ValueLabelMinSize: Dp = 28.dp

    /** Vertical gap between the top of the handle and the value label bubble. */
    public val ValueLabelGap: Dp = 4.dp

    /**
     * Creates a [SliderColors] whose unspecified roles resolve live from
     * [MaterialTheme.colorScheme] per the Material 3 2024 specification:
     * - active track & handle: `primary`
     * - inactive track: `secondaryContainer`
     * - active stop indicator: `secondaryContainer`
     * - inactive stop indicator: `primary`
     * - disabled handle & active track: `onSurface` at 38%
     * - disabled inactive track: `onSurface` at 12%
     * - disabled active stop indicator: `inverseOnSurface` at 38%
     * - disabled inactive stop indicator: `onSurface` at 38%
     */
    public fun colors(
        thumbColor: Int = Unspecified,
        activeTrackColor: Int = Unspecified,
        activeTickColor: Int = Unspecified,
        inactiveTrackColor: Int = Unspecified,
        inactiveTickColor: Int = Unspecified,
        disabledThumbColor: Int = Unspecified,
        disabledActiveTrackColor: Int = Unspecified,
        disabledActiveTickColor: Int = Unspecified,
        disabledInactiveTrackColor: Int = Unspecified,
        disabledInactiveTickColor: Int = Unspecified,
    ): SliderColors =
        SliderColors(
            thumbColor = thumbColor,
            activeTrackColor = activeTrackColor,
            activeTickColor = activeTickColor,
            inactiveTrackColor = inactiveTrackColor,
            inactiveTickColor = inactiveTickColor,
            disabledThumbColor = disabledThumbColor,
            disabledActiveTrackColor = disabledActiveTrackColor,
            disabledActiveTickColor = disabledActiveTickColor,
            disabledInactiveTrackColor = disabledInactiveTrackColor,
            disabledInactiveTickColor = disabledInactiveTickColor,
        )
}

/**
 * Reusable path and corner-radii buffers for [Slider]'s track so drawing in `drawBehind` allocates
 * nothing per frame during drags.
 */
private class SliderTrackPaths {
    val activePath = DrawPath()
    val inactivePath = DrawPath()
}

/**
 * Material 3 (2024) horizontal slider built over core's headless [SliderBase].
 *
 * Renders a 16 dp track with pill outer ends and 2 dp inner corners split around a 6 dp gap on both
 * sides of a 4 × 44 dp handle that narrows smoothly to 2 dp while pressed or dragged. Stop
 * indicator dots (4 dp) appear at each discrete stop (and at the track's end for continuous
 * sliders) in the opposite track part's color.
 *
 * The track and handle draw in tracked `drawBehind` blocks while [SliderBase] positions the handle
 * in the layer phase, so dragging a slider without a [valueLabel] triggers zero layout requests.
 * When [valueLabel] is provided, an `inverseSurface` pill bubble with `labelLarge` text floats
 * above the handle while dragging through [PopupBase] (in the host view's overlay layer) so it is
 * never clipped by parent containers.
 *
 * Pointer drags, tap-to-seek, hardware keys (arrow keys, Page Up/Down, Home/End), and TalkBack's
 * adjustable range actions are all inherited from [SliderBase].
 *
 * @param value Current slider value (live, caller-owned state).
 * @param onValueChange Called with the clamped (and snapped, when [steps] > 0) value as the user
 *   interacts with the slider (`@Once`).
 * @param modifier Layout and sizing modifier for the slider's interactive bounds (`@Once`).
 * @param enabled Whether interaction is active; disabled sliders dim per the M3 spec and ignore
 *   touches and keys (live).
 * @param valueRange Inclusive `[start, endInclusive]` range of valid values (`@Once`).
 * @param steps Number of intermediate discrete stops strictly between the endpoints (`0` for
 *   continuous). Must be `>= 0` (`@Once`).
 * @param onValueChangeFinished Optional callback invoked when a drag, key step, or accessibility
 *   adjustment finishes (`@Once`).
 * @param interaction Shared interaction state observed for pressed, dragged, and disabled states
 *   (`@Once`).
 * @param colors Color overrides; unspecified roles follow [MaterialTheme.colorScheme] live
 *   (`@Once`).
 * @param valueLabel Optional formatter for the value indicator bubble shown above the handle while
 *   dragging. Omit (`null`) to show no bubble (`@Once`).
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
    @Once colors: SliderColors = SliderDefaults.colors(),
    @Once valueLabel: ((Float) -> String)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val motion = LocalMotionScheme.current
    val trackPaths = SliderTrackPaths()
    val thumbAnchor = if (valueLabel != null) AnchorRef() else null

    // Handle narrows from 4 dp to 2 dp while pressed or dragged, purely in the draw phase so the
    // thumb's 4 dp layout slot never changes and dragging triggers zero layout requests.
    val handleWidthDp =
        animateFloat(spring = motion.spatial) {
            val active =
                enabled &&
                    (interaction.has(Interaction.DRAGGED) || interaction.has(Interaction.PRESSED))
            if (active) SliderDefaults.ThumbPressedWidth.value else SliderDefaults.ThumbWidth.value
        }

    SliderBase(
        value = value,
        onValueChange = onValueChange,
        modifier =
            modifier.defaultMinSize(minHeight = SliderDefaults.ThumbHeight).minimumTouchTarget(),
        enabled = enabled,
        valueRange = valueRange,
        steps = steps,
        onValueChangeFinished = onValueChangeFinished,
        interaction = interaction,
        track = { fraction ->
            Box(
                Modifier.fillMaxWidth().height(SliderDefaults.TrackHeight).drawBehind {
                    if (width <= 0f || height <= 0f) return@drawBehind
                    val isEnabled = enabled
                    val outerRadius = height * 0.5f
                    val innerRadius =
                        SliderDefaults.TrackInsideCornerSize.toPx().coerceAtMost(outerRadius)
                    val thumbSlotW = SliderDefaults.ThumbWidth.toPx()
                    val travel = (width - thumbSlotW).coerceAtLeast(0f)
                    val f = fraction().coerceIn(0f, 1f)
                    val rtl = isRtl
                    val handleCenterX =
                        if (rtl) width - thumbSlotW * 0.5f - f * travel
                        else thumbSlotW * 0.5f + f * travel
                    val currentHandleHalfW = handleWidthDp.value * density * 0.5f
                    val gapPx = SliderDefaults.ThumbTrackGapSize.toPx()

                    val leftSegRight =
                        (handleCenterX - currentHandleHalfW - gapPx).coerceAtMost(width)
                    val rightSegLeft =
                        (handleCenterX + currentHandleHalfW + gapPx).coerceAtLeast(0f)
                    val activeColor = colors.resolveActiveTrackColor(scheme, isEnabled)
                    val inactiveColor = colors.resolveInactiveTrackColor(scheme, isEnabled)

                    if (leftSegRight > 0f) {
                        val path = if (rtl) trackPaths.inactivePath else trackPaths.activePath
                        path.reset()
                        path.addRoundRect(
                            left = 0f,
                            top = 0f,
                            right = leftSegRight,
                            bottom = height,
                            topLeftRadius = outerRadius,
                            topRightRadius = innerRadius,
                            bottomRightRadius = innerRadius,
                            bottomLeftRadius = outerRadius,
                        )
                        drawPath(path, if (rtl) inactiveColor else activeColor)
                    }

                    if (rightSegLeft < width) {
                        val path = if (rtl) trackPaths.activePath else trackPaths.inactivePath
                        path.reset()
                        path.addRoundRect(
                            left = rightSegLeft,
                            top = 0f,
                            right = width,
                            bottom = height,
                            topLeftRadius = innerRadius,
                            topRightRadius = outerRadius,
                            bottomRightRadius = outerRadius,
                            bottomLeftRadius = innerRadius,
                        )
                        drawPath(path, if (rtl) activeColor else inactiveColor)
                    }

                    // Stop indicators: 4 dp dots concentric with the rounded ends, at every
                    // discrete stop when steps > 0, or at the track's end for continuous sliders.
                    val stopRadius = SliderDefaults.StopIndicatorSize.toPx() * 0.5f
                    val cy = height * 0.5f
                    val startX = outerRadius
                    val endX = width - outerRadius
                    if (endX >= startX) {
                        val activeTick = colors.resolveActiveTickColor(scheme, isEnabled)
                        val inactiveTick = colors.resolveInactiveTickColor(scheme, isEnabled)
                        if (steps > 0) {
                            val intervals = steps + 1
                            val spanX = endX - startX
                            for (i in 0..intervals) {
                                val cx =
                                    if (rtl) endX - (spanX * i) / intervals
                                    else startX + (spanX * i) / intervals
                                val inLeft = cx + stopRadius <= leftSegRight
                                val inRight = cx - stopRadius >= rightSegLeft
                                when {
                                    if (rtl) inRight else inLeft ->
                                        drawCircle(
                                            activeTick,
                                            radius = stopRadius,
                                            centerX = cx,
                                            centerY = cy,
                                        )
                                    if (rtl) inLeft else inRight ->
                                        drawCircle(
                                            inactiveTick,
                                            radius = stopRadius,
                                            centerX = cx,
                                            centerY = cy,
                                        )
                                }
                            }
                        } else if (rtl) {
                            if (startX + stopRadius <= leftSegRight) {
                                drawCircle(
                                    inactiveTick,
                                    radius = stopRadius,
                                    centerX = startX,
                                    centerY = cy,
                                )
                            }
                        } else if (endX - stopRadius >= rightSegLeft) {
                            drawCircle(
                                inactiveTick,
                                radius = stopRadius,
                                centerX = endX,
                                centerY = cy,
                            )
                        }
                    }
                }
            )
        },
        thumb = {
            val baseThumbModifier =
                Modifier.size(SliderDefaults.ThumbWidth, SliderDefaults.ThumbHeight).drawBehind {
                    val handleW = (handleWidthDp.value * density).coerceIn(1f, width)
                    val left = (width - handleW) * 0.5f
                    drawRoundRect(
                        color = colors.resolveThumbColor(scheme, enabled),
                        cornerRadius = handleW * 0.5f,
                        left = left,
                        top = 0f,
                        right = left + handleW,
                        bottom = height,
                    )
                }
            Box(
                if (thumbAnchor != null) baseThumbModifier.anchor(thumbAnchor)
                else baseThumbModifier
            )
        },
    )

    if (valueLabel != null && thumbAnchor != null) {
        PopupBase(
            open =
                enabled &&
                    (interaction.has(Interaction.DRAGGED) ||
                        interaction.has(Interaction.PRESSED) ||
                        interaction.has(Interaction.FOCUS_VISIBLE)),
            anchor = thumbAnchor,
            onDismissRequest = {},
            side = PopupSide.Above,
            alignment = PopupAlignment.Center,
            gap = SliderDefaults.ValueLabelGap,
            properties = ValueLabelOverlayProperties,
            transition = {
                Modifier
            }, // Draws its own motion from the overlay's progress below, so no default transition
               // stacks on it.
        ) {
            val overlay = LocalOverlay.current
            val scheme = MaterialTheme.colorScheme
            Box(
                Modifier.graphicsLayer {
                        val p = overlay?.progress?.value?.coerceIn(0f, 1f) ?: 1f
                        alpha = p
                        val s = 0.8f + 0.2f * p
                        scaleX = s
                        scaleY = s
                    }
                    .defaultMinSize(
                        minWidth = SliderDefaults.ValueLabelMinSize,
                        minHeight = SliderDefaults.ValueLabelMinSize,
                    )
                    .background(scheme.inverseSurface, PillShape)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = valueLabel(value),
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.inverseOnSurface,
                )
            }
        }
    }
}

/**
 * Reusable path buffers for [RangeSlider]'s three track segments so drawing in `drawBehind`
 * allocates nothing per frame during drags.
 */
private class RangeSliderTrackPaths {
    val leftInactivePath = DrawPath()
    val activePath = DrawPath()
    val rightInactivePath = DrawPath()
}

/**
 * Material 3 (2024) horizontal two-thumb range slider built over core's headless [RangeSliderBase].
 *
 * Renders a 16 dp 3-segment track — left inactive, middle active between the two handles, and right
 * inactive — with pill outer ends and 2 dp inner corners flanking a 6 dp gap around each 4 × 44 dp
 * handle. Each handle narrows independently to 2 dp while pressed or dragged (bound to
 * [startInteraction] and [endInteraction]). Stop indicator dots (4 dp) appear at each discrete stop
 * (or at the inactive outer track ends for continuous sliders) in the opposite track part's color.
 *
 * The track and handles draw in tracked `drawBehind` blocks while [RangeSliderBase] positions both
 * handles in the layer phase, so dragging a range slider without a [valueLabel] triggers zero
 * layout requests. When [valueLabel] is provided, two independent `inverseSurface` pill bubbles
 * float above the active handle via [PopupBase] while that handle is pressed, dragged, or focused
 * with keyboard navigation.
 *
 * Pointer drags (including deferred tie-breaking on coincident thumbs), hardware keys (`Tab`
 * between handles, arrows, Page Up/Down, Home/End), RTL mirroring, and TalkBack live-bounded range
 * semantics are inherited from [RangeSliderBase].
 *
 * @param value Current `[start, endInclusive]` range (live, caller-owned state).
 * @param onValueChange Called with the updated clamped/snapped range as either handle moves
 *   (`@Once`).
 * @param modifier Layout and sizing modifier for the slider's interactive bounds (`@Once`).
 * @param enabled Whether interaction is active; disabled sliders dim per the M3 spec and ignore
 *   touches and keys (live).
 * @param valueRange Inclusive `[start, endInclusive]` range of valid values (`@Once`).
 * @param steps Number of intermediate discrete stops strictly between the endpoints (`0` for
 *   continuous). Must be `>= 0` (`@Once`).
 * @param onValueChangeFinished Optional callback invoked when a drag, key step, or accessibility
 *   adjustment finishes (`@Once`).
 * @param startInteraction Shared interaction state observed for the start handle (`@Once`).
 * @param endInteraction Shared interaction state observed for the end handle (`@Once`).
 * @param colors Color overrides; unspecified roles follow [MaterialTheme.colorScheme] live
 *   (`@Once`).
 * @param valueLabel Optional formatter for the value indicator bubbles shown above each handle
 *   while pressed, dragged, or keyboard-focused. Omit (`null`) to show no bubbles (`@Once`).
 * @param startContentDescription Accessibility label for the start handle, or `null` to omit
 *   (`@Once`).
 * @param endContentDescription Accessibility label for the end handle, or `null` to omit (`@Once`).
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
    @Once colors: SliderColors = SliderDefaults.colors(),
    @Once valueLabel: ((Float) -> String)? = null,
    @Once startContentDescription: String? = "Range start",
    @Once endContentDescription: String? = "Range end",
) {
    val scheme = MaterialTheme.colorScheme
    val motion = LocalMotionScheme.current
    val trackPaths = RangeSliderTrackPaths()
    val startThumbAnchor = if (valueLabel != null) AnchorRef() else null
    val endThumbAnchor = if (valueLabel != null) AnchorRef() else null

    // Each handle narrows independently from 4 dp to 2 dp while pressed or dragged, purely in the
    // draw phase so its 4 dp layout slot never changes and dragging triggers zero layout requests.
    val startHandleWidthDp =
        animateFloat(spring = motion.spatial) {
            val active =
                enabled &&
                    (startInteraction.has(Interaction.DRAGGED) ||
                        startInteraction.has(Interaction.PRESSED))
            if (active) SliderDefaults.ThumbPressedWidth.value else SliderDefaults.ThumbWidth.value
        }
    val endHandleWidthDp =
        animateFloat(spring = motion.spatial) {
            val active =
                enabled &&
                    (endInteraction.has(Interaction.DRAGGED) ||
                        endInteraction.has(Interaction.PRESSED))
            if (active) SliderDefaults.ThumbPressedWidth.value else SliderDefaults.ThumbWidth.value
        }

    RangeSliderBase(
        value = value,
        onValueChange = onValueChange,
        modifier =
            modifier.defaultMinSize(minHeight = SliderDefaults.ThumbHeight).minimumTouchTarget(),
        enabled = enabled,
        valueRange = valueRange,
        steps = steps,
        onValueChangeFinished = onValueChangeFinished,
        startInteraction = startInteraction,
        endInteraction = endInteraction,
        startContentDescription = startContentDescription,
        endContentDescription = endContentDescription,
        track = { startFraction, endFraction ->
            Box(
                Modifier.fillMaxWidth().height(SliderDefaults.TrackHeight).drawBehind {
                    if (width <= 0f || height <= 0f) return@drawBehind
                    val isEnabled = enabled
                    val outerRadius = height * 0.5f
                    val innerRadius =
                        SliderDefaults.TrackInsideCornerSize.toPx().coerceAtMost(outerRadius)
                    val thumbSlotW = SliderDefaults.ThumbWidth.toPx()
                    val travel = (width - thumbSlotW).coerceAtLeast(0f)
                    val sf = startFraction().coerceIn(0f, 1f)
                    val ef = endFraction().coerceIn(sf, 1f)
                    val rtl = isRtl
                    val startCenterX =
                        if (rtl) width - thumbSlotW * 0.5f - sf * travel
                        else thumbSlotW * 0.5f + sf * travel
                    val endCenterX =
                        if (rtl) width - thumbSlotW * 0.5f - ef * travel
                        else thumbSlotW * 0.5f + ef * travel
                    val startHalfW = startHandleWidthDp.value * density * 0.5f
                    val endHalfW = endHandleWidthDp.value * density * 0.5f
                    val leftCenterX = if (rtl) endCenterX else startCenterX
                    val rightCenterX = if (rtl) startCenterX else endCenterX
                    val leftHalfW = if (rtl) endHalfW else startHalfW
                    val rightHalfW = if (rtl) startHalfW else endHalfW
                    val gapPx = SliderDefaults.ThumbTrackGapSize.toPx()

                    val leftInactiveRight = (leftCenterX - leftHalfW - gapPx).coerceAtMost(width)
                    val activeLeft = (leftCenterX + leftHalfW + gapPx).coerceAtLeast(0f)
                    val activeRight = (rightCenterX - rightHalfW - gapPx).coerceAtMost(width)
                    val rightInactiveLeft = (rightCenterX + rightHalfW + gapPx).coerceAtLeast(0f)

                    val inactiveColor = colors.resolveInactiveTrackColor(scheme, isEnabled)
                    val activeColor = colors.resolveActiveTrackColor(scheme, isEnabled)

                    if (leftInactiveRight > 0f) {
                        trackPaths.leftInactivePath.reset()
                        trackPaths.leftInactivePath.addRoundRect(
                            left = 0f,
                            top = 0f,
                            right = leftInactiveRight,
                            bottom = height,
                            topLeftRadius = outerRadius,
                            topRightRadius = innerRadius,
                            bottomRightRadius = innerRadius,
                            bottomLeftRadius = outerRadius,
                        )
                        drawPath(trackPaths.leftInactivePath, inactiveColor)
                    }

                    if (activeRight > activeLeft) {
                        trackPaths.activePath.reset()
                        trackPaths.activePath.addRoundRect(
                            left = activeLeft,
                            top = 0f,
                            right = activeRight,
                            bottom = height,
                            topLeftRadius = innerRadius,
                            topRightRadius = innerRadius,
                            bottomRightRadius = innerRadius,
                            bottomLeftRadius = innerRadius,
                        )
                        drawPath(trackPaths.activePath, activeColor)
                    }

                    if (rightInactiveLeft < width) {
                        trackPaths.rightInactivePath.reset()
                        trackPaths.rightInactivePath.addRoundRect(
                            left = rightInactiveLeft,
                            top = 0f,
                            right = width,
                            bottom = height,
                            topLeftRadius = innerRadius,
                            topRightRadius = outerRadius,
                            bottomRightRadius = outerRadius,
                            bottomLeftRadius = innerRadius,
                        )
                        drawPath(trackPaths.rightInactivePath, inactiveColor)
                    }

                    // Stop indicators: 4 dp dots concentric with the rounded ends, at every
                    // discrete stop when steps > 0, or at exposed inactive ends when continuous.
                    val stopRadius = SliderDefaults.StopIndicatorSize.toPx() * 0.5f
                    val cy = height * 0.5f
                    val startX = outerRadius
                    val endX = width - outerRadius
                    if (endX >= startX) {
                        val activeTick = colors.resolveActiveTickColor(scheme, isEnabled)
                        val inactiveTick = colors.resolveInactiveTickColor(scheme, isEnabled)
                        if (steps > 0) {
                            val intervals = steps + 1
                            val spanX = endX - startX
                            for (i in 0..intervals) {
                                val cx = startX + (spanX * i) / intervals
                                when {
                                    cx - stopRadius >= activeLeft &&
                                        cx + stopRadius <= activeRight ->
                                        drawCircle(
                                            activeTick,
                                            radius = stopRadius,
                                            centerX = cx,
                                            centerY = cy,
                                        )
                                    cx + stopRadius <= leftInactiveRight ||
                                        cx - stopRadius >= rightInactiveLeft ->
                                        drawCircle(
                                            inactiveTick,
                                            radius = stopRadius,
                                            centerX = cx,
                                            centerY = cy,
                                        )
                                }
                            }
                        } else {
                            if (startX + stopRadius <= leftInactiveRight) {
                                drawCircle(
                                    inactiveTick,
                                    radius = stopRadius,
                                    centerX = startX,
                                    centerY = cy,
                                )
                            }
                            if (endX - stopRadius >= rightInactiveLeft) {
                                drawCircle(
                                    inactiveTick,
                                    radius = stopRadius,
                                    centerX = endX,
                                    centerY = cy,
                                )
                            }
                        }
                    }
                }
            )
        },
        startThumb = {
            val baseThumbModifier =
                Modifier.size(SliderDefaults.ThumbWidth, SliderDefaults.ThumbHeight).drawBehind {
                    val handleW = (startHandleWidthDp.value * density).coerceIn(1f, width)
                    val left = (width - handleW) * 0.5f
                    drawRoundRect(
                        color = colors.resolveThumbColor(scheme, enabled),
                        cornerRadius = handleW * 0.5f,
                        left = left,
                        top = 0f,
                        right = left + handleW,
                        bottom = height,
                    )
                }
            Box(
                if (startThumbAnchor != null) baseThumbModifier.anchor(startThumbAnchor)
                else baseThumbModifier
            )
        },
        endThumb = {
            val baseThumbModifier =
                Modifier.size(SliderDefaults.ThumbWidth, SliderDefaults.ThumbHeight).drawBehind {
                    val handleW = (endHandleWidthDp.value * density).coerceIn(1f, width)
                    val left = (width - handleW) * 0.5f
                    drawRoundRect(
                        color = colors.resolveThumbColor(scheme, enabled),
                        cornerRadius = handleW * 0.5f,
                        left = left,
                        top = 0f,
                        right = left + handleW,
                        bottom = height,
                    )
                }
            Box(
                if (endThumbAnchor != null) baseThumbModifier.anchor(endThumbAnchor)
                else baseThumbModifier
            )
        },
    )

    if (valueLabel != null && startThumbAnchor != null && endThumbAnchor != null) {
        RangeValueLabelPopup(
            open =
                enabled &&
                    (startInteraction.has(Interaction.DRAGGED) ||
                        startInteraction.has(Interaction.PRESSED) ||
                        startInteraction.has(Interaction.FOCUS_VISIBLE)),
            anchor = startThumbAnchor,
            text = valueLabel(value.start),
        )
        RangeValueLabelPopup(
            open =
                enabled &&
                    (endInteraction.has(Interaction.DRAGGED) ||
                        endInteraction.has(Interaction.PRESSED) ||
                        endInteraction.has(Interaction.FOCUS_VISIBLE)),
            anchor = endThumbAnchor,
            text = valueLabel(value.endInclusive),
        )
    }
}

@Ui
private fun RangeValueLabelPopup(
    open: Boolean,
    @Once anchor: AnchorRef,
    text: String,
) {
    PopupBase(
        open = open,
        anchor = anchor,
        onDismissRequest = {},
        side = PopupSide.Above,
        alignment = PopupAlignment.Center,
        gap = SliderDefaults.ValueLabelGap,
        properties = ValueLabelOverlayProperties,
        transition = {
            Modifier
        }, // Draws its own motion from the overlay's progress below, so no default transition
           // stacks on it.
    ) {
        val overlay = LocalOverlay.current
        val scheme = MaterialTheme.colorScheme
        Box(
            Modifier.graphicsLayer {
                    val p = overlay?.progress?.value?.coerceIn(0f, 1f) ?: 1f
                    alpha = p
                    val s = 0.8f + 0.2f * p
                    scaleX = s
                    scaleY = s
                }
                .defaultMinSize(
                    minWidth = SliderDefaults.ValueLabelMinSize,
                    minHeight = SliderDefaults.ValueLabelMinSize,
                )
                .background(scheme.inverseSurface, PillShape)
                .padding(horizontal = 10.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                color = scheme.inverseOnSurface,
            )
        }
    }
}
