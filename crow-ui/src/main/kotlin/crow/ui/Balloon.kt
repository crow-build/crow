package crow.ui

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.derived
import crow.signals.effect
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.time.Duration

/**
 * Visibility state holder for [BalloonBase] (RFC §13.1). The caller owns it and triggers [show]
 * from an event, rule, or tour; [BalloonBase] dismisses it on outside tap, back, Escape, or its
 * optional timeout.
 *
 * @param visible Initial visibility state.
 */
public class BalloonState(visible: Boolean = false) {
    private val shown = signal(visible)

    /** Reactive visibility read (`true` while the balloon is shown or animating in). */
    public val isVisible: Read<Boolean>
        get() = shown

    /** Reveals the balloon on the UI thread. */
    public fun show() {
        shown.value = true
    }

    /** Hides the balloon on the UI thread. */
    public fun dismiss() {
        shown.value = false
    }

    /** Toggles visibility on the UI thread: dismisses if visible, shows otherwise. */
    public fun toggle() {
        shown.value = !shown.peek()
    }
}

/**
 * Dimensions of a [BalloonBase] pointer arrow in dp.
 *
 * @param width Width of the arrow base along the balloon edge.
 * @param height Distance from the balloon body to the arrow tip (also sets
 *   [BalloonGeometry.inset]).
 * @param tipRadius Rounding radius at the arrow tip.
 */
public data class BalloonArrow(
    val width: Dp = 18.dp,
    val height: Dp = 9.dp,
    val tipRadius: Dp = 2.5f.dp,
)

/**
 * Resolved body and arrow geometry of a [BalloonBase] in the balloon's local pixel coordinates
 * (consumed by [Modifier.balloonBackground], [Modifier.balloonGlass], and custom design systems).
 *
 * The body rectangle is inset by [inset] on all four sides (reserving room for the arrow on
 * whichever edge it lands), and the arrow sits on the edge facing the anchor (`side` reflects the
 * resolved side after any flip), centered at `arrowCenter` px along that edge so it keeps pointing
 * at the anchor even when the balloon shifts to stay on screen.
 *
 * @param width Total balloon width in px (including [inset] on both horizontal edges).
 * @param height Total balloon height in px (including [inset] on both vertical edges).
 * @param side Resolved side of the anchor on which the balloon was placed.
 * @param arrowCenter Arrow center coordinate in px along the edge facing the anchor.
 * @param arrowWidth Arrow base width in px.
 * @param arrowHeight Arrow protrusion height in px.
 * @param tipRadius Arrow tip rounding radius in px.
 * @param cornerRadius Balloon body corner radius in px.
 */
public data class BalloonGeometry(
    val width: Float,
    val height: Float,
    val side: PopupSide,
    val arrowCenter: Float,
    val arrowWidth: Float,
    val arrowHeight: Float,
    val tipRadius: Float,
    val cornerRadius: Float,
) {
    /** How far the body is inset from the balloon's edges (the arrow's height, on every side). */
    val inset: Float
        get() = arrowHeight

    /**
     * The arrow as a triangle in the balloon's coordinates: base start (x, y), base end, tip, into
     * [out] (6 floats). The base reaches 1 px into the body so the two join without a seam.
     */
    public fun arrowTriangle(out: FloatArray) {
        val half = arrowWidth / 2f
        val c = arrowCenter
        when (side) {
            PopupSide.Above -> { // body above the anchor: the arrow hangs from its bottom edge
                val y = height - inset
                out[0] = c - half
                out[1] = y - 1f
                out[2] = c + half
                out[3] = y - 1f
                out[4] = c
                out[5] = height
            }
            PopupSide.Below -> {
                val y = inset
                out[0] = c + half
                out[1] = y + 1f
                out[2] = c - half
                out[3] = y + 1f
                out[4] = c
                out[5] = 0f
            }
            PopupSide.Start -> { // body to the left of the anchor: the arrow points right
                val x = width - inset
                out[0] = x - 1f
                out[1] = c + half
                out[2] = x - 1f
                out[3] = c - half
                out[4] = width
                out[5] = c
            }
            PopupSide.End -> {
                val x = inset
                out[0] = x + 1f
                out[1] = c - half
                out[2] = x + 1f
                out[3] = c + half
                out[4] = 0f
                out[5] = c
            }
        }
    }

    /** The body and arrow as one unified [DrawPath] outline (background, border, clip). */
    public fun outline(path: DrawPath) {
        path.reset()
        val body = DrawPath()
        body.addRoundRect(inset, inset, width - inset, height - inset, cornerRadius)
        val t = FloatArray(6)
        arrowTriangle(t)
        val arrow = DrawPath()
        // The tip rounded: straight sides up to the tip's arc, a quadratic through the tip.
        val r = tipRadius
        val ax = t[4] - (t[0] + t[2]) / 2f
        val ay = t[5] - (t[1] + t[3]) / 2f
        val len = max(1f, sqrt(ax * ax + ay * ay))
        val k = min(1f, r * 2f / len)
        arrow.moveTo(t[0], t[1])
        arrow.lineTo(t[4] + (t[0] - t[4]) * k, t[5] + (t[1] - t[5]) * k)
        arrow.quadTo(t[4], t[5], t[4] + (t[2] - t[4]) * k, t[5] + (t[3] - t[5]) * k)
        arrow.lineTo(t[2], t[3])
        arrow.close()
        path.unionWith(body, arrow)
    }

    /** The body and arrow as one outline (a solid balloon's background, its border, its clip). */
    public fun outline(path: PlatformPath) {
        val portable = DrawPath()
        outline(portable)
        portable.copyIntoPlatform(path)
    }
}

