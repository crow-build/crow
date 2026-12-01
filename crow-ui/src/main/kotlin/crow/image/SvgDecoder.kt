package crow.image

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.Xml
import crow.ui.node.SvgPath
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.math.roundToInt
import org.xmlpull.v1.XmlPullParser

/**
 * Self-contained Android SVG vector [Decoder] with zero third-party dependencies (IMAGE-V2.md
 * §3.2).
 *
 * Parses `<svg>` (`viewBox`, `width`, `height`), `<g>` groups (inherited `fill`, `stroke`,
 * `opacity`, `transform`), `<path d="...">` (all SVG path commands via Crow's [SvgPath]), `<rect>`
 * (including `rx`/`ry`), `<circle>`, `<ellipse>`, `<line>`, `<polyline>`, and `<polygon>` and
 * rasterizes cleanly at exact target dimensions using anti-aliased Android [Canvas] drawing.
 *
 * Register via `ImageLoader.Builder(context).components { add(SvgDecoder.Factory()) }`.
 */
public class SvgDecoder(
    private val source: ImageSource,
    private val options: DecodeOptions,
) : Decoder {

    override suspend fun decode(): DecodeResult {
        val bytes = source.readBytes()
        if (bytes.isEmpty()) throw IOException("Empty SVG payload")
        val bitmap = renderSvg(bytes, options.widthPx, options.heightPx)
        return DecodeResult(image = bitmap, isSampled = false)
    }

    /** [Decoder.Factory] matching `image/svg+xml` MIME types or XML/SVG leading markup. */
    public class Factory : Decoder.Factory {
        override fun create(
            result: SourceFetchResult,
            options: DecodeOptions,
            context: PipelineContext,
        ): Decoder? {
            if (!isSvg(result)) return null
            return SvgDecoder(result.source, options)
        }

        private fun isSvg(result: SourceFetchResult): Boolean {
            if (result.mimeType.equals("image/svg+xml", ignoreCase = true)) return true
            val path = result.source.filePathOrNull
            if (path != null && path.substringBefore('?').lowercase().endsWith(".svg")) return true
            val bytes = (result.source as? ByteArrayImageSource)?.bytes ?: return false
            return looksLikeSvg(bytes)
        }
    }

    public companion object {
        internal fun looksLikeSvg(bytes: ByteArray): Boolean {
            if (bytes.size < 4) return false
            val prefixLen = minOf(bytes.size, 512)
            val head = bytes.decodeToString(0, prefixLen).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            if (head.startsWith("<svg", ignoreCase = true)) return true
            if (
                head.startsWith("<?xml", ignoreCase = true) ||
                    head.startsWith("<!DOCTYPE svg", ignoreCase = true)
            ) {
                return head.contains("<svg", ignoreCase = true)
            }
            return false
        }
    }
}

private data class SvgStyle(
    val fillColor: Int? = Color.BLACK,
    val fillOpacity: Float = 1f,
    val fillEvenOdd: Boolean = false,
    val strokeColor: Int? = null,
    val strokeWidth: Float = 1f,
    val strokeOpacity: Float = 1f,
    val strokeCap: Paint.Cap = Paint.Cap.BUTT,
    val strokeJoin: Paint.Join = Paint.Join.MITER,
    val opacity: Float = 1f,
)

private sealed interface SvgNode {
    val style: SvgStyle
    val transform: Matrix?

    data class Group(
        override val style: SvgStyle,
        override val transform: Matrix?,
        val children: MutableList<SvgNode> = ArrayList(),
    ) : SvgNode

    data class Shape(
        override val style: SvgStyle,
        override val transform: Matrix?,
        val path: Path,
    ) : SvgNode
}

