package crow.compiler.inject

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.IrBlockBodyBuilder
import org.jetbrains.kotlin.ir.builders.IrBuilderWithScope
import org.jetbrains.kotlin.ir.builders.declarations.addConstructor
import org.jetbrains.kotlin.ir.builders.declarations.addField
import org.jetbrains.kotlin.ir.builders.declarations.addFunction
import org.jetbrains.kotlin.ir.builders.declarations.addGetter
import org.jetbrains.kotlin.ir.builders.declarations.addProperty
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irBranch
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irCallConstructor
import org.jetbrains.kotlin.ir.builders.irElseBranch
import org.jetbrains.kotlin.ir.builders.irEqeqeq
import org.jetbrains.kotlin.ir.builders.irEquals
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irGetField
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irIfThen
import org.jetbrains.kotlin.ir.builders.irIfThenElse
import org.jetbrains.kotlin.ir.builders.irNotIs
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irSetField
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.builders.irWhen
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrConstructor
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrField
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrClassReference
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrDelegatingConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.impl.IrAnnotationImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrDelegatingConstructorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrSpreadElementImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrVarargImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrStarProjection
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.classId
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.createThisReceiverParameter
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.getAnnotation
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.hasDefaultValue
import org.jetbrains.kotlin.ir.util.isObject
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.util.patchDeclarationParents
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.util.properties
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.StandardClassIds
import org.jetbrains.kotlin.types.Variance
import org.jetbrains.kotlin.util.OperatorNameConventions

