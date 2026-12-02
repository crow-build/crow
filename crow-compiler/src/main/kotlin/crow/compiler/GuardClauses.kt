package crow.compiler

import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.expressions.IrBlock
import org.jetbrains.kotlin.ir.expressions.IrBlockBody
import org.jetbrains.kotlin.ir.expressions.IrContainerExpression
import org.jetbrains.kotlin.ir.expressions.IrElseBranch
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetObjectValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrStatementOrigin
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.expressions.impl.IrBlockImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrElseBranchImpl
import org.jetbrains.kotlin.ir.symbols.IrReturnTargetSymbol
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.util.deepCopyWithSymbols
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/**
 * Turns guard clauses in UI code into plain branches, before reactive branches move into lambdas.
 *
 * ```
 * if (!signedIn.value) { SignIn(); return }      if (!signedIn.value) SignIn()
 * Content()                                 →    else Content()
 * ```
 *
 * The rewrite keeps Kotlin's meaning: the statements after a `when` that may return run only on the
 * paths that don't return, so they move into those branches (and into an added `else`). It matters
 * because a reactive branch's body becomes a lambda that mounts into its own region: a `return`
 * left in it would return from that lambda (bytecode the verifier rejects), and the rest of the
 * body, built once at mount, would never follow the condition.
 *
 * A `return` that isn't the last thing on its path (inside a loop, say) stays; the lowering reports
 * it (CR1004) if it lands in a reactive branch.
 */
internal class GuardClauses(private val unitType: IrType, private val booleanType: IrType) {

    /** Rewrites [fn]'s body in place; a no-op unless [fn] returns `Unit`. */
    fun rewrite(fn: IrFunction) {
        if (!fn.returnType.isUnit()) return
        val body = fn.body as? IrBlockBody ?: return
        rewriteList(body.statements, fn.symbol, fn)
    }

    private fun rewriteList(
        list: MutableList<IrStatement>,
        target: IrReturnTargetSymbol,
        parent: IrDeclarationParent,
    ) {
        for (i in list.indices) {
            val statement = unwrap(list[i], target)
            val w = whenOf(statement) ?: continue
            if (!returnsTo(w, target)) continue
            // A Unit lambda's last expression is `return <when>`: the when is the statement.
            list[i] = statement
            val restView = list.subList(i + 1, list.size)
            val rest = ArrayList(restView)
            restView.clear()
            var restUsed = false
            for (b in w.branches) {
                b.result =
                    if (endsWithReturn(b.result, target)) stripTail(b.result, target)
                    else if (rest.isEmpty()) b.result
                    else {
                        val moved = if (restUsed) rest.map { copy(it, parent) } else rest
                        restUsed = true
                        block(listOf(b.result) + moved)
                    }
            }
            w.type = unitType
            if (rest.isNotEmpty() && w.branches.lastOrNull() !is IrElseBranch) {
                val moved = if (restUsed) rest.map { copy(it, parent) } else rest
                w.branches +=
                    IrElseBranchImpl(
                        w.startOffset,
                        w.endOffset,
                        IrConstImpl.boolean(w.startOffset, w.endOffset, booleanType, true),
                        block(moved),
                    )
            }
            for (b in w.branches) {
                val container = b.result as? IrContainerExpression ?: block(listOf(b.result))
                b.result = container
                rewriteList(container.statements, target, parent)
            }
            return
        }
    }

    /** `return when { ... }` and `when { ... }` coerced to Unit are the `when` itself. */
    private fun unwrap(statement: IrStatement, target: IrReturnTargetSymbol): IrStatement =
        when {
            statement is IrReturn &&
                statement.returnTargetSymbol == target &&
                whenOf(statement.value) != null -> statement.value
            statement is IrTypeOperatorCall &&
                statement.operator == IrTypeOperator.IMPLICIT_COERCION_TO_UNIT &&
                whenOf(statement.argument) != null -> statement.argument
            else -> statement
        }

    /** The `when` a statement is: an `if`/`when`, or `when (subject)`'s `{ val tmp; when }`. */
    private fun whenOf(statement: IrStatement): IrWhen? =
        when {
            statement is IrWhen -> statement
            statement is IrBlock && statement.origin == IrStatementOrigin.WHEN ->
                statement.statements.lastOrNull() as? IrWhen
            else -> null
        }

    private fun returnsTo(root: IrElement, target: IrReturnTargetSymbol): Boolean {
        var found = false
        root.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (!found) element.acceptChildrenVoid(this)
                }

                override fun visitReturn(expression: IrReturn) {
                    if (expression.returnTargetSymbol == target) found = true
                    else super.visitReturn(expression)
                }
            }
        )
        return found
    }

    /** Whether every path through [e] ends by returning to [target]. */
    private fun endsWithReturn(e: IrStatement, target: IrReturnTargetSymbol): Boolean =
        when (e) {
            is IrReturn -> e.returnTargetSymbol == target
            is IrContainerExpression ->
                e.statements.lastOrNull()?.let { endsWithReturn(it, target) } == true
            is IrWhen ->
                e.branches.lastOrNull() is IrElseBranch &&
                    e.branches.all { endsWithReturn(it.result, target) }
            else -> false
        }

    /** [e] with its trailing returns to [target] removed (their values kept for side effects). */
    private fun stripTail(e: IrExpression, target: IrReturnTargetSymbol): IrExpression =
        when (e) {
            is IrReturn ->
                if (e.value is IrGetObjectValue && e.value.type.isUnit()) block(emptyList())
                else e.value
            is IrContainerExpression -> {
                // endsWithReturn checked that the last statement is a return, block or when: all
                // expressions.
                val last = e.statements.lastIndex
                e.statements[last] = stripTail(e.statements[last] as IrExpression, target)
                e.type = unitType
                e
            }
            is IrWhen -> {
                for (b in e.branches) b.result = stripTail(b.result, target)
                e.type = unitType
                e
            }
            else -> e
        }

    private fun block(statements: List<IrStatement>): IrBlock {
        val first = statements.firstOrNull()
        val start = first?.startOffset ?: -1
        val end = statements.lastOrNull()?.endOffset ?: -1
        return IrBlockImpl(start, end, unitType, null, statements)
    }

    private fun copy(statement: IrStatement, parent: IrDeclarationParent): IrStatement =
        statement.deepCopyWithSymbols(parent)
}
