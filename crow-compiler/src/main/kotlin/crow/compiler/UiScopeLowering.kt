package crow.compiler

import crow.compiler.fir.CrowErrors
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.builders.declarations.addConstructor
import org.jetbrains.kotlin.ir.builders.declarations.addField
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.declarations.buildValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildVariable
import org.jetbrains.kotlin.ir.builders.irBlock
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irCallConstructor
import org.jetbrains.kotlin.ir.builders.irDelegatingConstructorCall
import org.jetbrains.kotlin.ir.builders.irEqeqeq
import org.jetbrains.kotlin.ir.builders.irEquals
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irGetField
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irIfThen
import org.jetbrains.kotlin.ir.builders.irIfThenElse
import org.jetbrains.kotlin.ir.builders.irImplicitCast
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irLong
import org.jetbrains.kotlin.ir.builders.irNotEquals
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irReturnUnit
import org.jetbrains.kotlin.ir.builders.irSetField
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.builders.irTrue
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrConstructor
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrField
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrLocalDelegatedProperty
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueDeclaration
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrContainerExpression
import org.jetbrains.kotlin.ir.expressions.IrElseBranch
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrGetEnumValue
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrReturnableBlock
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrStringConcatenation
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrElseBranchImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetObjectValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrInstanceInitializerCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrSetFieldImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrWhenImpl
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.IrConstructorSymbol
import org.jetbrains.kotlin.ir.symbols.IrReturnTargetSymbol
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.IrTypeSystemContextImpl
import org.jetbrains.kotlin.ir.types.addAnnotations
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.classifierOrNull
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.types.isDouble
import org.jetbrains.kotlin.ir.types.isFloat
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.isLong
import org.jetbrains.kotlin.ir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.types.isPrimitiveType
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.addFakeOverrides
import org.jetbrains.kotlin.ir.util.constructors
import org.jetbrains.kotlin.ir.util.copyParametersFrom
import org.jetbrains.kotlin.ir.util.copyTo
import org.jetbrains.kotlin.ir.util.copyTypeParametersFrom
import org.jetbrains.kotlin.ir.util.createThisReceiverParameter
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.getAnnotation
import org.jetbrains.kotlin.ir.util.getPackageFragment
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.isFunction
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.util.isSubclassOf
import org.jetbrains.kotlin.ir.util.isSuspendFunction
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.util.parentClassOrNull
import org.jetbrains.kotlin.ir.util.patchDeclarationParents
import org.jetbrains.kotlin.ir.util.remapTypeParameters
import org.jetbrains.kotlin.ir.util.resolveFakeOverride
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames
import org.jetbrains.kotlin.util.OperatorNameConventions

/**
 * Lowers UI code (RFC §6.1, §6.2).
 *
 * **Scope threading.** Every `@Ui` function gets a trailing hidden parameter `$ui: UiScope`.
 * Parameters of `@Ui` function type (`@Ui () -> Unit`) become function types with an extra trailing
 * `UiScope` parameter, on any function, so one ABI holds across modules. Calls to `@Ui` functions
 * pass the caller's scope; lambdas passed to `@Ui`-typed parameters get the scope parameter;
 * invoking an `@Ui` lambda passes the scope. Lambdas passed to inline functions (`repeat`,
 * `forEach`, …) use the enclosing scope. `currentUiScope()` and `invokeUi(content, scope)` are
 * intrinsics.
 *
 * **Dual-slot props.** Each regular, non-function, non-`@Once` parameter of a non-inline `@Ui`
 * function gets a nullable getter parameter (`IntProp`, `LongProp`, `FloatProp`, `DoubleProp`,
 * `BooleanProp`, else `Prop<T>`). Parameter order is `[original…, getters…, $ui]` — one
 * deterministic rule on both sides of a module boundary. Inside the callee, every read of a prop
 * (including in default values and in handler lambdas) becomes `if (p$p != null) p$p.get() else p`,
 * so reads are always current. At call sites, static arguments pass the raw value and a null
 * getter; an argument that forwards the caller's own prop passes the caller's getter; anything else
 * is wrapped in a getter lambda. Reference-typed raw parameters are made nullable in IR (same JVM
 * descriptor) so dynamic calls can pass null.
 *
 * **Cross-module calls** go through stubs with the transformed signature, so the JVM call matches
 * the library's bytecode even though its Kotlin metadata shows the source signature.
 *
 * Limitations: `@Ui` lambdas stored in class properties or constructor parameters (CR1003), `@Ui`
 * function-typed returns, `@Ui` overrides, varargs, and props on inline `@Ui` functions are not
 * supported yet; value classes use the boxed `Prop<T>` getter.
 */
private val READ_FQ = FqName("crow.signals.Read")
private val ONCE_FQ = FqName("crow.runtime.Once")
private val EXTENSION_FUNCTION_TYPE_FQ = FqName("kotlin.ExtensionFunctionType")

/** Conditional liveness applies to arguments reading at most this many props... */
private const val CONDITIONAL_MAX_PROPS = 3

/** ...and at most this many IR elements (larger copies cost more code than the getter saves). */
private const val CONDITIONAL_MAX_SIZE = 24

/** Final standard types: calls on them run no user code (see `isPureCall`). */
private val FINAL_VALUE_TYPES =
    setOf(
        "kotlin.Int",
        "kotlin.Long",
        "kotlin.Short",
        "kotlin.Byte",
        "kotlin.Char",
        "kotlin.Float",
        "kotlin.Double",
        "kotlin.Boolean",
        "kotlin.String",
        "kotlin.Unit",
        "kotlin.IntArray",
        "kotlin.LongArray",
        "kotlin.ShortArray",
        "kotlin.ByteArray",
        "kotlin.CharArray",
        "kotlin.FloatArray",
        "kotlin.DoubleArray",
        "kotlin.BooleanArray",
        "kotlin.Array",
    )

class UiScopeLowering(private val context: IrPluginContext, scopeClass: IrClassSymbol) {
    private val scopeType: IrType = scopeClass.defaultType
    private val transformedLocal = HashSet<IrSimpleFunction>()
    private val externalStubs = HashMap<IrSimpleFunctionSymbol, IrSimpleFunction>()
    private val scopeParams = HashMap<IrFunction, IrValueParameter>()
    private val retypedParams = HashSet<IrValueParameter>()
    private val transparentLambdas = HashSet<IrFunction>()

    /** Raw prop parameter → its getter parameter (this module's functions). */
    private val getterOf = HashMap<IrValueParameter, IrValueParameter>()

    /** Raw prop parameter → its source type (before being made nullable). */
    private val propType = HashMap<IrValueParameter, IrType>()

    /** For each transformed function: (index of the original parameter, getter parameter). */
    private val propPlan = HashMap<IrSimpleFunction, List<Pair<Int, IrValueParameter>>>()

    private val finder = context.finderForBuiltins()

    private val uiSwitch: IrSimpleFunctionSymbol? =
        finder
            .findFunctions(CallableId(CrowNames.RUNTIME, Name.identifier("uiSwitch")))
            .singleOrNull()

    private val uiWhen: IrSimpleFunctionSymbol? by lazy {
        finder
            .findFunctions(CallableId(CrowNames.RUNTIME, Name.identifier("uiWhen")))
            .singleOrNull()
    }

    private val readClass = prop("Read")

    private val uiIfDirect: IrSimpleFunctionSymbol? by lazy {
        finder.findFunctions(CallableId(CrowNames.RUNTIME, Name.identifier("uiIf"))).singleOrNull {
            it.owner.parameters.size == 3
        }
    }

    private val uiIfProp: IrSimpleFunctionSymbol? by lazy {
        finder.findFunctions(CallableId(CrowNames.RUNTIME, Name.identifier("uiIf"))).singleOrNull {
            it.owner.parameters.size == 4
        }
    }

    private val propClass = prop("Prop")
    private val intProp = prop("IntProp")
    private val longProp = prop("LongProp")
    private val floatProp = prop("FloatProp")
    private val doubleProp = prop("DoubleProp")
    private val booleanProp = prop("BooleanProp")
    private val intSignalClass = prop("IntSignal")
    private val longSignalClass = prop("LongSignal")
    private val floatSignalClass = prop("FloatSignal")
    private val doubleSignalClass = prop("DoubleSignal")
    private val booleanSignalClass = prop("BooleanSignal")

    /** `crow.signals.propOf`: a bare `read.value` as a reference prop's getter (CC4). */
    private val propOfFn: IrSimpleFunctionSymbol? by lazy {
        finder
            .findFunctions(CallableId(FqName("crow.signals"), Name.identifier("propOf")))
            .singleOrNull()
    }

    /** A thunk-table value kind: the table interface and its shared slot class (E2). */
    private class TableKind(
        val name: String,
        val table: IrClassSymbol,
        val slotCtor: IrConstructorSymbol,
        val generic: Boolean,
        val getter: IrClassSymbol,
    )

    private val tableKinds: List<TableKind> by lazy {
        listOfNotNull(
            tableKind("Ref", "RefTable", "RefSlot", generic = true, getter = propClass),
            tableKind("Int", "IntTable", "IntSlot", generic = false, getter = intProp),
            tableKind("Long", "LongTable", "LongSlot", generic = false, getter = longProp),
            tableKind("Float", "FloatTable", "FloatSlot", generic = false, getter = floatProp),
            tableKind("Double", "DoubleTable", "DoubleSlot", generic = false, getter = doubleProp),
            tableKind(
                "Boolean",
                "BooleanTable",
                "BooleanSlot",
                generic = false,
                getter = booleanProp,
            ),
        )
    }

    private fun tableKind(
        name: String,
        table: String,
        slot: String,
        generic: Boolean,
        getter: IrClassSymbol?,
    ): TableKind? {
        val tableClass = prop(table) ?: return null
        val ctor =
            finder
                .findConstructors(ClassId(FqName("crow.signals"), Name.identifier(slot)))
                .singleOrNull() ?: return null
        return TableKind(name, tableClass, ctor, generic, getter ?: return null)
    }

    /** The table kind matching a getter parameter's type (`IntProp?` → Int, `Prop<T>?` → Ref). */
    private fun kindForGetter(getterType: IrType): TableKind? {
        val cls = getterType.classOrNull ?: return null
        return tableKinds.firstOrNull { it.getter == cls }
    }

    private fun TableKind.valueType(): IrType =
        when (name) {
            "Int" -> context.irBuiltIns.intType
            "Long" -> context.irBuiltIns.longType
            "Float" -> context.irBuiltIns.floatType
            "Double" -> context.irBuiltIns.doubleType
            "Boolean" -> context.irBuiltIns.booleanType
            else -> context.irBuiltIns.anyNType
        }

    private fun prop(name: String): IrClassSymbol? =
        finder.findClass(ClassId(FqName("crow.signals"), Name.identifier(name)))

