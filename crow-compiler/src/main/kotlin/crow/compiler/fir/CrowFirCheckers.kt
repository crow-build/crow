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
import org.jetbrains.kotlin.diagnostics.error3
import org.jetbrains.kotlin.diagnostics.warning1
import org.jetbrains.kotlin.diagnostics.warning2
import org.jetbrains.kotlin.diagnostics.rendering.BaseDiagnosticRendererFactory
import org.jetbrains.kotlin.diagnostics.rendering.CommonRenderers
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirAnnotationContainer
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.DeclarationCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirConstructorChecker
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirPropertyChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.ExpressionCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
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
import org.jetbrains.kotlin.fir.declarations.utils.isDelegatedProperty
import org.jetbrains.kotlin.fir.declarations.utils.isInline
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirCollectionLiteral
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirLoop
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.expressions.FirVariableAssignment
import org.jetbrains.kotlin.fir.expressions.FirWhenBranch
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
import org.jetbrains.kotlin.fir.unwrapFakeOverrides
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.name.CallableId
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
        +::CompiledDelegates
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
     * A bare reactive read passed directly to a parameter that is read once: `@Once`, a
     * `@Props` carrier such as `Modifier`, or a function (`onClick = if (ready) save else null`), of
     * a `@Ui` or `@Props` call. It is evaluated at mount, so it would freeze.
     */
    val CR1005_REACTIVE_READ_IN_ONCE_ARG by error3<PsiElement, String, String, String>()

    /**
     * A reactive read inside a Kotlin `for` loop or `.forEach` inside `@Ui`: runs once at mount
     * instead of updating dynamically like `For(...)` or `LazyColumn`.
     */
    val CR3001_REACTIVE_READ_IN_LOOP by warning1<PsiElement, String>()

    /**
     * A context lookup (`router()`, `windowInsets()`, `appContext()`, `processHost()`,
     * `hapticFeedback()`, `focusController()`, `layoutDirection()`, `Local*.current`) inside an
     * event/callback lambda where no UI owner is active.
     */
    val CR3002_CONTEXT_LOOKUP_IN_HANDLER by warning1<PsiElement, String>()

    /**
     * A signal write (`.value = ...`, `.set(...)`, `.update { ... }`) inside a reactive derivation
     * (`val x by { ... }`, `derived { ... }`).
     */
    val CR3003_SIGNAL_WRITE_IN_DERIVED by warning1<PsiElement, String>()

    /**
     * Calling `createGraph(...)` inside a `@Ui` function rebuilds the app graph on Activity
     * recreation and loses process state.
     */
    val CR3004_CREATE_GRAPH_IN_UI by warning1<PsiElement, String>()

    /**
     * Calling unowned `postDelayed(...)` or registering an unowned listener/subscription directly
     * in `@Ui` without `onCleanup` / `currentCoroutineScope()`.
     */
    val CR3005_UNOWNED_SIDE_EFFECT_IN_UI by warning1<PsiElement, String>()

    /** Structural or syntax error in a compile-time constant AGSL shader source. */
    val CR4001_INVALID_AGSL by error1<PsiElement, String>()

    /** Uniform name set in `ShaderUniforms` is not declared in the AGSL shader source. */
    val CR4002_UNKNOWN_AGSL_UNIFORM by error2<PsiElement, String, String>()

    /** `ShaderUniforms` setter type does not match the uniform's declared AGSL type. */
    val CR4003_AGSL_UNIFORM_TYPE_MISMATCH by error2<PsiElement, String, String>()

    /**
     * `ShaderUniforms.color(...)` targets a plain `uniform half4`/`float4`/`vec4` without
     * `layout(color)`, triggering a per-frame fallback on Android API 33+.
     */
    val CR4004_AGSL_COLOR_MISSING_LAYOUT by warning2<PsiElement, String, String>()

    /**
     * A `uniform` declared in AGSL is never set in the `uniforms { ... }` block (excluding `uTime`
     * on `ShaderBrush` and `<contentUniform>` on `Modifier.contentShader`).
     */
    val CR4005_UNUSED_AGSL_UNIFORM by warning2<PsiElement, String, String>()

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
                "[CR1005] ''{0}'' is reactive, but parameter ''{1}'' is {2} (read once at mount), so it would never update. " +
                    "Put the dynamic value inside a live block (e.g. style '{' background '{' ... '}' '}' or Modifier.background(...)), " +
                    "branch outside the component (if (...) A() else B()), or wrap in ''untrack '{' ... '}''' to read it once on purpose. " +
                    "If ''{0}'' is a parameter of this function that never changes (a state or scope object), mark that parameter @Once. " +
                    "For a function parameter, read ''{0}'' inside the lambda, and pass whether it applies as its own Boolean.",
                CommonRenderers.STRING,
                CommonRenderers.STRING,
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR3001_REACTIVE_READ_IN_LOOP,
                "[CR3001] ''{0}'' is reactive, but a Kotlin for/forEach loop inside @Ui only runs once at mount and will not update. " +
                    "Use ''For(...)'' or ''LazyColumn'' for dynamic lists, or wrap in ''untrack '{' ... '}''' to snapshot once on purpose.",
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR3002_CONTEXT_LOOKUP_IN_HANDLER,
                "[CR3002] ''{0}'' reads Crow context inside a callback lambda that is not guaranteed to restore a UI owner. " +
                    "Read it once in the enclosing @Ui body (e.g. ''val r = router()'') and capture that value in the callback.",
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR3003_SIGNAL_WRITE_IN_DERIVED,
                "[CR3003] ''{0}'' is written inside a reactive derivation. Derivations must be pure computations; " +
                    "move state writes into event handlers, actions, or an effect''s run block.",
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR3004_CREATE_GRAPH_IN_UI,
                "[CR3004] ''{0}'' is called inside a @Ui function, so Activity recreation will rebuild the graph and lose process state. " +
                    "Create the graph in a @CrowApplication function (or test host) and pass it in as an @Once parameter.",
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR3005_UNOWNED_SIDE_EFFECT_IN_UI,
                "[CR3005] ''{0}'' is registered in @Ui without a matching ''onCleanup'' that cancels or unregisters it, so it can outlive the component and leak. " +
                    "Cancel or unregister it in ''onCleanup '{' ... '}''' (referencing its handle, receiver, or callback).",
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR4001_INVALID_AGSL,
                "[CR4001] {0}",
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR4002_UNKNOWN_AGSL_UNIFORM,
                "[CR4002] Uniform ''{0}'' is not declared in this AGSL shader. {1}",
                CommonRenderers.STRING,
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR4003_AGSL_UNIFORM_TYPE_MISMATCH,
                "[CR4003] Uniform ''{0}'' type mismatch: {1}",
                CommonRenderers.STRING,
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR4004_AGSL_COLOR_MISSING_LAYOUT,
                "[CR4004] color(''{0}'', ...) targets ''uniform {1} {0}'' without ''layout(color)''. " +
                    "Add ''layout(color)'' so Android applies color-space conversion without throwing/falling back every frame, or use float4(...).",
                CommonRenderers.STRING,
                CommonRenderers.STRING,
            )
            map.put(
                CrowErrors.CR4005_UNUSED_AGSL_UNIFORM,
                "[CR4005] AGSL uniform ''{0}'' ({1}) is never set in the uniforms block.",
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
                setOf(
                    ReactiveReadInValChecker,
                    ReactiveReadInLoopChecker,
                    ContextLookupPropertyChecker,
                )
            override val variableAssignmentCheckers: Set<FirVariableAssignmentChecker> =
                setOf(WriteInUiBodyChecker, WriteInDerivedChecker)
            override val functionCallCheckers: Set<FirFunctionCallChecker> =
                setOf(
                    ContextLookupCallChecker,
                    SignalWriteCallInDerivedChecker,
                    CreateGraphInUiChecker,
                    UnownedSideEffectInUiChecker,
                    AgslShaderChecker,
                )
        }
}

