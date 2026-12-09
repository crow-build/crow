package crow.compiler.fir

import crow.compiler.fir.AgslValidator.AgslUniform
import crow.compiler.fir.AgslValidator.UniformCategory
import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.KtLightSourceElement
import org.jetbrains.kotlin.KtPsiSourceElement
import org.jetbrains.kotlin.KtRealSourceElementKind
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.KtSourceElementOffsetStrategy
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.containingClassLookupTag
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.declarations.utils.isConst
import org.jetbrains.kotlin.fir.declarations.utils.modality
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirStringConcatenationCall
import org.jetbrains.kotlin.fir.expressions.FirThisReceiverExpression
import org.jetbrains.kotlin.fir.expressions.resolvedArgumentMapping
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.text

/**
 * K2 FIR checker (`CR4001`–`CR4005`) validating compile-time constant AGSL shaders passed to
 * `crow.ui.ShaderBrush(...)` and `Modifier.contentShader(...)` along with uniform bindings in their
 * `ShaderUniforms.() -> Unit` lambdas.
 */
internal object AgslShaderChecker : FirFunctionCallChecker(MppCheckerKind.Common) {

    private val UI_PKG = FqName("crow.ui")
    private val SHADER_BRUSH_CLASS_ID = ClassId(UI_PKG, Name.identifier("ShaderBrush"))
    private val SHADER_UNIFORMS_CLASS_ID = ClassId(UI_PKG, Name.identifier("ShaderUniforms"))
    private val CONTENT_SHADER_CALLABLE_ID = CallableId(UI_PKG, Name.identifier("contentShader"))

    private val TRIM_INDENT_CALLABLE_ID = CallableId(FqName("kotlin.text"), Name.identifier("trimIndent"))
    private val TRIM_MARGIN_CALLABLE_ID = CallableId(FqName("kotlin.text"), Name.identifier("trimMargin"))
    private val STRING_PLUS_CALLABLE_ID =
        CallableId(ClassId(FqName("kotlin"), Name.identifier("String")), Name.identifier("plus"))

    private val SETTER_NAMES: Set<String> =
        setOf(
            "float",
            "float2",
            "float3",
            "float4",
            "floatArray",
            "int",
            "int2",
            "int3",
            "int4",
            "intArray",
            "color",
        )

    private val BENIGN_UNIFORM_PROPERTIES: Set<String> = setOf("width", "height")
    private val BENIGN_UNIFORM_METHODS: Set<String> = setOf("equals", "hashCode", "toString")

    internal data class EvaluatedString(
        val value: String,
        val charOffsets: IntArray,
        val baseSource: KtSourceElement?,
    )

    private data class SetterCall(
        val setterName: String,
        val uniformName: String,
        val source: KtSourceElement?,
    )

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        val callee = expression.calleeReference.toResolvedCallableSymbol() ?: return
        val isShaderBrush =
            callee is FirConstructorSymbol &&
                callee.containingClassLookupTag()?.classId == SHADER_BRUSH_CLASS_ID
        val isContentShader = !isShaderBrush && callee.callableId == CONTENT_SHADER_CALLABLE_ID
        if (!isShaderBrush && !isContentShader) return

        val argMapping = expression.resolvedArgumentMapping ?: return
        var agslArg: FirExpression? = null
        var contentUniformArg: FirExpression? = null
        var uniformsArg: FirExpression? = null
        for ((argExpr, param) in argMapping) {
            when (param.name.asString()) {
                "agsl" -> agslArg = argExpr
                "contentUniform" -> contentUniformArg = argExpr
                "uniforms" -> uniformsArg = argExpr
            }
        }
        val rawAgslArg = agslArg ?: return
        val callSource = expression.source
        val evaluatedAgsl = evalConstString(rawAgslArg, context, callSource, HashSet()) ?: return

        val validation = AgslValidator.validate(evaluatedAgsl.value)

        // CR4001: Structural / syntax errors inside the AGSL source.
        for (err in validation.errors) {
            val mappedSource =
                mapAgslSpanToSource(evaluatedAgsl, err.startOffset, err.endOffset)
                    ?: unwrapArgument(rawAgslArg).source
                    ?: expression.source
            reporter.reportOn(
                mappedSource,
                CrowErrors.CR4001_INVALID_AGSL,
                "AGSL error (line ${err.line}:${err.column}): ${err.message}",
            )
        }

