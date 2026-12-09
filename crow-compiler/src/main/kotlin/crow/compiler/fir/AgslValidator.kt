package crow.compiler.fir

/**
 * Pure-JVM tokenizer and structural validator for Android AGSL (`RuntimeShader`) sources.
 *
 * Intentionally lightweight (no native SkSL compiler): validates delimiter balance, AGSL
 * `main(float2)` entry point, top-level `uniform` declarations, and common GLSL-only constructs
 * rejected by Android's AGSL compiler. Designed for zero false positives and total crash safety on
 * arbitrary input.
 */
internal object AgslValidator {

    internal enum class TokenKind {
        IDENT,
        NUMBER,
        LBRACE,
        RBRACE,
        LPAREN,
        RPAREN,
        LBRACKET,
        RBRACKET,
        SEMI,
        COMMA,
        HASH,
        OTHER,
    }

    internal data class Token(
        val kind: TokenKind,
        val text: String,
        val startOffset: Int,
        val endOffset: Int,
        val line: Int,
        val column: Int,
    )

    internal enum class UniformCategory {
        FLOAT1,
        FLOAT2,
        FLOAT3,
        FLOAT4,
        FLOAT_MATRIX,
        INT1,
        INT2,
        INT3,
        INT4,
        SHADER,
        CHILD_EFFECT,
    }

    internal data class AgslUniform(
        val name: String,
        val typeName: String,
        val category: UniformCategory,
        val isArray: Boolean,
        val arraySize: Int?,
        val hasColorLayout: Boolean,
        val nameStartOffset: Int,
        val nameEndOffset: Int,
        val line: Int,
        val column: Int,
    ) {
        val isFloatBased: Boolean
            get() =
                category == UniformCategory.FLOAT1 ||
                    category == UniformCategory.FLOAT2 ||
                    category == UniformCategory.FLOAT3 ||
                    category == UniformCategory.FLOAT4 ||
                    category == UniformCategory.FLOAT_MATRIX

        val isIntBased: Boolean
            get() =
                category == UniformCategory.INT1 ||
                    category == UniformCategory.INT2 ||
                    category == UniformCategory.INT3 ||
                    category == UniformCategory.INT4

        val isSingleValue: Boolean
            get() = !isArray || arraySize == 1
    }

    internal data class AgslError(
        val message: String,
        val startOffset: Int,
        val endOffset: Int,
        val line: Int,
        val column: Int,
    )

    internal data class ValidationResult(
        val uniforms: Map<String, AgslUniform>,
        val errors: List<AgslError>,
        val hasMalformedUniform: Boolean,
    )

    internal data class TokenizeResult(
        val tokens: List<Token>,
        val errors: List<AgslError>,
    )

