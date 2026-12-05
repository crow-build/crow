package crow.compiler.inject

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.DeclarationCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirNamedFunctionChecker
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirRegularClassChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.ExpressionCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.extensions.FirAdditionalCheckersExtension
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.FirFunction
import org.jetbrains.kotlin.fir.declarations.FirNamedFunction
import org.jetbrains.kotlin.fir.declarations.FirProperty
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.declarations.getAnnotationByClassId
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.utils.isAbstract
import org.jetbrains.kotlin.fir.declarations.utils.isLocal
import org.jetbrains.kotlin.fir.declarations.utils.modality
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.expressions.FirAnonymousFunctionExpression
import org.jetbrains.kotlin.fir.expressions.FirCollectionLiteral
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirGetClassCall
import org.jetbrains.kotlin.fir.expressions.FirNamedArgumentExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedArgumentExpression
import org.jetbrains.kotlin.fir.expressions.arguments
import org.jetbrains.kotlin.fir.extensions.predicateBasedProvider
import org.jetbrains.kotlin.fir.lookupTracker
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.resolve.defaultType
import org.jetbrains.kotlin.fir.resolve.fullyExpandedType
import org.jetbrains.kotlin.fir.resolve.providers.dependenciesSymbolProvider
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.resolve.toRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjectionIn
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjectionOut
import org.jetbrains.kotlin.fir.types.ConeStarProjection
import org.jetbrains.kotlin.fir.types.ConeTypeProjection
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.fir.types.type
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds

/** Registers `crow-inject` FIR checkers (`CR2001`–`CR2007`). */
internal class CrowInjectFirCheckers(
    session: FirSession,
    private val cache: InjectAnalysisCache,
) : FirAdditionalCheckersExtension(session) {

    override val declarationCheckers: DeclarationCheckers =
        object : DeclarationCheckers() {
            override val regularClassCheckers: Set<FirRegularClassChecker> =
                setOf(InjectClassChecker(cache))
            override val namedFunctionCheckers: Set<FirNamedFunctionChecker> =
                setOf(InjectFunctionChecker())
        }

    override val expressionCheckers: ExpressionCheckers =
        object : ExpressionCheckers() {
            override val functionCallCheckers: Set<FirFunctionCallChecker> =
                setOf(InjectCallChecker(cache))
        }
}

// --- Shared FIR extraction helpers -------------------------------------------------------------

internal fun FirRegularClassSymbol.hasAnyInject(session: FirSession): Boolean =
    InjectIds.AllInjectAnnotations.any { hasAnnotation(it, session) }

internal fun FirConstructorSymbol.hasAnyInject(session: FirSession): Boolean =
    InjectIds.AllInjectAnnotations.any { hasAnnotation(it, session) }

internal fun FirAnnotation.kclassArg(name: String, index: Int): ClassId? {
    val args = argumentMapping.mapping
    val expr = args[Name.identifier(name)] ?: args.values.elementAtOrNull(index) ?: return null
    return extractClassId(expr)
}

internal fun FirAnnotation.kclassArrayArg(name: String): List<ClassId> {
    val expr = argumentMapping.mapping[Name.identifier(name)] ?: return emptyList()
    val elements: List<FirExpression> =
        when (expr) {
            is FirCollectionLiteral -> expr.argumentList.arguments
            is FirVarargArgumentsExpression -> expr.arguments
            else -> listOf(expr)
        }
    return elements.mapNotNull(::extractClassId)
}

private fun extractClassId(expr: FirExpression): ClassId? =
    when (expr) {
        is FirGetClassCall -> {
            val fromKClass =
                (expr.resolvedType as? ConeClassLikeType)
                    ?.typeArguments
                    ?.firstOrNull()
                    ?.type
                    ?.classId
            if (fromKClass != null) {
                fromKClass
            } else {
                val arg = expr.argument
                if (arg is FirResolvedQualifier) {
                    arg.qualifierSymbol?.classId
                        ?: arg.relativeClassFqName?.let { ClassId(arg.packageFqName, it, false) }
                } else {
                    (arg.resolvedType as? ConeClassLikeType)?.lookupTag?.classId
                }
            }
        }
        is FirWrappedArgumentExpression -> extractClassId(expr.expression)
        else -> null
    }

/** Formats a [ConeKotlinType] into the canonical binding type key shared with IR and runtime. */
internal fun ConeKotlinType.toCanonicalTypeKey(session: FirSession): String {
    val expanded = fullyExpandedType(session)
    val base =
        when (expanded) {
            is ConeClassLikeType -> {
                val fq = expanded.lookupTag.classId.asSingleFqName().asString()
                if (expanded.typeArguments.isEmpty()) {
                    fq
                } else {
                    val args =
                        expanded.typeArguments.joinToString(",") {
                            it.toCanonicalProjectionKey(session)
                        }
                    "$fq<$args>"
                }
            }
            else -> expanded.toString()
        }
    return if (expanded.isMarkedNullable) "$base?" else base
}

private fun ConeTypeProjection.toCanonicalProjectionKey(session: FirSession): String =
    when (this) {
        is ConeStarProjection -> "*"
        is ConeKotlinTypeProjectionIn -> "in ${type.toCanonicalTypeKey(session)}"
        is ConeKotlinTypeProjectionOut -> "out ${type.toCanonicalTypeKey(session)}"
        else -> type?.toCanonicalTypeKey(session) ?: "*"
    }

/** Finds the FqName of the first `@Qualifier`-meta-annotated annotation in [annotations]. */
internal fun findQualifierFqName(annotations: List<FirAnnotation>, session: FirSession): String? {
    for (ann in annotations) {
        val annClassId = ann.annotationTypeRef.coneType.classId ?: continue
        val annClass =
            session.symbolProvider.getClassLikeSymbolByClassId(annClassId) as? FirRegularClassSymbol
                ?: continue
        if (InjectIds.AllQualifierMetaAnnotations.any { annClass.hasAnnotation(it, session) }) {
            return annClassId.asSingleFqName().asString()
        }
    }
    return null
}

