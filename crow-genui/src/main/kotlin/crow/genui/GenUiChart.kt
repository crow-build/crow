package crow.genui

import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.ui.Arrangement
import crow.ui.Canvas
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.Stroke
import crow.ui.StrokeCap
import crow.ui.Text
import crow.ui.TextOverflow
import crow.ui.TextStyle
import crow.ui.clearAndSetSemantics
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.size
import crow.ui.weight
import kotlin.math.abs
import kotlin.math.max

/**
 * The colors and text a [GenUiChart] draws with, so every catalog shows the same chart in its
 * own style. [tones] maps a point's `tone` (`default`, `accent`, `positive`, `warning`,
 * `danger`) to a color; [series] colors untoned donut slices in turn.
 */
public data class GenUiChartStyle(
    public val tones: Map<String, Int>,
    public val series: List<Int>,
    public val track: Int,
    public val label: TextStyle,
    public val value: TextStyle,
    public val title: TextStyle,
)

/**
 * A small bar, horizontal bar, line or donut chart for a card's `Chart` node, drawn on a canvas
 * with labels as text. TalkBack reads one summary ("Spending. Bar chart. Food: 120 USD, …")
 * instead of the drawing. Written once here so every catalog draws charts the same way.
 */
@Ui
public fun GenUiChart(
    @Once props: GenUiStandard.ChartProps,
    @Once style: GenUiChartStyle,
    @Once modifier: Modifier = Modifier,
) {
    val points = props.series
    Column(
        modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = chartSummary(props) },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        props.title?.let { Text(it, style = style.title) }
        when (props.kind) {
            "horizontal_bar" -> HorizontalBars(props, style)
            "line" -> LineChart(props, style)
            "donut" -> DonutChart(props, style)
            else -> VerticalBars(props, style)
        }
        if (points.isEmpty()) Text("—", style = style.label)
    }
}

/** What TalkBack reads for a chart: its title, kind, and every point with its unit. */
public fun chartSummary(props: GenUiStandard.ChartProps): String = buildString {
    props.title?.let { append(it).append(". ") }
    append(
        when (props.kind) {
            "horizontal_bar",
            "bar" -> "Bar chart"
            "line" -> "Line chart"
            else -> "Donut chart"
        }
    )
    append(". ")
    append(props.series.joinToString(", ") { "${it.label}: ${formatValue(it.value, props.unit)}" })
}

internal fun formatValue(value: Double, unit: String?): String {
    val number = GenUiValue.Num(value).displayText()
    return if (unit.isNullOrEmpty()) number else "$number $unit"
}

/** Where a bar filling [fraction] of [width] sits: from the start edge, the right one in RTL. */
internal fun barSpan(fraction: Float, width: Float, isRtl: Boolean): Pair<Float, Float> =
    if (isRtl) width * (1f - fraction) to width else 0f to width * fraction

private fun toneColor(style: GenUiChartStyle, tone: String?, index: Int): Int =
    tone?.let { style.tones[it] } ?: style.tones["accent"] ?: style.series[index % style.series.size]

@Ui
private fun VerticalBars(@Once props: GenUiStandard.ChartProps, @Once style: GenUiChartStyle) {
    val top = max(props.series.maxOfOrNull { it.value } ?: 0.0, 0.0)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        For(props.series.withIndex().toList()) { (index, point) ->
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (props.showValues) {
                    Text(formatValue(point.value, null), style = style.value, maxLines = 1)
                }
                val fraction = if (top > 0) (max(point.value, 0.0) / top).toFloat() else 0f
                val color = toneColor(style, point.tone, index)
                Canvas(Modifier.fillMaxWidth().height(96.dp)) {
                    val barTop = height * (1f - fraction)
                    drawRoundRect(style.track, 4f * density)
                    if (fraction > 0f) drawRoundRect(color, 4f * density, top = barTop)
                }
                Text(point.label, style = style.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Ui
private fun HorizontalBars(@Once props: GenUiStandard.ChartProps, @Once style: GenUiChartStyle) {
    val top = props.series.maxOfOrNull { abs(it.value) }?.takeIf { it > 0 } ?: 1.0
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        For(props.series.withIndex().toList()) { (index, point) ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(point.label, style = style.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (props.showValues) Text(formatValue(point.value, props.unit), style = style.value)
                }
                val fraction = (max(point.value, 0.0) / top).toFloat()
                val color = toneColor(style, point.tone, index)
                Canvas(Modifier.fillMaxWidth().height(8.dp)) {
                    val radius = height / 2f
                    drawRoundRect(style.track, radius)
                    if (fraction > 0f) {
                        val (left, right) = barSpan(fraction, width, isRtl)
                        drawRoundRect(color, radius, left = left, right = right)
                    }
                }
            }
        }
    }
}

@Ui
private fun LineChart(@Once props: GenUiStandard.ChartProps, @Once style: GenUiChartStyle) {
    val values = props.series.map { it.value }
    val low = values.minOrNull() ?: 0.0
    val high = values.maxOrNull() ?: 0.0
    val span = (high - low).takeIf { it > 0 } ?: 1.0
    val color = toneColor(style, props.series.firstOrNull()?.tone, 0)
    Canvas(Modifier.fillMaxWidth().height(120.dp)) {
        val inset = 6f * density
        val usable = height - inset * 2
        drawLine(style.track, 0f, height - inset, width, height - inset, density)
        if (values.size == 1) {
            drawCircle(color, 4f * density, width / 2f, inset + usable / 2f)
            return@Canvas
        }
        val step = (width - inset * 2) / (values.size - 1)
        fun x(i: Int): Float = if (isRtl) width - inset - step * i else inset + step * i
        fun y(i: Int): Float = inset + usable * (1f - ((values[i] - low) / span).toFloat())
        for (i in 0 until values.size - 1) {
            drawLine(color, x(i), y(i), x(i + 1), y(i + 1), 2.5f * density, StrokeCap.Round)
        }
        for (i in values.indices) drawCircle(color, 3f * density, x(i), y(i))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(props.series.firstOrNull()?.label.orEmpty(), style = style.label)
        if (props.showValues && values.isNotEmpty()) {
            Text("${formatValue(low, props.unit)} – ${formatValue(high, props.unit)}", style = style.value)
        }
        Text(if (props.series.size > 1) props.series.last().label else "", style = style.label)
    }
}

@Ui
private fun DonutChart(@Once props: GenUiStandard.ChartProps, @Once style: GenUiChartStyle) {
    val positive = props.series.map { max(it.value, 0.0) }
    val total = positive.sum()
    val colors = props.series.mapIndexed { i, point -> point.tone?.let { style.tones[it] } ?: style.series[i % style.series.size] }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Canvas(Modifier.size(112.dp)) {
            val stroke = 18f * density
            val half = stroke / 2f
            val ring = Stroke(stroke)
            if (total <= 0) {
                drawArc(style.track, 0f, 360f, false, half, half, width - half, height - half, ring)
                return@Canvas
            }
            var start = -90f
            for (i in positive.indices) {
                val sweep = (positive[i] / total * 360.0).toFloat()
                drawArc(colors[i], start, sweep, false, half, half, width - half, height - half, ring)
                start += sweep
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            For(props.series.withIndex().toList()) { (index, point) ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val swatch = colors[index]
                    Canvas(Modifier.size(10.dp)) { drawCircle(swatch, width / 2f, width / 2f, height / 2f) }
                    Text(point.label, style = style.label, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (props.showValues) Text(formatValue(point.value, props.unit), style = style.value)
                }
            }
        }
    }
}