internal object CrowIds {
    private val signals = FqName("crow.signals")
    private val runtime = FqName("crow.runtime")
    val Ui = ClassId(runtime, Name.identifier("Ui"))
    val Once = ClassId(runtime, Name.identifier("Once"))
    val Props = ClassId(runtime, Name.identifier("Props"))
    val Preview = ClassId(runtime, Name.identifier("Preview"))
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
            .map { CallableId(runtime, Name.identifier(it)) }
            .toSet()

    val Context = ClassId(signals, Name.identifier("Context"))
    val createGraph = CallableId(FqName("crow.inject"), Name.identifier("createGraph"))
    val provideDelegate = CallableId(signals, Name.identifier("provideDelegate"))
    val derivedCallables =
        setOf("derived", "intDerived", "longDerived", "floatDerived", "doubleDerived", "booleanDerived")
            .map { CallableId(signals, Name.identifier(it)) }
            .toSet()

    val signalWriteMethods =
        setOf("set", "update", "updateInt", "updateLong", "updateFloat", "updateDouble", "updateBoolean")

    val loopCallNames =
        setOf("forEach", "forEachIndexed", "repeat", "map", "mapIndexed", "onEach", "onEachIndexed")

    val contextLookupFunctions: Set<CallableId> =
        setOf(
            CallableId(FqName("crow.router"), Name.identifier("router")),
            CallableId(FqName("crow.ui"), Name.identifier("windowInsets")),
            CallableId(FqName("crow.ui"), Name.identifier("appContext")),
            CallableId(runtime, Name.identifier("processHost")),
            CallableId(FqName("crow.ui"), Name.identifier("hapticFeedback")),
            CallableId(FqName("crow.ui"), Name.identifier("focusController")),
            CallableId(FqName("crow.ui"), Name.identifier("layoutDirection")),
        )

