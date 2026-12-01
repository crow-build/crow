package crow.material3

import crow.color.withAlpha
import crow.motion.Motion
import crow.ui.Dp
import crow.ui.DrawScope
import crow.ui.Indication
import crow.ui.InteractionState
import crow.ui.Unspecified
import crow.ui.dp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Material 3 ripple constants: state-layer opacities, bounded extra radius, and animation durations
 * from the Material 3 specification.
 */
public object RippleDefaults {
    /** Ripple wave opacity while pressed (Material 3 spec: 10%). */
    public const val PressedAlpha: Float = 0.10f

    /** State-layer opacity while hovered (Material 3 spec: 8%). */
    public const val HoveredAlpha: Float = 0.08f

    /** State-layer opacity while focused (Material 3 spec: 10%). */
    public const val FocusedAlpha: Float = 0.10f

    /** State-layer opacity while dragged (Material 3 spec: 16%). */
    public const val DraggedAlpha: Float = 0.16f

    /** Extra radius added to the half-diagonal for bounded ripples so corners fill completely. */
    public val BoundedExtraRadius: Dp = 10.dp

    /** Duration of the ripple's initial fade-in (75 ms). */
    public const val FadeInDurationSeconds: Float = 0.075f

    /** Duration of the ripple's radius and center expansion (225 ms). */
    public const val RadiusDurationSeconds: Float = 0.225f

    /** Duration of the ripple's fade-out after release (150 ms). */
    public const val FadeOutDurationSeconds: Float = 0.150f

    /** Duration of hover and focus state-layer fade-in (150 ms). */
    public const val StateLayerDurationSeconds: Float = 0.150f
}

/**
 * Creates a Material 3 ripple [Indication] (Compose's `ripple(bounded, radius, color)`).
 *
 * Draws entirely in the draw phase (`DrawScope`): the ripple expands from the touch point (or the
 * node's center when triggered without pointer coordinates) with Material's `FastOutSlowIn` curve
 * over 225 ms, fades in over 75 ms, and fades out over 150 ms after release, while also drawing
 * hover and focus state layers. Multiple rapid presses on one node draw together in a single pass
 * using a pre-allocated wave pool with zero per-frame steady-state allocations. Respects reduced
 * motion (`Motion.timeScale <= 0f`) by showing an instant full-radius highlight while pressed.
 *
 * Provided automatically by [MaterialTheme] via [crow.ui.LocalIndication].
 *
 * @param bounded When `true` (default), clips the ripple and state layer to the node's shape
 *   (`Rectangle`, `Circle`, or `RoundedCornerShape`). Pass `false` for icon buttons, checkboxes,
 *   and radio buttons whose ripple extends beyond the icon bounds.
 * @param radius Explicit target radius, or [Dp.Unspecified] to derive it from the node's bounds
 *   (half-diagonal plus [RippleDefaults.BoundedExtraRadius] when bounded; half-diagonal when
 *   unbounded).
 * @param color Explicit ripple RGB color (its alpha channel is replaced by state-layer opacities),
 *   or [Unspecified] to follow the node's live content color (falling back to
 *   `MaterialTheme.colorScheme.onSurface`).
 */
public fun ripple(
    bounded: Boolean = true,
    radius: Dp = Dp.Unspecified,
    color: Int = Unspecified,
): Indication = RippleIndication(bounded = bounded, radius = radius, color = color)

/** Default bounded ripple provided by [MaterialTheme] through [crow.ui.LocalIndication]. */
internal val DefaultRipple: Indication = ripple()

/** Default unbounded 20 dp-radius (40 dp diameter) ripple for checkboxes and radio buttons. */
internal val UnboundedSelectionRipple: Indication = ripple(bounded = false, radius = 20.dp)

/**
 * Stateless, shareable Material 3 ripple [Indication]. All per-node wave animation state lives in a
 * [RippleNodeState] stored on [InteractionState.indicationData], so one instance in
 * `LocalIndication` serves every clickable node on screen without cross-talk.
 */