    private val UNIFORM_TYPES: Map<String, UniformCategory> =
        mapOf(
            "float" to UniformCategory.FLOAT1,
            "half" to UniformCategory.FLOAT1,
            "float2" to UniformCategory.FLOAT2,
            "half2" to UniformCategory.FLOAT2,
            "vec2" to UniformCategory.FLOAT2,
            "float3" to UniformCategory.FLOAT3,
            "half3" to UniformCategory.FLOAT3,
            "vec3" to UniformCategory.FLOAT3,
            "float4" to UniformCategory.FLOAT4,
            "half4" to UniformCategory.FLOAT4,
            "vec4" to UniformCategory.FLOAT4,
            "float2x2" to UniformCategory.FLOAT_MATRIX,
            "float2x3" to UniformCategory.FLOAT_MATRIX,
            "float2x4" to UniformCategory.FLOAT_MATRIX,
            "float3x2" to UniformCategory.FLOAT_MATRIX,
            "float3x3" to UniformCategory.FLOAT_MATRIX,
            "float3x4" to UniformCategory.FLOAT_MATRIX,
            "float4x2" to UniformCategory.FLOAT_MATRIX,
            "float4x3" to UniformCategory.FLOAT_MATRIX,
            "float4x4" to UniformCategory.FLOAT_MATRIX,
            "half2x2" to UniformCategory.FLOAT_MATRIX,
            "half2x3" to UniformCategory.FLOAT_MATRIX,
            "half2x4" to UniformCategory.FLOAT_MATRIX,
            "half3x2" to UniformCategory.FLOAT_MATRIX,
            "half3x3" to UniformCategory.FLOAT_MATRIX,
            "half3x4" to UniformCategory.FLOAT_MATRIX,
            "half4x2" to UniformCategory.FLOAT_MATRIX,
            "half4x3" to UniformCategory.FLOAT_MATRIX,
            "half4x4" to UniformCategory.FLOAT_MATRIX,
            "mat2" to UniformCategory.FLOAT_MATRIX,
            "mat3" to UniformCategory.FLOAT_MATRIX,
            "mat4" to UniformCategory.FLOAT_MATRIX,
            "mat2x2" to UniformCategory.FLOAT_MATRIX,
            "mat2x3" to UniformCategory.FLOAT_MATRIX,
            "mat2x4" to UniformCategory.FLOAT_MATRIX,
            "mat3x2" to UniformCategory.FLOAT_MATRIX,
            "mat3x3" to UniformCategory.FLOAT_MATRIX,
            "mat3x4" to UniformCategory.FLOAT_MATRIX,
            "mat4x2" to UniformCategory.FLOAT_MATRIX,
            "mat4x3" to UniformCategory.FLOAT_MATRIX,
            "mat4x4" to UniformCategory.FLOAT_MATRIX,
            "int" to UniformCategory.INT1,
            "short" to UniformCategory.INT1,
            "int2" to UniformCategory.INT2,
            "ivec2" to UniformCategory.INT2,
            "short2" to UniformCategory.INT2,
            "int3" to UniformCategory.INT3,
            "ivec3" to UniformCategory.INT3,
            "short3" to UniformCategory.INT3,
            "int4" to UniformCategory.INT4,
            "ivec4" to UniformCategory.INT4,
            "short4" to UniformCategory.INT4,
            "shader" to UniformCategory.SHADER,
            "colorFilter" to UniformCategory.CHILD_EFFECT,
            "blender" to UniformCategory.CHILD_EFFECT,
        )

    private val VALID_MAIN_RETURN_TYPES = setOf("half4", "float4", "vec4")
    private val VALID_MAIN_PARAM_TYPES = setOf("float2", "vec2")
    private val PRECISION_QUALIFIERS = setOf("lowp", "mediump", "highp")

    private val GLSL_ONLY_IDENTS: Map<String, String> =
        mapOf(
            "sampler2D" to
                "GLSL 'sampler2D' is not supported in AGSL; use 'uniform shader' and '.eval(coord)' instead.",
            "texture2D" to
                "GLSL 'texture2D' is not supported in AGSL; sample a 'uniform shader' with '.eval(coord)' instead.",
            "gl_FragColor" to
                "GLSL 'gl_FragColor' is not supported in AGSL; return a half4/vec4 from 'main(float2 coord)' instead.",
            "gl_FragCoord" to
                "GLSL 'gl_FragCoord' is not supported in AGSL; use the float2 coordinate parameter of 'main(float2 coord)' instead.",
        )

    private val RESERVED_KEYWORDS =
        setOf(
            "uniform",
            "const",
            "in",
            "out",
            "inout",
            "if",
            "else",
            "for",
            "while",
            "do",
            "switch",
            "case",
            "default",
            "break",
            "continue",
            "return",
            "discard",
            "struct",
            "layout",
            "void",
            "true",
            "false",
        )