    val ownerPreservingSignalCalls: Set<Name> =
        setOf(
            "derived",
            "intDerived",
            "longDerived",
            "floatDerived",
            "doubleDerived",
            "booleanDerived",
            "effect",
            "renderEffect",
            "action",
            "resource",
            "root",
            "detachedRoot",
            "runWithOwner",
            "withContextOwner",
            "onSettled",
            "onCleanup",
            "catchErrors",
            "untrack",
            "untrackOr",
            "provideDelegate",
        ).map(Name::identifier).toSet()

    val onBack: CallableId = CallableId(runtime, Name.identifier("onBack"))

    /**
     * Core APIs in `crow.ui` and `crow.runtime` that capture and restore the active `Owner` when
     * invoking their callbacks, so context lookups (`router()`, `Local*.current`, etc.) work inside
     * their lambdas without manual capture.
     */
    val ownerPreservingCallables: Set<CallableId> =
        setOf(
            CallableId(FqName("crow.ui"), Name.identifier("drawBehind")),
            CallableId(FqName("crow.ui"), Name.identifier("drawWithContent")),
            CallableId(FqName("crow.ui"), Name.identifier("Canvas")),
            CallableId(FqName("crow.ui"), Name.identifier("clickable")),
            CallableId(FqName("crow.ui"), Name.identifier("combinedClickable")),
            CallableId(FqName("crow.ui"), Name.identifier("onKeyEvent")),
            CallableId(FqName("crow.ui"), Name.identifier("onSizeChanged")),
            CallableId(FqName("crow.ui"), Name.identifier("onPlaced")),
            CallableId(FqName("crow.ui"), Name.identifier("onGloballyPositioned")),
            onBack,
        )

    val mountDslReceivers: Set<ClassId> =
        setOf(
            ClassId(FqName("crow.ui"), Name.identifier("LazyListScope")),
            ClassId(FqName("crow.ui"), Name.identifier("LazyGridScope")),
            ClassId(FqName("crow.ui"), Name.identifier("AnnotatedTextBuilder")),
            ClassId(runtime, Name.identifier("NavGraphBuilder")),
            ClassId(FqName("crow.style"), Name.identifier("StyleBuilder")),
            ClassId(FqName("crow.style"), Name.identifier("StyleStateBuilder")),
        )

    val unownedSideEffectNames: Set<String> =
        setOf(
            "postDelayed",
            "addListener",
            "registerReceiver",
            "registerCallback",
            "registerListener",
            "registerNetworkCallback",
            "registerContentObserver",
            "subscribe",
        )
}

/** Where an expression sits relative to the enclosing UI function. */
private sealed interface Position {
    /** Runs once at mount, directly in a `@Ui` body (possibly through inline lambdas). */
    data class UiBody(
        val inValInitializer: Boolean,
        val onceParam: String? = null,
        /** What makes [onceParam] read once, as CR1005 says it: "@Once" or "a function". */
        val onceKind: String = ONCE,
    ) : Position

    /** Inside a non-inline lambda, a delegate, or not in UI code at all. */
    data object Elsewhere : Position

    companion object {
        const val ONCE = "@Once"
        const val FUNCTION = "a function"
    }
}

private fun CheckerContext.hasUiTypeAnnotation(type: ConeKotlinType): Boolean {
    if (type.customAnnotations.any { it.annotationTypeRef.coneType.classId == CrowIds.Ui })
        return true
    val expanded = type.fullyExpandedType()
    return expanded !== type &&
        expanded.customAnnotations.any { it.annotationTypeRef.coneType.classId == CrowIds.Ui }
}

