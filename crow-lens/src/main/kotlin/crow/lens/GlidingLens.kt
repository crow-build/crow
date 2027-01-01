package crow.lens

import android.os.Build
import crow.motion.Animatable
import crow.motion.Spring
import crow.motion.animateFloat
import crow.motion.bindToOwner
import crow.signals.derived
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
import kotlin.math.tanh
import kotlin.time.Duration.Companion.milliseconds

/** The measures of a control with a [GlidingLens], in dp. */
internal class LensMetrics(
    /** The resting pill's height, and the lens's at rest in the air. */
    val pillHeight: Float,
    val lensHeight: Float,
    /** The control's own edge around the pill. */
    val inset: Float,
    /** How far the pill reaches over its item's edges, both sides together. */
    val overlap: Float,
    /** How much wider the lens is than the pill. */
    val lensExtraWidth: Float,
    /** How much larger the control gets while held. */
    val swell: Float,
    /** The lens's lip and its colors (see [clearLens]). */
    val lip: Float,
    val dispersion: Float,
)

internal val TabBarLens =
    LensMetrics(
        pillHeight = 54f,
        lensHeight = 73f,
        inset = 4f,
        overlap = 7.33f,
        lensExtraWidth = 21f,
        swell = 0.049f,
        lip = 11f,
        dispersion = 0.18f,
    )

internal val SegmentedLens =
    LensMetrics(
        pillHeight = 32f,
        lensHeight = 44.5f,
        inset = 2f,
        overlap = 0f,
        lensExtraWidth = 24f,
        swell = 0f,
        lip = 8f,
        dispersion = 0.06f,
    )

/**
 * The selection of a glass control ([TabBar], [SegmentedControl]): a flat pill at rest that lifts
 * into a clear lens while the control is held, follows the finger, and settles into the pill of the
 * item it stops on.
 *
 * Every value is in px and in reading order: x grows from the first item to the last, whichever way
 * the layout runs. The sizes and springs are those of iOS 27's controls, measured.
 */
internal class GlidingLens(
    private val count: Int,
    private val density: Float,
    private val metrics: LensMetrics,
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
        get() = (width - 2f * (metrics.inset + metrics.overlap / 2f) * density) / count

    /** The resting pill's width: a little wider than an item, over the edges of its neighbours. */
    val pillWidth: Float
        get() = (step + metrics.overlap * density).coerceAtLeast(0f)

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

    /**
     * Whether the lens is there at all. It's opaque: while it's up nothing beneath it has to follow
     * its shape, so the control stands still and only the lens draws each frame.
     */
    val isUp: Boolean by derived { SeesThrough && lift > 0.004f }

    /** How much larger the whole control is while held. */
    val swell by
        animateFloat(SwellSpring, threshold = 0.0001f) { if (held) 1f + metrics.swell else 1f }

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

    fun centerOf(index: Int): Float =
        (metrics.inset + metrics.overlap / 2f) * density + step * (index + 0.5f)

    /** The item nearest [at]. */
    private fun itemAt(at: Float): Int =
        ((at - (metrics.inset + metrics.overlap / 2f) * density) / step.coerceAtLeast(1f))
            .toInt()
            .coerceIn(0, count - 1)

    /** The item the lens is over. */
    val nearest: Int by derived { itemAt(center) }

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

    private val stretch =
        Stretch(density) {
            x.value // each frame it moves
            x.velocity
        }

    val lensWidth: Float
        get() = pillWidth + metrics.lensExtraWidth * density

    val shownWidth: Float
        get() = (pillWidth + metrics.lensExtraWidth * density * lift) * stretch.x

    val shownHeight: Float
        get() =
            (metrics.pillHeight + (metrics.lensHeight - metrics.pillHeight) * lift) *
                density *
                stretch.y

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

    /** The lens's glass. */
    fun style(): GlassStyle = clearLens(lift, metrics.lip, metrics.dispersion)

    companion object {
        /** Below Android 12 glass can't show what's beneath it: the pill does all the moving. */
        val SeesThrough: Boolean = Build.VERSION.SDK_INT >= 31

        /** How much larger an item's symbol and label look through the lens. */
        const val Zoom = 0.17f
        private const val Give = 4f
        private const val FlickSeconds = 0.08f

        private val GlideSpring = Spring(310.milliseconds, bounce = 0.2f)
        private val FollowSpring = Spring(140.milliseconds)
        val LiftSpring = Spring(240.milliseconds, bounce = 0.12f)
        private val SwellSpring = Spring(290.milliseconds, bounce = 0.36f)

        fun fade(color: Int, by: Float): Int =
            (color and 0x00FFFFFF) or (((color ushr 24) * by).toInt() shl 24)
    }
}

/**
 * Clear glass that grows in as a selection lifts off its control: at a [lift] of 0 it changes
 * nothing beneath it, at 1 it's the full lens, with a lip [lip] dp wide. The smaller the lens, the
 * less [dispersion] it takes: the colors spread by the size of what they're on.
 */
internal fun clearLens(lift: Float, lip: Float, dispersion: Float = 0.18f): GlassStyle {
    val up = lift.coerceIn(0f, 1f)
    val dark = Lens.colors.dark
    return Clear.copy(
        refractionHeight = lip.dp,
        refractionAmount = (lip * 0.5f * up).dp,
        tint = GlidingLens.fade(Clear.tint, up),
        // A dark line draws the lens on a light control; on a dark one only light can.
        rim = GlidingLens.fade(if (dark) 0xFFFFFFFF.toInt() else Clear.rim, up),
        outline = if (dark) 0 else GlidingLens.fade(Clear.outline, up),
        fresnel = if (dark) 0.35f * up else 0f,
        dispersion = dispersion,
        innerShadow = GlassShadow(elevation = lip.dp, color = GlidingLens.fade(0x24000000, up)),
        shadow = GlassShadow(elevation = 12.dp, color = GlidingLens.fade(0x38000000, up)),
    )
}

private val Clear =
    GlassStyle(
        blur = 0.dp,
        refraction = GlassRefraction.Outward,
        saturation = 1f,
        tint = 0x14FFFFFF,
        rim = 0x40FFFFFF,
        outline = 0x80000000.toInt(),
        rimWidth = 0.8f.dp,
    )
