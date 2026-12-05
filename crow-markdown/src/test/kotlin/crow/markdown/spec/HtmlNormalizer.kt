package crow.markdown.spec

import crow.markdown.parser.HtmlEntities

/**
 * Kotlin port of the official CommonMark spec test harness `normalize.py` (0.31.2).
 *
 * Normalizes insignificant HTML output differences:
 * - Collapses consecutive whitespace runs to a single space outside `<pre>`
 * - Removes whitespace adjacent to block-level tags outside `<pre>`
 * - Strips leading `\n` immediately after `<br>`
 * - Converts self-closing tags (`<hr />`, `<br />`, `<img ... />`) to open tags
 * - Lowercases tag and attribute names, sorts attributes lexicographically, and escapes attribute values
 * - Decodes HTML entities / numeric character references except `<`, `>`, `&`, `"`
 * - Preserves comments, declarations, processing instructions, and CDATA sections verbatim
 */
internal object HtmlNormalizer {
    private val BLOCK_TAGS: Set<String> =
        setOf(
            "article",
            "header",
            "aside",
            "hgroup",
            "blockquote",
            "hr",
            "iframe",
            "body",
            "li",
            "map",
            "button",
            "object",
            "canvas",
            "ol",
            "caption",
            "output",
            "col",
            "p",
            "colgroup",
            "pre",
            "dd",
            "progress",
            "div",
            "section",
            "dl",
            "table",
            "td",
            "dt",
            "tbody",
            "embed",
            "textarea",
            "fieldset",
            "tfoot",
            "figcaption",
            "th",
            "figure",
            "thead",
            "footer",
            "tr",
            "form",
            "ul",
            "h1",
            "h2",
            "h3",
            "h4",
            "h5",
            "h6",
            "video",
            "script",
            "style",
        )

    private val WHITESPACE_RE = Regex("\\s+")

    fun normalize(html: String): String {
        val state = ParserState()
        val n = html.length
        var i = 0
        while (i < n) {
            if (html[i] == '<') {
                when {
                    html.startsWith("<![CDATA[", i) -> {
                        val end = html.indexOf("]]>", i + 9)
                        if (end >= 0) {
                            state.output.append(html, i, end + 3)
                            i = end + 3
                        } else {
                            state.handleData(html.substring(i))
                            break
                        }
                    }
                    html.startsWith("<!--", i) -> {
                        val end = html.indexOf("-->", i + 4)
                        if (end >= 0) {
                            state.output.append("<!--").append(html, i + 4, end).append("-->")
                            state.last = "comment"
                            i = end + 3
                        } else {
                            state.handleData(html.substring(i))
                            break
                        }
                    }
                    html.startsWith("<?", i) -> {
                        val end = html.indexOf('>', i + 2)
                        if (end >= 0) {
                            state.output.append("<?").append(html, i + 2, end).append('>')
                            state.last = "pi"
                            i = end + 1
                        } else {
                            state.handleData(html.substring(i))
                            break
                        }
                    }
                    html.startsWith("<!", i) -> {
                        val end = html.indexOf('>', i + 2)
                        if (end >= 0) {
                            state.output.append("<!").append(html, i + 2, end).append('>')
                            state.last = "decl"
                            i = end + 1
                        } else {
                            state.handleData(html.substring(i))
                            break
                        }
                    }
                    html.startsWith("</", i) -> {
                        val end = html.indexOf('>', i + 2)
                        if (end >= 0) {
                            val tag = html.substring(i + 2, end).trim().lowercase()
                            state.handleEndTag(tag)
                            i = end + 1
                        } else {
                            state.handleData(html.substring(i))
                            break
                        }
                    }
                    else -> {
                        val parsed = parseStartTag(html, i)
                        if (parsed != null) {
                            if (parsed.selfClosing) {
                                state.handleStartEndTag(parsed.tag, parsed.attrs)
                            } else {
                                state.handleStartTag(parsed.tag, parsed.attrs)
                            }
                            i = parsed.nextIndex
                        } else {
                            state.handleData("<")
                            i++
                        }
                    }
                }
            } else {
                val nextLt = html.indexOf('<', i)
                val end = if (nextLt < 0) n else nextLt
                feedTextWithRefs(html, i, end, state)
                i = end
            }
        }
        return state.output.toString()
    }

    private fun feedTextWithRefs(html: String, start: Int, end: Int, state: ParserState) {
        var i = start
        var textStart = start
        while (i < end) {
            if (html[i] == '&') {
                val ent = decodeHtmlRef(html, i, end)
                if (ent != null) {
                    if (i > textStart) {
                        state.handleData(html.substring(textStart, i))
                    }
                    state.outputChar(ent.first)
                    state.last = "ref"
                    i = ent.second
                    textStart = i
                    continue
                }
            }
            i++
        }
        if (textStart < end) {
            state.handleData(html.substring(textStart, end))
        }
    }

    private fun decodeHtmlRef(text: String, start: Int, limit: Int): Pair<String, Int>? {
        val slice = if (limit == text.length) text else text.substring(0, limit)
        return HtmlEntities.decodeEntityAt(slice, start)
    }