internal fun unwrapArgument(expr: FirExpression): FirExpression {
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

/**
 * Whether [param] takes a function: never a prop (`isLivePropParam`), so the lambda given at mount
 * stays, whatever a reactive read chose it by. An inline or `@Inject` callee has its own rules.
 */
private fun CheckerContext.isOnceFunctionParam(
    callee: FirCallableSymbol<*>,
    param: FirValueParameter,
): Boolean =
    isFunctionType(param.returnTypeRef.coneType) &&
        !(callee is FirFunctionSymbol<*> && callee.isInline) &&
        !callee.hasAnnotation(CrowIds.Inject, session)

private fun CheckerContext.position(leaf: FirExpression?, forRead: Boolean): Position {
    var inVal = false
    var onceParam: String? = null
    var onceKind = Position.ONCE
    var argNode: FirExpression? = leaf
    for (i in containingElements.indices.reversed()) {
        val element = containingElements[i]
        if (leaf != null && element === leaf) continue
        when (element) {
            is FirAnonymousFunction -> {
                if (isUiLambda(element, i)) return Position.UiBody(inVal, onceParam, onceKind)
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
                        } else if (isOnceFunctionParam(callee, param) && onceParam == null) {
                            onceParam = param.name.asString()
                            onceKind = Position.FUNCTION
                        }
                    } else if (!forRead && callee.hasAnnotation(CrowIds.Props, session)) {
                        return Position.Elsewhere
                    }
                }
                argNode = element
            }
            is FirFunction -> {
                return if (element.hasAnnotation(CrowIds.Ui, session))
                    Position.UiBody(inVal, onceParam, onceKind)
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
private fun CheckerContext.isReactiveClass(type: ConeKotlinType?): Boolean =
    isReactiveClass(type?.toRegularClassSymbol(session))

private fun CheckerContext.isReactiveClass(start: FirRegularClassSymbol?): Boolean {
    if (start == null) return false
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
            // `var count by signal(0)`, `val d by derived { }`, `val d by { }`: a local, or state
            // declared on an object, a class or at top level.
            if (isReactiveDelegated(symbol))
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

/**
 * Whether [symbol] is delegated to something reactive (`by signal(..)`, `by derived { }`, `by { }`),
 * wherever it is declared. A member of a generic class or one inherited from a superclass is looked
 * up at its declaration, and one that comes from a class file by its delegate field
 * ([CompiledDelegates]).
 */
@OptIn(SymbolInternals::class)
private fun CheckerContext.isReactiveDelegated(symbol: FirPropertySymbol): Boolean {
    val declared = symbol.unwrapFakeOverrides()
    if (!declared.isDelegatedProperty) return false
    val delegate = declared.fir.delegate
    return if (delegate != null) isReactiveType(delegate)
    else isReactiveClass(session.compiledDelegates.delegateClass(declared))
}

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
                position.onceKind,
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
                context.isReactiveDelegated(symbol) -> symbol.name.asString()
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

// --- Crow Correctness Warnings (CR3001–CR3005) ---------------------------------------------

private fun FirAnnotationContainer.hasSuppressCode(code: String): Boolean {
    for (ann in annotations) {
        val cid = ann.annotationTypeRef.coneType.classId
        if (cid != StandardClassIds.Annotations.Suppress && cid?.shortClassName?.asString() != "Suppress") {
            continue
        }
        fun matchesExpr(expr: FirExpression): Boolean =
            when (expr) {
                is FirLiteralExpression -> expr.value == code
                is FirVarargArgumentsExpression -> expr.arguments.any(::matchesExpr)
                is FirCollectionLiteral -> expr.argumentList.arguments.any(::matchesExpr)
                is FirWrappedArgumentExpression -> matchesExpr(expr.expression)
                else -> false
            }
        if (ann.argumentMapping.mapping.values.any(::matchesExpr)) return true
    }
    return false
}

internal fun CheckerContext.isSuppressed(code: String): Boolean {
    for (decl in containingDeclarations) {
        if (decl is FirAnnotationContainer && decl.hasSuppressCode(code)) return true
    }
    for (el in containingElements) {
        if (el is FirAnnotationContainer && el.hasSuppressCode(code)) return true
    }
    return false
}

private fun CheckerContext.isContextClass(type: ConeKotlinType?): Boolean {
    val start = type?.toRegularClassSymbol(session) ?: return false
    val seen = HashSet<ClassId>()
    val pending = ArrayDeque<FirRegularClassSymbol>()
    pending += start
    while (pending.isNotEmpty()) {
        val c = pending.removeFirst()
        if (!seen.add(c.classId)) continue
        if (c.classId == CrowIds.Context) return true
        for (s in c.resolvedSuperTypes) s.toRegularClassSymbol(session)?.let { pending += it }
    }
    return false
}

private fun CheckerContext.isInsideUiScope(): Boolean {
    for (i in containingElements.indices.reversed()) {
        when (val el = containingElements[i]) {
            is FirAnonymousFunction -> if (isUiLambda(el, i)) return true
            is FirFunction -> return el.hasAnnotation(CrowIds.Ui, session)
            else -> Unit
        }
    }
    return false
}

private fun CheckerContext.enclosingUiRootFunction(): FirFunction? {
    for (i in containingElements.indices.reversed()) {
        val el = containingElements[i]
        if (el is FirFunction && el !is FirAnonymousFunction) {
            if (el.hasAnnotation(CrowIds.Ui, session)) return el
        }
    }
    return null
}

private fun CheckerContext.isDerivedLambda(anon: FirAnonymousFunction, indexInContaining: Int): Boolean {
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
            is FirAnonymousFunctionExpression -> argNode = el
            is FirFunctionCall -> {
                val callee = el.calleeReference.toResolvedCallableSymbol()
                if (callee?.callableId in CrowIds.derivedCallables) {
                    val isArg = el.resolvedArgumentMapping?.keys?.any(::matches) == true
                    if (isArg) return true
                }
                if (callee?.callableId == CrowIds.provideDelegate) {
                    if (matches(el.explicitReceiver) || matches(el.extensionReceiver) || matches(el.dispatchReceiver)) {
                        return true
                    }
                }
                return false
            }
            is FirProperty -> {
                val del = el.delegate ?: return false
                if (matches(del)) return true
                if (del is FirFunctionCall && del.calleeReference.toResolvedCallableSymbol()?.callableId == CrowIds.provideDelegate) {
                    return matches(del.explicitReceiver) || matches(del.extensionReceiver) || matches(del.dispatchReceiver)
                }
                return false
            }
            is FirFunction -> return false
            is FirExpression -> argNode = el
            else -> Unit
        }
    }
    return false
}

private fun CheckerContext.isInsideReactiveDerivation(): Boolean {
    for (i in containingElements.indices.reversed()) {
        when (val el = containingElements[i]) {
            is FirAnonymousFunction -> {
                if (el.inlineStatus == InlineStatus.Inline) continue
                return isDerivedLambda(el, i)
            }
            is FirFunction -> return false
            else -> Unit
        }
    }
    return false
}

private fun CheckerContext.isOwnerPreservingLambda(
    anon: FirAnonymousFunction,
    indexInContaining: Int,
): Boolean {
    if (isDerivedLambda(anon, indexInContaining)) return true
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
            is FirAnonymousFunctionExpression -> argNode = el
            is FirFunctionCall -> {
                val callee = el.calleeReference.toResolvedCallableSymbol() ?: return false
                val cid = callee.callableId ?: return false
                val pkg = cid.packageName
                if (pkg == FqName("crow.signals") && cid.callableName in CrowIds.ownerPreservingSignalCalls) {
                    return true
                }
                if (cid.callableName == Name.identifier("invoke") && isContextClass(el.dispatchReceiver?.resolvedType)) {
                    return true
                }
                if (pkg == FqName("crow.style")) return true
                if (pkg == FqName("crow.runtime") && cid.callableName.asString() == "retainedInEntry") return true
                if (pkg == FqName("crow.inject") && cid.callableName.asString() in setOf("Overrides", "ScopeHost", "InjectHost", "InjectedNavHost")) {
                    return true
                }
                val param = el.resolvedArgumentMapping?.entries?.firstOrNull { (k, _) -> matches(k) }?.value
                if (cid in CrowIds.ownerPreservingCallables) {
                    return param != null &&
                        (cid != CrowIds.onBack || param.name.asString() != "enabled")
                }
                if (param != null) {
                    val paramType = param.returnTypeRef.coneType.fullyExpandedType()
                    // A lambda returning a `@Props` carrier (e.g. `Modifier`) passed to a `@Ui`
                    // function (such as `BalloonBase(transition = { ... Modifier... })`) runs
                    // synchronously during `@Ui` mount with an active UI owner.
                    if (callee.hasAnnotation(CrowIds.Ui, session)) {
                        val returnType =
                            paramType.typeArguments.lastOrNull()?.type?.fullyExpandedType()
                        if (isPropsCarrier(returnType?.toRegularClassSymbol(session))) return true
                    }
                    // Check receiver type of a DSL lambda (first type argument when @ExtensionFunctionType)
                    val isExtFn = paramType.customAnnotations.any {
                        it.annotationTypeRef.coneType.classId == StandardClassIds.Annotations.ExtensionFunctionType
                    }
                    if (isExtFn) {
                        val recvClassId = paramType.typeArguments.firstOrNull()?.type?.fullyExpandedType()?.classId
                        if (recvClassId in CrowIds.mountDslReceivers) return true
                    }
                }
                return false
            }
            is FirProperty -> {
                // Delegate lambdas (`val x by { ... }`) are handled by isDerivedLambda above.
                return false
            }
            is FirFunction -> return false
            is FirExpression -> argNode = el
            else -> Unit
        }
    }
    return false
}