internal class RippleIndication(
    private val bounded: Boolean,
    private val radius: Dp,
    private val color: Int,
) : Indication {
    override fun draw(scope: DrawScope, state: InteractionState) {
        // Subscribe to interaction flags, press counter, and clock up front so the node's tracked
        // draw pass re-records whenever any of them changes.
        val pressCount = state.pressCount
        val isPressed = state.isPressed
        val isHovered = state.isHovered
        val isFocused = state.isFocused
        val isDragged = state.isDragged
        val isDisabled = state.isDisabled
        val now = state.timeSeconds

        val existing = state.indicationData as? RippleNodeState
        if (existing == null && pressCount == 0 && !isHovered && !isFocused && !isDragged) return

        val rs = existing ?: RippleNodeState().also { state.indicationData = it }

        // Spawn a new wave whenever pressCount advances (even for quick taps that release before
        // the next draw frame).
        if (pressCount != rs.lastPressCount) {
            rs.lastPressCount = pressCount
            if (!isDisabled) {
                // Release any previously held wave before starting the new one.
                if (rs.heldIndex >= 0) {
                    val prev = rs.heldIndex
                    if (rs.active[prev] && !rs.released[prev]) {
                        rs.released[prev] = true
                        rs.releaseTime[prev] = now
                    }
                    rs.heldIndex = -1
                }
                val ox = if (state.hasPressPosition) state.pressX else scope.centerX
                val oy = if (state.hasPressPosition) state.pressY else scope.centerY
                val startT = state.pressStartTime.let { if (it >= 0f) it else now }
                val slot = rs.allocateSlot()
                rs.active[slot] = true
                rs.originX[slot] = ox
                rs.originY[slot] = oy
                rs.startTime[slot] = startT
                if (isPressed) {
                    rs.released[slot] = false
                    rs.releaseTime[slot] = -1f
                    rs.heldIndex = slot
                } else {
                    rs.released[slot] = true
                    rs.releaseTime[slot] = state.pressEndTime.let { if (it >= 0f) it else startT }
                }
            }
        } else if (!isPressed && rs.heldIndex >= 0) {
            val held = rs.heldIndex
            if (rs.active[held] && !rs.released[held]) {
                rs.released[held] = true
                rs.releaseTime[held] = state.pressEndTime.let { if (it >= 0f) it else now }
            }
            rs.heldIndex = -1
        }

        val w = scope.width
        val h = scope.height
        if (w <= 0f || h <= 0f) return

        val baseColor =
            when {
                color != Unspecified -> color
                state.contentColor != Unspecified -> state.contentColor
                else -> MaterialTheme.colorScheme.onSurface
            }

        val targetRadius =
            if (radius.value.isFinite()) {
                radius.value * scope.density
            } else {
                val halfDiag = hypot(w, h) * 0.5f
                if (bounded) halfDiag + RippleDefaults.BoundedExtraRadius.value * scope.density
                else halfDiag
            }
        val startRadius = min(max(w, h) * 0.3f, targetRadius * 0.3f)

        val reducedMotion = Motion.timeScale <= 0f
        var needsNextFrame = false

        // Compute optional drag/hover/focus state-layer alpha.
        var stateLayerAlpha = 0f
        if (!isDisabled) {
            if (isDragged) {
                stateLayerAlpha = max(stateLayerAlpha, RippleDefaults.DraggedAlpha)
            }
            if (isFocused) {
                val changeT = state.focusChangeTime
                val t =
                    if (reducedMotion || changeT < 0f) 1f
                    else
                        ((now - changeT) / RippleDefaults.StateLayerDurationSeconds).coerceIn(
                            0f,
                            1f,
                        )
                if (t < 1f) needsNextFrame = true
                stateLayerAlpha = max(stateLayerAlpha, RippleDefaults.FocusedAlpha * t)
            }
            if (isHovered) {
                val changeT = state.hoverChangeTime
                val t =
                    if (reducedMotion || changeT < 0f) 1f
                    else
                        ((now - changeT) / RippleDefaults.StateLayerDurationSeconds).coerceIn(
                            0f,
                            1f,
                        )
                if (t < 1f) needsNextFrame = true
                stateLayerAlpha = max(stateLayerAlpha, RippleDefaults.HoveredAlpha * t)
            }
        }

        if (bounded) {
            state.clipToShape(scope) {
                if (stateLayerAlpha > 0f) {
                    drawRect(baseColor.withAlpha(stateLayerAlpha))
                }
                if (drawWaves(this, rs, baseColor, startRadius, targetRadius, now, reducedMotion)) {
                    needsNextFrame = true
                }
            }
        } else {
            if (stateLayerAlpha > 0f) {
                scope.drawCircle(baseColor.withAlpha(stateLayerAlpha), radius = targetRadius)
            }
            if (drawWaves(scope, rs, baseColor, startRadius, targetRadius, now, reducedMotion)) {
                needsNextFrame = true
            }
        }

        if (needsNextFrame) {
            state.requestFrame()
        }
    }

    /**
     * Draws all active waves in [rs] in a single pass and returns whether another frame is needed.
     * Deactivates waves whose fade-out has completed.
     */
    private fun drawWaves(
        scope: DrawScope,
        rs: RippleNodeState,
        baseColor: Int,
        startRadius: Float,
        targetRadius: Float,
        now: Float,
        reducedMotion: Boolean,
    ): Boolean {
        var needsNextFrame = false
        val centerX = scope.centerX
        val centerY = scope.centerY
        for (i in 0 until MAX_RIPPLES) {
            if (!rs.active[i]) continue
            val radiusT: Float
            val centerT: Float
            val alpha: Float
            if (reducedMotion) {
                if (rs.released[i]) {
                    rs.active[i] = false
                    continue
                }
                radiusT = 1f
                centerT = 1f
                alpha = RippleDefaults.PressedAlpha
            } else {
                val elapsed = (now - rs.startTime[i]).coerceAtLeast(0f)
                val rRaw = (elapsed / RippleDefaults.RadiusDurationSeconds).coerceIn(0f, 1f)
                radiusT = fastOutSlowIn(rRaw)
                centerT = rRaw
                val enterAlpha = (elapsed / RippleDefaults.FadeInDurationSeconds).coerceIn(0f, 1f)
                val exitAlpha =
                    if (rs.released[i]) {
                        val fadeStart =
                            max(
                                rs.releaseTime[i],
                                rs.startTime[i] + RippleDefaults.FadeInDurationSeconds,
                            )
                        val fadeElapsed = (now - fadeStart).coerceAtLeast(0f)
                        1f - (fadeElapsed / RippleDefaults.FadeOutDurationSeconds).coerceIn(0f, 1f)
                    } else {
                        1f
                    }
                if (rs.released[i] && exitAlpha <= 0f) {
                    rs.active[i] = false
                    continue
                }
                alpha = RippleDefaults.PressedAlpha * enterAlpha * exitAlpha
                if (rRaw < 1f || enterAlpha < 1f || rs.released[i]) {
                    needsNextFrame = true
                }
            }
            val r = startRadius + (targetRadius - startRadius) * radiusT
            if (alpha > 0f && r > 0f) {
                val cx = rs.originX[i] + (centerX - rs.originX[i]) * centerT
                val cy = rs.originY[i] + (centerY - rs.originY[i]) * centerT
                scope.drawCircle(baseColor.withAlpha(alpha), radius = r, centerX = cx, centerY = cy)
            }
        }
        return needsNextFrame
    }

    override fun equals(other: Any?): Boolean =
        other is RippleIndication &&
            bounded == other.bounded &&
            radius.value.equals(other.radius.value) &&
            color == other.color

    override fun hashCode(): Int {
        var r = bounded.hashCode()
        r = 31 * r + radius.value.hashCode()
        r = 31 * r + color
        return r
    }

    override fun toString(): String =
        "RippleIndication(bounded=$bounded, radius=$radius, color=$color)"
}