    internal fun tokenize(source: String): TokenizeResult {
        val tokens = ArrayList<Token>()
        val errors = ArrayList<AgslError>()
        val n = source.length
        var i = 0
        var line = 1
        var col = 1

        while (i < n) {
            val c = source[i]
            // Whitespace
            if (c == ' ' || c == '\t' || c == '\u000C') {
                i++
                col++
                continue
            }
            if (c == '\r') {
                i++
                if (i < n && source[i] == '\n') i++
                line++
                col = 1
                continue
            }
            if (c == '\n') {
                i++
                line++
                col = 1
                continue
            }

            // Line comment //
            if (c == '/' && i + 1 < n && source[i + 1] == '/') {
                i += 2
                col += 2
                while (i < n && source[i] != '\n' && source[i] != '\r') {
                    i++
                    col++
                }
                continue
            }

            // Block comment /* ... */
            if (c == '/' && i + 1 < n && source[i + 1] == '*') {
                val startOffset = i
                val startLine = line
                val startCol = col
                i += 2
                col += 2
                var closed = false
                while (i < n) {
                    val ch = source[i]
                    if (ch == '*' && i + 1 < n && source[i + 1] == '/') {
                        i += 2
                        col += 2
                        closed = true
                        break
                    }
                    if (ch == '\r') {
                        i++
                        if (i < n && source[i] == '\n') i++
                        line++
                        col = 1
                    } else if (ch == '\n') {
                        i++
                        line++
                        col = 1
                    } else {
                        i++
                        col++
                    }
                }
                if (!closed) {
                    errors +=
                        AgslError(
                            message = "Unclosed block comment '/*'.",
                            startOffset = startOffset,
                            endOffset = (startOffset + 2).coerceAtMost(n),
                            line = startLine,
                            column = startCol,
                        )
                }
                continue
            }

            // Identifier
            if (isIdentStart(c)) {
                val start = i
                val startCol = col
                i++
                col++
                while (i < n && isIdentPart(source[i])) {
                    i++
                    col++
                }
                tokens += Token(TokenKind.IDENT, source.substring(start, i), start, i, line, startCol)
                continue
            }

            // Number literal (decimal, float, hex, scientific)
            if (isAsciiDigit(c) || (c == '.' && i + 1 < n && isAsciiDigit(source[i + 1]))) {
                val start = i
                val startCol = col
                if (c == '0' && i + 1 < n && (source[i + 1] == 'x' || source[i + 1] == 'X')) {
                    i += 2
                    col += 2
                    while (i < n && isHexDigit(source[i])) {
                        i++
                        col++
                    }
                } else {
                    while (i < n && isAsciiDigit(source[i])) {
                        i++
                        col++
                    }
                    if (i < n && source[i] == '.') {
                        i++
                        col++
                        while (i < n && isAsciiDigit(source[i])) {
                            i++
                            col++
                        }
                    }
                    if (i < n && (source[i] == 'e' || source[i] == 'E')) {
                        val expStart = i
                        val expCol = col
                        i++
                        col++
                        if (i < n && (source[i] == '+' || source[i] == '-')) {
                            i++
                            col++
                        }
                        if (i < n && isAsciiDigit(source[i])) {
                            while (i < n && isAsciiDigit(source[i])) {
                                i++
                                col++
                            }
                        } else {
                            // Not a valid exponent; backtrack before 'e'/'E'.
                            i = expStart
                            col = expCol
                        }
                    }
                }
                if (i < n && (source[i] == 'u' || source[i] == 'U' || source[i] == 'f' || source[i] == 'F' || source[i] == 'h' || source[i] == 'H')) {
                    i++
                    col++
                }
                tokens += Token(TokenKind.NUMBER, source.substring(start, i), start, i, line, startCol)
                continue
            }

            val kind =
                when (c) {
                    '{' -> TokenKind.LBRACE
                    '}' -> TokenKind.RBRACE
                    '(' -> TokenKind.LPAREN
                    ')' -> TokenKind.RPAREN
                    '[' -> TokenKind.LBRACKET
                    ']' -> TokenKind.RBRACKET
                    ';' -> TokenKind.SEMI
                    ',' -> TokenKind.COMMA
                    '#' -> TokenKind.HASH
                    else -> TokenKind.OTHER
                }
            tokens += Token(kind, c.toString(), i, i + 1, line, col)
            i++
            col++
        }

        return TokenizeResult(tokens, errors)
    }