internal fun FirSession.collectTypeAndSupertypeKeys(type: ConeKotlinType): Set<String> {
    val out = LinkedHashSet<String>()
    val expanded = type.fullyExpandedType(this)
    out += expanded.toCanonicalTypeKey(this)
    val start = expanded.toRegularClassSymbol(this) ?: return out
    val visited = HashSet<ClassId>()
    val queue = ArrayDeque<FirRegularClassSymbol>()
    queue += start
    while (queue.isNotEmpty()) {
        val c = queue.removeFirst()
        if (!visited.add(c.classId)) continue
        if (c.classId != StandardClassIds.Any) {
            out += c.classId.asSingleFqName().asString()
        }
        for (st in c.resolvedSuperTypes) {
            val stExp = st.fullyExpandedType(this)
            if (stExp.classId != StandardClassIds.Any) {
                out += stExp.toCanonicalTypeKey(this)
                stExp.toRegularClassSymbol(this)?.let { queue += it }
            }
        }
    }
    return out
}

// --- Graph validation data structures ----------------------------------------------------------

private enum class DepKind {
    DIRECT,
    LAZY,
    PROVIDER,
}

private data class FirDep(
    val key: BindingKey,
    val kind: DepKind,
    val hasDefault: Boolean,
    val paramName: String,
    /** The type implements `crow.router.Route` (a file route). */
    val isRouteType: Boolean = false,
)

private data class FirBinding(
    val key: BindingKey,
    val scope: ClassId, // InjectIds.Unscoped if unscoped
    val description: String,
    val deps: List<FirDep>,
    val isInput: Boolean = false,
    val requiredScope: ClassId? = null, // @InScope(...) on a holder/class
)

private data class FirScreenDef(
    val fn: FirNamedFunctionSymbol,
    val routeKey: BindingKey,
    val requiredScope: ClassId?, // @InScope(...)
    val deps: List<FirDep>,
)

private data class FirScopeKeyDef(
    val scopeId: ClassId,
    val fn: FirNamedFunctionSymbol,
    val deps: List<FirDep>,
)

// --- Class Checker -----------------------------------------------------------------------------

