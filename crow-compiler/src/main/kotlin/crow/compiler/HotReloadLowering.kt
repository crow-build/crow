package crow.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.declarations.buildVariable
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irBoolean
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irGetObject
import org.jetbrains.kotlin.ir.builders.irInt
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irVararg
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrLocalDelegatedProperty
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrValueParameter
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrExpressionBody
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.impl.IrAnnotationImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrClassReferenceImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrFunctionExpressionImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrStarProjection
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.types.starProjectedType
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.hasAnnotation
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.util.packageFqName
import org.jetbrains.kotlin.ir.util.patchDeclarationParents
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Dev-mode Crow Live hot-reload IR lowering (`-P plugin:build.crow:hotReload=true`). Completely
 * skipped in release builds (`hotReload=false`), emitting zero extra bytecode or runtime calls.
 *
 * Runs in two phases around `SavedKeyLowering`, `InjectLowering`, and `UiScopeLowering`:
 * 1. [lowerPreUi] (before `SavedKeyLowering` / `InjectLowering` / `UiScopeLowering`):
 *     - Widens `private` and `internal` top-level declarations (skipping synthetic/DI-generated
 *       classes like `CrowImpl`, `ScreenImpl$*`, `KeyedScopeImpl$*`, `RoutesImpl`) to `public` so
 *       `BarrierClassLoader` child classloaders never hit `IllegalAccessError` against sibling
 *       symbols across generations.
 *     - Rewrites `signal(...)` inside `@Ui` functions to `HotRegistry.hotSignal(...)` with exact
 *       static `KClass`, nullability, and generic type signature so type changes and nullability
 *       narrowing never crash with `ClassCastException` or `NullPointerException`.
 *     - Rewrites stateful controller constructors (`TextState`, `BackStack`, `ScrollState`,
 *       `LazyListState`, `LazyGridState`, `PagerState`) inside `@Ui` functions to
 *       `HotRegistry.hotRetain(key, Cls::class) { ... }`.
 *     - Notes every literal of a component's body ([HotLiteralLowering]).
 *     - Rewrites top-level `contextOf(default)` to `HotRegistry.hotContextValue(fqn, default)` so
 *       `Context` identity survives across `BarrierClassLoader` reloads.
 * 2. [lowerPostUi] (after `UiScopeLowering`):
 *     - Splits each non-inline, non-abstract, non-generic, `Unit`-returning top-level `@Ui`
 *       function (including `@Inject @Ui` screens!) into a stable shell calling
 *       `HotRegistry.mount(key, $ui, args, HotBody { ... })` and a sibling public
 *       `@HotComponent(key)` `<Name>$hotBody(args, $ui)` function (disambiguated for overloads)
 *       that `BarrierClassLoader` discovers directly via `@HotComponent`.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class HotReloadLowering(private val context: IrPluginContext) {

    private val builtins = context.finderForBuiltins()

    private val hotRegistryClass =
        builtins.findClass(ClassId(CrowNames.RUNTIME, Name.identifier("HotRegistry")))
    private val hotBodyClass =
        builtins.findClass(ClassId(CrowNames.RUNTIME, Name.identifier("HotBody")))
    private val hotComponentClass =
        builtins.findClass(ClassId(CrowNames.RUNTIME, Name.identifier("HotComponent")))
    private val uiScopeClass = builtins.findClass(CrowNames.UiScope)
    private val literals = HotLiteralLowering(context)

    fun lowerPreUi(moduleFragment: IrModuleFragment) {
        if (hotRegistryClass == null) return
        for (file in moduleFragment.files) {
            literals.collect(file)
            widenTopLevelVisibility(file)
            file.transformChildrenVoid(StateHookTransformer(file))
        }
    }

    fun lowerPostUi(moduleFragment: IrModuleFragment) {
        val regSym = hotRegistryClass ?: return
        val bodySym = hotBodyClass ?: return
        val scopeSym = uiScopeClass ?: return
        val mountFn = regSym.owner.functions.firstOrNull { it.name.asString() == "mount" } ?: return
        val hotCompCls = hotComponentClass
        val hotCompCtor = hotCompCls?.owner?.primaryConstructor

        for (file in moduleFragment.files) {
            val newDecls = ArrayList<IrSimpleFunction>()
            val hotBodies = ArrayList<Pair<IrSimpleFunction, IrSimpleFunction>>()
            val usedBodyNames = HashMap<String, Int>()
            for (decl in file.declarations) {
                if (decl !is IrSimpleFunction) continue
                if (!decl.hasAnnotation(CrowNames.UiFqName)) continue
                if (decl.origin != IrDeclarationOrigin.DEFINED) continue
                if (decl.isInline || decl.isExpect || decl.isExternal || decl.isFakeOverride)
                    continue
                if (decl.modality == Modality.ABSTRACT || decl.typeParameters.isNotEmpty()) continue
                if (!decl.returnType.isUnit()) continue
                val origBody = decl.body ?: continue
                if (origBody !is IrBlockBody && origBody !is IrExpressionBody) continue

                // After UiScopeLowering, the last parameter is `$ui: UiScope`.
                val scopeParam =
                    decl.parameters.lastOrNull {
                        it.kind == IrParameterKind.Regular &&
                            it.name.asString() == CrowNames.SCOPE_PARAM
                    } ?: continue
                if (decl.parameters.any { it.kind != IrParameterKind.Regular }) continue
                val regularParams =
                    decl.parameters.filter {
                        it.kind == IrParameterKind.Regular && it !== scopeParam
                    }

                val pkg = file.packageFqName.asString()
                val fileSimple = file.fileEntry.name.substringAfterLast('/').removeSuffix(".kt")
                val sig = regularParams.joinToString(",") { canonicalTypeSignature(it.type) }
                val componentKey = buildString {
                    if (pkg.isNotEmpty()) append(pkg).append('.')
                    append(fileSimple).append('.').append(decl.name.asString())
                    append('(').append(sig).append(')')
                }

                // Disambiguate overloaded @Ui functions in the same file so JVM method names never
                // collide.
                val baseBodyName = "${decl.name.asString()}\$hotBody"
                val count = (usedBodyNames[baseBodyName] ?: 0) + 1
                usedBodyNames[baseBodyName] = count
                val uniqueBodyName = if (count == 1) baseBodyName else "$baseBodyName\$$count"

                // 1. Create sibling reloadable `<Name>$hotBody(args: Array<Any?>, $ui: UiScope)`
                val anyNullable = context.irBuiltIns.anyNType
                val argsArrayType = context.irBuiltIns.arrayClass.typeWith(anyNullable)
                val hotBodyFn =
                    context.irFactory
                        .buildFun {
                            name = Name.identifier(uniqueBodyName)
                            returnType = context.irBuiltIns.unitType
                            visibility = DescriptorVisibilities.PUBLIC
                            modality = Modality.FINAL
                        }
                        .apply {
                            parent = file
                            val argsParam = addValueParameter("args", argsArrayType)
                            val bodyScopeParam =
                                addValueParameter(CrowNames.SCOPE_PARAM, scopeSym.defaultType)

                            val arrayGetSym =
                                context.irBuiltIns.arrayClass.owner.functions
                                    .first {
                                        it.name.asString() == "get"
                                    }
                                    .symbol

                            val b = DeclarationIrBuilder(context, symbol)
                            if (hotCompCls != null && hotCompCtor != null) {
                                annotations +=
                                    IrAnnotationImpl.fromSymbolOwner(
                                            UNDEFINED_OFFSET,
                                            UNDEFINED_OFFSET,
                                            hotCompCls.defaultType,
                                            hotCompCtor.symbol,
                                        )
                                        .apply {
                                            arguments[0] = b.irString(componentKey)
                                        }
                            }

                            val paramVars = ArrayList<Pair<IrValueParameter, IrVariable>>()
                            for ((idx, origParam) in regularParams.withIndex()) {
                                val v =
                                    buildVariable(
                                            parent = this,
                                            startOffset = origParam.startOffset,
                                            endOffset = origParam.endOffset,
                                            origin = IrDeclarationOrigin.IR_TEMPORARY_VARIABLE,
                                            name = origParam.name,
                                            type = origParam.type,
                                        )
                                        .apply {
                                            initializer =
                                                IrTypeOperatorCallImpl(
                                                    origParam.startOffset,
                                                    origParam.endOffset,
                                                    origParam.type,
                                                    IrTypeOperator.CAST,
                                                    origParam.type,
                                                    b.irCall(arrayGetSym).apply {
                                                        dispatchReceiver = b.irGet(argsParam)
                                                        arguments[1] = b.irInt(idx)
                                                    },
                                                )
                                        }
                                paramVars.add(origParam to v)
                            }

                            // Remap parameter reads in the original body to unpacked locals + new
                            // scopeParam.
                            val paramMap = paramVars.toMap()
                            origBody.transformChildrenVoid(
                                object : IrElementTransformerVoid() {
                                    override fun visitGetValue(
                                        expression: IrGetValue
                                    ): IrExpression {
                                        val owner = expression.symbol.owner
                                        if (owner === scopeParam) {
                                            return b.irGet(bodyScopeParam)
                                        }
                                        paramMap[owner]?.let { mapped ->
                                            return b.irGet(mapped)
                                        }
                                        return super.visitGetValue(expression)
                                    }
                                }
                            )

                            this.body = b.irBlockBody {
                                for ((_, v) in paramVars) +v
                                when (origBody) {
                                    is IrBlockBody -> for (stmt in origBody.statements) +stmt
                                    is IrExpressionBody -> +origBody.expression
                                }
                            }
                            patchDeclarationParents(this)
                        }
                newDecls.add(hotBodyFn)
                hotBodies.add(decl to hotBodyFn)
                literals.claim(file, decl, componentKey)

                // 2. Replace original shell body with HotRegistry.mount(key, $ui, arrayOf(...),
                // HotBody { ... })
                val sb = DeclarationIrBuilder(context, decl.symbol)
                val lambdaFn =
                    context.irFactory
                        .buildFun {
                            name = Name.special("<anonymous>")
                            returnType = context.irBuiltIns.unitType
                            visibility = DescriptorVisibilities.LOCAL
                            origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
                        }
                        .apply {
                            parent = decl
                            val lArgs = addValueParameter("args", argsArrayType)
                            val lScope = addValueParameter("scope", scopeSym.defaultType)
                            val lb = DeclarationIrBuilder(context, symbol)
                            this.body = lb.irBlockBody {
                                +lb.irCall(hotBodyFn.symbol).apply {
                                    arguments[0] = lb.irGet(lArgs)
                                    arguments[1] = lb.irGet(lScope)
                                }
                            }
                        }
                val hotBodyLambda =
                    IrFunctionExpressionImpl(
                        decl.startOffset,
                        decl.endOffset,
                        bodySym.defaultType,
                        lambdaFn,
                        IrStatementOrigin.LAMBDA,
                    )
                val arrayOfSym =
                    builtins
                        .findFunctions(CallableId(FqName("kotlin"), Name.identifier("arrayOf")))
                        .firstOrNull()

                val argsExpr: IrExpression =
                    if (arrayOfSym != null) {
                        sb.irCall(arrayOfSym, argsArrayType).apply {
                            typeArguments[0] = anyNullable
                            arguments[0] =
                                sb.irVararg(anyNullable, regularParams.map { sb.irGet(it) })
                        }
                    } else {
                        val emptyArrSym =
                            builtins
                                .findFunctions(
                                    CallableId(FqName("kotlin"), Name.identifier("emptyArray"))
                                )
                                .first()
                        sb.irCall(emptyArrSym, argsArrayType).apply {
                            typeArguments[0] = anyNullable
                        }
                    }

                decl.body = sb.irBlockBody {
                    +sb.irCall(mountFn.symbol).apply {
                        dispatchReceiver = sb.irGetObject(regSym)
                        arguments[1] = sb.irString(componentKey)
                        arguments[2] = sb.irGet(scopeParam)
                        arguments[3] = argsExpr
                        arguments[4] = hotBodyLambda
                    }
                }
                decl.patchDeclarationParents(file)
            }
            file.declarations.addAll(newDecls)
            literals.replace(file)
            for ((component, hotBody) in hotBodies) literals.annotate(file, component, hotBody)
        }
    }

    private fun isSyntheticGeneratedName(name: String): Boolean =
        name == "CrowImpl" ||
            name == "RoutesImpl" ||
            name.startsWith("ScreenImpl\$") ||
            name.startsWith("KeyedScopeImpl\$")

    private fun widenTopLevelVisibility(file: IrFile) {
        for (decl in file.declarations) {
            when (decl) {
                is IrClass -> {
                    if (decl.origin != IrDeclarationOrigin.DEFINED) continue
                    if (isSyntheticGeneratedName(decl.name.asString())) continue
                    if (
                        decl.visibility == DescriptorVisibilities.PRIVATE ||
                            decl.visibility == DescriptorVisibilities.INTERNAL
                    ) {
                        decl.visibility = DescriptorVisibilities.PUBLIC
                    }
                }
                is IrSimpleFunction -> {
                    if (decl.origin != IrDeclarationOrigin.DEFINED) continue
                    if (
                        decl.visibility == DescriptorVisibilities.PRIVATE ||
                            decl.visibility == DescriptorVisibilities.INTERNAL
                    ) {
                        decl.visibility = DescriptorVisibilities.PUBLIC
                    }
                }
                is IrProperty -> {
                    if (decl.origin != IrDeclarationOrigin.DEFINED) continue
                    if (
                        decl.visibility == DescriptorVisibilities.PRIVATE ||
                            decl.visibility == DescriptorVisibilities.INTERNAL
                    ) {
                        decl.visibility = DescriptorVisibilities.PUBLIC
                        decl.getter?.let {
                            if (
                                it.visibility == DescriptorVisibilities.PRIVATE ||
                                    it.visibility == DescriptorVisibilities.INTERNAL
                            ) {
                                it.visibility = DescriptorVisibilities.PUBLIC
                            }
                        }
                        decl.setter?.let {
                            if (
                                it.visibility == DescriptorVisibilities.PRIVATE ||
                                    it.visibility == DescriptorVisibilities.INTERNAL
                            ) {
                                it.visibility = DescriptorVisibilities.PUBLIC
                            }
                        }
                    }
                }
            }
        }
    }

    private fun canonicalTypeSignature(type: IrType): String {
        val simple = type as? IrSimpleType ?: return "Any"
        val base = simple.classFqName?.asString() ?: "Any"
        val args =
            if (simple.arguments.isEmpty()) {
                ""
            } else {
                simple.arguments.joinToString(",", prefix = "<", postfix = ">") { arg ->
                    when (arg) {
                        is IrStarProjection -> "*"
                        is IrTypeProjection -> canonicalTypeSignature(arg.type)
                    }
                }
            }
        val nullMark = if (simple.isMarkedNullable()) "?" else ""
        return "$base$args$nullMark"
    }

    private inner class StateHookTransformer(private val file: IrFile) :
        IrElementTransformerVoid() {
        private var uiDepth = 0
        private var pendingName: String? = null
        private val usedNames = ArrayList<HashMap<String, Int>>()
        private var currentFn: IrFunction? = null
        private var currentProperty: IrProperty? = null

        private val regSym = hotRegistryClass!!
        private val hotSignalFn =
            regSym.owner.functions.firstOrNull {
                it.name.asString() == "hotSignal" && !it.isInline
            }
        private val hotRetainFn =
            regSym.owner.functions.firstOrNull {
                it.name.asString() == "hotRetain" && !it.isInline
            }
        private val hotContextValueFn =
            regSym.owner.functions.firstOrNull {
                it.name.asString() == "hotContextValue"
            }

        override fun visitClass(declaration: IrClass): IrStatement {
            // Never rewrite inside compiler-generated DI classes.
            if (isSyntheticGeneratedName(declaration.name.asString())) return declaration
            return super.visitClass(declaration)
        }

        override fun visitFunction(declaration: IrFunction): IrStatement {
            val isUi = declaration.hasAnnotation(CrowNames.UiFqName)
            val prevFn = currentFn
            currentFn = declaration
            if (isUi) {
                uiDepth++
                usedNames.add(HashMap())
            }
            val savedName = pendingName
            pendingName = null
            try {
                return super.visitFunction(declaration)
            } finally {
                pendingName = savedName
                currentFn = prevFn
                if (isUi) {
                    usedNames.removeAt(usedNames.lastIndex)
                    uiDepth--
                }
            }
        }

        override fun visitProperty(declaration: IrProperty): IrStatement {
            val prevName = pendingName
            val prevProp = currentProperty
            pendingName = declaration.name.asString()
            currentProperty = declaration
            try {
                return super.visitProperty(declaration)
            } finally {
                pendingName = prevName
                currentProperty = prevProp
            }
        }

        override fun visitLocalDelegatedProperty(
            declaration: IrLocalDelegatedProperty
        ): IrStatement {
            val prev = pendingName
            pendingName = declaration.name.asString()
            try {
                return super.visitLocalDelegatedProperty(declaration)
            } finally {
                pendingName = prev
            }
        }

        override fun visitVariable(declaration: IrVariable): IrStatement {
            val raw = declaration.name.asString()
            val prev = pendingName
            if (!declaration.name.isSpecial && !raw.endsWith("\$delegate")) {
                pendingName = raw
            }
            try {
                return super.visitVariable(declaration)
            } finally {
                pendingName = prev
            }
        }

        override fun visitCall(expression: IrCall): IrExpression {
            val transformed = super.visitCall(expression) as? IrCall ?: return expression
            val fn = transformed.symbol.owner
            val parentFq = fn.parent.kotlinFqName.asString()

            // Rewrite signal(initial, ...) inside @Ui functions -> HotRegistry.hotSignal(...)
            if (
                uiDepth > 0 &&
                    hotSignalFn != null &&
                    parentFq == "crow.signals" &&
                    fn.name.asString() == "signal"
            ) {
                val initArg = transformed.arguments.getOrNull(0)
                val tType = transformed.typeArguments.firstOrNull()
                val enclosing = currentFn
                if (initArg != null && tType != null && enclosing != null) {
                    val key = allocateName("sig")
                    val eqArg = transformed.arguments.getOrNull(1)
                    val ownedWriteArg = transformed.arguments.getOrNull(2)
                    val laneArg = transformed.arguments.getOrNull(3)
                    return buildHotSignalCall(
                        enclosing = enclosing,
                        hotSignalFn = hotSignalFn,
                        typeArg = tType,
                        key = key,
                        initExpr = initArg,
                        eqArg = eqArg,
                        ownedWriteArg = ownedWriteArg,
                        laneArg = laneArg,
                        resultType = transformed.type,
                        start = transformed.startOffset,
                        end = transformed.endOffset,
                    )
                }
            }

            // Rewrite top-level contextOf(default) -> HotRegistry.hotContextValue(fqn, default)
            // Works directly inside <clinit> backingField initializers as well as inside functions!
            if (
                uiDepth == 0 &&
                    hotContextValueFn != null &&
                    parentFq == "crow.signals" &&
                    fn.name.asString() == "contextOf"
            ) {
                val initArg = transformed.arguments.firstOrNull()
                val tType = transformed.typeArguments.firstOrNull()
                if (initArg != null && tType != null) {
                    val pkg = file.packageFqName.asString()
                    val prop = pendingName ?: "ctx"
                    val fqn = if (pkg.isEmpty()) prop else "$pkg.$prop"
                    val scopeOwnerSym =
                        currentFn?.symbol ?: currentProperty?.backingField?.symbol ?: file.symbol
                    val b = DeclarationIrBuilder(context, scopeOwnerSym)
                    return b.irCall(hotContextValueFn.symbol, transformed.type).apply {
                        dispatchReceiver = b.irGetObject(regSym)
                        typeArguments[0] = tType
                        arguments[1] = b.irString(fqn)
                        arguments[2] = initArg
                    }
                }
            }

            return transformed
        }

        override fun visitConstructorCall(expression: IrConstructorCall): IrExpression {
            val transformed =
                super.visitConstructorCall(expression) as? IrConstructorCall ?: return expression
            if (uiDepth > 0 && hotRetainFn != null) {
                val fq = transformed.type.classFqName?.asString()
                if (fq in RETAINED_STATE_TYPES) {
                    val enclosing = currentFn
                    val clsSym = transformed.type.classOrNull
                    if (enclosing != null && clsSym != null) {
                        val key = allocateName(fq!!.substringAfterLast('.'))
                        return buildHotRetainCall(
                            enclosing = enclosing,
                            hotRetainFn = hotRetainFn,
                            typeArg = transformed.type,
                            clsSym = clsSym,
                            key = key,
                            ctorExpr = transformed,
                            resultType = transformed.type,
                            start = transformed.startOffset,
                            end = transformed.endOffset,
                        )
                    }
                }
            }
            return transformed
        }

        private fun allocateName(fallback: String): String {
            val map = usedNames.lastOrNull() ?: return pendingName ?: fallback
            val base = pendingName ?: fallback
            val n = (map[base] ?: 0) + 1
            map[base] = n
            return if (n == 1) base else "$base#$n"
        }

        private fun buildHotSignalCall(
            enclosing: IrFunction,
            hotSignalFn: IrSimpleFunction,
            typeArg: IrType,
            key: String,
            initExpr: IrExpression,
            eqArg: IrExpression?,
            ownedWriteArg: IrExpression?,
            laneArg: IrExpression?,
            resultType: IrType,
            start: Int,
            end: Int,
        ): IrExpression {
            val lambdaExpr = buildZeroArgLambda(enclosing, typeArg, initExpr, start, end)
            val b = DeclarationIrBuilder(context, enclosing.symbol)
            val rawCls = typeArg.classOrNull
            val kClassExpr: IrExpression =
                if (rawCls != null) {
                    val starType = rawCls.starProjectedType
                    IrClassReferenceImpl(
                        startOffset = start,
                        endOffset = end,
                        type = context.irBuiltIns.kClassClass.typeWith(starType),
                        symbol = rawCls,
                        classType = starType,
                    )
                } else {
                    b.irNull()
                }
            return b.irCall(hotSignalFn.symbol, resultType).apply {
                dispatchReceiver = b.irGetObject(regSym)
                typeArguments[0] = typeArg
                arguments[1] = b.irString(key)
                arguments[2] = kClassExpr
                arguments[3] = b.irBoolean(typeArg.isMarkedNullable())
                arguments[4] = b.irString(canonicalTypeSignature(typeArg))
                if (eqArg != null) arguments[5] = eqArg
                if (ownedWriteArg != null) arguments[6] = ownedWriteArg
                if (laneArg != null) arguments[7] = laneArg
                arguments[8] = lambdaExpr
            }
        }

        private fun buildHotRetainCall(
            enclosing: IrFunction,
            hotRetainFn: IrSimpleFunction,
            typeArg: IrType,
            clsSym: org.jetbrains.kotlin.ir.symbols.IrClassSymbol,
            key: String,
            ctorExpr: IrExpression,
            resultType: IrType,
            start: Int,
            end: Int,
        ): IrExpression {
            val lambdaExpr = buildZeroArgLambda(enclosing, typeArg, ctorExpr, start, end)
            val b = DeclarationIrBuilder(context, enclosing.symbol)
            val starType = clsSym.starProjectedType
            val kClassExpr =
                IrClassReferenceImpl(
                    startOffset = start,
                    endOffset = end,
                    type = context.irBuiltIns.kClassClass.typeWith(starType),
                    symbol = clsSym,
                    classType = starType,
                )
            return b.irCall(hotRetainFn.symbol, resultType).apply {
                dispatchReceiver = b.irGetObject(regSym)
                typeArguments[0] = typeArg
                arguments[1] = b.irString(key)
                arguments[2] = kClassExpr
                arguments[3] = lambdaExpr
            }
        }

        private fun buildZeroArgLambda(
            enclosing: IrFunction,
            returnTypeArg: IrType,
            bodyExpr: IrExpression,
            start: Int,
            end: Int,
        ): IrExpression {
            val lambdaFn =
                context.irFactory
                    .buildFun {
                        name = Name.special("<anonymous>")
                        returnType = returnTypeArg
                        visibility = DescriptorVisibilities.LOCAL
                        origin = IrDeclarationOrigin.LOCAL_FUNCTION_FOR_LAMBDA
                    }
                    .apply {
                        parent = enclosing
                        val lb = DeclarationIrBuilder(context, symbol)
                        body = lb.irBlockBody {
                            +lb.irReturn(bodyExpr)
                        }
                        patchDeclarationParents(this)
                    }
            val fnType = context.irBuiltIns.functionN(0).typeWith(returnTypeArg)
            return IrFunctionExpressionImpl(start, end, fnType, lambdaFn, IrStatementOrigin.LAMBDA)
        }
    }

    private companion object {
        val RETAINED_STATE_TYPES: Set<String> =
            setOf(
                "crow.runtime.TextState",
                "crow.runtime.BackStack",
                "crow.ui.ScrollState",
                "crow.ui.LazyListState",
                "crow.ui.LazyGridState",
                "crow.ui.PagerState",
            )
    }
}