private fun CheckerContext.isInsideNonUiCallbackInUi(): Boolean {
    var crossedHandlerLambda = false
    for (i in containingElements.indices.reversed()) {
        when (val el = containingElements[i]) {
            is FirAnonymousFunction -> {
                if (isUiLambda(el, i)) {
                    return crossedHandlerLambda
                }
                if (el.inlineStatus == InlineStatus.Inline) continue
                if (!isOwnerPreservingLambda(el, i)) {
                    crossedHandlerLambda = true
                }
            }
            is FirFunction -> {
                return if (el.hasAnnotation(CrowIds.Ui, session)) crossedHandlerLambda else false
            }
            else -> Unit
        }
    }
    return false
}

/** CR3001: Reactive read inside a Kotlin `for` loop, `repeat`, `.forEach`, `.map`, or `.onEach` inside `@Ui`. */
internal object ReactiveReadInLoopChecker : FirPropertyAccessExpressionChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirPropertyAccessExpression) {
        if (context.isSuppressed("CR3001")) return
        val position = context.position(leaf = expression, forRead = true)
        if (position !is Position.UiBody) return
        if (position.inValInitializer || position.onceParam != null) return
        val source = context.reactiveSource(expression) ?: return

        var child: FirElement = expression
        var inWhenCondition = false
        for (i in context.containingElements.indices.reversed()) {
            val el = context.containingElements[i]
            if (el === expression) continue
            when (el) {
                is FirAnonymousFunction -> {
                    if (context.isUiLambda(el, i)) return
                    if (el.inlineStatus != InlineStatus.Inline) return
                }
                is FirFunction -> return
                is FirWhenBranch -> {
                    if (el.condition === child) inWhenCondition = true
                }
                is FirWhenExpression -> {
                    val isCondition =
                        el.subjectVariable === child ||
                            el.subjectVariable?.initializer === child ||
                            el.branches.any { it.condition === child }
                    if (isCondition) inWhenCondition = true
                }
                is FirProperty -> {
                    // Kotlin FIR desugars `for (x in expr)` into `val <iterator> = expr.iterator()`.
                    if (el.name.isSpecial && el.name.asString() == "<iterator>") {
                        reporter.reportOn(
                            expression.source,
                            CrowErrors.CR3001_REACTIVE_READ_IN_LOOP,
                            source,
                        )
                        return
                    }
                }
                is FirFunctionCall -> {
                    val calleeName = el.calleeReference.toResolvedCallableSymbol()?.callableId?.callableName?.asString()
                    if (calleeName in CrowIds.loopCallNames) {
                        val isReceiverOrRepeatCount =
                            el.explicitReceiver === child ||
                                el.extensionReceiver === child ||
                                el.dispatchReceiver === child ||
                                (calleeName == "repeat" && child !is FirAnonymousFunctionExpression)
                        if (isReceiverOrRepeatCount || !inWhenCondition) {
                            reporter.reportOn(
                                expression.source,
                                CrowErrors.CR3001_REACTIVE_READ_IN_LOOP,
                                source,
                            )
                            return
                        }
                    }
                }
                is FirLoop -> {
                    if (!inWhenCondition) {
                        reporter.reportOn(
                            expression.source,
                            CrowErrors.CR3001_REACTIVE_READ_IN_LOOP,
                            source,
                        )
                        return
                    }
                }
                else -> Unit
            }
            child = el
        }
    }
}