    internal fun validate(source: String): ValidationResult {
        val tokResult = tokenize(source)
        val tokens = tokResult.tokens
        val errors = ArrayList<AgslError>(tokResult.errors)
        val uniforms = LinkedHashMap<String, AgslUniform>()
        var hasMalformedUniform = false

        // 1. Delimiter balance check.
        val hasDelimiterError = checkDelimiters(tokens, errors)

        // 2. Token-wide GLSL-only construct check (deduplicated per construct).
        val reportedGlsl = HashSet<String>()
        for (idx in tokens.indices) {
            val tok = tokens[idx]
            if (tok.kind == TokenKind.HASH && idx + 1 < tokens.size) {
                val next = tokens[idx + 1]
                if (next.kind == TokenKind.IDENT && next.text == "version" && next.line == tok.line) {
                    if (reportedGlsl.add("#version")) {
                        errors +=
                            AgslError(
                                message = "GLSL '#version' directive is not supported in AGSL; remove it.",
                                startOffset = tok.startOffset,
                                endOffset = next.endOffset,
                                line = tok.line,
                                column = tok.column,
                            )
                    }
                }
            } else if (tok.kind == TokenKind.IDENT) {
                val msg = GLSL_ONLY_IDENTS[tok.text]
                if (msg != null && reportedGlsl.add(tok.text)) {
                    errors +=
                        AgslError(
                            message = msg,
                            startOffset = tok.startOffset,
                            endOffset = tok.endOffset,
                            line = tok.line,
                            column = tok.column,
                        )
                }
            }
        }

        // 3. Top-level scan (brace depth 0): uniforms, GLSL top-level qualifiers, and `main`.
        var braceDepth = 0
        var parenDepth = 0
        var atTopLevelStmtStart = true
        var foundValidMain = false
        var sawAnyMainDef = false
        var idx = 0

        while (idx < tokens.size) {
            val tok = tokens[idx]
            if (braceDepth > 0 || parenDepth > 0) {
                when (tok.kind) {
                    TokenKind.LBRACE -> braceDepth++
                    TokenKind.RBRACE -> {
                        braceDepth = (braceDepth - 1).coerceAtLeast(0)
                        if (braceDepth == 0 && parenDepth == 0) atTopLevelStmtStart = true
                    }
                    TokenKind.LPAREN -> parenDepth++
                    TokenKind.RPAREN -> parenDepth = (parenDepth - 1).coerceAtLeast(0)
                    else -> Unit
                }
                idx++
                continue
            }

            // At braceDepth == 0 && parenDepth == 0.
            if (tok.kind == TokenKind.HASH) {
                val hashLine = tok.line
                while (idx < tokens.size && tokens[idx].line == hashLine) idx++
                atTopLevelStmtStart = true
                continue
            }
            if (tok.kind == TokenKind.SEMI) {
                atTopLevelStmtStart = true
                idx++
                continue
            }
            if (tok.kind == TokenKind.LBRACE) {
                braceDepth++
                atTopLevelStmtStart = false
                idx++
                continue
            }
            if (tok.kind == TokenKind.LPAREN) {
                parenDepth++
                atTopLevelStmtStart = false
                idx++
                continue
            }

            if (atTopLevelStmtStart && tok.kind == TokenKind.IDENT) {
                // GLSL top-level `precision lowp|mediump|highp ...`
                if (
                    tok.text == "precision" &&
                        idx + 1 < tokens.size &&
                        tokens[idx + 1].kind == TokenKind.IDENT &&
                        tokens[idx + 1].text in PRECISION_QUALIFIERS
                ) {
                    if (reportedGlsl.add("precision")) {
                        errors +=
                            AgslError(
                                message =
                                    "GLSL 'precision' qualifier is not supported in AGSL; use 'half' or 'float' types instead.",
                                startOffset = tok.startOffset,
                                endOffset = tokens[idx + 1].endOffset,
                                line = tok.line,
                                column = tok.column,
                            )
                    }
                    idx = skipToSemiOrBrace(tokens, idx + 1)
                    atTopLevelStmtStart = true
                    continue
                }

                // GLSL top-level `varying` / `attribute`
                if (tok.text == "varying" || tok.text == "attribute") {
                    if (reportedGlsl.add(tok.text)) {
                        errors +=
                            AgslError(
                                message = "GLSL '${tok.text}' qualifier is not supported in AGSL.",
                                startOffset = tok.startOffset,
                                endOffset = tok.endOffset,
                                line = tok.line,
                                column = tok.column,
                            )
                    }
                    idx = skipToSemiOrBrace(tokens, idx + 1)
                    atTopLevelStmtStart = true
                    continue
                }

                // `layout(...) uniform ...` or `uniform ...`
                if (tok.text == "layout" || tok.text == "uniform") {
                    val parsed = parseUniformDeclaration(tokens, idx, uniforms, errors, reportedGlsl)
                    if (parsed != null) {
                        if (parsed.malformed) hasMalformedUniform = true
                        idx = parsed.nextIndex
                        atTopLevelStmtStart = true
                        continue
                    }
                }

                // Potential function definition: `<retType> main ( ... ) {`
                if (
                    idx + 2 < tokens.size &&
                        tokens[idx + 1].kind == TokenKind.IDENT &&
                        tokens[idx + 1].text == "main" &&
                        tokens[idx + 2].kind == TokenKind.LPAREN
                ) {
                    val mainTok = tokens[idx + 1]
                    val closeParen = findMatchingParen(tokens, idx + 2)
                    if (closeParen != -1) {
                        val afterParen = tokens.getOrNull(closeParen + 1)
                        if (afterParen?.kind == TokenKind.LBRACE) {
                            sawAnyMainDef = true
                            val valid =
                                validateMainSignature(
                                    retType = tok,
                                    mainTok = mainTok,
                                    params = tokens.subList(idx + 3, closeParen),
                                    errors = errors,
                                )
                            if (valid) foundValidMain = true
                            idx = closeParen + 1 // let loop enter `{`
                            atTopLevelStmtStart = false
                            continue
                        }
                    }
                }
            }

            atTopLevelStmtStart = false
            idx++
        }

        // 4. Missing `main` check.
        if (!foundValidMain && !sawAnyMainDef) {
            val hasMainTokenAnywhere = tokens.any { it.kind == TokenKind.IDENT && it.text == "main" }
            if (!hasDelimiterError || !hasMainTokenAnywhere) {
                val anchor = tokens.firstOrNull()
                errors +=
                    AgslError(
                        message =
                            "Missing AGSL entry point: expected 'half4 main(float2 coord)' (or 'vec4 main(vec2 coord)').",
                        startOffset = anchor?.startOffset ?: 0,
                        endOffset = anchor?.endOffset ?: 0,
                        line = anchor?.line ?: 1,
                        column = anchor?.column ?: 1,
                    )
            }
        }

        return ValidationResult(
            uniforms = uniforms,
            errors = errors,
            hasMalformedUniform = hasMalformedUniform,
        )
    }

