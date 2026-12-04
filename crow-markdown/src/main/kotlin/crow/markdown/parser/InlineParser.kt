package crow.markdown.parser

import crow.markdown.LinkReferenceDefinition
import crow.markdown.MarkdownInline
import crow.markdown.MarkdownParserOptions
import crow.markdown.MathParser

internal class InlineParser(
    private val options: MarkdownParserOptions,
    private val linkReferences: Map<String, LinkReferenceDefinition>,
) {
    private sealed interface Token {
        data class Node(val inline: MarkdownInline) : Token

        class Delim(
            val char: Char,
            var count: Int,
            val origCount: Int,
            val canOpen: Boolean,
            val canClose: Boolean,
        ) : Token

        class Bracket(
            val isImage: Boolean,
            val startIndex: Int,
            var active: Boolean = true,
            val rawTextStart: Int,
        ) : Token
    }

    fun parse(input: String): List<MarkdownInline> {
        if (input.isEmpty()) return emptyList()
        val tokens = ArrayList<Token>()
        val brackets = ArrayList<Int>() // indices into tokens of Bracket markers
        var i = 0
        val n = input.length

        fun appendText(s: String) {
            if (s.isEmpty()) return
            val last = tokens.lastOrNull()
            if (last is Token.Node && last.inline is MarkdownInline.Text) {
                tokens[tokens.lastIndex] = Token.Node(MarkdownInline.Text(last.inline.literal + s))
            } else {
                tokens.add(Token.Node(MarkdownInline.Text(s)))
            }
        }

        while (i < n) {
            val ch = input[i]
            when {
                // Backslash escape or backslash hard break
                ch == '\\' -> {
                    if (i + 1 < n) {
                        val next = input[i + 1]
                        if (next == '\n') {
                            tokens.add(Token.Node(MarkdownInline.HardBreak))
                            i += 2
                            // Skip leading spaces on the next line
                            while (i < n && input[i] == ' ') i++
                        } else if (HtmlEntities.isAsciiPunctuation(next)) {
                            appendText(next.toString())
                            i += 2
                        } else {
                            appendText("\\")
                            i++
                        }
                    } else {
                        appendText("\\")
                        i++
                    }
                }

                // Line breaks (2+ trailing spaces -> hard break; else soft break)
                ch == '\n' -> {
                    var hardBreak = false
                    val last = tokens.lastOrNull()
                    if (last is Token.Node && last.inline is MarkdownInline.Text) {
                        val lit = last.inline.literal
                        var trail = lit.length
                        while (trail > 0 && lit[trail - 1] == ' ') trail--
                        val spaceCount = lit.length - trail
                        if (spaceCount >= 2) {
                            hardBreak = true
                        }
                        if (spaceCount > 0) {
                            val trimmed = lit.substring(0, trail)
                            if (trimmed.isEmpty()) tokens.removeAt(tokens.lastIndex)
                            else tokens[tokens.lastIndex] = Token.Node(MarkdownInline.Text(trimmed))
                        }
                    }
                    tokens.add(Token.Node(if (hardBreak) MarkdownInline.HardBreak else MarkdownInline.SoftBreak))
                    i++
                    while (i < n && input[i] == ' ') i++
                }

                // Inline code span
                ch == '`' -> {
                    val runStart = i
                    while (i < n && input[i] == '`') i++
                    val tickLen = i - runStart
                    val closeStart = findClosingBackticks(input, i, tickLen)
                    if (closeStart >= 0) {
                        var raw = input.substring(i, closeStart).replace('\n', ' ')
                        if (raw.length >= 2 && raw.first() == ' ' && raw.last() == ' ' && raw.any { it != ' ' }) {
                            raw = raw.substring(1, raw.length - 1)
                        }
                        tokens.add(Token.Node(MarkdownInline.CodeSpan(raw)))
                        i = closeStart + tickLen
                    } else {
                        appendText(input.substring(runStart, i))
                    }
                }

                // Inline LaTeX math ($...$)
                ch == '$' && options.enableMath -> {
                    val mathEnd = findInlineMathEnd(input, i)
                    if (mathEnd > i + 1) {
                        val latex = input.substring(i + 1, mathEnd)
                        tokens.add(Token.Node(MarkdownInline.InlineMath(latex, MathParser.parse(latex))))
                        i = mathEnd + 1
                    } else {
                        appendText("$")
                        i++
                    }
                }

                // Autolinks (<https://...>, <user@example.com>) or inline HTML line break <br>
                ch == '<' -> {
                    val autolink = parseAngleAutolink(input, i)
                    if (autolink != null) {
                        tokens.add(Token.Node(autolink.first))
                        i = autolink.second
                    } else {
                        val brEnd = parseHtmlBrAt(input, i)
                        if (brEnd > i) {
                            tokens.add(Token.Node(MarkdownInline.HardBreak))
                            i = brEnd
                        } else {
                            appendText("<")
                            i++
                        }
                    }
                }

                // HTML entities
                ch == '&' -> {
                    val ent = HtmlEntities.decodeEntityAt(input, i)
                    if (ent != null) {
                        appendText(ent.first)
                        i = ent.second
                    } else {
                        appendText("&")
                        i++
                    }
                }

                // Image opener `![`
                ch == '!' && i + 1 < n && input[i + 1] == '[' -> {
                    val bIdx = tokens.size
                    tokens.add(Token.Bracket(isImage = true, startIndex = bIdx, rawTextStart = i + 2))
                    brackets.add(bIdx)
                    i += 2
                }

                // Link / Citation opener `[`
                ch == '[' -> {
                    // Check for footnote/citation `[^label]` first when enabled
                    if (options.enableCitations && i + 2 < n && input[i + 1] == '^') {
                        val close = input.indexOf(']', i + 2)
                        if (close > i + 2 && !input.substring(i + 2, close).any { it.isWhitespace() || it == '[' }) {
                            val label = input.substring(i + 2, close)
                            tokens.add(
                                Token.Node(
                                    MarkdownInline.Citation(
                                        key = label,
                                        displayLabel = label,
                                        isFootnote = true,
                                    )
                                )
                            )
                            i = close + 1
                            continue
                        }
                    }
                    val bIdx = tokens.size
                    tokens.add(Token.Bracket(isImage = false, startIndex = bIdx, rawTextStart = i + 1))
                    brackets.add(bIdx)
                    i++
                }

                // Link / Image / Citation closer `]`
                ch == ']' -> {
                    val resolved = resolveClosingBracket(input, i, tokens, brackets)
                    if (resolved != null) {
                        i = resolved
                    } else {
                        appendText("]")
                        i++
                    }
                }

                // Emphasis / Strong / Strikethrough delimiter runs
                ch == '*' || ch == '_' || (ch == '~' && options.enableGfm) -> {
                    val runStart = i
                    while (i < n && input[i] == ch) i++
                    val count = i - runStart
                    if (ch == '~' && count > 2) {
                        appendText(input.substring(runStart, i))
                    } else {
                        val before = if (runStart > 0) input[runStart - 1] else ' '
                        val after = if (i < n) input[i] else ' '
                        val beforeWs = before.isUnicodeWhitespace()
                        val afterWs = after.isUnicodeWhitespace()
                        val beforePunct = before.isUnicodePunctuation()
                        val afterPunct = after.isUnicodePunctuation()
                        val leftFlanking = !afterWs && (!afterPunct || beforeWs || beforePunct)
                        val rightFlanking = !beforeWs && (!beforePunct || afterWs || afterPunct)
                        val canOpen: Boolean
                        val canClose: Boolean
                        when (ch) {
                            '*' -> {
                                canOpen = leftFlanking
                                canClose = rightFlanking
                            }
                            '_' -> {
                                canOpen = leftFlanking && (!rightFlanking || beforePunct)
                                canClose = rightFlanking && (!leftFlanking || afterPunct)
                            }
                            else -> { // '~'
                                canOpen = leftFlanking
                                canClose = rightFlanking
                            }
                        }
                        if (!canOpen && !canClose) {
                            appendText(input.substring(runStart, i))
                        } else {
                            tokens.add(Token.Delim(ch, count, count, canOpen, canClose))
                        }
                    }
                }

                // GFM bare autolinks (https://..., http://..., www...., email)
                options.enableGfm && (ch == 'h' || ch == 'w') && isBoundaryBefore(input, i) -> {
                    val auto = parseGfmBareUrl(input, i)
                    if (auto != null) {
                        tokens.add(Token.Node(auto.first))
                        i = auto.second
                    } else {
                        appendText(ch.toString())
                        i++
                    }
                }

                else -> {
                    val start = i
                    i++
                    while (i < n) {
                        val c = input[i]
                        if (c == '\\' || c == '\n' || c == '`' || c == '<' || c == '&' || c == '[' ||
                            c == ']' || c == '!' || c == '*' || c == '_' ||
                            (c == '~' && options.enableGfm) ||
                            (c == '$' && options.enableMath) ||
                            (options.enableGfm && (c == 'h' || c == 'w') && isBoundaryBefore(input, i))
                        ) {
                            break
                        }
                        i++
                    }
                    appendText(input.substring(start, i))
                }
            }
        }

        // Convert any unclosed brackets to literal text
        for (idx in tokens.indices) {
            val t = tokens[idx]
            if (t is Token.Bracket) {
                tokens[idx] = Token.Node(MarkdownInline.Text(if (t.isImage) "![" else "["))
            }
        }

        val resolved = processEmphasis(tokens)
        return mergeAdjacentText(resolved)
    }

    private fun resolveClosingBracket(
        input: String,
        closeIdx: Int,
        tokens: ArrayList<Token>,
        brackets: ArrayList<Int>,
    ): Int? {
        if (brackets.isEmpty()) return null
        val bracketPos = brackets.removeAt(brackets.lastIndex)
        val opener = tokens[bracketPos] as? Token.Bracket ?: return null
        if (!opener.active) {
            tokens[bracketPos] = Token.Node(MarkdownInline.Text(if (opener.isImage) "![" else "["))
            return null
        }

        val rawLabel = input.substring(opener.rawTextStart, closeIdx)
        val n = input.length
        var matchedDest: String? = null
        var matchedTitle: String? = null
        var endAfter = closeIdx + 1
        var matched = false

        // 1. Inline link/image: `[text](dest "title")`
        if (closeIdx + 1 < n && input[closeIdx + 1] == '(') {
            val parsed = parseInlineLinkDestinationAndTitle(input, closeIdx + 2)
            if (parsed != null) {
                matchedDest = parsed.destination
                matchedTitle = parsed.title
                endAfter = parsed.endIndex
                matched = true
            }
        }

        // 2. Full or collapsed reference link: `[text][ref]` or `[text][]`
        if (!matched && closeIdx + 1 < n && input[closeIdx + 1] == '[') {
            val refClose = findRefLabelClose(input, closeIdx + 2)
            if (refClose > closeIdx + 1) {
                val refRaw = input.substring(closeIdx + 2, refClose)
                val lookupKey =
                    HtmlEntities.normalizeReferenceLabel(if (refRaw.isEmpty()) rawLabel else refRaw)
                val def = linkReferences[lookupKey]
                if (def != null) {
                    matchedDest = def.destination
                    matchedTitle = def.title
                    endAfter = refClose + 1
                    matched = true
                }
            }
        }

        // 3. Shortcut reference link: `[label]` (must not be followed by `[`)
        if (!matched && !(closeIdx + 1 < n && input[closeIdx + 1] == '[')) {
            val lookupKey = HtmlEntities.normalizeReferenceLabel(rawLabel)
            val def = linkReferences[lookupKey]
            if (def != null) {
                matchedDest = def.destination
                matchedTitle = def.title
                endAfter = closeIdx + 1
                matched = true
            }
        }

        // 4. Numeric citation badge `[1]` (only if not an image, not followed by `(` or `[`, not a ref link, and citations enabled)
        if (!matched &&
            !opener.isImage &&
            options.enableCitations &&
            rawLabel.isNotEmpty() &&
            rawLabel.length <= 4 &&
            rawLabel.all { it.isDigit() } &&
            !(closeIdx + 1 < n && (input[closeIdx + 1] == '(' || input[closeIdx + 1] == '['))
        ) {
            // Remove opener and inner tokens, emit Citation node
            while (tokens.size > bracketPos) tokens.removeAt(tokens.lastIndex)
            tokens.add(
                Token.Node(
                    MarkdownInline.Citation(
                        key = rawLabel,
                        displayLabel = rawLabel,
                        isFootnote = false,
                    )
                )
            )
            return closeIdx + 1
        }

        if (!matched) {
            tokens[bracketPos] = Token.Node(MarkdownInline.Text(if (opener.isImage) "![" else "["))
            return null
        }

        // Extract inner tokens between opener and end of tokens list
        val innerTokens = ArrayList<Token>(tokens.size - bracketPos - 1)
        for (k in bracketPos + 1 until tokens.size) {
            innerTokens.add(tokens[k])
        }
        while (tokens.size > bracketPos) tokens.removeAt(tokens.lastIndex)
        val innerInlines = mergeAdjacentText(processEmphasis(innerTokens))

        val node: MarkdownInline =
            if (opener.isImage) {
                val alt = buildString {
                    for (item in innerInlines) appendInlineAlt(item, this)
                }
                MarkdownInline.Image(
                    url = matchedDest.orEmpty(),
                    alt = alt,
                    title = matchedTitle,
                )
            } else {
                // Per CommonMark, links cannot contain other links; deactivate earlier link brackets.
                for (earlierIdx in brackets) {
                    val b = tokens.getOrNull(earlierIdx) as? Token.Bracket
                    if (b != null && !b.isImage) b.active = false
                }
                MarkdownInline.Link(
                    destination = matchedDest.orEmpty(),
                    title = matchedTitle,
                    children = innerInlines,
                )
            }
        tokens.add(Token.Node(node))
        return endAfter
    }

    private fun appendInlineAlt(node: MarkdownInline, out: StringBuilder) {
        when (node) {
            is MarkdownInline.Text -> out.append(node.literal)
            is MarkdownInline.CodeSpan -> out.append(node.code)
            is MarkdownInline.Emphasis -> node.children.forEach { appendInlineAlt(it, out) }
            is MarkdownInline.Strong -> node.children.forEach { appendInlineAlt(it, out) }
            is MarkdownInline.Strikethrough -> node.children.forEach { appendInlineAlt(it, out) }
            is MarkdownInline.Link -> node.children.forEach { appendInlineAlt(it, out) }
            is MarkdownInline.Image -> out.append(node.alt)
            is MarkdownInline.InlineMath -> out.append(node.ast.toPlainText())
            is MarkdownInline.Citation -> out.append('[').append(node.displayLabel).append(']')
            MarkdownInline.SoftBreak -> out.append(' ')
            MarkdownInline.HardBreak -> out.append('\n')
        }
    }

    private fun processEmphasis(rawTokens: List<Token>): List<MarkdownInline> {
        val list = ArrayList<Token>(rawTokens)
        var closerIdx = 0
        while (closerIdx < list.size) {
            val closer = list[closerIdx] as? Token.Delim
            if (closer == null || !closer.canClose || closer.count <= 0) {
                closerIdx++
                continue
            }
            // Search backwards for a matching opener
            var openerIdx = closerIdx - 1
            var foundOpener = -1
            while (openerIdx >= 0) {
                val cand = list[openerIdx] as? Token.Delim
                if (cand != null && cand.canOpen && cand.count > 0 && cand.char == closer.char) {
                    val ruleOfThreeBlocks =
                        (cand.char == '*' || cand.char == '_') &&
                            (cand.canClose || closer.canOpen) &&
                            (cand.origCount + closer.origCount) % 3 == 0 &&
                            !(cand.origCount % 3 == 0 && closer.origCount % 3 == 0)
                    val tildeMismatch = cand.char == '~' && cand.origCount != closer.origCount
                    if (!ruleOfThreeBlocks && !tildeMismatch) {
                        foundOpener = openerIdx
                        break
                    }
                }
                openerIdx--
            }
            if (foundOpener < 0) {
                closerIdx++
                continue
            }
            val opener = list[foundOpener] as Token.Delim
            val useCount =
                if (closer.char == '~') closer.count
                else if (opener.count >= 2 && closer.count >= 2) 2
                else 1

            opener.count -= useCount
            closer.count -= useCount

            val inner = ArrayList<MarkdownInline>()
            for (k in foundOpener + 1 until closerIdx) {
                when (val t = list[k]) {
                    is Token.Node -> inner.add(t.inline)
                    is Token.Delim -> if (t.count > 0) inner.add(MarkdownInline.Text(t.char.toString().repeat(t.count)))
                    is Token.Bracket -> inner.add(MarkdownInline.Text(if (t.isImage) "![" else "["))
                }
            }
            val mergedInner = mergeAdjacentText(inner)
            val wrapped: MarkdownInline =
                when {
                    closer.char == '~' -> MarkdownInline.Strikethrough(mergedInner)
                    useCount == 2 -> MarkdownInline.Strong(mergedInner)
                    else -> MarkdownInline.Emphasis(mergedInner)
                }

            // Replace (foundOpener + 1 .. closerIdx - 1) with wrapped node
            val removeCount = closerIdx - foundOpener - 1
            repeat(removeCount) { list.removeAt(foundOpener + 1) }
            list.add(foundOpener + 1, Token.Node(wrapped))
            closerIdx = foundOpener + 2

            if (closer.count == 0) {
                list.removeAt(closerIdx)
            }
            if (opener.count == 0) {
                list.removeAt(foundOpener)
                closerIdx--
            }
        }

        val out = ArrayList<MarkdownInline>(list.size)
        for (t in list) {
            when (t) {
                is Token.Node -> out.add(t.inline)
                is Token.Delim -> if (t.count > 0) out.add(MarkdownInline.Text(t.char.toString().repeat(t.count)))
                is Token.Bracket -> out.add(MarkdownInline.Text(if (t.isImage) "![" else "["))
            }
        }
        return out
    }

    private fun mergeAdjacentText(inlines: List<MarkdownInline>): List<MarkdownInline> {
        if (inlines.size <= 1) return inlines
        val out = ArrayList<MarkdownInline>(inlines.size)
        for (item in inlines) {
            val prev = out.lastOrNull()
            if (prev is MarkdownInline.Text && item is MarkdownInline.Text) {
                out[out.lastIndex] = MarkdownInline.Text(prev.literal + item.literal)
            } else {
                out.add(item)
            }
        }
        return out
    }

    private fun findClosingBackticks(input: String, from: Int, len: Int): Int {
        var i = from
        val n = input.length
        while (i < n) {
            if (input[i] == '`') {
                val start = i
                while (i < n && input[i] == '`') i++
                if (i - start == len) return start
            } else {
                i++
            }
        }
        return -1
    }

    private fun findInlineMathEnd(input: String, start: Int): Int {
        val n = input.length
        // Do not match `$$` as inline math opener here
        if (start + 1 >= n || input[start + 1] == '$') return -1
        // Opening `$` must not be followed by space or newline (prevents `$ 5 and $ 10` false positives)
        if (input[start + 1].isWhitespace()) return -1
        var i = start + 1
        while (i < n) {
            val c = input[i]
            if (c == '\\' && i + 1 < n) {
                i += 2
                continue
            }
            if (c == '`') {
                // Skip code spans inside lookahead
                val runStart = i
                while (i < n && input[i] == '`') i++
                val close = findClosingBackticks(input, i, i - runStart)
                if (close >= 0) {
                    i = close + (i - runStart)
                    continue
                }
                return -1
            }
            if (c == '\n') return -1
            if (c == '$') {
                // Closing `$` must not be preceded by whitespace and not followed by a digit (currency like `$5 and $10`)
                if (!input[i - 1].isWhitespace() && !(i + 1 < n && input[i + 1].isDigit())) {
                    return i
                }
                return -1
            }
            i++
        }
        return -1
    }

    private fun parseAngleAutolink(input: String, start: Int): Pair<MarkdownInline.Link, Int>? {
        val close = input.indexOf('>', start + 1)
        if (close <= start + 1) return null
        val content = input.substring(start + 1, close)
        if (content.any { it.isWhitespace() || it == '<' || it == '>' }) return null

        // URI autolink: scheme:rest where scheme is 2..32 chars starting with letter
        val colon = content.indexOf(':')
        if (colon in 2..32 && content[0].isLetter() && content.substring(0, colon).all { it.isLetterOrDigit() || it in "+.-" }) {
            return MarkdownInline.Link(
                destination = content,
                title = null,
                children = listOf(MarkdownInline.Text(content)),
            ) to (close + 1)
        }
        // Email autolink
        val at = content.indexOf('@')
        if (at > 0 && at < content.lastIndex && '.' in content.substring(at + 1) && content.count { it == '@' } == 1) {
            return MarkdownInline.Link(
                destination = "mailto:$content",
                title = null,
                children = listOf(MarkdownInline.Text(content)),
            ) to (close + 1)
        }
        return null
    }

    private fun parseHtmlBrAt(input: String, start: Int): Int {
        val rem = input.substring(start)
        return when {
            rem.startsWith("<br>", ignoreCase = true) -> start + 4
            rem.startsWith("<br/>", ignoreCase = true) -> start + 5
            rem.startsWith("<br />", ignoreCase = true) -> start + 6
            else -> start
        }
    }

    private fun parseGfmBareUrl(input: String, start: Int): Pair<MarkdownInline.Link, Int>? {
        val isHttp = input.startsWith("https://", start) || input.startsWith("http://", start)
        val isWww = !isHttp && input.startsWith("www.", start)
        if (!isHttp && !isWww) return null
        var end = start
        val n = input.length
        while (end < n && !input[end].isWhitespace() && input[end] != '<') end++
        // Trim trailing punctuation per GFM §6.9
        while (end > start && input[end - 1] in "?!.,:*_~'\"") end--
        while (end > start && input[end - 1] == ')') {
            val slice = input.substring(start, end)
            if (slice.count { it == ')' } > slice.count { it == '(' }) end-- else break
        }
        val raw = input.substring(start, end)
        val hostPart =
            when {
                raw.startsWith("https://") -> raw.removePrefix("https://")
                raw.startsWith("http://") -> raw.removePrefix("http://")
                else -> raw
            }
        if ('.' !in hostPart || hostPart.length < 3) return null
        val dest = if (isWww) "http://$raw" else raw
        return MarkdownInline.Link(
            destination = dest,
            title = null,
            children = listOf(MarkdownInline.Text(raw)),
        ) to end
    }

    private fun isBoundaryBefore(input: String, idx: Int): Boolean {
        if (idx == 0) return true
        val prev = input[idx - 1]
        return prev.isWhitespace() || prev in "(*_~["
    }

    private data class ParsedLinkTarget(
        val destination: String,
        val title: String?,
        val endIndex: Int,
    )

    private fun parseInlineLinkDestinationAndTitle(input: String, start: Int): ParsedLinkTarget? {
        var i = start
        val n = input.length
        while (i < n && input[i].isWhitespace()) i++
        if (i >= n) return null
        if (input[i] == ')') return ParsedLinkTarget("", null, i + 1)

        // Destination
        val dest: String
        if (input[i] == '<') {
            i++
            val dStart = i
            while (i < n && input[i] != '>' && input[i] != '\n') {
                if (input[i] == '\\' && i + 1 < n) i += 2 else i++
            }
            if (i >= n || input[i] != '>') return null
            dest = HtmlEntities.unescapeString(input.substring(dStart, i))
            i++
        } else {
            val dStart = i
            var parens = 0
            while (i < n) {
                val c = input[i]
                if (c == '\\' && i + 1 < n && HtmlEntities.isAsciiPunctuation(input[i + 1])) {
                    i += 2
                    continue
                }
                if (c.isWhitespace() || c.code < 0x20) break
                if (c == '(') {
                    parens++
                } else if (c == ')') {
                    if (parens == 0) break
                    parens--
                }
                i++
            }
            dest = HtmlEntities.unescapeString(input.substring(dStart, i))
        }

        val afterDest = i
        while (i < n && input[i].isWhitespace()) i++
        if (i < n && input[i] == ')') {
            return ParsedLinkTarget(dest, null, i + 1)
        }
        // Optional title requires whitespace separating it from destination
        if (i == afterDest || i >= n) return null
        val quote = input[i]
        val closeQuote =
            when (quote) {
                '"' -> '"'
                '\'' -> '\''
                '(' -> ')'
                else -> return null
            }
        i++
        val tStart = i
        while (i < n && input[i] != closeQuote) {
            if (input[i] == '\\' && i + 1 < n) i += 2 else i++
        }
        if (i >= n || input[i] != closeQuote) return null
        val title = HtmlEntities.unescapeString(input.substring(tStart, i))
        i++
        while (i < n && input[i].isWhitespace()) i++
        if (i >= n || input[i] != ')') return null
        return ParsedLinkTarget(dest, title, i + 1)
    }

    private fun findRefLabelClose(input: String, start: Int): Int {
        var i = start
        val n = input.length
        while (i < n) {
            val c = input[i]
            if (c == '\\' && i + 1 < n) {
                i += 2
                continue
            }
            if (c == ']') return i
            if (c == '[') return -1
            i++
        }
        return -1
    }

    private fun Char.isUnicodeWhitespace(): Boolean =
        this == ' ' || this == '\t' || this == '\n' || this == '\r' || Character.isWhitespace(this)

    private fun Char.isUnicodePunctuation(): Boolean {
        if (HtmlEntities.isAsciiPunctuation(this)) return true
        val type = Character.getType(this)
        return type == Character.CONNECTOR_PUNCTUATION.toInt() ||
            type == Character.DASH_PUNCTUATION.toInt() ||
            type == Character.START_PUNCTUATION.toInt() ||
            type == Character.END_PUNCTUATION.toInt() ||
            type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
            type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
            type == Character.OTHER_PUNCTUATION.toInt() ||
            type == Character.MATH_SYMBOL.toInt() ||
            type == Character.CURRENCY_SYMBOL.toInt() ||
            type == Character.MODIFIER_SYMBOL.toInt() ||
            type == Character.OTHER_SYMBOL.toInt()
    }

    companion object {
        /**
         * Closes dangling inline syntax (`**`, `*`, `~~`, `` ` ``, `$`, `[label](partial-url`) on
         * the active streaming tail paragraph so half-written tokens render cleanly without raw
         * delimiter flicker. Never used on committed blocks or after `finish()`.
         */
        fun closeStreamingInlineTail(raw: String, options: MarkdownParserOptions): String {
            if (raw.isEmpty()) return raw
            // 1. Handle partial inline link `[label](url` at the very end of the stream.
            var text = raw
            val openParen = text.lastIndexOf("](")
            if (openParen >= 0) {
                val closeParen = text.indexOf(')', openParen + 2)
                if (closeParen < 0) {
                    val openBracket = text.lastIndexOf('[', openParen)
                    if (openBracket >= 0 && text.indexOf(']', openBracket) == openParen) {
                        text = "$text)"
                    }
                }
            }

            // 2. Track unclosed code spans, math spans, and emphasis delimiters.
            var inCodeTicks = 0
            var inMath = false
            val delimStack = ArrayList<String>()
            var i = 0
            val n = text.length
            while (i < n) {
                val c = text[i]
                if (c == '\\' && i + 1 < n) {
                    i += 2
                    continue
                }
                if (c == '`') {
                    val start = i
                    while (i < n && text[i] == '`') i++
                    val len = i - start
                    if (inCodeTicks == 0) inCodeTicks = len
                    else if (inCodeTicks == len) inCodeTicks = 0
                    continue
                }
                if (inCodeTicks > 0) {
                    i++
                    continue
                }
                if (options.enableMath && c == '$' && !(i + 1 < n && text[i + 1] == '$')) {
                    if (!inMath && i + 1 < n && !text[i + 1].isWhitespace()) {
                        inMath = true
                    } else if (inMath && !text[i - 1].isWhitespace()) {
                        inMath = false
                    }
                    i++
                    continue
                }
                if (inMath) {
                    i++
                    continue
                }
                if (c == '*' || (c == '~' && options.enableGfm && i + 1 < n && text[i + 1] == '~')) {
                    val marker =
                        when {
                            c == '~' -> "~~"
                            i + 1 < n && text[i + 1] == '*' -> "**"
                            else -> "*"
                        }
                    if (delimStack.lastOrNull() == marker) {
                        delimStack.removeAt(delimStack.lastIndex)
                    } else {
                        delimStack.add(marker)
                    }
                    i += marker.length
                    continue
                }
                i++
            }

            if (inCodeTicks == 0 && !inMath && delimStack.isEmpty()) return text
            val sb = StringBuilder(text)
            if (inCodeTicks > 0) {
                repeat(inCodeTicks) { sb.append('`') }
            }
            if (inMath) {
                sb.append('$')
            }
            // Strip bare trailing dangling markers (e.g. "Hello **") rather than emitting empty emphasis.
            for (k in delimStack.lastIndex downTo 0) {
                val m = delimStack[k]
                if (sb.endsWith(m)) {
                    sb.setLength(sb.length - m.length)
                } else {
                    sb.append(m)
                }
            }
            return sb.toString()
        }
    }
}