/**
 * Fixed-capacity, primitive-array wave pool stored on [InteractionState.indicationData] for one
 * node. Allocated once on the node's first interaction; spawning, advancing, and retiring waves
 * allocate zero objects.
 */
internal class RippleNodeState {
    val active = BooleanArray(MAX_RIPPLES)
    val released = BooleanArray(MAX_RIPPLES)
    val originX = FloatArray(MAX_RIPPLES)
    val originY = FloatArray(MAX_RIPPLES)
    val startTime = FloatArray(MAX_RIPPLES)
    val releaseTime = FloatArray(MAX_RIPPLES)
    var lastPressCount: Int = 0
    var heldIndex: Int = -1

    /** Returns an inactive slot, or evicts the oldest wave if all `MAX_RIPPLES` slots are busy. */
    fun allocateSlot(): Int {
        var oldestIdx = 0
        var oldestStart = Float.POSITIVE_INFINITY
        for (i in 0 until MAX_RIPPLES) {
            if (!active[i]) return i
            if (startTime[i] < oldestStart) {
                oldestStart = startTime[i]
                oldestIdx = i
            }
        }
        if (heldIndex == oldestIdx) heldIndex = -1
        return oldestIdx
    }
}

private const val MAX_RIPPLES = 8

/**
 * Material's `FastOutSlowIn` cubic bezier easing `cubic-bezier(0.4, 0.0, 0.2, 1.0)` evaluated with
 * four Newton-Raphson iterations (zero allocations).
 */
private fun fastOutSlowIn(x: Float): Float {
    if (x <= 0f) return 0f
    if (x >= 1f) return 1f
    // Cubic bezier control points: P0=(0,0), P1=(0.4, 0.0), P2=(0.2, 1.0), P3=(1,1)
    // x(t) = 3*(1-t)^2*t*0.4 + 3*(1-t)*t^2*0.2 + t^3 = 1.2*t - 1.8*t^2 + 1.6*t^3
    // y(t) = 3*(1-t)*t^2*1.0 + t^3 = 3*t^2 - 2*t^3
    var t = x
    for (i in 0 until 4) {
        val xt = ((1.6f * t - 1.8f) * t + 1.2f) * t - x
        val dxt = (4.8f * t - 3.6f) * t + 1.2f
        if (dxt > 1e-5f) {
            t = (t - xt / dxt).coerceIn(0f, 1f)
        }
    }
    return t * t * (3f - 2f * t)
}