/** CR3002 (calls): Context lookup functions called inside an event/callback handler in `@Ui`. */
internal object ContextLookupCallChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        if (context.isSuppressed("CR3002")) return
        val callee = expression.calleeReference.toResolvedCallableSymbol() ?: return
        val cid = callee.callableId ?: return
        if (cid !in CrowIds.contextLookupFunctions) return
        if (!context.isInsideNonUiCallbackInUi()) return
        reporter.reportOn(
            expression.source,
            CrowErrors.CR3002_CONTEXT_LOOKUP_IN_HANDLER,
            "${cid.callableName.asString()}()",
        )
    }
}

/** CR3002 (properties): `Local*.current` (`Context.current`) read inside an event handler in `@Ui`. */
internal object ContextLookupPropertyChecker : FirPropertyAccessExpressionChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirPropertyAccessExpression) {
        if (context.isSuppressed("CR3002")) return
        val symbol = expression.calleeReference.toResolvedCallableSymbol() as? FirPropertySymbol ?: return
        if (symbol.name.asString() != "current") return
        if (!context.isContextClass(expression.dispatchReceiver?.resolvedType)) return
        if (!context.isInsideNonUiCallbackInUi()) return
        val receiverName =
            (expression.explicitReceiver as? FirPropertyAccessExpression)
                ?.calleeReference
                ?.toResolvedCallableSymbol()
                ?.callableId
                ?.callableName
                ?.asString()
                ?: "Context"
        reporter.reportOn(
            expression.source,
            CrowErrors.CR3002_CONTEXT_LOOKUP_IN_HANDLER,
            "$receiverName.current",
        )
    }
}