/** What a balloon's content can read: where its arrow is now (null before the first placement). */
public class BalloonScope
internal constructor(
    /** The body and the arrow, in the balloon's px; changes when the balloon shifts or flips. */
    public val geometry: Read<BalloonGeometry?>,
    /** The body's corner radius. */
    public val cornerRadius: Dp,
)

/**
 * Headless anchored speech-bubble / popover balloon (RFC §13.1): displays [content] beside [anchor]
 * on [side] (flipping automatically when space is insufficient) with a directional [arrow] that
 * keeps pointing at the anchor's center as the balloon shifts or the anchor scrolls in the same
 * frame.
 *
 * Built on [PopupBase] inside the host window's overlay layer (no `PopupWindow`): non-modal by
 * default (outside taps dismiss while reaching content below; back and Escape dismiss; focus is
 * undisturbed). When [duration] is non-null, schedules auto-dismissal on the main looper scaled by
 * `androidTimeoutScaler` and cancels it on owner cleanup or dismissal.
 *
 * ```kotlin
 * val hint = BalloonState()
 * Icon(Symbols.Rounded.Tune, Modifier.anchor(filter))
 * BalloonBase(hint, filter, surface = { Modifier.balloonBackground(it, 0xFF1C1C1E.toInt()) }) {
 *     Text("Filter by type", modifier = Modifier.padding(12.dp))
 * }
 * ```
 *
 * [surface] paints the balloon body and arrow from [BalloonScope.geometry] (for example,
 * [Modifier.balloonBackground] or [Modifier.balloonGlass]). [transition], when non-null, replaces
 * the default layer-phase fade-and-slide modifier so design systems that supply their own
 * enter/exit transition do not stack a second [Modifier.graphicsLayer]. [content] sits inside the
 * body (padded by the arrow's height). All parameters are `@Once` and captured at mount on the UI
 * thread.
 */
