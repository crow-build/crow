package crow.compiler.inject

import org.jetbrains.kotlin.GeneratedDeclarationKey
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.Visibilities
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess
import org.jetbrains.kotlin.fir.declarations.FirClassLikeDeclaration
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.declarations.hasAnnotation
import org.jetbrains.kotlin.fir.declarations.utils.isAbstract
import org.jetbrains.kotlin.fir.declarations.utils.isLocal
import org.jetbrains.kotlin.fir.declarations.utils.visibility
import org.jetbrains.kotlin.fir.extensions.ExperimentalTopLevelDeclarationsGenerationApi
import org.jetbrains.kotlin.fir.extensions.FirDeclarationGenerationExtension
import org.jetbrains.kotlin.fir.extensions.FirDeclarationPredicateRegistrar
import org.jetbrains.kotlin.fir.extensions.FirSupertypeGenerationExtension
import org.jetbrains.kotlin.fir.extensions.MemberGenerationContext
import org.jetbrains.kotlin.fir.extensions.NestedClassGenerationContext
import org.jetbrains.kotlin.fir.extensions.predicate.LookupPredicate
import org.jetbrains.kotlin.fir.extensions.predicateBasedProvider
import org.jetbrains.kotlin.fir.plugin.createConstructor
import org.jetbrains.kotlin.fir.plugin.createMemberFunction
import org.jetbrains.kotlin.fir.plugin.createMemberProperty
import org.jetbrains.kotlin.fir.plugin.createNestedClass
import org.jetbrains.kotlin.fir.plugin.createTopLevelClass
import org.jetbrains.kotlin.fir.resolve.defaultType
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.fir.symbols.SymbolInternals
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeStarProjection
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.types.constructType
import org.jetbrains.kotlin.fir.types.createArrayType
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames

internal object CrowInjectKey : GeneratedDeclarationKey() {
    override fun toString(): String = "CrowInjectKey"
}

internal object CrowInjectPredicates {
    val APP_GRAPH: LookupPredicate = LookupPredicate.create {
        annotated(InjectIds.AppGraph.asSingleFqName())
    }

    val CONTRIBUTED_CLASSES: LookupPredicate = LookupPredicate.create {
        annotated(
            InjectIds.ContributesBinding.asSingleFqName(),
            InjectIds.Inject.asSingleFqName(),
            InjectIds.JavaxInject.asSingleFqName(),
            InjectIds.JakartaInject.asSingleFqName(),
            InjectIds.KeyedScope.asSingleFqName(),
            InjectIds.Scoped.asSingleFqName(),
        ) or
            hasAnnotated(
                InjectIds.Inject.asSingleFqName(),
                InjectIds.JavaxInject.asSingleFqName(),
                InjectIds.JakartaInject.asSingleFqName(),
                InjectIds.Provides.asSingleFqName(),
                InjectIds.ScopeKey.asSingleFqName(),
            )
    }

    val CONTRIBUTED_FUNCTIONS: LookupPredicate = LookupPredicate.create {
        annotated(
            InjectIds.Provides.asSingleFqName(),
            InjectIds.ScopeKey.asSingleFqName(),
            InjectIds.Inject.asSingleFqName(),
        )
    }
}

/**
 * Automatically adds `crow.inject.CrowGraph` as a supertype of every `@AppGraph` interface so users
 * write `@AppGraph interface Graph` and can pass it straight to `InjectHost(graph)` and call
 * `graph.close()`.
 */