/** CR3003 (assignments): Signal write (`x = ...`, `sig.value = ...`) inside a reactive derivation. */
internal object WriteInDerivedChecker : FirVariableAssignmentChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirVariableAssignment) {
        if (context.isSuppressed("CR3003")) return
        if (!context.isInsideReactiveDerivation()) return
        val target = expression.lValue as? FirPropertyAccessExpression ?: return
        val symbol =
            target.calleeReference.toResolvedCallableSymbol() as? FirPropertySymbol ?: return
        val name =
            when {
                context.isReactiveDelegated(symbol) -> symbol.name.asString()
                symbol.name in CrowIds.valueNames &&
                    context.isReactiveClass(target.dispatchReceiver?.resolvedType) ->
                    symbol.name.asString()
                else -> return
            }
        reporter.reportOn(expression.source, CrowErrors.CR3003_SIGNAL_WRITE_IN_DERIVED, name)
    }
}

/** CR3003 (calls): `sig.update { ... }` / `sig.set(...)` inside a reactive derivation. */
internal object SignalWriteCallInDerivedChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        if (context.isSuppressed("CR3003")) return
        if (!context.isInsideReactiveDerivation()) return
        val callee = expression.calleeReference.toResolvedCallableSymbol() ?: return
        val name = callee.callableId?.callableName?.asString() ?: return
        if (name !in CrowIds.signalWriteMethods) return
        val recvType = expression.dispatchReceiver?.resolvedType ?: expression.extensionReceiver?.resolvedType
        if (!context.isReactiveClass(recvType)) return
        reporter.reportOn(
            expression.source,
            CrowErrors.CR3003_SIGNAL_WRITE_IN_DERIVED,
            "$name(...)",
        )
    }
}

/** CR3004: Calling `createGraph(...)` inside a non-`@Preview` `@Ui` function. */
internal object CreateGraphInUiChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        if (context.isSuppressed("CR3004")) return
        val callee = expression.calleeReference.toResolvedCallableSymbol() ?: return
        if (callee.callableId != CrowIds.createGraph) return
        if (!context.isInsideUiScope()) return
        // Previews intentionally spin up a self-contained graph per preview render.
        if (
            context.containingElements.any { el ->
                el is FirFunction && el.hasAnnotation(CrowIds.Preview, context.session)
            }
        ) {
            return
        }
        reporter.reportOn(expression.source, CrowErrors.CR3004_CREATE_GRAPH_IN_UI, "createGraph()")
    }
}

