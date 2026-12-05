package crow.markdown

import crow.ui.AnnotatedTextBuilder
import crow.ui.BaselineShift
import crow.ui.FontWeight
import crow.ui.SpanStyle

/** Scripts shrink to this fraction of the text around them (TeX's script style is ~0.7). */
private const val SCRIPT_SCALE = 0.72f

/** Raise and drop for scripts, as fractions of the script's own ascent. */
private val SUPERSCRIPT = BaselineShift(0.62f)
private val SUBSCRIPT = BaselineShift(-0.38f)

/**
 * Typesets inline math straight into the paragraph's text: superscripts and subscripts are real,
 * smaller, raised or lowered glyphs ([SpanStyle.baselineShift], [SpanStyle.fontSizeScale]) instead
 * of `^(…)` fallbacks or the few characters Unicode has script forms for. Because it is plain
 * styled text, it wraps, selects and copies with the paragraph, and TalkBack reads its glyphs.
 * Latin letters are italic, as in TeX; digits, Greek, operators and `\text{}` stay upright.
 */
internal fun AnnotatedTextBuilder.appendInlineMath(nodes: List<MathNode>) {
    for (node in nodes) appendInlineMathNode(node)
}

private fun AnnotatedTextBuilder.appendInlineMathNode(node: MathNode) {
    when (node) {
        is MathNode.Symbol -> appendSymbol(node.text)
        is MathNode.Operator -> append(' ').append(node.text).append(' ')
        is MathNode.Group -> appendInlineMath(node.children)
        is MathNode.Text ->
            if (node.bold) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(node.text) }
            else append(node.text)
        is MathNode.Script -> {
            appendInlineMathNode(node.base)
            node.subscript?.let { appendScript(it, SUBSCRIPT) }
            node.superscript?.let { appendScript(it, SUPERSCRIPT) }
        }
        is MathNode.Fraction -> {
            appendFractionPart(node.numerator)
            append('/')
            appendFractionPart(node.denominator)
        }
        is MathNode.Sqrt -> {
            node.index?.let { appendScript(it, SUPERSCRIPT) }
            append("√(")
            appendInlineMathNode(node.radicand)
            append(')')
        }
        is MathNode.BigOperator -> {
            append(node.symbol)
            node.lower?.let { appendScript(it, SUBSCRIPT) }
            node.upper?.let { appendScript(it, SUPERSCRIPT) }
        }
        is MathNode.Matrix -> {
            append(node.leftDelimiter.ifEmpty { "[" })
            node.rows.forEachIndexed { r, row ->
                if (r > 0) append("; ")
                row.forEachIndexed { c, cell ->
                    if (c > 0) append(", ")
                    appendInlineMathNode(cell)
                }
            }
            append(node.rightDelimiter.ifEmpty { "]" })
        }
        is MathNode.Delimited -> {
            append(node.left)
            appendInlineMathNode(node.body)
            append(node.right)
        }
        is MathNode.Accent -> {
            appendInlineMathNode(node.body)
            append(accentMark(node.kind))
        }
    }
}

private fun AnnotatedTextBuilder.appendScript(script: MathNode, shift: BaselineShift) {
    withStyle(SpanStyle(fontSizeScale = SCRIPT_SCALE, baselineShift = shift)) {
        appendInlineMathNode(script)
    }
}

/** A one-glyph numerator or denominator needs no parentheses; anything longer is wrapped. */
private fun AnnotatedTextBuilder.appendFractionPart(part: MathNode) {
    val plain = buildString { appendMathNode(part, this, unicodeScripts = false) }
    val wrap = plain.length > 1 && !plain.all { it.isLetterOrDigit() }
    if (wrap) append('(')
    appendInlineMathNode(part)
    if (wrap) append(')')
}

private fun AnnotatedTextBuilder.appendSymbol(text: String) {
    if (text.isNotEmpty() && text.all { it in 'a'..'z' || it in 'A'..'Z' }) {
        withStyle(SpanStyle(italic = true)) { append(text) }
    } else {
        append(text)
    }
}
