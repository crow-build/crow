package crow.ui.node

import crow.ui.DrawPath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * SVG path data (`d`) to a [DrawPath]: every command, absolute and relative (M L H V C S Q T A Z),
 * implicit repeats, numbers in any SVG form (`-.5e2`, `1.5.5` as two numbers, flags without
 * separators in arcs). Arcs become cubic Béziers. What icon sets ship (Material's vectors, Lucide,
 * Phosphor, Heroicons, Tabler, custom SVGs) parses without a converter.
 */
internal object SvgPath {
    fun parse(d: String, into: DrawPath = DrawPath()): DrawPath {
        val r = Reader(d)
        var cmd = ' '
        var x = 0f
        var y = 0f
        var startX = 0f
        var startY = 0f
        // The last control point, for the smooth curves (S and T reflect it).
        var cx = 0f
        var cy = 0f
        var prev = ' '
        while (true) {
            r.skipSeparators()
            if (r.done()) break
            val c = r.peek()
            if (c.isLetter()) {
                require(prev != ' ' || c == 'M' || c == 'm') {
                    "SVG path data must start with a moveto (M): \"${d.take(40)}\""
                }
                cmd = c
                r.next()
            } else if (cmd == ' ') {
                throw IllegalArgumentException(
                    "SVG path data must start with a command: \"${d.take(40)}\""
                )
            }
            val rel = cmd.isLowerCase()
            when (cmd.uppercaseChar()) {
                'M' -> {
                    var nx = r.number()
                    var ny = r.number()
                    if (rel) {
                        nx += x
                        ny += y
                    }
                    into.moveTo(nx, ny)
                    x = nx
                    y = ny
                    startX = nx
                    startY = ny
                    // Pairs after a moveto are linetos.
                    cmd = if (rel) 'l' else 'L'
                    prev = 'M'
                    continue
                }
                'L' -> {
                    var nx = r.number()
                    var ny = r.number()
                    if (rel) {
                        nx += x
                        ny += y
                    }
                    into.lineTo(nx, ny)
                    x = nx
                    y = ny
                }
                'H' -> {
                    var nx = r.number()
                    if (rel) nx += x
                    into.lineTo(nx, y)
                    x = nx
                }
                'V' -> {
                    var ny = r.number()
                    if (rel) ny += y
                    into.lineTo(x, ny)
                    y = ny
                }
                'C' -> {
                    var x1 = r.number()
                    var y1 = r.number()
                    var x2 = r.number()
                    var y2 = r.number()
                    var nx = r.number()
                    var ny = r.number()
                    if (rel) {
                        x1 += x
                        y1 += y
                        x2 += x
                        y2 += y
                        nx += x
                        ny += y
                    }
                    into.cubicTo(x1, y1, x2, y2, nx, ny)
                    cx = x2
                    cy = y2
                    x = nx
                    y = ny
                }
                'S' -> {
                    val x1 = if (prev == 'C' || prev == 'S') 2 * x - cx else x
                    val y1 = if (prev == 'C' || prev == 'S') 2 * y - cy else y
                    var x2 = r.number()
                    var y2 = r.number()
                    var nx = r.number()
                    var ny = r.number()
                    if (rel) {
                        x2 += x
                        y2 += y
                        nx += x
                        ny += y
                    }
                    into.cubicTo(x1, y1, x2, y2, nx, ny)
                    cx = x2
                    cy = y2
                    x = nx
                    y = ny
                }
                'Q' -> {
                    var x1 = r.number()
                    var y1 = r.number()
                    var nx = r.number()
                    var ny = r.number()
                    if (rel) {
                        x1 += x
                        y1 += y
                        nx += x
                        ny += y
                    }
                    into.quadTo(x1, y1, nx, ny)
                    cx = x1
                    cy = y1
                    x = nx
                    y = ny
                }
                'T' -> {
                    val x1 = if (prev == 'Q' || prev == 'T') 2 * x - cx else x
                    val y1 = if (prev == 'Q' || prev == 'T') 2 * y - cy else y
                    var nx = r.number()
                    var ny = r.number()
                    if (rel) {
                        nx += x
                        ny += y
                    }
                    into.quadTo(x1, y1, nx, ny)
                    cx = x1
                    cy = y1
                    x = nx
                    y = ny
                }
                'A' -> {
                    val rx = r.number()
                    val ry = r.number()
                    val rotation = r.number()
                    val large = r.flag()
                    val sweep = r.flag()
                    var nx = r.number()
                    var ny = r.number()
                    if (rel) {
                        nx += x
                        ny += y
                    }
                    arcTo(into, x, y, rx, ry, rotation, large, sweep, nx, ny)
                    x = nx
                    y = ny
                }
                'Z' -> {
                    into.close()
                    x = startX
                    y = startY
                }
                else -> throw IllegalArgumentException("Unknown SVG path command '$cmd'")
            }
            prev = cmd.uppercaseChar()
            if (cmd.uppercaseChar() == 'Z') cmd = ' ' // a command must follow a closepath
        }
        return into
    }

