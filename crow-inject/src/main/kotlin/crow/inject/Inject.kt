package crow.inject

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Resource
import crow.signals.currentOwner

/**
 * A lifetime scope in Crow's dependency injection hierarchy (`docs/proposal/INJECT.md`).
 *
 * Crow's built-in scopes are [App] (the process), [Host] (one window), [Flow] (a nested navigator),
 * [Screen] (one back-stack entry), and [Subtree] (an [Overrides] boundary). Apps declare additional
 * reactive scopes with `@KeyedScope(parent = ...)`.
 */
public open class Scope(public val name: String, public val parent: Scope?) {
    override fun toString(): String = name
}

/** Process-wide root lifetime scope (created in `Application.onCreate` or `main`). */
public object App : Scope("App", null)

/** Window / activity host lifetime scope, nested under [App]. */
public object Host : Scope("Host", App)

/** Nested navigator / feature flow lifetime scope, nested under [Host]. */
public object Flow : Scope("Flow", Host)

/**
 * Back-stack entry lifetime scope, nested under [Host], with the entry's route bound automatically.
 */
public object Screen : Scope("Screen", Host)

/** UI subtree lifetime scope introduced by [Overrides], nested under [Screen]. */
public object Subtree : Scope("Subtree", Screen)

/**
 * An asynchronous dependency: a [Resource] owned by the enclosing [CrowGraph]'s owner.
 *
 * UI reads `.value` under a `Loading` boundary (with failures routed to `Errored`), and non-UI code
 * suspends with `.await()`. Construct inside `@Provides` functions via [async].
 */
public typealias Async<T> = Resource<T>

/**
 * Type-checked binding replacements passed to `createGraph<G>(...) { ... }` (for tests and
 * previews) or [Overrides] (for UI subtrees).
 *
 * The Crow compiler plugin lowers `replace<T>(value)` and `replaceQualified<T, Q>(value)` calls
 * into [replaceByKey] with the full canonical type key (preserving generic arguments and
 * nullability).
 */
public class Replacements {
    internal val typedValues = HashMap<String, Any?>()

    /** Replaces the unqualified binding of [T] with [value] (type-checked at compile time). */
    public inline fun <reified T> replace(value: T) {
        replaceByKey(typeKeyFallback<T>(), value)
    }

    /** Replaces the binding of [T] qualified by [Q] with [value]. */
    public inline fun <reified T, reified Q : Annotation> replaceQualified(value: T) {
        replaceByKey(qualifiedTypeKeyFallback<T, Q>(), value)
    }

    /**
     * Replaces the binding identified by canonical [key] (called by compiler-lowered `replace`
     * calls).
     */
    public fun replaceByKey(key: String, value: Any?) {
        typedValues[key] = value
    }

    /** Returns `true` if a typed replacement was registered for canonical [key]. */
    public fun containsTypedKey(key: String): Boolean = typedValues.containsKey(key)

    /** Returns `true` if any typed replacement was registered. */
    public fun hasTypedReplacements(): Boolean = typedValues.isNotEmpty()

    /** Returns the typed replacement registered for canonical [key]. */
    public fun getTyped(key: String): Any? = typedValues[key]
}

/**
 * Replaces bindings for [content] and any screens or keyed scopes mounted beneath it.
 *
 * Only bindings created below this boundary (unscoped bindings or bindings scoped strictly below
 * the current [CrowGraph.scope]) may be replaced here; overriding an ancestor-scoped binding fails
 * at compile time (`CR2006`) and at runtime with [IllegalArgumentException]. To replace
 * `App`-scoped singletons in tests or previews, pass replacements to `createGraph<G>(...) { ... }`.
 */
@Ui
public fun Overrides(@Once replace: Replacements.() -> Unit, content: @Ui () -> Unit) {
    val parent =
        LocalCrowGraph.current
            ?: throw IllegalStateException(
                "No graph above these overrides: wrap the UI in InjectHost(graph)"
            )
    val holder = Replacements().apply(replace)
    for (key in holder.typedValues.keys) {
        require(parent.canOverrideInSubtree(key)) {
            "Can't override $key here: it lives in an ancestor scope made before this subtree; replace it when creating the graph"
        }
    }
    val owner =
        currentOwner() ?: throw IllegalStateException("Overrides requires an active UI owner")
    val overrideGraph = OverrideCrowGraph(parent, holder.typedValues, owner)
    LocalCrowGraph(overrideGraph) { content() }
}
