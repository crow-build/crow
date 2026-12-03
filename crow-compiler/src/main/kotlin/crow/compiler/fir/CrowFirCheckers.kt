package crow.compiler.fir

import crow.compiler.inject.CrowInjectDeclarationGenerator
import crow.compiler.inject.CrowInjectFirCheckers
import crow.compiler.inject.CrowInjectSupertypeGenerator
import crow.compiler.inject.InjectAnalysisCache
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactoryToRendererMap
import org.jetbrains.kotlin.diagnostics.KtDiagnosticsContainer
import org.jetbrains.kotlin.diagnostics.error1
import org.jetbrains.kotlin.diagnostics.error2
import org.jetbrains.kotlin.diagnostics.rendering.BaseDiagnosticRendererFactory
import org.jetbrains.kotlin.diagnostics.rendering.CommonRenderers
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.DeclarationCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirConstructorChecker
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirPropertyChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.ExpressionCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirPropertyAccessExpressionChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirVariableAssignmentChecker
import org.jetbrains.kotlin.fir.analysis.extensions.FirAdditionalCheckersExtension
import org.jetbrains.kotlin.fir.declarations.FirAnonymousFunction
import org.jetbrains.kotlin.fir.declarations.FirConstructor
import org.jetbrains.kotlin.fir.declarations.FirFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirValueParameter
import org.jetbrains.kotlin.fir.declarations.InlineStatus
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.utils.fromPrimaryConstructor
import org.jetbrains.kotlin.fir.declarations.utils.isInline
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirVariableAssignment
import org.jetbrains.kotlin.fir.expressions.FirWhenExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedArgumentExpression
import org.jetbrains.kotlin.fir.expressions.resolvedArgumentMapping
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.resolve.toRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.types.customAnnotations
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.types.type
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds

/** Registers Crow's frontend (FIR) extensions. */
class CrowFirExtensionRegistrar() : FirExtensionRegistrar() {
    private var injectCache: InjectAnalysisCache = InjectAnalysisCache()

    internal constructor(injectCache: InjectAnalysisCache) : this() {
        this.injectCache = injectCache
    }

    override fun ExtensionRegistrarContext.configurePlugin() {
        +::CrowFirCheckers
        +::CrowInjectSupertypeGenerator
        +::CrowInjectDeclarationGenerator
        +{ session: FirSession -> CrowInjectFirCheckers(session, injectCache) }
    }
}

/** Crow's compile-time guarantees (RFC §6.7). */
object CrowErrors : KtDiagnosticsContainer() {
    /** A bare reactive read in a one-time `val` initializer: the value would silently freeze. */
    val CR1001_REACTIVE_READ_IN_VAL by error1<PsiElement, String>()

    /** A signal write in a UI function body: writes belong in event handlers and effects. */
    val CR1002_WRITE_IN_UI_BODY by error1<PsiElement, String>()

    /**
     * A `@Ui` lambda stored in a class property or constructor parameter (cannot be retyped at IR).
     */
    val CR1003_UI_LAMBDA_IN_FIELD by error1<PsiElement, String>()

    /**
     * A `return` inside a reactive branch that isn't the last step on its path (in a loop, say):
     * the branch becomes a lambda, so the return can't leave the component. Reported by the IR
     * lowering; guard clauses (`if (c) { ...; return }`) are rewritten and never reach it.
     */
    val CR1004_RETURN_IN_REACTIVE_BRANCH by error1<PsiElement, String>()

    /**
     * A bare reactive read passed directly to an `@Once` parameter (or `@Props`-carrier parameter
     * such as `Modifier`) of a `@Ui` or `@Props` call: evaluated once at mount, so it would freeze.
     */
    val CR1005_REACTIVE_READ_IN_ONCE_ARG by error2<PsiElement, String, String>()

    override fun getRendererFactory(): BaseDiagnosticRendererFactory = CrowErrorMessages
}