    private fun checkDelimiters(tokens: List<Token>, errors: MutableList<AgslError>): Boolean {
        val stack = ArrayDeque<Token>()
        var hadError = false

        fun expectedCloser(open: TokenKind): String =
            when (open) {
                TokenKind.LBRACE -> "}"
                TokenKind.LPAREN -> ")"
                TokenKind.LBRACKET -> "]"
                else -> ""
            }

        fun matchingOpener(close: TokenKind): TokenKind =
            when (close) {
                TokenKind.RBRACE -> TokenKind.LBRACE
                TokenKind.RPAREN -> TokenKind.LPAREN
                TokenKind.RBRACKET -> TokenKind.LBRACKET
                else -> TokenKind.OTHER
            }

        for (tok in tokens) {
            when (tok.kind) {
                TokenKind.LBRACE,
                TokenKind.LPAREN,
                TokenKind.LBRACKET -> stack.addLast(tok)
                TokenKind.RBRACE,
                TokenKind.RPAREN,
                TokenKind.RBRACKET -> {
                    val openerKind = matchingOpener(tok.kind)
                    if (stack.isEmpty()) {
                        hadError = true
                        errors +=
                            AgslError(
                                message = "Unmatched '${tok.text}'.",
                                startOffset = tok.startOffset,
                                endOffset = tok.endOffset,
                                line = tok.line,
                                column = tok.column,
                            )
                    } else if (stack.last().kind == openerKind) {
                        stack.removeLast()
                    } else {
                        hadError = true
                        val top = stack.last()
                        errors +=
                            AgslError(
                                message =
                                    "Mismatched '${tok.text}': expected '${expectedCloser(top.kind)}' to match '${top.text}' at line ${top.line}:${top.column}.",
                                startOffset = tok.startOffset,
                                endOffset = tok.endOffset,
                                line = tok.line,
                                column = tok.column,
                            )
                        // If a matching opener exists deeper on the stack, unwind to it to limit cascade.
                        val matchIdx = stack.indexOfLast { it.kind == openerKind }
                        if (matchIdx >= 0) {
                            while (stack.size > matchIdx) stack.removeLast()
                        }
                    }
                }
                else -> Unit
            }
        }

        while (stack.isNotEmpty()) {
            val open = stack.removeLast()
            hadError = true
            errors +=
                AgslError(
                    message = "Unclosed '${open.text}' (missing '${expectedCloser(open.kind)}').",
                    startOffset = open.startOffset,
                    endOffset = open.endOffset,
                    line = open.line,
                    column = open.column,
                )
        }
        return hadError
    }