private fun renderSvg(bytes: ByteArray, boxW: Int, boxH: Int): Bitmap {
    val parser = Xml.newPullParser()
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    parser.setInput(ByteArrayInputStream(bytes), "UTF-8")

    var vbX = 0f
    var vbY = 0f
    var vbW = -1f
    var vbH = -1f
    var attrW = -1f
    var attrH = -1f

    val rootGroup = SvgNode.Group(SvgStyle(), null)
    val groupStack = ArrayList<SvgNode.Group>()
    var inDefs = 0
    var seenSvg = false

    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
        when (event) {
            XmlPullParser.START_TAG -> {
                val tag = parser.name.substringAfter(':').lowercase()
                if (
                    tag == "defs" ||
                        tag == "clippath" ||
                        tag == "mask" ||
                        tag == "style" ||
                        tag == "title" ||
                        tag == "desc"
                ) {
                    inDefs++
                } else if (inDefs == 0) {
                    val parent = groupStack.lastOrNull() ?: rootGroup
                    val attrs = readAttributes(parser)
                    val style = resolveStyle(parent.style, attrs)
                    val transform = parseTransform(attrs["transform"])
                    when (tag) {
                        "svg" -> {
                            seenSvg = true
                            attrs["viewbox"]?.let { vb ->
                                val nums = parseFloatList(vb)
                                if (nums.size >= 4) {
                                    vbX = nums[0]
                                    vbY = nums[1]
                                    vbW = nums[2]
                                    vbH = nums[3]
                                }
                            }
                            attrs["width"]?.let { parseLength(it)?.let { w -> attrW = w } }
                            attrs["height"]?.let { parseLength(it)?.let { h -> attrH = h } }
                            val g = SvgNode.Group(style, transform)
                            if (groupStack.isEmpty()) {
                                rootGroup.children.add(g)
                            } else {
                                parent.children.add(g)
                            }
                            groupStack.add(g)
                        }
                        "g" -> {
                            val g = SvgNode.Group(style, transform)
                            parent.children.add(g)
                            groupStack.add(g)
                        }
                        "path" -> {
                            val d = attrs["d"]
                            if (!d.isNullOrBlank()) {
                                val path = SvgPath.parse(d).asAndroidPath()
                                path.fillType =
                                    if (style.fillEvenOdd) Path.FillType.EVEN_ODD
                                    else Path.FillType.WINDING
                                parent.children.add(SvgNode.Shape(style, transform, path))
                            }
                        }
                        "rect" -> {
                            val x = attrs["x"]?.let(::parseLength) ?: 0f
                            val y = attrs["y"]?.let(::parseLength) ?: 0f
                            val w = attrs["width"]?.let(::parseLength) ?: 0f
                            val h = attrs["height"]?.let(::parseLength) ?: 0f
                            if (w > 0f && h > 0f) {
                                var rx = attrs["rx"]?.let(::parseLength) ?: -1f
                                var ry = attrs["ry"]?.let(::parseLength) ?: -1f
                                if (rx < 0f && ry >= 0f) rx = ry
                                if (ry < 0f && rx >= 0f) ry = rx
                                val path = Path()
                                val rect = RectF(x, y, x + w, y + h)
                                if (rx > 0f || ry > 0f) {
                                    path.addRoundRect(
                                        rect,
                                        rx.coerceAtMost(w / 2f),
                                        ry.coerceAtMost(h / 2f),
                                        Path.Direction.CW,
                                    )
                                } else {
                                    path.addRect(rect, Path.Direction.CW)
                                }
                                parent.children.add(SvgNode.Shape(style, transform, path))
                            }
                        }
                        "circle" -> {
                            val cx = attrs["cx"]?.let(::parseLength) ?: 0f
                            val cy = attrs["cy"]?.let(::parseLength) ?: 0f
                            val r = attrs["r"]?.let(::parseLength) ?: 0f
                            if (r > 0f) {
                                val path = Path().apply { addCircle(cx, cy, r, Path.Direction.CW) }
                                parent.children.add(SvgNode.Shape(style, transform, path))
                            }
                        }
                        "ellipse" -> {
                            val cx = attrs["cx"]?.let(::parseLength) ?: 0f
                            val cy = attrs["cy"]?.let(::parseLength) ?: 0f
                            val rx = attrs["rx"]?.let(::parseLength) ?: 0f
                            val ry = attrs["ry"]?.let(::parseLength) ?: 0f
                            if (rx > 0f && ry > 0f) {
                                val path =
                                    Path().apply {
                                        addOval(
                                            RectF(cx - rx, cy - ry, cx + rx, cy + ry),
                                            Path.Direction.CW,
                                        )
                                    }
                                parent.children.add(SvgNode.Shape(style, transform, path))
                            }
                        }
                        "line" -> {
                            val x1 = attrs["x1"]?.let(::parseLength) ?: 0f
                            val y1 = attrs["y1"]?.let(::parseLength) ?: 0f
                            val x2 = attrs["x2"]?.let(::parseLength) ?: 0f
                            val y2 = attrs["y2"]?.let(::parseLength) ?: 0f
                            val path =
                                Path().apply {
                                    moveTo(x1, y1)
                                    lineTo(x2, y2)
                                }
                            parent.children.add(
                                SvgNode.Shape(style.copy(fillColor = null), transform, path)
                            )
                        }
                        "polyline",
                        "polygon" -> {
                            val pts = attrs["points"]?.let(::parseFloatList).orEmpty()
                            if (pts.size >= 4) {
                                val path = Path()
                                path.moveTo(pts[0], pts[1])
                                var i = 2
                                while (i + 1 < pts.size) {
                                    path.lineTo(pts[i], pts[i + 1])
                                    i += 2
                                }
                                if (tag == "polygon") path.close()
                                path.fillType =
                                    if (style.fillEvenOdd) Path.FillType.EVEN_ODD
                                    else Path.FillType.WINDING
                                val effectiveStyle =
                                    if (tag == "polyline" && "fill" !in attrs) {
                                        style.copy(fillColor = null)
                                    } else {
                                        style
                                    }
                                parent.children.add(SvgNode.Shape(effectiveStyle, transform, path))
                            }
                        }
                    }
                }
            }
            XmlPullParser.END_TAG -> {
                val tag = parser.name.substringAfter(':').lowercase()
                if (
                    tag == "defs" ||
                        tag == "clippath" ||
                        tag == "mask" ||
                        tag == "style" ||
                        tag == "title" ||
                        tag == "desc"
                ) {
                    if (inDefs > 0) inDefs--
                } else if (inDefs == 0 && (tag == "g" || tag == "svg")) {
                    if (groupStack.isNotEmpty()) groupStack.removeAt(groupStack.lastIndex)
                }
            }
        }
        event = parser.next()
    }

    if (!seenSvg) throw IOException("Input does not contain an <svg> root element")

    val intrinsicW =
        when {
            vbW > 0f -> vbW
            attrW > 0f -> attrW
            else -> maxOf(1, boxW).toFloat()
        }
    val intrinsicH =
        when {
            vbH > 0f -> vbH
            attrH > 0f -> attrH
            else -> maxOf(1, boxH).toFloat()
        }
    val srcW = if (attrW > 0f) attrW else intrinsicW
    val srcH = if (attrH > 0f) attrH else intrinsicH

    val reqW = maxOf(1, boxW)
    val reqH = maxOf(1, boxH)
    val aspect = srcW / srcH
    val outW: Int
    val outH: Int
    if (reqW.toFloat() / reqH >= aspect) {
        outH = reqH
        outW = (reqH * aspect).roundToInt().coerceAtLeast(1)
    } else {
        outW = reqW
        outH = (reqW / aspect).roundToInt().coerceAtLeast(1)
    }

    val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val scaleX = outW.toFloat() / intrinsicW
    val scaleY = outH.toFloat() / intrinsicH
    canvas.scale(scaleX, scaleY)
    if (vbX != 0f || vbY != 0f) {
        canvas.translate(-vbX, -vbY)
    }

    val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    drawSvgNode(canvas, rootGroup, fillPaint, strokePaint)
    return bitmap
}