        // CR4001 (contentShader): require `uniform shader <contentUniform>;` when name is known.
        val contentUniformName: String? =
            if (!isContentShader) {
                null
            } else if (contentUniformArg == null) {
                "content"
            } else {
                evalConstString(contentUniformArg, context, callSource, HashSet())?.value
            }

        if (isContentShader && contentUniformName != null && !validation.hasMalformedUniform) {
            val contentDecl = validation.uniforms[contentUniformName]
            val targetSource = contentUniformArg?.let(::unwrapArgument)?.source ?: expression.source
            if (contentDecl == null) {
                reporter.reportOn(
                    targetSource,
                    CrowErrors.CR4001_INVALID_AGSL,
                    "Modifier.contentShader requires 'uniform shader $contentUniformName;' in the AGSL source, but no uniform named '$contentUniformName' was declared.",
                )
            } else if (contentDecl.category != UniformCategory.SHADER || contentDecl.isArray) {
                val foundDesc =
                    if (contentDecl.isArray) "${contentDecl.typeName}[]" else contentDecl.typeName
                reporter.reportOn(
                    targetSource,
                    CrowErrors.CR4001_INVALID_AGSL,
                    "Modifier.contentShader requires '$contentUniformName' to be declared as 'uniform shader $contentUniformName;', found '$foundDesc'.",
                )
            }
        }

        // Inspect `uniforms { ... }` lambda (if omitted, default `{}` sets no uniforms).
        val setterCalls = ArrayList<SetterCall>()
        val assignedUniforms = HashSet<String>()
        var canCheckUnused = true
        var sawOpaqueUniformAccess = false

        if (uniformsArg != null) {
            val unwrappedUniforms = unwrapArgument(uniformsArg)
            if (unwrappedUniforms is FirAnonymousFunctionExpression) {
                val body = unwrappedUniforms.anonymousFunction.body
                if (body != null) {
                    val inspection = inspectUniformsLambda(body, context, callSource)
                    setterCalls.addAll(inspection.setterCalls)
                    assignedUniforms.addAll(inspection.assignedUniforms)
                    sawOpaqueUniformAccess = inspection.sawOpaqueAccess
                }
            } else {
                // Indirect lambda reference (e.g. `uniforms = myBlock`): skip uniform checks.
                canCheckUnused = false
            }
        }

        // CR4002 / CR4003 / CR4004: Validate each constant-name setter call.
        for (call in setterCalls) {
            val decl = validation.uniforms[call.uniformName]
            if (decl == null) {
                if (!validation.hasMalformedUniform) {
                    val hint =
                        if (validation.uniforms.isEmpty()) {
                            "This shader declares no uniforms."
                        } else {
                            "Declared uniforms: ${validation.uniforms.keys.joinToString(", ")}."
                        }
                    reporter.reportOn(
                        call.source ?: expression.source,
                        CrowErrors.CR4002_UNKNOWN_AGSL_UNIFORM,
                        call.uniformName,
                        hint,
                    )
                }
                continue
            }

            if (!isSetterCompatible(call.setterName, decl)) {
                val declaredType =
                    when {
                        decl.isArray && decl.arraySize != null -> "${decl.typeName}[${decl.arraySize}]"
                        decl.isArray -> "${decl.typeName}[]"
                        else -> decl.typeName
                    }
                val suggestion = suggestedSetterFor(decl)
                val detail =
                    "'${call.setterName}(...)' cannot bind AGSL uniform of type '$declaredType'" +
                        if (suggestion != null) " (use '$suggestion(...)')." else "."
                reporter.reportOn(
                    call.source ?: expression.source,
                    CrowErrors.CR4003_AGSL_UNIFORM_TYPE_MISMATCH,
                    call.uniformName,
                    detail,
                )
                continue
            }

            if (
                call.setterName == "color" &&
                    !decl.hasColorLayout &&
                    !context.isSuppressed("CR4004")
            ) {
                reporter.reportOn(
                    call.source ?: expression.source,
                    CrowErrors.CR4004_AGSL_COLOR_MISSING_LAYOUT,
                    decl.name,
                    decl.typeName,
                )
            }
        }