    private data class UniformParseResult(val nextIndex: Int, val malformed: Boolean)

    private fun parseUniformDeclaration(
        tokens: List<Token>,
        startIdx: Int,
        uniforms: MutableMap<String, AgslUniform>,
        errors: MutableList<AgslError>,
        reportedGlsl: Set<String>,
    ): UniformParseResult? {
        var i = startIdx
        var hasColorLayout = false

        if (tokens[i].text == "layout") {
            if (i + 1 >= tokens.size || tokens[i + 1].kind != TokenKind.LPAREN) return null
            val closeParen = findMatchingParen(tokens, i + 1)
            if (closeParen == -1) return null
            for (k in (i + 2) until closeParen) {
                if (tokens[k].kind == TokenKind.IDENT && tokens[k].text == "color") {
                    hasColorLayout = true
                }
            }
            val afterLayout = closeParen + 1
            if (
                afterLayout >= tokens.size ||
                    tokens[afterLayout].kind != TokenKind.IDENT ||
                    tokens[afterLayout].text != "uniform"
            ) {
                return null
            }
            i = afterLayout
        }

        val uniformTok = tokens[i]
        i++ // consume `uniform`

        // Expect uniform type identifier.
        val typeTok = tokens.getOrNull(i)
        if (typeTok == null || typeTok.kind != TokenKind.IDENT) {
            val anchor = typeTok ?: uniformTok
            errors +=
                AgslError(
                    message = "Malformed uniform declaration: expected AGSL type after 'uniform'.",
                    startOffset = anchor.startOffset,
                    endOffset = anchor.endOffset,
                    line = anchor.line,
                    column = anchor.column,
                )
            return UniformParseResult(recoverAfterMalformedUniform(tokens, i), malformed = true)
        }

        val category = UNIFORM_TYPES[typeTok.text]
        if (category == null) {
            // Don't double-report `sampler2D` (already flagged by GLSL-only check).
            if (typeTok.text !in reportedGlsl) {
                errors +=
                    AgslError(
                        message = "Unsupported AGSL uniform type '${typeTok.text}'.",
                        startOffset = typeTok.startOffset,
                        endOffset = typeTok.endOffset,
                        line = typeTok.line,
                        column = typeTok.column,
                    )
            }
            return UniformParseResult(recoverAfterMalformedUniform(tokens, i + 1), malformed = true)
        }
        i++ // consume type

        // Optional type-side array syntax: `uniform float4[8] rects;`
        var typeIsArray = false
        var typeArraySize: Int? = null
        if (i < tokens.size && tokens[i].kind == TokenKind.LBRACKET) {
            val arr = parseArrayBracket(tokens, i, errors)
            if (arr == null) {
                return UniformParseResult(recoverAfterMalformedUniform(tokens, i + 1), malformed = true)
            }
            typeIsArray = true
            typeArraySize = arr.size
            i = arr.nextIndex
        }

        // One or more comma-separated declarators: `name [ [N] ] (, name [ [N] ])* ;`
        var lastAnchor: Token = typeTok

        while (true) {
            val nameTok = tokens.getOrNull(i)
            if (nameTok == null || nameTok.kind != TokenKind.IDENT || nameTok.text in RESERVED_KEYWORDS) {
                val anchor = nameTok ?: lastAnchor
                errors +=
                    AgslError(
                        message =
                            "Malformed uniform declaration: expected uniform name after '${lastAnchor.text}'.",
                        startOffset = anchor.startOffset,
                        endOffset = anchor.endOffset,
                        line = anchor.line,
                        column = anchor.column,
                    )
                return UniformParseResult(recoverAfterMalformedUniform(tokens, i), malformed = true)
            }
            i++
            lastAnchor = nameTok

            var declIsArray = typeIsArray
            var declArraySize = typeArraySize
            if (i < tokens.size && tokens[i].kind == TokenKind.LBRACKET) {
                val arr = parseArrayBracket(tokens, i, errors)
                if (arr == null) {
                    return UniformParseResult(
                        recoverAfterMalformedUniform(tokens, i + 1),
                        malformed = true,
                    )
                }
                declIsArray = true
                declArraySize = arr.size
                i = arr.nextIndex
            }

            if (nameTok.text in uniforms) {
                errors +=
                    AgslError(
                        message = "Duplicate AGSL uniform declaration '${nameTok.text}'.",
                        startOffset = nameTok.startOffset,
                        endOffset = nameTok.endOffset,
                        line = nameTok.line,
                        column = nameTok.column,
                    )
            } else {
                uniforms[nameTok.text] =
                    AgslUniform(
                        name = nameTok.text,
                        typeName = typeTok.text,
                        category = category,
                        isArray = declIsArray,
                        arraySize = declArraySize,
                        hasColorLayout = hasColorLayout,
                        nameStartOffset = nameTok.startOffset,
                        nameEndOffset = nameTok.endOffset,
                        line = nameTok.line,
                        column = nameTok.column,
                    )
            }

            val next = tokens.getOrNull(i)
            when {
                next == null -> {
                    errors +=
                        AgslError(
                            message =
                                "Malformed uniform declaration '${nameTok.text}': missing terminating ';'.",
                            startOffset = nameTok.startOffset,
                            endOffset = nameTok.endOffset,
                            line = nameTok.line,
                            column = nameTok.column,
                        )
                    return UniformParseResult(i, malformed = true)
                }
                next.kind == TokenKind.COMMA -> {
                    i++
                    continue
                }
                next.kind == TokenKind.SEMI -> {
                    i++
                    return UniformParseResult(i, malformed = false)
                }
                next.kind == TokenKind.OTHER && next.text == "=" -> {
                    errors +=
                        AgslError(
                            message =
                                "AGSL uniform '${nameTok.text}' cannot have an initializer; set its value from Kotlin instead.",
                            startOffset = next.startOffset,
                            endOffset = next.endOffset,
                            line = next.line,
                            column = next.column,
                        )
                    return UniformParseResult(
                        recoverAfterMalformedUniform(tokens, i + 1),
                        malformed = true,
                    )
                }
                else -> {
                    errors +=
                        AgslError(
                            message =
                                "Malformed uniform declaration '${nameTok.text}': expected ';' before '${next.text}'.",
                            startOffset = nameTok.startOffset,
                            endOffset = nameTok.endOffset,
                            line = nameTok.line,
                            column = nameTok.column,
                        )
                    // Do not consume `next` so a following `uniform` or `half4 main` is still parsed.
                    return UniformParseResult(i, malformed = true)
                }
            }
        }
    }