@OptIn(SymbolInternals::class, DirectDeclarationsAccess::class)
private class InjectClassChecker(private val cache: InjectAnalysisCache) :
    FirRegularClassChecker(MppCheckerKind.Common) {

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirRegularClass) {
        val session = context.session
        val sym = declaration.symbol
        val name = sym.classId.shortClassName.asString()

        // 1. Validate @Inject on class / constructors
        val classHasInject = sym.hasAnyInject(session)
        val injectCtors =
            sym.declarationSymbols.filterIsInstance<FirConstructorSymbol>().filter {
                it.hasAnyInject(session)
            }

        if (classHasInject || injectCtors.isNotEmpty()) {
            if (
                declaration.classKind == ClassKind.INTERFACE ||
                    declaration.modality == Modality.ABSTRACT
            ) {
                reporter.reportOn(
                    declaration.source,
                    CrowInjectErrors.CR2007_INVALID_INJECT,
                    name,
                    "abstract classes and interfaces cannot be @Inject-constructed",
                )
            }
            if (injectCtors.size > 1) {
                reporter.reportOn(
                    declaration.source,
                    CrowInjectErrors.CR2007_INVALID_INJECT,
                    name,
                    "class has ${injectCtors.size} @Inject constructors; at most one is allowed",
                )
            }
        }

        // 2. Validate @KeyedScope
        if (sym.hasAnnotation(InjectIds.KeyedScope, session)) {
            if (declaration.classKind != ClassKind.OBJECT) {
                reporter.reportOn(
                    declaration.source,
                    CrowInjectErrors.CR2007_INVALID_INJECT,
                    name,
                    "@KeyedScope may only be applied to an object declaration",
                )
            }
        }

        // 3. Validate @ContributesBinding
        val cbAnn = declaration.getAnnotationByClassId(InjectIds.ContributesBinding, session)
        if (cbAnn != null) {
            validateContributesBinding(declaration, cbAnn)
        }

        // 4. Validate @AppGraph
        if (sym.hasAnnotation(InjectIds.AppGraph, session)) {
            if (declaration.classKind != ClassKind.INTERFACE) {
                reporter.reportOn(
                    declaration.source,
                    CrowInjectErrors.CR2007_INVALID_INJECT,
                    name,
                    "@AppGraph must be declared on an interface",
                )
                return
            }
            validateAppGraph(declaration)
        }
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun validateContributesBinding(declaration: FirRegularClass, ann: FirAnnotation) {
        val session = context.session
        val sym = declaration.symbol
        val name = sym.classId.shortClassName.asString()

        // Must be injectable (object, @Inject class, or @Inject constructor)
        val isObject = declaration.classKind == ClassKind.OBJECT
        val hasInject =
            sym.hasAnyInject(session) ||
                sym.declarationSymbols.filterIsInstance<FirConstructorSymbol>().any {
                    it.hasAnyInject(session)
                }
        if (!isObject && !hasInject) {
            reporter.reportOn(
                declaration.source,
                CrowInjectErrors.CR2005_INVALID_CONTRIBUTES_BINDING,
                name,
                "class must be an object or have @Inject on the class or a constructor",
            )
            return
        }

        val scopeId = ann.kclassArg("scope", 0)
        if (scopeId == null || !isValidScopeClass(scopeId, session)) {
            reporter.reportOn(
                declaration.source,
                CrowInjectErrors.CR2005_INVALID_CONTRIBUTES_BINDING,
                name,
                "scope '${scopeId?.shortClassName ?: "?"}' is not a valid Scope or @KeyedScope",
            )
            return
        }

        val explicitBound = ann.kclassArg("boundType", 1)?.takeIf { it != StandardClassIds.Unit }
        val directSupertypes =
            sym.resolvedSuperTypes
                .mapNotNull { it.fullyExpandedType().classId }
                .filter { it != StandardClassIds.Any }

        if (explicitBound == null) {
            if (directSupertypes.isEmpty()) {
                reporter.reportOn(
                    declaration.source,
                    CrowInjectErrors.CR2005_INVALID_CONTRIBUTES_BINDING,
                    name,
                    "class has no supertype to bind; implement an interface or pass boundType explicitly",
                )
            } else if (directSupertypes.size > 1) {
                reporter.reportOn(
                    declaration.source,
                    CrowInjectErrors.CR2005_INVALID_CONTRIBUTES_BINDING,
                    name,
                    "class has multiple supertypes (${directSupertypes.joinToString { it.shortClassName.asString() }}); specify boundType explicitly",
                )
            }
        } else {
            val allSupertypes = collectAllSupertypeClassIds(sym, session)
            if (explicitBound !in allSupertypes) {
                reporter.reportOn(
                    declaration.source,
                    CrowInjectErrors.CR2005_INVALID_CONTRIBUTES_BINDING,
                    name,
                    "class does not implement boundType '${explicitBound.shortClassName}'",
                )
            }
        }
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun validateAppGraph(graphDecl: FirRegularClass) {
        val session = context.session
        val graphSym = graphDecl.symbol
        val graphName = graphSym.classId.shortClassName.asString()
        val appGraphAnn = graphDecl.getAnnotationByClassId(InjectIds.AppGraph, session) ?: return
        val rootScope = appGraphAnn.kclassArg("scope", 0) ?: InjectIds.App

        // Collect all contributed classes & top-level functions (in-module + cross-module hints).
        val contributedClasses = LinkedHashSet<FirRegularClassSymbol>()
        val contributedFunctions = LinkedHashSet<FirNamedFunctionSymbol>()

        for (sym in
            session.predicateBasedProvider.getSymbolsByPredicate(
                CrowInjectPredicates.CONTRIBUTED_CLASSES
            )) {
            val cls = sym as? FirRegularClassSymbol ?: continue
            if (cls.isLocal || cls.hasAnnotation(InjectIds.AppGraph, session)) continue
            if (cls.classId.packageFqName == InjectIds.HINTS_PKG) continue
            contributedClasses += cls
            cache.contributedClasses += cls.classId
        }
        for (sym in
            session.predicateBasedProvider.getSymbolsByPredicate(
                CrowInjectPredicates.CONTRIBUTED_FUNCTIONS
            )) {
            val fn = sym as? FirNamedFunctionSymbol ?: continue
            val ownerClassId = fn.callableId.classId
            if (ownerClassId != null) {
                // Member @Provides / @ScopeKey inside an `object`: include its enclosing object
                // class.
                val ownerCls =
                    session.symbolProvider.getClassLikeSymbolByClassId(ownerClassId)
                        as? FirRegularClassSymbol
                if (ownerCls != null && ownerCls.classKind == ClassKind.OBJECT) {
                    contributedClasses += ownerCls
                    cache.contributedClasses += ownerCls.classId
                }
                continue
            }
            contributedFunctions += fn
            cache.contributedFunctions += fn.callableId
        }

        // Cross-module hints from dependency modules (recording lookups for K2 incremental
        // compilation).
        val depProvider = session.dependenciesSymbolProvider
        val hintNames =
            depProvider.symbolNamesProvider
                .getTopLevelClassifierNamesInPackage(InjectIds.HINTS_PKG)
                .orEmpty()
        for (hintName in hintNames) {
            session.lookupTracker?.recordLookup(
                hintName.asString(),
                InjectIds.HINTS_PKG.asString(),
                graphDecl.source,
                context.containingFilePath?.let { graphDecl.source },
            )
            if (InjectHintNames.isClassHint(hintName)) {
                val hintCls =
                    depProvider.getClassLikeSymbolByClassId(ClassId(InjectIds.HINTS_PKG, hintName))
                        as? FirRegularClassSymbol ?: continue
                val targetFn =
                    hintCls.declarationSymbols
                        .filterIsInstance<FirNamedFunctionSymbol>()
                        .firstOrNull { it.name == InjectIds.HINT_TARGET_FN } ?: continue
                val targetCls =
                    targetFn.resolvedReturnType.toRegularClassSymbol(session) ?: continue
                contributedClasses += targetCls
                cache.contributedClasses += targetCls.classId
            } else {
                val fnId = InjectHintNames.decodeFunctionHint(hintName) ?: continue
                for (fn in
                    session.symbolProvider.getTopLevelFunctionSymbols(
                        fnId.packageName,
                        fnId.callableName,
                    )) {
                    contributedFunctions += fn
                    cache.contributedFunctions += fn.callableId
                }
            }
        }

        // 1. Build scope parent hierarchy (built-ins + @KeyedScope declarations).
        val scopeParents = LinkedHashMap<ClassId, ClassId?>(InjectIds.BuiltInScopeParents)
        val keyedScopes = LinkedHashSet<ClassId>()
        for (cls in contributedClasses) {
            val ksAnn = cls.getAnnotationByClassId(InjectIds.KeyedScope, session) ?: continue
            if (cls.classKind != ClassKind.OBJECT) continue
            val parent = ksAnn.kclassArg("parent", 0) ?: InjectIds.App
            scopeParents[cls.classId] = parent
            keyedScopes += cls.classId
        }
        // Check for cyclic @KeyedScope parent chains.
        for (ks in keyedScopes) {
            var cur: ClassId? = ks
            val seen = HashSet<ClassId>()
            while (cur != null) {
                if (!seen.add(cur)) {
                    reporter.reportOn(
                        graphDecl.source,
                        CrowInjectErrors.CR2007_INVALID_INJECT,
                        ks.shortClassName.asString(),
                        "cyclic @KeyedScope parent hierarchy",
                    )
                    break
                }
                cur = scopeParents[cur]
            }
        }

        // 2. Collect graph inputs (declared on @AppGraph(inputs = [...]) + same-file
        // createGraph<G>(...) calls).
        val inputTypeKeys = LinkedHashSet<String>()
        for (inputClsId in appGraphAnn.kclassArrayArg("inputs")) {
            val sym =
                session.symbolProvider.getClassLikeSymbolByClassId(inputClsId)
                    as? FirRegularClassSymbol
            if (sym != null) {
                inputTypeKeys += session.collectTypeAndSupertypeKeys(sym.defaultType())
            } else {
                inputTypeKeys += inputClsId.asSingleFqName().asString()
            }
        }
        val file = context.containingElements.firstOrNull() as? FirFile
        if (file != null) {
            collectSameFileCreateGraphInputs(file, graphSym.classId, session, inputTypeKeys)
        }
        cache.recordGraphInputs(graphSym.classId, inputTypeKeys)

        // 3. Collect all bindings, @ScopeKey providers, and @Inject @Ui screens.
        val bindings = LinkedHashMap<BindingKey, FirBinding>()
        val scopeKeys = LinkedHashMap<ClassId, FirScopeKeyDef>()
        val screens = ArrayList<FirScreenDef>()

        fun registerBinding(binding: FirBinding) {
            val existing = bindings[binding.key]
            if (existing != null) {
                // Graph inputs shouldn't duplicate if two inputs share a common interface unless
                // explicitly conflicting;
                // user-declared bindings ALWAYS fail CR2002 on duplicate.
                if (!binding.isInput && !existing.isInput) {
                    reporter.reportOn(
                        graphDecl.source,
                        CrowInjectErrors.CR2002_DUPLICATE_BINDING,
                        binding.key.toString(),
                        "${existing.description} and ${binding.description}",
                    )
                }
                return
            }
            bindings[binding.key] = binding
        }

        // Register graph input bindings.
        for (typeKey in inputTypeKeys) {
            registerBinding(
                FirBinding(
                    key = BindingKey(typeKey),
                    scope = rootScope,
                    description = "createGraph input $typeKey",
                    deps = emptyList(),
                    isInput = true,
                )
            )
        }

        // Register contributed classes (@Inject, @ContributesBinding, and member
        // @Provides/@ScopeKey inside objects).
        for (cls in contributedClasses) {
            val clsScope =
                cls.getAnnotationByClassId(InjectIds.Scoped, session)?.kclassArg("scope", 0)
            val cbAnn = cls.getAnnotationByClassId(InjectIds.ContributesBinding, session)
            val cbScope = cbAnn?.kclassArg("scope", 0)
            val effectiveScope = cbScope ?: clsScope ?: InjectIds.Unscoped
            val requiredScope =
                cls.getAnnotationByClassId(InjectIds.InScope, session)?.kclassArg("scope", 0)
            val qualifier = findQualifierFqName(cls.annotations, session)

            val injectCtor = findInjectConstructor(cls, session)
            val isObject = cls.classKind == ClassKind.OBJECT

            if (injectCtor != null || (isObject && cbAnn != null)) {
                val deps =
                    injectCtor?.valueParameterSymbols?.map { it.toFirDep(session) } ?: emptyList()
                val selfKey = BindingKey(cls.classId.asSingleFqName().asString(), qualifier)
                if (cbAnn != null) {
                    val boundId = resolveBoundType(cls, cbAnn, session)
                    if (boundId != null) {
                        val boundKey = BindingKey(boundId.asSingleFqName().asString(), qualifier)
                        registerBinding(
                            FirBinding(
                                key = boundKey,
                                scope = effectiveScope,
                                description = "@ContributesBinding ${cls.classId.shortClassName}",
                                deps = deps,
                                requiredScope = requiredScope,
                            )
                        )
                    }
                } else {
                    registerBinding(
                        FirBinding(
                            key = selfKey,
                            scope = effectiveScope,
                            description = "@Inject ${cls.classId.shortClassName}",
                            deps = deps,
                            requiredScope = requiredScope,
                        )
                    )
                }
            }

            // Member @Provides and @ScopeKey inside objects.
            if (isObject) {
                for (member in cls.declarationSymbols.filterIsInstance<FirNamedFunctionSymbol>()) {
                    registerFunctionContribution(
                        member,
                        session,
                        keyedScopes,
                        scopeKeys,
                        ::registerBinding,
                        graphDecl,
                    )
                }
            }
        }

        // Register top-level @Provides, @ScopeKey, and @Inject @Ui screens.
        for (fn in contributedFunctions) {
            if (
                fn.hasAnnotation(InjectIds.Inject, session) &&
                    fn.hasAnnotation(InjectIds.Ui, session)
            ) {
                val screenDef = extractScreenDef(fn, bindings, session)
                if (screenDef != null) {
                    screens += screenDef
                }
            } else {
                registerFunctionContribution(
                    fn,
                    session,
                    keyedScopes,
                    scopeKeys,
                    ::registerBinding,
                    graphDecl,
                )
            }
        }

        // Check duplicate screens for the same route type.
        val screenByRoute = LinkedHashMap<BindingKey, FirScreenDef>()
        for (scr in screens) {
            val prev = screenByRoute.put(scr.routeKey, scr)
            if (prev != null) {
                reporter.reportOn(
                    graphDecl.source,
                    CrowInjectErrors.CR2002_DUPLICATE_BINDING,
                    "route ${scr.routeKey}",
                    "${prev.fn.name} and ${scr.fn.name}",
                )
            }
        }

        // 4. Validate every entry point on @AppGraph interface itself (properties & 0-arg
        // functions).
        for (decl in graphDecl.declarations) {
            when (decl) {
                is FirProperty ->
                    if (decl.isAbstract) {
                        val q = findQualifierFqName(decl.annotations, session)
                        val targetKey =
                            BindingKey(decl.returnTypeRef.coneType.toCanonicalTypeKey(session), q)
                        validateDependencyChain(
                            entryName = "$graphName.${decl.name}",
                            dep =
                                FirDep(
                                    targetKey,
                                    DepKind.DIRECT,
                                    hasDefault = false,
                                    paramName = decl.name.asString(),
                                ),
                            consumerScope = rootScope,
                            extraVisibleScopes = emptySet(),
                            localBindings = emptyMap(),
                            bindings = bindings,
                            scopeParents = scopeParents,
                            source = decl.source ?: graphDecl.source,
                        )
                    }
                is FirNamedFunction ->
                    if (decl.isAbstract && decl.valueParameters.isEmpty()) {
                        val q = findQualifierFqName(decl.annotations, session)
                        val targetKey =
                            BindingKey(decl.returnTypeRef.coneType.toCanonicalTypeKey(session), q)
                        validateDependencyChain(
                            entryName = "$graphName.${decl.name}()",
                            dep =
                                FirDep(
                                    targetKey,
                                    DepKind.DIRECT,
                                    hasDefault = false,
                                    paramName = decl.name.asString(),
                                ),
                            consumerScope = rootScope,
                            extraVisibleScopes = emptySet(),
                            localBindings = emptyMap(),
                            bindings = bindings,
                            scopeParents = scopeParents,
                            source = decl.source ?: graphDecl.source,
                        )
                    }
                else -> Unit
            }
        }

        // 5. Validate every binding in the graph (missing deps, cycles, scope rules).
        // An unbound dependency of a Screen (or Subtree) binding is taken as the screen's route
        // only when it looks like one; anything else is a forgotten binding (CR2001).
        val screenRouteKeys = screens.mapTo(HashSet()) { it.routeKey }
        val isRouteDep = { dep: FirDep ->
            dep.isRouteType || dep.key in screenRouteKeys || dep.paramName == "route"
        }
        for (binding in bindings.values) {
            if (binding.isInput) continue
            // Screen-scoped bindings may depend on a screen's route type; those are validated per
            // screen below
            // (and checked for cycles/scope violations here for any bindings that exist).
            val isScreenOrSubtree =
                binding.scope == InjectIds.Screen || binding.scope == InjectIds.Subtree
            val bindingExtraScopes = buildSet {
                if (binding.requiredScope != null) {
                    var cur: ClassId? = binding.requiredScope
                    while (cur != null && add(cur)) cur = scopeParents[cur]
                }
            }
            if (isScreenOrSubtree) {
                val routeKeys =
                    binding.deps
                        .filter { it.key !in bindings && !it.hasDefault && isRouteDep(it) }
                        .mapTo(LinkedHashSet()) { it.key }
                if (routeKeys.size > 1)
                    reporter.reportOn(
                        graphDecl.source,
                        CrowInjectErrors.CR2001_MISSING_BINDING,
                        "${binding.key} takes ${routeKeys.size} routes (${routeKeys.joinToString()}); " +
                            "a Screen binding takes at most one route, the screen's own",
                    )
            }
            for (dep in binding.deps) {
                if (isScreenOrSubtree && dep.key !in bindings && !dep.hasDefault && isRouteDep(dep)) {
                    // The route of the screen it's injected on: a matching @Inject @Ui screen
                    // binds it (checked per screen below), or the screen graph checks it at run
                    // time.
                    continue
                }
                validateDependencyChain(
                    entryName = binding.key.toString(),
                    dep = dep,
                    consumerScope =
                        if (binding.scope == InjectIds.Unscoped) rootScope else binding.scope,
                    extraVisibleScopes = bindingExtraScopes,
                    localBindings = emptyMap(),
                    bindings = bindings,
                    scopeParents = scopeParents,
                    source = graphDecl.source,
                    initialChain = listOf(binding.key),
                    validateScope = binding.scope != InjectIds.Unscoped,
                    deferRouteDep = isRouteDep,
                )
            }
        }

        // 6. Validate @ScopeKey functions (evaluated in the keyed scope's parent scope).
        for ((ksId, sk) in scopeKeys) {
            val parentScope = scopeParents[ksId] ?: InjectIds.App
            for (dep in sk.deps) {
                validateDependencyChain(
                    entryName = "@ScopeKey(${ksId.shortClassName}) ${sk.fn.name}",
                    dep = dep,
                    consumerScope = parentScope,
                    extraVisibleScopes = emptySet(),
                    localBindings = emptyMap(),
                    bindings = bindings,
                    scopeParents = scopeParents,
                    source = graphDecl.source,
                )
            }
        }

        // 7. Validate every @Inject @Ui screen with its own route bound in Screen scope (+
        // @InScope).
        for (scr in screens) {
            val localRoute =
                mapOf(
                    scr.routeKey to
                        FirBinding(
                            key = scr.routeKey,
                            scope = InjectIds.Screen,
                            description = "route ${scr.routeKey}",
                            deps = emptyList(),
                        )
                )
            val extraScopes = buildSet {
                if (scr.requiredScope != null) {
                    var cur: ClassId? = scr.requiredScope
                    while (cur != null && add(cur)) cur = scopeParents[cur]
                }
            }
            for (dep in scr.deps) {
                validateDependencyChain(
                    entryName = "${scr.fn.name}(${scr.routeKey})",
                    dep = dep,
                    consumerScope = InjectIds.Screen,
                    extraVisibleScopes = extraScopes,
                    localBindings = localRoute,
                    bindings = bindings,
                    scopeParents = scopeParents,
                    source = graphDecl.source,
                )
            }
        }
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun registerFunctionContribution(
        fn: FirNamedFunctionSymbol,
        session: FirSession,
        keyedScopes: Set<ClassId>,
        scopeKeys: MutableMap<ClassId, FirScopeKeyDef>,
        registerBinding: (FirBinding) -> Unit,
        graphDecl: FirRegularClass,
    ) {
        val providesAnn = fn.getAnnotationByClassId(InjectIds.Provides, session)
        if (providesAnn != null) {
            val scopeFromProvides = providesAnn.kclassArg("scope", 0) ?: InjectIds.Unscoped
            val scopeFromScoped =
                fn.getAnnotationByClassId(InjectIds.Scoped, session)?.kclassArg("scope", 0)
            val effectiveScope =
                if (scopeFromProvides != InjectIds.Unscoped) scopeFromProvides
                else (scopeFromScoped ?: InjectIds.Unscoped)
            val qualifier = findQualifierFqName(fn.annotations, session)
            val returnKey = BindingKey(fn.resolvedReturnType.toCanonicalTypeKey(session), qualifier)
            val deps = fn.valueParameterSymbols.map { it.toFirDep(session) }
            registerBinding(
                FirBinding(
                    key = returnKey,
                    scope = effectiveScope,
                    description = "@Provides ${fn.callableId.callableName}",
                    deps = deps,
                )
            )
        }

        val skAnn = fn.getAnnotationByClassId(InjectIds.ScopeKey, session)
        if (skAnn != null) {
            val targetScope = skAnn.kclassArg("scope", 0)
            if (targetScope == null || targetScope !in keyedScopes) {
                reporter.reportOn(
                    graphDecl.source,
                    CrowInjectErrors.CR2007_INVALID_INJECT,
                    fn.name.asString(),
                    "@ScopeKey target '${targetScope?.shortClassName ?: "?"}' is not a @KeyedScope object",
                )
            } else if (targetScope in scopeKeys) {
                reporter.reportOn(
                    graphDecl.source,
                    CrowInjectErrors.CR2002_DUPLICATE_BINDING,
                    "@ScopeKey(${targetScope.shortClassName})",
                    "${scopeKeys[targetScope]!!.fn.name} and ${fn.name}",
                )
            } else {
                scopeKeys[targetScope] =
                    FirScopeKeyDef(
                        scopeId = targetScope,
                        fn = fn,
                        deps = fn.valueParameterSymbols.map { it.toFirDep(session) },
                    )
            }
        }
    }

    private fun extractScreenDef(
        fn: FirNamedFunctionSymbol,
        bindings: Map<BindingKey, FirBinding>,
        session: FirSession,
    ): FirScreenDef? {
        val params = fn.valueParameterSymbols
        if (params.isEmpty()) return null
        val routeParam =
            params.firstOrNull { it.name.asString() == "route" }
                ?: params.firstOrNull { p ->
                    val key =
                        BindingKey(
                            p.resolvedReturnType.toCanonicalTypeKey(session),
                            findQualifierFqName(p.annotations, session),
                        )
                    !p.hasDefaultValue && key !in bindings
                }
                ?: params.first()
        val routeKey = BindingKey(routeParam.resolvedReturnType.toCanonicalTypeKey(session), null)
        val requiredScope =
            fn.getAnnotationByClassId(InjectIds.InScope, session)?.kclassArg("scope", 0)
        val deps = params.filter { it !== routeParam }.map { it.toFirDep(session) }
        return FirScreenDef(fn, routeKey, requiredScope, deps)
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun validateDependencyChain(
        entryName: String,
        dep: FirDep,
        consumerScope: ClassId,
        extraVisibleScopes: Set<ClassId>,
        localBindings: Map<BindingKey, FirBinding>,
        bindings: Map<BindingKey, FirBinding>,
        scopeParents: Map<ClassId, ClassId?>,
        source: org.jetbrains.kotlin.KtSourceElement?,
        initialChain: List<BindingKey> = emptyList(),
        validateScope: Boolean = true,
        // Outside a screen, a Screen/Subtree binding's missing route-like deps may be the route a
        // screen binds: those chains are checked per screen (step 7), where the route is known.
        deferRouteDep: ((FirDep) -> Boolean)? = null,
    ) {
        val visited = HashSet<BindingKey>()

        fun dfs(
            currentDep: FirDep,
            enclosingScope: ClassId,
            enclosingExtraScopes: Set<ClassId>,
            checkScope: Boolean,
            chain: List<BindingKey>,
            displayChain: List<String>,
        ) {
            val key = currentDep.key
            val target = localBindings[key] ?: bindings[key]
            if (target == null) {
                if (currentDep.hasDefault)
                    return // optional dependency via Kotlin default parameter value
                val inScreen =
                    enclosingScope == InjectIds.Screen || enclosingScope == InjectIds.Subtree
                if (deferRouteDep != null && inScreen && deferRouteDep(currentDep)) return
                val hint =
                    if (deferRouteDep != null && inScreen)
                        " (if it's the screen's route, name the parameter `route` or make " +
                            "its type implement crow.router.Route)"
                    else ""
                reporter.reportOn(
                    source,
                    CrowInjectErrors.CR2001_MISSING_BINDING,
                    (displayChain + key.toString()).joinToString(" -> ") + hint,
                )
                return
            }

            // Scope lifetime check
            if (checkScope && target.scope != InjectIds.Unscoped) {
                val visible =
                    isScopeWithin(enclosingScope, target.scope, scopeParents) ||
                        target.scope in enclosingExtraScopes
                if (!visible) {
                    reporter.reportOn(
                        source,
                        CrowInjectErrors.CR2004_SCOPE_VIOLATION,
                        "${displayChain.last()} (in ${enclosingScope.shortClassName}) cannot depend on $key (in ${target.scope.shortClassName})",
                    )
                    return
                }
            }
            if (checkScope && target.requiredScope != null) {
                val reqVisible =
                    isScopeWithin(enclosingScope, target.requiredScope, scopeParents) ||
                        target.requiredScope in enclosingExtraScopes
                if (!reqVisible) {
                    reporter.reportOn(
                        source,
                        CrowInjectErrors.CR2004_SCOPE_VIOLATION,
                        "${displayChain.last()} (in ${enclosingScope.shortClassName}) cannot depend on $key (requires @InScope(${target.requiredScope.shortClassName}))",
                    )
                    return
                }
            }

            // Cycle check: Lazy<T> and () -> T break cycles.
            if (currentDep.kind == DepKind.DIRECT) {
                val cycleStart = chain.indexOf(key)
                if (cycleStart >= 0) {
                    val cyclePath =
                        (chain.subList(cycleStart, chain.size) + key).joinToString(" -> ")
                    reporter.reportOn(source, CrowInjectErrors.CR2003_DEPENDENCY_CYCLE, cyclePath)
                    return
                }
            } else {
                // Even through Lazy/Provider, don't re-traverse an already-checked node.
                if (key in chain) return
            }

            if (!visited.add(key)) return

            val nextScope = if (target.scope == InjectIds.Unscoped) enclosingScope else target.scope
            val nextExtra = buildSet {
                if (target.scope == InjectIds.Unscoped) addAll(enclosingExtraScopes)
                if (target.requiredScope != null) {
                    var cur: ClassId? = target.requiredScope
                    while (cur != null && add(cur)) cur = scopeParents[cur]
                }
            }
            val nextCheckScope = checkScope || target.scope != InjectIds.Unscoped
            val nextChain = if (currentDep.kind == DepKind.DIRECT) chain + key else listOf(key)
            for (childDep in target.deps) {
                dfs(
                    childDep,
                    nextScope,
                    nextExtra,
                    nextCheckScope,
                    nextChain,
                    displayChain + key.toString(),
                )
            }
        }

        dfs(dep, consumerScope, extraVisibleScopes, validateScope, initialChain, listOf(entryName))
    }

    private fun collectSameFileCreateGraphInputs(
        file: FirFile,
        graphId: ClassId,
        session: FirSession,
        out: MutableSet<String>,
    ) {
        file.accept(
            object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    element.acceptChildren(this)
                }

                override fun visitFunctionCall(functionCall: FirFunctionCall) {
                    val callee = functionCall.calleeReference.toResolvedCallableSymbol()
                    if (callee?.callableId == InjectIds.createGraph) {
                        val typeArg =
                            functionCall.typeArguments.firstOrNull()?.let {
                                (it
                                        as?
                                        org.jetbrains.kotlin.fir.types.FirTypeProjectionWithVariance)
                                    ?.typeRef
                                    ?.coneType
                                    ?.classId
                            }
                        if (typeArg == graphId) {
                            for (arg in functionCall.arguments) {
                                collectInputArgTypes(arg, session, out)
                            }
                        }
                    }
                    super.visitFunctionCall(functionCall)
                }
            }
        )
    }

    private fun collectInputArgTypes(
        expr: FirExpression,
        session: FirSession,
        out: MutableSet<String>,
    ) {
        when (expr) {
            is FirVarargArgumentsExpression -> {
                for (a in expr.arguments) collectInputArgTypes(a, session, out)
            }
            is FirNamedArgumentExpression -> {
                if (expr.name.asString() != "replace")
                    collectInputArgTypes(expr.expression, session, out)
            }
            is FirAnonymousFunctionExpression -> Unit // replace lambda
            is FirWrappedArgumentExpression -> collectInputArgTypes(expr.expression, session, out)
            else -> {
                val t = expr.resolvedType
                val cid = t.classId
                if (
                    cid != null &&
                        cid.packageFqName == StandardClassIds.BASE_KOTLIN_PACKAGE &&
                        cid.shortClassName.asString().startsWith("Function")
                ) {
                    return
                }
                out += session.collectTypeAndSupertypeKeys(t)
            }
        }
    }
}

// --- Function Checker --------------------------------------------------------------------------

private class InjectFunctionChecker : FirNamedFunctionChecker(MppCheckerKind.Common) {
    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirNamedFunction) {
        val session = context.session
        val sym = declaration.symbol
        if (sym.hasAnnotation(InjectIds.Inject, session)) {
            if (!sym.hasAnnotation(InjectIds.Ui, session)) {
                reporter.reportOn(
                    declaration.source,
                    CrowInjectErrors.CR2007_INVALID_INJECT,
                    declaration.name.asString(),
                    "@Inject on a function is only supported on @Ui screen functions",
                )
            } else if (declaration.valueParameters.isEmpty()) {
                reporter.reportOn(
                    declaration.source,
                    CrowInjectErrors.CR2007_INVALID_INJECT,
                    declaration.name.asString(),
                    "@Inject @Ui screen must declare a route parameter",
                )
            }
        }
    }
}

