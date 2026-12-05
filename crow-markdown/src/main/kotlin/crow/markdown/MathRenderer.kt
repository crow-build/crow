package crow.markdown

import crow.runtime.For
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Canvas
import crow.ui.Column
import crow.ui.DrawPath
import crow.ui.FontWeight
import crow.ui.HorizontalScroll
import crow.ui.Layout
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Stroke
import crow.ui.StrokeCap
import crow.ui.StrokeJoin
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.WithLayoutDirection
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.width
import kotlin.math.max

/**
 * Renders a display-mode [MarkdownBlock.MathBlock] (`$$...$$`) natively using structured Crow
 * layouts and Canvas strokes for fractions, square roots, big operators with stacked limits,
 * superscripts/subscripts, and matrices.
 */
@Ui
internal fun MathBlockView(
    block: MarkdownBlock.MathBlock,
    @Once style: MarkdownStyle,
) {
    WithLayoutDirection(LayoutDirection.Ltr) {
        val shape = RoundedCornerShape(style.cornerRadius)
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .clip(shape)
                    .background(style.mathBackground, shape)
                    .border(1.dp, style.codeBorderColor, shape)
                    .semantics {
                        contentDescription { "Math: ${block.ast.toPlainText()}" }
                    },
            contentAlignment = Alignment.Center,
        ) {
            HorizontalScroll(Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    MathNodeListView(
                        nodes = block.ast.nodes,
                        baseStyle = style.mathStyle,
                        color = style.textColor,
                    )
                }
            }
        }
    }
}

@Ui
private fun MathNodeListView(
    nodes: List<MathNode>,
    @Once baseStyle: TextStyle,
    @Once color: Int,
) {
    val indexed by { nodes.withIndex().toList() }
    Row(
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        For(indexed, key = { it.index }) { entry ->
            MathNodeView(entry.value, baseStyle, color)
        }
    }
}