    private data class ArrayBracketResult(val size: Int?, val nextIndex: Int)

    private fun parseArrayBracket(
        tokens: List<Token>,
        lbracketIdx: Int,
        errors: MutableList<AgslError>,
    ): ArrayBracketResult? {
        var i = lbracketIdx + 1
        var depth = 1
        val inner = ArrayList<Token>()
        while (i < tokens.size && depth > 0) {
            val t = tokens[i]
            when (t.kind) {
                TokenKind.LBRACKET -> {
                    depth++
                    inner += t
                }
                TokenKind.RBRACKET -> {
                    depth--
                    if (depth > 0) inner += t
                }
                else -> inner += t
            }
            i++
        }
        if (depth != 0) {
            // Unclosed '[' already reported by checkDelimiters.
            return null
        }
        if (inner.isEmpty()) {
            val lb = tokens[lbracketIdx]
            errors +=
                AgslError(
                    message = "AGSL uniform array requires an explicit positive length (e.g. '[8]').",
                    startOffset = lb.startOffset,
                    endOffset = lb.endOffset,
                    line = lb.line,
                    column = lb.column,
                )
            return null
        }
        val size =
            if (inner.size == 1 && inner[0].kind == TokenKind.NUMBER) {
                parsePositiveInt(inner[0].text)
            } else {
                null
            }
        if (inner.size == 1 && inner[0].kind == TokenKind.NUMBER && size != null && size <= 0) {
            val num = inner[0]
            errors +=
                AgslError(
                    message = "AGSL uniform array length must be positive, got '${num.text}'.",
                    startOffset = num.startOffset,
                    endOffset = num.endOffset,
                    line = num.line,
                    column = num.column,
                )
            return null
        }
        return ArrayBracketResult(size = size, nextIndex = i)
    }