// --- Call Checker (createGraph & Overrides CR2006) ---------------------------------------------

@OptIn(SymbolInternals::class)
private class InjectCallChecker(private val cache: InjectAnalysisCache) :
    FirFunctionCallChecker(MppCheckerKind.Common) {

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        val session = context.session
        val callee = expression.calleeReference.toResolvedCallableSymbol() ?: return

        if (callee.callableId == InjectIds.createGraph && callee.typeParameterSymbols.size == 1) {
            val typeArg =
                expression.typeArguments
                    .firstOrNull()
                    ?.let { it as? org.jetbrains.kotlin.fir.types.FirTypeProjectionWithVariance }
                    ?.typeRef
                    ?.coneType
            val graphSym = typeArg?.toRegularClassSymbol(session)
            if (graphSym == null || !graphSym.hasAnnotation(InjectIds.AppGraph, session)) {
                reporter.reportOn(
                    expression.source,
                    CrowInjectErrors.CR2007_INVALID_INJECT,
                    typeArg?.toString() ?: "createGraph",
                    "type argument of createGraph<G>() must be an @AppGraph interface",
                )
                return
            }
            // Record inputs for IR even if createGraph is in another file from @AppGraph.
            val passedTypes = LinkedHashSet<String>()
            for (arg in expression.arguments) {
                when (arg) {
                    is FirVarargArgumentsExpression ->
                        arg.arguments.forEach {
                            passedTypes += session.collectTypeAndSupertypeKeys(it.resolvedType)
                        }
                    is FirAnonymousFunctionExpression -> Unit
                    is FirNamedArgumentExpression ->
                        if (arg.name.asString() != "replace") {
                            passedTypes +=
                                session.collectTypeAndSupertypeKeys(arg.expression.resolvedType)
                        }
                    else -> {
                        val t = arg.resolvedType
                        val cid = t.classId
                        if (cid == null || !cid.shortClassName.asString().startsWith("Function")) {
                            passedTypes += session.collectTypeAndSupertypeKeys(t)
                        }
                    }
                }
            }
            cache.recordGraphInputs(graphSym.classId, passedTypes)
            // Verify every explicitly declared @AppGraph(inputs = [...]) was supplied.
            val ann = graphSym.getAnnotationByClassId(InjectIds.AppGraph, session)
            for (required in ann?.kclassArrayArg("inputs").orEmpty()) {
                val reqKey = required.asSingleFqName().asString()
                if (reqKey !in passedTypes) {
                    reporter.reportOn(
                        expression.source,
                        CrowInjectErrors.CR2001_MISSING_BINDING,
                        "createGraph<${graphSym.classId.shortClassName}> requires input $reqKey",
                    )
                }
            }
            return
        }

        if (callee.callableId == InjectIds.Overrides) {
            checkOverridesCall(expression)
        }
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkOverridesCall(call: FirFunctionCall) {
        val session = context.session
        val enclosingFn =
            context.containingElements.lastOrNull { it is FirFunction } as? FirFunction
        // An @Inject @Ui screen, or a file-route @Page (which InjectHost gives a Screen graph).
        val insideInjectedScreen =
            enclosingFn != null &&
                enclosingFn.hasAnnotation(InjectIds.Ui, session) &&
                (enclosingFn.hasAnnotation(InjectIds.Inject, session) ||
                    enclosingFn.hasAnnotation(InjectIds.Page, session))

        // Inspect replace<T>(...) / replaceQualified<T, Q>(...) inside the replace lambda argument.
        val replaceArg = call.arguments.firstOrNull() ?: return
        replaceArg.accept(
            object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    element.acceptChildren(this)
                }

                override fun visitFunctionCall(functionCall: FirFunctionCall) {
                    val sym = functionCall.calleeReference.toResolvedCallableSymbol()
                    val fnName = sym?.name?.asString()
                    if (
                        sym?.callableId?.classId == InjectIds.Replacements &&
                            (fnName == "replace" || fnName == "replaceQualified") &&
                            functionCall.typeArguments.isNotEmpty()
                    ) {
                        val targetType =
                            (functionCall.typeArguments.first()
                                    as?
                                    org.jetbrains.kotlin.fir.types.FirTypeProjectionWithVariance)
                                ?.typeRef
                                ?.coneType
                        val targetKey = targetType?.toCanonicalTypeKey(session)
                        if (targetType != null && targetKey != null) {
                            val boundScope = findStaticBindingScope(targetType, targetKey, session)
                            if (
                                boundScope != null &&
                                    isForbiddenOverrideScope(boundScope, insideInjectedScreen)
                            ) {
                                reporter.reportOn(
                                    functionCall.source,
                                    CrowInjectErrors.CR2006_INVALID_OVERRIDE,
                                    "$targetKey lives in the ${boundScope.shortClassName} scope above this subtree",
                                )
                            }
                        }
                    }
                    super.visitFunctionCall(functionCall)
                }
            }
        )
    }

    private fun isForbiddenOverrideScope(scopeId: ClassId, insideInjectedScreen: Boolean): Boolean {
        if (scopeId == InjectIds.Unscoped || scopeId == InjectIds.Subtree) return false
        if (scopeId == InjectIds.App || scopeId == InjectIds.Host) return true
        if (scopeId == InjectIds.Screen && insideInjectedScreen) return true
        // Custom @KeyedScope also lives above UI subtrees inside it.
        return scopeId !in InjectIds.BuiltInScopeParents
    }

    /**
     * Finds the static scope of a binding for [targetType] / [targetKey] if visible in this module.
     */
    private fun findStaticBindingScope(
        targetType: ConeKotlinType,
        targetKey: String,
        session: FirSession,
    ): ClassId? {
        // 1. Direct @Scoped / @ContributesBinding on target class itself
        val cls = targetType.toRegularClassSymbol(session)
        if (cls != null) {
            cls.getAnnotationByClassId(InjectIds.Scoped, session)?.kclassArg("scope", 0)?.let {
                return it
            }
            cls.getAnnotationByClassId(InjectIds.ContributesBinding, session)
                ?.kclassArg("scope", 0)
                ?.let {
                    return it
                }
        }
        // 2. Any @ContributesBinding in this module binding targetKey
        for (sym in
            session.predicateBasedProvider.getSymbolsByPredicate(
                CrowInjectPredicates.CONTRIBUTED_CLASSES
            )) {
            val c = sym as? FirRegularClassSymbol ?: continue
            val cb = c.getAnnotationByClassId(InjectIds.ContributesBinding, session) ?: continue
            val bound = resolveBoundType(c, cb, session) ?: continue
            if (bound.asSingleFqName().asString() == targetKey) {
                return cb.kclassArg("scope", 0)
            }
        }
        // 3. Any @Provides function in this module returning targetKey
        for (sym in
            session.predicateBasedProvider.getSymbolsByPredicate(
                CrowInjectPredicates.CONTRIBUTED_FUNCTIONS
            )) {
            val fn = sym as? FirNamedFunctionSymbol ?: continue
            val prov = fn.getAnnotationByClassId(InjectIds.Provides, session) ?: continue
            if (fn.resolvedReturnType.toCanonicalTypeKey(session) == targetKey) {
                val sc = prov.kclassArg("scope", 0) ?: InjectIds.Unscoped
                if (sc != InjectIds.Unscoped) return sc
                fn.getAnnotationByClassId(InjectIds.Scoped, session)?.kclassArg("scope", 0)?.let {
                    return it
                }
            }
        }
        return null
    }
}