/**
 * K2 IR lowering for `crow-inject` (`docs/proposal/INJECT.md`).
 *
 * Runs AFTER `SavedKeyLowering` and BEFORE `UiScopeLowering`, so generated `RouteScreenRegistry`
 * mounts emit plain `invokeUi({ Screen(...) }, ui)` calls that `UiScopeLowering` lowers with full
 * cross-module `$ui: UiScope` support.
 *
 * Pass 1 populates every FIR-generated `@AppGraph` `CrowImpl` class with:
 * - Thread-safe double-checked lazy slots (zero map lookup on hot path).
 * - Compile-time reverse-topological disposal via `closeSlots(owner, ...)`.
 * - Direct-call provider methods, `resolve(key)`, `canOverrideInSubtree(key)`.
 * - Nested `@KeyedScope` child graph classes (`createKeyedScope`, `readScopeKey`).
 * - Per-screen generated graph classes and `RouteScreenRegistry` (`RoutesImpl`).
 *
 * Pass 2 rewrites:
 * - `createGraph<G>(*inputs, replace)` -> direct `G.CrowImpl(inputsArray, replacements)`.
 * - `inject<T>()` / `injectQualified<T, Q>()` -> `injectByKey<T>("<canonicalKey>")`.
 * - `Replacements.replace<T>(v)` / `replaceQualified<T, Q>(v)` -> `replaceByKey("<canonicalKey>",
 *   v)`.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class InjectLowering(
    private val pluginContext: IrPluginContext,
    private val cache: InjectAnalysisCache,
) {
    private val irBuiltIns = pluginContext.irBuiltIns
    private val finder = pluginContext.finderForBuiltins()

    // Runtime symbols (null if crow-inject is not on this module's classpath).
    private val crowGraphCls = finder.findClass(InjectIds.CrowGraph)
    private val scopeCls = finder.findClass(InjectIds.Scope)
    private val routeRegistryCls = finder.findClass(InjectIds.RouteScreenRegistry)
    private val replacementsCls = finder.findClass(InjectIds.Replacements)
    private val injectLockCls = finder.findClass(InjectIds.InjectLock)
    private val uninitializedSlotCls = finder.findClass(InjectIds.UninitializedSlot)
    private val ownerCls = finder.findClass(InjectIds.Owner)
    private val uiScopeCls = finder.findClass(InjectIds.UiScope)

    private val appScopeObj = finder.findClass(InjectIds.App)
    private val screenScopeObj = finder.findClass(InjectIds.Screen)
    private val volatileAnnCls =
        finder.findClass(ClassId(FqName("kotlin.concurrent"), Name.identifier("Volatile")))
            ?: finder.findClass(ClassId(FqName("kotlin.jvm"), Name.identifier("Volatile")))

    private val createDetachedGraphOwnerFn = refFn(InjectIds.createDetachedGraphOwner)
    private val checkGraphOpenFn = refFn(InjectIds.checkGraphOpen)
    private val initGraphSlotFn = refFn(InjectIds.initGraphSlot)
    private val closeSlotsFn = refFn(InjectIds.closeSlots)
    private val mountInjectedScreenFn = refFn(InjectIds.mountInjectedScreen)
    private val obtainScreenGraphFn = refFn(InjectIds.obtainScreenGraph)
    private val screenRouteMismatchFn = refFn(InjectIds.screenRouteMismatch)
    private val screenRouteKeyFn = refFn(InjectIds.screenRouteKey)
    private val resolveInEnclosingScreenFn = refFn(InjectIds.resolveInEnclosingScreen)
    private val injectByKeyFn = refFn(InjectIds.injectByKey)
    private val invokeUiFn = refFn(InjectIds.invokeUi)
    private val currentOwnerFn =
        refFn(CallableId(InjectIds.SIGNALS_PKG, Name.identifier("currentOwner")))
    private val kotlinLazyFn =
        finder.findFunctions(InjectIds.kotlinLazy).firstOrNull { it.owner.parameters.size == 1 }
    private val kotlinErrorFn =
        finder.findFunctions(CallableId(FqName("kotlin"), Name.identifier("error"))).firstOrNull {
            it.owner.parameters.size == 1
        }

    private fun refFn(id: CallableId): IrSimpleFunctionSymbol? =
        finder.findFunctions(id).singleOrNull()

    fun lower(module: IrModuleFragment) {
        if (
            crowGraphCls == null ||
                replacementsCls == null ||
                injectLockCls == null ||
                uninitializedSlotCls == null
        ) {
            return
        }
        // Collect all in-module classes and top-level functions.
        val moduleClasses = LinkedHashSet<IrClass>()
        val moduleTopFunctions = LinkedHashSet<IrSimpleFunction>()
        val appGraphs = ArrayList<Pair<IrClass, IrClass>>() // (graphInterface, crowImplClass)

        module.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitClass(declaration: IrClass) {
                    if (
                        declaration.hasAnnotation(InjectIds.AppGraph.asSingleFqName()) &&
                            declaration.kind == ClassKind.INTERFACE
                    ) {
                        val impl =
                            declaration.declarations.filterIsInstance<IrClass>().firstOrNull {
                                it.name == InjectIds.CROW_IMPL_NAME
                            }
                        if (impl != null) {
                            appGraphs += declaration to impl
                        }
                    } else if (declaration.name != InjectIds.CROW_IMPL_NAME) {
                        moduleClasses += declaration
                    }
                    super.visitClass(declaration)
                }

                override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                    if (
                        declaration.parent is org.jetbrains.kotlin.ir.declarations.IrFile ||
                            declaration.parent is
                                org.jetbrains.kotlin.ir.declarations.IrPackageFragment
                    ) {
                        moduleTopFunctions += declaration
                    }
                    super.visitSimpleFunction(declaration)
                }
            }
        )

        // Pass 1: Populate every @AppGraph's CrowImpl in this module.
        if (appGraphs.isNotEmpty()) {
            val allClasses = LinkedHashSet<IrClass>(moduleClasses)
            for (cid in cache.contributedClasses) {
                finder.findClass(cid)?.owner?.let { allClasses += it }
            }
            val allFunctions = LinkedHashSet<IrSimpleFunction>(moduleTopFunctions)
            for (fid in cache.contributedFunctions) {
                for (sym in finder.findFunctions(fid)) {
                    allFunctions += sym.owner
                }
            }
            for ((graphIface, implClass) in appGraphs) {
                generateAppGraphImpl(graphIface, implClass, allClasses, allFunctions)
            }
        }

        // Pass 2: Rewrite createGraph<G>(...), inject<T>(), injectQualified<T, Q>(), and
        // Replacements.replace<T>(...).
        module.transformChildrenVoid(CallSiteRewriter())
    }

    // --- IR model for one @AppGraph ------------------------------------------------------------

    private enum class IrDepKind {
        DIRECT,
        LAZY,
        PROVIDER,
    }

    private data class IrDep(
        val key: BindingKey,
        val kind: IrDepKind,
        val irType: IrType, // inner dependency type (unwrapped from Lazy / Function0)
        val paramIndex: Int,
        val hasDefault: Boolean,
    )

    private sealed class IrBinding {
        abstract val key: BindingKey
        abstract val scope: ClassId
        abstract val irType: IrType
        abstract val deps: List<IrDep>

        data class Input(
            override val key: BindingKey,
            override val scope: ClassId,
            override val irType: IrType,
        ) : IrBinding() {
            override val deps: List<IrDep>
                get() = emptyList()
        }

        data class ObjectBinding(
            override val key: BindingKey,
            override val scope: ClassId,
            override val irType: IrType,
            val cls: IrClass,
        ) : IrBinding() {
            override val deps: List<IrDep>
                get() = emptyList()
        }

        data class CtorBinding(
            override val key: BindingKey,
            override val scope: ClassId,
            override val irType: IrType,
            val ctor: IrConstructor,
            override val deps: List<IrDep>,
        ) : IrBinding()

        data class ProvidesBinding(
            override val key: BindingKey,
            override val scope: ClassId,
            override val irType: IrType,
            val fn: IrSimpleFunction,
            val receiverObj: IrClass?,
            override val deps: List<IrDep>,
        ) : IrBinding()
    }

    private data class IrScopeKeyDef(
        val scopeId: ClassId,
        val fn: IrSimpleFunction,
        val receiverObj: IrClass?,
        val deps: List<IrDep>,
    )

    private data class IrScreenDef(
        val fn: IrSimpleFunction,
        val routeParamIndex: Int,
        val routeKey: BindingKey,
        val routeType: IrType,
        val requiredScope: ClassId?,
        val deps: List<IrDep>,
    )

    private class GraphPlan(
        val graphIface: IrClass,
        val rootScope: ClassId,
        val scopeParents: Map<ClassId, ClassId?>,
        val keyedScopeClasses: Map<ClassId, IrClass>,
        val scopeKeys: Map<ClassId, IrScopeKeyDef>,
        val bindings: Map<BindingKey, IrBinding>,
        val screens: List<IrScreenDef>,
    )

    private fun buildPlan(
        graphIface: IrClass,
        allClasses: Set<IrClass>,
        allFunctions: Set<IrSimpleFunction>,
    ): GraphPlan {
        val appGraphAnn = graphIface.getAnnotation(InjectIds.AppGraph.asSingleFqName())
        val rootScope = appGraphAnn?.kclassArg(0) ?: InjectIds.App

        val scopeParents = LinkedHashMap<ClassId, ClassId?>(InjectIds.BuiltInScopeParents)
        val keyedScopeClasses = LinkedHashMap<ClassId, IrClass>()
        for (cls in allClasses) {
            val ksAnn = cls.getAnnotation(InjectIds.KeyedScope.asSingleFqName()) ?: continue
            val cid = cls.classId ?: continue
            val parent = ksAnn.kclassArg(0) ?: InjectIds.App
            scopeParents[cid] = parent
            keyedScopeClasses[cid] = cls
        }

        val bindings = LinkedHashMap<BindingKey, IrBinding>()
        val scopeKeys = LinkedHashMap<ClassId, IrScopeKeyDef>()
        val screens = ArrayList<IrScreenDef>()

        // Collect input type keys from @AppGraph(inputs = [...]) and recorded createGraph calls.
        val inputTypeMap = LinkedHashMap<String, IrType>()
        if (appGraphAnn != null) {
            for (inputCid in appGraphAnn.kclassArrayArg(1)) {
                val cls = finder.findClass(inputCid)?.owner
                if (cls != null) {
                    collectIrTypeAndSupertypes(cls.defaultType, inputTypeMap)
                }
            }
        }
        val graphCid = graphIface.classId
        if (graphCid != null) {
            for (typeKey in cache.graphCallInputs[graphCid].orEmpty()) {
                if (typeKey !in inputTypeMap) {
                    resolveIrTypeFromKey(typeKey)?.let { inputTypeMap[typeKey] = it }
                }
            }
        }
        for ((typeKey, irType) in inputTypeMap) {
            val bk = BindingKey(typeKey)
            bindings.putIfAbsent(bk, IrBinding.Input(bk, rootScope, irType))
        }

        // Contributed classes
        for (cls in allClasses) {
            if (cls.classId?.packageFqName == InjectIds.HINTS_PKG) continue
            val cbAnn = cls.getAnnotation(InjectIds.ContributesBinding.asSingleFqName())
            val scopedAnn = cls.getAnnotation(InjectIds.Scoped.asSingleFqName())
            val effectiveScope =
                cbAnn?.kclassArg(0) ?: scopedAnn?.kclassArg(0) ?: InjectIds.Unscoped
            val qualifier = cls.findIrQualifierFqName()
            val ctor = findIrInjectConstructor(cls)

            if (ctor != null || (cls.isObject && cbAnn != null)) {
                val targetType: IrType? =
                    if (cbAnn != null) {
                        resolveIrBoundType(cls, cbAnn)
                    } else {
                        cls.defaultType
                    }
                if (targetType != null) {
                    val key = BindingKey(targetType.toCanonicalTypeKey(), qualifier)
                    val binding =
                        if (cls.isObject) {
                            IrBinding.ObjectBinding(key, effectiveScope, targetType, cls)
                        } else {
                            IrBinding.CtorBinding(
                                key,
                                effectiveScope,
                                targetType,
                                ctor!!,
                                ctor.extractIrDeps(),
                            )
                        }
                    bindings.putIfAbsent(key, binding)
                }
            }

            if (cls.isObject) {
                for (fn in cls.functions) {
                    registerIrFunction(fn, cls, keyedScopeClasses.keys, bindings, scopeKeys)
                }
            }
        }

        // Top-level functions
        for (fn in allFunctions) {
            if (
                fn.hasAnnotation(InjectIds.Inject.asSingleFqName()) &&
                    fn.hasAnnotation(InjectIds.Ui.asSingleFqName())
            ) {
                extractIrScreen(fn, bindings)?.let { screens += it }
            } else {
                registerIrFunction(fn, null, keyedScopeClasses.keys, bindings, scopeKeys)
            }
        }

        return GraphPlan(
            graphIface,
            rootScope,
            scopeParents,
            keyedScopeClasses,
            scopeKeys,
            bindings,
            screens,
        )
    }

    private fun registerIrFunction(
        fn: IrSimpleFunction,
        receiverObj: IrClass?,
        keyedScopes: Set<ClassId>,
        bindings: MutableMap<BindingKey, IrBinding>,
        scopeKeys: MutableMap<ClassId, IrScopeKeyDef>,
    ) {
        val provAnn = fn.getAnnotation(InjectIds.Provides.asSingleFqName())
        if (provAnn != null) {
            val s1 = provAnn.kclassArg(0) ?: InjectIds.Unscoped
            val s2 = fn.getAnnotation(InjectIds.Scoped.asSingleFqName())?.kclassArg(0)
            val effectiveScope = if (s1 != InjectIds.Unscoped) s1 else (s2 ?: InjectIds.Unscoped)
            val qualifier = fn.findIrQualifierFqName()
            val key = BindingKey(fn.returnType.toCanonicalTypeKey(), qualifier)
            bindings.putIfAbsent(
                key,
                IrBinding.ProvidesBinding(
                    key,
                    effectiveScope,
                    fn.returnType,
                    fn,
                    receiverObj,
                    fn.extractIrDeps(),
                ),
            )
        }
        val skAnn = fn.getAnnotation(InjectIds.ScopeKey.asSingleFqName())
        if (skAnn != null) {
            val targetScope = skAnn.kclassArg(0)
            if (targetScope != null && targetScope in keyedScopes) {
                scopeKeys.putIfAbsent(
                    targetScope,
                    IrScopeKeyDef(targetScope, fn, receiverObj, fn.extractIrDeps()),
                )
            }
        }
    }

    private fun extractIrScreen(
        fn: IrSimpleFunction,
        bindings: Map<BindingKey, IrBinding>,
    ): IrScreenDef? {
        val regularParams = fn.parameters.filter { it.kind == IrParameterKind.Regular }
        if (regularParams.isEmpty()) return null
        val routeParam =
            regularParams.firstOrNull { it.name.asString() == "route" }
                ?: regularParams.firstOrNull { p ->
                    val bk = BindingKey(p.type.toCanonicalTypeKey(), p.findIrQualifierFqName())
                    !p.hasDefaultValue() && bk !in bindings
                }
                ?: regularParams.first()
        val routeKey = BindingKey(routeParam.type.toCanonicalTypeKey(), null)
        val requiredScope = fn.getAnnotation(InjectIds.InScope.asSingleFqName())?.kclassArg(0)
        val deps = regularParams.filter { it !== routeParam }.map { it.toIrDep() }
        return IrScreenDef(
            fn,
            routeParam.indexInParameters,
            routeKey,
            routeParam.type,
            requiredScope,
            deps,
        )
    }

    // --- Graph class generation ----------------------------------------------------------------

    private fun generateAppGraphImpl(
        graphIface: IrClass,
        implClass: IrClass,
        allClasses: Set<IrClass>,
        allFunctions: Set<IrSimpleFunction>,
    ) {
        val plan = buildPlan(graphIface, allClasses, allFunctions)
        val anyArrayType = irBuiltIns.arrayClass.typeWith(irBuiltIns.anyType)
        val replacementsType = replacementsCls!!.defaultType
        val lockType = injectLockCls!!.defaultType
        val ownerType = ownerCls!!.defaultType
        val routesType = routeRegistryCls!!.defaultType

        // 1. Add core fields on CrowImpl.
        val inputsField = implClass.addPrivateField("_inputs", anyArrayType)
        val replacementsField = implClass.addPrivateField("_replacements", replacementsType)
        val hasReplacementsField =
            implClass.addPrivateField("_hasReplacements", irBuiltIns.booleanType)
        val lockField = implClass.addPrivateField("_lock", lockType)
        val ownerField = implClass.addPrivateField("_owner", ownerType)
        val closedField =
            implClass.addPrivateField("_closed", irBuiltIns.booleanType, isFinal = false)
        val routesField = implClass.addPrivateField("_routes", routesType)

        // 2. Identify bindings belonging to rootScope (scoped slots) and all root-accessible
        // bindings.
        val rootResolvableUnscoped = rootResolvableUnscoped(plan)
        val rootBindings =
            plan.bindings.values.filter { b ->
                b.scope == plan.rootScope || b.key in rootResolvableUnscoped
            }
        val rootSlotFields = LinkedHashMap<BindingKey, IrField>()
        val rootGetters = LinkedHashMap<BindingKey, IrSimpleFunction>()

        for ((idx, b) in rootBindings.withIndex()) {
            if (
                b.scope == plan.rootScope && b !is IrBinding.Input && b !is IrBinding.ObjectBinding
            ) {
                rootSlotFields[b.key] =
                    implClass.addPrivateField(
                        "_slot_$idx",
                        irBuiltIns.anyNType,
                        isFinal = false,
                        volatile = true,
                    )
            }
            val getter = implClass.addFunction {
                name = Name.identifier("get\$$idx")
                returnType = b.irType
                visibility = DescriptorVisibilities.INTERNAL
                modality = Modality.FINAL
            }
            getter.setDispatchReceiver(implClass)
            rootGetters[b.key] = getter
        }

        // 3. Generate nested @KeyedScope child graph classes.
        val keyedGraphClasses = LinkedHashMap<ClassId, IrClass>()
        for ((ksId, ksCls) in plan.keyedScopeClasses) {
            val childCls =
                buildKeyedScopeGraphClass(
                    implClass = implClass,
                    plan = plan,
                    keyedScopeId = ksId,
                    keyedScopeObj = ksCls,
                    rootGetters = rootGetters,
                    replacementsField = replacementsField,
                    hasReplacementsField = hasReplacementsField,
                )
            implClass.declarations += childCls
            keyedGraphClasses[ksId] = childCls
        }

        // 4. Generate RoutesImpl + per-screen graph classes (if any @Inject @Ui screens exist).
        val routesImplClass: IrClass? =
            if (plan.screens.isNotEmpty()) {
                buildRoutesRegistryClass(
                        implClass = implClass,
                        plan = plan,
                        rootGetters = rootGetters,
                        keyedGraphClasses = keyedGraphClasses,
                        replacementsField = replacementsField,
                        hasReplacementsField = hasReplacementsField,
                    )
                    .also { implClass.declarations += it }
            } else {
                null
            }

        // 4b. The route-agnostic screen graph every NavHost screen and file-route page gets under
        // InjectHost (createScreenGraph); none when nothing is Screen-scoped.
        val dynamicScreenGraphClass: IrClass? =
            if (plan.bindings.values.any { it.scope == InjectIds.Screen }) {
                buildScreenGraphClass(
                        implClass = implClass,
                        plan = plan,
                        screen = null,
                        screenIndex = 0,
                        rootGetters = rootGetters,
                        replacementsField = replacementsField,
                        hasReplacementsField = hasReplacementsField,
                    )
                    .also { implClass.declarations += it }
            } else {
                null
            }

        // 5. Populate bodies of all rootGetters now that all getter symbols exist.
        for (b in rootBindings) {
            val getter = rootGetters[b.key]!!
            val slot = rootSlotFields[b.key]
            val scopeName = plan.rootScope.shortClassName.asString()
            populateGetterBody(
                getter = getter,
                binding = b,
                slotField = slot,
                savedKeyPrefix = null, // App scope doesn't use SavedStateRegistry
                scopeName = scopeName,
                thisReceiver = getter.dispatchReceiverParameter!!,
                lockExpr = { irGetField(irGet(getter.dispatchReceiverParameter!!), lockField) },
                ownerExpr = { irGetField(irGet(getter.dispatchReceiverParameter!!), ownerField) },
                closedExpr = { irGetField(irGet(getter.dispatchReceiverParameter!!), closedField) },
                inputsExpr = { irGetField(irGet(getter.dispatchReceiverParameter!!), inputsField) },
                replacementsExpr = {
                    irGetField(irGet(getter.dispatchReceiverParameter!!), replacementsField)
                },
                hasReplacementsExpr = {
                    irGetField(irGet(getter.dispatchReceiverParameter!!), hasReplacementsField)
                },
                resolveDepExpr = { dep, enclosingFn ->
                    buildDepExpr(
                        dep = dep,
                        enclosingFn = enclosingFn,
                        resolveDirect = { key, targetType ->
                            val targetGetter =
                                rootGetters[key]
                                    ?: error("Crow inject IR: missing root getter for $key")
                            irCall(targetGetter.symbol, targetType).apply {
                                dispatchReceiver = irGet(getter.dispatchReceiverParameter!!)
                            }
                        },
                    )
                },
            )
        }

        // 6. Populate CrowImpl primary constructor.
        val ctor = implClass.primaryConstructor!!
        populateRootConstructor(
            ctor = ctor,
            implClass = implClass,
            inputsField = inputsField,
            replacementsField = replacementsField,
            hasReplacementsField = hasReplacementsField,
            lockField = lockField,
            ownerField = ownerField,
            closedField = closedField,
            routesField = routesField,
            routesImplClass = routesImplClass,
            slotFields = rootSlotFields.values.toList(),
        )

        // 7. Populate FIR-generated CrowGraph properties & methods + user @AppGraph entry points.
        populateRootOverrides(
            implClass = implClass,
            plan = plan,
            ownerField = ownerField,
            lockField = lockField,
            closedField = closedField,
            routesField = routesField,
            rootSlotFields = rootSlotFields,
            rootGetters = rootGetters,
            keyedGraphClasses = keyedGraphClasses,
            dynamicScreenGraphClass = dynamicScreenGraphClass,
        )

        implClass.patchDeclarationParents()
    }

    private fun populateRootConstructor(
        ctor: IrConstructor,
        implClass: IrClass,
        inputsField: IrField,
        replacementsField: IrField,
        hasReplacementsField: IrField,
        lockField: IrField,
        ownerField: IrField,
        closedField: IrField,
        routesField: IrField,
        routesImplClass: IrClass?,
        slotFields: List<IrField>,
    ) {
        val existingStmts = (ctor.body as? IrBlockBody)?.statements?.toList().orEmpty()
        val inputsParam = ctor.parameters[0]
        val replacementsParam = ctor.parameters[1]
        val hasTypedFn =
            replacementsCls!!.owner.functions.single {
                it.name.asString() == "hasTypedReplacements"
            }
        val lockCtor = injectLockCls!!.owner.primaryConstructor!!
        val emptyRoutesProp =
            routeRegistryCls!!
                .owner
                .declarations
                .filterIsInstance<IrClass>()
                .single { it.isCompanion }
                .properties
                .single { it.name.asString() == "Empty" }

        ctor.body =
            DeclarationIrBuilder(pluginContext, ctor.symbol).irBlockBody {
                var hasDelegation = false
                for (stmt in existingStmts) {
                    if (stmt is IrDelegatingConstructorCall) hasDelegation = true
                    +stmt
                }
                if (!hasDelegation) {
                    val anyCtor = irBuiltIns.anyClass.owner.primaryConstructor!!
                    +irDelegatingCtorCall(anyCtor.symbol)
                }
                val thisRef = implClass.thisReceiver!!
                +irSetField(irGet(thisRef), inputsField, irGet(inputsParam))
                +irSetField(irGet(thisRef), replacementsField, irGet(replacementsParam))
                +irSetField(
                    irGet(thisRef),
                    hasReplacementsField,
                    irCall(hasTypedFn.symbol).apply { dispatchReceiver = irGet(replacementsParam) },
                )
                +irSetField(
                    irGet(thisRef),
                    lockField,
                    irCallConstructor(lockCtor.symbol, emptyList()),
                )
                +irSetField(irGet(thisRef), ownerField, irCall(createDetachedGraphOwnerFn!!))
                +irSetField(irGet(thisRef), closedField, irBoolean(false))
                if (routesImplClass != null) {
                    val rCtor = routesImplClass.primaryConstructor!!
                    +irSetField(
                        irGet(thisRef),
                        routesField,
                        irCallConstructor(rCtor.symbol, emptyList()).apply {
                            arguments[0] = irGet(thisRef)
                        },
                    )
                } else {
                    val companion =
                        routeRegistryCls.owner.declarations.filterIsInstance<IrClass>().single {
                            it.isCompanion
                        }
                    +irSetField(
                        irGet(thisRef),
                        routesField,
                        irCall(emptyRoutesProp.getter!!.symbol).apply {
                            dispatchReceiver = irGetObject(companion.symbol)
                        },
                    )
                }
                for (slot in slotFields) {
                    +irSetField(irGet(thisRef), slot, irGetObject(uninitializedSlotCls!!))
                }
            }
    }

    private fun populateRootOverrides(
        implClass: IrClass,
        plan: GraphPlan,
        ownerField: IrField,
        lockField: IrField,
        closedField: IrField,
        routesField: IrField,
        rootSlotFields: Map<BindingKey, IrField>,
        rootGetters: Map<BindingKey, IrSimpleFunction>,
        keyedGraphClasses: Map<ClassId, IrClass>,
        dynamicScreenGraphClass: IrClass?,
    ) {
        val rootScopeSymbol = finder.findClass(plan.rootScope) ?: appScopeObj!!

        // Properties: scope, parent, owner, routes, and any user-declared val on @AppGraph
        for (prop in implClass.properties) {
            val getter = prop.getter ?: continue
            val thisParam = getter.dispatchReceiverParameter!!
            getter.body =
                DeclarationIrBuilder(pluginContext, getter.symbol).irBlockBody {
                    when (prop.name.asString()) {
                        "scope" -> +irReturn(irGetObject(rootScopeSymbol))
                        "parent" -> +irReturn(irNull())
                        "owner" -> +irReturn(irGetField(irGet(thisParam), ownerField))
                        "routes" -> +irReturn(irGetField(irGet(thisParam), routesField))
                        else -> {
                            val ifaceProp =
                                plan.graphIface.properties.firstOrNull { it.name == prop.name }
                            val q = ifaceProp?.findIrQualifierFqName()
                            val key = BindingKey(getter.returnType.toCanonicalTypeKey(), q)
                            val target =
                                rootGetters[key]
                                    ?: error(
                                        "Crow inject IR: no binding for @AppGraph property ${prop.name}: $key"
                                    )
                            +irReturn(
                                irCall(target.symbol, getter.returnType).apply {
                                    dispatchReceiver = irGet(thisParam)
                                }
                            )
                        }
                    }
                }
        }

        // Functions: resolve, canOverrideInSubtree, createKeyedScope, createScreenGraph,
        // readScopeKey, close, and
        // user-declared funs
        for (fn in implClass.functions) {
            if (fn.name.asString().startsWith("get\$")) continue
            if (fn.isFakeOverride) continue
            val thisParam = fn.dispatchReceiverParameter ?: continue
            when (fn.name.asString()) {
                "resolve" -> {
                    val keyParam = fn.parameters[1]
                    fn.body =
                        DeclarationIrBuilder(pluginContext, fn.symbol).irBlockBody {
                            val branches = ArrayList<IrBranch>()
                            for ((bk, g) in rootGetters) {
                                branches +=
                                    irBranch(
                                        irEquals(irGet(keyParam), irString(bk.canonical)),
                                        irCall(g.symbol).apply {
                                            dispatchReceiver = irGet(thisParam)
                                        },
                                    )
                            }
                            branches +=
                                irElseBranch(
                                    irThrowIse(
                                        "No binding in ${plan.graphIface.name} for requested key"
                                    )
                                )
                            +irReturn(irWhen(irBuiltIns.anyNType, branches))
                        }
                }
                "canOverrideInSubtree" -> {
                    val keyParam = fn.parameters[1]
                    val forbiddenKeys =
                        plan.bindings.values
                            .filter { it.scope == plan.rootScope }
                            .map { it.key.canonical }
                    fn.body =
                        DeclarationIrBuilder(pluginContext, fn.symbol).irBlockBody {
                            if (forbiddenKeys.isEmpty()) {
                                +irReturn(irBoolean(true))
                            } else {
                                val branches =
                                    forbiddenKeys.map { k ->
                                        irBranch(
                                            irEquals(irGet(keyParam), irString(k)),
                                            irBoolean(false),
                                        )
                                    } + irElseBranch(irBoolean(true))
                                +irReturn(irWhen(irBuiltIns.booleanType, branches))
                            }
                        }
                }
                "createKeyedScope" -> {
                    val scopeIdParam = fn.parameters[1]
                    val ownerParam = fn.parameters[2]
                    val uiParentParam = fn.parameters[3]
                    fn.body =
                        DeclarationIrBuilder(pluginContext, fn.symbol).irBlockBody {
                            val branches = ArrayList<IrBranch>()
                            for ((ksId, childCls) in keyedGraphClasses) {
                                val childCtor = childCls.primaryConstructor!!
                                branches +=
                                    irBranch(
                                        irEquals(
                                            irGet(scopeIdParam),
                                            irString(ksId.asSingleFqName().asString()),
                                        ),
                                        irCallConstructor(childCtor.symbol, emptyList()).apply {
                                            arguments[0] = irGet(thisParam)
                                            arguments[1] = irGet(ownerParam)
                                            arguments[2] = irGet(uiParentParam)
                                        },
                                    )
                            }
                            branches +=
                                irElseBranch(
                                    irThrowIse(
                                        "No @KeyedScope registered in ${plan.graphIface.name}"
                                    )
                                )
                            +irReturn(irWhen(crowGraphCls!!.defaultType, branches))
                        }
                }
                "createScreenGraph" -> {
                    val routeParam = fn.parameters[1]
                    val ownerParam = fn.parameters[2]
                    val uiParentParam = fn.parameters[3]
                    fn.body =
                        DeclarationIrBuilder(pluginContext, fn.symbol).irBlockBody {
                            if (dynamicScreenGraphClass == null) {
                                +irReturn(irNull())
                            } else {
                                val ctor = dynamicScreenGraphClass.primaryConstructor!!
                                +irReturn(
                                    irCallConstructor(ctor.symbol, emptyList()).apply {
                                        arguments[0] = irGet(uiParentParam)
                                        arguments[1] = irGet(thisParam)
                                        arguments[2] = irGet(routeParam)
                                        arguments[3] = irGet(ownerParam)
                                    }
                                )
                            }
                        }
                }
                "readScopeKey" -> {
                    val scopeIdParam = fn.parameters[1]
                    fn.body =
                        DeclarationIrBuilder(pluginContext, fn.symbol).irBlockBody {
                            val branches = ArrayList<IrBranch>()
                            for ((ksId, sk) in plan.scopeKeys) {
                                val callExpr =
                                    irCall(sk.fn.symbol).apply {
                                        if (sk.receiverObj != null) {
                                            dispatchReceiver = irGetObject(sk.receiverObj.symbol)
                                        }
                                        for (dep in sk.deps) {
                                            val target = rootGetters[dep.key]
                                            if (target != null) {
                                                arguments[dep.paramIndex] =
                                                    buildDepExpr(dep, fn) { k, t ->
                                                        irCall(rootGetters[k]!!.symbol, t).apply {
                                                            dispatchReceiver = irGet(thisParam)
                                                        }
                                                    }
                                            }
                                        }
                                    }
                                branches +=
                                    irBranch(
                                        irEquals(
                                            irGet(scopeIdParam),
                                            irString(ksId.asSingleFqName().asString()),
                                        ),
                                        callExpr,
                                    )
                            }
                            branches +=
                                irElseBranch(
                                    irThrowIse("No @ScopeKey registered in ${plan.graphIface.name}")
                                )
                            +irReturn(irWhen(irBuiltIns.anyNType, branches))
                        }
                }
                "close" -> {
                    val closeOrder =
                        reverseTopologicalOrder(
                            scopedKeys = rootSlotFields.keys.toList(),
                            bindings = plan.bindings,
                        )
                    val orderedSlots = closeOrder.mapNotNull { rootSlotFields[it] }
                    populateCloseBody(
                        fn,
                        thisParam,
                        lockField,
                        closedField,
                        ownerField,
                        orderedSlots,
                    )
                }
                else -> {
                    // User-declared abstract function on @AppGraph
                    val ifaceFn =
                        plan.graphIface.functions.firstOrNull {
                            it.name == fn.name && it.parameters.size == fn.parameters.size
                        }
                    if (
                        ifaceFn != null && ifaceFn.parameters.size == 1
                    ) { // only dispatchReceiver -> 0-arg accessor
                        val q = ifaceFn.findIrQualifierFqName()
                        val key = BindingKey(fn.returnType.toCanonicalTypeKey(), q)
                        val target =
                            rootGetters[key]
                                ?: error(
                                    "Crow inject IR: no binding for @AppGraph function ${fn.name}: $key"
                                )
                        fn.body =
                            DeclarationIrBuilder(pluginContext, fn.symbol).irBlockBody {
                                +irReturn(
                                    irCall(target.symbol, fn.returnType).apply {
                                        dispatchReceiver = irGet(thisParam)
                                    }
                                )
                            }
                    }
                }
            }
        }
    }

    // --- Nested @KeyedScope child graph class --------------------------------------------------

    private fun buildKeyedScopeGraphClass(
        implClass: IrClass,
        plan: GraphPlan,
        keyedScopeId: ClassId,
        keyedScopeObj: IrClass,
        rootGetters: Map<BindingKey, IrSimpleFunction>,
        replacementsField: IrField,
        hasReplacementsField: IrField,
    ): IrClass {
        val clsName = Name.identifier("KeyedScopeImpl\$${keyedScopeId.shortClassName.asString()}")
        val cls =
            pluginContext.irFactory.buildClass {
                name = clsName
                kind = ClassKind.CLASS
                visibility = DescriptorVisibilities.INTERNAL
                modality = Modality.FINAL
            }
        cls.parent = implClass
        cls.superTypes = listOf(crowGraphCls!!.defaultType)
        cls.createThisReceiverParameter()

        val parentField = cls.addPrivateField("_parent", implClass.defaultType)
        // The graph this scope is mounted under (an Overrides boundary, a screen, or the root).
        val uiParentField = cls.addPrivateField("_uiParent", crowGraphCls.defaultType)
        val ownerField = cls.addPrivateField("_owner", ownerCls!!.defaultType)
        val lockField = cls.addPrivateField("_lock", injectLockCls!!.defaultType)
        val closedField = cls.addPrivateField("_closed", irBuiltIns.booleanType, isFinal = false)
        val scopeField = cls.addPrivateField("_scope", scopeCls!!.defaultType)

        val scopedBindings = plan.bindings.values.filter { it.scope == keyedScopeId }
        // Unscoped bindings between this scope's bindings are built here, where their keyed deps
        // are.
        val localUnscoped = reachableUnscoped(plan, scopedBindings.flatMap { it.deps })
        val localBindings = scopedBindings + localUnscoped.map { plan.bindings.getValue(it) }
        val slotFields = LinkedHashMap<BindingKey, IrField>()
        val getters = LinkedHashMap<BindingKey, IrSimpleFunction>()

        for ((idx, b) in localBindings.withIndex()) {
            if (b.scope == keyedScopeId && b !is IrBinding.ObjectBinding) {
                slotFields[b.key] =
                    cls.addPrivateField(
                        "_slot_$idx",
                        irBuiltIns.anyNType,
                        isFinal = false,
                        volatile = true,
                    )
            }
            val g = cls.addFunction {
                name = Name.identifier("get\$$idx")
                returnType = b.irType
                visibility = DescriptorVisibilities.INTERNAL
                modality = Modality.FINAL
            }
            g.setDispatchReceiver(cls)
            getters[b.key] = g
        }

        // Constructor(_parent: CrowImpl, owner: Owner)
        val ctor = cls.addConstructor {
            isPrimary = true
            visibility = DescriptorVisibilities.INTERNAL
        }
        val parentParam = ctor.addValueParameter("parent", implClass.defaultType)
        val ownerParam = ctor.addValueParameter("owner", ownerCls.defaultType)
        val uiParentParam = ctor.addValueParameter("uiParent", crowGraphCls.defaultType)
        val scopeCtor = scopeCls.owner.primaryConstructor!!
        val lockCtor = injectLockCls.owner.primaryConstructor!!
        val parentScopeGetter =
            crowGraphCls.owner.properties.single { it.name.asString() == "scope" }.getter!!

        ctor.body =
            DeclarationIrBuilder(pluginContext, ctor.symbol).irBlockBody {
                +irDelegatingCtorCall(irBuiltIns.anyClass.owner.primaryConstructor!!.symbol)
                val thisRef = cls.thisReceiver!!
                +irSetField(irGet(thisRef), parentField, irGet(parentParam))
                +irSetField(irGet(thisRef), uiParentField, irGet(uiParentParam))
                +irSetField(irGet(thisRef), ownerField, irGet(ownerParam))
                +irSetField(
                    irGet(thisRef),
                    lockField,
                    irCallConstructor(lockCtor.symbol, emptyList()),
                )
                +irSetField(irGet(thisRef), closedField, irBoolean(false))
                +irSetField(
                    irGet(thisRef),
                    scopeField,
                    irCallConstructor(scopeCtor.symbol, emptyList()).apply {
                        arguments[0] = irString(keyedScopeId.shortClassName.asString())
                        arguments[1] =
                            irCall(parentScopeGetter.symbol).apply {
                                dispatchReceiver = irGet(parentParam)
                            }
                    },
                )
                for (slot in slotFields.values) {
                    +irSetField(irGet(thisRef), slot, irGetObject(uninitializedSlotCls!!))
                }
            }

        // Populate getters for keyed-scope bindings
        for (b in localBindings) {
            val g = getters[b.key]!!
            val thisParam = g.dispatchReceiverParameter!!
            populateGetterBody(
                getter = g,
                binding = b,
                slotField = slotFields[b.key],
                savedKeyPrefix = if (b.scope == keyedScopeId) "di:${b.key.canonical}" else null,
                scopeName = keyedScopeId.shortClassName.asString(),
                thisReceiver = thisParam,
                lockExpr = { irGetField(irGet(thisParam), lockField) },
                ownerExpr = { irGetField(irGet(thisParam), ownerField) },
                closedExpr = { irGetField(irGet(thisParam), closedField) },
                inputsExpr = { null },
                replacementsExpr = {
                    irGetField(irGetField(irGet(thisParam), parentField), replacementsField)
                },
                hasReplacementsExpr = {
                    irGetField(irGetField(irGet(thisParam), parentField), hasReplacementsField)
                },
                uiParentExpr = { irGetField(irGet(thisParam), uiParentField) },
                resolveDepExpr = { dep, enclosingFn ->
                    buildDepExpr(dep, enclosingFn) { k, t ->
                        val local = getters[k]
                        if (local != null) {
                            irCall(local.symbol, t).apply { dispatchReceiver = irGet(thisParam) }
                        } else {
                            val rootG =
                                rootGetters[k]
                                    ?: error(
                                        "Crow inject IR: missing dependency $k for keyed scope $keyedScopeId"
                                    )
                            irCall(rootG.symbol, t).apply {
                                dispatchReceiver = irGetField(irGet(thisParam), parentField)
                            }
                        }
                    }
                },
            )
        }

        // Override CrowGraph properties & methods
        addCrowGraphPropertyOverride(cls, "scope", scopeCls.defaultType) { thisParam ->
            irGetField(irGet(thisParam), scopeField)
        }
        addCrowGraphPropertyOverride(cls, "parent", crowGraphCls.defaultType.makeNullable()) {
            thisParam ->
            irGetField(irGet(thisParam), uiParentField)
        }
        addCrowGraphPropertyOverride(cls, "owner", ownerCls.defaultType) { thisParam ->
            irGetField(irGet(thisParam), ownerField)
        }
        val parentRoutesGetter =
            crowGraphCls.owner.properties.single { it.name.asString() == "routes" }.getter!!
        addCrowGraphPropertyOverride(cls, "routes", routeRegistryCls!!.defaultType) { thisParam ->
            irCall(parentRoutesGetter.symbol).apply {
                dispatchReceiver = irGetField(irGet(thisParam), parentField)
            }
        }

        val resolveSuper = crowGraphCls.owner.functions.single { it.name.asString() == "resolve" }
        val resolveFn = cls.addFunction {
            name = Name.identifier("resolve")
            returnType = irBuiltIns.anyNType
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
        }
        resolveFn.overriddenSymbols = listOf(resolveSuper.symbol)
        val resThis = resolveFn.setDispatchReceiver(cls)
        val resKeyParam = resolveFn.addValueParameter("key", irBuiltIns.stringType)
        resolveFn.body =
            DeclarationIrBuilder(pluginContext, resolveFn.symbol).irBlockBody {
                val branches = ArrayList<IrBranch>()
                for ((bk, g) in getters) {
                    branches +=
                        irBranch(
                            irEquals(irGet(resKeyParam), irString(bk.canonical)),
                            irCall(g.symbol).apply { dispatchReceiver = irGet(resThis) },
                        )
                }
                branches +=
                    irElseBranch(
                        irCall(resolveSuper.symbol).apply {
                            dispatchReceiver = irGetField(irGet(resThis), uiParentField)
                            arguments[1] = irGet(resKeyParam)
                        }
                    )
                +irReturn(irWhen(irBuiltIns.anyNType, branches))
            }

        val canOverrideSuper =
            crowGraphCls.owner.functions.single { it.name.asString() == "canOverrideInSubtree" }
        val canOverrideFn = cls.addFunction {
            name = Name.identifier("canOverrideInSubtree")
            returnType = irBuiltIns.booleanType
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
        }
        canOverrideFn.overriddenSymbols = listOf(canOverrideSuper.symbol)
        val coThis = canOverrideFn.setDispatchReceiver(cls)
        val coKey = canOverrideFn.addValueParameter("key", irBuiltIns.stringType)
        canOverrideFn.body =
            DeclarationIrBuilder(pluginContext, canOverrideFn.symbol).irBlockBody {
                val branches =
                    scopedBindings.map { b ->
                        irBranch(
                            irEquals(irGet(coKey), irString(b.key.canonical)),
                            irBoolean(false),
                        )
                    } +
                        irElseBranch(
                            irCall(canOverrideSuper.symbol).apply {
                                dispatchReceiver = irGetField(irGet(coThis), uiParentField)
                                arguments[1] = irGet(coKey)
                            }
                        )
                +irReturn(irWhen(irBuiltIns.booleanType, branches))
            }

        val closeSuper = crowGraphCls.owner.functions.single { it.name.asString() == "close" }
        val closeFn = cls.addFunction {
            name = Name.identifier("close")
            returnType = irBuiltIns.unitType
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
        }
        closeFn.overriddenSymbols = listOf(closeSuper.symbol)
        val closeThis = closeFn.setDispatchReceiver(cls)
        val closeOrder = reverseTopologicalOrder(slotFields.keys.toList(), plan.bindings)
        populateCloseBody(
            closeFn,
            closeThis,
            lockField,
            closedField,
            ownerField,
            closeOrder.mapNotNull { slotFields[it] },
        )

        return cls
    }

    // --- Per-screen generated graph + RouteScreenRegistry --------------------------------------

    private fun buildRoutesRegistryClass(
        implClass: IrClass,
        plan: GraphPlan,
        rootGetters: Map<BindingKey, IrSimpleFunction>,
        keyedGraphClasses: Map<ClassId, IrClass>,
        replacementsField: IrField,
        hasReplacementsField: IrField,
    ): IrClass {
        val screenGraphClasses = LinkedHashMap<IrScreenDef, IrClass>()
        for ((idx, scr) in plan.screens.withIndex()) {
            val sg =
                buildScreenGraphClass(
                    implClass = implClass,
                    plan = plan,
                    screen = scr,
                    screenIndex = idx,
                    rootGetters = rootGetters,
                    replacementsField = replacementsField,
                    hasReplacementsField = hasReplacementsField,
                )
            implClass.declarations += sg
            screenGraphClasses[scr] = sg
        }

        val cls =
            pluginContext.irFactory.buildClass {
                name = Name.identifier("RoutesImpl")
                kind = ClassKind.CLASS
                visibility = DescriptorVisibilities.INTERNAL
                modality = Modality.FINAL
            }
        cls.parent = implClass
        cls.superTypes = listOf(routeRegistryCls!!.defaultType)
        cls.createThisReceiverParameter()

        val rootField = cls.addPrivateField("_root", implClass.defaultType)
        val ctor = cls.addConstructor {
            isPrimary = true
            visibility = DescriptorVisibilities.INTERNAL
        }
        val rootParam = ctor.addValueParameter("root", implClass.defaultType)
        ctor.body =
            DeclarationIrBuilder(pluginContext, ctor.symbol).irBlockBody {
                +irDelegatingCtorCall(irBuiltIns.anyClass.owner.primaryConstructor!!.symbol)
                +irSetField(irGet(cls.thisReceiver!!), rootField, irGet(rootParam))
            }

        // handles(route: Any): Boolean
        val handlesSuper =
            routeRegistryCls.owner.functions.single { it.name.asString() == "handles" }
        val handlesFn = cls.addFunction {
            name = Name.identifier("handles")
            returnType = irBuiltIns.booleanType
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
        }
        handlesFn.overriddenSymbols = listOf(handlesSuper.symbol)
        handlesFn.setDispatchReceiver(cls)
        val hRouteParam = handlesFn.addValueParameter("route", irBuiltIns.anyType)
        handlesFn.body =
            DeclarationIrBuilder(pluginContext, handlesFn.symbol).irBlockBody {
                val branches =
                    plan.screens.map { scr ->
                        irBranch(irIs(irGet(hRouteParam), scr.routeType), irBoolean(true))
                    } + irElseBranch(irBoolean(false))
                +irReturn(irWhen(irBuiltIns.booleanType, branches))
            }

        // mount(route: Any, parentGraph: CrowGraph, scope: UiScope)
        val mountSuper = routeRegistryCls.owner.functions.single { it.name.asString() == "mount" }
        val mountFn = cls.addFunction {
            name = Name.identifier("mount")
            returnType = irBuiltIns.unitType
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
        }
        mountFn.overriddenSymbols = listOf(mountSuper.symbol)
        val mThis = mountFn.setDispatchReceiver(cls)
        val mRouteParam = mountFn.addValueParameter("route", irBuiltIns.anyType)
        val mParentParam = mountFn.addValueParameter("parentGraph", crowGraphCls!!.defaultType)
        val mScopeParam = mountFn.addValueParameter("scope", uiScopeCls!!.defaultType)

        mountFn.body =
            DeclarationIrBuilder(pluginContext, mountFn.symbol).irBlockBody {
                val branches = ArrayList<IrBranch>()
                for (scr in plan.screens) {
                    val sgClass = screenGraphClasses[scr]!!
                    val sgCtor = sgClass.primaryConstructor!!
                    val invokeScreenFn =
                        sgClass.functions.single { it.name.asString() == "invokeScreen" }
                    val branchBody = irBlock {
                        val typedRoute =
                            irTemporary(irCast(irGet(mRouteParam), scr.routeType), "typedRoute")
                        // obtainScreenGraph { ScreenImpl(parent, root, route, currentOwner()) }:
                        // the
                        // entry's graph under InjectedNavHost (made once, kept while the entry is
                        // on
                        // the stack), else a new one per mount.
                        val createLambda =
                            buildZeroArgLambda(mountFn, crowGraphCls.defaultType) { _ ->
                                +irReturn(
                                    irCallConstructor(sgCtor.symbol, emptyList()).apply {
                                        arguments[0] = irGet(mParentParam)
                                        arguments[1] = irGetField(irGet(mThis), rootField)
                                        arguments[2] = irGet(typedRoute)
                                        arguments[3] =
                                            irCast(irCall(currentOwnerFn!!), ownerCls!!.defaultType)
                                    }
                                )
                            }
                        val sgVar =
                            irTemporary(
                                irCast(
                                    irCall(obtainScreenGraphFn!!).apply {
                                        arguments[0] = createLambda
                                    },
                                    sgClass.defaultType,
                                ),
                                "screenGraph",
                            )
                        // Build `(ui: UiScope) -> Unit` lambda passed to mountInjectedScreen(sg,
                        // scope) { ui -> invokeUi({ sg.invokeScreen() }, ui) }
                        val outerLambda =
                            pluginContext.irFactory.buildFun {
                                name = SpecialNamesCompat.ANONYMOUS
                                returnType = irBuiltIns.unitType
                                origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
                                visibility = DescriptorVisibilities.LOCAL
                            }
                        outerLambda.parent = mountFn
                        val uiParam = outerLambda.addValueParameter("ui", uiScopeCls.defaultType)

                        val innerLambda =
                            pluginContext.irFactory.buildFun {
                                name = SpecialNamesCompat.ANONYMOUS
                                returnType = irBuiltIns.unitType
                                origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
                                visibility = DescriptorVisibilities.LOCAL
                            }
                        innerLambda.parent = outerLambda
                        innerLambda.body =
                            DeclarationIrBuilder(pluginContext, innerLambda.symbol).irBlockBody {
                                +irCall(invokeScreenFn.symbol).apply {
                                    dispatchReceiver = irGet(sgVar)
                                }
                            }

                        outerLambda.body =
                            DeclarationIrBuilder(pluginContext, outerLambda.symbol).irBlockBody {
                                val innerExpr =
                                    IrFunctionExpressionImpl(
                                        UNDEFINED_OFFSET,
                                        UNDEFINED_OFFSET,
                                        irBuiltIns.functionN(0).typeWith(irBuiltIns.unitType),
                                        innerLambda,
                                        IrStatementOrigin.LAMBDA,
                                    )
                                +irCall(invokeUiFn!!).apply {
                                    arguments[0] = innerExpr
                                    arguments[1] = irGet(uiParam)
                                }
                            }

                        val outerExpr =
                            IrFunctionExpressionImpl(
                                UNDEFINED_OFFSET,
                                UNDEFINED_OFFSET,
                                irBuiltIns
                                    .functionN(1)
                                    .typeWith(uiScopeCls.defaultType, irBuiltIns.unitType),
                                outerLambda,
                                IrStatementOrigin.LAMBDA,
                            )
                        +irCall(mountInjectedScreenFn!!).apply {
                            arguments[0] = irGet(sgVar)
                            arguments[1] = irGet(mScopeParam)
                            arguments[2] = outerExpr
                        }
                    }
                    branches += irBranch(irIs(irGet(mRouteParam), scr.routeType), branchBody)
                }
                branches += irElseBranch(irThrowIse("No @Inject @Ui screen registered for route"))
                +irWhen(irBuiltIns.unitType, branches)
            }

        return cls
    }

    private fun buildScreenGraphClass(
        implClass: IrClass,
        plan: GraphPlan,
        screen: IrScreenDef?,
        screenIndex: Int,
        rootGetters: Map<BindingKey, IrSimpleFunction>,
        replacementsField: IrField,
        hasReplacementsField: IrField,
    ): IrClass {
        val cls =
            pluginContext.irFactory.buildClass {
                name =
                    if (screen == null) Name.identifier("ScreenImpl\$any")
                    else Name.identifier("ScreenImpl\$${screen.fn.name.asString()}\$$screenIndex")
                kind = ClassKind.CLASS
                visibility = DescriptorVisibilities.INTERNAL
                modality = Modality.FINAL
            }
        cls.parent = implClass
        cls.superTypes = listOf(crowGraphCls!!.defaultType)
        cls.createThisReceiverParameter()

        val parentField = cls.addPrivateField("_parent", crowGraphCls.defaultType)
        val rootField = cls.addPrivateField("_root", implClass.defaultType)
        // A dynamic graph (screen == null) takes any route; its route deps are checked at run time.
        val routeType = screen?.routeType ?: irBuiltIns.anyType
        val routeKey = screen?.routeKey
        val routeField = cls.addPrivateField("_route", routeType)
        val ownerField = cls.addPrivateField("_owner", ownerCls!!.defaultType)
        val lockField = cls.addPrivateField("_lock", injectLockCls!!.defaultType)
        val closedField = cls.addPrivateField("_closed", irBuiltIns.booleanType, isFinal = false)

        // Collect all Screen-scoped (and Unscoped) bindings reachable from this screen.
        val reachable = LinkedHashSet<BindingKey>()
        fun collectReachable(depKey: BindingKey) {
            if (depKey == routeKey) return
            if (!reachable.add(depKey)) return
            val b = plan.bindings[depKey] ?: return
            if (b.scope == InjectIds.Screen || b.scope == InjectIds.Unscoped) {
                for (d in b.deps) collectReachable(d.key)
            }
        }
        if (screen != null) for (d in screen.deps) collectReachable(d.key)
        val rootUnscoped = if (screen == null) rootResolvableUnscoped(plan) else emptySet()

        // Screen-local bindings: all Screen-scoped bindings reachable from this screen (plus any
        // Screen-scoped bindings
        // whose deps are satisfied by this screen, so inject<ScreenHolder>() inside the screen
        // works too!).
        val screenLocalBindings = ArrayList<IrBinding>()
        for (b in plan.bindings.values) {
            if (screen == null) {
                // Every Screen binding, and every unscoped one the root can't build (it needs a
                // Screen or keyed binding, or the route).
                if (
                    b.scope == InjectIds.Screen ||
                        (b.scope == InjectIds.Unscoped && b.key !in rootUnscoped)
                )
                    screenLocalBindings += b
            } else if (b.scope == InjectIds.Screen) {
                val allDepsSatisfied =
                    b.deps.all { d ->
                        d.hasDefault || d.key == routeKey || d.key in plan.bindings
                    }
                if (b.key in reachable || allDepsSatisfied) {
                    screenLocalBindings += b
                }
            } else if (b.scope == InjectIds.Unscoped && b.key in reachable) {
                // Unscoped binding that transitively depends on screen-local / route / keyed-scope
                // deps
                screenLocalBindings += b
            }
        }

        val slotFields = LinkedHashMap<BindingKey, IrField>()
        val getters = LinkedHashMap<BindingKey, IrSimpleFunction>()
        for ((idx, b) in screenLocalBindings.withIndex()) {
            if (b.scope == InjectIds.Screen && b !is IrBinding.ObjectBinding) {
                slotFields[b.key] =
                    cls.addPrivateField(
                        "_slot_$idx",
                        irBuiltIns.anyNType,
                        isFinal = false,
                        volatile = true,
                    )
            }
            val g = cls.addFunction {
                name = Name.identifier("get\$$idx")
                returnType = b.irType
                visibility = DescriptorVisibilities.INTERNAL
                modality = Modality.FINAL
            }
            g.setDispatchReceiver(cls)
            getters[b.key] = g
        }

        // Constructor(_parent: CrowGraph, _root: CrowImpl, _route: RouteT, _owner: Owner)
        val ctor = cls.addConstructor {
            isPrimary = true
            visibility = DescriptorVisibilities.INTERNAL
        }
        val pParent = ctor.addValueParameter("parent", crowGraphCls.defaultType)
        val pRoot = ctor.addValueParameter("root", implClass.defaultType)
        val pRoute = ctor.addValueParameter("route", routeType)
        val pOwner = ctor.addValueParameter("owner", ownerCls.defaultType)
        val lockCtor = injectLockCls.owner.primaryConstructor!!

        ctor.body =
            DeclarationIrBuilder(pluginContext, ctor.symbol).irBlockBody {
                +irDelegatingCtorCall(irBuiltIns.anyClass.owner.primaryConstructor!!.symbol)
                val thisRef = cls.thisReceiver!!
                +irSetField(irGet(thisRef), parentField, irGet(pParent))
                +irSetField(irGet(thisRef), rootField, irGet(pRoot))
                +irSetField(irGet(thisRef), routeField, irGet(pRoute))
                +irSetField(irGet(thisRef), ownerField, irGet(pOwner))
                +irSetField(
                    irGet(thisRef),
                    lockField,
                    irCallConstructor(lockCtor.symbol, emptyList()),
                )
                +irSetField(irGet(thisRef), closedField, irBoolean(false))
                for (slot in slotFields.values) {
                    +irSetField(irGet(thisRef), slot, irGetObject(uninitializedSlotCls!!))
                }
            }

        val parentResolveFn =
            crowGraphCls.owner.functions.single { it.name.asString() == "resolve" }

        fun IrBuilderWithScope.resolveScreenDep(
            thisParam: IrValueParameter,
            key: BindingKey,
            targetType: IrType,
            hasDefault: Boolean,
            bindingName: String,
        ): IrExpression {
            if (key == routeKey) return irGetField(irGet(thisParam), routeField)
            val local = getters[key]
            if (local != null)
                return irCall(local.symbol, targetType).apply {
                    dispatchReceiver = irGet(thisParam)
                }
            val b = plan.bindings[key]
            if (b != null && b.scope == plan.rootScope) {
                val rootG = rootGetters[key]
                if (rootG != null) {
                    return irCall(rootG.symbol, targetType).apply {
                        dispatchReceiver = irGetField(irGet(thisParam), rootField)
                    }
                }
            }
            if (b == null && hasDefault) {
                error(
                    "Crow inject IR: optional screen dependency $key uses Kotlin default parameter value"
                )
            }
            if (b == null && screen == null) {
                // The checker allows an unbound dependency of a Screen binding only as its
                // route: `route as? T ?: screenRouteMismatch(route, "T", "Binding")`.
                val route = irGetField(irGet(thisParam), routeField)
                return irWhen(
                    targetType,
                    listOf(
                        irBranch(
                            irIs(route, targetType),
                            irCast(irGetField(irGet(thisParam), routeField), targetType),
                        ),
                        irElseBranch(
                            irCall(screenRouteMismatchFn!!).apply {
                                arguments[0] = irGetField(irGet(thisParam), routeField)
                                arguments[1] = irString(key.canonical)
                                arguments[2] = irString(bindingName)
                            }
                        ),
                    ),
                )
            }
            // KeyedScope or parent-provided binding (or Overrides wrapper)
            val resolved =
                irCall(parentResolveFn.symbol).apply {
                    dispatchReceiver = irGetField(irGet(thisParam), parentField)
                    arguments[1] = irString(key.canonical)
                }
            return irCast(resolved, targetType)
        }

        // Populate getters for screen-local bindings
        for (b in screenLocalBindings) {
            val g = getters[b.key]!!
            val thisParam = g.dispatchReceiverParameter!!
            populateGetterBody(
                getter = g,
                binding = b,
                slotField = slotFields[b.key],
                savedKeyPrefix = if (b.scope == InjectIds.Screen) "di:${b.key.canonical}" else null,
                scopeName = "Screen",
                thisReceiver = thisParam,
                lockExpr = { irGetField(irGet(thisParam), lockField) },
                ownerExpr = { irGetField(irGet(thisParam), ownerField) },
                closedExpr = { irGetField(irGet(thisParam), closedField) },
                inputsExpr = { null },
                replacementsExpr = {
                    irGetField(irGetField(irGet(thisParam), rootField), replacementsField)
                },
                hasReplacementsExpr = {
                    irGetField(irGetField(irGet(thisParam), rootField), hasReplacementsField)
                },
                uiParentExpr = { irGetField(irGet(thisParam), parentField) },
                resolveDepExpr = { dep, enclosingFn ->
                    buildDepExpr(dep, enclosingFn) { k, t ->
                        resolveScreenDep(thisParam, k, t, dep.hasDefault, b.key.canonical)
                    }
                },
            )
            // In a dynamic graph, a binding that takes a route this entry doesn't show belongs to
            // an enclosing screen (content of a nested navigator reading its screen's holder):
            // `if (route !is T) return resolveInEnclosingScreen(parent, key, route, "T", key)`.
            val routeDep =
                if (screen != null) null
                else
                    b.deps.firstOrNull {
                        it.kind == IrDepKind.DIRECT && !it.hasDefault && it.key !in plan.bindings
                    }
            if (routeDep != null) {
                val body = g.body as IrBlockBody
                val guard =
                    DeclarationIrBuilder(pluginContext, g.symbol).run {
                        irIfThen(
                            irBuiltIns.unitType,
                            irNotIs(irGetField(irGet(thisParam), routeField), routeDep.irType),
                            irReturn(
                                irCast(
                                    irCall(resolveInEnclosingScreenFn!!).apply {
                                        arguments[0] = irGetField(irGet(thisParam), parentField)
                                        arguments[1] = irString(b.key.canonical)
                                        arguments[2] = irGetField(irGet(thisParam), routeField)
                                        arguments[3] = irString(routeDep.key.canonical)
                                        arguments[4] = irString(b.key.canonical)
                                    },
                                    b.irType,
                                )
                            ),
                        )
                    }
                body.statements.add(0, guard)
            }
        }

        if (screen != null) addInvokeScreen(cls, plan, screen, routeField, getters) { p, k, t, d ->
            resolveScreenDep(p, k, t, d, screen.fn.name.asString())
        }

        // CrowGraph overrides
        addScreenGraphOverrides(
            cls = cls,
            routeKey = routeKey,
            routeField = routeField,
            parentField = parentField,
            ownerField = ownerField,
            lockField = lockField,
            closedField = closedField,
            getters = getters,
            slotFields = slotFields,
            screenLocalBindings = screenLocalBindings,
            plan = plan,
        )
        return cls
    }

    /**
     * `@Ui internal fun invokeScreen()` on a screen's own graph: calls the `@Inject @Ui` screen
     * function with its route and dependencies.
     */
    private fun addInvokeScreen(
        cls: IrClass,
        plan: GraphPlan,
        screen: IrScreenDef,
        routeField: IrField,
        getters: Map<BindingKey, IrSimpleFunction>,
        resolveScreenDep:
            IrBuilderWithScope.(IrValueParameter, BindingKey, IrType, Boolean) -> IrExpression,
    ) {
        // `@Ui internal fun invokeScreen()` — calls the actual `@Inject @Ui` screen function!
        // Annotated with `@Ui` so UiScopeLowering (running right after InjectLowering)
        // automatically
        // threads `$ui: UiScope` into BOTH `invokeScreen` and the target `@Inject @Ui` screen
        // function!
        val invokeScreenFn = cls.addFunction {
            name = Name.identifier("invokeScreen")
            returnType = irBuiltIns.unitType
            visibility = DescriptorVisibilities.INTERNAL
            modality = Modality.FINAL
        }
        screen.fn.getAnnotation(InjectIds.Ui.asSingleFqName())?.let { uiAnn ->
            invokeScreenFn.annotations += uiAnn.deepCopyWithSymbols()
        }
        val invThis = invokeScreenFn.setDispatchReceiver(cls)
        invokeScreenFn.body =
            DeclarationIrBuilder(pluginContext, invokeScreenFn.symbol).irBlockBody {
                +irCall(screen.fn.symbol).apply {
                    arguments[screen.routeParamIndex] = irGetField(irGet(invThis), routeField)
                    for (dep in screen.deps) {
                        val hasBinding =
                            dep.key == screen.routeKey ||
                                dep.key in getters ||
                                dep.key in plan.bindings
                        if (!hasBinding && dep.hasDefault) continue
                        arguments[dep.paramIndex] =
                            buildDepExpr(dep, invokeScreenFn) { k, t ->
                                resolveScreenDep(invThis, k, t, dep.hasDefault)
                            }
                    }
                }
            }
    }

    /** A screen graph's [CrowGraph] members: scope, parent, owner, resolve, overrides, close. */
    private fun addScreenGraphOverrides(
        cls: IrClass,
        routeKey: BindingKey?,
        routeField: IrField,
        parentField: IrField,
        ownerField: IrField,
        lockField: IrField,
        closedField: IrField,
        getters: Map<BindingKey, IrSimpleFunction>,
        slotFields: Map<BindingKey, IrField>,
        screenLocalBindings: List<IrBinding>,
        plan: GraphPlan,
    ) {
        val crowGraphCls = crowGraphCls!!
        val ownerCls = ownerCls!!
        addCrowGraphPropertyOverride(cls, "scope", scopeCls!!.defaultType) { _ ->
            irGetObject(screenScopeObj!!)
        }
        addCrowGraphPropertyOverride(cls, "parent", crowGraphCls.defaultType.makeNullable()) {
            thisParam ->
            irGetField(irGet(thisParam), parentField)
        }
        addCrowGraphPropertyOverride(cls, "owner", ownerCls.defaultType) { thisParam ->
            irGetField(irGet(thisParam), ownerField)
        }

        val resolveSuper = crowGraphCls.owner.functions.single { it.name.asString() == "resolve" }
        val resolveFn = cls.addFunction {
            name = Name.identifier("resolve")
            returnType = irBuiltIns.anyNType
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
        }
        resolveFn.overriddenSymbols = listOf(resolveSuper.symbol)
        val resThis = resolveFn.setDispatchReceiver(cls)
        val resKey = resolveFn.addValueParameter("key", irBuiltIns.stringType)
        resolveFn.body =
            DeclarationIrBuilder(pluginContext, resolveFn.symbol).irBlockBody {
                val branches = ArrayList<IrBranch>()
                // The route answers its own type key: the screen's route type, or for a dynamic
                // graph whatever route it was made with.
                branches +=
                    irBranch(
                        irEquals(
                            irGet(resKey),
                            if (routeKey != null) irString(routeKey.canonical)
                            else
                                irCall(screenRouteKeyFn!!).apply {
                                    arguments[0] = irGetField(irGet(resThis), routeField)
                                },
                        ),
                        irGetField(irGet(resThis), routeField),
                    )
                for ((bk, g) in getters) {
                    branches +=
                        irBranch(
                            irEquals(irGet(resKey), irString(bk.canonical)),
                            irCall(g.symbol).apply { dispatchReceiver = irGet(resThis) },
                        )
                }
                branches +=
                    irElseBranch(
                        irCall(resolveSuper.symbol).apply {
                            dispatchReceiver = irGetField(irGet(resThis), parentField)
                            arguments[1] = irGet(resKey)
                        }
                    )
                +irReturn(irWhen(irBuiltIns.anyNType, branches))
            }

        val canOverrideSuper =
            crowGraphCls.owner.functions.single { it.name.asString() == "canOverrideInSubtree" }
        val canOverrideFn = cls.addFunction {
            name = Name.identifier("canOverrideInSubtree")
            returnType = irBuiltIns.booleanType
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
        }
        canOverrideFn.overriddenSymbols = listOf(canOverrideSuper.symbol)
        val coThis = canOverrideFn.setDispatchReceiver(cls)
        val coKey = canOverrideFn.addValueParameter("key", irBuiltIns.stringType)
        canOverrideFn.body =
            DeclarationIrBuilder(pluginContext, canOverrideFn.symbol).irBlockBody {
                val forbidden =
                    listOfNotNull(routeKey?.canonical) +
                        screenLocalBindings
                            .filter { it.scope == InjectIds.Screen }
                            .map { it.key.canonical }
                val branches =
                    forbidden.map { k ->
                        irBranch(irEquals(irGet(coKey), irString(k)), irBoolean(false))
                    } +
                        irElseBranch(
                            irCall(canOverrideSuper.symbol).apply {
                                dispatchReceiver = irGetField(irGet(coThis), parentField)
                                arguments[1] = irGet(coKey)
                            }
                        )
                +irReturn(irWhen(irBuiltIns.booleanType, branches))
            }

        val closeSuper = crowGraphCls.owner.functions.single { it.name.asString() == "close" }
        val closeFn = cls.addFunction {
            name = Name.identifier("close")
            returnType = irBuiltIns.unitType
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
        }
        closeFn.overriddenSymbols = listOf(closeSuper.symbol)
        val closeThis = closeFn.setDispatchReceiver(cls)
        val closeOrder = reverseTopologicalOrder(slotFields.keys.toList(), plan.bindings)
        populateCloseBody(
            closeFn,
            closeThis,
            lockField,
            closedField,
            ownerField,
            closeOrder.mapNotNull { slotFields[it] },
        )
    }

    // --- Shared getter & close body builders ---------------------------------------------------

    private fun populateGetterBody(
        getter: IrSimpleFunction,
        binding: IrBinding,
        slotField: IrField?,
        savedKeyPrefix: String?,
        scopeName: String,
        thisReceiver: IrValueParameter,
        lockExpr: IrBuilderWithScope.() -> IrExpression,
        ownerExpr: IrBuilderWithScope.() -> IrExpression,
        closedExpr: IrBuilderWithScope.() -> IrExpression,
        inputsExpr: IrBuilderWithScope.() -> IrExpression?,
        replacementsExpr: IrBuilderWithScope.() -> IrExpression,
        hasReplacementsExpr: IrBuilderWithScope.() -> IrExpression,
        resolveDepExpr: IrBuilderWithScope.(IrDep, IrFunction) -> IrExpression,
        uiParentExpr: (IrBuilderWithScope.() -> IrExpression)? = null,
    ) {
        val subtreeOverrideFn =
            crowGraphCls!!.owner.functions.single { it.name.asString() == "subtreeOverride" }
        val containsFn =
            replacementsCls!!.owner.functions.single { it.name.asString() == "containsTypedKey" }
        val getTypedFn = replacementsCls.owner.functions.single { it.name.asString() == "getTyped" }
        val withLockFn = injectLockCls!!.owner.functions.single { it.name.asString() == "withLock" }

        fun IrBuilderWithScope.buildConstructExpr(enclosingFn: IrFunction): IrExpression =
            when (binding) {
                is IrBinding.ObjectBinding -> irGetObject(binding.cls.symbol)
                is IrBinding.Input -> {
                    val arrExpr =
                        inputsExpr() ?: error("Input binding outside root graph: ${binding.key}")
                    buildFindInputExpr(arrExpr, binding.irType, binding.key.canonical)
                }
                is IrBinding.CtorBinding -> {
                    irCallConstructor(binding.ctor.symbol, emptyList()).apply {
                        for (dep in binding.deps) {
                            val expr = runCatching { resolveDepExpr(dep, enclosingFn) }.getOrNull()
                            if (expr != null) {
                                arguments[dep.paramIndex] = expr
                            } else if (!dep.hasDefault) {
                                error(
                                    "Crow inject IR: unresolved dependency ${dep.key} for ${binding.key}"
                                )
                            }
                        }
                    }
                }
                is IrBinding.ProvidesBinding -> {
                    irCall(binding.fn.symbol, binding.irType).apply {
                        if (binding.receiverObj != null) {
                            dispatchReceiver = irGetObject(binding.receiverObj.symbol)
                        }
                        for (dep in binding.deps) {
                            val expr = runCatching { resolveDepExpr(dep, enclosingFn) }.getOrNull()
                            if (expr != null) {
                                arguments[dep.paramIndex] = expr
                            } else if (!dep.hasDefault) {
                                error(
                                    "Crow inject IR: unresolved dependency ${dep.key} for ${binding.key}"
                                )
                            }
                        }
                    }
                }
            }

        getter.body =
            DeclarationIrBuilder(pluginContext, getter.symbol).irBlockBody {
                // 1. Hot path for scoped bindings: single volatile field read + pointer identity
                // check against UninitializedSlot.
                if (slotField != null) {
                    val cached = irTemporary(irGetField(irGet(thisReceiver), slotField), "cached")
                    +irIfThen(
                        irBuiltIns.unitType,
                        irNotEqeqeq(irGet(cached), irGetObject(uninitializedSlotCls!!)),
                        irReturn(irCast(irGet(cached), binding.irType)),
                    )
                }

                // 2. Test/preview replacement check (only runs when _hasReplacements is true).
                val repCheck =
                    irIfThen(
                        irBuiltIns.unitType,
                        irCall(containsFn.symbol).apply {
                            dispatchReceiver = replacementsExpr()
                            arguments[1] = irString(binding.key.canonical)
                        },
                        irReturn(
                            irCast(
                                irCall(getTypedFn.symbol).apply {
                                    dispatchReceiver = replacementsExpr()
                                    arguments[1] = irString(binding.key.canonical)
                                },
                                binding.irType,
                            )
                        ),
                    )
                +irIfThen(irBuiltIns.unitType, hasReplacementsExpr(), repCheck)

                // 2b. Child graphs: an Overrides boundary between this graph and the root replaces
                // it.
                if (uiParentExpr != null && binding !is IrBinding.Input) {
                    val overridden =
                        irTemporary(
                            irCall(subtreeOverrideFn.symbol).apply {
                                dispatchReceiver = uiParentExpr()
                                arguments[1] = irString(binding.key.canonical)
                            },
                            "overridden",
                        )
                    +irIfThen(
                        irBuiltIns.unitType,
                        irNotEqeqeq(irGet(overridden), irGetObject(uninitializedSlotCls!!)),
                        irReturn(irCast(irGet(overridden), binding.irType)),
                    )
                }

                // 3. Unscoped / Input / Object: construct directly (wrapped in initGraphSlot for
                // owner access).
                if (slotField == null) {
                    if (binding is IrBinding.Input || binding is IrBinding.ObjectBinding) {
                        +irReturn(buildConstructExpr(getter))
                    } else {
                        val createLambda =
                            buildZeroArgLambda(getter, binding.irType) { fn ->
                                +irReturn(buildConstructExpr(fn))
                            }
                        +irReturn(
                            irCall(initGraphSlotFn!!, binding.irType).apply {
                                typeArguments[0] = binding.irType
                                arguments[0] = ownerExpr()
                                arguments[1] =
                                    if (savedKeyPrefix != null) irString(savedKeyPrefix)
                                    else irNull()
                                arguments[2] = createLambda
                            }
                        )
                    }
                    return@irBlockBody
                }

                // 4. Scoped cold path: double-checked lazy init under _lock.
                val lockLambda =
                    buildZeroArgLambda(getter, binding.irType) { lockFn ->
                        +irCall(checkGraphOpenFn!!).apply {
                            arguments[0] = closedExpr()
                            arguments[1] = irString(scopeName)
                        }
                        val again = irTemporary(irGetField(irGet(thisReceiver), slotField), "again")
                        +irIfThen(
                            irBuiltIns.unitType,
                            irNotEqeqeq(irGet(again), irGetObject(uninitializedSlotCls!!)),
                            irReturn(irCast(irGet(again), binding.irType)),
                        )
                        val createLambda =
                            buildZeroArgLambda(lockFn, binding.irType) { innerFn ->
                                +irReturn(buildConstructExpr(innerFn))
                            }
                        val created =
                            irTemporary(
                                irCall(initGraphSlotFn!!, binding.irType).apply {
                                    typeArguments[0] = binding.irType
                                    arguments[0] = ownerExpr()
                                    arguments[1] =
                                        if (savedKeyPrefix != null) irString(savedKeyPrefix)
                                        else irNull()
                                    arguments[2] = createLambda
                                },
                                "created",
                            )
                        +irSetField(irGet(thisReceiver), slotField, irGet(created))
                        +irReturn(irGet(created))
                    }

                +irReturn(
                    irCall(withLockFn.symbol, binding.irType).apply {
                        typeArguments[0] = binding.irType
                        dispatchReceiver = lockExpr()
                        arguments[1] = lockLambda
                    }
                )
            }
    }

    private fun populateCloseBody(
        closeFn: IrSimpleFunction,
        thisParam: IrValueParameter,
        lockField: IrField,
        closedField: IrField,
        ownerField: IrField,
        orderedSlotFields: List<IrField>,
    ) {
        val withLockFn = injectLockCls!!.owner.functions.single { it.name.asString() == "withLock" }
        val arrayOfFn =
            finder.findFunctions(CallableId(FqName("kotlin"), Name.identifier("arrayOf"))).first {
                it.owner.parameters.size == 1
            }
        val anyNArrayType = irBuiltIns.arrayClass.typeWith(irBuiltIns.anyNType)
        val nullableAnyNArrayType = anyNArrayType.makeNullable()

        closeFn.body =
            DeclarationIrBuilder(pluginContext, closeFn.symbol).irBlockBody {
                // Atomically mark closed, snapshot all slots in reverse topological order, and
                // reset
                // every slot back to UninitializedSlot so closed instances are GC-eligible and any
                // post-close read takes the cold path and throws checkGraphOpen().
                val snapshotAndClear =
                    buildZeroArgLambda(closeFn, nullableAnyNArrayType) { _ ->
                        +irReturn(
                            irIfThenElse(
                                nullableAnyNArrayType,
                                irGetField(irGet(thisParam), closedField),
                                irNull(nullableAnyNArrayType),
                                irBlock(resultType = nullableAnyNArrayType) {
                                    +irSetField(irGet(thisParam), closedField, irBoolean(true))
                                    val captured =
                                        irTemporary(
                                            irCall(arrayOfFn, anyNArrayType).apply {
                                                typeArguments[0] = irBuiltIns.anyNType
                                                arguments[0] =
                                                    IrVarargImpl(
                                                        UNDEFINED_OFFSET,
                                                        UNDEFINED_OFFSET,
                                                        anyNArrayType,
                                                        irBuiltIns.anyNType,
                                                        orderedSlotFields.map { sf ->
                                                            irGetField(irGet(thisParam), sf)
                                                        },
                                                    )
                                            },
                                            "captured",
                                        )
                                    for (sf in orderedSlotFields) {
                                        +irSetField(
                                            irGet(thisParam),
                                            sf,
                                            irGetObject(uninitializedSlotCls!!),
                                        )
                                    }
                                    +irGet(captured)
                                },
                            )
                        )
                    }
                val snapshot =
                    irTemporary(
                        irCall(withLockFn.symbol, nullableAnyNArrayType).apply {
                            typeArguments[0] = nullableAnyNArrayType
                            dispatchReceiver = irGetField(irGet(thisParam), lockField)
                            arguments[1] = snapshotAndClear
                        },
                        "snapshot",
                    )
                +irIfThen(
                    irBuiltIns.unitType,
                    irNotEqeqeq(irGet(snapshot), irNull()),
                    irCall(closeSlotsFn!!).apply {
                        arguments[0] = irGetField(irGet(thisParam), ownerField)
                        arguments[1] =
                            IrVarargImpl(
                                UNDEFINED_OFFSET,
                                UNDEFINED_OFFSET,
                                anyNArrayType,
                                irBuiltIns.anyNType,
                                listOf(
                                    IrSpreadElementImpl(
                                        UNDEFINED_OFFSET,
                                        UNDEFINED_OFFSET,
                                        irCast(irGet(snapshot), anyNArrayType),
                                    )
                                ),
                            )
                    },
                )
            }
    }

    private fun IrBuilderWithScope.buildDepExpr(
        dep: IrDep,
        enclosingFn: IrFunction,
        resolveDirect: IrBuilderWithScope.(BindingKey, IrType) -> IrExpression,
    ): IrExpression =
        when (dep.kind) {
            IrDepKind.DIRECT -> resolveDirect(dep.key, dep.irType)
            IrDepKind.LAZY -> {
                val lambda =
                    buildZeroArgLambda(enclosingFn, dep.irType) { _ ->
                        +irReturn(resolveDirect(dep.key, dep.irType))
                    }
                irCall(kotlinLazyFn!!, finder.findClass(InjectIds.Lazy)!!.typeWith(dep.irType))
                    .apply {
                        typeArguments[0] = dep.irType
                        arguments[0] = lambda
                    }
            }
            IrDepKind.PROVIDER -> {
                buildZeroArgLambda(enclosingFn, dep.irType) { _ ->
                    +irReturn(resolveDirect(dep.key, dep.irType))
                }
            }
        }

    private fun IrBuilderWithScope.buildFindInputExpr(
        inputsArray: IrExpression,
        targetType: IrType,
        keyDesc: String,
    ): IrExpression {
        // Loop over `inputs` array checking `if (elem is TargetType) return elem`.
        val arrayCls = irBuiltIns.arrayClass.owner
        val iteratorFn = arrayCls.functions.single { it.name.asString() == "iterator" }
        val iterCls =
            finder
                .findClass(ClassId(FqName("kotlin.collections"), Name.identifier("Iterator")))!!
                .owner
        val hasNextFn = iterCls.functions.single { it.name.asString() == "hasNext" }
        val nextFn = iterCls.functions.single { it.name.asString() == "next" }

        return irBlock(resultType = targetType) {
            val found = irTemporary(irNull(irBuiltIns.anyNType), "found", isMutable = true)
            val iter =
                irTemporary(
                    irCall(iteratorFn.symbol).apply { dispatchReceiver = inputsArray },
                    "it",
                )
            val loop =
                org.jetbrains.kotlin.ir.expressions.impl.IrWhileLoopImpl(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    irBuiltIns.unitType,
                    IrStatementOrigin.FOR_LOOP_INNER_WHILE,
                )
            loop.condition = irCall(hasNextFn.symbol).apply { dispatchReceiver = irGet(iter) }
            loop.body = irBlock {
                val elem =
                    irTemporary(
                        irCall(nextFn.symbol).apply { dispatchReceiver = irGet(iter) },
                        "elem",
                    )
                +irIfThen(
                    irBuiltIns.unitType,
                    irIs(irGet(elem), targetType),
                    org.jetbrains.kotlin.ir.expressions.impl.IrSetValueImpl(
                        UNDEFINED_OFFSET,
                        UNDEFINED_OFFSET,
                        irBuiltIns.unitType,
                        found.symbol,
                        irGet(elem),
                        null,
                    ),
                )
            }
            +loop
            +irIfThen(
                irBuiltIns.unitType,
                irEqeqeq(irGet(found), irNull()),
                irThrowIse("Missing createGraph input for $keyDesc"),
            )
            +irCast(irGet(found), targetType)
        }
    }

    // --- Pass 2: Call-site rewrites ------------------------------------------------------------

    private inner class CallSiteRewriter : IrElementTransformerVoid() {
        private var currentFn: IrFunction? = null

        override fun visitFunction(declaration: IrFunction): IrStatement {
            val prev = currentFn
            currentFn = declaration
            return try {
                super.visitFunction(declaration)
            } finally {
                currentFn = prev
            }
        }

        override fun visitCall(expression: IrCall): IrExpression {
            expression.transformChildrenVoid(this)
            val fn = expression.symbol.owner
            val fq = fn.kotlinFqName

            // 1. createGraph<G>(*inputs, replace) -> G.CrowImpl(inputsArray,
            // Replacements().apply(replace))
            if (
                fq == InjectIds.createGraph.asSingleFqName() && expression.typeArguments.size == 1
            ) {
                val graphType = expression.typeArguments[0] ?: return expression
                val graphCls = graphType.classOrNull?.owner ?: return expression
                val graphCid = graphCls.classId ?: return expression
                val implCid = graphCid.createNestedClassId(InjectIds.CROW_IMPL_NAME)
                val implCls = finder.findClass(implCid)?.owner ?: return expression
                val implCtor = implCls.primaryConstructor ?: return expression
                val hostSym = currentFn?.symbol ?: implCtor.symbol

                return DeclarationIrBuilder(pluginContext, hostSym).irBlock(
                    resultType = graphType
                ) {
                    val inputsArg = expression.arguments[0]
                    val inputsArrayExpr: IrExpression =
                        when (inputsArg) {
                            null -> wrapEmptyAnyArray()
                            is IrVararg -> convertVarargToAnyArray(inputsArg)
                            else -> inputsArg
                        }
                    val repCtor = replacementsCls!!.owner.primaryConstructor!!
                    val repVar = irTemporary(irCallConstructor(repCtor.symbol, emptyList()), "rep")
                    val replaceLambda = expression.arguments[1]
                    if (replaceLambda != null) {
                        val fn1Cls = irBuiltIns.functionN(1)
                        val invokeSym =
                            fn1Cls.functions
                                .single { it.name == OperatorNameConventions.INVOKE }
                                .symbol
                        +irCall(invokeSym, irBuiltIns.unitType).apply {
                            dispatchReceiver = replaceLambda
                            arguments[1] = irGet(repVar)
                        }
                    }
                    +irCallConstructor(implCtor.symbol, emptyList()).apply {
                        arguments[0] = inputsArrayExpr
                        arguments[1] = irGet(repVar)
                    }
                }
            }

            // 2. inject<T>() -> injectByKey<T>("<canonicalTypeKey>")
            if (
                fq == InjectIds.inject.asSingleFqName() &&
                    expression.typeArguments.size == 1 &&
                    expression.arguments.isEmpty()
            ) {
                val targetType = expression.typeArguments[0] ?: return expression
                val key = targetType.toCanonicalTypeKey()
                val hostSym = currentFn?.symbol ?: fn.symbol
                return DeclarationIrBuilder(pluginContext, hostSym).run {
                    irCall(injectByKeyFn!!, targetType).apply {
                        typeArguments[0] = targetType
                        arguments[0] = irString(key)
                    }
                }
            }

            // 3. injectQualified<T, Q>() -> injectByKey<T>("<canonicalTypeKey>@<Q>")
            if (
                fq == InjectIds.injectQualified.asSingleFqName() &&
                    expression.typeArguments.size == 2
            ) {
                val targetType = expression.typeArguments[0] ?: return expression
                val qualType = expression.typeArguments[1] ?: return expression
                val qualFq = qualType.classFqName?.asString() ?: return expression
                val key = BindingKey(targetType.toCanonicalTypeKey(), qualFq).canonical
                val hostSym = currentFn?.symbol ?: fn.symbol
                return DeclarationIrBuilder(pluginContext, hostSym).run {
                    irCall(injectByKeyFn!!, targetType).apply {
                        typeArguments[0] = targetType
                        arguments[0] = irString(key)
                    }
                }
            }

            // 4. Replacements.replace<T>(value) / replaceQualified<T, Q>(value) ->
            // replaceByKey("<canonicalKey>", value)
            if (fn.parent == replacementsCls?.owner) {
                val replaceByKeyFn =
                    replacementsCls.owner.functions.single { it.name.asString() == "replaceByKey" }
                if (
                    fn.name.asString() == "replace" &&
                        expression.typeArguments.size == 1 &&
                        expression.arguments.size == 2
                ) {
                    val targetType = expression.typeArguments[0] ?: return expression
                    val key = targetType.toCanonicalTypeKey()
                    val hostSym = currentFn?.symbol ?: fn.symbol
                    return DeclarationIrBuilder(pluginContext, hostSym).run {
                        irCall(replaceByKeyFn.symbol).apply {
                            dispatchReceiver = expression.arguments[0]
                            arguments[1] = irString(key)
                            arguments[2] = expression.arguments[1]
                        }
                    }
                }
                if (
                    fn.name.asString() == "replaceQualified" &&
                        expression.typeArguments.size == 2 &&
                        expression.arguments.size == 2
                ) {
                    val targetType = expression.typeArguments[0] ?: return expression
                    val qualFq =
                        expression.typeArguments[1]?.classFqName?.asString() ?: return expression
                    val key = BindingKey(targetType.toCanonicalTypeKey(), qualFq).canonical
                    val hostSym = currentFn?.symbol ?: fn.symbol
                    return DeclarationIrBuilder(pluginContext, hostSym).run {
                        irCall(replaceByKeyFn.symbol).apply {
                            dispatchReceiver = expression.arguments[0]
                            arguments[1] = irString(key)
                            arguments[2] = expression.arguments[1]
                        }
                    }
                }
            }

            return expression
        }
    }

    private fun IrBuilderWithScope.wrapEmptyAnyArray(): IrExpression =
        convertVarargToAnyArray(
            IrVarargImpl(
                UNDEFINED_OFFSET,
                UNDEFINED_OFFSET,
                irBuiltIns.arrayClass.typeWith(irBuiltIns.anyType),
                irBuiltIns.anyType,
                emptyList(),
            )
        )

    private fun IrBuilderWithScope.convertVarargToAnyArray(varargExpr: IrVararg): IrExpression {
        val arrayOfFn =
            finder.findFunctions(CallableId(FqName("kotlin"), Name.identifier("arrayOf"))).first {
                it.owner.parameters.size == 1
            }
        return irCall(arrayOfFn, irBuiltIns.arrayClass.typeWith(irBuiltIns.anyType)).apply {
            typeArguments[0] = irBuiltIns.anyType
            arguments[0] = varargExpr
        }
    }

    // --- Where unscoped bindings can be built -----------------------------------------------

    /**
     * The unscoped bindings the root graph can build: those whose dependencies (through other
     * unscoped ones) all live in the root scope. An unscoped binding that reaches a screen- or
     * keyed-scoped one (a presenter over a screen holder) is built only by the child graphs that
     * can satisfy it.
     */
    private fun rootResolvableUnscoped(plan: GraphPlan): Set<BindingKey> {
        val result =
            plan.bindings.values
                .filter { it.scope == InjectIds.Unscoped }
                .mapTo(HashSet()) { it.key }
        do {
            val removed = result.removeAll { key ->
                plan.bindings.getValue(key).deps.any { d ->
                    val b = plan.bindings[d.key]
                    if (b == null) !d.hasDefault else b.scope != plan.rootScope && d.key !in result
                }
            }
        } while (removed)
        return result
    }

    /** The unscoped bindings reachable from [roots] through unscoped bindings only. */
    private fun reachableUnscoped(plan: GraphPlan, roots: List<IrDep>): Set<BindingKey> {
        val out = LinkedHashSet<BindingKey>()
        fun walk(deps: List<IrDep>) {
            for (d in deps) {
                val b = plan.bindings[d.key] ?: continue
                if (b.scope == InjectIds.Unscoped && out.add(d.key)) walk(b.deps)
            }
        }
        walk(roots)
        return out
    }

    // --- Topological disposal ordering ---------------------------------------------------------

    /**
     * Sorts [scopedKeys] so every dependent appears BEFORE any dependency it relies on (even
     * through `Lazy<T>`, `() -> T`, or intermediate unscoped bindings). Ties preserve declaration
     * order; cycles through `Lazy` fall back cleanly without looping.
     */
    private fun reverseTopologicalOrder(
        scopedKeys: List<BindingKey>,
        bindings: Map<BindingKey, IrBinding>,
    ): List<BindingKey> {
        val scopedSet = scopedKeys.toSet()
        // Collect transitive same-scope dependencies for each scoped binding (through unscoped
        // bindings too).
        val depsOf = LinkedHashMap<BindingKey, Set<BindingKey>>()
        for (k in scopedKeys) {
            val found = LinkedHashSet<BindingKey>()
            val seen = HashSet<BindingKey>()
            fun walk(cur: BindingKey, isRoot: Boolean) {
                if (!seen.add(cur)) return
                if (!isRoot && cur in scopedSet) {
                    found += cur
                    return
                }
                val b = bindings[cur] ?: return
                for (d in b.deps) walk(d.key, isRoot = false)
            }
            walk(k, isRoot = true)
            depsOf[k] = found
        }

        return reverseTopologicalDisposalOrder(scopedKeys) { depsOf[it].orEmpty() }
    }

    // --- Small IR helpers ----------------------------------------------------------------------

    private fun IrClass.addPrivateField(
        name: String,
        type: IrType,
        isFinal: Boolean = true,
        volatile: Boolean = false,
    ): IrField = addField {
        this.name = Name.identifier(name)
        this.type = type
        this.visibility = DescriptorVisibilities.PRIVATE
        this.isFinal = isFinal
    }
        .also { field ->
            if (volatile) {
                val volCls = volatileAnnCls
                val volCtor = volCls?.owner?.primaryConstructor
                if (volCls != null && volCtor != null) {
                    field.annotations +=
                        IrAnnotationImpl.fromSymbolOwner(
                            UNDEFINED_OFFSET,
                            UNDEFINED_OFFSET,
                            volCls.defaultType,
                            volCtor.symbol,
                        )
                }
            }
        }

    private fun IrBuilderWithScope.irNotEqeqeq(a: IrExpression, b: IrExpression): IrExpression =
        irCall(irBuiltIns.booleanNotSymbol).apply {
            dispatchReceiver = irEqeqeq(a, b)
        }

    private fun addCrowGraphPropertyOverride(
        cls: IrClass,
        propName: String,
        propType: IrType,
        bodyBuilder: IrBuilderWithScope.(IrValueParameter) -> IrExpression,
    ) {
        val superProp = crowGraphCls!!.owner.properties.single { it.name.asString() == propName }
        val prop = cls.addProperty {
            name = Name.identifier(propName)
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
        }
        val getter = prop.addGetter {
            returnType = propType
            visibility = DescriptorVisibilities.PUBLIC
            modality = Modality.FINAL
        }
        getter.overriddenSymbols = listOf(superProp.getter!!.symbol)
        val thisParam = getter.setDispatchReceiver(cls)
        getter.body =
            DeclarationIrBuilder(pluginContext, getter.symbol).irBlockBody {
                +irReturn(bodyBuilder(thisParam))
            }
    }

    private fun IrBuilderWithScope.buildZeroArgLambda(
        parentFn: IrFunction,
        returnType: IrType,
        body: IrBlockBodyBuilder.(IrSimpleFunction) -> Unit,
    ): IrExpression {
        val lambda =
            pluginContext.irFactory.buildFun {
                name = SpecialNamesCompat.ANONYMOUS
                this.returnType = returnType
                origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
                visibility = DescriptorVisibilities.LOCAL
            }
        lambda.parent = parentFn
        lambda.body =
            DeclarationIrBuilder(pluginContext, lambda.symbol).irBlockBody {
                body(lambda)
            }
        return IrFunctionExpressionImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            irBuiltIns.functionN(0).typeWith(returnType),
            lambda,
            IrStatementOrigin.LAMBDA,
        )
    }

    private fun IrBuilderWithScope.irIs(expr: IrExpression, type: IrType): IrExpression =
        IrTypeOperatorCallImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            irBuiltIns.booleanType,
            IrTypeOperator.INSTANCEOF,
            type,
            expr,
        )

    private fun IrBuilderWithScope.irCast(expr: IrExpression, type: IrType): IrExpression =
        IrTypeOperatorCallImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            type,
            IrTypeOperator.CAST,
            type,
            expr,
        )

    private fun IrBuilderWithScope.irThrowIse(message: String): IrExpression =
        irCall(kotlinErrorFn!!, irBuiltIns.nothingType).apply {
            arguments[0] = irString(message)
        }

    private fun IrBuilderWithScope.irDelegatingCtorCall(
        ctorSymbol: IrConstructorSymbol
    ): IrDelegatingConstructorCall =
        IrDelegatingConstructorCallImpl(
            UNDEFINED_OFFSET,
            UNDEFINED_OFFSET,
            irBuiltIns.unitType,
            ctorSymbol,
            typeArgumentsCount = 0,
        )

    private fun IrSimpleFunction.setDispatchReceiver(cls: IrClass): IrValueParameter {
        val p = cls.thisReceiver!!.copyToParam(this)
        parameters = listOf(p) + parameters
        return p
    }

    private fun IrValueParameter.copyToParam(target: IrFunction): IrValueParameter =
        org.jetbrains.kotlin.ir.builders.declarations.buildValueParameter(target) {
            name = this@copyToParam.name
            type = this@copyToParam.type
            kind = IrParameterKind.DispatchReceiver
        }

    // --- IR annotation & type extraction helpers -----------------------------------------------

    private fun IrType.toCanonicalTypeKey(): String {
        val base =
            when (this) {
                is IrSimpleType -> {
                    val fq = classFqName?.asString() ?: classifier.toString()
                    if (arguments.isEmpty()) {
                        fq
                    } else {
                        val args =
                            arguments.joinToString(",") { proj ->
                                when (proj) {
                                    is IrStarProjection -> "*"
                                    is IrTypeProjection ->
                                        when (proj.variance) {
                                            Variance.IN_VARIANCE ->
                                                "in ${proj.type.toCanonicalTypeKey()}"
                                            Variance.OUT_VARIANCE ->
                                                "out ${proj.type.toCanonicalTypeKey()}"
                                            Variance.INVARIANT -> proj.type.toCanonicalTypeKey()
                                        }
                                }
                            }
                        "$fq<$args>"
                    }
                }
                else -> toString()
            }
        return if (isMarkedNullable()) "$base?" else base
    }

    private fun IrConstructorCall.kclassArg(index: Int): ClassId? {
        val arg = arguments.getOrNull(index) ?: return null
        return (arg as? IrClassReference)?.classType?.classOrNull?.owner?.classId
    }

    private fun IrConstructorCall.kclassArrayArg(index: Int): List<ClassId> {
        val arg = arguments.getOrNull(index) ?: return emptyList()
        return when (arg) {
            is IrVararg ->
                arg.elements.mapNotNull {
                    (it as? IrClassReference)?.classType?.classOrNull?.owner?.classId
                }
            is IrClassReference -> listOfNotNull(arg.classType.classOrNull?.owner?.classId)
            else -> emptyList()
        }
    }

    private fun org.jetbrains.kotlin.ir.declarations.IrAnnotationContainer.findIrQualifierFqName():
        String? {
        for (ann in annotations) {
            val annCls = ann.type.classOrNull?.owner ?: continue
            if (
                InjectIds.AllQualifierMetaAnnotations.any {
                    annCls.hasAnnotation(it.asSingleFqName())
                }
            ) {
                return annCls.kotlinFqName.asString()
            }
        }
        return null
    }

    private fun findIrInjectConstructor(cls: IrClass): IrConstructor? {
        if (cls.kind != ClassKind.CLASS || cls.modality == Modality.ABSTRACT) return null
        val annotated =
            cls.constructors.firstOrNull { ctor ->
                InjectIds.AllInjectAnnotations.any { ctor.hasAnnotation(it.asSingleFqName()) }
            }
        if (annotated != null) return annotated
        if (InjectIds.AllInjectAnnotations.any { cls.hasAnnotation(it.asSingleFqName()) }) {
            return cls.primaryConstructor ?: cls.constructors.singleOrNull()
        }
        return null
    }

    private fun resolveIrBoundType(cls: IrClass, cbAnn: IrConstructorCall): IrType? {
        val explicit = cbAnn.kclassArg(1)?.takeIf { it != StandardClassIds.Unit }
        if (explicit != null) {
            return findMatchingSupertype(cls, explicit) ?: finder.findClass(explicit)?.defaultType
        }
        val direct =
            cls.superTypes.filter { it.classOrNull?.owner?.classId != StandardClassIds.Any }
        return direct.singleOrNull()
    }

    private fun findMatchingSupertype(cls: IrClass, targetCid: ClassId): IrType? {
        val queue = ArrayDeque<IrType>()
        queue.addAll(cls.superTypes)
        val seen = HashSet<ClassId>()
        while (queue.isNotEmpty()) {
            val t = queue.removeFirst()
            val owner = t.classOrNull?.owner ?: continue
            val cid = owner.classId ?: continue
            if (cid == targetCid) return t
            if (seen.add(cid)) queue.addAll(owner.superTypes)
        }
        return null
    }

    private fun IrFunction.extractIrDeps(): List<IrDep> =
        parameters.filter { it.kind == IrParameterKind.Regular }.map { it.toIrDep() }

    private fun IrValueParameter.toIrDep(): IrDep {
        val q = findIrQualifierFqName()
        val st = type as? IrSimpleType
        val cid = st?.classOrNull?.owner?.classId
        return when {
            cid == InjectIds.Lazy &&
                st.arguments.size == 1 &&
                st.arguments[0] is IrTypeProjection -> {
                val inner = (st.arguments[0] as IrTypeProjection).type
                IrDep(
                    BindingKey(inner.toCanonicalTypeKey(), q),
                    IrDepKind.LAZY,
                    inner,
                    indexInParameters,
                    hasDefaultValue(),
                )
            }
            cid == ClassId(StandardClassIds.BASE_KOTLIN_PACKAGE, Name.identifier("Function0")) &&
                st.arguments.size == 1 &&
                st.arguments[0] is IrTypeProjection -> {
                val inner = (st.arguments[0] as IrTypeProjection).type
                IrDep(
                    BindingKey(inner.toCanonicalTypeKey(), q),
                    IrDepKind.PROVIDER,
                    inner,
                    indexInParameters,
                    hasDefaultValue(),
                )
            }
            else ->
                IrDep(
                    BindingKey(type.toCanonicalTypeKey(), q),
                    IrDepKind.DIRECT,
                    type,
                    indexInParameters,
                    hasDefaultValue(),
                )
        }
    }

    private fun collectIrTypeAndSupertypes(type: IrType, out: MutableMap<String, IrType>) {
        val key = type.toCanonicalTypeKey()
        if (key == "kotlin.Any" || key in out) return
        out[key] = type
        val cls = type.classOrNull?.owner ?: return
        for (st in cls.superTypes) collectIrTypeAndSupertypes(st, out)
    }

    private fun resolveIrTypeFromKey(typeKey: String): IrType? {
        val nullable = typeKey.endsWith("?")
        val clean = if (nullable) typeKey.dropLast(1) else typeKey
        if ('<' in clean) return null
        val lastDot = clean.lastIndexOf('.')
        val pkg = if (lastDot < 0) FqName.ROOT else FqName(clean.substring(0, lastDot))
        val shortName = if (lastDot < 0) clean else clean.substring(lastDot + 1)
        val cid = ClassId(pkg, Name.identifier(shortName))
        val sym = finder.findClass(cid) ?: return null
        return if (nullable) sym.defaultType.makeNullable() else sym.defaultType
    }

    private object SpecialNamesCompat {
        val ANONYMOUS: Name = Name.special("<anonymous>")
    }
}

/**
 * Sorts [scopedKeys] so every dependent appears before any dependency returned by [depsOf].
 *
 * Uses post-order DFS over the dependency graph (dependencies before dependents) followed by
 * reversal so dependents close first. Cycles (for example through `Lazy<T>`) are broken
 * deterministically without looping.
 */
internal fun <K> reverseTopologicalDisposalOrder(
    scopedKeys: List<K>,
    depsOf: (K) -> Collection<K>,
): List<K> {
    val result = ArrayList<K>(scopedKeys.size)
    val visited = HashSet<K>()
    val visiting = HashSet<K>()
    fun dfs(k: K) {
        if (!visited.add(k)) return
        visiting += k
        for (dep in depsOf(k)) {
            if (dep !in visiting) dfs(dep)
        }
        visiting -= k
        result += k
    }
    for (k in scopedKeys) dfs(k)
    result.reverse()
    return result
}