        // CR4005: Declared uniforms never set in the uniforms block.
        if (
            !validation.hasMalformedUniform &&
                canCheckUnused &&
                !sawOpaqueUniformAccess &&
                !context.isSuppressed("CR4005")
        ) {
            val reportSource = uniformsArg?.let(::unwrapArgument)?.source ?: expression.source
            for (decl in validation.uniforms.values) {
                if (
                    isShaderBrush &&
                        decl.name == "uTime" &&
                        decl.category == UniformCategory.FLOAT1 &&
                        decl.isSingleValue
                ) {
                    continue
                }
                if (
                    isContentShader &&
                        contentUniformName != null &&
                        decl.name == contentUniformName &&
                        decl.category == UniformCategory.SHADER &&
                        !decl.isArray
                ) {
                    continue
                }
                if (decl.name !in assignedUniforms) {
                    val typeDesc =
                        when {
                            decl.isArray && decl.arraySize != null ->
                                "${decl.typeName}[${decl.arraySize}], line ${decl.line}"
                            decl.isArray -> "${decl.typeName}[], line ${decl.line}"
                            else -> "${decl.typeName}, line ${decl.line}"
                        }
                    reporter.reportOn(
                        reportSource,
                        CrowErrors.CR4005_UNUSED_AGSL_UNIFORM,
                        decl.name,
                        typeDesc,
                    )
                }
            }
        }
    }

    private data class UniformsInspection(
        val setterCalls: List<SetterCall>,
        val assignedUniforms: Set<String>,
        val sawOpaqueAccess: Boolean,
    )

    private fun inspectUniformsLambda(
        body: FirElement,
        context: CheckerContext,
        callSource: KtSourceElement?,
    ): UniformsInspection {
        val calls = ArrayList<SetterCall>()
        val assigned = HashSet<String>()
        var sawOpaque = false
        val benignThisReceivers = HashSet<FirElement>()
        val session = context.session

        body.accept(
            object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    if (element is FirFunctionCall) {
                        val callee = element.calleeReference.toResolvedCallableSymbol()
                        // Do not descend into nested ShaderBrush/contentShader calls; they validate themselves.
                        val isNestedShaderCall =
                            (callee is FirConstructorSymbol &&
                                callee.containingClassLookupTag()?.classId == SHADER_BRUSH_CLASS_ID) ||
                                callee?.callableId == CONTENT_SHADER_CALLABLE_ID
                        if (isNestedShaderCall) return

                        val dispatchType =
                            element.dispatchReceiver?.resolvedType?.fullyExpandedType(session)?.classId
                        val extType =
                            element.extensionReceiver?.resolvedType?.fullyExpandedType(session)?.classId
                        val name = callee?.callableId?.callableName?.asString()

                        if (dispatchType == SHADER_UNIFORMS_CLASS_ID) {
                            if (name != null && name in SETTER_NAMES) {
                                element.dispatchReceiver?.let(benignThisReceivers::add)
                                val nameArg =
                                    element.resolvedArgumentMapping
                                        ?.entries
                                        ?.firstOrNull { (_, p) -> p.name.asString() == "name" }
                                        ?.key
                                        ?: element.argumentList.arguments.firstOrNull()
                                val evalName =
                                    nameArg?.let { evalConstString(it, context, callSource, HashSet()) }
                                if (evalName != null) {
                                    calls += SetterCall(name, evalName.value, element.source)
                                    assigned += evalName.value
                                } else {
                                    sawOpaque = true
                                }
                            } else if (name in BENIGN_UNIFORM_METHODS) {
                                element.dispatchReceiver?.let(benignThisReceivers::add)
                            } else {
                                sawOpaque = true
                            }
                        } else if (extType == SHADER_UNIFORMS_CLASS_ID) {
                            sawOpaque = true
                        }
                    } else if (element is FirPropertyAccessExpression) {
                        val dispatchType =
                            element.dispatchReceiver?.resolvedType?.fullyExpandedType(session)?.classId
                        val propName =
                            element.calleeReference
                                .toResolvedCallableSymbol()
                                ?.callableId
                                ?.callableName
                                ?.asString()
                        if (
                            dispatchType == SHADER_UNIFORMS_CLASS_ID &&
                                propName in BENIGN_UNIFORM_PROPERTIES
                        ) {
                            element.dispatchReceiver?.let(benignThisReceivers::add)
                        }
                    } else if (element is FirThisReceiverExpression) {
                        val thisType = element.resolvedType.fullyExpandedType(session).classId
                        if (thisType == SHADER_UNIFORMS_CLASS_ID && element !in benignThisReceivers) {
                            sawOpaque = true
                        }
                    }
                    element.acceptChildren(this)
                }
            }
        )

        return UniformsInspection(calls, assigned, sawOpaque)
    }

    private fun isSetterCompatible(setterName: String, decl: AgslUniform): Boolean =
        when (setterName) {
            "float" -> decl.category == UniformCategory.FLOAT1 && decl.isSingleValue
            "float2" -> decl.category == UniformCategory.FLOAT2 && decl.isSingleValue
            "float3" -> decl.category == UniformCategory.FLOAT3 && decl.isSingleValue
            "float4" -> decl.category == UniformCategory.FLOAT4 && decl.isSingleValue
            "floatArray" -> decl.isFloatBased
            "int" -> decl.category == UniformCategory.INT1 && decl.isSingleValue
            "int2" -> decl.category == UniformCategory.INT2 && decl.isSingleValue
            "int3" -> decl.category == UniformCategory.INT3 && decl.isSingleValue
            "int4" -> decl.category == UniformCategory.INT4 && decl.isSingleValue
            "intArray" -> decl.isIntBased
            "color" -> decl.category == UniformCategory.FLOAT4 && decl.isSingleValue
            else -> true
        }

    private fun suggestedSetterFor(decl: AgslUniform): String? {
        if (decl.isArray && decl.arraySize != 1) {
            return when {
                decl.isFloatBased -> "floatArray"
                decl.isIntBased -> "intArray"
                else -> null
            }
        }
        return when (decl.category) {
            UniformCategory.FLOAT1 -> "float"
            UniformCategory.FLOAT2 -> "float2"
            UniformCategory.FLOAT3 -> "float3"
            UniformCategory.FLOAT4 -> if (decl.hasColorLayout) "color" else "float4"
            UniformCategory.FLOAT_MATRIX -> "floatArray"
            UniformCategory.INT1 -> "int"
            UniformCategory.INT2 -> "int2"
            UniformCategory.INT3 -> "int3"
            UniformCategory.INT4 -> "int4"
            UniformCategory.SHADER,
            UniformCategory.CHILD_EFFECT -> null
        }
    }

    // --- Compile-time constant string evaluation with per-character source offsets ---

    @OptIn(SymbolInternals::class)
    private fun evalConstString(
        expr: FirExpression,
        context: CheckerContext,
        callSource: KtSourceElement?,
        visited: MutableSet<FirPropertySymbol>,
    ): EvaluatedString? {
        val unwrapped = unwrapArgument(expr)
        return when (unwrapped) {
            is FirLiteralExpression -> {
                val str = unwrapped.value as? String ?: return null
                buildLiteralEvaluatedString(str, unwrapped.source, callSource)
            }
            is FirStringConcatenationCall -> {
                val parts = ArrayList<EvaluatedString>()
                for (arg in unwrapped.argumentList.arguments) {
                    val evaluated = evalConstString(arg, context, callSource, visited) ?: return null
                    parts += evaluated
                }
                concatEvaluatedStrings(parts)
            }
            is FirFunctionCall -> {
                val callee = unwrapped.calleeReference.toResolvedCallableSymbol() ?: return null
                when (callee.callableId) {
                    STRING_PLUS_CALLABLE_ID -> {
                        val recv = unwrapped.dispatchReceiver ?: unwrapped.explicitReceiver ?: return null
                        val arg = unwrapped.argumentList.arguments.singleOrNull() ?: return null
                        val left = evalConstString(recv, context, callSource, visited) ?: return null
                        val right = evalConstString(arg, context, callSource, visited) ?: return null
                        concatEvaluatedStrings(listOf(left, right))
                    }
                    TRIM_INDENT_CALLABLE_ID -> {
                        val recv = unwrapped.extensionReceiver ?: unwrapped.explicitReceiver ?: return null
                        val inner = evalConstString(recv, context, callSource, visited) ?: return null
                        trimIndentWithOffsets(inner)
                    }
                    TRIM_MARGIN_CALLABLE_ID -> {
                        val recv = unwrapped.extensionReceiver ?: unwrapped.explicitReceiver ?: return null
                        val inner = evalConstString(recv, context, callSource, visited) ?: return null
                        val prefixArg =
                            unwrapped.resolvedArgumentMapping
                                ?.entries
                                ?.firstOrNull { (_, p) -> p.name.asString() == "marginPrefix" }
                                ?.key
                                ?: unwrapped.argumentList.arguments.firstOrNull()
                        val prefix =
                            if (prefixArg == null) {
                                "|"
                            } else {
                                evalConstString(prefixArg, context, callSource, visited)?.value ?: return null
                            }
                        if (prefix.isBlank()) return null
                        trimMarginWithOffsets(inner, prefix)
                    }
                    else -> null
                }
            }
            is FirPropertyAccessExpression -> {
                val propSym =
                    unwrapped.calleeReference.toResolvedCallableSymbol() as? FirPropertySymbol
                        ?: return null
                if (!visited.add(propSym)) return null
                try {
                    val initExpr =
                        if (propSym.isConst) {
                            propSym.resolvedInitializer ?: propSym.fir.initializer
                        } else if (
                            !propSym.isVar &&
                                !propSym.hasDelegate &&
                                propSym.getterSymbol?.hasBody != true &&
                                (propSym.isLocal || propSym.modality == Modality.FINAL)
                        ) {
                            propSym.fir.initializer
                        } else {
                            null
                        }
                    initExpr?.let { evalConstString(it, context, callSource, visited) }
                } finally {
                    visited.remove(propSym)
                }
            }
            else -> null
        }
    }

    private fun isInSameFile(source: KtSourceElement?, reference: KtSourceElement?): Boolean {
        if (source == null || reference == null) return false
        return when {
            source is KtLightSourceElement && reference is KtLightSourceElement ->
                source.treeStructure === reference.treeStructure
            source is KtPsiSourceElement && reference is KtPsiSourceElement ->
                source.psi.containingFile === reference.psi.containingFile
            else -> false
        }
    }

    private fun buildLiteralEvaluatedString(
        value: String,
        source: KtSourceElement?,
        callSource: KtSourceElement?,
    ): EvaluatedString {
        if (source == null || !isInSameFile(source, callSource)) {
            return EvaluatedString(value, IntArray(value.length) { -1 }, null)
        }
        val raw = source.text.toString()
        val offsets = mapLiteralOffsets(value, raw, source.startOffset)
        return if (offsets != null) {
            EvaluatedString(value, offsets, source)
        } else {
            EvaluatedString(value, IntArray(value.length) { -1 }, null)
        }
    }

    internal fun mapLiteralOffsets(value: String, raw: String, rawStartOffset: Int): IntArray? {
        if (raw.startsWith("\"\"\"") && raw.endsWith("\"\"\"") && raw.length >= 6) {
            val offsets = IntArray(value.length)
            var r = 3
            val end = raw.length - 3
            var out = 0
            while (r < end && out < value.length) {
                if (raw[r] == '\r' && r + 1 < end && raw[r + 1] == '\n') {
                    offsets[out++] = rawStartOffset + r
                    r += 2
                } else {
                    offsets[out++] = rawStartOffset + r
                    r++
                }
            }
            return if (out == value.length && r == end) offsets else null
        }
        if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) {
            val offsets = IntArray(value.length)
            var r = 1
            val end = raw.length - 1
            var out = 0
            while (r < end && out < value.length) {
                if (raw[r] == '\\' && r + 1 < end) {
                    if (raw[r + 1] == 'u' && r + 6 <= end) {
                        offsets[out++] = rawStartOffset + r
                        r += 6
                    } else {
                        offsets[out++] = rawStartOffset + r
                        r += 2
                    }
                } else if (raw[r] == '\r' && r + 1 < end && raw[r + 1] == '\n') {
                    offsets[out++] = rawStartOffset + r
                    r += 2
                } else {
                    offsets[out++] = rawStartOffset + r
                    r++
                }
            }
            return if (out == value.length && r == end) offsets else null
        }
        return null
    }

    private fun concatEvaluatedStrings(parts: List<EvaluatedString>): EvaluatedString {
        val totalLen = parts.sumOf { it.value.length }
        val sb = StringBuilder(totalLen)
        val offsets = IntArray(totalLen)
        var pos = 0
        var base: KtSourceElement? = null
        for (p in parts) {
            sb.append(p.value)
            p.charOffsets.copyInto(offsets, destinationOffset = pos)
            pos += p.value.length
            if (base == null && p.baseSource != null) base = p.baseSource
        }
        return EvaluatedString(sb.toString(), offsets, base)
    }

    private data class LineSpan(val start: Int, val end: Int, val newlineOffset: Int)

    private fun splitLinesWithOffsets(input: EvaluatedString): List<LineSpan> {
        val s = input.value
        val result = ArrayList<LineSpan>()
        var start = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\r' || c == '\n') {
                val nlOff = input.charOffsets.getOrElse(i) { -1 }
                result += LineSpan(start, i, nlOff)
                i += if (c == '\r' && i + 1 < s.length && s[i + 1] == '\n') 2 else 1
                start = i
            } else {
                i++
            }
        }
        result += LineSpan(start, s.length, -1)
        return result
    }

    internal fun trimIndentWithOffsets(input: EvaluatedString): EvaluatedString {
        val s = input.value
        val lines = splitLinesWithOffsets(input)
        var minCommonIndent = Int.MAX_VALUE
        for (line in lines) {
            val slice = s.substring(line.start, line.end)
            if (slice.isNotBlank()) {
                val indent = slice.indexOfFirst { !it.isWhitespace() }
                val effective = if (indent == -1) slice.length else indent
                if (effective < minCommonIndent) minCommonIndent = effective
            }
        }
        if (minCommonIndent == Int.MAX_VALUE) minCommonIndent = 0

        val lastIndex = lines.lastIndex
        val outChars = StringBuilder(s.length)
        val outOffsets = ArrayList<Int>(s.length)
        var firstEmitted = true

        for (idx in lines.indices) {
            val line = lines[idx]
            val slice = s.substring(line.start, line.end)
            if ((idx == 0 || idx == lastIndex) && slice.isBlank()) continue

            if (!firstEmitted) {
                outChars.append('\n')
                val prevNl = lines[idx - 1].newlineOffset
                outOffsets.add(prevNl)
            }
            firstEmitted = false

            val drop = minCommonIndent.coerceAtMost(slice.length)
            for (k in (line.start + drop) until line.end) {
                outChars.append(s[k])
                outOffsets.add(input.charOffsets.getOrElse(k) { -1 })
            }
        }

        return EvaluatedString(outChars.toString(), outOffsets.toIntArray(), input.baseSource)
    }

    internal fun trimMarginWithOffsets(input: EvaluatedString, marginPrefix: String): EvaluatedString {
        val s = input.value
        val lines = splitLinesWithOffsets(input)
        val lastIndex = lines.lastIndex
        val outChars = StringBuilder(s.length)
        val outOffsets = ArrayList<Int>(s.length)
        var firstEmitted = true

        for (idx in lines.indices) {
            val line = lines[idx]
            val slice = s.substring(line.start, line.end)
            if ((idx == 0 || idx == lastIndex) && slice.isBlank()) continue

            if (!firstEmitted) {
                outChars.append('\n')
                val prevNl = lines[idx - 1].newlineOffset
                outOffsets.add(prevNl)
            }
            firstEmitted = false

            val firstNonWs = slice.indexOfFirst { !it.isWhitespace() }
            val startInLine =
                if (firstNonWs != -1 && slice.startsWith(marginPrefix, startIndex = firstNonWs)) {
                    firstNonWs + marginPrefix.length
                } else {
                    0
                }
            for (k in (line.start + startInLine) until line.end) {
                outChars.append(s[k])
                outOffsets.add(input.charOffsets.getOrElse(k) { -1 })
            }
        }

        return EvaluatedString(outChars.toString(), outOffsets.toIntArray(), input.baseSource)
    }

    private fun mapAgslSpanToSource(
        evaluated: EvaluatedString,
        agslStart: Int,
        agslEnd: Int,
    ): KtSourceElement? {
        val base = evaluated.baseSource ?: return null
        val offsets = evaluated.charOffsets
        if (offsets.isEmpty()) return null

        val clampedStart = agslStart.coerceIn(0, offsets.lastIndex)
        val kStart = offsets[clampedStart]
        if (kStart < 0) return null

        val clampedEndExclusive = agslEnd.coerceIn(clampedStart + 1, offsets.size)
        var lastMapped = kStart
        for (i in clampedStart until clampedEndExclusive) {
            val o = offsets[i]
            if (o >= lastMapped) lastMapped = o
        }
        val kEnd = (lastMapped + 1).coerceAtLeast(kStart + 1)

        return when (base) {
            is KtLightSourceElement ->
                KtLightSourceElement(
                    base.lighterASTNode,
                    kStart,
                    kEnd,
                    base.treeStructure,
                    KtRealSourceElementKind,
                )
            else ->
                base.fakeElement(
                    KtFakeSourceElementKind.PluginGenerated.Default,
                    KtSourceElementOffsetStrategy.Custom.Initialized(kStart, kEnd),
                )
        }
    }
}