object CrowErrorMessages : BaseDiagnosticRendererFactory() {
    override val MAP by
        KtDiagnosticFactoryToRendererMap("Crow") { map ->
            map.put(
                CrowErrors.CR1001_REACTIVE_READ_IN_VAL,
                "[CR1001] ''{0}'' is reactive, but this val is computed once when the component mounts, so it would never update. " +
                    "Use ''val x by '{' ... '}''' to keep it current, or ''untrack '{' ... '}''' to read it once on purpose.",
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR1002_WRITE_IN_UI_BODY,
                "[CR1002] ''{0}'' is written while the component is building its UI. Write state from event handlers or effects, " +
                    "or derive the value instead.",
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR1003_UI_LAMBDA_IN_FIELD,
                "[CR1003] ''{0}'' cannot hold a @Ui function type in a property or constructor parameter. " +
                    "Pass @Ui lambdas as parameters of a @Ui function (or accept a non-@Ui callback / factory).",
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR1004_RETURN_IN_REACTIVE_BRANCH,
                "[CR1004] This return leaves ''{0}'' from the middle of a branch that follows a reactive condition. " +
                    "Crow rewrites a guard (''if (c) '{' ...; return '}''') into if/else, but not a return inside a loop " +
                    "or before more code in the same branch. Move the rest into ''else'', or compute what to show first " +
                    "(''val items by '{' ... '}''') and branch on that.",
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR1005_REACTIVE_READ_IN_ONCE_ARG,
                "[CR1005] ''{0}'' is reactive, but parameter ''{1}'' is @Once (read once at mount), so it would never update. " +
                    "Put the dynamic value inside a live block (e.g. style '{' background '{' ... '}' '}' or Modifier.background(...)), " +
                    "branch outside the component (if (...) A() else B()), or wrap in ''untrack '{' ... '}''' to read it once on purpose. " +
                    "If ''{0}'' is a parameter of this function that never changes (a state or scope object), mark that parameter @Once.",
                CommonRenderers.STRING,
                CommonRenderers.STRING,
            )
        }
}

class CrowFirCheckers(session: FirSession) : FirAdditionalCheckersExtension(session) {
    override val declarationCheckers: DeclarationCheckers =
        object : DeclarationCheckers() {
            override val propertyCheckers: Set<FirPropertyChecker> = setOf(UiLambdaPropertyChecker)
            override val constructorCheckers: Set<FirConstructorChecker> =
                setOf(UiLambdaConstructorChecker)
        }

    override val expressionCheckers: ExpressionCheckers =
        object : ExpressionCheckers() {
            override val propertyAccessExpressionCheckers: Set<FirPropertyAccessExpressionChecker> =
                setOf(ReactiveReadInValChecker)
            override val variableAssignmentCheckers: Set<FirVariableAssignmentChecker> =
                setOf(WriteInUiBodyChecker)
        }
}

internal object CrowIds {
    private val signals = FqName("crow.signals")
    private val runtime = FqName("crow.runtime")
    val Ui = ClassId(runtime, Name.identifier("Ui"))
    val Once = ClassId(runtime, Name.identifier("Once"))
    val Props = ClassId(runtime, Name.identifier("Props"))
    val Inject = ClassId(FqName("crow.inject"), Name.identifier("Inject"))
    val reactiveTypes =
        setOf(
            ClassId(signals, Name.identifier("Read")),
            ClassId(signals, Name.identifier("Signal")),
            ClassId(signals, Name.identifier("Derived")),
        )
    val valueNames =
        setOf(
            Name.identifier("value"),
            Name.identifier("intValue"),
            Name.identifier("longValue"),
            Name.identifier("floatValue"),
            Name.identifier("doubleValue"),
            Name.identifier("booleanValue"),
        )
    val untrack = org.jetbrains.kotlin.name.CallableId(signals, Name.identifier("untrack"))
    val untrackOr = org.jetbrains.kotlin.name.CallableId(signals, Name.identifier("untrackOr"))

    /**
     * Intrinsics that take a prop's getter (or ask whether it has one) without reading the value.
     */
    val getterIntrinsics =
        setOf("liveProp", "liveIntProp", "isLiveProp")
            .map { org.jetbrains.kotlin.name.CallableId(runtime, Name.identifier(it)) }
            .toSet()
}

/** Where an expression sits relative to the enclosing UI function. */
private sealed interface Position {
    /** Runs once at mount, directly in a `@Ui` body (possibly through inline lambdas). */
    data class UiBody(val inValInitializer: Boolean, val onceParam: String? = null) : Position

    /** Inside a non-inline lambda, a delegate, or not in UI code at all. */
    data object Elsewhere : Position
}

private fun CheckerContext.hasUiTypeAnnotation(type: ConeKotlinType): Boolean {
    if (type.customAnnotations.any { it.annotationTypeRef.coneType.classId == CrowIds.Ui })
        return true
    val expanded = type.fullyExpandedType()
    return expanded !== type &&
        expanded.customAnnotations.any { it.annotationTypeRef.coneType.classId == CrowIds.Ui }
}

private fun unwrapArgument(expr: FirExpression): FirExpression {
    var cur = expr
    while (cur is FirWrappedArgumentExpression) cur = cur.expression
    return cur
}

