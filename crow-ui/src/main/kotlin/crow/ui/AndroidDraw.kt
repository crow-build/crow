package crow.ui

import android.graphics.Paint

private val StrokeCap.platform: Paint.Cap
    get() =
        when (this) {
            StrokeCap.Butt -> Paint.Cap.BUTT
            StrokeCap.Round -> Paint.Cap.ROUND
            StrokeCap.Square -> Paint.Cap.SQUARE
        }

private val StrokeJoin.platform: Paint.Join
    get() =
        when (this) {
            StrokeJoin.Miter -> Paint.Join.MITER
            StrokeJoin.Round -> Paint.Join.ROUND
            StrokeJoin.Bevel -> Paint.Join.BEVEL
        }

// Drawing happens on the UI thread, one call at a time: two configured paints serve every
// scope, and each call sets only what differs (no reset per call).
private val drawFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
private val drawStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

private fun paint(color: Int, style: DrawStyle): Paint =
    if (style is Stroke) strokePaint(color, style.width, style.cap.platform, style.join.platform)
    else drawFillPaint.also { it.color = color }

private fun strokePaint(color: Int, width: Float, cap: Paint.Cap, join: Paint.Join): Paint {
    val p = drawStrokePaint
    p.color = color
    p.strokeWidth = width
    p.strokeCap = cap
    p.strokeJoin = join
    return p
}

private inline fun DrawScope.withBrushPaint(brush: Brush, style: DrawStyle, draw: (Paint) -> Unit) {
    val p =
        if (style is Stroke) {
            drawStrokePaint.also {
                it.strokeWidth = style.width
                it.strokeCap = style.cap.platform
                it.strokeJoin = style.join.platform
            }
        } else {
            drawFillPaint
        }
    applyBrushToPaint(node, p, brush, width, height, canvas.isHardwareAccelerated)
    try {
        draw(p)
    } finally {
        p.shader = null
    }
}

private inline fun DrawScope.withStrokeBrushPaint(
    brush: Brush,
    strokeWidth: Float,
    cap: Paint.Cap,
    join: Paint.Join,
    draw: (Paint) -> Unit,
) {
    val p = drawStrokePaint
    p.strokeWidth = strokeWidth
    p.strokeCap = cap
    p.strokeJoin = join
    applyBrushToPaint(node, p, brush, width, height, canvas.isHardwareAccelerated)
    try {
        draw(p)
    } finally {
        p.shader = null
    }
}

internal fun DrawScope.platformDrawRect(
    color: Int,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    style: DrawStyle,
) {
    canvas.drawRect(left, top, right, bottom, paint(color, style))
}

internal fun DrawScope.platformDrawRect(
    brush: Brush,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    style: DrawStyle,
) {
    withBrushPaint(brush, style) { canvas.drawRect(left, top, right, bottom, it) }
}

internal fun DrawScope.platformStrokeRect(
    color: Int,
    strokeWidth: Float,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
) {
    canvas.drawRect(
        left,
        top,
        right,
        bottom,
        strokePaint(color, strokeWidth, Paint.Cap.BUTT, Paint.Join.MITER),
    )
}

internal fun DrawScope.platformStrokeRect(
    brush: Brush,
    strokeWidth: Float,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
) {
    withStrokeBrushPaint(brush, strokeWidth, Paint.Cap.BUTT, Paint.Join.MITER) {
        canvas.drawRect(left, top, right, bottom, it)
    }
}

internal fun DrawScope.platformDrawRoundRect(
    color: Int,
    cornerRadius: Float,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    style: DrawStyle,
) {
    canvas.drawRoundRect(left, top, right, bottom, cornerRadius, cornerRadius, paint(color, style))
}

internal fun DrawScope.platformDrawRoundRect(
    brush: Brush,
    cornerRadius: Float,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    style: DrawStyle,
) {
    withBrushPaint(brush, style) {
        canvas.drawRoundRect(left, top, right, bottom, cornerRadius, cornerRadius, it)
    }
}

internal fun DrawScope.platformDrawCircle(
    color: Int,
    radius: Float,
    centerX: Float,
    centerY: Float,
    style: DrawStyle,
) {
    canvas.drawCircle(centerX, centerY, radius, paint(color, style))
}

