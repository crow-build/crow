package crow.ui

/** How a shape is painted: filled ([Fill]) or outlined ([Stroke]). */
public sealed class DrawStyle

/** Paints the shape's inside. */
public object Fill : DrawStyle()

/**
 * Paints the shape's outline `width` px wide, centered on its edge. A draw block that runs every
 * frame should reuse a single [Stroke] instance rather than allocating one per frame.
 *
 * @param width Stroke thickness in pixels.
 * @param cap Cap style applied to the endpoints of open paths and lines.
 * @param join Join style applied where path segments meet at an angle.
 */
public class Stroke(
    public val width: Float,
    public val cap: StrokeCap = StrokeCap.Butt,
    public val join: StrokeJoin = StrokeJoin.Miter,
) : DrawStyle()

/** How the endpoints of an open line or arc stroke are capped. */
public enum class StrokeCap {
    /** Ends abruptly at the exact endpoint with no extension. */
    Butt,

    /** Projects a semicircle of radius half the stroke width past each endpoint. */
    Round,

    /** Projects a square cap of half the stroke width past each endpoint. */
    Square,
}

/** How two stroked segments are joined at a corner. */
public enum class StrokeJoin {
    /** Extends outer edges to meet at a sharp point. */
    Miter,

    /** Connects outer edges with a circular arc. */
    Round,

    /** Connects outer edges with a straight chamfered line. */
    Bevel,
}