    fun lower(module: IrModuleFragment) {
        // 1. Transform the signatures of this module's declarations first, so call sites see them.
        module.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                    transformSignature(declaration)
                    super.visitSimpleFunction(declaration)
                }
            }
        )
        // 1b. Remap overriddenSymbols pointing to external transformed declarations to their
        // transformed stubs, so JVM BridgeLowering sees matching erased signatures instead of
        // synthesizing a broken bridge over cross-module @Ui/@Props overrides (e.g.
        // CrowActivity.Content).
        for (fn in transformedLocal) {
            if (fn.overriddenSymbols.isEmpty()) continue
            fn.overriddenSymbols =
                fn.overriddenSymbols.map { sup ->
                    val owner = sup.owner
                    if (owner !in transformedLocal && needsTransform(owner)) stubFor(owner).symbol
                    else sup
                }
        }
        // The fusion contract (RFC §6.4): every fusable factory declared here must name an applier
        // of the right shape, or its calls would silently stop fusing.
        module.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                    if (
                        declaration.hasAnnotation(CrowNames.IntrinsicModifierFq) &&
                            applierOf(declaration) == null
                    ) {
                        error(
                            "Crow: @IntrinsicModifier on ${declaration.name} names no applier of the right shape: it must be a " +
                                "function in the same package taking (node, env, <the factory's parameters without the receiver>), " +
                                "@Props (with @Once node and env) if the factory is @Props."
                        )
                    }
                    super.visitSimpleFunction(declaration)
                }
            }
        )
        // 2. Rewrite bodies.
        module.transformChildrenVoid(BodyTransformer())
    }

    // --- Signatures -----------------------------------------------------------------------

    private fun IrFunction.isUi(): Boolean = hasAnnotation(CrowNames.UiFqName)

    private fun IrType.isUiFunctionType(): Boolean =
        this is IrSimpleType &&
            isFunction() &&
            annotations.any { it.type.classFqName == CrowNames.UiFqName }

    /** A `@Props` function: props like a UI function's, but no UI scope. */
    private fun IrFunction.isProps(): Boolean = hasAnnotation(CrowNames.PropsFqName)

    private fun needsTransform(fn: IrFunction): Boolean =
        fn.isUi() || fn.isProps() || fn.parameters.any { it.type.isUiFunctionType() }

    /**
     * Values of a `@Props` class (`Modifier`) carry their own getters; they are never props
     * themselves.
     */
    private fun IrType.isPropsCarrier(): Boolean {
        var cls = classOrNull?.owner
        while (cls != null) {
            if (cls.hasAnnotation(CrowNames.PropsFqName)) return true
            cls =
                cls.superTypes.firstNotNullOfOrNull { st ->
                    st.classOrNull?.owner?.takeIf { it.kind == ClassKind.CLASS }
                }
        }
        return false
    }

    /**
     * `@Ui (P1..Pn) -> R` → `(P1, P1$p, .., Pn, Pn$p, UiScope) -> R`, keeping other type
     * annotations. A `@Ui` lambda's parameters are props like a component's: each one that can be
     * gets a getter slot after it (see [isLambdaProp]), and a dynamic argument passes its getter
     * there.
     */
    private fun IrType.toScopedFunctionType(): IrType {
        val t = this as IrSimpleType
        val args = t.arguments.map { (it as IrTypeProjection).type }
        val lowered = ArrayList<IrType>()
        for ((i, pt) in args.dropLast(1).withIndex()) {
            if (isLambdaProp(t, i)) {
                // Boxed with a generic getter, whatever the type (see prepareUiLambda).
                lowered += pt.makeNullable()
                lowered += lambdaGetterTypeFor(pt)
            } else if (pt.isUiFunctionType()) {
                // A UI slot of a UI lambda (`present: @Ui (p: P, content: @Ui () -> Unit) -> Unit`)
                // is passed lowered, like a component's: the lambda's own parameter is retyped the
                // same way (prepareUiLambda), so the JVM's lambda factory sees matching types.
                lowered += pt.toScopedFunctionType()
            } else {
                lowered += pt
            }
        }
        val fnClass = context.irBuiltIns.functionN(lowered.size + 1)
        var result: IrType = fnClass.typeWith(lowered + scopeType + args.last())
        val kept = t.annotations.filterNot { it.type.classFqName == CrowNames.UiFqName }
        if (kept.isNotEmpty()) result = result.addAnnotations(kept)
        if (t.isMarkedNullable()) result = result.makeNullable()
        return result
    }

    /**
     * Whether parameter [index] of the `@Ui` function type [fnType] is a prop: not a receiver, not
     * a function, reactive object or `@Props` value, and not marked `@Once`.
     */
    private fun isLambdaProp(fnType: IrSimpleType, index: Int): Boolean {
        if (propClass == null) return false
        if (
            index == 0 &&
                fnType.annotations.any { it.type.classFqName == EXTENSION_FUNCTION_TYPE_FQ }
        )
            return false
        val pt = (fnType.arguments[index] as IrTypeProjection).type
        return !pt.isFunction() &&
            !pt.isSuspendFunction() &&
            !pt.isUiFunctionType() &&
            !pt.isReactiveType() &&
            !pt.isPropsCarrier() &&
            pt.annotations.none { it.type.classFqName == ONCE_FQ }
    }

    private fun isPropCandidate(fn: IrFunction, p: IrValueParameter): Boolean =
        (fn.isUi() || fn.isProps()) &&
            !fn.isInline &&
            propClass != null &&
            !fn.hasAnnotation(FqName("crow.inject.Inject")) &&
            p.kind == IrParameterKind.Regular &&
            p.varargElementType == null &&
            !p.type.isFunction() &&
            !p.type.isSuspendFunction() &&
            !p.type.isUiFunctionType() &&
            !p.type.isReactiveType() &&
            !p.type.isPropsCarrier() &&
            !p.hasAnnotation(FqName("crow.runtime.Once"))

    /**
     * Parameters whose type is already reactive (a `Signal`, `Derived` or any `Read`) are passed as
     * they are: the callee tracks reads of their `.value`, so wrapping them in a getter would only
     * add code. (The FIR checker applies the same rule.)
     */
    private fun IrType.isReactiveType(): Boolean {
        val cls = classOrNull?.owner ?: return false
        val seen = HashSet<FqName>()
        fun visit(c: org.jetbrains.kotlin.ir.declarations.IrClass): Boolean {
            val fq = c.kotlinFqName
            if (!seen.add(fq)) return false
            if (fq == READ_FQ) return true
            return c.superTypes.any { st -> st.classOrNull?.owner?.let(::visit) == true }
        }
        return visit(cls)
    }

    private val readers: Map<String, IrSimpleFunctionSymbol?> =
        listOf(
                "readProp",
                "readIntProp",
                "readLongProp",
                "readFloatProp",
                "readDoubleProp",
                "readBooleanProp",
            )
            .associateWith { name ->
                finder
                    .findFunctions(CallableId(FqName("crow.signals"), Name.identifier(name)))
                    .singleOrNull()
            }

    private fun getterTypeFor(type: IrType): IrType =
        when {
            type.isInt() && intProp != null -> intProp.defaultType
            type.isLong() && longProp != null -> longProp.defaultType
            type.isFloat() && floatProp != null -> floatProp.defaultType
            type.isDouble() && doubleProp != null -> doubleProp.defaultType
            type.isBoolean() && booleanProp != null -> booleanProp.defaultType
            else -> propClass!!.typeWith(type)
        }.makeNullable()

    /**
     * A UI lambda's getter for a prop of [type]: always the generic `Prop<T>` (see
     * prepareUiLambda).
     */
    private fun lambdaGetterTypeFor(type: IrType): IrType =
        propClass!!.typeWith(type).makeNullable()

    /** Prop parameters of UI lambdas: boxed, read through the generic reader. */
    private val lambdaProps = HashSet<IrValueParameter>()

    /** Applies the UI signature rules to [fn] in place. [record] for this module's functions. */
    private fun applySignature(fn: IrSimpleFunction, record: Boolean) {
        val originals = fn.parameters.toList()
        for (p in originals) {
            if (p.type.isUiFunctionType()) {
                p.type = p.type.toScopedFunctionType()
                if (record) {
                    retypedParams += p
                    // A default content lambda (`content: @Ui () -> Unit = {}`) is a UI lambda too.
                    prepareUiArgument(p.defaultValue?.expression, p.type)
                }
            }
        }
        val plan = ArrayList<Pair<Int, IrValueParameter>>()
        for ((i, p) in originals.withIndex()) {
            if (!isPropCandidate(fn, p)) continue
            val sourceType = p.type
            val getter =
                fn.addValueParameter(
                    p.name.asString() + "\$p",
                    getterTypeFor(sourceType),
                    IrDeclarationOrigin.DEFINED,
                )
            if (!sourceType.isPrimitiveType()) p.type = sourceType.makeNullable()
            plan += i to getter
            if (record) {
                getterOf[p] = getter
                propType[p] = sourceType
            }
        }
        propPlan[fn] = plan
        if (fn.isUi()) {
            val scope =
                fn.addValueParameter(CrowNames.SCOPE_PARAM, scopeType, IrDeclarationOrigin.DEFINED)
            if (record) scopeParams[fn] = scope
        }
    }

    private fun transformSignature(fn: IrSimpleFunction) {
        if (fn in transformedLocal || !needsTransform(fn)) return
        transformedLocal += fn
        applySignature(fn, record = true)
    }

    /** A declaration-only copy of an external function with the transformed signature. */
    private fun stubFor(fn: IrSimpleFunction): IrSimpleFunction {
        externalStubs[fn.symbol]?.let {
            return it
        }
        val stub =
            context.irFactory.buildFun {
                updateFrom(fn)
                name = fn.name
                returnType = fn.returnType
                containerSource = fn.containerSource
            }
        stub.parent = fn.parent
        stub.annotations = fn.annotations
        // Type parameters first, so parameter and return types remap onto the stub's own: without
        // them a generic callee's stub had none, and its parameters referred to the original's.
        // The JVM inline-class lowering then crashed on any value-class parameter (`Dp`,
        // `Duration`): a call with one type argument to a function declaring none.
        stub.copyTypeParametersFrom(fn)
        stub.copyParametersFrom(fn)
        stub.returnType = fn.returnType.remapTypeParameters(fn, stub)
        applySignature(stub, record = false)
        externalStubs[fn.symbol] = stub
        if (fn.overriddenSymbols.isNotEmpty()) {
            stub.overriddenSymbols =
                fn.overriddenSymbols.map { sup ->
                    val owner = sup.owner
                    if (owner !in transformedLocal && needsTransform(owner)) stubFor(owner).symbol
                    else sup
                }
        }
        return stub
    }

    /**
     * Prepares an expression whose expected type is a `@Ui` function type lowered to [scoped]: a
     * direct lambda, a branch (`if`/`when`), or a block/elvis (`given ?: { … }`). Kotlin types each
     * branch with the expected `@Ui` function type (as Compose infers `@Composable` there), so any
     * lambda reaching this position is a `@Ui` lambda. Enclosing `when`s and blocks are retyped to
     * the lowered type so the JVM does not cast to a stale `Function0`.
     */
    private fun prepareUiArgument(arg: IrExpression?, scoped: IrType) {
        when (arg) {
            is IrFunctionExpression -> prepareUiLambda(arg)
            is IrWhen -> {
                arg.type = scoped.withNullabilityOf(arg.type)
                for (branch in arg.branches) prepareUiArgument(branch.result, scoped)
            }
            is IrContainerExpression -> {
                arg.type = scoped.withNullabilityOf(arg.type)
                prepareUiArgument(arg.statements.lastOrNull() as? IrExpression, scoped)
            }
            else -> Unit
        }
    }

    private fun IrType.withNullabilityOf(other: IrType): IrType =
        if (other.isNullable()) makeNullable() else makeNotNull()

    /**
     * Gives a lambda expression the scope parameter so its body can build UI, and a getter
     * parameter after each of its prop parameters, whose reads then lower like a component's.
     */
    private fun prepareUiLambda(arg: IrFunctionExpression) {
        val lambda = arg.function
        if (lambda in scopeParams) return
        val fnType = arg.type as IrSimpleType
        val params = ArrayList<IrValueParameter>()
        for ((i, p) in lambda.parameters.withIndex()) {
            params += p
            if (p.kind == IrParameterKind.Regular && p.type.isUiFunctionType()) {
                // A UI slot parameter (`{ _, content -> Sheet { content() } }`): lowered like a
                // component's, so invoking it passes the scope and passing it on needs no wrapper.
                p.type = p.type.toScopedFunctionType()
                retypedParams += p
                continue
            }
            if (
                p.kind != IrParameterKind.Regular ||
                    i >= fnType.arguments.size - 1 ||
                    !isLambdaProp(fnType, i)
            )
                continue
            val sourceType = (fnType.arguments[i] as IrTypeProjection).type
            val getter =
                buildValueParameter(lambda) {
                    name = Name.identifier(p.name.asString() + "\$p")
                    type = lambdaGetterTypeFor(sourceType)
                    origin = IrDeclarationOrigin.DEFINED
                    kind = IrParameterKind.Regular
                }
            // Boxed, nullable and with a generic getter even when primitive: a lambda is called
            // through an erased function type, so a generic caller (`For`'s `content(item.value)`
            // with T = Int) passes a null value and a `Prop<T>`, never an unboxed Int and an
            // IntProp.
            p.type = p.type.makeNullable()
            lambdaProps += p
            getterOf[p] = getter
            propType[p] = sourceType
            params += getter
        }
        lambda.parameters = params
        scopeParams[lambda] =
            lambda.addValueParameter(CrowNames.SCOPE_PARAM, scopeType, IrDeclarationOrigin.DEFINED)
        arg.type = fnType.toScopedFunctionType()
    }

    private fun isScopedInvoke(call: IrCall): Boolean {
        if (call.symbol.owner.name != OperatorNameConventions.INVOKE) return false
        val receiver = call.arguments.getOrNull(0) ?: return false
        return scopedSlot(receiver) != null || receiver.type.isUiFunctionType()
    }

    /**
     * Local variables holding a lowered `@Ui` function value: explicit `@Ui`-typed `val`/`var`
     * declarations, copies of `@Ui` slots, and compiler temporaries such as `slot?.invoke()`'s
     * receiver.
     */
    private val slotVariables = HashSet<IrVariable>()

    /**
     * The retyped `@Ui` lambda parameter or local variable that [expr] reads, seeing through what
     * Kotlin wraps around an optional slot's call: a smart cast (`if (slot != null) slot()`),
     * `slot!!` and the temporary of `slot?.invoke()`. Null for anything else.
     */
    private fun scopedSlot(expr: IrExpression?): IrValueDeclaration? {
        when (expr) {
            is IrTypeOperatorCall ->
                return if (
                    expr.operator == IrTypeOperator.IMPLICIT_CAST ||
                        expr.operator == IrTypeOperator.IMPLICIT_NOTNULL
                )
                    scopedSlot(expr.argument)
                else null
            is IrCall ->
                return if (expr.symbol == context.irBuiltIns.checkNotNullSymbol)
                    scopedSlot(expr.arguments[0])
                else null
            is IrGetValue -> {
                return when (val owner = expr.symbol.owner) {
                    is IrValueParameter -> owner.takeIf { it in retypedParams }
                    is IrVariable ->
                        owner.takeIf {
                            it in slotVariables || (!it.isVar && scopedSlot(it.initializer) != null)
                        }
                    else -> null
                }
            }
            else -> return null
        }
    }

    /** Whether [root] builds UI outside of nested non-inline lambdas. */
    private fun containsUiCall(root: IrElement): Boolean {
        var found = false
        root.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (!found) element.acceptChildrenVoid(this)
                }

                override fun visitFunctionExpression(expression: IrFunctionExpression) {
                    // Creating a lambda value (e.g. `val c: @Ui () -> Unit = { ... }` or `c = { ...
                    // }`)
                    // does not run UI; inline call arguments are visited explicitly in visitCall.
                }

                override fun visitCall(expression: IrCall) {
                    if (found) return
                    val callee = expression.symbol.owner
                    if (
                        callee.isUi() ||
                            isScopedInvoke(expression) ||
                            callee.isIntrinsic(CrowNames.invokeUi) ||
                            callee.isIntrinsic(CrowNames.currentUiScope)
                    ) {
                        found = true
                        return
                    }
                    for (arg in expression.arguments) {
                        if (arg == null) continue
                        // Lambda bodies only count when they are inlined into this code.
                        if (arg is IrFunctionExpression) {
                            if (callee.isInline) arg.function.acceptVoid(this)
                            continue
                        }
                        arg.acceptVoid(this)
                    }
                }
            }
        )
        return found
    }

    private fun newLambda(
        parent: IrDeclarationParent,
        returnType: IrType,
        params: List<Pair<String, IrType>>,
    ): IrSimpleFunction {
        val fn =
            context.irFactory.buildFun {
                name = SpecialNames.ANONYMOUS
                origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
                visibility = DescriptorVisibilities.LOCAL
                this.returnType = returnType
            }
        fn.parent = parent
        for ((n, t) in params) fn.addValueParameter(n, t, IrDeclarationOrigin.DEFINED)
        return fn
    }

    private fun IrSimpleFunction.isIntrinsic(id: CallableId): Boolean =
        name == id.callableName && (parent as? IrPackageFragment)?.packageFqName == id.packageName

    /**
     * The fused applier of an `@IntrinsicModifier` factory, if it resolves with the right shape.
     */
    private fun applierOf(factory: IrSimpleFunction): IrSimpleFunctionSymbol? {
        val annotation = factory.getAnnotation(CrowNames.IntrinsicModifierFq) ?: return null
        val name = (annotation.arguments.getOrNull(0) as? IrConst)?.value as? String ?: return null
        if (factory.parameters.count { it.kind == IrParameterKind.ExtensionReceiver } != 1)
            return null
        if (
            factory.parameters.any {
                it.kind == IrParameterKind.DispatchReceiver || it.kind == IrParameterKind.Context
            }
        )
            return null
        val pkg = factory.getPackageFragment().packageFqName
        val regular = factory.parameters.filter { it.kind == IrParameterKind.Regular }
        return finder.findFunctions(CallableId(pkg, Name.identifier(name))).singleOrNull { candidate
            ->
            val ps = candidate.owner.parameters
            ps.size == regular.size + 2 &&
                ps.all { it.kind == IrParameterKind.Regular } &&
                regular.indices.all { ps[it + 2].type.sameShapeAs(regular[it].type) }
        }
    }

    /**
     * Same class and nullability (generated getter types are distinct instances, so `==` won't do).
     */
    private fun IrType.sameShapeAs(other: IrType): Boolean =
        classifierOrNull == other.classifierOrNull && isMarkedNullable() == other.isMarkedNullable()

    // --- Bodies ---------------------------------------------------------------------------

    private inner class BodyTransformer : IrElementTransformerVoid() {
        /**
         * The scope parameter in effect, innermost last; null inside non-UI functions and lambdas.
         */
        private val scopes = ArrayDeque<IrValueParameter?>()

        /** Enclosing functions, innermost last (parents for generated getter lambdas). */
        private val parents = ArrayDeque<IrFunction>()

        /** Reads that pass a raw prop through unchanged (forwarding). */
        private val rawReads = HashSet<IrGetValue>()

        private val guardClauses =
            GuardClauses(context.irBuiltIns.unitType, context.irBuiltIns.booleanType)

        /** Branch dispatch `when`s generated by [lowerUiWhen]; never lowered again. */
        private val generatedWhens = HashSet<IrWhen>()

        /** The file being lowered, for diagnostics. */
        private var currentFile: IrFile? = null

        override fun visitFile(declaration: IrFile): IrFile {
            currentFile = declaration
            return super.visitFile(declaration)
        }

        override fun visitFunction(declaration: IrFunction): IrStatement {
            val scope =
                when (declaration) {
                    in transparentLambdas -> scopes.lastOrNull()
                    else -> scopeParams[declaration]
                }
            // Guard clauses become plain branches before any branch moves into a lambda.
            if (scope != null) guardClauses.rewrite(declaration)
            scopes.addLast(scope)
            parents.addLast(declaration)
            loopDepths.addLast(0)
            try {
                val component =
                    declaration is IrSimpleFunction &&
                        declaration in transformedLocal &&
                        declaration.isUi() &&
                        !declaration.isInline
                // Local state first: the arguments it fuses are not table entries.
                val localPlan = if (component) planLocals(declaration) else null
                val plan = if (component) planTables(declaration) else null
                val result = super.visitFunction(declaration)
                if (plan != null) finishTables(plan)
                if (localPlan != null) finishLocals(localPlan)
                return result
            } finally {
                scopes.removeLast()
                parents.removeLast()
                loopDepths.removeLast()
            }
        }

        /** Loops entered so far in each function on [parents] (same order). */
        private val loopDepths = ArrayDeque<Int>()

        /**
         * Lambdas that run exactly once in their caller's owner: `@OnceContent` arguments,
         * fused-modifier lambdas.
         */
        private val onceLambdas: MutableSet<IrFunction> =
            java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

        override fun visitWhileLoop(
            loop: org.jetbrains.kotlin.ir.expressions.IrWhileLoop
        ): IrExpression {
            // A loop outside any function (a class's init block, a property initializer) is never
            // UI code.
            if (loopDepths.isEmpty()) return super.visitWhileLoop(loop)
            loopDepths.addLast(loopDepths.removeLast() + 1)
            try {
                return super.visitWhileLoop(loop)
            } finally {
                loopDepths.addLast(loopDepths.removeLast() - 1)
            }
        }

        override fun visitDoWhileLoop(
            loop: org.jetbrains.kotlin.ir.expressions.IrDoWhileLoop
        ): IrExpression {
            if (loopDepths.isEmpty()) return super.visitDoWhileLoop(loop)
            loopDepths.addLast(loopDepths.removeLast() + 1)
            try {
                return super.visitDoWhileLoop(loop)
            } finally {
                loopDepths.addLast(loopDepths.removeLast() - 1)
            }
        }

        /** Records the `@OnceContent` lambda arguments of an inline call. */
        private fun markOnceContent(call: IrCall) {
            val callee = call.symbol.owner
            if (!callee.isInline) return
            for ((i, p) in callee.parameters.withIndex()) {
                if (!p.hasAnnotation(CrowNames.OnceContentFq)) continue
                (call.arguments.getOrNull(i) as? IrFunctionExpression)?.let {
                    onceLambdas += it.function
                }
            }
        }

        /**
         * Whether the code being visited runs at most once per instance of [plan]'s component, in
         * its owner: reached from the component's body only through once-lambdas, with no loop on
         * the way. A strict whitelist (Gemini's binding-fusion review): anything else, including
         * branches (their content lambdas are not once-lambdas) and unknown inline functions,
         * fails.
         */
        private fun runsOncePerInstance(plan: LocalPlan): Boolean {
            val start = parents.indexOfFirst { it === plan.fn }
            if (start < 0) return false
            for (i in start until parents.size) {
                if (loopDepths[i] != 0) return false
                if (i > start && parents[i] !in onceLambdas) return false
            }
            return true
        }

        // --- Local state (RFC §6.3) ----------------------------------------------------------
        //
        // `var x by signal(init)` declared at the top level of a UI function becomes a field of one
        // generated `LocalGraph` subclass per function (one object per component instance) instead
        // of a signal object. Reads call a generated `get$x()` that tracks the slot dynamically
        // when something is observing (a derived value, an `if` condition, a child's getter), so no
        // read can go stale; writes call `set$x(v)`: compare, assign, mark the slot dirty (or stage
        // inside an action). Dynamic arguments that read only lowered locals (and constants or vals
        // available when the graph is created) are *fused*: evaluated by the graph's table methods
        // and passed as `Local*Slot(graph, id)`, which `bind()` registers in the graph instead of
        // creating a reaction node. (Design reviewed with Gemini:
        // docs/proposal/reviews/localgraph-gemini.md.)

        private inner class LocalVar(
            val prop: IrLocalDelegatedProperty,
            val bit: Int,
            val field: IrField,
        ) {
            lateinit var plan: LocalPlan
            lateinit var get: IrSimpleFunction
            lateinit var set: IrSimpleFunction
        }

        private inner class Fused(
            val plan: LocalPlan,
            val id: Int,
            val kind: TableKind,
            val arg: IrExpression,
            val mask: Long,
        ) {
            var used = false
            var value: IrExpression? = null
        }

        private inner class LocalPlan(
            val fn: IrSimpleFunction,
            val firstIndex: Int,
            val cls: IrClass,
            val variable: IrVariable,
        ) {
            val locals = ArrayList<LocalVar>()
            val fused = ArrayList<Fused>()
            val methods = LinkedHashMap<String, IrSimpleFunction>()
            val directs = ArrayList<Direct>()
        }

        /**
         * A binding fused all the way (RFC §6.4): the graph keeps its target in [field] and its
         * generated `update(mask)` writes [expression] into the target's [slot] when [mask] is
         * dirty.
         */
        private inner class Direct(
            val field: IrField,
            val slot: Int,
            val intKind: Boolean,
            val expression: IrExpression,
            val mask: Long,
        )

        /** Arguments bound directly: passed as plain values, with no getter. */
        private val directArgs: MutableSet<IrExpression> =
            java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

        private val bindableClass: IrClassSymbol? by lazy { prop("Bindable") }
        private val intBindableClass: IrClassSymbol? by lazy { prop("IntBindable") }

        /** The `@BoundTo` slot of [p], or null. */
        private fun boundSlot(p: IrValueParameter): Int? =
            (p.getAnnotation(CrowNames.BoundToFq)?.arguments?.getOrNull(0) as? IrConst)?.value
                as? Int

        /** Whether a binding of [kind] can target a value of [type] directly. */
        private fun canTarget(type: IrType, kind: TableKind): Boolean {
            val cls = type.classOrNull?.owner ?: return false
            val iface =
                (if (kind.name == "Int") intBindableClass
                else if (kind.name == "Ref") bindableClass else null) ?: return false
            return cls.symbol == iface || cls.isSubclassOf(iface.owner)
        }

        /**
         * Direct-binding target stored in a `PUBLIC` field to avoid synthetic setter methods in
         * DEX.
         */
        private inner class DirectSlot(val field: IrField)

        /** Registers a direct binding for [fused], targeting a value of [targetType]. */
        private fun addDirect(fused: Fused, targetType: IrType, slot: Int): DirectSlot {
            val plan = fused.plan
            val idx = plan.directs.size
            val nullableType = targetType.makeNullable()
            val field =
                plan.cls.addField {
                    name = Name.identifier("t$idx")
                    type = nullableType
                    visibility = DescriptorVisibilities.PUBLIC
                    isFinal = false
                }
            val copy = fused.arg.deepCopyWithSymbols(parents.last())
            plan.directs += Direct(field, slot, fused.kind.name == "Int", copy, fused.mask)
            return DirectSlot(field)
        }

        /** Stores [value] into [target] via direct `PUTFIELD`. */
        private fun storeTarget(
            plan: LocalPlan,
            target: DirectSlot,
            value: IrExpression,
        ): IrExpression =
            IrSetFieldImpl(
                value.startOffset,
                value.endOffset,
                target.field.symbol,
                graphRef(plan, value),
                value,
                context.irBuiltIns.unitType,
            )

        private val localByAccessor =
            HashMap<IrSimpleFunctionSymbol, Pair<LocalVar, Boolean>>() // (local, isSetter)
        private val fusedDecisions = java.util.IdentityHashMap<IrExpression, Fused>()

        private val signalFactory: IrSimpleFunctionSymbol? by lazy {
            finder
                .findFunctions(CallableId(FqName("crow.signals"), Name.identifier("signal")))
                .singleOrNull { it.owner.parameters.size == 4 }
        }
        private val primitiveSignalFactories: Set<IrSimpleFunctionSymbol> by lazy {
            listOf("intSignal", "longSignal", "floatSignal", "doubleSignal", "booleanSignal")
                .mapNotNull { name ->
                    finder
                        .findFunctions(CallableId(FqName("crow.signals"), Name.identifier(name)))
                        .singleOrNull { it.owner.parameters.size == 3 }
                }
                .toSet()
        }
        private val localGraph: IrClassSymbol? by lazy { prop("LocalGraph") }
        private val noStagedValue: IrClassSymbol by lazy { prop("NoStagedValue")!! }

        private fun signalsFn(name: String): IrSimpleFunctionSymbol =
            finder.findFunctions(CallableId(FqName("crow.signals"), Name.identifier(name))).single()

        private fun graphMember(name: String): IrSimpleFunction =
            localGraph!!.owner.functions.single { it.name.asString() == name }

        /**
         * Adds a primary constructor that takes [superConstructor]'s parameters and passes them on,
         * then runs the class's initializers. Kotlin 2.4's `addSimpleDelegatingConstructor` did
         * this; 2.5.0 removed it from the compiler's IR utilities.
         */
        private fun IrClass.addPrimaryConstructorCallingSuper(
            superConstructor: IrConstructor
        ): IrConstructor {
            val cls = this
            val ctor = addConstructor {
                startOffset = cls.startOffset
                endOffset = cls.endOffset
                origin = cls.origin
                visibility = superConstructor.visibility
                isPrimary = true
            }
            ctor.parameters = superConstructor.parameters.map { it.copyTo(ctor) }
            ctor.body =
                DeclarationIrBuilder(context, ctor.symbol).irBlockBody {
                    +irDelegatingConstructorCall(superConstructor).apply {
                        ctor.parameters.forEachIndexed { i, p -> arguments[i] = irGet(p) }
                    }
                    +IrInstanceInitializerCallImpl(
                        startOffset,
                        endOffset,
                        cls.symbol,
                        context.irBuiltIns.unitType,
                    )
                }
            return ctor
        }

        /**
         * `signal(init)` or `<prim>Signal(init)` with every other parameter left at its default.
         */
        private fun IrExpression?.isPlainSignal(): Boolean {
            val call = this as? IrCall ?: return false
            if (call.symbol != signalFactory && call.symbol !in primitiveSignalFactories)
                return false
            return (1 until call.arguments.size).all { call.arguments[it] == null }
        }

        /**
         * Whether [expr] is a pure, stable reference to a signal instance (safe to evaluate once at
         * mount).
         */
        private fun isStableSignalRef(expr: IrExpression): Boolean =
            when (expr) {
                is IrGetValue -> {
                    val owner = expr.symbol.owner
                    when (owner) {
                        is IrValueParameter -> owner !in getterOf
                        is IrVariable -> !owner.isVar
                        else -> false
                    }
                }
                is IrGetObjectValue -> true
                is org.jetbrains.kotlin.ir.expressions.IrGetField ->
                    expr.symbol.owner.isFinal &&
                        (expr.receiver == null || isStableSignalRef(expr.receiver!!))
                is IrCall -> {
                    val callee = expr.symbol.owner
                    val prop = callee.correspondingPropertySymbol?.owner
                    prop != null &&
                        !prop.isVar &&
                        !callee.isFakeOverride &&
                        callee.modality == Modality.FINAL &&
                        (callee.parameters.isEmpty() ||
                            callee.parameters.singleOrNull()?.kind ==
                                IrParameterKind.DispatchReceiver) &&
                        prop.hasDefaultGetter() &&
                        expr.arguments.all { it == null || isStableSignalRef(it) }
                }
                else -> false
            }

        private fun primitiveSignalRule(getterClass: IrClassSymbol): Pair<IrClassSymbol, String>? =
            when (getterClass) {
                intProp -> intSignalClass?.let { it to "<get-intValue>" }
                longProp -> longSignalClass?.let { it to "<get-longValue>" }
                floatProp -> floatSignalClass?.let { it to "<get-floatValue>" }
                doubleProp -> doubleSignalClass?.let { it to "<get-doubleValue>" }
                booleanProp -> booleanSignalClass?.let { it to "<get-booleanValue>" }
                else -> null
            }

        /**
         * If [arg] is a bare read (`state.intValue`, `flag.booleanValue`, etc.) on a stable
         * primitive signal instance implementing [getterClass] (`IntProp`, `BooleanProp`, ...),
         * returns that signal expression so call sites pass it directly with zero thunk-table or
         * slot overhead.
         */
        private fun directSignalProp(
            arg: IrExpression,
            getterClass: IrClassSymbol?,
        ): IrExpression? {
            if (getterClass == null) return null
            if (getterClass == propClass) return directReadProp(arg)
            val (signalClass, primGetter) = primitiveSignalRule(getterClass) ?: return null
            val call = arg as? IrCall ?: return null
            if (call.arguments.size != 1) return null
            val name = call.symbol.owner.name.asString()
            if (name != primGetter && name != "<get-value>") return null
            val recv = call.arguments[0] ?: return null
            if (recv.type.isMarkedNullable()) return null
            val cls = recv.type.classOrNull?.owner ?: return null
            if (cls.symbol != signalClass && !cls.isSubclassOf(signalClass.owner)) return null
            return if (isStableSignalRef(recv)) recv else null
        }

        /**
         * If [arg] is a bare `read.value` or `read()` on a stable, non-null `crow.signals.Read`,
         * returns `propOf(read)`: the signal or derived value is the reference prop's getter, with
         * no thunk-table entry or slot. `invoke()` qualifies only where it is `Read.invoke` itself,
         * whose contract is "same as value"; an override declared on the receiver's static type
         * keeps the general path.
         */
        private fun directReadProp(arg: IrExpression): IrExpression? {
            val read = readClass ?: return null
            val prop = propClass ?: return null
            val fn = propOfFn ?: return null
            val call = arg as? IrCall ?: return null
            if (call.arguments.size != 1) return null
            val callee = call.symbol.owner
            val readMember =
                when (callee.name.asString()) {
                    "<get-value>" -> true
                    "invoke" -> callee.resolveFakeOverride()?.parentClassOrNull?.symbol == read
                    else -> false
                }
            if (!readMember) return null
            if (callee.dispatchReceiverParameter == null) return null
            val recv = call.arguments[0] ?: return null
            if (recv.type.isMarkedNullable()) return null
            val cls = recv.type.classOrNull?.owner ?: return null
            if (cls.symbol != read && !cls.isSubclassOf(read.owner)) return null
            if (!isStableSignalRef(recv)) return null
            return IrCallImpl(
                    arg.startOffset,
                    arg.endOffset,
                    prop.typeWith(arg.type),
                    fn,
                    1,
                    null,
                    null,
                )
                .apply {
                    typeArguments[0] = arg.type
                    arguments[0] = recv
                }
        }

        private fun planLocals(fn: IrSimpleFunction): LocalPlan? {
            val base = localGraph ?: return null
            if (signalFactory == null) return null
            val body = fn.body as? IrBlockBody ?: return null
            val candidates =
                body.statements
                    .withIndex()
                    .filter { (_, st) ->
                        st is IrLocalDelegatedProperty && st.delegate?.initializer.isPlainSignal()
                    }
                    .map { it.index to (it.value as IrLocalDelegatedProperty) }
                    .take(64)
            if (candidates.isEmpty()) return null
            // Escape check: the delegate object may only be used by the property's own accessors.
            val props = candidates.map { it.second }.toMutableSet()
            val accessors = props.flatMap { listOfNotNull(it.getter, it.setter) }.toSet()
            val delegates: Map<IrVariable, IrLocalDelegatedProperty> =
                props.mapNotNull { p -> p.delegate?.let { it to p } }.toMap()
            body.acceptVoid(
                object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                    override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                        if (declaration in accessors)
                            return // the accessors' own use of the delegate
                        super.visitSimpleFunction(declaration)
                    }

                    override fun visitGetValue(expression: IrGetValue) {
                        delegates[expression.symbol.owner]?.let { props -= it }
                    }

                    override fun visitLocalDelegatedPropertyReference(
                        expression:
                            org.jetbrains.kotlin.ir.expressions.IrLocalDelegatedPropertyReference
                    ) {
                        props.removeIf { it.symbol == expression.symbol }
                        super.visitLocalDelegatedPropertyReference(expression)
                    }
                }
            )
            val kept = candidates.filter { it.second in props }
            if (kept.isEmpty()) return null

            val cls =
                context.irFactory.buildClass {
                    name = Name.identifier("Local")
                    kind = ClassKind.CLASS
                    visibility = DescriptorVisibilities.LOCAL
                    modality = Modality.FINAL
                }
            cls.parent = fn
            cls.createThisReceiverParameter()
            cls.superTypes = listOf(base.defaultType)
            cls.addPrimaryConstructorCallingSuper(base.owner.constructors.single())
            val variable =
                buildVariable(
                    fn,
                    fn.startOffset,
                    fn.endOffset,
                    IrDeclarationOrigin.DEFINED,
                    Name.identifier("\$local"),
                    cls.symbol.defaultType,
                    false,
                    false,
                    false,
                )
            val plan = LocalPlan(fn, kept.first().first, cls, variable)
            for ((bit, entry) in kept.withIndex()) {
                val p = entry.second
                val field = cls.addField {
                    name = p.name
                    type = p.type
                    visibility = DescriptorVisibilities.PUBLIC
                    isFinal = false
                }
                val local = LocalVar(p, bit, field)
                local.plan = plan
                buildAccessors(plan, local)
                plan.locals += local
                localByAccessor[p.getter.symbol] = local to false
                p.setter?.let { localByAccessor[it.symbol] = local to true }
            }
            planFused(plan, body.statements)
            return plan
        }

        private fun newMethod(
            cls: IrClass,
            name: String,
            returnType: IrType,
            overrides: IrSimpleFunction?,
            params: List<Pair<String, IrType>>,
        ): IrSimpleFunction =
            context.irFactory
                .buildFun {
                    this.name = Name.identifier(name)
                    this.returnType = returnType
                    modality = Modality.FINAL
                    visibility = DescriptorVisibilities.PUBLIC
                }
                .apply {
                    parent = cls
                    parameters =
                        listOf(
                            cls.thisReceiver!!.copyTo(this, kind = IrParameterKind.DispatchReceiver)
                        )
                    for ((n, t) in params) addValueParameter(n, t, IrDeclarationOrigin.DEFINED)
                    if (overrides != null) overriddenSymbols = listOf(overrides.symbol)
                    cls.declarations += this
                }

        /** `get$x()` (tracks; reads a write staged by the running action) and `set$x(v)`. */
        private fun buildAccessors(plan: LocalPlan, local: LocalVar) {
            val cls = plan.cls
            val type = local.prop.type
            val s = plan.fn.startOffset
            val e = plan.fn.endOffset
            val bit = local.bit
            val get = newMethod(cls, "get\$" + local.prop.name.asString(), type, null, emptyList())
            run {
                val b = DeclarationIrBuilder(context, get.symbol, s, e)
                val self = get.parameters[0]
                get.body = b.irBlockBody {
                    +irCall(graphMember("track").symbol).apply {
                        arguments[0] = irGet(self)
                        arguments[1] = irInt(bit)
                    }
                    val staged =
                        irTemporary(
                            irCall(signalsFn("stagedLocal")).apply {
                                arguments[0] = irGet(self)
                                arguments[1] = irInt(bit)
                            }
                        )
                    +irReturn(
                        irIfThenElse(
                            type,
                            irEqeqeq(
                                irGet(staged),
                                IrGetObjectValueImpl(
                                    s,
                                    e,
                                    noStagedValue.defaultType,
                                    noStagedValue,
                                ),
                            ),
                            irGetField(irGet(self), local.field),
                            irImplicitCast(irGet(staged), type),
                        )
                    )
                }
            }
            val set =
                newMethod(
                    cls,
                    "set\$" + local.prop.name.asString(),
                    context.irBuiltIns.unitType,
                    null,
                    listOf("value" to type),
                )
            run {
                val b = DeclarationIrBuilder(context, set.symbol, s, e)
                val self = set.parameters[0]
                val value = set.parameters[1]
                set.body = b.irBlockBody {
                    +irIfThen(
                        context.irBuiltIns.unitType,
                        irCall(signalsFn("isInAction")),
                        irBlock {
                            +irCall(signalsFn("stageLocal")).apply {
                                arguments[0] = irGet(self)
                                arguments[1] = irInt(bit)
                                arguments[2] = irGet(value)
                            }
                            +irReturnUnit()
                        },
                    )
                    +irIfThen(
                        context.irBuiltIns.unitType,
                        irNotEquals(irGetField(irGet(self), local.field), irGet(value)),
                        irBlock {
                            +irSetField(irGet(self), local.field, irGet(value))
                            +irCall(graphMember("markDirty").symbol).apply {
                                arguments[0] = irGet(self)
                                arguments[1] = irLong(1L shl bit)
                            }
                        },
                    )
                }
            }
            local.get = get
            local.set = set
        }

        /**
         * Chooses the dynamic arguments to fuse: they read only lowered locals and values available
         * at creation.
         */
        private fun planFused(plan: LocalPlan, statements: List<IrStatement>) {
            val getters = plan.locals.associateBy { it.prop.getter.symbol }
            val available = HashSet<IrDeclaration>()
            for (p in plan.fn.parameters) if (p !in getterOf && p !in retypedParams) available += p
            for (i in 0 until plan.firstIndex) (statements[i] as? IrVariable)?.let {
                if (!it.isVar) available += it
            }
            for (l in plan.locals) available += l.prop.getter

            fun fusable(arg: IrExpression): Long? {
                var mask = 0L
                var ok = true
                arg.acceptVoid(
                    object : IrVisitorVoid() {
                        override fun visitElement(element: IrElement) {
                            when (element) {
                                is IrConst,
                                is IrStringConcatenation,
                                is IrWhen,
                                is IrBranch,
                                is org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall,
                                is IrGetObjectValue,
                                is IrGetEnumValue,
                                is IrBlock -> element.acceptChildrenVoid(this)
                                is IrGetValue -> if (element.symbol.owner !in available) ok = false
                                is IrCall -> {
                                    val local = getters[element.symbol]
                                    if (local != null) {
                                        mask = mask or (1L shl local.bit)
                                    } else {
                                        val pkg =
                                            element.symbol.owner
                                                .getPackageFragment()
                                                .packageFqName
                                                .asString()
                                        if (pkg != "kotlin" && !pkg.startsWith("kotlin."))
                                            ok = false
                                        element.acceptChildrenVoid(this)
                                    }
                                }
                                else -> ok = false
                            }
                        }
                    }
                )
                return if (ok && mask != 0L) mask else null
            }

            for ((i, st) in statements.withIndex()) {
                if (i < plan.firstIndex) continue
                forEachDynamicArg(st) { arg, getter ->
                    val kind = kindForGetter(getter.type) ?: return@forEachDynamicArg
                    val mask = fusable(arg) ?: return@forEachDynamicArg
                    val fused = Fused(plan, plan.fused.size, kind, arg, mask)
                    plan.fused += fused
                    fusedDecisions[arg] = fused
                }
            }
        }

        /** The graph: `this` inside its own methods, the local variable elsewhere. */
        private fun graphRef(plan: LocalPlan, at: IrElement): IrExpression {
            for (f in parents.asReversed()) {
                if (f.parent === plan.cls) {
                    val receiver =
                        f.parameters.first { it.kind == IrParameterKind.DispatchReceiver }
                    return IrGetValueImpl(
                        at.startOffset,
                        at.endOffset,
                        receiver.type,
                        receiver.symbol,
                        null,
                    )
                }
            }
            return IrGetValueImpl(
                at.startOffset,
                at.endOffset,
                plan.variable.type,
                plan.variable.symbol,
                null,
            )
        }

        /** `<get-x>()` → `graph.get$x()`, `<set-x>(v)` → `graph.set$x(v)`. */
        private fun lowerLocalAccess(expression: IrCall): IrExpression? {
            val (local, isSetter) = localByAccessor[expression.symbol] ?: return null
            val target = if (isSetter) local.set else local.get
            val call =
                IrCallImpl(
                    expression.startOffset,
                    expression.endOffset,
                    target.returnType,
                    target.symbol,
                    0,
                    null,
                    null,
                )
            call.arguments[0] = graphRef(local.plan, expression)
            if (isSetter) call.arguments[1] = expression.arguments.last()!!.transform(this, null)
            return call
        }

        private val localSlotCtors: Map<String, IrConstructorSymbol> by lazy {
            mapOf(
                    "Ref" to "LocalRefSlot",
                    "Int" to "LocalIntSlot",
                    "Long" to "LocalLongSlot",
                    "Float" to "LocalFloatSlot",
                    "Double" to "LocalDoubleSlot",
                    "Boolean" to "LocalBooleanSlot",
                )
                .mapValues { (_, cls) ->
                    finder
                        .findConstructors(ClassId(FqName("crow.signals"), Name.identifier(cls)))
                        .single()
                }
        }

        /** `Local*Slot(graph, id)` for a fused argument. */
        private fun localSlotFor(fused: Fused, arg: IrExpression): IrExpression {
            fused.used = true
            val ctor = localSlotCtors.getValue(fused.kind.name)
            return DeclarationIrBuilder(
                    context,
                    parents.last().symbol,
                    arg.startOffset,
                    arg.endOffset,
                )
                .run {
                    irCallConstructor(
                            ctor,
                            if (fused.kind.generic) listOf(arg.type) else emptyList(),
                        )
                        .apply {
                            arguments[0] = graphRef(fused.plan, arg)
                            arguments[1] = irInt(fused.id)
                        }
                }
        }

        /**
         * Builds the graph's table methods and replaces the property declarations with the graph
         * and its fields.
         */
        private fun finishLocals(plan: LocalPlan) {
            val fn = plan.fn
            val body = fn.body as? IrBlockBody ?: return
            val s = fn.startOffset
            val e = fn.endOffset
            val intType = context.irBuiltIns.intType
            val longType = context.irBuiltIns.longType
            // Fused values: evaluated by table methods on the graph.
            val byKind = LinkedHashMap<TableKind, MutableList<Fused>>()
            for (f in plan.fused) {
                if (!f.used) continue
                byKind.getOrPut(f.kind) { ArrayList() } += f
            }
            for ((kind, list) in byKind) {
                val name = kind.name.lowercase()
                val method =
                    newMethod(
                        plan.cls,
                        name,
                        kind.valueType(),
                        graphMember(name),
                        listOf("id" to intType),
                    )
                for (f in list) f.value = inMethod(method, null) { f.arg.transform(this, null) }
                val b = DeclarationIrBuilder(context, method.symbol, s, e)
                val branches = ArrayList<org.jetbrains.kotlin.ir.expressions.IrBranch>()
                for (f in list) branches +=
                    IrBranchImpl(
                        s,
                        e,
                        b.irEquals(b.irGet(method.parameters[1]), b.irInt(f.id)),
                        f.value!!,
                    )
                branches += IrElseBranchImpl(s, e, b.irTrue(), defaultValue(kind.valueType()))
                method.body = b.irBlockBody {
                    +irReturn(IrWhenImpl(s, e, kind.valueType(), null, branches))
                }
            }
            val usedFused = plan.fused.filter { it.used }
            if (usedFused.isNotEmpty()) {
                val maskOf =
                    newMethod(
                        plan.cls,
                        "maskOf",
                        longType,
                        graphMember("maskOf"),
                        listOf("id" to intType),
                    )
                val b = DeclarationIrBuilder(context, maskOf.symbol, s, e)
                val branches = ArrayList<org.jetbrains.kotlin.ir.expressions.IrBranch>()
                for (f in usedFused) branches +=
                    IrBranchImpl(
                        s,
                        e,
                        b.irEquals(b.irGet(maskOf.parameters[1]), b.irInt(f.id)),
                        b.irLong(f.mask),
                    )
                branches += IrElseBranchImpl(s, e, b.irTrue(), b.irLong(-1L))
                maskOf.body = b.irBlockBody {
                    +irReturn(IrWhenImpl(s, e, longType, null, branches))
                }
            }
            // write(bit, value): commits a write an action staged.
            run {
                val write =
                    newMethod(
                        plan.cls,
                        "write",
                        context.irBuiltIns.unitType,
                        graphMember("write"),
                        listOf("bit" to intType, "value" to context.irBuiltIns.anyNType),
                    )
                val b = DeclarationIrBuilder(context, write.symbol, s, e)
                val branches =
                    plan.locals.map { l ->
                        IrBranchImpl(
                            s,
                            e,
                            b.irEquals(b.irGet(write.parameters[1]), b.irInt(l.bit)),
                            b.irCall(l.set.symbol).apply {
                                arguments[0] = b.irGet(write.parameters[0])
                                arguments[1] =
                                    b.irImplicitCast(b.irGet(write.parameters[2]), l.prop.type)
                            },
                        )
                    }
                write.body = b.irBlockBody {
                    +IrWhenImpl(s, e, context.irBuiltIns.unitType, null, branches)
                }
            }
            if (plan.directs.isNotEmpty()) buildUpdate(plan, usedFused.isNotEmpty())
            plan.cls.addFakeOverrides(IrTypeSystemContextImpl(context.irBuiltIns))
            plan.variable.initializer =
                DeclarationIrBuilder(context, fn.symbol, s, e)
                    .irCallConstructor(plan.cls.constructors.single().symbol, emptyList())
            plan.cls.patchDeclarationParents(fn)
            // Replace each property declaration with the field's initialization, in place.
            val statements = body.statements
            for (local in plan.locals) {
                val index = statements.indexOf(local.prop)
                val initial = (local.prop.delegate!!.initializer as IrCall).arguments[0]!!
                val graphValue =
                    IrGetValueImpl(s, e, plan.variable.type, plan.variable.symbol, null)
                val init =
                    IrSetFieldImpl(
                        initial.startOffset,
                        initial.endOffset,
                        local.field.symbol,
                        graphValue,
                        initial,
                        context.irBuiltIns.unitType,
                    )
                val replacement =
                    if (local.bit == 0) listOf(plan.cls, plan.variable, init) else listOf(init)
                statements.removeAt(index)
                statements.addAll(index, replacement)
            }
            body.patchDeclarationParents(fn)
        }

        /**
         * `update(mask)`: writes each direct binding's value into its target when its slots are
         * dirty, and applies the remaining slot bindings (base class) if there are any.
         */
        private fun buildUpdate(plan: LocalPlan, hasSlotBindings: Boolean) {
            val s = plan.fn.startOffset
            val e = plan.fn.endOffset
            val longType = context.irBuiltIns.longType
            val update =
                newMethod(
                    plan.cls,
                    "update",
                    context.irBuiltIns.unitType,
                    graphMember("update"),
                    listOf("mask" to longType),
                )
            val self = update.parameters[0]
            val mask = update.parameters[1]
            val values =
                plan.directs.map { d ->
                    inMethod(update, null) { d.expression.transform(this, null) }
                }
            val applyRef = bindableClass!!.owner.functions.single { it.name.asString() == "apply" }
            val applyInt =
                intBindableClass!!.owner.functions.single { it.name.asString() == "applyInt" }
            val b = DeclarationIrBuilder(context, update.symbol, s, e)
            update.body = b.irBlockBody {
                if (hasSlotBindings) {
                    +IrCallImpl(
                            s,
                            e,
                            context.irBuiltIns.unitType,
                            graphMember("update").symbol,
                            0,
                            null,
                            localGraph,
                        )
                        .apply {
                            arguments[0] = irGet(self)
                            arguments[1] = irGet(mask)
                        }
                }
                for ((d, value) in plan.directs.zip(values)) {
                    val dirty =
                        irNotEquals(
                            irCall(
                                    context.irBuiltIns.longClass.owner.functions
                                        .single {
                                            it.name.asString() == "and" && it.parameters.size == 2
                                        }
                                        .symbol
                                )
                                .apply {
                                    arguments[0] = irGet(mask)
                                    arguments[1] = irLong(d.mask)
                                },
                            irLong(0L),
                        )
                    +irIfThen(
                        context.irBuiltIns.unitType,
                        dirty,
                        irBlock {
                            val target = irTemporary(irGetField(irGet(self), d.field))
                            +irIfThen(
                                context.irBuiltIns.unitType,
                                irNotEquals(irGet(target), irNull()),
                                irCall(if (d.intKind) applyInt.symbol else applyRef.symbol).apply {
                                    arguments[0] =
                                        irImplicitCast(irGet(target), d.field.type.makeNotNull())
                                    arguments[1] = irInt(d.slot)
                                    arguments[2] = value
                                },
                            )
                        },
                    )
                }
            }
        }

        private fun <T> inMethod(
            method: IrSimpleFunction,
            scope: IrValueParameter?,
            block: () -> T,
        ): T {
            parents.addLast(method)
            scopes.addLast(scope)
            try {
                return block()
            } finally {
                parents.removeLast()
                scopes.removeLast()
            }
        }

        // --- Thunk tables -------------------------------------------------------------------
        //
        // Instead of one getter closure per dynamic argument, a UI function gets one table closure
        // per value kind whose `when (id)` evaluates its dynamic arguments; each argument is passed
        // as a shared-class slot (table, id). An argument goes into the table only if everything it
        // references is a parameter of the function or a top-level local declared before the
        // table, which is inserted before the first statement that uses it. Anything else (loop
        // variables, lambda parameters, later locals) keeps its own getter.

        private inner class TablePlan(val fn: IrSimpleFunction, val insertAt: Int) {
            val entries = LinkedHashMap<TableKind, MutableList<IrExpression>>()
            val vars = HashMap<TableKind, IrVariable>()
        }

        private inner class Decision(val plan: TablePlan, val kind: TableKind, val id: Int)

        private val decisions = java.util.IdentityHashMap<IrExpression, Decision>()

        /** Calls `sink(arg, getterParam)` for every dynamic prop argument of UI calls in [root]. */
        private fun forEachDynamicArg(
            root: IrElement,
            sink: (IrExpression, IrValueParameter) -> Unit,
        ) {
            root.acceptVoid(
                object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        element.acceptChildrenVoid(this)
                    }

                    override fun visitCall(expression: IrCall) {
                        val callee = expression.symbol.owner
                        val target =
                            when {
                                callee in transformedLocal -> callee
                                needsTransform(callee) -> stubFor(callee)
                                else -> null
                            }
                        if (target != null) {
                            for ((index, getterParam) in propPlan[target].orEmpty()) {
                                val arg = expression.arguments.getOrNull(index) ?: continue
                                if (arg is IrGetValue && getterOf.containsKey(arg.symbol.owner))
                                    continue
                                if (directSignalProp(arg, getterParam.type.classOrNull) != null)
                                    continue
                                if (isStatic(arg)) continue
                                sink(arg, getterParam)
                            }
                        }
                        expression.acceptChildrenVoid(this)
                    }
                }
            )
        }

        /** Declarations [expression] refers to that it doesn't declare itself. */
        private fun freeDeclarations(expression: IrExpression): Set<IrDeclaration> {
            val inner = HashSet<IrDeclaration>()
            val used = HashSet<IrDeclaration>()
            expression.acceptVoid(
                object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        element.acceptChildrenVoid(this)
                    }

                    override fun visitVariable(declaration: IrVariable) {
                        inner += declaration
                        super.visitVariable(declaration)
                    }

                    override fun visitValueParameter(declaration: IrValueParameter) {
                        inner += declaration
                        super.visitValueParameter(declaration)
                    }

                    override fun visitFunction(declaration: IrFunction) {
                        inner += declaration
                        super.visitFunction(declaration)
                    }

                    override fun visitGetValue(expression: IrGetValue) {
                        used += expression.symbol.owner
                    }

                    override fun visitSetValue(expression: IrSetValue) {
                        used += expression.symbol.owner
                        super.visitSetValue(expression)
                    }

                    override fun visitCall(expression: IrCall) {
                        val callee = expression.symbol.owner
                        if (callee.parent is IrFunction)
                            used += callee // local functions, local delegated accessors
                        super.visitCall(expression)
                    }
                }
            )
            return used - inner
        }

        private fun planTables(fn: IrSimpleFunction): TablePlan? {
            if (tableKinds.isEmpty()) return null
            val body = fn.body as? IrBlockBody ?: return null
            val statements = body.statements
            val declaredAt = java.util.IdentityHashMap<IrDeclaration, Int>()
            for ((i, st) in statements.withIndex()) {
                when (st) {
                    is IrVariable -> declaredAt[st] = i
                    is IrLocalDelegatedProperty -> {
                        declaredAt[st.delegate] = i
                        declaredAt[st.getter] = i
                        st.setter?.let { declaredAt[it] = i }
                    }
                    is IrSimpleFunction -> declaredAt[st] = i
                }
            }
            val params: Set<IrDeclaration> = fn.parameters.toSet()

            class Candidate(
                val arg: IrExpression,
                val getter: IrValueParameter,
                val statement: Int,
                val free: Set<IrDeclaration>,
            )
            val candidates = ArrayList<Candidate>()
            for ((i, st) in statements.withIndex()) {
                forEachDynamicArg(st) { arg, getter ->
                    if (arg !in fusedDecisions)
                        candidates += Candidate(arg, getter, i, freeDeclarations(arg))
                }
            }
            fun availableBefore(c: Candidate, index: Int) =
                c.free.all { it in params || (declaredAt[it]?.let { at -> at < index } == true) }

            val insertAt =
                candidates.filter { availableBefore(it, it.statement) }.minOfOrNull { it.statement }
                    ?: return null
            // A kind gets a table only when it has at least two entries: for a single argument, one
            // getter closure is cheaper than a table closure plus a slot.
            val accepted =
                candidates
                    .filter { it.statement >= insertAt && availableBefore(it, insertAt) }
                    .groupBy { kindForGetter(it.getter.type) }
                    .filter { (kind, group) -> kind != null && group.size >= 2 }
                    .values
                    .flatten()
            if (accepted.isEmpty()) return null

            val plan = TablePlan(fn, insertAt)
            for (c in accepted) {
                val kind = kindForGetter(c.getter.type) ?: continue
                val list = plan.entries.getOrPut(kind) { ArrayList() }
                decisions[c.arg] = Decision(plan, kind, list.size)
                list += c.arg
                plan.vars.getOrPut(kind) {
                    buildVariable(
                        fn,
                        fn.startOffset,
                        fn.endOffset,
                        IrDeclarationOrigin.DEFINED,
                        Name.identifier("\$table" + kind.name),
                        kind.table.defaultType,
                        false,
                        false,
                        false,
                    )
                }
            }
            return plan
        }

        /** `Slot(table, id)` for a dynamic argument that lives in a table. */
        private fun slotFor(decision: Decision, arg: IrExpression): IrExpression {
            val table = decision.plan.vars.getValue(decision.kind)
            val scopeSymbol = parents.last().symbol
            return DeclarationIrBuilder(context, scopeSymbol, arg.startOffset, arg.endOffset).run {
                irCallConstructor(
                        decision.kind.slotCtor,
                        if (decision.kind.generic) listOf(arg.type) else emptyList(),
                    )
                    .apply {
                        arguments[0] = irGet(table)
                        arguments[1] = irInt(decision.id)
                    }
            }
        }

        /** Builds each table closure and inserts the table variables into the function body. */
        private fun finishTables(plan: TablePlan) {
            val fn = plan.fn
            val body = fn.body as? IrBlockBody ?: return
            val intType = context.irBuiltIns.intType
            val tables = ArrayList<IrStatement>()
            for ((kind, entries) in plan.entries) {
                val valueType = kind.valueType()
                val lambda = newLambda(fn, valueType, listOf("id" to intType))
                val id = lambda.parameters[0]
                val b = DeclarationIrBuilder(context, lambda.symbol, fn.startOffset, fn.endOffset)
                val branches = ArrayList<org.jetbrains.kotlin.ir.expressions.IrBranch>()
                for ((i, entry) in entries.withIndex()) {
                    val value = entry.transform(this, null)
                    branches +=
                        IrBranchImpl(
                            value.startOffset,
                            value.endOffset,
                            b.irEquals(b.irGet(id), b.irInt(i)),
                            value,
                        )
                }
                branches +=
                    IrElseBranchImpl(
                        fn.startOffset,
                        fn.endOffset,
                        b.irTrue(),
                        defaultValue(valueType),
                    )
                lambda.body = b.irBlockBody {
                    +irReturn(IrWhenImpl(fn.startOffset, fn.endOffset, valueType, null, branches))
                }
                lambda.body!!.patchDeclarationParents(lambda)
                val fnType = context.irBuiltIns.functionN(1).typeWith(intType, valueType)
                val tableType = kind.table.defaultType
                val variable = plan.vars.getValue(kind)
                variable.initializer =
                    IrTypeOperatorCallImpl(
                        fn.startOffset,
                        fn.endOffset,
                        tableType,
                        IrTypeOperator.SAM_CONVERSION,
                        tableType,
                        IrFunctionExpressionImpl(
                            fn.startOffset,
                            fn.endOffset,
                            fnType,
                            lambda,
                            IrStatementOrigin.LAMBDA,
                        ),
                    )
                tables += variable
            }
            body.statements.addAll(plan.insertAt, tables)
        }

        private fun defaultValue(type: IrType): IrExpression =
            when {
                type.isInt() -> IrConstImpl.int(-1, -1, type, 0)
                type.isLong() -> IrConstImpl.long(-1, -1, type, 0L)
                type.isFloat() -> IrConstImpl.float(-1, -1, type, 0f)
                type.isDouble() -> IrConstImpl.double(-1, -1, type, 0.0)
                type.isBoolean() -> IrConstImpl.boolean(-1, -1, type, false)
                else -> IrConstImpl.constNull(-1, -1, type)
            }

        private fun scopeFor(element: IrElement): IrValueParameter =
            scopes.lastOrNull()
                ?: error(
                    "Crow: a @Ui call or @Ui lambda invocation appears outside a @Ui function or @Ui lambda " +
                        "(at offset ${element.startOffset}). UI can only be built from UI code."
                )

        private fun getScope(element: IrElement): IrExpression {
            val scope = scopeFor(element)
            return IrGetValueImpl(
                element.startOffset,
                element.endOffset,
                scope.type,
                scope.symbol,
                null,
            )
        }

        override fun visitBlock(expression: IrBlock): IrExpression {
            if (expression.origin == IrStatementOrigin.ARGUMENTS_REORDERING_FOR_CALL)
                unhoistPropArguments(expression)
            if (
                expression.origin == IrStatementOrigin.WHEN &&
                    scopes.lastOrNull() != null &&
                    containsUiCall(expression)
            ) {
                // `when (subject)` is `val tmp = subject; when { tmp ... }`. A static subject (a
                // `@Once` value, a local val) is a snapshot that never changes: the branches can
                // read it as is, and the `when` lowers like any other. A reactive subject is
                // re-evaluated by `uiWhen`, which hands the branches a live read of it.
                val tmp = expression.statements.firstOrNull() as? IrVariable
                val w = expression.statements.getOrNull(1) as? IrWhen
                val subject = tmp?.initializer
                if (
                    subject != null &&
                        w != null &&
                        expression.statements.size == 2 &&
                        w.type.isUnit() &&
                        !isStatic(subject)
                ) {
                    val lowered = lowerUiWhenSubject(expression, tmp, subject, w)
                    if (lowered != null) return lowered
                }
            }
            return super.visitBlock(expression)
        }

        /**
         * `when (val s = subject) { c0(s) -> A(s); else -> B() }` in UI code with a reactive
         * subject → `uiWhen($ui, { subject }, { s -> if (c0(s)) 0 else 1 }, { i, read, scope ->
         * when (i) { 0 -> A(read.value); 1 -> B() } })`. The conditions read the subject from the
         * selector's parameter; the branch bodies read it through the live `read`, so a branch
         * updates in place while the subject stays in it.
         */
        private fun lowerUiWhenSubject(
            block: IrBlock,
            tmp: IrVariable,
            subject: IrExpression,
            w: IrWhen,
        ): IrExpression? {
            val runtime = uiWhen ?: return null
            val read = readClass ?: return null
            val valueGetter =
                read.owner.declarations
                    .filterIsInstance<IrProperty>()
                    .singleOrNull { it.name.asString() == "value" }
                    ?.getter ?: return null
            reportReturnsLeavingBranches(w)
            val parent = parents.last()
            val s = block.startOffset
            val e = block.endOffset
            val intType = context.irBuiltIns.intType
            val unitType = context.irBuiltIns.unitType
            val t = tmp.type
            val readType = read.typeWith(t)

            // Rewrites reads of the subject temporary in moved code.
            fun IrElement.replaceSubject(with: (IrGetValue) -> IrExpression) =
                transformChildrenVoid(
                    object : IrElementTransformerVoid() {
                        override fun visitGetValue(expression: IrGetValue): IrExpression =
                            if (expression.symbol == tmp.symbol) with(expression)
                            else super.visitGetValue(expression)
                    }
                )

            val subjectFn = newLambda(parent, t, emptyList())
            subjectFn.body =
                DeclarationIrBuilder(context, subjectFn.symbol, s, e).irBlockBody {
                    +irReturn(subject)
                }
            subjectFn.body!!.patchDeclarationParents(subjectFn)

            val branchOf = newLambda(parent, intType, listOf("subject" to t))
            val value = branchOf.parameters[0]
            val bb = DeclarationIrBuilder(context, branchOf.symbol, s, e)
            val hasElse = w.branches.lastOrNull() is IrElseBranch
            val selectorBranches =
                w.branches
                    .mapIndexed { i, b ->
                        b.condition.replaceSubject {
                            IrGetValueImpl(it.startOffset, it.endOffset, value.type, value.symbol)
                        }
                        if (b is IrElseBranch)
                            IrElseBranchImpl(b.startOffset, b.endOffset, b.condition, bb.irInt(i))
                        else IrBranchImpl(b.startOffset, b.endOffset, b.condition, bb.irInt(i))
                    }
                    .toMutableList()
            if (!hasElse)
                selectorBranches += IrElseBranchImpl(s, e, bb.irTrue(), bb.irInt(w.branches.size))
            branchOf.body = bb.irBlockBody {
                +irReturn(IrWhenImpl(s, e, intType, w.origin, selectorBranches))
            }
            branchOf.body!!.patchDeclarationParents(branchOf)

            val content =
                newLambda(
                    parent,
                    unitType,
                    listOf(
                        "index" to intType,
                        "subject" to readType,
                        CrowNames.SCOPE_PARAM to scopeType,
                    ),
                )
            val index = content.parameters[0]
            val live = content.parameters[1]
            scopeParams[content] = content.parameters[2]
            val cb = DeclarationIrBuilder(context, content.symbol, s, e)
            val contentBranches =
                w.branches.mapIndexed { i, b ->
                    b.result.replaceSubject {
                        IrCallImpl(
                                it.startOffset,
                                it.endOffset,
                                t,
                                valueGetter.symbol,
                                0,
                                null,
                                null,
                            )
                            .apply {
                                arguments[0] =
                                    IrGetValueImpl(
                                        it.startOffset,
                                        it.endOffset,
                                        live.type,
                                        live.symbol,
                                    )
                            }
                    }
                    IrBranchImpl(
                        b.startOffset,
                        b.endOffset,
                        cb.irEquals(cb.irGet(index), cb.irInt(i)),
                        b.result,
                    )
                }
            val dispatch = IrWhenImpl(s, e, unitType, null, contentBranches)
            generatedWhens += dispatch
            content.body = cb.irBlockBody { +dispatch }
            content.body!!.patchDeclarationParents(content)

            val call = IrCallImpl(s, e, unitType, runtime, 1, null, null)
            call.typeArguments[0] = t
            call.arguments[0] = getScope(block)
            call.arguments[1] =
                IrFunctionExpressionImpl(
                    s,
                    e,
                    context.irBuiltIns.functionN(0).typeWith(t),
                    subjectFn,
                    IrStatementOrigin.LAMBDA,
                )
            call.arguments[2] =
                IrFunctionExpressionImpl(
                    s,
                    e,
                    context.irBuiltIns.functionN(1).typeWith(t, intType),
                    branchOf,
                    IrStatementOrigin.LAMBDA,
                )
            call.arguments[3] =
                IrFunctionExpressionImpl(
                    s,
                    e,
                    context.irBuiltIns
                        .functionN(3)
                        .typeWith(intType, readType, scopeType, unitType),
                    content,
                    IrStatementOrigin.LAMBDA,
                )
            call.transformChildrenVoid(this)
            return call
        }

        /**
         * Kotlin evaluates out-of-order named arguments (`Text(color = theme.heading, text = "x")`)
         * into temporaries before the call, to keep left-to-right order. A temporary is a local
         * val, which reads as a static snapshot, so a reactive argument would silently stop
         * updating. For a live prop parameter, move the expression back into the argument: the
         * prop's getter re-reads it anyway (as for an in-order call), so its evaluation order was
         * never Kotlin's.
         */
        private fun unhoistPropArguments(block: IrBlock) {
            val call = block.statements.lastOrNull() as? IrCall ?: return
            val callee = call.symbol.owner
            val temps = block.statements.filterIsInstance<IrVariable>().associateBy { it.symbol }
            val moved = HashSet<IrVariable>()
            for (p in callee.parameters) {
                if (!isPropCandidate(callee, p)) continue
                val arg = call.arguments.getOrNull(p.indexInParameters) as? IrGetValue ?: continue
                val temp = temps[arg.symbol] ?: continue
                val init = temp.initializer ?: continue
                if (isStatic(init)) continue
                call.arguments[p.indexInParameters] = init
                moved += temp
            }
            if (moved.isNotEmpty()) block.statements.removeAll { it in moved }
        }

        override fun visitTypeOperator(expression: IrTypeOperatorCall): IrExpression {
            // A smart cast of an optional slot (`if (slot != null) Wrap(slot)`) casts to the
            // lowered
            // lambda type, not the source's Function0.
            val implicit =
                expression.operator == IrTypeOperator.IMPLICIT_CAST ||
                    expression.operator == IrTypeOperator.IMPLICIT_NOTNULL
            val slot = if (implicit) scopedSlot(expression) else null
            if (slot != null) {
                expression.transformChildrenVoid(this)
                val lowered = slot.type.makeNotNull()
                return IrTypeOperatorCallImpl(
                    expression.startOffset,
                    expression.endOffset,
                    lowered,
                    IrTypeOperator.IMPLICIT_CAST,
                    lowered,
                    expression.argument,
                )
            }
            return super.visitTypeOperator(expression)
        }

        override fun visitVariable(declaration: IrVariable): IrStatement {
            when {
                declaration.type.isUiFunctionType() -> {
                    val scoped = declaration.type.toScopedFunctionType()
                    prepareUiArgument(declaration.initializer, scoped)
                    declaration.type = scoped
                    slotVariables += declaration
                }
                !declaration.isVar -> {
                    // `slot?.invoke()`'s temporary or a `val` alias of a lowered slot takes its
                    // lowered type.
                    val slot = scopedSlot(declaration.initializer)
                    if (slot != null) {
                        slotVariables += declaration
                        declaration.type = slot.type.withNullabilityOf(declaration.type)
                    }
                }
            }
            return super.visitVariable(declaration)
        }

        override fun visitSetValue(expression: IrSetValue): IrExpression {
            val owner = expression.symbol.owner
            if (owner is IrVariable && owner in slotVariables) {
                prepareUiArgument(expression.value, owner.type)
            }
            return super.visitSetValue(expression)
        }

        override fun visitWhen(expression: IrWhen): IrExpression {
            val switch = uiSwitch
            if (
                switch == null ||
                    expression in generatedWhens ||
                    scopes.lastOrNull() == null ||
                    !expression.type.isUnit() ||
                    !containsUiCall(expression)
            ) {
                return super.visitWhen(expression)
            }
            // Conditions that can't change pick their branch once, at mount: a plain branch, with
            // no
            // region, owner or tracked selector (`when (route)` on a @Once route, `if (header)` on
            // a @Once flag).
            if (expression.branches.all { it is IrElseBranch || isStatic(it.condition) })
                return super.visitWhen(expression)
            return lowerUiWhen(expression, switch)
        }

        /**
         * `if (a) A() else if (b) B() else C()` in UI code → `uiSwitch($ui, { if (a) 0 else if (b)
         * 1 else 2 }, { i, scope -> when (i) { 0 -> A(); 1 -> B(); 2 -> C() } })`. Conditions move
         * into the tracked selector (so prop and signal reads in them are reactive); branch bodies
         * move into a UI lambda that mounts into the branch's own region.
         */
        private fun lowerUiWhen(w: IrWhen, switch: IrSimpleFunctionSymbol): IrExpression {
            reportReturnsLeavingBranches(w)
            val parent = parents.last()
            val s = w.startOffset
            val e = w.endOffset
            val intType = context.irBuiltIns.intType
            val unitType = context.irBuiltIns.unitType
            val hasElse = w.branches.lastOrNull() is IrElseBranch

            // Single-branch `if (cond) { body }` (no `else`) → `uiIf`, avoiding Int boxing,
            // `when (index)` dispatch, and selector closures for forwarded Boolean props or
            // BooleanSignals.
            val ifDirect = uiIfDirect
            val ifProp = uiIfProp
            val boolPropCls = booleanProp
            if (
                w.branches.size == 1 &&
                    !hasElse &&
                    ifDirect != null &&
                    ifProp != null &&
                    boolPropCls != null
            ) {
                val branch = w.branches[0]
                val cond = branch.condition
                val content =
                    newLambda(parent, unitType, listOf(CrowNames.SCOPE_PARAM to scopeType))
                scopeParams[content] = content.parameters[0]
                val cb = DeclarationIrBuilder(context, content.symbol, s, e)
                content.body = cb.irBlockBody { +branch.result }
                content.body!!.patchDeclarationParents(content)
                val contentExpr =
                    IrFunctionExpressionImpl(
                        s,
                        e,
                        context.irBuiltIns.functionN(1).typeWith(scopeType, unitType),
                        content,
                        IrStatementOrigin.LAMBDA,
                    )

                val call =
                    when {
                        cond is IrGetValue &&
                            getterOf[cond.symbol.owner]?.type?.classOrNull == boolPropCls -> {
                            val forwarded = getterOf.getValue(cond.symbol.owner as IrValueParameter)
                            rawReads += cond
                            IrCallImpl(s, e, unitType, ifProp, 0, null, null).apply {
                                arguments[0] = getScope(w)
                                arguments[1] =
                                    IrGetValueImpl(
                                        cond.startOffset,
                                        cond.endOffset,
                                        forwarded.type,
                                        forwarded.symbol,
                                        null,
                                    )
                                arguments[2] = cond
                                arguments[3] = contentExpr
                            }
                        }
                        directSignalProp(cond, boolPropCls) != null -> {
                            val recv = directSignalProp(cond, boolPropCls)!!
                            IrCallImpl(s, e, unitType, ifDirect, 0, null, null).apply {
                                arguments[0] = getScope(w)
                                arguments[1] = recv
                                arguments[2] = contentExpr
                            }
                        }
                        else -> {
                            IrCallImpl(s, e, unitType, ifDirect, 0, null, null).apply {
                                arguments[0] = getScope(w)
                                arguments[1] = getterLambda(cond, boolPropCls.defaultType)
                                arguments[2] = contentExpr
                            }
                        }
                    }
                call.transformChildrenVoid(this)
                return call
            }

            val selector = newLambda(parent, intType, emptyList())
            val sb = DeclarationIrBuilder(context, selector.symbol, s, e)
            val selectorBranches =
                w.branches
                    .mapIndexed { i, b ->
                        if (b is IrElseBranch)
                            IrElseBranchImpl(b.startOffset, b.endOffset, b.condition, sb.irInt(i))
                        else IrBranchImpl(b.startOffset, b.endOffset, b.condition, sb.irInt(i))
                    }
                    .toMutableList()
            if (!hasElse)
                selectorBranches += IrElseBranchImpl(s, e, sb.irTrue(), sb.irInt(w.branches.size))
            selector.body = sb.irBlockBody {
                +irReturn(IrWhenImpl(s, e, intType, w.origin, selectorBranches))
            }
            selector.body!!.patchDeclarationParents(selector)

            val content =
                newLambda(
                    parent,
                    unitType,
                    listOf("index" to intType, CrowNames.SCOPE_PARAM to scopeType),
                )
            val index = content.parameters[0]
            scopeParams[content] = content.parameters[1]
            val cb = DeclarationIrBuilder(context, content.symbol, s, e)
            val contentBranches =
                w.branches.mapIndexed { i, b ->
                    IrBranchImpl(
                        b.startOffset,
                        b.endOffset,
                        cb.irEquals(cb.irGet(index), cb.irInt(i)),
                        b.result,
                    )
                }
            val dispatch = IrWhenImpl(s, e, unitType, null, contentBranches)
            generatedWhens += dispatch
            content.body = cb.irBlockBody { +dispatch }
            content.body!!.patchDeclarationParents(content)

            val call = IrCallImpl(s, e, unitType, switch, 0, null, null)
            call.arguments[0] = getScope(w)
            call.arguments[1] =
                IrFunctionExpressionImpl(
                    s,
                    e,
                    context.irBuiltIns.functionN(0).typeWith(intType),
                    selector,
                    IrStatementOrigin.LAMBDA,
                )
            call.arguments[2] =
                IrFunctionExpressionImpl(
                    s,
                    e,
                    context.irBuiltIns.functionN(2).typeWith(intType, scopeType, unitType),
                    content,
                    IrStatementOrigin.LAMBDA,
                )
            call.transformChildrenVoid(this)
            return call
        }

        /**
         * A branch body becomes a lambda, so a `return` in it that targets a function outside the
         * branch would return from the lambda instead (and fail bytecode verification). Guard
         * clauses were rewritten by [GuardClauses]; what's left is reported as CR1004.
         */
        private fun reportReturnsLeavingBranches(w: IrWhen) {
            val file = currentFile ?: return
            for (branch in w.branches) {
                val inside = HashSet<IrReturnTargetSymbol>()
                branch.result.acceptVoid(
                    object : IrVisitorVoid() {
                        override fun visitElement(element: IrElement) =
                            element.acceptChildrenVoid(this)

                        override fun visitFunction(declaration: IrFunction) {
                            inside += declaration.symbol
                            super.visitFunction(declaration)
                        }

                        override fun visitReturnableBlock(expression: IrReturnableBlock) {
                            inside += expression.symbol
                            super.visitReturnableBlock(expression)
                        }

                        override fun visitReturn(expression: IrReturn) {
                            if (expression.returnTargetSymbol !in inside) {
                                val name =
                                    (expression.returnTargetSymbol.owner as? IrFunction)
                                        ?.name
                                        ?.asString() ?: "the component"
                                context.diagnosticReporter
                                    .at(expression, file)
                                    .report(CrowErrors.CR1004_RETURN_IN_REACTIVE_BRANCH, name)
                            }
                            super.visitReturn(expression)
                        }
                    }
                )
            }
        }

        override fun visitGetValue(expression: IrGetValue): IrExpression {
            val owner = expression.symbol.owner
            if (owner is IrValueParameter) {
                val getter = getterOf[owner]
                if (getter != null && expression !in rawReads)
                    return readProp(expression, owner, getter)
                if (owner in retypedParams && expression.type != owner.type) {
                    return IrGetValueImpl(
                        expression.startOffset,
                        expression.endOffset,
                        owner.type,
                        owner.symbol,
                        expression.origin,
                    )
                }
            }
            if (owner is IrVariable && owner in slotVariables && expression.type != owner.type) {
                return IrGetValueImpl(
                    expression.startOffset,
                    expression.endOffset,
                    owner.type,
                    owner.symbol,
                    expression.origin,
                )
            }
            return super.visitGetValue(expression)
        }

        /** `p` → `if (p$p != null) p$p.get() else p`. */
        private fun readProp(
            at: IrGetValue,
            raw: IrValueParameter,
            getter: IrValueParameter,
        ): IrExpression {
            val type = propType.getValue(raw)
            val scopeSymbol = parents.lastOrNull()?.symbol ?: return at
            // One call to a runtime reader per read site (compact; inlined by the runtime
            // compiler).
            val reader =
                when {
                    // A lambda's props are boxed and read through the generic reader (see
                    // prepareUiLambda).
                    raw in lambdaProps -> readers["readProp"]
                    type.isInt() -> readers["readIntProp"]
                    type.isLong() -> readers["readLongProp"]
                    type.isFloat() -> readers["readFloatProp"]
                    type.isDouble() -> readers["readDoubleProp"]
                    type.isBoolean() -> readers["readBooleanProp"]
                    else -> readers["readProp"]
                }
            if (reader != null) {
                return DeclarationIrBuilder(context, scopeSymbol, at.startOffset, at.endOffset)
                    .run {
                        irCall(reader, type).apply {
                            if (reader.owner.typeParameters.isNotEmpty()) typeArguments[0] = type
                            arguments[0] = irGet(getter)
                            arguments[1] = irGet(raw)
                        }
                    }
            }
            val getFn =
                getter.type.classOrNull!!.owner.functions.single { it.name.asString() == "get" }
            return DeclarationIrBuilder(context, scopeSymbol, at.startOffset, at.endOffset).run {
                irIfThenElse(
                    type,
                    irNotEquals(irGet(getter), irNull()),
                    irCall(getFn.symbol, type).apply {
                        arguments[0] = irImplicitCast(irGet(getter), getter.type.makeNotNull())
                    },
                    irImplicitCast(irGet(raw), type),
                )
            }
        }

        /** Lambdas passed inline to inline functions run in the caller's scope. */
        private fun markTransparentLambdas(call: IrCall) {
            val callee = call.symbol.owner
            if (!callee.isInline) return
            for ((i, p) in callee.parameters.withIndex()) {
                if (p.isNoinline || p.isCrossinline || p.kind != IrParameterKind.Regular) continue
                val lambda =
                    (call.arguments.getOrNull(i) as? IrFunctionExpression)?.function ?: continue
                if (lambda !in scopeParams) transparentLambdas += lambda
            }
        }

        override fun visitCall(expression: IrCall): IrExpression {
            val callee = expression.symbol.owner

            if (callee.isIntrinsic(CrowNames.currentUiScope)) return getScope(expression)
            if (callee.isIntrinsic(CrowNames.invokeUi)) return lowerInvokeUi(expression)
            if (callee.isIntrinsic(CrowNames.isLiveProp)) return lowerIsLiveProp(expression)
            if (callee.isIntrinsic(CrowNames.liveProp) || callee.isIntrinsic(CrowNames.liveIntProp))
                return lowerLiveProp(expression)

            invokeOfScopedLambda(expression)?.let {
                return it
            }
            lowerLocalAccess(expression)?.let {
                return it
            }
            leafVariant(expression)?.let {
                return it.transform(this, null)
            }
            fuseModifiers(expression)?.let {
                return it.transform(this, null)
            }
            markOnceContent(expression)
            val directBindings = directApplier(expression)

            val target =
                when {
                    callee in transformedLocal -> callee
                    needsTransform(callee) -> stubFor(callee)
                    else -> null
                }
            if (target == null) {
                markTransparentLambdas(expression)
                return super.visitCall(expression)
            }

            // Lambdas passed to @Ui-typed parameters become @Ui lambdas before their bodies are
            // visited.
            for ((i, p) in callee.parameters.withIndex()) {
                if (i >= expression.arguments.size) break
                when {
                    p in retypedParams -> prepareUiArgument(expression.arguments[i], p.type)
                    p.type.isUiFunctionType() ->
                        prepareUiArgument(
                            expression.arguments[i],
                            p.type.makeNotNull().toScopedFunctionType(),
                        )
                }
            }
            markTransparentLambdas(expression)

            // Props: decide each prop argument's (raw, getter) pair before visiting children.
            val plan = propPlan[target].orEmpty()
            val getterArgs = arrayOfNulls<IrExpression>(plan.size)
            for ((j, entry) in plan.withIndex()) {
                val (index, getterParam) = entry
                val arg =
                    expression.arguments.getOrNull(index) ?: continue // default value: no getter
                when {
                    // Forward a getter as is only when it is the kind this prop takes (a UI
                    // lambda's
                    // generic Prop into an Int prop's IntProp is wrapped below like any
                    // expression).
                    arg is IrGetValue &&
                        getterOf[arg.symbol.owner]?.type?.classOrNull ==
                            getterParam.type.classOrNull -> {
                        // Forwarding the caller's own prop: pass its getter through, no new lambda.
                        val forwarded = getterOf.getValue(arg.symbol.owner as IrValueParameter)
                        rawReads += arg
                        getterArgs[j] =
                            IrGetValueImpl(
                                arg.startOffset,
                                arg.endOffset,
                                forwarded.type,
                                forwarded.symbol,
                                null,
                            )
                    }
                    directSignalProp(arg, getterParam.type.classOrNull) != null -> {
                        // Bare read on a primitive signal implementing the required *Prop: pass it
                        // directly.
                        getterArgs[j] = directSignalProp(arg, getterParam.type.classOrNull)!!
                        expression.arguments[index] =
                            placeholder(target.parameters[index].type, arg)
                    }
                    isStatic(arg) -> Unit
                    arg in directArgs -> Unit // bound directly by the caller's graph: a plain value
                    conditionallyLive(arg) != null && fusedDecisions[arg] == null -> {
                        // Live only if one of the caller's props it reads is: decide at runtime. A
                        // static call passes the value once, with no getter and no binding.
                        val props = conditionallyLive(arg)!!
                        val rawType = target.parameters[index].type
                        val decision = decisions.remove(arg)
                        val copy = arg.deepCopyWithSymbols(parents.last())
                        // In the static branch every prop in `props` has `p$p == null`, so read raw
                        // directly.
                        copy.acceptVoid(
                            object : IrVisitorVoid() {
                                override fun visitElement(element: IrElement) =
                                    element.acceptChildrenVoid(this)

                                override fun visitGetValue(expression: IrGetValue) {
                                    if (expression.symbol.owner in props) rawReads += expression
                                }
                            }
                        )
                        val live = { liveCondition(props, arg) }
                        val getter =
                            if (decision != null) slotFor(decision, arg)
                            else getterLambda(arg, getterParam.type.makeNotNull())
                        getterArgs[j] =
                            DeclarationIrBuilder(
                                    context,
                                    parents.last().symbol,
                                    arg.startOffset,
                                    arg.endOffset,
                                )
                                .irIfThenElse(
                                    getterParam.type,
                                    live(),
                                    getter,
                                    IrConstImpl.constNull(
                                        arg.startOffset,
                                        arg.endOffset,
                                        getterParam.type,
                                    ),
                                )
                        expression.arguments[index] =
                            DeclarationIrBuilder(
                                    context,
                                    parents.last().symbol,
                                    arg.startOffset,
                                    arg.endOffset,
                                )
                                .irIfThenElse(rawType, live(), placeholder(rawType, arg), copy)
                    }
                    else -> {
                        val rawType = target.parameters[index].type
                        val fused = fusedDecisions.remove(arg)
                        val decision = decisions.remove(arg)
                        getterArgs[j] =
                            when {
                                fused != null -> localSlotFor(fused, arg)
                                decision != null -> slotFor(decision, arg)
                                else -> getterLambda(arg, getterParam.type.makeNotNull())
                            }
                        expression.arguments[index] = placeholder(rawType, arg)
                    }
                }
            }

            expression.transformChildrenVoid(this)
            for (j in getterArgs.indices) getterArgs[j] = getterArgs[j]?.transform(this, null)

            val call =
                IrCallImpl(
                    expression.startOffset,
                    expression.endOffset,
                    expression.type,
                    target.symbol,
                    expression.typeArguments.size,
                    expression.origin,
                    expression.superQualifierSymbol,
                )
            for (i in expression.typeArguments.indices) call.typeArguments[i] =
                expression.typeArguments[i]
            for (i in expression.arguments.indices) call.arguments[i] = expression.arguments[i]
            for ((j, entry) in plan.withIndex()) {
                val getterParam = entry.second
                call.arguments[getterParam.indexInParameters] =
                    getterArgs[j]
                        ?: IrConstImpl.constNull(
                            expression.startOffset,
                            expression.endOffset,
                            getterParam.type,
                        )
            }
            if (target.isUi()) call.arguments[target.parameters.size - 1] = getScope(expression)
            if (directBindings.isEmpty()) return call
            return DeclarationIrBuilder(
                    context,
                    parents.last().symbol,
                    call.startOffset,
                    call.endOffset,
                )
                .irBlock(resultType = call.type) {
                    if (directBindings.any { it.target == null }) {
                        val applied = irTemporary(call, "applied")
                        for (b in directBindings) {
                            +storeTarget(b.plan, b.slot, b.target ?: irGet(applied))
                        }
                        +irGet(applied)
                    } else {
                        +call
                        for (b in directBindings) +storeTarget(b.plan, b.slot, b.target!!)
                    }
                }
        }

        // --- Binding fusion (RFC §6.4)
        // ------------------------------------------------------------
        //
        // A `@BoundTo` argument that reads only the component's compiled local state, at a call
        // that runs once per instance, is bound by the component's graph itself: the target (an
        // applier's node, or what a leaf's `@LeafVariant` returns) is stored in a field of the
        // graph and its generated `update(mask)` writes the value. No getter, no slot object, no
        // binding entry. (Reviewed with Gemini: docs/proposal/reviews/binding-fusion-gemini.md.)

        /** What [plan] writes to through [slot]: [target], or what the applier returns when null. */
        private inner class DirectBinding(
            val plan: LocalPlan,
            val slot: DirectSlot,
            val target: IrExpression?,
        )

        /**
         * For an applier call with directly bindable `@BoundTo` arguments: the bindings to store
         * after it. An applier that returns a bindable names the target itself (a node's second
         * border isn't the node's own slot, and only the applier knows it is the second); any other
         * applier's target is its first argument, the node.
         */
        private fun directApplier(call: IrCall): List<DirectBinding> {
            val callee = call.symbol.owner
            val bindings = ArrayList<DirectBinding>()
            for ((i, p) in callee.parameters.withIndex()) {
                val slot = boundSlot(p) ?: continue
                val arg = call.arguments.getOrNull(i) ?: continue
                val fused = fusedDecisions[arg] ?: continue
                if (!runsOncePerInstance(fused.plan)) continue
                val returnsTarget = canTarget(callee.returnType, fused.kind)
                val targetParam =
                    callee.parameters.firstOrNull { it.kind == IrParameterKind.Regular } ?: continue
                val node = call.arguments.getOrNull(targetParam.indexInParameters) as? IrGetValue
                if (!returnsTarget && (node == null || !canTarget(targetParam.type, fused.kind)))
                    continue
                fusedDecisions.remove(arg)
                directArgs += arg
                val type = if (returnsTarget) callee.returnType else targetParam.type
                val target =
                    if (returnsTarget || node == null) null
                    else
                        IrGetValueImpl(
                            node.startOffset,
                            node.endOffset,
                            node.type,
                            node.symbol,
                            null,
                        )
                bindings += DirectBinding(fused.plan, addDirect(fused, type, slot), target)
            }
            return bindings
        }

        /**
         * A call to a `@LeafVariant` function whose props are all static (except optionally its
         * `@BoundTo` argument when bound directly by the enclosing compiled local graph) → its
         * `@LeafVariant` (which builds and attaches the node with fused modifiers).
         *
         * For static `@BoundTo` calls (no compiled-graph binding), only lowers when the variant is
         * `inline` and has fusable modifiers to peel, eliminating modifier object allocations
         * without inlining plain modifier-less leaf calls.
         */
        private fun leafVariant(call: IrCall): IrExpression? {
            val callee = call.symbol.owner
            val variantName =
                (callee.getAnnotation(CrowNames.LeafVariantFq)?.arguments?.getOrNull(0) as? IrConst)
                    ?.value as? String ?: return null
            val boundParam = callee.parameters.firstOrNull { boundSlot(it) != null } ?: return null
            val arg = call.arguments.getOrNull(boundParam.indexInParameters) ?: return null
            val fused = fusedDecisions[arg]
            if (fused != null) {
                if (!runsOncePerInstance(fused.plan)) return null
            } else {
                if (call.type != context.irBuiltIns.unitType || !isStatic(arg)) return null
            }
            // The variant takes its other props as plain values: any that can change needs the
            // normal call with getters (found by live-text-style: `Text(local, color = theme.heading)`).
            for (p in callee.parameters) {
                if (p === boundParam || !isPropCandidate(callee, p)) continue
                if (!isStatic(call.arguments.getOrNull(p.indexInParameters))) return null
            }
            val pkg = callee.getPackageFragment().packageFqName
            val variant =
                finder
                    .findFunctions(CallableId(pkg, Name.identifier(variantName)))
                    .singleOrNull()
                    ?.owner ?: return null
            if (fused != null) {
                if (!canTarget(variant.returnType, fused.kind)) return null
            } else if (!variant.isInline) {
                return null
            }
            val scopeParam = variant.parameters.firstOrNull() ?: return null
            val s = call.startOffset
            val e = call.endOffset
            val leaf = IrCallImpl(s, e, variant.returnType, variant.symbol, 0, null, null)
            val temps = ArrayList<IrVariable>()
            for (p in variant.parameters) {
                leaf.arguments[p.indexInParameters] =
                    when {
                        p === scopeParam -> getScope(call)
                        p.hasAnnotation(CrowNames.FusedModifiersFq) ->
                            null // filled below if the modifier ends in built-ins
                        else -> {
                            val source =
                                callee.parameters.firstOrNull {
                                    it.name == p.name && it.kind == IrParameterKind.Regular
                                } ?: return null
                            call.arguments.getOrNull(source.indexInParameters)
                        }
                    }
            }
            // The leaf's own modifier fuses too.
            val fusedParam =
                variant.parameters.firstOrNull { it.hasAnnotation(CrowNames.FusedModifiersFq) }
            val modifierParam =
                variant.parameters.firstOrNull {
                    it.kind == IrParameterKind.Regular && it.type.isPropsCarrier()
                }
            var peeled = false
            if (fusedParam != null && modifierParam != null) {
                val chain = leaf.arguments[modifierParam.indexInParameters]
                if (chain != null) {
                    peelModifiers(chain, fusedParam.type as IrSimpleType, s, e, temps)?.let {
                        (prefix, lambda) ->
                        leaf.arguments[modifierParam.indexInParameters] = prefix
                        leaf.arguments[fusedParam.indexInParameters] = lambda
                        peeled = true
                    }
                }
            }
            if (fused == null) {
                if (!peeled) return null
                return DeclarationIrBuilder(context, parents.last().symbol, s, e).irBlock(
                    resultType = call.type
                ) {
                    for (t in temps) +t
                    +leaf
                    +irGetObject(context.irBuiltIns.unitClass)
                }
            }
            fusedDecisions.remove(arg)
            val field = addDirect(fused, variant.returnType, boundSlot(boundParam)!!)
            return DeclarationIrBuilder(context, parents.last().symbol, s, e).irBlock(
                resultType = call.type
            ) {
                for (t in temps) +t
                val node = irTemporary(leaf, "leaf")
                +storeTarget(fused.plan, field, irGet(node))
            }
        }

        // --- Modifier fusion (RFC §6.4) ----------------------------------------------------------
        //
        // A call to an inline container marked `@FusedTarget` whose modifier argument ends in a run
        // of `@IntrinsicModifier` factories is retargeted to the container's internal fused
        // variant: the rest of the chain (an opaque value, or a chain ending in a custom modifier)
        // stays the `modifier` argument, applied first, and the run becomes a lambda calling the
        // factories' appliers on the new node, outer to inner, before it is attached. The lambda
        // is inlined with the container: no modifier objects. Non-trivial arguments that aren't
        // props are evaluated into temporaries first, so evaluation order is unchanged.
        // (Contract reviewed with Gemini:
        // docs/proposal/reviews/modifier-fusion-contract-gemini.md.)

        /**
         * The retargeted call (possibly in a block with temporaries), or null when nothing fuses.
         */
        private fun fuseModifiers(call: IrCall): IrExpression? {
            val callee = call.symbol.owner
            if (!callee.isInline) return null
            val targetName =
                (callee.getAnnotation(CrowNames.FusedTargetFq)?.arguments?.getOrNull(0) as? IrConst)
                    ?.value as? String ?: return null
            val modifierParam =
                callee.parameters.firstOrNull {
                    it.kind == IrParameterKind.Regular && it.type.isPropsCarrier()
                } ?: return null
            val chain = call.arguments.getOrNull(modifierParam.indexInParameters) ?: return null
            val pkg = callee.getPackageFragment().packageFqName
            val target =
                finder
                    .findFunctions(CallableId(pkg, Name.identifier(targetName)))
                    .singleOrNull { candidate ->
                        val ps = candidate.owner.parameters
                        ps.count { it.hasAnnotation(CrowNames.FusedModifiersFq) } == 1 &&
                            ps.size == callee.parameters.size + 1
                    }
                    ?.owner ?: return null
            val fusedParam =
                target.parameters.single { it.hasAnnotation(CrowNames.FusedModifiersFq) }
            val fnType = fusedParam.type as? IrSimpleType ?: return null
            val s = call.startOffset
            val e = call.endOffset
            val temps = ArrayList<IrVariable>()
            val (prefix, lambda) = peelModifiers(chain, fnType, s, e, temps) ?: return null

            val retargeted =
                IrCallImpl(
                    s,
                    e,
                    call.type,
                    target.symbol,
                    call.typeArguments.size,
                    call.origin,
                    null,
                )
            for (i in call.typeArguments.indices) retargeted.typeArguments[i] =
                call.typeArguments[i]
            for (p in target.parameters) {
                retargeted.arguments[p.indexInParameters] =
                    when {
                        p === fusedParam -> lambda
                        else -> {
                            val source =
                                callee.parameters.firstOrNull {
                                    it.name == p.name && it.kind == p.kind
                                } ?: return null
                            // Hidden parameters (the UI scope, getters) are filled in when the new
                            // call is lowered.
                            if (source === modifierParam) prefix
                            else call.arguments.getOrNull(source.indexInParameters)
                        }
                    }
            }
            if (temps.isEmpty()) return retargeted
            return DeclarationIrBuilder(context, parents.last().symbol, s, e).irBlock(
                s,
                e,
                resultType = call.type,
            ) {
                for (t in temps) +t
                +retargeted
            }
        }

        /**
         * Splits [chain] into the prefix that stays a modifier value and a lambda of type [fnType]
         * applying the trailing run of fusable built-ins, outer to inner. Non-trivial non-prop
         * arguments are evaluated into [temps] first. Null when nothing fuses.
         */
        private fun peelModifiers(
            chain: IrExpression,
            fnType: IrSimpleType,
            s: Int,
            e: Int,
            temps: MutableList<IrVariable>,
        ): Pair<IrExpression, IrFunctionExpression>? {
            var prefix = chain
            val run = ArrayList<Pair<IrCall, IrSimpleFunctionSymbol>>() // innermost first
            while (true) {
                val link = prefix as? IrCall ?: break
                val applier = applierOf(link.symbol.owner) ?: break
                val receiver =
                    link.symbol.owner.parameters.indexOfFirst {
                        it.kind == IrParameterKind.ExtensionReceiver
                    }
                run += link to applier
                prefix = link.arguments[receiver] ?: break
            }
            if (run.isEmpty()) return null
            val (nodeType, envType) = fnType.arguments.take(2).map { (it as IrTypeProjection).type }
            val lambda =
                newLambda(
                    parents.last(),
                    context.irBuiltIns.unitType,
                    listOf("node" to nodeType, "env" to envType),
                )
            onceLambdas += lambda
            val (node, env) = lambda.parameters
            val b = DeclarationIrBuilder(context, lambda.symbol, s, e)
            val outerBuilder = DeclarationIrBuilder(context, parents.last().symbol, s, e)
            lambda.body = b.irBlockBody {
                for ((link, applier) in run.asReversed()) {
                    val factory = link.symbol.owner
                    val applierFn = applier.owner
                    +irCall(applier).apply {
                        arguments[0] = irGet(node)
                        arguments[1] = irGet(env)
                        var k = 2
                        for ((i, p) in factory.parameters.withIndex()) {
                            if (p.kind == IrParameterKind.ExtensionReceiver) continue
                            val arg =
                                link.arguments.getOrNull(
                                    i
                                ) // getter slots are filled when the applier call is lowered
                            val isProp = isPropCandidate(applierFn, applierFn.parameters[k])
                            arguments[k] =
                                if (arg == null || isProp || arg.isTrivialArgument()) {
                                    arg // props become getters anyway; trivial ones have no effects
                                    // to order
                                } else {
                                    val temp =
                                        outerBuilder.scope.createTemporaryVariable(arg, "fused")
                                    temps += temp
                                    IrGetValueImpl(
                                        arg.startOffset,
                                        arg.endOffset,
                                        temp.type,
                                        temp.symbol,
                                        null,
                                    )
                                }
                            k++
                        }
                    }
                }
            }
            lambda.body!!.patchDeclarationParents(lambda)
            return prefix to
                IrFunctionExpressionImpl(s, e, fnType, lambda, IrStatementOrigin.LAMBDA)
        }

        /** Arguments whose evaluation has no effect to keep in order. */
        private fun IrExpression.isTrivialArgument(): Boolean =
            this is IrConst ||
                this is IrGetValue ||
                this is IrGetObjectValue ||
                this is IrGetEnumValue ||
                this is IrFunctionExpression

        /** Arguments that can never change: passed raw, with no getter. */
        /**
         * Whether [arg] can never change after mount: it performs no reactive read. With [props],
         * reads of the caller's own prop parameters are allowed and collected instead (the argument
         * is then live only if one of those props is: see the conditional getter in [visitCall]).
         */
        private fun isStatic(
            arg: IrExpression?,
            props: MutableSet<IrValueParameter>? = null,
        ): Boolean =
            when (arg) {
                null -> true
                is IrConst -> true
                is IrGetEnumValue,
                is IrGetObjectValue -> true
                is IrGetValue ->
                    when (val v = arg.symbol.owner) {
                        is IrVariable ->
                            !v.isVar // local vals are snapshots; reactive reads in them are
                        // rejected (CR1001)
                        is IrValueParameter ->
                            if (!getterOf.containsKey(v)) true
                            else if (props != null) props.add(v).let { true } else false
                        else -> false
                    }
                is IrStringConcatenation -> arg.arguments.all { isStatic(it, props) }
                is IrWhen ->
                    arg.branches.all { isStatic(it.condition, props) && isStatic(it.result, props) }
                is org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall ->
                    isStatic(arg.argument, props)
                is IrCall -> isPureCall(arg) && arg.arguments.all { isStatic(it, props) }
                else -> false
            }

        /**
         * Calls that cannot read reactive state: the default getter of a top-level `val` of a
         * non-reactive type, and Kotlin standard-library functions whose receiver, arguments and
         * result are all primitives, strings or arrays (final types: no user code runs behind
         * them).
         */
        private fun isPureCall(call: IrCall): Boolean {
            val callee = call.symbol.owner
            val property = callee.correspondingPropertySymbol?.owner
            if (
                property != null &&
                    !property.isVar &&
                    callee.parent is IrPackageFragment &&
                    callee.parameters.isEmpty() &&
                    !callee.returnType.isReactiveType() &&
                    (property.isConst || property.hasDefaultGetter())
            ) {
                return true
            }
            // A final member `val` with the default getter reads a field: no user code runs, and
            // the
            // read is static whenever its receiver is (`item.name` on a data class item).
            if (
                property != null &&
                    !property.isVar &&
                    !callee.isFakeOverride &&
                    callee.modality == org.jetbrains.kotlin.descriptors.Modality.FINAL &&
                    callee.parameters.singleOrNull()?.kind == IrParameterKind.DispatchReceiver &&
                    !callee.returnType.isReactiveType() &&
                    property.hasDefaultGetter()
            ) {
                return true
            }
            // `x == null` / `x != null` compares references: no equals() runs, whatever x's type
            // (`if (leadingIcon != null)` on an optional slot picks its branch once, at mount).
            if (
                (call.symbol == context.irBuiltIns.eqeqSymbol ||
                    call.symbol == context.irBuiltIns.eqeqeqSymbol) &&
                    call.arguments.any { it is IrConst && it.value == null }
            ) {
                return true
            }
            val pkg = (callee.getPackageFragment().packageFqName).asString()
            if (pkg != "kotlin" && !pkg.startsWith("kotlin.")) return false
            // Judge by the actual arguments: `"a" + s` is String.plus(Any?), safe when s is a
            // String.
            return call.arguments.all { it == null || it.type.isFinalValueType() } &&
                call.type.isFinalValueType()
        }

        /**
         * Whether a property's getter is the default one (reads its backing field, runs no code).
         * Decided from FIR, which exists both for declarations compiled now and for ones read back
         * from class files (another module, or this module's unchanged files in an incremental
         * build), so the answer never depends on what happened to be recompiled.
         */
        private fun IrProperty.hasDefaultGetter(): Boolean {
            val fir =
                (this as? org.jetbrains.kotlin.fir.lazy.Fir2IrLazyProperty)?.fir
                    ?: ((this as? org.jetbrains.kotlin.ir.declarations.IrMetadataSourceOwner)
                            ?.metadata
                            as? org.jetbrains.kotlin.fir.backend.FirMetadataSource.Property)
                        ?.fir
                    ?: return false
            return !fir.isVar &&
                fir.delegate == null &&
                (fir.getter == null ||
                    fir.getter is
                        org.jetbrains.kotlin.fir.declarations.impl.FirDefaultPropertyAccessor)
        }

        private fun IrType.isFinalValueType(): Boolean {
            val fq = classFqName?.asString() ?: return false
            return fq in FINAL_VALUE_TYPES
        }

        /**
         * The caller's prop parameters [arg] reads, if those reads are its only dynamic part and
         * the expression is small. The static path evaluates a copy of the expression and the live
         * test checks every prop, so for large expressions the duplicated code costs more than the
         * getter it saves (E2: a 14-prop concatenation per component added ~340 bytes each).
         */
        private fun conditionallyLive(arg: IrExpression): Set<IrValueParameter>? {
            val props = LinkedHashSet<IrValueParameter>()
            if (!isStatic(arg, props) || props.isEmpty() || props.size > CONDITIONAL_MAX_PROPS)
                return null
            return if (arg.irSize() <= CONDITIONAL_MAX_SIZE) props else null
        }

        /** Number of IR elements in this subtree (a proxy for the code its copy costs). */
        private fun IrElement.irSize(): Int {
            var n = 0
            acceptVoid(
                object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        n++
                        element.acceptChildrenVoid(this)
                    }
                }
            )
            return n
        }

        /** `p1$p != null || p2$p != null`. */
        private fun liveCondition(props: Set<IrValueParameter>, at: IrElement): IrExpression {
            val b =
                DeclarationIrBuilder(context, parents.last().symbol, at.startOffset, at.endOffset)
            return props
                .map { p ->
                    val g = getterOf.getValue(p)
                    b.irNotEquals(b.irGet(g), b.irNull())
                }
                .reduce { acc, c ->
                    b.irIfThenElse(context.irBuiltIns.booleanType, acc, b.irTrue(), c)
                }
        }

        /** The raw slot of a dynamic argument: a default value of the raw type, never read. */
        private fun placeholder(rawType: IrType, at: IrExpression): IrExpression {
            val s = at.startOffset
            val e = at.endOffset
            return when {
                rawType.isInt() -> IrConstImpl.int(s, e, rawType, 0)
                rawType.isLong() -> IrConstImpl.long(s, e, rawType, 0L)
                rawType.isFloat() -> IrConstImpl.float(s, e, rawType, 0f)
                rawType.isDouble() -> IrConstImpl.double(s, e, rawType, 0.0)
                rawType.isBoolean() -> IrConstImpl.boolean(s, e, rawType, false)
                else -> IrConstImpl.constNull(s, e, rawType.makeNullable())
            }
        }

        /** `{ arg }` SAM-converted to the getter interface. */
        private fun getterLambda(arg: IrExpression, getterType: IrType): IrExpression {
            val parent: IrDeclarationParent = parents.last()
            val lambda =
                context.irFactory.buildFun {
                    name = SpecialNames.ANONYMOUS
                    origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
                    visibility = DescriptorVisibilities.LOCAL
                    returnType = arg.type
                }
            lambda.parent = parent
            lambda.body =
                DeclarationIrBuilder(context, lambda.symbol, arg.startOffset, arg.endOffset)
                    .irBlockBody {
                        +irReturn(arg)
                    }
            arg.patchDeclarationParents(lambda)
            val fnType = context.irBuiltIns.functionN(0).typeWith(arg.type)
            val fnExpr =
                IrFunctionExpressionImpl(
                    arg.startOffset,
                    arg.endOffset,
                    fnType,
                    lambda,
                    IrStatementOrigin.LAMBDA,
                )
            return IrTypeOperatorCallImpl(
                arg.startOffset,
                arg.endOffset,
                getterType,
                IrTypeOperator.SAM_CONVERSION,
                getterType,
                fnExpr,
            )
        }

        /**
         * `content(a, b)` on an `@Ui` lambda parameter, local variable, or `@Ui`-typed expression →
         * `content.invoke(a, a$p, b, .., $ui)`: each prop argument passes a getter as for a
         * component call (the caller's own prop forwards its getter, a static value passes none,
         * anything else gets a getter lambda).
         */
        private fun invokeOfScopedLambda(expression: IrCall): IrExpression? {
            if (expression.symbol.owner.name != OperatorNameConventions.INVOKE) return null
            val receiver = expression.arguments.getOrNull(0) ?: return null
            val param = scopedSlot(receiver)
            if (param == null && !receiver.type.isUiFunctionType()) return null
            // The receiver keeps the type the source saw: the @Ui function type (non-null after a
            // smart cast or `!!`, which the lowered call no longer needs).
            val sourceType = receiver.type as? IrSimpleType ?: return null
            val loweredType =
                param?.type?.makeNotNull() ?: sourceType.toScopedFunctionType().makeNotNull()
            prepareUiArgument(receiver, loweredType)
            val count = expression.arguments.size - 1
            // Lambdas passed to its UI slots (`present(p) { Text("…") }`) are UI lambdas.
            for (i in 0 until count) {
                val pt = (sourceType.arguments.getOrNull(i) as? IrTypeProjection)?.type ?: continue
                if (i < sourceType.arguments.size - 1 && pt.isUiFunctionType()) {
                    prepareUiArgument(
                        expression.arguments[i + 1],
                        pt.makeNotNull().toScopedFunctionType(),
                    )
                }
            }
            val isProp =
                BooleanArray(count) {
                    it < sourceType.arguments.size - 1 && isLambdaProp(sourceType, it)
                }
            val getters = arrayOfNulls<IrExpression>(count)
            for (i in 0 until count) {
                if (!isProp[i]) continue
                val arg = expression.arguments[i + 1] ?: continue
                val pt = (sourceType.arguments[i] as IrTypeProjection).type
                when {
                    // Forward a getter as is only when it is already a generic Prop (an IntProp of
                    // a
                    // component's Int prop is wrapped below like any other expression).
                    arg is IrGetValue &&
                        getterOf[arg.symbol.owner]?.type?.classOrNull == propClass -> {
                        val forwarded = getterOf.getValue(arg.symbol.owner as IrValueParameter)
                        rawReads += arg
                        getters[i] =
                            IrGetValueImpl(
                                arg.startOffset,
                                arg.endOffset,
                                forwarded.type,
                                forwarded.symbol,
                                null,
                            )
                    }
                    isStatic(arg) -> Unit
                    else -> {
                        getters[i] = getterLambda(arg, lambdaGetterTypeFor(pt).makeNotNull())
                        expression.arguments[i + 1] = placeholder(pt.makeNullable(), arg)
                    }
                }
            }
            expression.transformChildrenVoid(this)
            for (i in getters.indices) getters[i] = getters[i]?.transform(this, null)

            // Non-null: the receiver was checked above, and transforming it never removes it.
            val transformedReceiver = expression.arguments[0]!!
            val loweredReceiver =
                if (transformedReceiver.type.isMarkedNullable()) {
                    IrTypeOperatorCallImpl(
                        receiver.startOffset,
                        receiver.endOffset,
                        loweredType,
                        IrTypeOperator.IMPLICIT_CAST,
                        loweredType,
                        transformedReceiver,
                    )
                } else {
                    transformedReceiver
                }
            // A function type's classifier is always its FunctionN class.
            val fnClass = (loweredType as IrSimpleType).classOrNull!!.owner
            val invoke = fnClass.functions.single { it.name == OperatorNameConventions.INVOKE }
            val call =
                IrCallImpl(
                    expression.startOffset,
                    expression.endOffset,
                    expression.type,
                    invoke.symbol,
                    0,
                    expression.origin,
                    null,
                )
            var k = 0
            call.arguments[k++] = loweredReceiver
            for (i in 0 until count) {
                call.arguments[k++] = expression.arguments[i + 1]
                if (isProp[i]) {
                    val getterType =
                        lambdaGetterTypeFor((sourceType.arguments[i] as IrTypeProjection).type)
                    call.arguments[k++] =
                        getters[i]
                            ?: IrConstImpl.constNull(
                                expression.startOffset,
                                expression.endOffset,
                                getterType,
                            )
                }
            }
            call.arguments[k] = getScope(expression)
            return call
        }

        /** `isLiveProp(p)` → `p$p != null` for a prop parameter, else `false`. */
        private fun lowerIsLiveProp(expression: IrCall): IrExpression {
            val raw = (expression.arguments[0] as? IrGetValue)?.symbol?.owner as? IrValueParameter
            val getter = raw?.let { getterOf[it] }
            val scopeSymbol = parents.lastOrNull()?.symbol
            if (getter == null || scopeSymbol == null) {
                return IrConstImpl.boolean(
                    expression.startOffset,
                    expression.endOffset,
                    context.irBuiltIns.booleanType,
                    false,
                )
            }
            return DeclarationIrBuilder(
                    context,
                    scopeSymbol,
                    expression.startOffset,
                    expression.endOffset,
                )
                .run {
                    irNotEquals(irGet(getter), irNull())
                }
        }

        /**
         * `liveProp(p)` → `p$p` (the getter, null when the argument was static); `null` for
         * non-props.
         */
        private fun lowerLiveProp(expression: IrCall): IrExpression {
            val raw = (expression.arguments[0] as? IrGetValue)?.symbol?.owner as? IrValueParameter
            val getter =
                raw?.let { getterOf[it] }
                    ?: return IrConstImpl.constNull(
                        expression.startOffset,
                        expression.endOffset,
                        expression.type,
                    )
            return IrGetValueImpl(
                expression.startOffset,
                expression.endOffset,
                getter.type,
                getter.symbol,
                null,
            )
        }

        /** `invokeUi(content, scope)` → `content.invoke(scope)`. */
        private fun lowerInvokeUi(expression: IrCall): IrExpression {
            prepareUiArgument(
                expression.arguments[0],
                context.irBuiltIns.functionN(1).typeWith(scopeType, context.irBuiltIns.unitType),
            )
            expression.transformChildrenVoid(this)
            val content = expression.arguments[0]!!
            val scope = expression.arguments[1]!!
            val fnClass = (content.type as IrSimpleType).classOrNull!!.owner
            val invoke = fnClass.functions.single { it.name == OperatorNameConventions.INVOKE }
            val call =
                IrCallImpl(
                    expression.startOffset,
                    expression.endOffset,
                    expression.type,
                    invoke.symbol,
                    0,
                    null,
                    null,
                )
            call.arguments[0] = content
            call.arguments[1] = scope
            return call
        }
    }
}
