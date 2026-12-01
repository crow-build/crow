package crow.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrLocalDelegatedProperty
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.util.packageFqName
import org.jetbrains.kotlin.ir.visitors.IrElementTransformerVoid
import org.jetbrains.kotlin.ir.visitors.transformChildrenVoid

/**
 * Injects deterministic, collision-free, branch-stable keys into every `crow.runtime.saved(...)`
 * call that omits an explicit `key` argument (RFC §14.2).
 *
 * Key format:
 * - Class property (`var query by saved("")`): `"<classFqName>.<propertyName>"`
 * - Local variable or delegated local (`var query by saved("")`): `"<enclosingFqName>#<varName>"`
 * - Anonymous expression (`return saved(0)`): `"<enclosingFqName>#<ordinal>"`
 *
 * If the same base key appears more than once within one enclosing declaration (for example two
 * `if`/`else` branches each declaring `var x by saved(0)`), subsequent occurrences receive `#2`,
 * `#3`, etc. Because keys are anchored to declaration names rather than positional slot indices,
 * toggling conditional branches or adding sibling state never shifts unrelated saved values.
 */
internal class SavedKeyLowering(private val context: IrPluginContext) {

    fun lower(moduleFragment: IrModuleFragment) {
        moduleFragment.transformChildrenVoid(Transformer())
    }

    private inner class Transformer : IrElementTransformerVoid() {
        private val scopeStack = ArrayList<String>()
        private val usedKeysStack = ArrayList<HashMap<String, Int>>()
        private var pendingHint: String? = null
        private var currentFilePrefix: String = ""

        override fun visitFile(declaration: IrFile): IrFile {
            val pkg = declaration.packageFqName.asString()
            currentFilePrefix =
                if (pkg.isEmpty()) declaration.fileEntry.name.substringAfterLast('/') else pkg
            usedKeysStack.add(HashMap())
            try {
                return super.visitFile(declaration)
            } finally {
                usedKeysStack.removeAt(usedKeysStack.lastIndex)
            }
        }

        override fun visitClass(declaration: IrClass): IrStatement {
            val name = declaration.name.takeUnless { it.isSpecial }?.asString() ?: "Anon"
            scopeStack.add(name)
            usedKeysStack.add(HashMap())
            try {
                return super.visitClass(declaration)
            } finally {
                usedKeysStack.removeAt(usedKeysStack.lastIndex)
                scopeStack.removeAt(scopeStack.lastIndex)
            }
        }

        override fun visitFunction(declaration: IrFunction): IrStatement {
            val isNamed = declaration is IrSimpleFunction && !declaration.name.isSpecial
            if (isNamed) {
                scopeStack.add(declaration.name.asString())
                usedKeysStack.add(HashMap())
            }
            val savedHint = pendingHint
            pendingHint = null
            try {
                return super.visitFunction(declaration)
            } finally {
                pendingHint = savedHint
                if (isNamed) {
                    usedKeysStack.removeAt(usedKeysStack.lastIndex)
                    scopeStack.removeAt(scopeStack.lastIndex)
                }
            }
        }

        override fun visitProperty(declaration: IrProperty): IrStatement {
            val prevHint = pendingHint
            pendingHint = declaration.name.asString()
            try {
                return super.visitProperty(declaration)
            } finally {
                pendingHint = prevHint
            }
        }

        override fun visitLocalDelegatedProperty(
            declaration: IrLocalDelegatedProperty
        ): IrStatement {
            val prevHint = pendingHint
            pendingHint = declaration.name.asString()
            try {
                return super.visitLocalDelegatedProperty(declaration)
            } finally {
                pendingHint = prevHint
            }
        }

        override fun visitVariable(declaration: IrVariable): IrStatement {
            val rawName = declaration.name.asString()
            // Preserve the enclosing IrLocalDelegatedProperty name for synthetic `<name>$delegate`
            // vars.
            val useOwnName = !declaration.name.isSpecial && !rawName.endsWith("\$delegate")
            val prevHint = pendingHint
            if (useOwnName) pendingHint = rawName
            try {
                return super.visitVariable(declaration)
            } finally {
                pendingHint = prevHint
            }
        }

        @OptIn(UnsafeDuringIrConstructionAPI::class)
        override fun visitCall(expression: IrCall): IrExpression {
            val fn = expression.symbol.owner
            if (isSavedRuntimeCall(fn)) {
                val keyParam = fn.parameters.firstOrNull { it.name.asString() == "key" }
                if (keyParam != null && expression.arguments[keyParam.indexInParameters] == null) {
                    val key = allocateKey()
                    expression.arguments[keyParam.indexInParameters] =
                        IrConstImpl.string(
                            expression.startOffset,
                            expression.endOffset,
                            context.irBuiltIns.stringType,
                            key,
                        )
                }
            }
            return super.visitCall(expression)
        }

        private fun isSavedRuntimeCall(fn: IrFunction): Boolean {
            if (fn.name.asString() != "saved") return false
            return fn.parent.kotlinFqName == CrowNames.RUNTIME
        }

        private fun allocateKey(): String {
            val prefix =
                if (scopeStack.isEmpty()) {
                    currentFilePrefix
                } else {
                    "$currentFilePrefix.${scopeStack.joinToString(".")}"
                }
            val hint = pendingHint
            val used = usedKeysStack.lastOrNull() ?: HashMap()
            val base =
                if (hint != null) {
                    "$prefix#$hint"
                } else {
                    val anonOrdinal = (used["__anon__"] ?: 0) + 1
                    used["__anon__"] = anonOrdinal
                    "$prefix#$anonOrdinal"
                }
            val seen = (used[base] ?: 0) + 1
            used[base] = seen
            return if (seen == 1) base else "$base#$seen"
        }
    }
}
