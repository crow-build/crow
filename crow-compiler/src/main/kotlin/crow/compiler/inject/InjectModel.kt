package crow.compiler.inject

import java.util.concurrent.ConcurrentHashMap
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/** Canonical FqNames, ClassIds, and CallableIds for `crow-inject` compiler analysis and codegen. */
internal object InjectIds {
    val INJECT_PKG: FqName = FqName("crow.inject")
    val HINTS_PKG: FqName = FqName("crow.inject.hints")
    val SIGNALS_PKG: FqName = FqName("crow.signals")
    val RUNTIME_PKG: FqName = FqName("crow.runtime")

    // Annotations
    val AppGraph: ClassId = ClassId(INJECT_PKG, Name.identifier("AppGraph"))
    val Inject: ClassId = ClassId(INJECT_PKG, Name.identifier("Inject"))
    val JavaxInject: ClassId = ClassId(FqName("javax.inject"), Name.identifier("Inject"))
    val JakartaInject: ClassId = ClassId(FqName("jakarta.inject"), Name.identifier("Inject"))
    val Scoped: ClassId = ClassId(INJECT_PKG, Name.identifier("Scoped"))
    val Provides: ClassId = ClassId(INJECT_PKG, Name.identifier("Provides"))
    val ContributesBinding: ClassId = ClassId(INJECT_PKG, Name.identifier("ContributesBinding"))
    val Qualifier: ClassId = ClassId(INJECT_PKG, Name.identifier("Qualifier"))
    val JavaxQualifier: ClassId = ClassId(FqName("javax.inject"), Name.identifier("Qualifier"))
    val JakartaQualifier: ClassId = ClassId(FqName("jakarta.inject"), Name.identifier("Qualifier"))
    val KeyedScope: ClassId = ClassId(INJECT_PKG, Name.identifier("KeyedScope"))
    val ScopeKey: ClassId = ClassId(INJECT_PKG, Name.identifier("ScopeKey"))
    val InScope: ClassId = ClassId(INJECT_PKG, Name.identifier("InScope"))
    val Ui: ClassId = ClassId(RUNTIME_PKG, Name.identifier("Ui"))
    /** File-route pages (`crow-router`): they get a `Screen` graph under `InjectHost`. */
    val Page: ClassId = ClassId(FqName("crow.router"), Name.identifier("Page"))
    /** The marker file-route route types implement (`crow-router`). */
    const val ROUTE_TYPE_KEY: String = "crow.router.Route"

    val AllInjectAnnotations: Set<ClassId> = setOf(Inject, JavaxInject, JakartaInject)
    val AllQualifierMetaAnnotations: Set<ClassId> =
        setOf(Qualifier, JavaxQualifier, JakartaQualifier)

    // Built-in scopes
    val Scope: ClassId = ClassId(INJECT_PKG, Name.identifier("Scope"))
    val Unscoped: ClassId = ClassId(INJECT_PKG, Name.identifier("Unscoped"))
    val App: ClassId = ClassId(INJECT_PKG, Name.identifier("App"))
    val Host: ClassId = ClassId(INJECT_PKG, Name.identifier("Host"))
    val Flow: ClassId = ClassId(INJECT_PKG, Name.identifier("Flow"))
    val Screen: ClassId = ClassId(INJECT_PKG, Name.identifier("Screen"))
    val Subtree: ClassId = ClassId(INJECT_PKG, Name.identifier("Subtree"))

    val BuiltInScopeParents: Map<ClassId, ClassId?> =
        mapOf(
            App to null,
            Host to App,
            Flow to Host,
            Screen to Host,
            Subtree to Screen,
        )

    // Runtime types
    val CrowGraph: ClassId = ClassId(INJECT_PKG, Name.identifier("CrowGraph"))
    val RouteScreenRegistry: ClassId = ClassId(INJECT_PKG, Name.identifier("RouteScreenRegistry"))
    val Replacements: ClassId = ClassId(INJECT_PKG, Name.identifier("Replacements"))
    val InjectLock: ClassId = ClassId(INJECT_PKG, Name.identifier("InjectLock"))
    val UninitializedSlot: ClassId = ClassId(INJECT_PKG, Name.identifier("UninitializedSlot"))
    val StateHolder: ClassId = ClassId(INJECT_PKG, Name.identifier("StateHolder"))
    val Owner: ClassId = ClassId(SIGNALS_PKG, Name.identifier("Owner"))
    val UiScope: ClassId = ClassId(RUNTIME_PKG, Name.identifier("UiScope"))
    val Lazy: ClassId = ClassId(FqName("kotlin"), Name.identifier("Lazy"))

    // Runtime functions
    val createGraph: CallableId = CallableId(INJECT_PKG, Name.identifier("createGraph"))
    val inject: CallableId = CallableId(INJECT_PKG, Name.identifier("inject"))
    val injectQualified: CallableId = CallableId(INJECT_PKG, Name.identifier("injectQualified"))
    val injectByKey: CallableId = CallableId(INJECT_PKG, Name.identifier("injectByKey"))
    val Overrides: CallableId = CallableId(INJECT_PKG, Name.identifier("Overrides"))
    val createDetachedGraphOwner: CallableId =
        CallableId(INJECT_PKG, Name.identifier("createDetachedGraphOwner"))
    val checkGraphOpen: CallableId = CallableId(INJECT_PKG, Name.identifier("checkGraphOpen"))
    val initGraphSlot: CallableId = CallableId(INJECT_PKG, Name.identifier("initGraphSlot"))
    val closeSlots: CallableId = CallableId(INJECT_PKG, Name.identifier("closeSlots"))
    val mountInjectedScreen: CallableId =
        CallableId(INJECT_PKG, Name.identifier("mountInjectedScreen"))
    val obtainScreenGraph: CallableId = CallableId(INJECT_PKG, Name.identifier("obtainScreenGraph"))
    val screenRouteMismatch: CallableId =
        CallableId(INJECT_PKG, Name.identifier("screenRouteMismatch"))
    val screenRouteKey: CallableId = CallableId(INJECT_PKG, Name.identifier("screenRouteKey"))
    val resolveInEnclosingScreen: CallableId =
        CallableId(INJECT_PKG, Name.identifier("resolveInEnclosingScreen"))
    val invokeUi: CallableId = CallableId(RUNTIME_PKG, Name.identifier("invokeUi"))
    val kotlinLazy: CallableId = CallableId(FqName("kotlin"), Name.identifier("lazy"))

