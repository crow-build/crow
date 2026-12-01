package crow.material3

import crow.ui.DrawPath
import crow.ui.Stroke
import crow.ui.StrokeCap
import crow.ui.StrokeJoin
import kotlin.math.hypot

/**
 * Shared internal checkmark geometry helper for Material 3 components ([Checkbox],
 * [SegmentedButtonDefaults.Icon]) so per-frame `drawBehind` recordings allocate nothing.
 *
 * Caches the leg lengths, reused partial [DrawPath], and [Stroke] across frames, rebuilding
 * geometry only when the box's pixel dimensions or stroke width change. Normalized coordinates
 * `(0.2, 0.5) → (0.4, 0.7) → (0.8, 0.3)` place the two 45° legs symmetrically inside an 18 × 18 dp
 * box (strictly clear of a 2 dp perimeter border).
 */
internal class CheckmarkDrawing {
    private val segmentPath = DrawPath()
    private var builtWidth = -1f
    private var builtHeight = -1f
    private var x0 = 0f
    private var y0 = 0f
    private var x1 = 0f
    private var y1 = 0f
    private var x2 = 0f
    private var y2 = 0f
    private var leg1Length = 0f
    private var leg2Length = 0f
    private var totalLength = 0f
    private var cachedStroke: Stroke? = null

    /**
     * Full path length in px for the last prepared box size (0 before the first non-empty draw).
     */
    internal val length: Float
        get() = totalLength

    /**
     * Rebuilds cached vertex coordinates and leg lengths only when the box's pixel dimensions
     * change.
     */
    internal fun prepare(width: Float, height: Float) {
        if (width == builtWidth && height == builtHeight) return
        builtWidth = width
        builtHeight = height
        x0 = width * CHECK_LEFT_X
        y0 = height * CHECK_LEFT_Y
        x1 = width * CHECK_VERTEX_X
        y1 = height * CHECK_VERTEX_Y
        x2 = width * CHECK_RIGHT_X
        y2 = height * CHECK_RIGHT_Y
        leg1Length = hypot(x1 - x0, y1 - y0)
        leg2Length = hypot(x2 - x1, y2 - y1)
        totalLength = leg1Length + leg2Length
    }

    /**
     * Populates and returns the reused [DrawPath] covering `[0, totalLength * fraction]` of the
     * checkmark for [fraction] in `0f..1f`, or `null` when nothing should be drawn (`fraction <=
     * 0f`).
     */
    internal fun segment(width: Float, height: Float, fraction: Float): DrawPath? {
        if (fraction.isNaN()) return null
        val clamped = fraction.coerceIn(0f, 1f)
        if (clamped <= 0f || width <= 0f || height <= 0f) return null
        prepare(width, height)
        if (totalLength <= 0f) return null
        val dist = totalLength * clamped
        segmentPath.reset()
        segmentPath.moveTo(x0, y0)
        if (dist <= leg1Length && leg1Length > 0f) {
            val t1 = dist / leg1Length
            segmentPath.lineTo(x0 + (x1 - x0) * t1, y0 + (y1 - y0) * t1)
        } else {
            segmentPath.lineTo(x1, y1)
            if (leg2Length > 0f) {
                val t2 = ((dist - leg1Length) / leg2Length).coerceIn(0f, 1f)
                segmentPath.lineTo(x1 + (x2 - x1) * t2, y1 + (y2 - y1) * t2)
            }
        }
        return segmentPath
    }

    /**
     * Returns a cached round-capped, round-joined [Stroke] for [widthPx] (allocated once per
     * width).
     */
    internal fun stroke(widthPx: Float): Stroke =
        cachedStroke?.takeIf { it.width == widthPx }
            ?: Stroke(widthPx, StrokeCap.Round, StrokeJoin.Round).also { cachedStroke = it }

    internal companion object {
        const val CHECK_LEFT_X: Float = 0.2f
        const val CHECK_LEFT_Y: Float = 0.5f
        const val CHECK_VERTEX_X: Float = 0.4f
        const val CHECK_VERTEX_Y: Float = 0.7f
        const val CHECK_RIGHT_X: Float = 0.8f
        const val CHECK_RIGHT_Y: Float = 0.3f
    }
}
