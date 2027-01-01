package crow.ui.node

import android.graphics.Path
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

// Corner radii travel as one array: eight radii in px as `Path.addRoundRect` takes them (x and y of
// each corner, clockwise from the top left), and a ninth number for how the corners turn. Carrying
// it with the radii lets everything that copies or blends them keep the shape's curve.

/** The length of an array of corner radii with its [SMOOTHNESS]. */
internal const val CORNERS: Int = 9

/** Where such an array says how its corners turn: 0 is a circle's arc, 1 a continuous corner. */
internal const val SMOOTHNESS: Int = 8

/** An array of [CORNERS] from the four radii (px), clockwise from the top left (or top start). */
internal fun cornersOf(a: Float, b: Float, c: Float, d: Float, continuous: Boolean): FloatArray =
    floatArrayOf(a, a, b, b, c, c, d, d, if (continuous) 1f else 0f)

/** How smooth the corners in this array are; plain radii have a circle's. */
internal val FloatArray.smoothness: Float
    get() = if (size > SMOOTHNESS) this[SMOOTHNESS] else 0f

/** Sets how smooth the corners are, where this array has room to say so. */
internal fun FloatArray.setSmoothness(value: Float) {
    if (size > SMOOTHNESS) this[SMOOTHNESS] = value
}

/** Adds a rectangle with these corners, clockwise. Allocates nothing. */
internal fun Path.addCorners(l: Float, t: Float, r: Float, b: Float, radii: FloatArray) {
    val smooth = radii.smoothness.coerceIn(0f, 1f)
    val w = r - l
    val h = b - t
    if (smooth <= 0f || w <= 0f || h <= 0f) {
        addRoundRect(l, t, r, b, radii, Path.Direction.CW)
        return
    }
    ContinuousCorners.add(this, l, t, r, b, radii[0], radii[2], radii[4], radii[6], smooth)
}

/** Adds a rectangle with four equal continuous corners, clockwise. */
internal fun Path.addContinuousRect(l: Float, t: Float, r: Float, b: Float, radius: Float) {
    if (radius <= 0f || r <= l || b <= t) addRect(l, t, r, b, Path.Direction.CW)
    else ContinuousCorners.add(this, l, t, r, b, radius, radius, radius, radius, 1f)
}

/**
 * The corner iOS draws (`RoundedRectangle` with the `.continuous` style): the edge starts to bend
 * one and a half radii before the corner instead of one, so the curvature builds up instead of
 * jumping from a straight line to an arc. The numbers describe the curve SwiftUI gives for a radius
 * of 1, with the corner at the origin: three cubics, the middle one the same everywhere. Where a
 * side is too short for the whole run-up, the curve starts as far back as there is room and bends
 * sooner, along that side only.
 */
internal object ContinuousCorners {
    /** How far from the corner the curve starts, in radii, where there's room. */
    const val REACH: Float = 1.528665f

    // Where the outer curves meet the middle one, and the middle one's first control point; its
    // others mirror these.
    private const val MEET_X = 0.631494f
    private const val MEET_Y = 0.074911f
    private const val MID_X = 0.372824f
    private const val MID_Y = 0.169060f

    // The outer curve's control points on the edge, for a reach of 1, and how they move out with
    // it.
    private const val FIRST = 0.96f
    private const val FIRST_SLOPE = 0.243046f
    private const val SECOND = 0.82f
    private const val SECOND_SLOPE = 0.091564f

    /**
     * One half of a corner as quadratics. A shape that is fully continuous is drawn with these, and
     * is always convex: no join turns inwards. Android has a quick way to draw such a path, whose
     * cost goes by the number of curves. Cubics it turns into quadratics again in every frame, and
     * a path that isn't convex it draws through an atlas or a tessellator
     * (docs/benchmarks/corner-quads-sd695-2027-01-01). Apple's cubics aren't convex where a side is
     * short: they turn inwards by up to 1.7 degrees where they meet, so the quadratics pass over
     * that point.
     *
     * The first quadratic ends at [part] of the outer curve, the second at [turn] of the middle
     * one; if that isn't the middle of the corner yet, a third one goes there. With the curve as
     * x(y), each end has a place and a run: how far x goes for each step of y.
     */
    private class Split(part: Float, turn: Float) {
        val partY = part * part * part * MEET_Y
        private val rise = 3f * part * part * MEET_Y
        private val partX = bezier(part, 1f, FIRST, SECOND, MEET_X)
        private val partXSlope = bezier(part, 1f, FIRST_SLOPE, SECOND_SLOPE, 0f)
        private val partRun = speed(part, 1f, FIRST, SECOND, MEET_X) / rise
        private val partRunSlope = speed(part, 1f, FIRST_SLOPE, SECOND_SLOPE, 0f) / rise

