package crow.ui.node

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock

/**
 * Indeterminate circular progress indicator node (draw phase only).
 *
 * Draws a continuously rotating and sweeping arc driven by `SystemClock.uptimeMillis()` and asks
 * for the next frame each time it is drawn; when hidden or dormant, that stops by itself. Only its
 * own layer is recorded again and repainted. Initializes its accessibility [role] to
 * [ROLE_PROGRESS].
 *
 * Main-thread only; does not trigger layout passes while animating.
 */
public class SpinnerNode : LNode(BOX) {
    /** ARGB stroke color of the spinning arc. Read during the draw phase. */
    public var color: Int = 0xFF6750A4.toInt()

    /** Stroke width of the spinning arc in pixels. Read during the draw phase. */
    public var strokeWidth: Float = 8f
    private val start = SystemClock.uptimeMillis()
    private val oval = RectF()

    init {
        role = ROLE_PROGRESS
        set(F_PROMOTE, true) // a layer of its own, so a frame of it redraws nothing else
    }

    override fun drawContent(canvas: Canvas, ox: Float, oy: Float) {
        val left = contentInsetLeft
        val top = contentInsetTop
        val w = (measuredWidth - left - contentInsetRight).toFloat()
        val h = (measuredHeight - top - contentInsetBottom).toFloat()
        val inset = strokeWidth / 2
        oval.set(ox + left + inset, oy + top + inset, ox + left + w - inset, oy + top + h - inset)
        val t = (SystemClock.uptimeMillis() - start) % 1333L / 1333f
        val sweep = 30f + 240f * (if (t < 0.5f) t * 2 else 2 - t * 2)
        val rotation = (SystemClock.uptimeMillis() - start) % 1100L / 1100f * 360f
        DrawReach.current?.add(
            canvas,
            oval.left - strokeWidth,
            oval.top - strokeWidth,
            oval.right + strokeWidth,
            oval.bottom + strokeWidth,
        )
        paint.color = color
        paint.strokeWidth = strokeWidth
        canvas.drawArc(oval, rotation, sweep, false, paint)
        hostOf(this)?.redrawNextFrame(this)
    }

    private companion object {
        val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
            }
    }
}