private fun CheckerContext.isUiLambda(anon: FirAnonymousFunction, indexInContaining: Int): Boolean {
    if (anon.hasAnnotation(CrowIds.Ui, session)) return true
    if (hasUiTypeAnnotation(anon.typeRef.coneType)) return true
    var argNode: FirExpression? = null
    fun matches(expr: FirExpression?): Boolean {
        if (expr == null) return false
        val unwrapped = unwrapArgument(expr)
        return expr === argNode ||
            unwrapped === argNode ||
            (unwrapped is FirAnonymousFunctionExpression && unwrapped.anonymousFunction === anon)
    }
    for (i in (indexInContaining - 1) downTo 0) {
        when (val el = containingElements[i]) {
            is FirAnonymousFunctionExpression -> {
                if (el.anonymousFunction === anon && hasUiTypeAnnotation(el.resolvedType))
                    return true
                argNode = el
            }
            is FirFunctionCall -> {
                val mapping = el.resolvedArgumentMapping ?: break
                val param = mapping.entries.firstOrNull { (k, _) -> matches(k) }?.value
                if (param != null) {
                    return hasUiTypeAnnotation(param.returnTypeRef.coneType)
                }
                break
            }
            is FirProperty -> {
                if (el.isLocal && matches(el.initializer)) {
                    return hasUiTypeAnnotation(el.returnTypeRef.coneType)
                }
                break
            }
            is FirVariableAssignment -> {
                if (matches(el.rValue)) {
                    return hasUiTypeAnnotation(el.lValue.resolvedType)
                }
                break
            }
            is FirFunction -> break
            is FirExpression -> argNode = el
            else -> Unit
        }
    }
    return false
}

private fun CheckerContext.isFunctionType(type: ConeKotlinType): Boolean {
    val expanded = type.fullyExpandedType()
    val cid = expanded.classId ?: return false
    val pkg = cid.packageFqName
    val name = cid.shortClassName.asString()
    return (pkg == StandardClassIds.BASE_KOTLIN_PACKAGE && name.startsWith("Function")) ||
        (pkg == FqName("kotlin.coroutines") && name.startsWith("SuspendFunction"))
}

/** Matches `UiScopeLowering.isPropCandidate` so FIR and IR agree on live vs `@Once` arguments. */
private fun CheckerContext.isLivePropParam(
    callee: FirCallableSymbol<*>,
    param: FirValueParameter,
): Boolean {
    if (
        !callee.hasAnnotation(CrowIds.Ui, session) && !callee.hasAnnotation(CrowIds.Props, session)
    ) {
        return false
    }
    if (callee is FirFunctionSymbol<*> && callee.isInline) return false
    if (callee.hasAnnotation(CrowIds.Inject, session)) return false
    if (param.isVararg) return false
    if (param.hasAnnotation(CrowIds.Once, session)) return false
    val type = param.returnTypeRef.coneType
    if (isReactiveClass(type)) return false
    if (isFunctionType(type)) return false
    if (isPropsCarrier(type.toRegularClassSymbol(session))) return false
    return true
}