    /**
     * An SVG elliptical arc as cubic Béziers (the endpoint-to-center conversion of SVG's spec,
     * F.6).
     */
    private fun arcTo(
        path: DrawPath,
        x0: Float,
        y0: Float,
        rxIn: Float,
        ryIn: Float,
        angle: Float,
        large: Boolean,
        sweep: Boolean,
        x: Float,
        y: Float,
    ) {
        if (x0 == x && y0 == y) return
        var rx = abs(rxIn)
        var ry = abs(ryIn)
        if (rx == 0f || ry == 0f) {
            path.lineTo(x, y)
            return
        }
        val phi = angle.toDouble() * (PI / 180.0)
        val cosPhi = cos(phi)
        val sinPhi = sin(phi)
        val dx = (x0 - x) / 2.0
        val dy = (y0 - y) / 2.0
        val x1p = cosPhi * dx + sinPhi * dy
        val y1p = -sinPhi * dx + cosPhi * dy
        // Radii too small for the endpoints are scaled up just enough.
        val lambda = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
        if (lambda > 1) {
            val s = sqrt(lambda).toFloat()
            rx *= s
            ry *= s
        }
        val rx2 = rx.toDouble() * rx
        val ry2 = ry.toDouble() * ry
        val num = rx2 * ry2 - rx2 * y1p * y1p - ry2 * x1p * x1p
        val den = rx2 * y1p * y1p + ry2 * x1p * x1p
        var coef = if (den == 0.0) 0.0 else sqrt(maxOf(0.0, num / den))
        if (large == sweep) coef = -coef
        val cxp = coef * (rx * y1p / ry)
        val cyp = coef * -(ry * x1p / rx)
        val cx = cosPhi * cxp - sinPhi * cyp + (x0 + x) / 2.0
        val cy = sinPhi * cxp + cosPhi * cyp + (y0 + y) / 2.0
        val theta1 = atan2((y1p - cyp) / ry, (x1p - cxp) / rx)
        var dTheta = atan2((-y1p - cyp) / ry, (-x1p - cxp) / rx) - theta1
        if (sweep && dTheta < 0) dTheta += 2 * PI
        if (!sweep && dTheta > 0) dTheta -= 2 * PI
        // At most a quarter turn per cubic keeps the approximation within a hair.
        val segments = ceil(abs(dTheta) / (PI / 2)).toInt().coerceAtLeast(1)
        val delta = dTheta / segments
        val t = 4.0 / 3.0 * tan(delta / 4)
        var theta = theta1
        for (i in 0 until segments) {
            val cos1 = cos(theta)
            val sin1 = sin(theta)
            val theta2 = theta + delta
            val cos2 = cos(theta2)
            val sin2 = sin(theta2)
            // Points on the unit circle, then scaled, rotated and moved to the ellipse.
            fun px(ux: Double, uy: Double) = (cosPhi * rx * ux - sinPhi * ry * uy + cx).toFloat()
            fun py(ux: Double, uy: Double) = (sinPhi * rx * ux + cosPhi * ry * uy + cy).toFloat()
            path.cubicTo(
                px(cos1 - t * sin1, sin1 + t * cos1),
                py(cos1 - t * sin1, sin1 + t * cos1),
                px(cos2 + t * sin2, sin2 - t * cos2),
                py(cos2 + t * sin2, sin2 - t * cos2),
                px(cos2, sin2),
                py(cos2, sin2),
            )
            theta = theta2
        }
    }

    private class Reader(private val s: String) {
        private var i = 0

        fun done() = i >= s.length

        fun peek() = s[i]

        fun next() {
            i++
        }

        fun skipSeparators() {
            while (
                i < s.length &&
                    (s[i] == ' ' || s[i] == ',' || s[i] == '\n' || s[i] == '\t' || s[i] == '\r')
            ) i++
        }

        /** An arc flag: a single 0 or 1, which SVG allows without a separator after it. */
        fun flag(): Boolean {
            skipSeparators()
            require(i < s.length) { "SVG path data ended inside an arc" }
            val c = s[i++]
            require(c == '0' || c == '1') { "An SVG arc flag must be 0 or 1, was '$c'" }
            return c == '1'
        }

        fun number(): Float {
            skipSeparators()
            val start = i
            if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
            var dot = false
            while (i < s.length) {
                val c = s[i]
                if (c.isDigit()) i++
                else if (c == '.' && !dot) {
                    dot = true
                    i++
                } else break
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
                while (i < s.length && s[i].isDigit()) i++
            }
            require(i > start) {
                "Expected a number at ${start} in SVG path data: \"${s.substring(start, minOf(s.length, start + 20))}\""
            }
            return s.substring(start, i).toFloat()
        }
    }
}
