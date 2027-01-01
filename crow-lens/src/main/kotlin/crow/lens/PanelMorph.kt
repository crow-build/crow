package crow.lens

import crow.motion.Spring
import crow.signals.Read
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.BalloonGeometry
import crow.ui.ClipInsetsScope
import crow.ui.Dp
import crow.ui.GlassMorphScope
import crow.ui.GlassShadow
import crow.ui.GlassStyle
import crow.ui.LayerScope
import crow.ui.Modifier
import crow.ui.OverlayScope
import crow.ui.PopupSide
import crow.ui.blur
import crow.ui.clipInsets
import crow.ui.dp
import crow.ui.graphicsLayer
import crow.ui.onSizeChanged
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.time.Duration.Companion.milliseconds

/** Opens a panel: past its size a little, and back. */
internal val PanelEnter = Spring(360.milliseconds, bounce = 0.2f)

/** Closes it: straight back, a little faster. */
internal val PanelExit = Spring(280.milliseconds)

/**
 * A glass panel growing out of its trigger, after iOS 27's menus: the button's own glass lets go of
 * its place as a round drop, travels to where the panel will be faster than it grows, and settles
 * into the panel's corners last, while what's on the panel comes into focus inside it.
 *
 * The glass itself is what moves ([glass]), not a layer around it, so it stays live glass the whole
 * way: it bends and blurs what it passes over, and its shadow follows its outline.
 *
 * Everything is worked out from the overlay's one progress, so turning around midway needs nothing
 * special, and every frame costs a few uniforms and layer properties: no layout, no recording.
 */