    private data class ParsedStartTag(
        val tag: String,
        val attrs: MutableList<Pair<String, String?>>,
        val selfClosing: Boolean,
        val nextIndex: Int,
    )

    private fun parseStartTag(html: String, start: Int): ParsedStartTag? {
        val n = html.length
        var i = start + 1
        if (i >= n || !html[i].isLetter()) return null
        val tagStart = i
        while (i < n && (html[i].isLetterOrDigit() || html[i] == '-' || html[i] == ':')) i++
        val tag = html.substring(tagStart, i).lowercase()
        val attrs = ArrayList<Pair<String, String?>>()

        while (i < n) {
            while (i < n && html[i].isWhitespace()) i++
            if (i >= n) return null
            if (html[i] == '>') {
                return ParsedStartTag(tag, attrs, selfClosing = false, nextIndex = i + 1)
            }
            if (html[i] == '/' && i + 1 < n && html[i + 1] == '>') {
                return ParsedStartTag(tag, attrs, selfClosing = true, nextIndex = i + 2)
            }
            val attrStart = i
            while (i < n && !html[i].isWhitespace() && html[i] != '=' && html[i] != '>' && html[i] != '/') {
                i++
            }
            if (i == attrStart) return null
            val attrName = html.substring(attrStart, i).lowercase()
            while (i < n && html[i].isWhitespace()) i++
            var attrVal: String? = null
            if (i < n && html[i] == '=') {
                i++
                while (i < n && html[i].isWhitespace()) i++
                if (i < n && (html[i] == '"' || html[i] == '\'')) {
                    val q = html[i++]
                    val vStart = i
                    while (i < n && html[i] != q) i++
                    if (i >= n) return null
                    attrVal = unescapeAttrEntities(html.substring(vStart, i))
                    i++
                } else {
                    val vStart = i
                    while (i < n && !html[i].isWhitespace() && html[i] != '>') i++
                    attrVal = unescapeAttrEntities(html.substring(vStart, i))
                }
            }
            attrs.add(attrName to attrVal)
        }
        return null
    }

    private fun unescapeAttrEntities(raw: String): String {
        if ('&' !in raw) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '&') {
                val ent = HtmlEntities.decodeEntityAt(raw, i)
                if (ent != null) {
                    sb.append(ent.first)
                    i = ent.second
                    continue
                }
            }
            sb.append(raw[i])
            i++
        }
        return sb.toString()
    }

    private fun escapeAttrValue(value: String): String {
        val sb = StringBuilder(value.length)
        for (c in value) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    private class ParserState {
        var last: String = "starttag"
        var inPre: Boolean = false
        var lastTag: String = ""
        val output: StringBuilder = StringBuilder()

        fun handleData(rawData: String) {
            var data = rawData
            val afterTag = last == "endtag" || last == "starttag"
            val afterBlockTag = afterTag && lastTag in BLOCK_TAGS
            if (afterTag && lastTag == "br") {
                data = data.trimStart('\n')
            }
            if (!inPre) {
                data = WHITESPACE_RE.replace(data, " ")
            }
            if (afterBlockTag && !inPre) {
                data =
                    if (last == "starttag") {
                        data.trimStart()
                    } else {
                        data.trim()
                    }
            }
            output.append(data)
            last = "data"
        }

        fun handleEndTag(tag: String) {
            if (tag == "pre") {
                inPre = false
            } else if (tag in BLOCK_TAGS) {
                trimOutputTrailingWhitespace()
            }
            output.append("</").append(tag).append('>')
            lastTag = tag
            last = "endtag"
        }

        fun handleStartTag(tag: String, attrs: MutableList<Pair<String, String?>>) {
            if (tag == "pre") {
                inPre = true
            }
            if (tag in BLOCK_TAGS) {
                trimOutputTrailingWhitespace()
            }
            output.append('<').append(tag)
            if (attrs.isNotEmpty()) {
                attrs.sortWith(compareBy({ it.first }, { it.second ?: "" }))
                for ((k, v) in attrs) {
                    output.append(' ').append(k)
                    if (v != null) {
                        output.append("=\"").append(escapeAttrValue(v)).append('"')
                    }
                }
            }
            output.append('>')
            lastTag = tag
            last = "starttag"
        }

        fun handleStartEndTag(tag: String, attrs: MutableList<Pair<String, String?>>) {
            handleStartTag(tag, attrs)
            lastTag = tag
            last = "endtag"
        }

        fun outputChar(decoded: String) {
            for (c in decoded) {
                when (c) {
                    '<' -> output.append("&lt;")
                    '>' -> output.append("&gt;")
                    '&' -> output.append("&amp;")
                    '"' -> output.append("&quot;")
                    else -> output.append(c)
                }
            }
        }

        private fun trimOutputTrailingWhitespace() {
            var end = output.length
            while (end > 0 && output[end - 1].isWhitespace()) end--
            output.setLength(end)
        }
    }
}