@Ui
private fun MathNodeView(
    node: MathNode,
    @Once baseStyle: TextStyle,
    @Once color: Int,
) {
    val scriptStyle =
        baseStyle.copy(
            fontSizeSp = (baseStyle.fontSizeSp * 0.72f).coerceAtLeast(10f),
            lineHeightSp = (baseStyle.lineHeightSp * 0.72f).coerceAtLeast(12f),
        )

    when (val n = node) {
        is MathNode.Symbol -> {
            Text(text = n.text, style = baseStyle, color = color)
        }
        is MathNode.Operator -> {
            Text(
                text = n.text,
                style = baseStyle,
                color = color,
                modifier = Modifier.padding(horizontal = 3.dp),
            )
        }
        is MathNode.Text -> {
            val textStyle =
                if (n.bold) baseStyle.copy(fontWeight = FontWeight.Bold) else baseStyle
            Text(text = n.text, style = textStyle, color = color)
        }
        is MathNode.Group -> {
            MathNodeListView(n.children, baseStyle, color)
        }
        is MathNode.Script -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                MathNodeView(n.base, baseStyle, color)
                Column(
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                    horizontalAlignment = Alignment.Start,
                    modifier = Modifier.padding(start = 1.dp),
                ) {
                    val sup by { n.superscript }
                    val sub by { n.subscript }
                    if (sup != null) {
                        val supNode by { n.superscript ?: MathNode.Symbol("") }
                        if (sub == null) {
                            Box(Modifier.padding(bottom = 6.dp)) {
                                MathNodeView(supNode, scriptStyle, color)
                            }
                        } else {
                            Box {
                                MathNodeView(supNode, scriptStyle, color)
                            }
                        }
                    }
                    if (sub != null) {
                        val subNode by { n.subscript ?: MathNode.Symbol("") }
                        if (sup == null) {
                            Box(Modifier.padding(top = 6.dp)) {
                                MathNodeView(subNode, scriptStyle, color)
                            }
                        } else {
                            Box {
                                MathNodeView(subNode, scriptStyle, color)
                            }
                        }
                    }
                }
            }
        }
        is MathNode.Fraction -> {
            val fracStyle =
                baseStyle.copy(
                    fontSizeSp = (baseStyle.fontSizeSp * 0.88f).coerceAtLeast(11f),
                    lineHeightSp = (baseStyle.lineHeightSp * 0.88f).coerceAtLeast(14f),
                )
            // Custom Layout sizes the fraction bar strictly to max(numerator, denominator) even
            // inside an unbounded HorizontalScroll where fillMaxWidth() would measure to 0 px.
            Layout(
                modifier = Modifier.padding(horizontal = 4.dp),
                measurePolicy = { measurables, maxW, maxH ->
                    val num = measurables[0].measure(maxW, maxH)
                    val den = measurables[2].measure(maxW, maxH)
                    val barW = max(num.width, den.width).coerceAtLeast(8.dp.roundToPx())
                    val bar = measurables[1].measure(barW, maxH, exactWidth = true)
                    val gap = 2.dp.roundToPx()
                    val totalH = num.height + gap + bar.height + gap + den.height
                    layout(barW, totalH) {
                        num.place((barW - num.width) / 2, 0)
                        bar.place(0, num.height + gap)
                        den.place((barW - den.width) / 2, num.height + gap + bar.height + gap)
                    }
                },
            ) {
                Box(Modifier.padding(horizontal = 4.dp)) {
                    MathNodeView(n.numerator, fracStyle, color)
                }
                Box(Modifier.height(1.dp).background(color))
                Box(Modifier.padding(horizontal = 4.dp)) {
                    MathNodeView(n.denominator, fracStyle, color)
                }
            }
        }
        is MathNode.Sqrt -> {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 2.dp)) {
                val rootIdx by { n.index }
                if (rootIdx != null) {
                    val idxNode by { n.index ?: MathNode.Symbol("") }
                    Box(Modifier.padding(bottom = 8.dp, end = 1.dp)) {
                        MathNodeView(idxNode, scriptStyle, color)
                    }
                }
                // Drawn radical hook
                Canvas(Modifier.size(10.dp, 22.dp)) {
                    val path = DrawPath()
                    path.moveTo(0f, height * 0.55f)
                    path.lineTo(width * 0.35f, height * 0.92f)
                    path.lineTo(width, height * 0.08f)
                    drawPath(path, color, Stroke(1.4f * density, StrokeCap.Round, StrokeJoin.Round))
                }
                // Vinculum overline drawn directly across the radicand's actual measured width
                Box(
                    modifier =
                        Modifier.drawBehind {
                            val strokeW = 1.2f * density
                            drawLine(color, 0f, strokeW * 0.5f, width, strokeW * 0.5f, strokeW)
                        }
                            .padding(start = 3.dp, top = 2.dp, end = 3.dp, bottom = 1.dp)
                ) {
                    MathNodeView(n.radicand, baseStyle, color)
                }
            }
        }
        is MathNode.BigOperator -> {
            val opStyle =
                baseStyle.copy(
                    fontSizeSp = baseStyle.fontSizeSp * 1.35f,
                    lineHeightSp = baseStyle.lineHeightSp * 1.25f,
                )
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(0.dp),
                modifier = Modifier.padding(horizontal = 4.dp),
            ) {
                val upper by { n.upper }
                val lower by { n.lower }
                if (upper != null) {
                    val upNode by { n.upper ?: MathNode.Symbol("") }
                    MathNodeView(upNode, scriptStyle, color)
                }
                Text(text = n.symbol, style = opStyle, color = color)
                if (lower != null) {
                    val lowNode by { n.lower ?: MathNode.Symbol("") }
                    MathNodeView(lowNode, scriptStyle, color)
                }
            }
        }
        is MathNode.Delimited -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (n.left.isNotEmpty()) Text(text = n.left, style = baseStyle, color = color)
                Box(Modifier.padding(horizontal = 2.dp)) {
                    MathNodeView(n.body, baseStyle, color)
                }
                if (n.right.isNotEmpty()) Text(text = n.right, style = baseStyle, color = color)
            }
        }
        is MathNode.Accent -> {
            val isOverline by { n.kind == "bar" || n.kind == "overline" }
            val isUnderline by { n.kind == "underline" }
            val mark by {
                when (n.kind) {
                    "hat", "widehat" -> "ˆ"
                    "vec" -> "→"
                    "tilde", "widetilde" -> "~"
                    "dot" -> "·"
                    "ddot" -> "··"
                    else -> ""
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (!isOverline && !isUnderline && mark.isNotEmpty()) {
                    Text(text = mark, style = scriptStyle, color = color)
                }
                Box(
                    modifier =
                        Modifier.drawBehind {
                            val strokeW = 1.2f * density
                            if (isOverline) {
                                drawLine(color, 0f, strokeW * 0.5f, width, strokeW * 0.5f, strokeW)
                            }
                            if (isUnderline) {
                                val y = (height - strokeW * 0.5f).coerceAtLeast(0f)
                                drawLine(color, 0f, y, width, y, strokeW)
                            }
                        }
                            .padding(vertical = 2.dp)
                ) {
                    MathNodeView(n.body, baseStyle, color)
                }
            }
        }
        is MathNode.Matrix -> {
            val rowEntries by { n.rows.withIndex().toList() }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(horizontal = 4.dp),
            ) {
                if (n.leftDelimiter.isNotEmpty()) {
                    MatrixBracket(n.leftDelimiter, n.rows.size, color)
                }
                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    For(rowEntries, key = { it.index }) { rowEntry ->
                        val cellEntries by { rowEntry.value.withIndex().toList() }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            For(cellEntries, key = { it.index }) { cellEntry ->
                                MathNodeView(cellEntry.value, baseStyle, color)
                            }
                        }
                    }
                }
                if (n.rightDelimiter.isNotEmpty()) {
                    MatrixBracket(n.rightDelimiter, n.rows.size, color)
                }
            }
        }
    }
}