private fun CheckerContext.position(leaf: FirExpression?, forRead: Boolean): Position {
    var inVal = false
    var onceParam: String? = null
    var argNode: FirExpression? = leaf
    for (i in containingElements.indices.reversed()) {
        val element = containingElements[i]
        if (leaf != null && element === leaf) continue
        when (element) {
            is FirAnonymousFunction -> {
                if (isUiLambda(element, i)) return Position.UiBody(inVal, onceParam)
                if (element.inlineStatus != InlineStatus.Inline) return Position.Elsewhere
            }
            is FirProperty -> {
                // Compiler-made locals (`when` subjects, `for` iterators) are not user vals.
                if (element.name.isSpecial) continue
                // Nor is `when (val s = state.value)`'s subject: the lowering re-evaluates a
                // reactive subject and hands the branches a live read of it (`uiWhen`).
                val owner = containingElements.getOrNull(i - 1) as? FirWhenExpression
                if (owner?.subjectVariable === element) continue
                if (element.isLocal) {
                    if (element.delegate != null)
                        return Position.Elsewhere // `val x by { }`, `by signal(..)`
                    inVal = true
                } else {
                    return Position.Elsewhere
                }
            }
            is FirFunctionCall -> {
                // `untrack { ... }` is the explicit one-time read.
                val callee = element.calleeReference.toResolvedCallableSymbol()
                if (
                    callee?.callableId == CrowIds.untrack || callee?.callableId == CrowIds.untrackOr
                )
                    return Position.Elsewhere
                if (callee?.callableId in CrowIds.getterIntrinsics) return Position.Elsewhere
                if (
                    callee != null &&
                        (callee.hasAnnotation(CrowIds.Ui, session) ||
                            callee.hasAnnotation(CrowIds.Props, session))
                ) {
                    val curArg = argNode
                    val unwrappedArg = curArg?.let(::unwrapArgument)
                    val param =
                        if (curArg != null) {
                            element.resolvedArgumentMapping
                                ?.entries
                                ?.firstOrNull { (k, _) ->
                                    k === curArg || unwrapArgument(k) === unwrappedArg
                                }
                                ?.value
                        } else {
                            null
                        }
                    if (param != null) {
                        val isOnceOrCarrier =
                            param.hasAnnotation(CrowIds.Once, session) ||
                                isPropsCarrier(
                                    param.returnTypeRef.coneType.toRegularClassSymbol(session)
                                )
                        if (isOnceOrCarrier) {
                            if (onceParam == null) onceParam = param.name.asString()
                        } else if (isLivePropParam(callee, param)) {
                            if (forRead || callee.hasAnnotation(CrowIds.Props, session)) {
                                return Position.Elsewhere
                            }
                        }
                    } else if (!forRead && callee.hasAnnotation(CrowIds.Props, session)) {
                        return Position.Elsewhere
                    }
                }
                argNode = element
            }
            is FirFunction -> {
                return if (element.hasAnnotation(CrowIds.Ui, session))
                    Position.UiBody(inVal, onceParam)
                else Position.Elsewhere
            }
            is FirExpression -> argNode = element
            else -> Unit
        }
    }
    return Position.Elsewhere
}

/** The enclosing named UI function, if the expression is directly in its body. */
private fun CheckerContext.enclosingUiFunction(): FirFunction? =
    containingElements.lastOrNull { it is FirFunction && it !is FirAnonymousFunction }
        as? FirFunction

private fun CheckerContext.isReactiveType(expression: FirExpression?): Boolean {
    val type = expression?.resolvedType ?: return false
    val classId = type.classId ?: return false
    return isReactiveClass(type) ||
        classId.asSingleFqName().asString().startsWith("kotlin.Function")
}

/**
 * Whether [type] is a `Read` or implements it: `Resource`, `Animatable`, a query's resource and an
 * app's own readable types freeze in a `val` as much as a `Signal` does (found by Gemini's audit:
 * the exact-class check missed all of them).
 */
private fun CheckerContext.isReactiveClass(type: ConeKotlinType?): Boolean {
    val start = type?.toRegularClassSymbol(session) ?: return false
    val seen = HashSet<ClassId>()
    val pending = ArrayDeque<FirRegularClassSymbol>()
    pending += start
    while (pending.isNotEmpty()) {
        val c = pending.removeFirst()
        if (!seen.add(c.classId)) continue
        if (c.classId in CrowIds.reactiveTypes) return true
        for (s in c.resolvedSuperTypes) s.toRegularClassSymbol(session)?.let { pending += it }
    }
    return false
}

/** A description of the reactive source [expression] reads, or null if it isn't reactive. */
private fun CheckerContext.reactiveSource(expression: FirPropertyAccessExpression): String? {
    val symbol = expression.calleeReference.toResolvedCallableSymbol() ?: return null
    when (symbol) {
        is FirPropertySymbol -> {
            // `var count by signal(0)`, `val d by derived { }`, `val d by { }`
            if (symbol.isLocal && symbol.hasDelegate && isReactiveType(symbol.resolvedDelegate()))
                return symbol.name.asString()
            // `count.value` / `count.intValue` on a Read / Signal / Derived / primitive signal
            if (
                symbol.name in CrowIds.valueNames &&
                    isReactiveClass(expression.dispatchReceiver?.resolvedType)
            ) {
                return symbol.name.asString()
            }
        }
        is FirValueParameterSymbol -> {
            // A prop of the enclosing UI function (same rule as the IR lowering).
            val fn = enclosingUiFunction() ?: return null
            if (!fn.hasAnnotation(CrowIds.Ui, session) || fn.isInline) return null
            // Parameters of `@Inject @Ui` screens (route + injected models/repos) never change for
            // the entry's lifetime.
            if (fn.hasAnnotation(CrowIds.Inject, session)) return null
            if (fn.valueParameters.none { it.symbol == symbol }) return null
            if (symbol.hasAnnotation(CrowIds.Once, session)) return null
            val typeId = symbol.resolvedReturnType.classId
            // A prop holding a signal hands over the signal object; reading its `.value` is what is
            // reactive.
            if (isReactiveClass(symbol.resolvedReturnType)) return null
            if (
                typeId != null &&
                    typeId.packageFqName == StandardClassIds.BASE_KOTLIN_PACKAGE &&
                    typeId.shortClassName.asString().startsWith("Function")
            )
                return null
            // Values of a `@Props` class (`Modifier`) carry their own getters (same rule as the IR
            // lowering).
            if (isPropsCarrier(symbol.resolvedReturnType.toRegularClassSymbol(session))) return null
            return symbol.name.asString()
        }
        else -> Unit
    }
    return null
}

