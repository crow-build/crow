package crow.lens

import crow.motion.Animatable
import crow.motion.Spring
import crow.motion.animateFloat
import crow.motion.bindToOwner
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.ui.DrawScope
import crow.ui.GlassRefraction
import crow.ui.GlassShadow
import crow.ui.GlassStyle
import crow.ui.dp
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.tanh
import kotlin.time.Duration.Companion.milliseconds

/**
 * The selection of a glass control ([TabBar]): a flat pill at rest that lifts into a clear lens
 * while the control is held, follows the finger, and settles into the pill of the item it stops on.
 *
 * Every value is in px and in reading order: x grows from the first item to the last, whichever way
 * the layout runs. The sizes and springs are those of iOS 26's tab bar, measured.
 */
internal class GlidingLens(
    private val count: Int,
    private val density: Float,
    private val selected: () -> Int,
) {
    /** The control's width, once it's laid out. */
    var width: Int by signal(0)

    /** The item under a resting finger, or -1. */
    var pressed: Int by signal(-1)

    /** Whether the finger is dragging the lens. */
    var dragging: Boolean by signal(false)
        private set

    private var finger: Float by signal(0f)
    private val x = Animatable(Float.NaN, threshold = 0.05f).bindToOwner()

    private val held: Boolean
        get() = dragging || pressed >= 0

    /** From one item's center to the next. */
    val step: Float
        get() = (width - 2f * (Inset + Overlap / 2f) * density) / count

    /** The resting pill's width: a little wider than an item, over the edges of its neighbours. */
    val pillWidth: Float
        get() = (step + Overlap * density).coerceAtLeast(0f)

    /** Where the lens is. */
    val center: Float
        get() = x.value.let { if (it.isNaN()) centerOf(selected()) else it }

    /** 0 for the pill at rest, 1 for the lens lifted off the control. */
    val lift by
        animateFloat(LiftSpring, threshold = 0.002f) {
            // Still on its way to a tapped item, it stays up until it's nearly there.
            val target = if (held) Float.NaN else centerOf(selected())
            if (held || abs(target - center) > step * 0.12f) 1f else 0f
        }

    /** How much larger the whole control is while held. */
    val swell by animateFloat(SwellSpring, threshold = 0.0001f) { if (held) 1f + Swell else 1f }

    init {
        renderEffect({
            val to =
                when {
                    dragging -> finger
                    pressed >= 0 -> centerOf(pressed)
                    else -> centerOf(selected())
                }
            // The width is part of the key: a control laid out anew places its pill, never glides.
            Aim(to, width, dragging)
        }) { aim, last ->
            when {
                aim.width <= 0 -> Unit
                last == null || last.width != aim.width -> x.snapTo(aim.x)
                else -> x.animateTo(aim.x, if (aim.dragging) FollowSpring else GlideSpring)
            }
        }
    }

    private data class Aim(val x: Float, val width: Int, val dragging: Boolean)

    fun centerOf(index: Int): Float = (Inset + Overlap / 2f) * density + step * (index + 0.5f)

    /** The item nearest [at]. */
    private fun itemAt(at: Float): Int =
        ((at - (Inset + Overlap / 2f) * density) / step.coerceAtLeast(1f)).toInt().coerceIn(0, count - 1)

    private var raw = 0f

    fun startDrag(at: Float) {
        raw = at
        finger = resist(at)
        dragging = true
    }

    fun drag(delta: Float) {
        raw += delta
        finger = resist(raw)
    }

    /** Ends the drag; returns the item to select: the nearest, or the next one along a flick. */
    fun endDrag(velocity: Float): Int {
        val target = itemAt(raw + velocity * FlickSeconds)
        dragging = false
        return target
    }

    /** Past the first and last item the lens gives a few dp, then holds. */
    private fun resist(at: Float): Float {
        val first = centerOf(0)
        val last = centerOf(count - 1)
        val give = Give * density
        return when {
            at < first -> first - give * tanh((first - at) / (give * 6f))
            at > last -> last + give * tanh((at - last) / (give * 6f))
            else -> at
        }
    }

    /** 0 at rest to 1 at a fast flick: moving glass is longer and thinner. */
    private val rush: Float
        get() = min(1f, abs(x.velocity) / (1500f * density))

    val lensWidth: Float
        get() = pillWidth + LensExtraWidth * density

    val shownWidth: Float
        get() = (pillWidth + LensExtraWidth * density * lift) * (1f + 0.05f * rush)

    val shownHeight: Float
        get() = (PillHeight + (LensHeight - PillHeight) * lift) * density * (1f - 0.12f * rush)

    /** The lens's center on screen: it moves with the swelling control. */
    val shownCenter: Float
        get() = width / 2f + (center - width / 2f) * swell

    /**
     * Runs [block] with the lens's rounded rectangle inside the control's content, which is drawn
     * [swell] larger: (left, top, right, bottom, radius).
     */
    inline fun DrawScope.inLens(block: (Float, Float, Float, Float, Float) -> Unit) {
        val s = swell
        val w = shownWidth / s
        val h = shownHeight / s
        val c = if (isRtl) width - center else center
        block(c - w / 2f, (height - h) / 2f, c + w / 2f, (height + h) / 2f, h / 2f)
    }

    /** Clear glass that grows in as the pill lifts; at 0 it changes nothing beneath it. */
    fun style(): GlassStyle {
        val up = lift.coerceIn(0f, 1f)
        return Clear.copy(
            refractionAmount = (Clear.refractionAmount.value * up).dp,
            tint = fade(Clear.tint, up),
            rim = fade(Clear.rim, up),
            outline = fade(Clear.outline, up),
            shadow = GlassShadow(elevation = 12.dp, color = fade(0x38000000, up)),
        )
    }

    companion object {
        const val PillHeight = 54f
        const val LensHeight = 73f
        const val Inset = 4f

        /** How much larger an item's symbol and label look through the lens. */
        const val Zoom = 0.17f
        private const val Overlap = 7.33f
        private const val LensExtraWidth = 21f
        private const val Swell = 0.049f
        private const val Give = 4f
        private const val FlickSeconds = 0.08f

        private val GlideSpring = Spring(310.milliseconds, bounce = 0.2f)
        private val FollowSpring = Spring(140.milliseconds)
        private val LiftSpring = Spring(240.milliseconds, bounce = 0.12f)
        private val SwellSpring = Spring(290.milliseconds, bounce = 0.36f)

        private val Clear =
            GlassStyle(
                blur = 0.dp,
                refraction = GlassRefraction.Outward,
                refractionHeight = 11.dp,
                refractionAmount = 5.5f.dp,
                dispersion = 0.18f,
                saturation = 1f,
                tint = 0x14FFFFFF,
                rim = 0x40FFFFFF,
                outline = 0x80000000.toInt(),
                rimWidth = 0.8f.dp,
                fresnel = 0f,
            )

        fun fade(color: Int, by: Float): Int =
            (color and 0x00FFFFFF) or (((color ushr 24) * by).toInt() shl 24)
    }
}