@Ui
public fun BalloonBase(
    @Once state: BalloonState,
    @Once anchor: AnchorRef,
    @Once side: PopupSide = PopupSide.Above,
    @Once alignment: PopupAlignment = PopupAlignment.Center,
    @Once arrow: BalloonArrow = BalloonArrow(),
    @Once cornerRadius: Dp = 14.dp,
    @Once gap: Dp = 2.dp,
    @Once duration: Duration? = null,
    @Once onDismissRequest: () -> Unit = { state.dismiss() },
    @Once
    properties: OverlayProperties =
        OverlayProperties(
            modal = false,
            consumeOutsideTaps = false,
            focusPolicy = FocusPolicy.None,
            paneTitle = null,
            tier = OverlayTier.BalloonOrTooltip,
        ),
    @Once surface: (BalloonScope) -> Modifier = { Modifier },
    @Once transition: ((BalloonScope) -> Modifier)? = null,
    @Once dismissWhenAnchorHidden: Boolean = true,
    @Once content: @Ui BalloonScope.() -> Unit,
) {
    val density = displayDensity()
    if (duration != null) {
        val scale = timeoutScaler()
        effect({ state.isVisible.value }) { visible, _ ->
            if (visible) {
                val cancel =
                    UiThread.postDelayed(scale(duration, false).inWholeMilliseconds) {
                        onDismissRequest()
                    }
                onCleanup { cancel() }
            }
        }
    }
    // The balloon draws its own transition (below), so PopupBase's default doesn't stack on it.
    PopupBase(
        state.isVisible.value,
        anchor,
        onDismissRequest,
        side,
        alignment,
        gap,
        properties,
        dismissWhenAnchorHidden,
        transition = { Modifier },
    ) {
        val overlay = LocalOverlay.current
        var width by signal(0)
        var height by signal(0)
        val aw = arrow.width.value * density
        val ah = arrow.height.value * density
        val corner = cornerRadius.value * density
        val geometry = derived {
            val p = overlay?.placement?.value ?: return@derived null
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return@derived null
            val vertical = p.side == PopupSide.Above || p.side == PopupSide.Below
            // The arrow points at the anchor's centre, kept off the body's rounded corners.
            val along = if (vertical) (p.anchorX - p.x).toFloat() else (p.anchorY - p.y).toFloat()
            val edge = if (vertical) w else h
            val lo = ah + corner + aw / 2f
            val hi = edge - ah - corner - aw / 2f
            BalloonGeometry(
                w,
                h,
                p.side,
                if (lo <= hi) along.coerceIn(lo, hi) else edge / 2f,
                aw,
                ah,
                arrow.tipRadius.value * density,
                corner,
            )
        }
        val scope = BalloonScope(geometry, cornerRadius)
        val transitionModifier =
            transition?.invoke(scope)
                ?: Modifier.graphicsLayer {
                    // Fades in and slides out of the anchor (no scale: glass under a scaled node
                    // draws
                    // as frost, and a balloon may be glass).
                    val t = overlay?.progress?.value?.coerceIn(0f, 1f) ?: 1f
                    alpha = t
                    val slide = (1f - t) * 6f * density
                    when (geometry.value?.side) {
                        PopupSide.Above -> translationY = slide
                        PopupSide.Below -> translationY = -slide
                        PopupSide.Start -> translationX = slide
                        PopupSide.End -> translationX = -slide
                        null -> {}
                    }
                }
        Box(
            Modifier.onSizeChanged { w, h ->
                    width = w
                    height = h
                }
                .then(transitionModifier)
                .then(surface(scope))
                .padding(all = (ah / density).dp)
        ) {
            scope.content()
        }
    }
}

/**
 * Fills a [BalloonBase]'s body and arrow with reactive ARGB [color] as one unified shape (and
 * strokes the outline with reactive [border] of [borderWidth] when [border] has non-zero alpha) in
 * the draw phase, tracking [BalloonScope.geometry] from [scope] and redrawing in place whenever any
 * signal read by [color] or [border] changes (such as a live dark/light theme switch).
 */
public fun Modifier.balloonBackground(
    scope: BalloonScope,
    color: () -> Int,
    border: () -> Int = { 0 },
    borderWidth: Dp = 1.dp,
): Modifier {
    val path = DrawPath()
    return drawBehind {
        val g = scope.geometry.value ?: return@drawBehind
        g.outline(path)
        drawPath(path, color())
        val b = border()
        if (b ushr 24 != 0) drawPath(path, b, Stroke(borderWidth.toPx()))
    }
}

/**
 * Fills a [BalloonBase]'s body and arrow with ARGB [color] as one unified shape (and strokes the
 * outline with [border] of [borderWidth] when [border] has non-zero alpha) in the draw phase,
 * tracking [BalloonScope.geometry] from [scope].
 */
public fun Modifier.balloonBackground(
    scope: BalloonScope,
    color: Int,
    border: Int = 0,
    borderWidth: Dp = 1.dp,
): Modifier =
    balloonBackground(scope, color = { color }, border = { border }, borderWidth = borderWidth)

/** The arrow for a glass balloon, in the balloon's px, with the tip radius last (7 floats). */
internal fun BalloonGeometry.glassArrow(out: FloatArray) {
    val t = FloatArray(6)
    arrowTriangle(t)
    // The glass draws a rounded triangle as a triangle inflated by the tip radius: pull the
    // corners in so the inflated tip lands where the sharp one would.
    val bx = (t[0] + t[2]) / 2f
    val by = (t[1] + t[3]) / 2f
    var dx = t[4] - bx
    var dy = t[5] - by
    val len = max(1e-3f, sqrt(dx * dx + dy * dy))
    dx /= len
    dy /= len
    val halfAngle = atan((arrowWidth / 2f) / max(1e-3f, arrowHeight))
    val back = tipRadius / max(0.2f, sin(halfAngle))
    out[0] = t[0]
    out[1] = t[1]
    out[2] = t[2]
    out[3] = t[3]
    out[4] = t[4] - dx * back
    out[5] = t[5] - dy * back
    out[6] = tipRadius
}
