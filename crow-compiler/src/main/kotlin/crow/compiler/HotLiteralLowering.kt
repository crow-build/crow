package crow.compiler

import java.io.File
import java.security.MessageDigest
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.UNDEFINED_OFFSET
import org.jetbrains.kotlin.ir.builders.irString
import org.jetbrains.kotlin.ir.builders.irVararg
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrBranch
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrLoop
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrAnnotationImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrCallImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrGetObjectValueImpl
import org.jetbrains.kotlin.ir.expressions.impl.fromSymbolOwner
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.defaultType
import org.jetbrains.kotlin.ir.types.isBoolean
import org.jetbrains.kotlin.ir.types.isChar
import org.jetbrains.kotlin.ir.types.isDouble
import org.jetbrains.kotlin.ir.types.isFloat
import org.jetbrains.kotlin.ir.types.isInt
import org.jetbrains.kotlin.ir.types.isLong
import org.jetbrains.kotlin.ir.types.isString
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.util.primaryConstructor
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/**
 * Dev mode only (`hotReload=true`): makes the literals in a hot component's body replaceable while
 * the app runs, so an edit that only changes literals needs no compile (`HotLiterals`).
 *
 * Two phases, because `UiScopeLowering` decides what is static, fused or inlined by looking for
 * constants, and because it moves code out of the function it came from:
 * 1. [collect], before it, notes every literal of a component by source offset.
 * 2. [replace], after it, turns each constant still carrying one of those offsets into a
 *    `HotLiterals` call wherever it ended up. So dev code is lowered exactly like release code.
 *
 * Does nothing when the app's `crow-runtime` predates `HotLiterals`.
 */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal class HotLiteralLowering(private val context: IrPluginContext) {
    /** A literal in the source: what it is and its number among its component's literals. */
    private class Literal(val offset: Int, val kind: Kind, val value: Any, val ordinal: Int) {
        /** The component it belongs to; unset until its function turns out to be reloadable. */
        var component: String? = null

        /** Whether code still reads it after lowering; if not, replacing it would do nothing. */
        var read: Boolean = false
    }

    private enum class Kind(val code: Char, val function: String) {
        INT('i', "int"),
        LONG('l', "long"),
        FLOAT('f', "float"),
        DOUBLE('d', "double"),
        BOOLEAN('b', "boolean"),
        CHAR('c', "char"),
        STRING('s', "string"),
    }

    private val builtins = context.finderForBuiltins()
    private val literalsClass =
        builtins.findClass(ClassId(CrowNames.RUNTIME, Name.identifier("HotLiterals")))
    private val tableClass =
        builtins.findClass(ClassId(CrowNames.RUNTIME, Name.identifier("HotLiteralTable")))
    private val readers =
        literalsClass?.owner?.functions?.associateBy { it.name.asString() }.orEmpty()

    /** Each file's literals by component function (its start offset). */
    private val byFunction = HashMap<IrFile, HashMap<Int, List<Literal>>>()

    /** SHA-256 of each file's text, as `HotLiteralTable.source`. */
    private val sourceHashes = HashMap<IrFile, String>()

    fun collect(file: IrFile) {
        if (literalsClass == null || tableClass == null) return
        // Without the text (sources given in memory) nothing could be compared with it later.
        val text = runCatching { File(file.fileEntry.name).readText() }.getOrNull() ?: return
        sourceHashes[file] =
            MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).toHexString()
        val functions = HashMap<Int, List<Literal>>()
        for (decl in file.declarations) {
            if (decl !is IrSimpleFunction || decl.startOffset < 0) continue
            // Only the body: a default argument runs in the caller, which wouldn't remount.
            val body = decl.body ?: continue
            val found = LinkedHashMap<Int, Pair<Kind, Any>>()
            body.acceptChildrenVoid(
                object : IrVisitorVoid() {
                    private var inShader = false

                    override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                    // The compiler checks shader source and the uniform names set for it (CR4001 to
                    // CR4005); on the device a mistake in them would crash the frame that draws it.
                    override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
                        val outer = inShader
                        if (expression.symbol.owner.kotlinFqName.asString() in SHADER_CALLS) {
                            inShader = true
                        }
                        expression.acceptChildrenVoid(this)
                        inShader = outer
                    }

                    // `while (true)` and `else ->`: the compiler reads those constants for control
                    // flow (what runs after the loop, whether the branches cover everything).
                    override fun visitLoop(loop: IrLoop) {
                        if (loop.condition !is IrConst) loop.condition.accept(this, null)
                        loop.body?.accept(this, null)
                    }

                    override fun visitBranch(branch: IrBranch) {
                        if (branch.condition !is IrConst) branch.condition.accept(this, null)
                        branch.result.accept(this, null)
                    }

                    override fun visitWhen(expression: IrWhen) {
                        val own = markerOf(expression)
                        for (branch in expression.branches) {
                            if (branch !== own) branch.accept(this, null)
                            else if (branch.condition !is IrConst) branch.condition.accept(this, null)
                        }
                    }

                    override fun visitConst(expression: IrConst) {
                        val kind = kindOf(expression) ?: return
                        val value = expression.value ?: return
                        if (value is String && (inShader || SHADER_MAIN in value)) return
                        if (expression.startOffset >= 0) {
                            found[expression.startOffset] = kind to value
                        }
                    }
                }
            )
            functions[decl.startOffset] =
                found.entries
                    .sortedBy { it.key }
                    .mapIndexed { i, (offset, literal) ->
                        Literal(offset, literal.first, literal.second, i)
                    }
        }
        byFunction[file] = functions
    }

    /** [function] of [file] became the reloadable component [key]: its literals are replaceable. */
    fun claim(file: IrFile, function: IrSimpleFunction, key: String) {
        byFunction[file]?.get(function.startOffset)?.forEach { it.component = key }
    }

    /** Rewrites the claimed literals of [file]. */
    fun replace(file: IrFile) {
        val literals =
            byFunction[file]
                ?.values
                ?.flatten()
                ?.filter { it.component != null }
                ?.associateBy { it.offset }
                .orEmpty()
        if (literals.isEmpty()) return
        val holder = literalsClass ?: return
        file.transformChildrenVoid(
            object : IrElementTransformerVoid() {
                // The constants [collect] leaves out can share their offset with a literal.
                override fun visitBranch(branch: IrBranch): IrBranch {
                    if (branch.condition !is IrConst) {
                        branch.condition = branch.condition.transform(this, null)
                    }
                    branch.result = branch.result.transform(this, null)
                    return branch
                }

                override fun visitWhen(expression: IrWhen): IrExpression {
                    val own = markerOf(expression)
                    for (branch in expression.branches) {
                        if (branch !== own) visitBranch(branch)
                        else if (branch.condition !is IrConst) {
                            branch.condition = branch.condition.transform(this, null)
                        }
                    }
                    return expression
                }

                override fun visitConst(expression: IrConst): IrExpression {
                    val literal = literals[expression.startOffset] ?: return expression
                    if (literal.kind != kindOf(expression) || literal.value != expression.value) {
                        return expression
                    }
                    val reader = readers[literal.kind.function] ?: return expression
                    literal.read = true
                    val s = expression.startOffset
                    val e = expression.endOffset
                    return IrCallImpl.fromSymbolOwner(s, e, expression.type, reader.symbol).apply {
                        dispatchReceiver = IrGetObjectValueImpl(s, e, holder.defaultType, holder)
                        arguments[1] =
                            IrConstImpl.string(s, e, context.irBuiltIns.stringType, literal.component!!)
                        arguments[2] =
                            IrConstImpl.int(s, e, context.irBuiltIns.intType, literal.ordinal)
                        arguments[3] = expression
                    }
                }
            }
        )
    }

    /** Annotates [hotBody], made from [function], with where its replaceable literals are. */
    fun annotate(file: IrFile, function: IrSimpleFunction, hotBody: IrSimpleFunction) {
        val table = tableClass?.owner ?: return
        val constructor = table.primaryConstructor ?: return
        val source = sourceHashes[file] ?: return
        val literals = byFunction[file]?.get(function.startOffset).orEmpty().filter { it.read }
        if (literals.isEmpty()) return
        val b = DeclarationIrBuilder(context, hotBody.symbol)
        hotBody.annotations +=
            IrAnnotationImpl.fromSymbolOwner(
                    UNDEFINED_OFFSET,
                    UNDEFINED_OFFSET,
                    table.symbol.defaultType,
                    constructor.symbol,
                )
                .apply {
                    arguments[0] = b.irString(source)
                    arguments[1] =
                        b.irVararg(
                            context.irBuiltIns.stringType,
                            literals.map { b.irString(entryOf(it)) },
                        )
                }
    }

    /** One `HotLiteralTable` entry; the ordinal is explicit since unread literals are left out. */
    private fun entryOf(literal: Literal): String {
        val value =
            when (val v = literal.value) {
                is String -> "${v.length}:${v.hashCode()}"
                is Char -> v.code.toString()
                else -> v.toString()
            }
        return "${literal.ordinal}:${literal.offset}:${literal.kind.code}:$value"
    }

    /**
     * The branch of [expression] whose result the compiler added itself: `a && b` is `when { a -> b;
     * else -> false }` and `a || b` is `when { a -> true; else -> b }`, and the backend insists on
     * those two constants.
     */
    private fun markerOf(expression: IrWhen): IrBranch? =
        when (expression.origin) {
            IrStatementOrigin.ANDAND -> expression.branches.lastOrNull()
            IrStatementOrigin.OROR -> expression.branches.firstOrNull()
            else -> null
        }

    /** What kind of replaceable literal [const] is; `null` for the rest (null, Byte, unsigned). */
    private fun kindOf(const: IrConst): Kind? {
        val type = const.type
        return when {
            type.isInt() -> Kind.INT
            type.isLong() -> Kind.LONG
            type.isFloat() -> Kind.FLOAT
            type.isDouble() -> Kind.DOUBLE
            type.isBoolean() -> Kind.BOOLEAN
            type.isChar() -> Kind.CHAR
            type.isString() -> Kind.STRING
            else -> null
        }
    }

    private companion object {
        val SHADER_CALLS = setOf("crow.ui.ShaderBrush.<init>", "crow.ui.contentShader")

        /** Marks shader source kept in a local before it's passed on. */
        const val SHADER_MAIN = " main("
    }
}