internal class CrowInjectSupertypeGenerator(session: FirSession) :
    FirSupertypeGenerationExtension(session) {
    override fun FirDeclarationPredicateRegistrar.registerPredicates() {
        register(CrowInjectPredicates.APP_GRAPH)
    }

    override fun needTransformSupertypes(declaration: FirClassLikeDeclaration): Boolean =
        declaration is FirRegularClass &&
            declaration.classKind == ClassKind.INTERFACE &&
            session.predicateBasedProvider.matches(CrowInjectPredicates.APP_GRAPH, declaration)

    override fun computeAdditionalSupertypes(
        classLikeDeclaration: FirClassLikeDeclaration,
        resolvedSupertypes: List<FirResolvedTypeRef>,
        typeResolver: TypeResolveService,
    ): List<ConeKotlinType> {
        val crowGraph =
            session.symbolProvider.getClassLikeSymbolByClassId(InjectIds.CrowGraph)
                ?: return emptyList()
        if (resolvedSupertypes.any { it.coneType.classId == InjectIds.CrowGraph })
            return emptyList()
        return listOf(crowGraph.constructType(emptyArray(), isMarkedNullable = false))
    }
}

/**
 * Generates:
 * 1. Cross-module discovery hint interfaces in `crow.inject.hints` for every non-private
 *    contributed class (`C__*` with `fun target(): TargetClass`) and top-level function
 *    (`F__<pkg>__<name>`).
 * 2. Nested `CrowImpl` implementation classes inside every `@AppGraph` interface (whose bodies are
 *    populated by `InjectLowering` in IR).
 */