internal class PanelMorph(
    private val overlay: OverlayScope?,
    private val density: Float,
    private val corner: Dp,
    /** Whether it takes its trigger's place, or opens beside it. */
    private val covers: Boolean,
    /** Where a popover's arrow is: what it opens out of. */
    private val arrow: Read<BalloonGeometry?>? = null,
) {
    private var width by signal(0)
    private var height by signal(0)

    // The drop, in the panel's coordinates (px), as of the last [solve].
    private var x = 0f
    private var y = 0f
    private var w = 0f
    private var h = 0f
    private var radius = 0f
    private var progress = 0f

    /** Works the drop out from what it follows; false before the panel is laid out and placed. */
    private fun solve(): Boolean {
        val fullW = width.toFloat()
        val fullH = height.toFloat()
        val placed = if (overlay == null) null else overlay.placement.value
        val p = if (overlay == null) 1f else overlay.progress.value
        progress = p
        val end = corner.value * density
        if (fullW <= 0f || fullH <= 0f) return false
        if (overlay == null || p == 1f) {
            place(fullW / 2f, fullH / 2f, fullW, fullH, end)
            return true
        }
        if (placed == null) return false
        val fromW: Float
        val fromH: Float
        val fromX: Float
        val fromY: Float
        if (covers) {
            fromW = placed.anchorWidth.toFloat()
            fromH = placed.anchorHeight.toFloat()
            fromX = (placed.anchorX - placed.x).toFloat()
            fromY = (placed.anchorY - placed.y).toFloat()
        } else {
            // Beside its trigger: out of the point facing it, keeping to that edge as it grows.
            fromW = fullW * BESIDE_SIZE
            fromH = fullH * BESIDE_SIZE
            val tip = arrow?.value
            val along = if (tip == null) 0f else tip.arrowCenter - tip.inset
            val originX =
                when {
                    tip == null -> placed.originX
                    tip.side == PopupSide.Start -> 1f
                    tip.side == PopupSide.End -> 0f
                    else -> along / fullW
                }
            val originY =
                when {
                    tip == null -> placed.originY
                    tip.side == PopupSide.Above -> 1f
                    tip.side == PopupSide.Below -> 0f
                    else -> along / fullH
                }
            fromX = fromW / 2f + originX * (fullW - fromW)
            fromY = fromH / 2f + originY * (fullH - fromH)
        }
        val travel =
            if (!covers) p else if (p < 1f) 1f - (1f - p).coerceAtMost(1f).pow(TRAVEL) else 1f
        val nowW = max(0f, mix(fromW, fullW, p))
        val nowH = max(0f, mix(fromH, fullH, p))
        val round = min(nowW, nowH) / 2f
        // A round button's drop is round at once; a square one's rounds off as it lets go.
        val isRound = !covers || placed.anchorRadius >= min(fromW, fromH) / 2f - 1f
        val fromRadius = if (isRound) round else placed.anchorRadius
        val q = p.coerceIn(0f, 1f)
        val drop = mix(min(fromRadius, round), round, min(1f, q * 4f))
        place(
            mix(fromX, fullW / 2f, travel),
            mix(fromY, fullH / 2f, travel),
            nowW,
            nowH,
            mix(drop, end, q.pow(CORNERS)),
        )
        return true
    }

    private fun place(centerX: Float, centerY: Float, nowW: Float, nowH: Float, r: Float) {
        x = centerX - nowW / 2f
        y = centerY - nowH / 2f
        w = nowW
        h = nowH
        radius = r
    }

    /** The panel's `Modifier.glass` morph. */
    val glass: GlassMorphScope.() -> Unit = {
        if (solve()) {
            scaleX = w / width
            scaleY = h / height
            translationX = x + w / 2f - width / 2f
            translationY = y + h / 2f - height / 2f
            cornerRadius = radius
        } else {
            scaleX = 0f
            scaleY = 0f
        }
    }

    /**
     * The glass the drop is made of: its button's as it lets go, [panel] soon after. Only what is
     * painted changes on the way, never the blur, which would have to be built again every frame.
     */
    fun material(panel: GlassStyle, button: GlassStyle): GlassStyle {
        if (!covers || overlay == null) return panel
        val t = overlay.progress.value / MATERIAL
        if (t >= 1f) return panel
        val u = max(0f, t)
        val over = panel.shadow
        val under = button.shadow
        return panel.copy(
            tint = lerpColor(button.tint, panel.tint, u),
            saturation = mix(button.saturation, panel.saturation, u),
            lift = mix(button.lift, panel.lift, u),
            rim = lerpColor(button.rim, panel.rim, u),
            outline = lerpColor(button.outline, panel.outline, u),
            shadow =
                if (over == null || under == null) over
                else
                    GlassShadow(
                        mix(under.elevation.value, over.elevation.value, u).dp,
                        lerpColor(under.color, over.color, u),
                    ),
        )
    }

    private val clip: ClipInsetsScope.() -> Unit = {
        if (solve()) {
            left = x
            top = y
            right = width - (x + w)
            bottom = height - (y + h)
            cornerRadius = radius
        }
    }

    private val focus: LayerScope.() -> Unit = {
        if (solve()) {
            val q = progress.coerceIn(0f, 1f)
            alpha = ((q - 0.12f) / 0.5f).coerceIn(0f, 1f)
            scale = mix(0.86f, 1f, progress)
            translationX = x + w / 2f - width / 2f
            translationY = y + h / 2f - height / 2f
        } else {
            alpha = 0f
        }
    }

    /** Around the glass: a panel beside its trigger fades in as it starts, out as it ends. */
    fun appearing(): Modifier =
        if (covers || overlay == null) Modifier
        else
            Modifier.graphicsLayer {
                alpha = (overlay.progress.value / APPEAR).coerceIn(0f, 1f)
            }

    /** On a box filling the panel: learns its size, and keeps what's in it inside the drop. */
    fun clipped(): Modifier =
        Modifier.onSizeChanged { newWidth, newHeight ->
                width = newWidth
                height = newHeight
            }
            .clipInsets(clip)

    /** On what's in that box: brings it into focus as the drop opens. */
    fun focusing(): Modifier =
        Modifier.graphicsLayer(focus).blur {
            val q = if (overlay == null) 1f else overlay.progress.value.coerceIn(0f, 1f)
            if (q > 0.98f) 0.dp else ((1f - q) * CONTENT_BLUR).dp
        }

    private companion object {
        /** How much faster than its growth the drop travels at the start. */
        const val TRAVEL = 2.4f

        /** How late the drop's round ends become the panel's corners. */
        const val CORNERS = 5f

        /** The size (of the panel's) a panel beside its trigger starts at. */
        const val BESIDE_SIZE = 0.35f

        /** How far into the opening the button's glass has become the panel's. */
        const val MATERIAL = 0.4f

        /** How far into the opening a panel beside its trigger is fully there. */
        const val APPEAR = 0.3f

        /** How blurred (dp) the content starts. */
        const val CONTENT_BLUR = 14f
    }
}

private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t
