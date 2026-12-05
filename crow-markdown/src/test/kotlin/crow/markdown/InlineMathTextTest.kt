package crow.markdown

import crow.markdown.parser.MarkdownParser
import crow.ui.AnnotatedText
import crow.ui.SpanStyle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Inline math is typeset in the paragraph's own text, with real raised and lowered scripts. */
class InlineMathTextTest {
    private fun paragraph(md: String, rtl: Boolean = false): AnnotatedText {
        val para = assertIs<MarkdownBlock.Paragraph>(MarkdownParser.parse(md).blocks.single())
        return buildInlineAnnotatedText(para.inlines, isRtlContext = rtl)
    }

    private fun AnnotatedText.stylesOver(sub: String): List<SpanStyle> {
        val start = text.indexOf(sub)
        check(start >= 0) { "'$sub' not in '$text'" }
        return spanStyles.filter { it.start <= start && it.end >= start + sub.length }.map { it.item }
    }

    @Test
    fun scriptsAreSmallerShiftedGlyphsNotCaretFallbacks() {
        val text = paragraph("Euler: \$e^{i\\pi} + x_1 = \\sum_{k=0}^{n} k\$ done")
        assertEquals("Euler: eiπ + x1 = ∑k = 0nk done", text.text)
        assertFalse(text.text.contains("^("), "No ^( ) fallback for scripts Unicode cannot express")

        val sup = text.stylesOver("iπ").single { it.baselineShift != null }
        assertTrue((sup.baselineShift?.multiplier ?: 0f) > 0f, "Exponent is raised")
        assertTrue(sup.fontSizeScale < 1f, "Exponent is smaller")

        val sub = text.stylesOver("1").single { it.baselineShift != null }
        assertTrue((sub.baselineShift?.multiplier ?: 0f) < 0f, "Index is lowered")
        assertTrue(sub.fontSizeScale < 1f)
    }

    @Test
    fun latinVariablesAreItalicButDigitsAndGreekStayUpright() {
        val text = paragraph("\$x + 2\\alpha\$")
        assertTrue(text.stylesOver("x").any { it.italic })
        assertTrue(text.stylesOver("2").none { it.italic })
        assertTrue(text.stylesOver("α").none { it.italic })
    }

    @Test
    fun nestedScriptsStackTheirShifts() {
        val text = paragraph("\$e^{x^2}\$")
        val shifts = text.stylesOver("2").mapNotNull { it.baselineShift }
        assertEquals(2, shifts.size, "x^2 inside e^{…} carries both raises")
    }

    @Test
    fun mathStaysLeftToRightInsideAnRtlParagraph() {
        val text = paragraph("مقدار \$a_1\$ است", rtl = true)
        val start = text.text.indexOf('\u2066')
        val end = text.text.indexOf('\u2069')
        assertTrue(start in 0 until end, "Math is wrapped in an LTR isolate: '${text.text}'")
        assertEquals("a1", text.text.substring(start + 1, end))
    }
}