        val turnX = bezier(turn, MEET_X, MID_X, MID_Y, MEET_Y)
        val turnY = bezier(turn, MEET_Y, MID_Y, MID_X, MEET_X)
        private val turnRun =
            speed(turn, MEET_X, MID_X, MID_Y, MEET_Y) / speed(turn, MEET_Y, MID_Y, MID_X, MEET_X)

        /** Whether the middle needs a curve of its own, and its control point. */
        val middle = turn < 0.5f
        val middleY = if (middle) (2f * HALF - turnX + turnY * turnRun) / (1f + turnRun) else HALF
        val middleX = 2f * HALF - middleY

        fun partX(reach: Float): Float = partX + partXSlope * (reach - 1f)

        /** Where the tangent at the first end crosses the edge: the first control point. */
        fun edge(reach: Float): Float = partX(reach) - partY * partRun(reach)

        /** Where it crosses the second end's: the second control point. */
        fun bendY(reach: Float): Float =
            partY + (turnX - partX(reach) + (partY - turnY) * turnRun) / (partRun(reach) - turnRun)

        fun bendX(reach: Float): Float = partX(reach) + (bendY(reach) - partY) * partRun(reach)

        private fun partRun(reach: Float): Float = partRun + partRunSlope * (reach - 1f)
    }

    private const val HALF = (MEET_X + MEET_Y + 3f * (MID_X + MID_Y)) / 8f

    /** Within 0.0026 of the radius of Apple's curve: an eighth of a pixel up to [COARSE]. */
    private val coarse = Split(part = 0.75f, turn = 0.5f)
    private const val COARSE = 48f

    /** Within 0.0007 of the radius. */
    private val fine = Split(part = 0.375f, turn = 0.05f)

    // Each end is set this much (in radii) towards the corner from where its two tangents run
    // straight on into each other, which rounding would tip inwards as often as not.
    private const val OUT = 0.0003f

    /**
     * Below this radius (px) a corner is one quadratic, within an eighth of a pixel of the curve:
     * far from a page's origin, rounding would bend the parts of a finer one.
     */
    private const val TINY = 2f
    private const val TINY_REACH = 1.166f

    private fun bezier(t: Float, a: Float, b: Float, c: Float, d: Float): Float {
        val u = 1f - t
        return u * u * u * a + 3f * u * u * t * b + 3f * u * t * t * c + t * t * t * d
    }

    private fun speed(t: Float, a: Float, b: Float, c: Float, d: Float): Float {
        val u = 1f - t
        return 3f * u * u * (b - a) + 6f * u * t * (c - b) + 3f * t * t * (d - c)
    }

    // The same three cubics along a circle's arc, parted at the same angle: what a corner blends
    // from when a shape turns from round to continuous.
    private val angle = atan2(1f - MEET_X, 1f - MEET_Y)
    private val outerPull = 4f / 3f * tan(angle / 4f)
    private val middlePull = 4f / 3f * tan((PI.toFloat() / 2f - 2f * angle) / 4f)
    private val arcFirst = 1f - outerPull
    private val arcMeetX = 1f - sin(angle)
    private val arcMeetY = 1f - cos(angle)
    private val arcSecondX = arcMeetX + outerPull * cos(angle)
    private val arcSecondY = arcMeetY - outerPull * sin(angle)
    private val arcMidX = arcMeetX - middlePull * cos(angle)
    private val arcMidY = arcMeetY + middlePull * sin(angle)

    fun add(
        path: Path,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        topLeft: Float,
        topRight: Float,
        bottomRight: Float,
        bottomLeft: Float,
        smooth: Float,
    ) {
        val w = r - l
        val h = b - t
        var tl = max(0f, topLeft)
        var tr = max(0f, topRight)
        var br = max(0f, bottomRight)
        var bl = max(0f, bottomLeft)
        // As everywhere else: radii that don't fit beside each other all shrink alike.
        var fit = 1f
        if (tl + tr > w) fit = min(fit, w / (tl + tr))
        if (bl + br > w) fit = min(fit, w / (bl + br))
        if (tl + bl > h) fit = min(fit, h / (tl + bl))
        if (tr + br > h) fit = min(fit, h / (tr + br))
        tl *= fit
        tr *= fit
        br *= fit
        bl *= fit
        val top = reach(w, tl + tr, smooth)
        val right = reach(h, tr + br, smooth)
        val bottom = reach(w, bl + br, smooth)
        val left = reach(h, tl + bl, smooth)
        path.moveTo(l + tl * top, t)
        corner(path, r, t, tr, -1f, 0f, 0f, 1f, top, right, smooth, w - (tl + tr) * top)
        corner(path, r, b, br, 0f, -1f, -1f, 0f, right, bottom, smooth, h - (tr + br) * right)
        corner(path, l, b, bl, 1f, 0f, 0f, -1f, bottom, left, smooth, w - (bl + br) * bottom)
        corner(path, l, t, tl, 0f, 1f, 1f, 0f, left, top, smooth, h - (tl + bl) * left)
        path.close()
    }

