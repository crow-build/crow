package crow.markdown

import android.graphics.Paint
import android.graphics.Typeface
import crow.runtime.LayoutDirection
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.setValue
import crow.signals.signal
import crow.signals.untrack
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Canvas
import crow.ui.Column
import crow.ui.DrawPath
import crow.ui.DrawScope
import crow.ui.Fill
import crow.ui.HorizontalScroll
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Stroke
import crow.ui.StrokeCap
import crow.ui.Text
import crow.ui.UiThread
import crow.ui.WithLayoutDirection
import crow.ui.appContext
import crow.ui.background
import crow.ui.border
import crow.ui.clip
import crow.ui.copyToClipboard
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import crow.ui.width
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Renders a [MarkdownBlock.MermaidBlock] natively on Crow `Canvas` for flowcharts, sequence
 * diagrams, state diagrams, and pie charts, falling back cleanly to the raw source code while
 * streaming or when a diagram cannot be parsed.
 */
@Ui
internal fun MermaidBlockView(
    block: MarkdownBlock.MermaidBlock,
    @Once style: MarkdownStyle,
    @Once components: MarkdownComponents,
    @Once callbacks: MarkdownCallbacks,
) {
    var showSource by signal(false)
    var copied by signal(false)
    var cancelCopiedReset: (() -> Unit)? = null
    onCleanup {
        cancelCopiedReset?.invoke()
        cancelCopiedReset = null
    }

    val canDrawDiagram by { block.isClosed && block.diagram != null }
    val showingDiagram by { canDrawDiagram && !showSource }
    val ctx = appContext()

    WithLayoutDirection(LayoutDirection.Ltr) {
        val shape = RoundedCornerShape(style.cornerRadius)
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .clip(shape)
                    .background(style.mermaidBackground, shape)
                    .border(1.dp, style.codeBorderColor, shape)
                    .semantics {
                        contentDescription {
                            when (block.diagram) {
                                is MermaidDiagram.Flowchart -> "Flowchart diagram"
                                is MermaidDiagram.SequenceDiagram -> "Sequence diagram"
                                is MermaidDiagram.StateDiagram -> "State diagram"
                                is MermaidDiagram.PieChart -> "Pie chart"
                                null -> "Mermaid diagram source"
                            }
                        }
                    }
        ) {
            // Header strip
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(style.codeHeaderBackground)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Mermaid",
                    style = style.captionStyle,
                    color = style.mutedTextColor,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (components.showMermaidSourceToggle && canDrawDiagram) {
                        val toggleLabel by {
                            if (showSource) components.diagramLabel else components.sourceLabel
                        }
                        ButtonBase(
                            onClick = { showSource = !showSource },
                            style = components.actionButtonStyle,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = toggleLabel,
                                style = style.captionStyle,
                                color = style.mutedTextColor,
                            )
                        }
                    }
                    if (components.showCodeCopyButton) {
                        val copyBtnLabel by {
                            if (copied) components.copiedLabel else components.copyLabel
                        }
                        ButtonBase(
                            onClick = {
                                val src = untrack { block.source }
                                ctx.copyToClipboard(src, "mermaid")
                                callbacks.onCodeCopy?.invoke(src, "mermaid")
                                copied = true
                                cancelCopiedReset?.invoke()
                                if (components.copiedFeedbackDurationMs > 0L) {
                                    cancelCopiedReset =
                                        UiThread.postDelayed(components.copiedFeedbackDurationMs) {
                                            copied = false
                                            cancelCopiedReset = null
                                        }
                                }
                            },
                            style = components.actionButtonStyle,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = copyBtnLabel,
                                style = style.captionStyle,
                                color = if (copied) style.linkColor else style.mutedTextColor,
                            )
                        }
                    }
                }
            }

            if (showingDiagram) {
                val diagram by { block.diagram }
                when (val d = diagram) {
                    is MermaidDiagram.Flowchart -> FlowchartCanvas(d, style)
                    is MermaidDiagram.SequenceDiagram -> SequenceCanvas(d, style)
                    is MermaidDiagram.StateDiagram -> StateCanvas(d, style)
                    is MermaidDiagram.PieChart -> PieChartCanvas(d, style)
                    null -> Unit
                }
            } else {
                HorizontalScroll(Modifier.fillMaxWidth()) {
                    Box(Modifier.padding(12.dp)) {
                        Text(
                            text = block.source,
                            style = style.codeStyle,
                            color = style.textColor,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Hosts a diagram canvas: one wider than its card scrolls horizontally, one narrower is centered
 * in the card instead of hugging its start edge. Centering is symmetric, so it holds in RTL too.
 */
@Ui
private fun DiagramFrame(
    @Once padding: Float,
    @Once contentWidthDp: () -> Float,
    content: @Ui () -> Unit,
) {
    val density = displayDensity()
    var cardWidthPx by signal(0)
    val frameWidth by {
        diagramFrameWidthDp(cardWidthPx / density, contentWidthDp() + padding * 2f).dp
    }
    HorizontalScroll(Modifier.fillMaxWidth().onSizeChanged { w, _ -> cardWidthPx = w }) {
        Box(Modifier.width { frameWidth }, contentAlignment = Alignment.TopCenter) {
            Box(Modifier.padding(padding.dp)) { content() }
        }
    }
}

/** The scrolled frame is as wide as the card, or as the diagram when the diagram is wider. */
internal fun diagramFrameWidthDp(cardDp: Float, diagramDp: Float): Float = max(cardDp, diagramDp)

private data class BoxRect(val x: Float, val y: Float, val w: Float, val h: Float) {
    val cx: Float get() = x + w * 0.5f
    val cy: Float get() = y + h * 0.5f
    val right: Float get() = x + w
    val bottom: Float get() = y + h
}

@Ui
private fun FlowchartCanvas(
    diagram: MermaidDiagram.Flowchart,
    @Once style: MarkdownStyle,
) {
    val layout by { computeFlowLayout(diagram) }
    val textPaint = createLabelPaint(style.mermaidTextColor, 12f)
    val edgeLabelPaint = createLabelPaint(style.mutedTextColor, 10.5f)

    val wDp by { layout.widthDp.dp }
    val hDp by { layout.heightDp.dp }
    DiagramFrame(padding = 12f, contentWidthDp = { layout.widthDp }) {
        Canvas(Modifier.size({ wDp }, { hDp })) {
            val plan = layout
            val d = density
            val borderStroke = Stroke(1.5f * d)
            val edgePath = DrawPath()
            val shapePath = DrawPath()
            textPaint.textSize = 12f * d
            edgeLabelPaint.textSize = 10.5f * d

            for (edge in diagram.edges) {
                val from = plan.rects[edge.from] ?: continue
                val to = plan.rects[edge.to] ?: continue
                val strokeW =
                    when (edge.style) {
                        FlowEdgeStyle.Thick -> 2.5f * d
                        else -> 1.5f * d
                    }
                val (sx, sy, ex, ey) = edgeEndpoints(from, to, diagram.direction)
                val sxPx = sx * d
                val syPx = sy * d
                val exPx = ex * d
                val eyPx = ey * d

                if (edge.style == FlowEdgeStyle.Dotted) {
                    drawDashedLine(style.mermaidEdgeColor, sxPx, syPx, exPx, eyPx, strokeW, 5f * d, 4f * d)
                } else {
                    drawLine(style.mermaidEdgeColor, sxPx, syPx, exPx, eyPx, strokeW, StrokeCap.Round)
                }
                if (edge.hasArrow) {
                    drawArrowHead(edgePath, style.mermaidEdgeColor, sxPx, syPx, exPx, eyPx, 7f * d)
                }
                if (!edge.label.isNullOrEmpty()) {
                    val mx = (sxPx + exPx) * 0.5f
                    val my = (syPx + eyPx) * 0.5f - 4f * d
                    drawCenteredText(ellipsizeLabel(edge.label, edgeLabelPaint, 110f * d), mx, my, edgeLabelPaint)
                }
            }

            for (node in diagram.nodes) {
                val r = plan.rects[node.id] ?: continue
                val left = r.x * d
                val top = r.y * d
                val right = r.right * d
                val bottom = r.bottom * d
                val cx = r.cx * d
                val cy = r.cy * d

                when (node.shape) {
                    FlowNodeShape.Rectangle -> {
                        drawRoundRect(style.mermaidNodeFill, 3f * d, left, top, right, bottom, Fill)
                        drawRoundRect(style.mermaidNodeBorder, 3f * d, left, top, right, bottom, borderStroke)
                    }
                    FlowNodeShape.Rounded -> {
                        drawRoundRect(style.mermaidNodeFill, 10f * d, left, top, right, bottom, Fill)
                        drawRoundRect(style.mermaidNodeBorder, 10f * d, left, top, right, bottom, borderStroke)
                    }
                    FlowNodeShape.Stadium -> {
                        val rad = (bottom - top) * 0.5f
                        drawRoundRect(style.mermaidNodeFill, rad, left, top, right, bottom, Fill)
                        drawRoundRect(style.mermaidNodeBorder, rad, left, top, right, bottom, borderStroke)
                    }
                    FlowNodeShape.Circle -> {
                        val rad = min(right - left, bottom - top) * 0.5f
                        drawCircle(style.mermaidNodeFill, rad, cx, cy, Fill)
                        drawCircle(style.mermaidNodeBorder, rad, cx, cy, borderStroke)
                    }
                    FlowNodeShape.Diamond -> {
                        shapePath.reset()
                        shapePath.moveTo(cx, top)
                        shapePath.lineTo(right, cy)
                        shapePath.lineTo(cx, bottom)
                        shapePath.lineTo(left, cy)
                        shapePath.close()
                        drawPath(shapePath, style.mermaidNodeFill, Fill)
                        drawPath(shapePath, style.mermaidNodeBorder, borderStroke)
                    }
                    FlowNodeShape.Cylinder -> {
                        drawRoundRect(style.mermaidNodeFill, 6f * d, left, top + 4f * d, right, bottom - 2f * d, Fill)
                        drawRoundRect(style.mermaidNodeBorder, 6f * d, left, top + 4f * d, right, bottom - 2f * d, borderStroke)
                        drawOval(style.mermaidNodeFill, left, top, right, top + 10f * d, Fill)
                        drawOval(style.mermaidNodeBorder, left, top, right, top + 10f * d, borderStroke)
                    }
                }
                val maxLabelPx = ((r.w - 14f) * d).coerceAtLeast(16f * d)
                drawCenteredText(ellipsizeLabel(node.label, textPaint, maxLabelPx), cx, cy, textPaint)
            }
        }
    }
}

private data class FlowLayoutPlan(
    val rects: Map<String, BoxRect>,
    val widthDp: Float,
    val heightDp: Float,
)

private fun computeFlowLayout(diagram: MermaidDiagram.Flowchart): FlowLayoutPlan {
    val nodes = diagram.nodes
    if (nodes.isEmpty()) return FlowLayoutPlan(emptyMap(), 160f, 80f)

    // Assign topological layers via iterative relaxation with proper early break (P0-2)
    val layerOf = LinkedHashMap<String, Int>(nodes.size * 2)
    for (n in nodes) layerOf[n.id] = 0
    val maxLayerCap = (nodes.size - 1).coerceAtLeast(0)
    for (iter in 0 until nodes.size) {
        var changed = false
        for (e in diagram.edges) {
            if (e.from == e.to) continue
            val fromL = layerOf[e.from] ?: continue
            val toL = layerOf[e.to] ?: continue
            val candidate = (fromL + 1).coerceAtMost(maxLayerCap)
            if (candidate > toL) {
                layerOf[e.to] = candidate
                changed = true
            }
        }
        if (!changed) break
    }

    val layers = LinkedHashMap<Int, MutableList<FlowNode>>()
    for (n in nodes) {
        val l = layerOf[n.id] ?: 0
        layers.getOrPut(l) { ArrayList() }.add(n)
    }
    val orderedLayerKeys =
        when (diagram.direction) {
            FlowDirection.BT, FlowDirection.RL -> layers.keys.sortedDescending()
            else -> layers.keys.sorted()
        }

    // Precompute per-node sizes and lay out layers cumulatively to guarantee zero overlap (P1-9).
    val minNodeW = 104f
    val defaultNodeH = 42f
    val mainGap = 44f
    val crossGap = 24f
    val margin = 12f
    val horizontal = diagram.direction == FlowDirection.LR || diagram.direction == FlowDirection.RL

    val sizeOf = HashMap<String, Pair<Float, Float>>(nodes.size * 2)
    for (node in nodes) {
        val w = max(minNodeW, node.label.length * 7.5f + 28f).coerceAtMost(196f)
        val h = if (node.shape == FlowNodeShape.Diamond) 54f else defaultNodeH
        sizeOf[node.id] = w to h
    }

    val layerMainSizes = ArrayList<Float>(orderedLayerKeys.size)
    val layerCrossSizes = ArrayList<Float>(orderedLayerKeys.size)
    for (key in orderedLayerKeys) {
        val group = layers[key].orEmpty()
        var maxMain = 0f
        var sumCross = 0f
        group.forEachIndexed { idx, node ->
            val (w, h) = sizeOf[node.id] ?: (minNodeW to defaultNodeH)
            val mainDim = if (horizontal) w else h
            val crossDim = if (horizontal) h else w
            if (mainDim > maxMain) maxMain = mainDim
            if (idx > 0) sumCross += crossGap
            sumCross += crossDim
        }
        layerMainSizes.add(maxMain)
        layerCrossSizes.add(sumCross)
    }

    val totalCrossSize = layerCrossSizes.maxOrNull() ?: minNodeW
    val rects = LinkedHashMap<String, BoxRect>(nodes.size * 2)
    var mainCursor = margin

    orderedLayerKeys.forEachIndexed { layerIdx, key ->
        val group = layers[key].orEmpty()
        val layerMain = layerMainSizes[layerIdx]
        var crossCursor = margin + (totalCrossSize - layerCrossSizes[layerIdx]) * 0.5f

        for (node in group) {
            val (w, h) = sizeOf[node.id] ?: (minNodeW to defaultNodeH)
            if (horizontal) {
                val x = mainCursor + (layerMain - w) * 0.5f
                val y = crossCursor
                rects[node.id] = BoxRect(x, y, w, h)
                crossCursor += h + crossGap
            } else {
                val x = crossCursor
                val y = mainCursor + (layerMain - h) * 0.5f
                rects[node.id] = BoxRect(x, y, w, h)
                crossCursor += w + crossGap
            }
        }
        mainCursor += layerMain + mainGap
    }

    val maxX = rects.values.maxOfOrNull { it.right } ?: 160f
    val maxY = rects.values.maxOfOrNull { it.bottom } ?: 80f
    return FlowLayoutPlan(rects, maxX + margin, maxY + margin)
}

private data class Quad(val x1: Float, val y1: Float, val x2: Float, val y2: Float)

private fun edgeEndpoints(from: BoxRect, to: BoxRect, dir: FlowDirection): Quad =
    when (dir) {
        FlowDirection.TD ->
            if (from.cy <= to.cy) Quad(from.cx, from.bottom, to.cx, to.y)
            else Quad(from.cx, from.y, to.cx, to.bottom)
        FlowDirection.BT ->
            if (from.cy >= to.cy) Quad(from.cx, from.y, to.cx, to.bottom)
            else Quad(from.cx, from.bottom, to.cx, to.y)
        FlowDirection.LR ->
            if (from.cx <= to.cx) Quad(from.right, from.cy, to.x, to.cy)
            else Quad(from.x, from.cy, to.right, to.cy)
        FlowDirection.RL ->
            if (from.cx >= to.cx) Quad(from.x, from.cy, to.right, to.cy)
            else Quad(from.right, from.cy, to.x, to.cy)
    }

@Ui
private fun SequenceCanvas(
    diagram: MermaidDiagram.SequenceDiagram,
    @Once style: MarkdownStyle,
) {
    val colWidth = 118f
    val headerH = 34f
    val rowH = 38f
    val margin = 14f
    val totalWDp by { (max(1, diagram.participants.size) * colWidth + margin * 2f).dp }
    val totalHDp by { (margin * 2f + headerH + 18f + max(1, diagram.messages.size) * rowH + 16f).dp }

    val labelPaint = createLabelPaint(style.mermaidTextColor, 11.5f)
    val msgPaint = createLabelPaint(style.mutedTextColor, 10.5f)

    DiagramFrame(padding = 10f, contentWidthDp = { totalWDp.value }) {
        Canvas(Modifier.size({ totalWDp }, { totalHDp })) {
            val participants = diagram.participants
            val messages = diagram.messages
            val totalH = margin * 2f + headerH + 18f + max(1, messages.size) * rowH + 16f
            val d = density
            val borderStroke = Stroke(1.5f * d)
            val arrowPath = DrawPath()
            labelPaint.textSize = 11.5f * d
            msgPaint.textSize = 10.5f * d

            val colCenters = LinkedHashMap<String, Float>()
            val topBoxBottom = (margin + headerH) * d
            val lifelineBottom = (totalH - margin) * d

            participants.forEachIndexed { idx, p ->
                val cxDp = margin + idx * colWidth + colWidth * 0.5f
                val cx = cxDp * d
                colCenters[p.id] = cx
                val boxW = (colWidth - 18f) * d
                val left = cx - boxW * 0.5f
                val right = cx + boxW * 0.5f
                val top = margin * d
                drawRoundRect(style.mermaidNodeFill, 6f * d, left, top, right, topBoxBottom, Fill)
                drawRoundRect(style.mermaidNodeBorder, 6f * d, left, top, right, topBoxBottom, borderStroke)
                drawCenteredText(
                    ellipsizeLabel(p.label, labelPaint, (boxW - 10f * d).coerceAtLeast(24f * d)),
                    cx,
                    (top + topBoxBottom) * 0.5f,
                    labelPaint,
                )
                drawDashedLine(style.mermaidEdgeColor, cx, topBoxBottom, cx, lifelineBottom, 1f * d, 4f * d, 4f * d)
            }

            messages.forEachIndexed { idx, msg ->
                val fx = colCenters[msg.from] ?: return@forEachIndexed
                val tx = colCenters[msg.to] ?: return@forEachIndexed
                val y = (margin + headerH + 24f + idx * rowH) * d
                val dotted =
                    msg.arrow == SequenceArrow.DottedArrow ||
                        msg.arrow == SequenceArrow.DottedLine ||
                        msg.arrow == SequenceArrow.DottedCross

                if (fx == tx) {
                    val loopW = 28f * d
                    val loopH = 14f * d
                    drawLine(style.mermaidEdgeColor, fx, y, fx + loopW, y, 1.5f * d)
                    drawLine(style.mermaidEdgeColor, fx + loopW, y, fx + loopW, y + loopH, 1.5f * d)
                    drawLine(style.mermaidEdgeColor, fx + loopW, y + loopH, fx, y + loopH, 1.5f * d)
                    drawArrowHead(arrowPath, style.mermaidEdgeColor, fx + loopW, y + loopH, fx, y + loopH, 6f * d)
                    drawCenteredText(
                        ellipsizeLabel(msg.text, msgPaint, (colWidth - 12f) * d),
                        fx + loopW * 0.5f + 8f * d,
                        y - 6f * d,
                        msgPaint,
                    )
                } else {
                    if (dotted) {
                        drawDashedLine(style.mermaidEdgeColor, fx, y, tx, y, 1.5f * d, 5f * d, 4f * d)
                    } else {
                        drawLine(style.mermaidEdgeColor, fx, y, tx, y, 1.5f * d)
                    }
                    when (msg.arrow) {
                        SequenceArrow.SolidArrow, SequenceArrow.DottedArrow ->
                            drawArrowHead(arrowPath, style.mermaidEdgeColor, fx, y, tx, y, 7f * d)
                        SequenceArrow.SolidCross, SequenceArrow.DottedCross ->
                            drawCrossEnd(style.mermaidEdgeColor, tx, y, 5f * d, 1.6f * d)
                        SequenceArrow.SolidLine, SequenceArrow.DottedLine -> Unit
                    }
                    val spanPx = (kotlin.math.abs(tx - fx) - 12f * d).coerceAtLeast(48f * d)
                    drawCenteredText(
                        ellipsizeLabel(msg.text, msgPaint, spanPx),
                        (fx + tx) * 0.5f,
                        y - 7f * d,
                        msgPaint,
                    )
                }
            }
        }
    }
}

@Ui
private fun StateCanvas(
    diagram: MermaidDiagram.StateDiagram,
    @Once style: MarkdownStyle,
) {
    val flowchart by {
        val flowNodes =
            diagram.states.map { s ->
                FlowNode(
                    id = s.id,
                    label = if (s.isTerminal) "●" else s.label,
                    shape = if (s.isTerminal) FlowNodeShape.Circle else FlowNodeShape.Rounded,
                )
            }
        val flowEdges =
            diagram.transitions.map { t ->
                FlowEdge(from = t.from, to = t.to, label = t.label, style = FlowEdgeStyle.Solid, hasArrow = true)
            }
        MermaidDiagram.Flowchart(FlowDirection.TD, flowNodes, flowEdges)
    }
    FlowchartCanvas(flowchart, style)
}

@Ui
private fun PieChartCanvas(
    diagram: MermaidDiagram.PieChart,
    @Once style: MarkdownStyle,
) {
    val palette = style.mermaidPiePalette.ifEmpty { MarkdownStyle.Default.mermaidPiePalette }
    val titlePaint = createLabelPaint(style.mermaidTextColor, 13f, bold = true)
    val legendPaint = createLabelPaint(style.mermaidTextColor, 11.5f)
    legendPaint.textAlign = Paint.Align.LEFT

    val chartDiameter = 136f
    val legendRowH = 22f
    val heightDp by {
        val titleH = if (diagram.title != null) 28f else 0f
        (max(chartDiameter + 24f, diagram.slices.size * legendRowH + 24f) + titleH).dp
    }
    val widthDp = (chartDiameter + 190f).dp

    DiagramFrame(padding = 12f, contentWidthDp = { widthDp.value }) {
        Canvas(Modifier.size({ widthDp }, { heightDp })) {
            val slices = diagram.slices
            val total = slices.sumOf { it.value }
            if (!total.isFinite() || total <= 0.0) return@Canvas
            val titleH = if (diagram.title != null) 28f else 0f
            val d = density
            titlePaint.textSize = 13f * d
            legendPaint.textSize = 11.5f * d

            val title = diagram.title
            if (!title.isNullOrEmpty()) {
                drawCenteredText(
                    ellipsizeLabel(title, titlePaint, (width - 16f * d).coerceAtLeast(40f * d)),
                    width * 0.5f,
                    14f * d,
                    titlePaint,
                )
            }

            val topOffset = (titleH + 12f) * d
            val pieLeft = 12f * d
            val pieSize = chartDiameter * d
            var startAngle = -90f

            slices.forEachIndexed { idx, slice ->
                if (!slice.value.isFinite() || slice.value <= 0.0) return@forEachIndexed
                val sweep = (slice.value / total * 360.0).toFloat()
                if (!sweep.isFinite()) return@forEachIndexed
                val color = palette[idx % palette.size]
                drawArc(
                    color = color,
                    startAngle = startAngle,
                    sweepAngle = sweep,
                    useCenter = true,
                    left = pieLeft,
                    top = topOffset,
                    right = pieLeft + pieSize,
                    bottom = topOffset + pieSize,
                    style = Fill,
                )
                startAngle += sweep

                val lx = pieLeft + pieSize + 20f * d
                val ly = topOffset + 8f * d + idx * legendRowH * d
                drawRoundRect(color, 3f * d, lx, ly, lx + 12f * d, ly + 12f * d, Fill)
                val pct = (slice.value / total * 100.0).roundToInt()
                val fm = legendPaint.fontMetrics
                val baseline = ly + 6f * d - (fm.ascent + fm.descent) * 0.5f
                val maxLegendPx = (width - (lx + 20f * d)).coerceAtLeast(40f * d)
                val text = ellipsizeLabel("${slice.label} ($pct%)", legendPaint, maxLegendPx)
                canvas.drawText(text, lx + 18f * d, baseline, legendPaint)
            }
        }
    }
}

private fun createLabelPaint(color: Int, sizeSp: Float, bold: Boolean = false): Paint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        this.textSize = sizeSp
        this.textAlign = Paint.Align.CENTER
        this.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

private fun ellipsizeLabel(text: String, paint: Paint, maxWidthPx: Float): String {
    if (text.isEmpty() || maxWidthPx <= 0f) return text
    if (paint.measureText(text) <= maxWidthPx) return text
    val ellipsis = "…"
    val ellipsisW = paint.measureText(ellipsis)
    val avail = (maxWidthPx - ellipsisW).coerceAtLeast(0f)
    val count = paint.breakText(text, true, avail, null).coerceAtLeast(1)
    return text.substring(0, count.coerceAtMost(text.length)).trimEnd() + ellipsis
}

private fun DrawScope.drawCenteredText(text: String, cx: Float, cy: Float, paint: Paint) {
    val fm = paint.fontMetrics
    val baseline = cy - (fm.ascent + fm.descent) * 0.5f
    canvas.drawText(text, cx, baseline, paint)
}

private fun DrawScope.drawCrossEnd(
    color: Int,
    cx: Float,
    cy: Float,
    radius: Float,
    strokeWidth: Float,
) {
    drawLine(color, cx - radius, cy - radius, cx + radius, cy + radius, strokeWidth, StrokeCap.Round)
    drawLine(color, cx - radius, cy + radius, cx + radius, cy - radius, strokeWidth, StrokeCap.Round)
}

private fun DrawScope.drawArrowHead(
    path: DrawPath,
    color: Int,
    sx: Float,
    sy: Float,
    ex: Float,
    ey: Float,
    size: Float,
) {
    val angle = atan2((ey - sy).toDouble(), (ex - sx).toDouble())
    val spread = PI / 6.5
    val x1 = ex - (size * cos(angle - spread)).toFloat()
    val y1 = ey - (size * sin(angle - spread)).toFloat()
    val x2 = ex - (size * cos(angle + spread)).toFloat()
    val y2 = ey - (size * sin(angle + spread)).toFloat()
    path.reset()
    path.moveTo(ex, ey)
    path.lineTo(x1, y1)
    path.lineTo(x2, y2)
    path.close()
    drawPath(path, color, Fill)
}

private fun DrawScope.drawDashedLine(
    color: Int,
    sx: Float,
    sy: Float,
    ex: Float,
    ey: Float,
    strokeWidth: Float,
    dashLen: Float,
    gapLen: Float,
) {
    val dx = ex - sx
    val dy = ey - sy
    val total = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
    if (total <= 0.1f) return
    val ux = dx / total
    val uy = dy / total
    var dist = 0f
    while (dist < total) {
        val segEnd = min(dist + dashLen, total)
        drawLine(
            color = color,
            startX = sx + ux * dist,
            startY = sy + uy * dist,
            endX = sx + ux * segEnd,
            endY = sy + uy * segEnd,
            strokeWidth = strokeWidth,
            cap = StrokeCap.Butt,
        )
        dist += dashLen + gapLen
    }
}