internal fun DrawScope.platformDrawCircle(
    brush: Brush,
    radius: Float,
    centerX: Float,
    centerY: Float,
    style: DrawStyle,
) {
    withBrushPaint(brush, style) { canvas.drawCircle(centerX, centerY, radius, it) }
}

internal fun DrawScope.platformDrawOval(
    color: Int,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    style: DrawStyle,
) {
    canvas.drawOval(left, top, right, bottom, paint(color, style))
}

internal fun DrawScope.platformDrawOval(
    brush: Brush,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    style: DrawStyle,
) {
    withBrushPaint(brush, style) { canvas.drawOval(left, top, right, bottom, it) }
}

internal fun DrawScope.platformDrawLine(
    color: Int,
    startX: Float,
    startY: Float,
    endX: Float,
    endY: Float,
    strokeWidth: Float,
    cap: StrokeCap,
) {
    canvas.drawLine(
        startX,
        startY,
        endX,
        endY,
        strokePaint(color, strokeWidth, cap.platform, Paint.Join.MITER),
    )
}

internal fun DrawScope.platformDrawLine(
    brush: Brush,
    startX: Float,
    startY: Float,
    endX: Float,
    endY: Float,
    strokeWidth: Float,
    cap: StrokeCap,
) {
    withStrokeBrushPaint(brush, strokeWidth, cap.platform, Paint.Join.MITER) {
        canvas.drawLine(startX, startY, endX, endY, it)
    }
}

internal fun DrawScope.platformDrawArc(
    color: Int,
    startAngle: Float,
    sweepAngle: Float,
    useCenter: Boolean,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    style: DrawStyle,
) {
    canvas.drawArc(left, top, right, bottom, startAngle, sweepAngle, useCenter, paint(color, style))
}

internal fun DrawScope.platformDrawArc(
    brush: Brush,
    startAngle: Float,
    sweepAngle: Float,
    useCenter: Boolean,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    style: DrawStyle,
) {
    withBrushPaint(brush, style) {
        canvas.drawArc(left, top, right, bottom, startAngle, sweepAngle, useCenter, it)
    }
}

internal fun DrawScope.platformDrawPlatformPath(path: PlatformPath, color: Int, style: DrawStyle) {
    canvas.drawPath(path, paint(color, style))
}

internal fun DrawScope.platformDrawPlatformPath(
    path: PlatformPath,
    brush: Brush,
    style: DrawStyle,
) {
    withBrushPaint(brush, style) { canvas.drawPath(path, it) }
}

internal fun DrawScope.platformDrawPortablePath(path: DrawPath, color: Int, style: DrawStyle) {
    canvas.drawPath(path.platform, paint(color, style))
}

internal fun DrawScope.platformDrawPortablePath(path: DrawPath, brush: Brush, style: DrawStyle) {
    withBrushPaint(brush, style) { canvas.drawPath(path.platform, it) }
}

internal fun DrawScope.platformClipToRoundRect(
    path: PlatformPath,
    radius: Float,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    outside: Boolean,
) {
    path.addRoundRect(left, top, right, bottom, radius, radius, android.graphics.Path.Direction.CW)
    if (outside) canvas.clipOutPath(path) else canvas.clipPath(path)
}

internal inline fun DrawScope.platformDrawAsLight(backdrop: Float, content: () -> Unit) {
    if (android.os.Build.VERSION.SDK_INT < 29) return content()
    // The content's shape in black darkens what's beneath, then its colors are added on top.
    val dim = 1f - backdrop.coerceIn(0f, 1f)
    if (dim > 0f) {
        val shade = android.graphics.Paint()
        val matrix = android.graphics.ColorMatrix(FloatArray(20).also { it[18] = dim })
        shade.colorFilter = android.graphics.ColorMatrixColorFilter(matrix)
        val count = canvas.saveLayer(0f, 0f, width, height, shade)
        content()
        canvas.restoreToCount(count)
    }
    val add = android.graphics.Paint().apply { blendMode = android.graphics.BlendMode.PLUS }
    val count = canvas.saveLayer(0f, 0f, width, height, add)
    content()
    canvas.restoreToCount(count)
}