    private fun parsePositiveInt(text: String): Int? {
        val cleaned = text.trimEnd('u', 'U')
        return if (cleaned.startsWith("0x", ignoreCase = true)) {
            cleaned.substring(2).toIntOrNull(16)
        } else {
            cleaned.toIntOrNull(10)
        }
    }

    private fun recoverAfterMalformedUniform(tokens: List<Token>, fromIdx: Int): Int {
        var i = fromIdx
        while (i < tokens.size) {
            val t = tokens[i]
            if (t.kind == TokenKind.SEMI) return i + 1
            if (t.kind == TokenKind.LBRACE) return i
            if (t.kind == TokenKind.IDENT && (t.text == "uniform" || t.text == "layout")) {
                return i
            }
            i++
        }
        return i
    }

    private fun validateMainSignature(
        retType: Token,
        mainTok: Token,
        params: List<Token>,
        errors: MutableList<AgslError>,
    ): Boolean {
        if (retType.text == "void") {
            errors +=
                AgslError(
                    message =
                        "GLSL 'void main(...)' is not valid in AGSL; declare 'half4 main(float2 coord)' instead.",
                    startOffset = retType.startOffset,
                    endOffset = mainTok.endOffset,
                    line = retType.line,
                    column = retType.column,
                )
            return false
        }
        if (retType.text !in VALID_MAIN_RETURN_TYPES) {
            errors +=
                AgslError(
                    message =
                        "Invalid AGSL main() return type '${retType.text}'; expected 'half4', 'float4', or 'vec4'.",
                    startOffset = retType.startOffset,
                    endOffset = retType.endOffset,
                    line = retType.line,
                    column = retType.column,
                )
            return false
        }

        // Expect exactly 1 parameter: [in] (float2|vec2) [name]
        if (params.isEmpty() || params.any { it.kind == TokenKind.COMMA }) {
            errors +=
                AgslError(
                    message =
                        "AGSL RuntimeShader 'main' must take a single 'float2' (or 'vec2') coordinate parameter, e.g. 'half4 main(float2 coord)'.",
                    startOffset = mainTok.startOffset,
                    endOffset = mainTok.endOffset,
                    line = mainTok.line,
                    column = mainTok.column,
                )
            return false
        }
        var pIdx = 0
        if (params[pIdx].kind == TokenKind.IDENT && params[pIdx].text == "in") {
            pIdx++
        }
        val paramType = params.getOrNull(pIdx)
        val remaining = params.size - pIdx
        val validParam =
            paramType != null &&
                paramType.kind == TokenKind.IDENT &&
                paramType.text in VALID_MAIN_PARAM_TYPES &&
                (remaining == 1 || (remaining == 2 && params[pIdx + 1].kind == TokenKind.IDENT))
        if (!validParam) {
            val anchor = paramType ?: mainTok
            errors +=
                AgslError(
                    message =
                        "AGSL RuntimeShader 'main' must take a single 'float2' (or 'vec2') coordinate parameter, e.g. 'half4 main(float2 coord)'.",
                    startOffset = anchor.startOffset,
                    endOffset = anchor.endOffset,
                    line = anchor.line,
                    column = anchor.column,
                )
            return false
        }
        return true
    }

    private fun findMatchingParen(tokens: List<Token>, lparenIdx: Int): Int {
        var depth = 0
        for (i in lparenIdx until tokens.size) {
            when (tokens[i].kind) {
                TokenKind.LPAREN -> depth++
                TokenKind.RPAREN -> {
                    depth--
                    if (depth == 0) return i
                }
                else -> Unit
            }
        }
        return -1
    }

    private fun skipToSemiOrBrace(tokens: List<Token>, fromIdx: Int): Int {
        var i = fromIdx
        while (i < tokens.size) {
            if (tokens[i].kind == TokenKind.SEMI) return i + 1
            if (tokens[i].kind == TokenKind.LBRACE) return i
            i++
        }
        return i
    }

    private fun isIdentStart(c: Char): Boolean =
        (c in 'a'..'z') || (c in 'A'..'Z') || c == '_'

    private fun isIdentPart(c: Char): Boolean = isIdentStart(c) || isAsciiDigit(c)

    private fun isAsciiDigit(c: Char): Boolean = c in '0'..'9'

    private fun isHexDigit(c: Char): Boolean =
        isAsciiDigit(c) || (c in 'a'..'f') || (c in 'A'..'F')
}