private fun drawSvgNode(canvas: Canvas, node: SvgNode, fillPaint: Paint, strokePaint: Paint) {
    val saved =
        if (node.transform != null) {
            canvas.save().also { canvas.concat(node.transform) }
        } else {
            -1
        }
    when (node) {
        is SvgNode.Group -> {
            for (child in node.children) {
                drawSvgNode(canvas, child, fillPaint, strokePaint)
            }
        }
        is SvgNode.Shape -> {
            val s = node.style
            val fill = s.fillColor
            if (fill != null) {
                val alpha =
                    (Color.alpha(fill) * s.fillOpacity * s.opacity).roundToInt().coerceIn(0, 255)
                if (alpha > 0) {
                    fillPaint.color =
                        Color.argb(alpha, Color.red(fill), Color.green(fill), Color.blue(fill))
                    canvas.drawPath(node.path, fillPaint)
                }
            }
            val stroke = s.strokeColor
            if (stroke != null && s.strokeWidth > 0f) {
                val alpha =
                    (Color.alpha(stroke) * s.strokeOpacity * s.opacity)
                        .roundToInt()
                        .coerceIn(0, 255)
                if (alpha > 0) {
                    strokePaint.color =
                        Color.argb(
                            alpha,
                            Color.red(stroke),
                            Color.green(stroke),
                            Color.blue(stroke),
                        )
                    strokePaint.strokeWidth = s.strokeWidth
                    strokePaint.strokeCap = s.strokeCap
                    strokePaint.strokeJoin = s.strokeJoin
                    canvas.drawPath(node.path, strokePaint)
                }
            }
        }
    }
    if (saved >= 0) canvas.restoreToCount(saved)
}