    /** How far back both corners of a side start, in radii, when theirs add up to [radii]. */
    private fun reach(side: Float, radii: Float, smooth: Float): Float {
        val room = if (radii <= 0f) REACH else min(REACH, max(1f, side / radii))
        return 1f + (room - 1f) * smooth
    }

    private fun first(reach: Float): Float = FIRST + FIRST_SLOPE * (reach - 1f)

    private fun second(reach: Float): Float = SECOND + SECOND_SLOPE * (reach - 1f)

    /**
     * One corner at ([x], [y]): (ux, uy) points back along the edge it is reached on, (vx, vy)
     * along the edge it leaves on. [line] is how long the straight part before it is.
     */
    private fun corner(
        path: Path,
        x: Float,
        y: Float,
        radius: Float,
        ux: Float,
        uy: Float,
        vx: Float,
        vy: Float,
        reachIn: Float,
        reachOut: Float,
        smooth: Float,
        line: Float,
    ) {
        if (radius <= 0f) {
            path.lineTo(x, y)
            return
        }
        // From a unit curve to the page: `a` along the first edge, `b` along the second.
        fun px(a: Float, b: Float) = x + radius * (a * ux + b * vx)
        fun py(a: Float, b: Float) = y + radius * (a * uy + b * vy)
        if (radius < TINY) {
            val start = min(reachIn, TINY_REACH)
            val end = min(reachOut, TINY_REACH)
            if (line > 0.01f || start < reachIn) path.lineTo(px(start, 0f), py(start, 0f))
            path.quadTo(x, y, px(0f, end), py(0f, end))
            return
        }
        // Corners that share a whole side meet in the middle of it: a line there would be nothing
        // but
        // rounding, and could run backwards.
        if (line > 0.01f) path.lineTo(px(reachIn, 0f), py(reachIn, 0f))
        if (smooth == 1f) {
            val split = if (radius <= COARSE) coarse else fine
            val partY = split.partY - OUT
            val turnX = split.turnX - OUT
            val turnY = split.turnY - OUT
            val inEdge = split.edge(reachIn)
            val inX = split.partX(reachIn)
            val inBendX = split.bendX(reachIn)
            val inBendY = split.bendY(reachIn)
            path.quadTo(px(inEdge, 0f), py(inEdge, 0f), px(inX, partY), py(inX, partY))
            path.quadTo(
                px(inBendX, inBendY),
                py(inBendX, inBendY),
                px(turnX, turnY),
                py(turnX, turnY),
            )
            if (split.middle) {
                val x1 = split.middleX
                val y1 = split.middleY
                val half = HALF - OUT
                path.quadTo(px(x1, y1), py(x1, y1), px(half, half), py(half, half))
                path.quadTo(px(y1, x1), py(y1, x1), px(turnY, turnX), py(turnY, turnX))
            }
            val outEdge = split.edge(reachOut)
            val outX = split.partX(reachOut)
            val outBendX = split.bendX(reachOut)
            val outBendY = split.bendY(reachOut)
            path.quadTo(
                px(outBendY, outBendX),
                py(outBendY, outBendX),
                px(partY, outX),
                py(partY, outX),
            )
            path.quadTo(px(0f, outEdge), py(0f, outEdge), px(0f, reachOut), py(0f, reachOut))
            return
        }
        fun blend(arc: Float, continuous: Float) = arc + (continuous - arc) * smooth
        val secondY = blend(arcSecondY, 0f)
        val meetX = blend(arcMeetX, MEET_X)
        val meetY = blend(arcMeetY, MEET_Y)
        val midX = blend(arcMidX, MID_X)
        val midY = blend(arcMidY, MID_Y)
        val firstIn = blend(arcFirst, first(reachIn))
        val secondIn = blend(arcSecondX, second(reachIn))
        val firstOut = blend(arcFirst, first(reachOut))
        val secondOut = blend(arcSecondX, second(reachOut))
        path.cubicTo(
            px(firstIn, 0f),
            py(firstIn, 0f),
            px(secondIn, secondY),
            py(secondIn, secondY),
            px(meetX, meetY),
            py(meetX, meetY),
        )
        path.cubicTo(
            px(midX, midY),
            py(midX, midY),
            px(midY, midX),
            py(midY, midX),
            px(meetY, meetX),
            py(meetY, meetX),
        )
        path.cubicTo(
            px(secondY, secondOut),
            py(secondY, secondOut),
            px(0f, firstOut),
            py(0f, firstOut),
            px(0f, reachOut),
            py(0f, reachOut),
        )
    }
}