    val CROW_IMPL_NAME: Name = Name.identifier("CrowImpl")
    val HINT_TARGET_FN: Name = Name.identifier("target")
}

/**
 * Canonical key identifying a DI binding: fully-expanded type key plus optional qualifier FqName.
 *
 * The string format (`canonical`) is shared across FIR validation, IR codegen, and runtime
 * `CrowGraph.resolve(key)` / `Replacements.replaceByKey(key, value)`.
 */
internal data class BindingKey(
    val typeKey: String,
    val qualifierFqName: String? = null,
) {
    val canonical: String
        get() = if (qualifierFqName != null) "$typeKey@$qualifierFqName" else typeKey

    override fun toString(): String =
        if (qualifierFqName != null) "@${qualifierFqName.substringAfterLast('.')} $typeKey"
        else typeKey
}

/** Lossless encoding for cross-module hint class names in `crow.inject.hints`. */
internal object InjectHintNames {
    private const val CLASS_PREFIX = "C__"
    private const val FN_PREFIX = "F__"

    fun classHintName(classId: ClassId): Name {
        val pkg = encodeSegment(classId.packageFqName.asString())
        val rel = encodeSegment(classId.relativeClassName.asString())
        return Name.identifier("${CLASS_PREFIX}${pkg}__${rel}")
    }

    fun functionHintName(callableId: CallableId): Name {
        val pkg = encodeSegment(callableId.packageName.asString())
        val fn = encodeSegment(callableId.callableName.asString())
        return Name.identifier("${FN_PREFIX}${pkg}__${fn}")
    }

    fun isClassHint(name: Name): Boolean = name.asString().startsWith(CLASS_PREFIX)

    fun decodeFunctionHint(name: Name): CallableId? {
        val raw = name.asString()
        if (!raw.startsWith(FN_PREFIX)) return null
        val rest = raw.removePrefix(FN_PREFIX)
        val sep = rest.indexOf("__")
        if (sep < 0) return null
        val pkg = decodeSegment(rest.substring(0, sep))
        val fn = decodeSegment(rest.substring(sep + 2))
        if (fn.isEmpty()) return null
        return CallableId(if (pkg.isEmpty()) FqName.ROOT else FqName(pkg), Name.identifier(fn))
    }

    private fun encodeSegment(s: String): String {
        if (s.isEmpty()) return "0"
        val sb = StringBuilder(s.length)
        for (c in s) {
            when {
                c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' -> sb.append(c)
                c == '.' -> sb.append("_d")
                c == '_' -> sb.append("_u")
                else -> {
                    sb.append("_x")
                    sb.append(c.code.toString(16).padStart(4, '0'))
                }
            }
        }
        return sb.toString()
    }

    private fun decodeSegment(s: String): String {
        if (s == "0") return ""
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '_' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'd' -> {
                        sb.append('.')
                        i += 2
                    }
                    'u' -> {
                        sb.append('_')
                        i += 2
                    }
                    'x' -> {
                        if (i + 5 < s.length) {
                            val code = s.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) sb.append(code.toChar())
                            i += 6
                        } else {
                            sb.append(s[i++])
                        }
                    }
                    else -> sb.append(s[i++])
                }
            } else {
                sb.append(s[i++])
            }
        }
        return sb.toString()
    }
}

/**
 * Per-compilation handoff from FIR analysis to IR codegen.
 *
 * Only stores plain immutable `ClassId` / `CallableId` / canonical key strings so FIR and IR never
 * share mutable compiler symbols across phases.
 */
internal class InjectAnalysisCache {
    /** Cross-module and in-module contributed class IDs discovered for an `@AppGraph`. */
    val contributedClasses: MutableSet<ClassId> = ConcurrentHashMap.newKeySet()

    /**
     * Cross-module and in-module contributed top-level function IDs discovered for an `@AppGraph`.
     */
    val contributedFunctions: MutableSet<CallableId> = ConcurrentHashMap.newKeySet()

    /** Per `@AppGraph` input type keys collected from `createGraph<G>(*inputs)` calls. */
    val graphCallInputs: ConcurrentHashMap<ClassId, MutableSet<String>> = ConcurrentHashMap()

    fun recordGraphInputs(graphId: ClassId, inputTypeKeys: Collection<String>) {
        graphCallInputs
            .computeIfAbsent(graphId) { ConcurrentHashMap.newKeySet() }
            .addAll(inputTypeKeys)
    }
}

/** Returns whether [child] is equal to [ancestor] or descends from it in [scopeParents]. */
internal fun isScopeWithin(
    child: ClassId,
    ancestor: ClassId,
    scopeParents: Map<ClassId, ClassId?>,
): Boolean {
    var cur: ClassId? = child
    val seen = HashSet<ClassId>()
    while (cur != null && seen.add(cur)) {
        if (cur == ancestor) return true
        cur = scopeParents[cur]
    }
    return false
}
