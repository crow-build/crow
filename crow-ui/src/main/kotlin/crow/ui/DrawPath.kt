package crow.ui

import android.graphics.Path
import crow.ui.node.addContinuousRect

public typealias PlatformPath = Path

public class DrawPath {
    internal val platform: Path = Path()
    private val radiiScratch: FloatArray = FloatArray(8)

    public fun reset() {
        platform.reset()
    }

    public fun moveTo(x: Float, y: Float) {
        platform.moveTo(x, y)
    }

    public fun lineTo(x: Float, y: Float) {
        platform.lineTo(x, y)
    }

    public fun quadTo(x1: Float, y1: Float, x2: Float, y2: Float) {
        platform.quadTo(x1, y1, x2, y2)
    }

    public fun cubicTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
        platform.cubicTo(x1, y1, x2, y2, x3, y3)
    }

    public fun arcTo(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        startAngleDegrees: Float,
        sweepAngleDegrees: Float,
        forceMoveTo: Boolean = false,
    ) {
        platform.arcTo(left, top, right, bottom, startAngleDegrees, sweepAngleDegrees, forceMoveTo)
    }

    /** Adds a rounded rectangle; [continuous] as in [ContinuousCornerShape]. */
    public fun addRoundRect(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radius: Float,
        continuous: Boolean = false,
    ) {
        if (continuous) platform.addContinuousRect(left, top, right, bottom, radius)
        else platform.addRoundRect(left, top, right, bottom, radius, radius, Path.Direction.CW)
    }

    public fun addRoundRect(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        topLeftRadius: Float,
        topRightRadius: Float,
        bottomRightRadius: Float,
        bottomLeftRadius: Float,
    ) {
        val r = radiiScratch
        r[0] = topLeftRadius
        r[1] = topLeftRadius
        r[2] = topRightRadius
        r[3] = topRightRadius
        r[4] = bottomRightRadius
        r[5] = bottomRightRadius
        r[6] = bottomLeftRadius
        r[7] = bottomLeftRadius
        platform.addRoundRect(left, top, right, bottom, r, Path.Direction.CW)
    }

    public fun close() {
        platform.close()
    }

    internal fun addRect(left: Float, top: Float, right: Float, bottom: Float) {
        platform.addRect(left, top, right, bottom, Path.Direction.CW)
    }

    internal fun setEvenOddFill(evenOdd: Boolean) {
        platform.fillType = if (evenOdd) Path.FillType.EVEN_ODD else Path.FillType.WINDING
    }

    internal fun unionWith(first: DrawPath, second: DrawPath) {
        platform.op(first.platform, second.platform, Path.Op.UNION)
    }

    internal fun copyIntoPlatform(target: PlatformPath) {
        target.set(platform)
    }

    /** Returns the underlying Android [Path] for platform interop and Android host tests. */
    public fun asAndroidPath(): Path = platform
}