private fun CheckerContext.isPropsCarrier(cls: FirRegularClassSymbol?): Boolean {
    var c = cls
    var depth = 0
    while (c != null && depth++ < 16) {
        if (c.hasAnnotation(CrowIds.Props, session)) return true
        c =
            c.resolvedSuperTypes.firstNotNullOfOrNull { t ->
                t.toRegularClassSymbol(session)?.takeIf { it.classKind == ClassKind.CLASS }
            }
    }
    return false
}

@OptIn(SymbolInternals::class)
private fun FirPropertySymbol.resolvedDelegate(): FirExpression? = fir.delegate

object ReactiveReadInValChecker : FirPropertyAccessExpressionChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirPropertyAccessExpression) {
        val position = context.position(leaf = expression, forRead = true)
        if (position !is Position.UiBody) return
        if (!position.inValInitializer && position.onceParam == null) return
        val source = context.reactiveSource(expression) ?: return
        if (position.inValInitializer) {
            reporter.reportOn(expression.source, CrowErrors.CR1001_REACTIVE_READ_IN_VAL, source)
        } else if (position.onceParam != null) {
            reporter.reportOn(
                expression.source,
                CrowErrors.CR1005_REACTIVE_READ_IN_ONCE_ARG,
                source,
                position.onceParam,
            )
        }
    }
}

object WriteInUiBodyChecker : FirVariableAssignmentChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirVariableAssignment) {
        if (context.position(leaf = null, forRead = false) !is Position.UiBody) return
        val target = expression.lValue as? FirPropertyAccessExpression ?: return
        val symbol =
            target.calleeReference.toResolvedCallableSymbol() as? FirPropertySymbol ?: return
        val name =
            when {
                symbol.isLocal &&
                    symbol.hasDelegate &&
                    context.isReactiveType(symbol.resolvedDelegate()) -> symbol.name.asString()
                symbol.name in CrowIds.valueNames &&
                    context.isReactiveClass(target.dispatchReceiver?.resolvedType) ->
                    symbol.name.asString()
                else -> return
            }
        reporter.reportOn(expression.source, CrowErrors.CR1002_WRITE_IN_UI_BODY, name)
    }
}

/**
 * Returns true if [type] (or any nested type argument, expanding typealiases) is a `@Ui`-annotated
 * Kotlin function type.
 */
private fun CheckerContext.containsUiFunctionType(type: ConeKotlinType): Boolean {
    val expanded = type.fullyExpandedType()
    val cid = expanded.classId
    val isFn =
        cid != null &&
            cid.packageFqName == StandardClassIds.BASE_KOTLIN_PACKAGE &&
            cid.shortClassName.asString().startsWith("Function")
    if (
        isFn &&
            (type.customAnnotations.any { it.annotationTypeRef.coneType.classId == CrowIds.Ui } ||
                expanded.customAnnotations.any {
                    it.annotationTypeRef.coneType.classId == CrowIds.Ui
                })
    ) {
        return true
    }
    for (arg in expanded.typeArguments) {
        if (arg.type?.let { containsUiFunctionType(it) } == true) return true
    }
    return false
}

object UiLambdaPropertyChecker : FirPropertyChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirProperty) {
        if (declaration.isLocal || declaration.fromPrimaryConstructor == true) return
        if (context.containsUiFunctionType(declaration.returnTypeRef.coneType)) {
            reporter.reportOn(
                declaration.source,
                CrowErrors.CR1003_UI_LAMBDA_IN_FIELD,
                declaration.name.asString(),
            )
        }
    }
}

object UiLambdaConstructorChecker : FirConstructorChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirConstructor) {
        for (param in declaration.valueParameters) {
            if (context.containsUiFunctionType(param.returnTypeRef.coneType)) {
                reporter.reportOn(
                    param.source,
                    CrowErrors.CR1003_UI_LAMBDA_IN_FIELD,
                    param.name.asString(),
                )
            }
        }
    }
}