@Ui
private fun MatrixBracket(
    @Once delimiter: String,
    rowCount: Int,
    @Once color: Int,
) {
    val hDp by { (rowCount.coerceAtLeast(1) * 24f).dp }
    Canvas(Modifier.width(8.dp).height { hDp }) {
        val stroke = Stroke(1.5f * density, StrokeCap.Round, StrokeJoin.Round)
        val path = DrawPath()
        when (delimiter) {
            "[" -> {
                path.moveTo(width, 2f)
                path.lineTo(2f, 2f)
                path.lineTo(2f, height - 2f)
                path.lineTo(width, height - 2f)
                drawPath(path, color, stroke)
            }
            "]" -> {
                path.moveTo(0f, 2f)
                path.lineTo(width - 2f, 2f)
                path.lineTo(width - 2f, height - 2f)
                path.lineTo(0f, height - 2f)
                drawPath(path, color, stroke)
            }
            "(" -> {
                path.moveTo(width, 2f)
                path.quadTo(0f, height * 0.5f, width, height - 2f)
                drawPath(path, color, stroke)
            }
            ")" -> {
                path.moveTo(0f, 2f)
                path.quadTo(width, height * 0.5f, 0f, height - 2f)
                drawPath(path, color, stroke)
            }
            "{" -> {
                path.moveTo(width, 2f)
                path.quadTo(width * 0.3f, height * 0.25f, width * 0.45f, height * 0.42f)
                path.lineTo(1f, height * 0.5f)
                path.lineTo(width * 0.45f, height * 0.58f)
                path.quadTo(width * 0.3f, height * 0.75f, width, height - 2f)
                drawPath(path, color, stroke)
            }
            "}" -> {
                path.moveTo(0f, 2f)
                path.quadTo(width * 0.7f, height * 0.25f, width * 0.55f, height * 0.42f)
                path.lineTo(width - 1f, height * 0.5f)
                path.lineTo(width * 0.55f, height * 0.58f)
                path.quadTo(width * 0.7f, height * 0.75f, 0f, height - 2f)
                drawPath(path, color, stroke)
            }
            "|" -> {
                drawLine(color, width * 0.5f, 2f, width * 0.5f, height - 2f, 1.5f * density)
            }
            else -> {
                drawLine(color, width * 0.3f, 2f, width * 0.3f, height - 2f, 1.3f * density)
                drawLine(color, width * 0.7f, 2f, width * 0.7f, height - 2f, 1.3f * density)
            }
        }
    }
}