private fun readAttributes(parser: XmlPullParser): Map<String, String> {
    val count = parser.attributeCount
    if (count <= 0) return emptyMap()
    val map = LinkedHashMap<String, String>(count)
    for (i in 0 until count) {
        val name = parser.getAttributeName(i).substringAfter(':').lowercase()
        val value = parser.getAttributeValue(i)
        if (name == "style") {
            // Parse inline CSS declarations into attribute map (lower precedence than direct
            // attributes if already set).
            for (decl in value.split(';')) {
                val colon = decl.indexOf(':')
                if (colon <= 0) continue
                val k = decl.substring(0, colon).trim().lowercase()
                val v = decl.substring(colon + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
            }
        } else {
            map[name] = value
        }
    }
    return map
}

private fun resolveStyle(parent: SvgStyle, attrs: Map<String, String>): SvgStyle {
    var fill = parent.fillColor
    attrs["fill"]?.let { fill = parseSvgColor(it) }
    val fillOpacity = attrs["fill-opacity"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: parent.fillOpacity
    val fillEvenOdd =
        when (attrs["fill-rule"]?.lowercase()) {
            "evenodd" -> true
            "nonzero" -> false
            else -> parent.fillEvenOdd
        }
    var stroke = parent.strokeColor
    attrs["stroke"]?.let { stroke = parseSvgColor(it) }
    val strokeWidth = attrs["stroke-width"]?.let(::parseLength) ?: parent.strokeWidth
    val strokeOpacity =
        attrs["stroke-opacity"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: parent.strokeOpacity
    val strokeCap =
        when (attrs["stroke-linecap"]?.lowercase()) {
            "round" -> Paint.Cap.ROUND
            "square" -> Paint.Cap.SQUARE
            "butt" -> Paint.Cap.BUTT
            else -> parent.strokeCap
        }
    val strokeJoin =
        when (attrs["stroke-linejoin"]?.lowercase()) {
            "round" -> Paint.Join.ROUND
            "bevel" -> Paint.Join.BEVEL
            "miter" -> Paint.Join.MITER
            else -> parent.strokeJoin
        }
    val nodeOpacity = attrs["opacity"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: 1f
    return SvgStyle(
        fillColor = fill,
        fillOpacity = fillOpacity,
        fillEvenOdd = fillEvenOdd,
        strokeColor = stroke,
        strokeWidth = strokeWidth,
        strokeOpacity = strokeOpacity,
        strokeCap = strokeCap,
        strokeJoin = strokeJoin,
        opacity = parent.opacity * nodeOpacity,
    )
}

private fun parseLength(raw: String): Float? {
    val s = raw.trim().lowercase()
    if (s.isEmpty() || s.endsWith("%")) return null
    val cleaned =
        when {
            s.endsWith("px") -> s.dropLast(2)
            s.endsWith("pt") -> return s.dropLast(2).trim().toFloatOrNull()?.times(1.3333334f)
            s.endsWith("dp") -> s.dropLast(2)
            else -> s
        }
    return cleaned.trim().toFloatOrNull()
}

private fun parseFloatList(raw: String): List<Float> {
    val out = ArrayList<Float>()
    val regex = Regex("""[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?""")
    for (m in regex.findAll(raw)) {
        m.value.toFloatOrNull()?.let(out::add)
    }
    return out
}

private fun parseTransform(raw: String?): Matrix? {
    if (raw.isNullOrBlank()) return null
    val matrix = Matrix()
    val regex = Regex("""(translate|scale|rotate|matrix)\s*\(([^)]*)\)""")
    var matched = false
    for (m in regex.findAll(raw)) {
        val op = m.groupValues[1].lowercase()
        val args = parseFloatList(m.groupValues[2])
        when (op) {
            "translate" ->
                if (args.isNotEmpty()) {
                    matrix.preTranslate(args[0], args.getOrElse(1) { 0f })
                    matched = true
                }
            "scale" ->
                if (args.isNotEmpty()) {
                    val sx = args[0]
                    val sy = args.getOrElse(1) { sx }
                    matrix.preScale(sx, sy)
                    matched = true
                }
            "rotate" ->
                if (args.isNotEmpty()) {
                    if (args.size >= 3) {
                        matrix.preRotate(args[0], args[1], args[2])
                    } else {
                        matrix.preRotate(args[0])
                    }
                    matched = true
                }
            "matrix" ->
                if (args.size >= 6) {
                    val mm = Matrix()
                    mm.setValues(
                        floatArrayOf(
                            args[0],
                            args[2],
                            args[4],
                            args[1],
                            args[3],
                            args[5],
                            0f,
                            0f,
                            1f,
                        )
                    )
                    matrix.preConcat(mm)
                    matched = true
                }
        }
    }
    return if (matched) matrix else null
}

private fun parseSvgColor(raw: String): Int? {
    val s = raw.trim().lowercase()
    if (s.isEmpty() || s == "none" || s == "transparent") return null
    if (s == "currentcolor") return Color.BLACK
    if (s.startsWith("#")) {
        val hex = s.substring(1)
        return when (hex.length) {
            3 -> {
                val r = hex[0].digitToIntOrNull(16) ?: return null
                val g = hex[1].digitToIntOrNull(16) ?: return null
                val b = hex[2].digitToIntOrNull(16) ?: return null
                Color.rgb(r * 17, g * 17, b * 17)
            }
            4 -> {
                val r = hex[0].digitToIntOrNull(16) ?: return null
                val g = hex[1].digitToIntOrNull(16) ?: return null
                val b = hex[2].digitToIntOrNull(16) ?: return null
                val a = hex[3].digitToIntOrNull(16) ?: return null
                Color.argb(a * 17, r * 17, g * 17, b * 17)
            }
            6 -> hex.toIntOrNull(16)?.or(0xFF000000.toInt())
            8 -> {
                val v = hex.toLongOrNull(16) ?: return null
                val r = ((v ushr 24) and 0xFF).toInt()
                val g = ((v ushr 16) and 0xFF).toInt()
                val b = ((v ushr 8) and 0xFF).toInt()
                val a = (v and 0xFF).toInt()
                Color.argb(a, r, g, b)
            }
            else -> null
        }
    }
    if (s.startsWith("rgb(") || s.startsWith("rgba(")) {
        val nums = parseFloatList(s)
        if (nums.size >= 3) {
            val r = nums[0].roundToInt().coerceIn(0, 255)
            val g = nums[1].roundToInt().coerceIn(0, 255)
            val b = nums[2].roundToInt().coerceIn(0, 255)
            val a =
                if (nums.size >= 4) {
                    val rawA = nums[3]
                    if (rawA <= 1f) (rawA * 255f).roundToInt().coerceIn(0, 255)
                    else rawA.roundToInt().coerceIn(0, 255)
                } else {
                    255
                }
            return Color.argb(a, r, g, b)
        }
    }
    return SVG_NAMED_COLORS[s]
}

private val SVG_NAMED_COLORS: Map<String, Int> =
    mapOf(
        "black" to 0xFF000000.toInt(),
        "white" to 0xFFFFFFFF.toInt(),
        "red" to 0xFFFF0000.toInt(),
        "green" to 0xFF008000.toInt(),
        "lime" to 0xFF00FF00.toInt(),
        "blue" to 0xFF0000FF.toInt(),
        "yellow" to 0xFFFFFF00.toInt(),
        "cyan" to 0xFF00FFFF.toInt(),
        "aqua" to 0xFF00FFFF.toInt(),
        "magenta" to 0xFFFF00FF.toInt(),
        "fuchsia" to 0xFFFF00FF.toInt(),
        "gray" to 0xFF808080.toInt(),
        "grey" to 0xFF808080.toInt(),
        "silver" to 0xFFC0C0C0.toInt(),
        "maroon" to 0xFF800000.toInt(),
        "olive" to 0xFF808000.toInt(),
        "purple" to 0xFF800080.toInt(),
        "teal" to 0xFF008080.toInt(),
        "navy" to 0xFF000080.toInt(),
        "orange" to 0xFFFFA500.toInt(),
        "pink" to 0xFFFFC0CB.toInt(),
        "gold" to 0xFFFFD700.toInt(),
        "indigo" to 0xFF4B0082.toInt(),
        "violet" to 0xFFEE82EE.toInt(),
        "coral" to 0xFFFF7F50.toInt(),
        "crimson" to 0xFFDC143C.toInt(),
        "skyblue" to 0xFF87CEEB.toInt(),
    )