private fun CheckerContext.registrationOwnershipSymbols(
    call: FirFunctionCall
): Set<FirCallableSymbol<*>> {
    val symbols = HashSet<FirCallableSymbol<*>>()
    // 1. Explicit receiver variable (e.g. `handler.postDelayed(...)` -> `handler`).
    fun addPropertySymbol(expr: FirExpression?) {
        val unwrapped = expr?.let(::unwrapArgument) ?: return
        if (unwrapped is FirPropertyAccessExpression) {
            unwrapped.calleeReference.toResolvedCallableSymbol()?.let(symbols::add)
        }
    }
    addPropertySymbol(call.explicitReceiver)
    addPropertySymbol(call.dispatchReceiver)
    addPropertySymbol(call.extensionReceiver)

    // 2. Callback / token arguments passed into the registration (e.g. `runnable`, `listener`).
    for (arg in call.argumentList.arguments) {
        addPropertySymbol(arg)
    }

    // 3. Result variable assigned from the registration (e.g. `val handle = bus.addListener(...)`).
    var child: FirElement = call
    for (i in containingElements.indices.reversed()) {
        val el = containingElements[i]
        if (el === call) continue
        when (el) {
            is FirProperty -> {
                if (el.initializer === child || el.initializer?.let(::unwrapArgument) === child) {
                    symbols += el.symbol
                }
                break
            }
            is FirVariableAssignment -> {
                if (el.rValue === child || unwrapArgument(el.rValue) === child) {
                    (el.lValue as? FirPropertyAccessExpression)
                        ?.calleeReference
                        ?.toResolvedCallableSymbol()
                        ?.let(symbols::add)
                }
                break
            }
            is FirWrappedArgumentExpression -> child = el
            else -> break
        }
    }
    return symbols
}

private fun FirFunction.symbolsReferencedInOnCleanup(): Set<FirCallableSymbol<*>> {
    val body = this.body ?: return emptySet()
    val localFunctions = HashMap<FirCallableSymbol<*>, FirFunction>()
    body.accept(
        object : FirVisitorVoid() {
            override fun visitElement(element: FirElement) {
                if (element is FirFunction && element !is FirAnonymousFunction) {
                    localFunctions[element.symbol] = element
                }
                element.acceptChildren(this)
            }
        }
    )

    val referenced = HashSet<FirCallableSymbol<*>>()
    val visitedHelpers = HashSet<FirCallableSymbol<*>>()
    var cleanupDepth = 0
    body.accept(
        object : FirVisitorVoid() {
            override fun visitElement(element: FirElement) {
                if (element is FirFunctionCall) {
                    val callee = element.calleeReference.toResolvedCallableSymbol()
                    val name = callee?.callableId?.callableName?.asString()
                    if (name == "onCleanup") {
                        cleanupDepth++
                        element.acceptChildren(this)
                        cleanupDepth--
                        return
                    }
                    if (cleanupDepth > 0 && callee != null) {
                        val helper = localFunctions[callee]
                        if (helper != null && visitedHelpers.add(callee)) {
                            helper.body?.accept(this)
                        }
                    }
                }
                if (cleanupDepth > 0 && element is FirPropertyAccessExpression) {
                    element.calleeReference.toResolvedCallableSymbol()?.let(referenced::add)
                }
                element.acceptChildren(this)
            }
        }
    )
    return referenced
}

/** CR3005: Unowned `postDelayed(...)` or listener/subscription registration in `@Ui`. */
internal object UnownedSideEffectInUiChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        if (context.isSuppressed("CR3005")) return
        val callee = expression.calleeReference.toResolvedCallableSymbol() ?: return
        val name = callee.callableId?.callableName?.asString() ?: return
        val isUnownedApi =
            name in CrowIds.unownedSideEffectNames ||
                (name.startsWith("add") && name.endsWith("Listener") && name.length > "addListener".length)
        if (!isUnownedApi) return

        // Skip if already inside an `onCleanup { ... }` call.
        for (el in context.containingElements) {
            if (el is FirFunctionCall) {
                val cName = el.calleeReference.toResolvedCallableSymbol()?.callableId?.callableName?.asString()
                if (cName == "onCleanup") return
            }
        }

        val uiRoot = context.enclosingUiRootFunction() ?: return
        val candidateSymbols = context.registrationOwnershipSymbols(expression)
        if (candidateSymbols.isNotEmpty()) {
            val cleanedUpSymbols = uiRoot.symbolsReferencedInOnCleanup()
            if (candidateSymbols.any { it in cleanedUpSymbols }) return
        }
        reporter.reportOn(
            expression.source,
            CrowErrors.CR3005_UNOWNED_SIDE_EFFECT_IN_UI,
            "$name(...)",
        )
    }
}