// --- Shared resolution utilities ---------------------------------------------------------------

@OptIn(SymbolInternals::class, DirectDeclarationsAccess::class)
private fun FirValueParameterSymbol.toFirDep(session: FirSession): FirDep {
    val qualifier = findQualifierFqName(annotations, session)
    val rawType = resolvedReturnType.fullyExpandedType(session)
    val classId = rawType.classId
    return when {
        classId == InjectIds.Lazy &&
            rawType is ConeClassLikeType &&
            rawType.typeArguments.size == 1 -> {
            val inner = rawType.typeArguments[0].type ?: rawType
            FirDep(
                BindingKey(inner.toCanonicalTypeKey(session), qualifier),
                DepKind.LAZY,
                hasDefaultValue,
                name.asString(),
            )
        }
        classId == ClassId(StandardClassIds.BASE_KOTLIN_PACKAGE, Name.identifier("Function0")) &&
            rawType is ConeClassLikeType &&
            rawType.typeArguments.size == 1 -> {
            val inner = rawType.typeArguments[0].type ?: rawType
            FirDep(
                BindingKey(inner.toCanonicalTypeKey(session), qualifier),
                DepKind.PROVIDER,
                hasDefaultValue,
                name.asString(),
            )
        }
        else ->
            FirDep(
                BindingKey(rawType.toCanonicalTypeKey(session), qualifier),
                DepKind.DIRECT,
                hasDefaultValue,
                name.asString(),
                isRouteType =
                    InjectIds.ROUTE_TYPE_KEY in session.collectTypeAndSupertypeKeys(rawType),
            )
    }
}