@OptIn(
    ExperimentalTopLevelDeclarationsGenerationApi::class,
    SymbolInternals::class,
    DirectDeclarationsAccess::class,
)
internal class CrowInjectDeclarationGenerator(session: FirSession) :
    FirDeclarationGenerationExtension(session) {

    override fun FirDeclarationPredicateRegistrar.registerPredicates() {
        register(
            CrowInjectPredicates.APP_GRAPH,
            CrowInjectPredicates.CONTRIBUTED_CLASSES,
            CrowInjectPredicates.CONTRIBUTED_FUNCTIONS,
        )
    }

    override fun hasPackage(packageFqName: FqName): Boolean = packageFqName == InjectIds.HINTS_PKG

    private val classHints: Map<ClassId, FirRegularClassSymbol> by lazy {
        val out = LinkedHashMap<ClassId, FirRegularClassSymbol>()
        fun addClassHint(cls: FirRegularClassSymbol) {
            if (cls.isLocal) return
            if (cls.rawStatus.visibility == Visibilities.Private) return
            if (session.predicateBasedProvider.matches(CrowInjectPredicates.APP_GRAPH, cls)) return
            if (cls.classId.packageFqName == InjectIds.HINTS_PKG) return
            val hintId = ClassId(InjectIds.HINTS_PKG, InjectHintNames.classHintName(cls.classId))
            out[hintId] = cls
        }
        for (sym in
            session.predicateBasedProvider.getSymbolsByPredicate(
                CrowInjectPredicates.CONTRIBUTED_CLASSES
            )) {
            val cls = sym as? FirRegularClassSymbol ?: continue
            addClassHint(cls)
        }
        // Also emit class hints for `object` containers holding member `@Provides` / `@ScopeKey`
        // functions.
        for (sym in
            session.predicateBasedProvider.getSymbolsByPredicate(
                CrowInjectPredicates.CONTRIBUTED_FUNCTIONS
            )) {
            val fn = sym as? FirNamedFunctionSymbol ?: continue
            val ownerClassId = fn.callableId.classId ?: continue
            if (fn.rawStatus.visibility == Visibilities.Private) continue
            val owners = session.predicateBasedProvider.getOwnersOfDeclaration(fn.fir)
            val ownerCls = owners?.lastOrNull() as? FirRegularClassSymbol ?: continue
            if (ownerCls.classKind == ClassKind.OBJECT) addClassHint(ownerCls)
        }
        out
    }

    private val functionHints: Set<ClassId> by lazy {
        val out = LinkedHashSet<ClassId>()
        for (sym in
            session.predicateBasedProvider.getSymbolsByPredicate(
                CrowInjectPredicates.CONTRIBUTED_FUNCTIONS
            )) {
            val fn = sym as? FirNamedFunctionSymbol ?: continue
            if (fn.callableId.classId != null)
                continue // member functions are discovered via their containing class hint
            if (fn.rawStatus.visibility == Visibilities.Private) continue
            out += ClassId(InjectIds.HINTS_PKG, InjectHintNames.functionHintName(fn.callableId))
        }
        out
    }

    override fun getTopLevelClassIds(): Set<ClassId> = classHints.keys + functionHints

    override fun generateTopLevelClassLikeDeclaration(classId: ClassId): FirClassLikeSymbol<*>? {
        if (classId.packageFqName != InjectIds.HINTS_PKG) return null
        if (classId !in classHints && classId !in functionHints) return null
        return createTopLevelClass(classId, CrowInjectKey, ClassKind.INTERFACE) {
                visibility = Visibilities.Public
                modality = Modality.ABSTRACT
            }
            .symbol
    }

    override fun getNestedClassifiersNames(
        classSymbol: FirClassSymbol<*>,
        context: NestedClassGenerationContext,
    ): Set<Name> {
        if (
            classSymbol is FirRegularClassSymbol &&
                classSymbol.classKind == ClassKind.INTERFACE &&
                session.predicateBasedProvider.matches(CrowInjectPredicates.APP_GRAPH, classSymbol)
        ) {
            return setOf(InjectIds.CROW_IMPL_NAME)
        }
        return emptySet()
    }

    override fun generateNestedClassLikeDeclaration(
        owner: FirClassSymbol<*>,
        name: Name,
        context: NestedClassGenerationContext,
    ): FirClassLikeSymbol<*>? {
        if (name != InjectIds.CROW_IMPL_NAME) return null
        if (
            owner !is FirRegularClassSymbol ||
                !session.predicateBasedProvider.matches(CrowInjectPredicates.APP_GRAPH, owner)
        )
            return null
        return createNestedClass(owner, name, CrowInjectKey, ClassKind.CLASS) {
                visibility = Visibilities.Public
                modality = Modality.FINAL
                superType(owner.defaultType())
            }
            .symbol
    }

    override fun getCallableNamesForClass(
        classSymbol: FirClassSymbol<*>,
        context: MemberGenerationContext,
    ): Set<Name> {
        // Class hint interface: single `fun target(): TargetClass` method.
        if (classSymbol.classId in classHints) {
            return setOf(InjectIds.HINT_TARGET_FN)
        }
        // Generated `MyGraph.CrowImpl` class.
        val graphOwner = appGraphOwnerOf(classSymbol) ?: return emptySet()
        val names = LinkedHashSet<Name>()
        names += SpecialNames.INIT
        names += CROW_GRAPH_PROP_NAMES
        names += CROW_GRAPH_FN_NAMES
        for (decl in graphOwner.fir.declarations) {
            when (decl) {
                is org.jetbrains.kotlin.fir.declarations.FirProperty ->
                    if (decl.isAbstract) names += decl.name
                is org.jetbrains.kotlin.fir.declarations.FirNamedFunction ->
                    if (decl.isAbstract) names += decl.name
                else -> Unit
            }
        }
        return names
    }

    override fun generateConstructors(
        context: MemberGenerationContext
    ): List<FirConstructorSymbol> {
        appGraphOwnerOf(context.owner) ?: return emptyList()
        val replacementsSym =
            session.symbolProvider.getClassLikeSymbolByClassId(InjectIds.Replacements)
                ?: return emptyList()
        val anyArrayType = session.builtinTypes.anyType.coneType.createArrayType()
        val replacementsType = replacementsSym.constructType(emptyArray(), isMarkedNullable = false)
        val ctor =
            createConstructor(
                context.owner,
                CrowInjectKey,
                isPrimary = true,
                generateDelegatedNoArgConstructorCall = true,
            ) {
                visibility = Visibilities.Public
                valueParameter(Name.identifier("inputs"), anyArrayType)
                valueParameter(Name.identifier("replacements"), replacementsType)
            }
        return listOf(ctor.symbol)
    }

    override fun generateProperties(
        callableId: CallableId,
        context: MemberGenerationContext?,
    ): List<FirPropertySymbol> {
        val owner = context?.owner ?: return emptyList()
        val graphOwner = appGraphOwnerOf(owner) ?: return emptyList()
        val name = callableId.callableName
        val returnType: ConeKotlinType =
            when (name) {
                NAME_SCOPE -> classType(InjectIds.Scope)
                NAME_PARENT -> classType(InjectIds.CrowGraph, nullable = true)
                NAME_OWNER -> classType(InjectIds.Owner)
                NAME_ROUTES -> classType(InjectIds.RouteScreenRegistry)
                else -> {
                    val prop =
                        graphOwner.fir.declarations
                            .filterIsInstance<org.jetbrains.kotlin.fir.declarations.FirProperty>()
                            .firstOrNull { it.isAbstract && it.name == name } ?: return emptyList()
                    prop.returnTypeRef.coneType
                }
            } ?: return emptyList()
        val prop =
            createMemberProperty(
                owner,
                CrowInjectKey,
                name,
                returnType,
                isVal = true,
                hasBackingField = false,
            ) {
                visibility = Visibilities.Public
                modality = Modality.FINAL
                status { isOverride = true }
            }
        return listOf(prop.symbol)
    }

    override fun generateFunctions(
        callableId: CallableId,
        context: MemberGenerationContext?,
    ): List<FirNamedFunctionSymbol> {
        val owner = context?.owner ?: return emptyList()
        // 1. Class hint interface `fun target(): TargetClass`
        val hintTarget = classHints[owner.classId]
        if (hintTarget != null && callableId.callableName == InjectIds.HINT_TARGET_FN) {
            val typeArgs: Array<org.jetbrains.kotlin.fir.types.ConeTypeProjection> =
                Array(hintTarget.typeParameterSymbols.size) { ConeStarProjection }
            val targetType = hintTarget.constructType(typeArgs, isMarkedNullable = false)
            val fn =
                createMemberFunction(owner, CrowInjectKey, InjectIds.HINT_TARGET_FN, targetType) {
                    visibility = Visibilities.Public
                    modality = Modality.ABSTRACT
                }
            return listOf(fn.symbol)
        }

        // 2. `MyGraph.CrowImpl` methods
        val graphOwner = appGraphOwnerOf(owner) ?: return emptyList()
        val name = callableId.callableName
        val stringType = session.builtinTypes.stringType.coneType
        val anyNType = session.builtinTypes.nullableAnyType.coneType
        val boolType = session.builtinTypes.booleanType.coneType
        val unitType = session.builtinTypes.unitType.coneType

        return when (name) {
            NAME_RESOLVE ->
                listOf(
                    createMemberFunction(owner, CrowInjectKey, name, anyNType) {
                            visibility = Visibilities.Public
                            modality = Modality.FINAL
                            status { isOverride = true }
                            valueParameter(Name.identifier("key"), stringType)
                        }
                        .symbol
                )
            NAME_CAN_OVERRIDE ->
                listOf(
                    createMemberFunction(owner, CrowInjectKey, name, boolType) {
                            visibility = Visibilities.Public
                            modality = Modality.FINAL
                            status { isOverride = true }
                            valueParameter(Name.identifier("key"), stringType)
                        }
                        .symbol
                )
            NAME_CREATE_KEYED -> {
                val crowGraphType = classType(InjectIds.CrowGraph) ?: return emptyList()
                val ownerType = classType(InjectIds.Owner) ?: return emptyList()
                listOf(
                    createMemberFunction(owner, CrowInjectKey, name, crowGraphType) {
                            visibility = Visibilities.Public
                            modality = Modality.FINAL
                            status { isOverride = true }
                            valueParameter(Name.identifier("scopeId"), stringType)
                            valueParameter(Name.identifier("owner"), ownerType)
                            valueParameter(Name.identifier("uiParent"), crowGraphType)
                        }
                        .symbol
                )
            }
            NAME_CREATE_SCREEN -> {
                val crowGraphType = classType(InjectIds.CrowGraph) ?: return emptyList()
                val crowGraphNType = classType(InjectIds.CrowGraph, nullable = true)
                val ownerType = classType(InjectIds.Owner) ?: return emptyList()
                val anyType = session.builtinTypes.anyType.coneType
                listOf(
                    createMemberFunction(owner, CrowInjectKey, name, crowGraphNType ?: return emptyList()) {
                            visibility = Visibilities.Public
                            modality = Modality.FINAL
                            status { isOverride = true }
                            valueParameter(Name.identifier("route"), anyType)
                            valueParameter(Name.identifier("owner"), ownerType)
                            valueParameter(Name.identifier("uiParent"), crowGraphType)
                        }
                        .symbol
                )
            }
            NAME_READ_SCOPE_KEY ->
                listOf(
                    createMemberFunction(owner, CrowInjectKey, name, anyNType) {
                            visibility = Visibilities.Public
                            modality = Modality.FINAL
                            status { isOverride = true }
                            valueParameter(Name.identifier("scopeId"), stringType)
                        }
                        .symbol
                )
            NAME_CLOSE ->
                listOf(
                    createMemberFunction(owner, CrowInjectKey, name, unitType) {
                            visibility = Visibilities.Public
                            modality = Modality.FINAL
                            status { isOverride = true }
                        }
                        .symbol
                )
            else -> {
                val matching =
                    graphOwner.fir.declarations
                        .filterIsInstance<org.jetbrains.kotlin.fir.declarations.FirNamedFunction>()
                        .filter { it.isAbstract && it.name == name }
                matching.map { abstractFn ->
                    createMemberFunction(
                            owner,
                            CrowInjectKey,
                            name,
                            abstractFn.returnTypeRef.coneType,
                        ) {
                            visibility = Visibilities.Public
                            modality = Modality.FINAL
                            status { isOverride = true }
                            for (vp in abstractFn.valueParameters) {
                                valueParameter(vp.name, vp.returnTypeRef.coneType)
                            }
                        }
                        .symbol
                }
            }
        }
    }

    private fun appGraphOwnerOf(classSymbol: FirClassSymbol<*>): FirRegularClassSymbol? {
        if (classSymbol.name != InjectIds.CROW_IMPL_NAME) return null
        val outerId = classSymbol.classId.outerClassId ?: return null
        val outer =
            session.symbolProvider.getClassLikeSymbolByClassId(outerId) as? FirRegularClassSymbol
                ?: return null
        return if (session.predicateBasedProvider.matches(CrowInjectPredicates.APP_GRAPH, outer))
            outer
        else null
    }

    private fun classType(classId: ClassId, nullable: Boolean = false): ConeKotlinType? {
        val sym = session.symbolProvider.getClassLikeSymbolByClassId(classId) ?: return null
        return sym.constructType(emptyArray(), isMarkedNullable = nullable)
    }

    private companion object {
        val NAME_SCOPE = Name.identifier("scope")
        val NAME_PARENT = Name.identifier("parent")
        val NAME_OWNER = Name.identifier("owner")
        val NAME_ROUTES = Name.identifier("routes")
        val NAME_RESOLVE = Name.identifier("resolve")
        val NAME_CAN_OVERRIDE = Name.identifier("canOverrideInSubtree")
        val NAME_CREATE_KEYED = Name.identifier("createKeyedScope")
        val NAME_READ_SCOPE_KEY = Name.identifier("readScopeKey")
        val NAME_CREATE_SCREEN = Name.identifier("createScreenGraph")
        val NAME_CLOSE = Name.identifier("close")

        val CROW_GRAPH_PROP_NAMES = setOf(NAME_SCOPE, NAME_PARENT, NAME_OWNER, NAME_ROUTES)
        val CROW_GRAPH_FN_NAMES =
            setOf(
                NAME_RESOLVE,
                NAME_CAN_OVERRIDE,
                NAME_CREATE_KEYED,
                NAME_CREATE_SCREEN,
                NAME_READ_SCOPE_KEY,
                NAME_CLOSE,
            )
    }
}
