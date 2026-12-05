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

        class TextBuf(val sb: StringBuilder) : Token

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
        val missingBacktickLens = HashSet<Int>(4)
        var i = 0
        val n = input.length

        fun appendText(s: String) {
            if (s.isEmpty()) return
            val last = tokens.lastOrNull()
            if (last is Token.TextBuf) {
                last.sb.append(s)
            } else {
                tokens.add(Token.TextBuf(StringBuilder(s)))
            }
        }

        fun appendChar(c: Char) {
            val last = tokens.lastOrNull()
            if (last is Token.TextBuf) {
                last.sb.append(c)
            } else {
                tokens.add(Token.TextBuf(StringBuilder().append(c)))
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
                            while (i < n && input[i] == ' ') i++
                        } else if (HtmlEntities.isAsciiPunctuation(next)) {
                            appendChar(next)
                            i += 2
                        } else {
                            appendChar('\\')
                            i++
                        }
                    } else {
                        appendChar('\\')
                        i++
                    }
                }

                // Line breaks (2+ trailing spaces -> hard break; else soft break)
                ch == '\n' -> {
                    var hardBreak = false
                    val last = tokens.lastOrNull()
                    if (last is Token.TextBuf) {
                        val sb = last.sb
                        var trail = sb.length
                        while (trail > 0 && sb[trail - 1] == ' ') trail--
                        val spaceCount = sb.length - trail
                        if (spaceCount >= 2) {
                            hardBreak = true
                        }
                        if (spaceCount > 0) {
                            sb.setLength(trail)
                            if (sb.isEmpty()) tokens.removeAt(tokens.lastIndex)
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
                    val closeStart =
                        if (tickLen in missingBacktickLens) -1
                        else findClosingBackticks(input, i, tickLen)
                    if (closeStart >= 0) {
                        var raw = input.substring(i, closeStart).replace('\n', ' ')
                        if (raw.length >= 2 && raw.first() == ' ' && raw.last() == ' ' && raw.any { it != ' ' }) {
                            raw = raw.substring(1, raw.length - 1)
                        }
                        tokens.add(Token.Node(MarkdownInline.CodeSpan(raw)))
                        i = closeStart + tickLen
                    } else {
                        missingBacktickLens.add(tickLen)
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
                        appendChar('$')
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
                            appendChar('<')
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
                        appendChar('&')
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

                // Link / Footnote / Citation opener `[`
                ch == '[' -> {
                    val bIdx = tokens.size
                    tokens.add(Token.Bracket(isImage = false, startIndex = bIdx, rawTextStart = i + 1))
                    brackets.add(bIdx)
                    i++
                }

                // Link / Image / Footnote / Citation closer `]`
                ch == ']' -> {
                    val resolved = resolveClosingBracket(input, i, tokens, brackets)
                    if (resolved != null) {
                        i = resolved
                    } else {
                        appendChar(']')
                        i++
                    }
                }

                // Emphasis / Strong / Strikethrough delimiter runs (code-point aware for surrogate emoji!)
                ch == '*' || ch == '_' || (ch == '~' && options.enableGfm) -> {
                    val runStart = i
                    while (i < n && input[i] == ch) i++
                    val count = i - runStart
                    if (ch == '~' && count > 2) {
                        appendText(input.substring(runStart, i))
                    } else {
                        val beforeCp = if (runStart > 0) Character.codePointBefore(input, runStart) else ' '.code
                        val afterCp = if (i < n) Character.codePointAt(input, i) else ' '.code
                        val beforeWs = isUnicodeWhitespaceCodePoint(beforeCp)
                        val afterWs = isUnicodeWhitespaceCodePoint(afterCp)
                        val beforePunct = isUnicodePunctuationCodePoint(beforeCp)
                        val afterPunct = isUnicodePunctuationCodePoint(afterCp)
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

                // GFM bare URL autolinks (https://..., http://..., ftp://..., www....)
                options.enableGfm && (ch == 'h' || ch == 'w' || ch == 'f') && isBoundaryBefore(input, i) -> {
                    val auto = parseGfmBareUrl(input, i)
                    if (auto != null) {
                        tokens.add(Token.Node(auto.first))
                        i = auto.second
                    } else {
                        appendChar(ch)
                        i++
                    }
                }

                // GFM bare email autolinks (user@example.com)
                options.enableGfm && ch == '@' -> {
                    val emailResult = tryExtractBareEmail(input, i, tokens)
                    if (emailResult != null) {
                        tokens.add(Token.Node(emailResult.first))
                        i = emailResult.second
                    } else {
                        appendChar('@')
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
                            (options.enableGfm && c == '@') ||
                            (options.enableGfm && (c == 'h' || c == 'w' || c == 'f') && isBoundaryBefore(input, i))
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
        return clampInlineDepth(mergeAdjacentText(resolved), 0)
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

        val followedByLinkSyntax = closeIdx + 1 < n && (input[closeIdx + 1] == '(' || input[closeIdx + 1] == '[')

        // 4. GFM footnote reference `[^label]` (only when not followed by `(` or `[` and GFM+citations enabled)
        if (!matched &&
            options.enableGfm &&
            options.enableCitations &&
            !followedByLinkSyntax &&
            rawLabel.length >= 2 &&
            rawLabel[0] == '^' &&
            !rawLabel.any { it.isWhitespace() || it == '[' || it == ']' }
        ) {
            val fnKey = rawLabel.substring(1)
            tokens.subList(bracketPos, tokens.size).clear()
            if (opener.isImage) {
                // Preserve literal `!` before a footnote reference (e.g. `This is text![^1]`).
                tokens.add(Token.Node(MarkdownInline.Text("!")))
            }
            tokens.add(
                Token.Node(
                    MarkdownInline.Citation(
                        key = fnKey,
                        displayLabel = fnKey,
                        isFootnote = true,
                    )
                )
            )
            return closeIdx + 1
        }

        // 5. Numeric citation badge `[1]` (only when not an image, not followed by `(` or `[`, not a ref link, and citations enabled)
        if (!matched &&
            !opener.isImage &&
            options.enableCitations &&
            !followedByLinkSyntax &&
            rawLabel.isNotEmpty() &&
            rawLabel.length <= 4 &&
            rawLabel.all { it.isDigit() }
        ) {
            tokens.subList(bracketPos, tokens.size).clear()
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
        tokens.subList(bracketPos, tokens.size).clear()
        val innerInlines = clampInlineDepth(mergeAdjacentText(processEmphasis(innerTokens)), 0)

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
                // Per CommonMark, links cannot contain other links; deactivate earlier link brackets
                // in amortized O(1) by breaking as soon as we reach an already-inactive link bracket.
                for (bIdx in brackets.lastIndex downTo 0) {
                    val b = tokens.getOrNull(brackets[bIdx]) as? Token.Bracket
                    if (b != null && !b.isImage) {
                        if (!b.active) break
                        b.active = false
                    }
                }
                // Strip any nested links produced by GFM bare autolinks inside link text.
                val sanitizedChildren = mergeAdjacentText(unwrapNestedLinks(innerInlines))
                MarkdownInline.Link(
                    destination = matchedDest.orEmpty(),
                    title = matchedTitle,
                    children = sanitizedChildren,
                )
            }
        tokens.add(Token.Node(node))
        return endAfter
    }

    private fun unwrapNestedLinks(inlines: List<MarkdownInline>): List<MarkdownInline> {
        var anyLink = false
        for (n in inlines) {
            if (containsLink(n)) {
                anyLink = true
                break
            }
        }
        if (!anyLink) return inlines
        val out = ArrayList<MarkdownInline>(inlines.size)
        for (node in inlines) {
            when (node) {
                is MarkdownInline.Link -> out.addAll(unwrapNestedLinks(node.children))
                is MarkdownInline.Emphasis -> out.add(MarkdownInline.Emphasis(unwrapNestedLinks(node.children)))
                is MarkdownInline.Strong -> out.add(MarkdownInline.Strong(unwrapNestedLinks(node.children)))
                is MarkdownInline.Strikethrough -> out.add(MarkdownInline.Strikethrough(unwrapNestedLinks(node.children)))
                else -> out.add(node)
            }
        }
        return out
    }

    private fun containsLink(node: MarkdownInline): Boolean {
        val stack = ArrayDeque<MarkdownInline>()
        stack.addLast(node)
        while (stack.isNotEmpty()) {
            when (val cur = stack.removeLast()) {
                is MarkdownInline.Link -> return true
                is MarkdownInline.Emphasis ->
                    for (i in cur.children.lastIndex downTo 0) stack.addLast(cur.children[i])
                is MarkdownInline.Strong ->
                    for (i in cur.children.lastIndex downTo 0) stack.addLast(cur.children[i])
                is MarkdownInline.Strikethrough ->
                    for (i in cur.children.lastIndex downTo 0) stack.addLast(cur.children[i])
                else -> Unit
            }
        }
        return false
    }

    private fun appendInlineAlt(node: MarkdownInline, out: StringBuilder) {
        val stack = ArrayDeque<MarkdownInline>()
        stack.addLast(node)
        while (stack.isNotEmpty()) {
            when (val cur = stack.removeLast()) {
                is MarkdownInline.Text -> out.append(cur.literal)
                is MarkdownInline.CodeSpan -> out.append(cur.code)
                is MarkdownInline.Emphasis ->
                    for (i in cur.children.lastIndex downTo 0) stack.addLast(cur.children[i])
                is MarkdownInline.Strong ->
                    for (i in cur.children.lastIndex downTo 0) stack.addLast(cur.children[i])
                is MarkdownInline.Strikethrough ->
                    for (i in cur.children.lastIndex downTo 0) stack.addLast(cur.children[i])
                is MarkdownInline.Link ->
                    for (i in cur.children.lastIndex downTo 0) stack.addLast(cur.children[i])
                is MarkdownInline.Image -> out.append(cur.alt)
                is MarkdownInline.InlineMath -> out.append(cur.ast.toPlainText())
                is MarkdownInline.Citation -> out.append('[').append(cur.displayLabel).append(']')
                MarkdownInline.SoftBreak -> out.append(' ')
                MarkdownInline.HardBreak -> out.append('\n')
            }
        }
    }

    private fun processEmphasis(rawTokens: List<Token>): List<MarkdownInline> {
        val list = ArrayList<Token>(rawTokens)
        // CommonMark §6.2 openersBottom table: (charIndex 0..2) * 6 + (origCount % 3) * 2 + (canOpen ? 1 : 0)
        // Ensures unmatched closers never re-scan past a previously known dead floor (O(N) worst case).
        val openersBottom = IntArray(18) { -1 }

        var closerIdx = 0
        while (closerIdx < list.size) {
            val closer = list[closerIdx] as? Token.Delim
            if (closer == null || !closer.canClose || closer.count <= 0) {
                closerIdx++
                continue
            }
            val charSlot =
                when (closer.char) {
                    '*' -> 0
                    '_' -> 1
                    else -> 2
                }
            val bottomKey = charSlot * 6 + (closer.origCount % 3) * 2 + (if (closer.canOpen) 1 else 0)
            val floor = openersBottom[bottomKey]

            // Search backwards for a matching opener above `floor`
            var openerIdx = closerIdx - 1
            var foundOpener = -1
            var matchedOpener: Token.Delim? = null
            while (openerIdx > floor) {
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
                        matchedOpener = cand
                        break
                    }
                }
                openerIdx--
            }
            if (foundOpener < 0 || matchedOpener == null) {
                openersBottom[bottomKey] = closerIdx - 1
                closerIdx++
                continue
            }

            val useCount =
                if (closer.char == '~') closer.count
                else if (matchedOpener.count >= 2 && closer.count >= 2) 2
                else 1

            matchedOpener.count -= useCount
            closer.count -= useCount

            val inner = ArrayList<MarkdownInline>(closerIdx - foundOpener)
            for (k in foundOpener + 1 until closerIdx) {
                when (val t = list[k]) {
                    is Token.Node -> inner.add(t.inline)
                    is Token.TextBuf -> if (t.sb.isNotEmpty()) inner.add(MarkdownInline.Text(t.sb.toString()))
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

            // Replace (foundOpener + 1 .. closerIdx - 1) in a single O(1)-amortized clear + insert
            val removedBetween = closerIdx - foundOpener - 1
            if (removedBetween > 0) {
                list.subList(foundOpener + 1, closerIdx).clear()
            }
            list.add(foundOpener + 1, Token.Node(wrapped))
            val delta = removedBetween - 1
            closerIdx = foundOpener + 2

            // Shift any openersBottom entries past foundOpener by the removed element count
            var totalRemoved = delta
            if (closer.count == 0) {
                list.removeAt(closerIdx)
                totalRemoved++
            }
            if (matchedOpener.count == 0) {
                list.removeAt(foundOpener)
                closerIdx--
                totalRemoved++
            }
            if (totalRemoved != 0) {
                for (b in openersBottom.indices) {
                    if (openersBottom[b] > foundOpener) {
                        openersBottom[b] = (openersBottom[b] - totalRemoved).coerceAtLeast(foundOpener - 1)
                    }
                }
            }
        }

        val out = ArrayList<MarkdownInline>(list.size)
        for (t in list) {
            when (t) {
                is Token.Node -> out.add(t.inline)
                is Token.TextBuf -> if (t.sb.isNotEmpty()) out.add(MarkdownInline.Text(t.sb.toString()))
                is Token.Delim -> if (t.count > 0) out.add(MarkdownInline.Text(t.char.toString().repeat(t.count)))
                is Token.Bracket -> out.add(MarkdownInline.Text(if (t.isImage) "![" else "["))
            }
        }
        return out
    }

    private fun mergeAdjacentText(inlines: List<MarkdownInline>): List<MarkdownInline> {
        if (inlines.size <= 1) return inlines
        var needsMerge = false
        for (k in 1 until inlines.size) {
            if (inlines[k - 1] is MarkdownInline.Text && inlines[k] is MarkdownInline.Text) {
                needsMerge = true
                break
            }
        }
        if (!needsMerge) return inlines
        val out = ArrayList<MarkdownInline>(inlines.size)
        val sb = StringBuilder()
        for (item in inlines) {
            if (item is MarkdownInline.Text) {
                sb.append(item.literal)
            } else {
                if (sb.isNotEmpty()) {
                    out.add(MarkdownInline.Text(sb.toString()))
                    sb.setLength(0)
                }
                out.add(item)
            }
        }
        if (sb.isNotEmpty()) {
            out.add(MarkdownInline.Text(sb.toString()))
        }
        return out
    }

    /** Caps nested inline containers at [MAX_INLINE_DEPTH] to prevent StackOverflowError on adversarial input. */
    private fun clampInlineDepth(inlines: List<MarkdownInline>, depth: Int): List<MarkdownInline> {
        if (inlines.isEmpty()) return inlines
        if (depth >= MAX_INLINE_DEPTH) {
            val sb = StringBuilder()
            for (n in inlines) appendInlineAlt(n, sb)
            return if (sb.isEmpty()) emptyList() else listOf(MarkdownInline.Text(sb.toString()))
        }
        var changed = false
        val out = ArrayList<MarkdownInline>(inlines.size)
        for (node in inlines) {
            val mapped =
                when (node) {
                    is MarkdownInline.Emphasis -> {
                        val c = clampInlineDepth(node.children, depth + 1)
                        if (c === node.children) node else MarkdownInline.Emphasis(c)
                    }
                    is MarkdownInline.Strong -> {
                        val c = clampInlineDepth(node.children, depth + 1)
                        if (c === node.children) node else MarkdownInline.Strong(c)
                    }
                    is MarkdownInline.Strikethrough -> {
                        val c = clampInlineDepth(node.children, depth + 1)
                        if (c === node.children) node else MarkdownInline.Strikethrough(c)
                    }
                    is MarkdownInline.Link -> {
                        val c = clampInlineDepth(node.children, depth + 1)
                        if (c === node.children) node else node.copy(children = c)
                    }
                    else -> node
                }
            if (mapped !== node) changed = true
            out.add(mapped)
        }
        return if (changed) out else inlines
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
        if (start + 1 >= n || input[start + 1] == '$') return -1
        if (input[start + 1].isWhitespace()) return -1
        var i = start + 1
        while (i < n) {
            val c = input[i]
            if (c == '\\' && i + 1 < n) {
                i += 2
                continue
            }
            if (c == '`') {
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
        val n = input.length
        val limit = (start + 512).coerceAtMost(n)
        var close = -1
        var j = start + 1
        while (j < limit) {
            val c = input[j]
            if (c == '>') {
                close = j
                break
            }
            if (c.isWhitespace() || c == '<') return null
            j++
        }
        if (close <= start + 1) return null
        val content = input.substring(start + 1, close)

        // URI autolink: scheme:rest where scheme is 2..32 chars starting with letter
        val colon = content.indexOf(':')
        if (colon in 2..32 && content[0].isLetter() && content.substring(0, colon).all { it.isLetterOrDigit() || it in "+.-" }) {
            return MarkdownInline.Link(
                destination = content,
                title = null,
                children = listOf(MarkdownInline.Text(content)),
            ) to (close + 1)
        }
        // Email autolink (CommonMark §6.5 HTML5 non-normative regex)
        if ('@' in content && EMAIL_AUTOLINK_REGEX.matches(content)) {
            return MarkdownInline.Link(
                destination = "mailto:$content",
                title = null,
                children = listOf(MarkdownInline.Text(content)),
            ) to (close + 1)
        }
        return null
    }

    private fun parseHtmlBrAt(input: String, start: Int): Int =
        when {
            input.regionMatches(start, "<br>", 0, 4, ignoreCase = true) -> start + 4
            input.regionMatches(start, "<br/>", 0, 5, ignoreCase = true) -> start + 5
            input.regionMatches(start, "<br />", 0, 6, ignoreCase = true) -> start + 6
            else -> start
        }

    private fun parseGfmBareUrl(input: String, start: Int): Pair<MarkdownInline.Link, Int>? {
        val isScheme =
            input.regionMatches(start, "https://", 0, 8) ||
                input.regionMatches(start, "http://", 0, 7) ||
                input.regionMatches(start, "ftp://", 0, 6)
        val isWww = !isScheme && input.regionMatches(start, "www.", 0, 4)
        if (!isScheme && !isWww) return null
        var end = start
        val n = input.length
        while (end < n && !input[end].isWhitespace() && input[end] != '<') end++
        // Trim trailing punctuation, unbalanced `)`, and entity-like `&...;` per GFM §6.9.
        var changed = true
        while (changed && end > start) {
            changed = false
            while (end > start && input[end - 1] in "?!.,:*_~'\"") {
                end--
                changed = true
            }
            if (end > start && input[end - 1] == ')') {
                var openP = 0
                var closeP = 0
                for (k in start until end) {
                    if (input[k] == '(') openP++
                    else if (input[k] == ')') closeP++
                }
                while (end > start && input[end - 1] == ')' && closeP > openP) {
                    end--
                    closeP--
                    changed = true
                }
            }
            if (end > start && input[end - 1] == ';') {
                var amp = end - 2
                while (amp >= start && input[amp].isLetterOrDigit()) amp--
                if (amp >= start && input[amp] == '&' && amp < end - 2) {
                    end = amp
                    changed = true
                }
            }
        }
        val raw = input.substring(start, end)
        val hostPart =
            when {
                raw.startsWith("https://") -> raw.removePrefix("https://")
                raw.startsWith("http://") -> raw.removePrefix("http://")
                raw.startsWith("ftp://") -> raw.removePrefix("ftp://")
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

    /**
     * GFM §6.9 bare email autolink (`user@example.com`). Peeks back into the preceding [Token.TextBuf]
     * for the local-part and scans forward for the domain-part in O(email length).
     */
    private fun tryExtractBareEmail(
        input: String,
        atIdx: Int,
        tokens: ArrayList<Token>,
    ): Pair<MarkdownInline.Link, Int>? {
        val prevBuf = tokens.lastOrNull() as? Token.TextBuf ?: return null
        val sb = prevBuf.sb
        if (sb.isEmpty()) return null
        var localStart = sb.length
        while (localStart > 0 && isEmailLocalChar(sb[localStart - 1])) localStart--
        if (localStart == sb.length) return null
        if (localStart > 0 && !isEmailBoundaryChar(sb[localStart - 1])) return null
        val local = sb.substring(localStart)
        if (local.startsWith('.') || local.endsWith('.')) return null

        val n = input.length
        var domainEnd = atIdx + 1
        while (domainEnd < n && isEmailDomainChar(input[domainEnd])) domainEnd++
        // Trim trailing `.` per GFM §6.9
        while (domainEnd > atIdx + 1 && input[domainEnd - 1] == '.') domainEnd--
        val domain = input.substring(atIdx + 1, domainEnd)
        val lastDot = domain.lastIndexOf('.')
        if (lastDot <= 0 || lastDot >= domain.lastIndex) return null
        if (domain.startsWith('-') || domain.endsWith('-') || ".." in domain) return null
        // GFM disallows `_` in the final label of an email domain
        if ('_' in domain.substring(lastDot + 1)) return null
        // Next character must be boundary (not alphanumeric or `@`)
        if (domainEnd < n && (input[domainEnd].isLetterOrDigit() || input[domainEnd] == '@')) return null

        // Remove the consumed local-part from the preceding text buffer
        sb.setLength(localStart)
        if (sb.isEmpty()) tokens.removeAt(tokens.lastIndex)
        val email = "$local@$domain"
        return MarkdownInline.Link(
            destination = "mailto:$email",
            title = null,
            children = listOf(MarkdownInline.Text(email)),
        ) to domainEnd
    }

    private fun isEmailLocalChar(c: Char): Boolean =
        c.isLetterOrDigit() || c in "._+-"

    private fun isEmailDomainChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '.' || c == '-' || c == '_'

    private fun isEmailBoundaryChar(c: Char): Boolean =
        c.isWhitespace() || c in "(*_~[<"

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
        while (i < n && isAsciiWhitespace(input[i])) i++
        if (i >= n) return null
        if (input[i] == ')') return ParsedLinkTarget("", null, i + 1)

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
                if (c.code <= 0x20 || c.code == 0x7F) break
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
        while (i < n && isAsciiWhitespace(input[i])) i++
        if (i < n && input[i] == ')') {
            return ParsedLinkTarget(dest, null, i + 1)
        }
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
        while (i < n && isAsciiWhitespace(input[i])) i++
        if (i >= n || input[i] != ')') return null
        return ParsedLinkTarget(dest, title, i + 1)
    }

    private fun isAsciiWhitespace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C'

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

    companion object {
        private const val MAX_INLINE_DEPTH: Int = 64

        /** CommonMark §6.5 email autolink grammar. */
        private val EMAIL_AUTOLINK_REGEX =
            Regex(
                "^[a-zA-Z0-9.!#$%&'*+/=?^_`{|}~-]+@[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*$"
            )

        /** CommonMark §2.1 Unicode whitespace: category Zs (including NBSP U+00A0) or ASCII tab/LF/FF/CR. */
        internal fun isUnicodeWhitespaceCodePoint(cp: Int): Boolean =
            cp == ' '.code ||
                cp == '\t'.code ||
                cp == '\n'.code ||
                cp == '\r'.code ||
                cp == '\u000C'.code ||
                Character.getType(cp) == Character.SPACE_SEPARATOR.toInt()

        internal fun isUnicodePunctuationCodePoint(cp: Int): Boolean {
            if (cp < 128 && HtmlEntities.isAsciiPunctuation(cp.toChar())) return true
            val type = Character.getType(cp)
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

        /**
         * Closes dangling inline syntax (`**`, `*`, `~~`, `` ` ``, `$`, `[label](partial-url`) on
         * the active streaming tail paragraph so half-written tokens render cleanly without raw
         * delimiter flicker. Respects closed code spans and left-flanking rules (so `"2 * 3 + 4"`
         * never flickers italic). Never used on committed blocks or after `finish()`.
         */
        fun closeStreamingInlineTail(raw: String, options: MarkdownParserOptions): String {
            if (raw.isEmpty()) return raw
            var inCodeTicks = 0
            var inMath = false
            var openLinkBracket = -1
            var openLinkParen = -1
            val delimStack = ArrayList<String>()
            var i = 0
            val n = raw.length

            while (i < n) {
                val c = raw[i]
                if (c == '\\' && i + 1 < n) {
                    i += 2
                    continue
                }
                if (c == '`') {
                    val start = i
                    while (i < n && raw[i] == '`') i++
                    val len = i - start
                    if (inCodeTicks == 0) inCodeTicks = len
                    else if (inCodeTicks == len) inCodeTicks = 0
                    continue
                }
                if (inCodeTicks > 0) {
                    i++
                    continue
                }
                if (options.enableMath && c == '$' && !(i + 1 < n && raw[i + 1] == '$')) {
                    if (!inMath && i + 1 < n && !raw[i + 1].isWhitespace()) {
                        inMath = true
                    } else if (inMath && !raw[i - 1].isWhitespace()) {
                        inMath = false
                    }
                    i++
                    continue
                }
                if (inMath) {
                    i++
                    continue
                }
                // Track partial inline link `[label](url` outside code spans and math
                if (c == '[') {
                    openLinkBracket = i
                    openLinkParen = -1
                    i++
                    continue
                }
                if (c == ']' && openLinkBracket >= 0 && i + 1 < n && raw[i + 1] == '(') {
                    openLinkParen = i + 1
                    i += 2
                    continue
                }
                if (c == ')' && openLinkParen >= 0) {
                    openLinkBracket = -1
                    openLinkParen = -1
                    i++
                    continue
                }
                if (openLinkParen >= 0) {
                    i++
                    continue
                }
                if (c == '*' || (c == '~' && options.enableGfm && i + 1 < n && raw[i + 1] == '~')) {
                    val runStart = i
                    val marker =
                        when {
                            c == '~' -> "~~"
                            i + 1 < n && raw[i + 1] == '*' -> "**"
                            else -> "*"
                        }
                    val runEnd = runStart + marker.length
                    val beforeCp = if (runStart > 0) Character.codePointBefore(raw, runStart) else ' '.code
                    val afterCp = if (runEnd < n) Character.codePointAt(raw, runEnd) else ' '.code
                    val beforeWs = isUnicodeWhitespaceCodePoint(beforeCp)
                    val afterWs = isUnicodeWhitespaceCodePoint(afterCp)
                    val beforePunct = isUnicodePunctuationCodePoint(beforeCp)
                    val afterPunct = isUnicodePunctuationCodePoint(afterCp)
                    val leftFlanking = !afterWs && (!afterPunct || beforeWs || beforePunct)
                    val rightFlanking = !beforeWs && (!beforePunct || afterWs || afterPunct)

                    if (delimStack.lastOrNull() == marker && rightFlanking) {
                        delimStack.removeAt(delimStack.lastIndex)
                    } else if (leftFlanking) {
                        delimStack.add(marker)
                    }
                    i = runEnd
                    continue
                }
                i++
            }

            val needLinkClose = inCodeTicks == 0 && !inMath && openLinkParen >= 0
            if (inCodeTicks == 0 && !inMath && !needLinkClose && delimStack.isEmpty()) return raw

            val sb = StringBuilder(raw)
            if (inCodeTicks > 0) {
                repeat(inCodeTicks) { sb.append('`') }
            }
            if (inMath) {
                sb.append('$')
            }
            if (needLinkClose) {
                sb.append(')')
            }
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