@OptIn(DirectDeclarationsAccess::class)
private fun findInjectConstructor(
    cls: FirRegularClassSymbol,
    session: FirSession,
): FirConstructorSymbol? {
    if (cls.classKind != ClassKind.CLASS || cls.modality == Modality.ABSTRACT) return null
    val ctors = cls.declarationSymbols.filterIsInstance<FirConstructorSymbol>()
    val annotated = ctors.filter { it.hasAnyInject(session) }
    if (annotated.isNotEmpty()) return annotated.first()
    if (cls.hasAnyInject(session)) {
        return ctors.firstOrNull { it.isPrimary } ?: ctors.singleOrNull()
    }
    return null
}

private fun resolveBoundType(
    cls: FirRegularClassSymbol,
    cbAnn: FirAnnotation,
    session: FirSession,
): ClassId? {
    val explicit = cbAnn.kclassArg("boundType", 1)?.takeIf { it != StandardClassIds.Unit }
    if (explicit != null) return explicit
    val direct =
        cls.resolvedSuperTypes
            .mapNotNull { it.fullyExpandedType(session).classId }
            .filter { it != StandardClassIds.Any }
    return direct.singleOrNull()
}

private fun isValidScopeClass(scopeId: ClassId, session: FirSession): Boolean {
    if (scopeId == InjectIds.Unscoped || scopeId in InjectIds.BuiltInScopeParents) return true
    val sym =
        session.symbolProvider.getClassLikeSymbolByClassId(scopeId) as? FirRegularClassSymbol
            ?: return false
    if (sym.hasAnnotation(InjectIds.KeyedScope, session)) return true
    return InjectIds.Scope in collectAllSupertypeClassIds(sym, session)
}

private fun collectAllSupertypeClassIds(
    start: FirRegularClassSymbol,
    session: FirSession,
): Set<ClassId> {
    val out = HashSet<ClassId>()
    val queue = ArrayDeque<FirRegularClassSymbol>()
    queue += start
    while (queue.isNotEmpty()) {
        val c = queue.removeFirst()
        for (st in c.resolvedSuperTypes) {
            val cid = st.fullyExpandedType(session).classId ?: continue
            if (out.add(cid)) {
                st.toRegularClassSymbol(session)?.let { queue += it }
            }
        }
    }
    return out
}
