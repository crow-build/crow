package crow.inject

import crow.runtime.BackStack
import crow.runtime.CurrentEntry
import crow.runtime.LocalEntryScope
import crow.runtime.LocalNavTransition
import crow.runtime.NavEntry
import crow.runtime.NavTransition
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.UiScope
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.runtime.navHost
import crow.runtime.retainedInEntry
import crow.runtime.savedKey
import crow.runtime.uiSwitch
import crow.signals.Context
import crow.signals.Owner
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.detachedRoot
import crow.signals.onCleanup
import crow.signals.resource
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.untrack
import kotlin.reflect.KClass
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope

/**
 * Base class for scoped UI state holders (Crow's ViewModel replacement; `docs/proposal/INJECT.md`).
 *
 * Attach `@Inject @Scoped(Screen::class)` (or `Flow`, `Host`, or a `@KeyedScope`) to a subclass.
 * Its lifetime matches its graph's: a `Screen` holder lives as long as its back-stack entry (kept
 * while the entry is dormant, unmounted below `keepAlive`, or in forward history), saved state
 * inside it is keyed structurally under the owning entry/scope, and [onCleared] runs in reverse
 * dependency order after the scope's UI has unmounted.
 */
public abstract class StateHolder : AutoCloseable {
    private var scopeOwner: Owner? = null
    private var closed = false

    /**
     * Coroutines that live as long as this holder: a stream, a debounce, polling
     * (`docs/proposal/OWNER-SCOPE.md`). Cancelled by [close], before [onCleared] runs.
     *
     * Not tied to the screen's UI, which is unmounted while the holder lives on (below `keepAlive`,
     * or in forward history). There is no error boundary above a holder, so an uncaught failure is
     * thrown out of `flush()` (a crash on Android, a failed JVM test); work that can fail
     * expectedly catches its errors and puts them in a signal the screen renders. Made on first
     * read; after [close] it is a cancelled scope that launches nothing. Read it on the graph
     * thread.
     */
    protected val holderScope: CoroutineScope
        get() {
            val owner =
                scopeOwner
                    ?: detachedRoot { dispose ->
                        // detachedRoot always runs its block inside the root owner it creates.
                        val root = checkNotNull(currentOwner())
                        if (closed) dispose()
                        root
                    }
                        .also { scopeOwner = it }
            return owner.coroutineScope
        }

    /** Called once when the owning scope closes, after its UI has been disposed. */
    protected open fun onCleared() {}

    /** Cancels [holderScope], then calls [onCleared]. Idempotent. */
    final override fun close() {
        if (closed) return
        closed = true
        scopeOwner?.dispose()
        onCleared()
    }
}

/**
 * Compiler-populated mapping from route classes to their `@Inject @Ui` screen entry points.
 *
 * Each generated mount creates the screen's dedicated graph (with the route bound), registers
 * disposal before mounting UI, installs the screen graph into [LocalCrowGraph], and calls the
 * `@Inject @Ui` screen directly with its resolved parameters.
 */
public interface RouteScreenRegistry {
    /** Returns `true` when an `@Inject @Ui` screen is registered for [route]. */
    public fun handles(route: Any): Boolean

    /**
     * Mounts the injected screen for [route] under [parentGraph] into [scope].
     *
     * Throws [IllegalStateException] if no `@Inject @Ui` screen handles [route].
     */
    public fun mount(route: Any, parentGraph: CrowGraph, scope: UiScope)

    public companion object {
        /** A registry with no registered screens. */
        public val Empty: RouteScreenRegistry =
            object : RouteScreenRegistry {
                override fun handles(route: Any): Boolean = false

                override fun mount(route: Any, parentGraph: CrowGraph, scope: UiScope) {
                    throw IllegalStateException(
                        "No @Inject @Ui screen registered for route ${route::class}"
                    )
                }
            }
    }
}

/**
 * Runtime contract implemented by compiler-generated graphs (for `@AppGraph` roots, `@KeyedScope`
 * child graphs, and per-screen graphs).
 *
 * Primary resolution uses direct calls to typed methods on the concrete generated graph class;
 * [CrowGraph] provides lifecycle ownership, [RouteScreenRegistry] dispatch for [InjectedNavHost],
 * keyed-scope creation, and the typed [resolve] escape hatch for [inject] and [Overrides].
 */
public interface CrowGraph : AutoCloseable {
    /** Lifetime [Scope] owned by this graph. */
    public val scope: Scope

    /** Enclosing parent graph, or `null` for an `@AppGraph` root. */
    public val parent: CrowGraph?

    /** Reactive [Owner] tied to this graph (owns `Async<T>` resources; disposed on [close]). */
    public val owner: Owner

    /** Route-to-screen registry for [InjectedNavHost]. */
    public val routes: RouteScreenRegistry
        get() = parent?.routes ?: RouteScreenRegistry.Empty

    /**
     * Resolves a binding by its canonical type key (`"<fqName>"` or
     * `"<fqName>@<qualifierFqName>"`), walking up to [parent] when needed. Used by the [inject]
     * escape hatch and [Overrides].
     */
    public fun resolve(key: String): Any?

    /**
     * Returns whether [key] may be overridden in a subtree below this graph (true for unscoped
     * bindings or bindings scoped strictly below [scope]; false for bindings already owned by
     * [scope] or an ancestor).
     */
    public fun canOverrideInSubtree(key: String): Boolean =
        parent?.canOverrideInSubtree(key) ?: true

    /**
     * The value an [Overrides] boundary between this graph and the root gives [key], or
     * [UninitializedSlot] when none does. Generated child graphs (screens, keyed scopes) ask their
     * parent before building a binding they own, so content mounted under `Overrides` gets the
     * replacement and not the real binding.
     */
    public fun subtreeOverride(key: String): Any? {
        val p = parent ?: return UninitializedSlot
        return p.subtreeOverride(key)
    }

    /**
     * Creates a child graph for the `@KeyedScope` identified by [scopeId] (canonical class name),
     * owned by [owner], under [uiParent]: the graph the keyed scope is mounted in, which may be an
     * [Overrides] boundary below the graph that knows the scope.
     */
    public fun createKeyedScope(scopeId: String, owner: Owner, uiParent: CrowGraph): CrowGraph =
        parent?.createKeyedScope(scopeId, owner, uiParent)
            ?: throw IllegalStateException("No @KeyedScope '$scopeId' registered in $this")

    /**
     * Creates the `Screen` graph of a navigator entry showing [route], owned by [owner], under
     * [uiParent] (the graph the entry is mounted in: a keyed scope or an [Overrides] boundary below
     * the root counts). Null when the app has no `Screen` bindings, so screens cost nothing.
     * Called by [InjectHost] for every `NavHost` screen and file-route page, and by [ScreenScope].
     */
    public fun createScreenGraph(route: Any, owner: Owner, uiParent: CrowGraph): CrowGraph? =
        parent?.createScreenGraph(route, owner, uiParent)

    /**
     * Evaluates the reactive `@ScopeKey` provider for the `@KeyedScope` identified by [scopeId].
     */
    public fun readScopeKey(scopeId: String): Any? =
        parent?.readScopeKey(scopeId)
            ?: throw IllegalStateException(
                "No @ScopeKey provider for '$scopeId' registered in $this"
            )
}

/** The active compiler-generated [CrowGraph] for the UI subtree below. */
public val LocalCrowGraph: Context<CrowGraph?> = contextOf(null)

/**
 * Instantiates the compiler-generated implementation of the `@AppGraph` interface [G].
 *
 * Pass graph inputs (such as an Android `Application` or config object) via [inputs], and test or
 * preview fakes via [replace]. The Crow compiler plugin lowers calls to this function directly into
 * instantiation of `G`'s generated graph class.
 */
public fun <G : Any> createGraph(
    vararg inputs: Any,
    replace: Replacements.() -> Unit = {},
): G {
    throw IllegalStateException(
        "createGraph<G>() must be compiled with the Crow compiler plugin and given an @AppGraph interface"
    )
}

/**
 * Resolves a binding of type [T] from the nearest enclosing [CrowGraph], untracked.
 *
 * Escape hatch for UI code that is not an `@Inject @Ui` screen; prefer screen parameter injection
 * or constructor injection where possible. The Crow compiler plugin rewrites calls to pass [T]'s
 * full canonical type key (preserving generic type arguments and nullability).
 */
public inline fun <reified T> inject(): T = injectByKey(typeKeyFallback<T>())

/**
 * Resolves a qualified binding of type [T] annotated with qualifier [Q] from the nearest enclosing
 * [CrowGraph], untracked.
 */
public inline fun <reified T, reified Q : Annotation> injectQualified(): T =
    injectByKey(qualifiedTypeKeyFallback<T, Q>())

/** Runtime entry point called by compiler-lowered [inject] and [injectQualified] calls. */
@Suppress("UNCHECKED_CAST")
public fun <T> injectByKey(key: String): T {
    val graph =
        LocalCrowGraph.current
            ?: throw IllegalStateException("No graph: wrap the UI in InjectHost(graph)")
    return untrack { graph.resolve(key) as T }
}

/**
 * Creates an [Async] dependency (a [crow.signals.Resource]) owned by the current graph's [Owner].
 *
 * Use inside `@Provides` functions whose dependency opens asynchronously (such as a database or
 * encrypted store). Reading `.value` in UI suspends into the nearest `Loading` boundary and routes
 * failures to `Errored`; non-UI code calls `.await()`.
 */
public fun <T> async(block: suspend () -> T): Async<T> = resource { block() }

/**
 * Gives [content] the compiler-generated [graph] (typically an `@AppGraph` created at startup).
 *
 * Every `NavHost` screen and file-route page below gets its own `Screen` graph (see [ScreenScope]),
 * so `inject<T>()` there returns that entry's `@Scoped(Screen::class)` holders, kept as long as the
 * entry stays on its stack.
 */
@Ui
public fun InjectHost(@Once graph: CrowGraph, content: @Ui () -> Unit) {
    LocalCrowGraph(graph) { LocalEntryScope(::mountScreenScope) { content() } }
}

/**
 * Gives [content] a `Screen` graph for [route]: `inject<T>()` below returns `@Scoped(Screen::class)`
 * bindings made for this screen, and a binding that takes the route gets [route]. [InjectHost] does
 * this for every navigator entry; call it yourself for previews, tests and custom navigators.
 *
 * Inside a navigator entry (and not already inside the entry's own screen graph) the graph is kept
 * with the entry, like [crow.runtime.retainedInEntry]; elsewhere it's made here and closed when
 * this UI unmounts.
 */
@Ui
public fun ScreenScope(@Once route: Any, @Once content: @Ui () -> Unit) {
    mountScreenScope(route, currentUiScope()) { inner -> invokeUi(content, inner) }
}

/** The key an entry's [ScreenScope] graph is kept under ([retainedInEntry]). */
private object EntryScopeGraphKey

/** The navigator entry whose [ScreenScope] graph [LocalCrowGraph] already holds. */
private val LocalEntryScopeOf: Context<NavEntry<*>?> = contextOf(null)

/** Keeps a nullable graph with an entry ([retainedInEntry] keeps only values). */
private class EntryGraph(val graph: CrowGraph?) : AutoCloseable {
    override fun close() {
        graph?.close()
    }
}

/** [LocalEntryScope]'s implementation: mounts [mount] under a `Screen` graph for [route]. */
private fun mountScreenScope(route: Any, scope: UiScope, mount: (UiScope) -> Unit) {
    val parent = untrack { LocalCrowGraph.current }
    if (parent == null) {
        mount(scope)
        return
    }
    val entry = untrack { CurrentEntry.current }
    val create = { parent.createScreenGraph(route, checkNotNull(currentOwner()), parent) }
    val graph =
        if (entry != null && untrack { LocalEntryScopeOf.current } !== entry) {
            retainedInEntry(EntryScopeGraphKey) { EntryGraph(create()) }.graph
        } else {
            create()?.also { g -> onCleanup { g.close() } }
        }
    if (graph == null) mount(scope)
    else LocalEntryScopeOf(entry) { LocalCrowGraph(graph) { mount(scope) } }
}

/**
 * Mounts a `@KeyedScope` UI boundary for [scope] (for example `ScopeHost(Session::class) { ... }`).
 *
 * Reads the `@ScopeKey` function registered for [scope] reactively. Whenever the key changes (such
 * as login or logout), [content] is unmounted first, the previous scope graph is closed in reverse
 * dependency order, and a fresh scope graph is created for the new key so no mounted UI ever holds
 * a closed instance.
 */
@Ui
public fun ScopeHost(@Once scope: KClass<*>, content: @Ui () -> Unit) {
    val parent =
        LocalCrowGraph.current
            ?: throw IllegalStateException("No graph above this ${scope.simpleName ?: scope} scope")
    val scopeId =
        scope.qualifiedName
            ?: throw IllegalStateException("Keyed scope must have a qualified name: $scope")
    var lastKey: Any? = UninitializedSlot
    var generation = 0
    uiSwitch(
        currentUiScope(),
        {
            val k = parent.readScopeKey(scopeId)
            if (k != lastKey) {
                lastKey = k
                generation++
            }
            generation
        },
    ) { _, ui ->
        invokeUi(
            {
                val child = parent.createKeyedScope(scopeId, currentOwner()!!, parent)
                onCleanup { child.close() }
                LocalCrowGraph(child) { content() }
            },
            ui,
        )
    }
}

/**
 * A [crow.runtime.NavHost] that resolves every route in [stack] through the enclosing [CrowGraph]'s
 * compiler-generated [RouteScreenRegistry]—no manual `when (route)` required.
 *
 * Each entry mounts inside its own generated screen graph with its route bound. The graph lives as
 * long as the entry: its scoped [StateHolder]s survive the entry being dormant, unmounted below
 * [keepAlive], or in forward history, and are cleared once it leaves the stack and its UI is gone.
 * Saved-state keys are anchored to the back-stack entry id.
 *
 * [transitionFor] picks a transition per change, as in [crow.runtime.NavHost]: given the route
 * below and the route above (a pop asks with the same pair as the push), or null for [transition].
 */
@Ui
public fun <R : Any> InjectedNavHost(
    @Once stack: BackStack<R>,
    @Once keepAlive: Int = 2,
    @Once hold: Duration = 150.milliseconds,
    @Once transition: NavTransition? = LocalNavTransition.current,
    @Once transitionFor: ((below: R?, above: R) -> NavTransition?)? = null,
) {
    val parentGraph =
        LocalCrowGraph.current
            ?: throw IllegalStateException(
                "InjectedNavHost requires an enclosing InjectHost(graph)"
            )
    // Each entry's screen graph is kept by the navigator itself (retainedInEntry).
    navHost(currentUiScope(), stack, keepAlive, hold, transition, transitionFor) { entry, scope ->
        parentGraph.routes.mount(entry.route, parentGraph, scope)
    }
}

/** The key an entry's own screen graph is kept under ([retainedInEntry]). */
private object ScreenGraphKey

/**
 * The navigator entry whose screen graph [LocalCrowGraph] already holds: a screen mounted inline
 * inside that entry's screen (not under a nested navigator) gets a graph of its own.
 */
internal val LocalScreenGraphEntry: Context<NavEntry<*>?> = contextOf(null)

/**
 * Returns the graph of the screen being mounted, made by [create] (whose `currentOwner()` is the
 * graph's owner): under any navigator, the back-stack entry's graph, made on its first mount and
 * kept with the entry ([retainedInEntry]); elsewhere, or inline inside another screen, a new graph
 * closed when this UI unmounts. Called by generated [RouteScreenRegistry.mount] implementations.
 */
public fun obtainScreenGraph(create: () -> CrowGraph): CrowGraph {
    val entry = untrack { CurrentEntry.current }
    if (entry != null && untrack { LocalScreenGraphEntry.current } !== entry)
        return retainedInEntry(ScreenGraphKey, create)
    val graph = create()
    // Registered before the screen's UI mounts, so it closes after every UI cleanup.
    onCleanup { graph.close() }
    return graph
}

// --- Runtime helpers called by compiler-generated graphs ---------------------------------------

/**
 * Sentinel marking an uninitialized lazy slot in a generated graph (distinguishes `null` values).
 */
public object UninitializedSlot

/**
 * The type key a screen's route answers in its `Screen` graph (so `inject<Routes.Users.Id>()` on
 * that page returns the route).
 */
public fun screenRouteKey(route: Any): String = route::class.qualifiedName ?: ""

/**
 * Thrown by a `Screen` graph when [binding] takes a route of type [expected] but the screen shows
 * [route]: the holder was injected on a screen it wasn't written for.
 */
public fun screenRouteMismatch(route: Any, expected: String, binding: String): Nothing =
    throw IllegalStateException(
        "$binding takes the route $expected, but this screen's route is " +
            "${route::class.qualifiedName ?: route::class}: $route. Inject $binding only on " +
            "$expected screens."
    )

/**
 * Resolves [key] for a `Screen` graph whose route isn't the one [binding] takes: from the nearest
 * enclosing screen's graph (a holder of the screen around a nested navigator), or, when no screen
 * encloses this one, fails with [screenRouteMismatch].
 */
public fun resolveInEnclosingScreen(
    parent: CrowGraph,
    key: String,
    route: Any,
    expected: String,
    binding: String,
): Any? {
    var graph: CrowGraph? = parent
    while (graph != null) {
        if (graph.scope == Screen) return parent.resolve(key)
        graph = graph.parent
    }
    screenRouteMismatch(route, expected, binding)
}

/** Creates a detached [Owner] for an `@AppGraph` root (disposed when the graph closes). */
public fun createDetachedGraphOwner(): Owner = detachedRoot { currentOwner()!! }

/** Throws [IllegalStateException] if [closed] is true, naming [scopeName]. */
public fun checkGraphOpen(closed: Boolean, scopeName: String) {
    check(!closed) { "This $scopeName graph is closed" }
}

/**
 * Runs [create] under [owner] and, when [savedPrefix] is non-null, under a structural
 * `savedKey(savedPrefix)` so two scoped holders never collide in `SavedStateRegistry`.
 */
public fun <T> initGraphSlot(owner: Owner, savedPrefix: String?, create: () -> T): T =
    runWithOwner(owner) {
        if (savedPrefix != null) savedKey(savedPrefix) { create() } else create()
    }

/**
 * Closes initialized `AutoCloseable` slots (including [StateHolder]s) in the exact order supplied
 * (compile-time reverse topological order) and then disposes [owner], ensuring every slot and
 * [owner] runs even if an earlier `close()` throws.
 */
public fun closeSlots(owner: Owner, vararg values: Any?) {
    var firstError: Throwable? = null
    for (v in values) {
        if (v !== UninitializedSlot && v is AutoCloseable) {
            try {
                v.close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
        }
    }
    try {
        owner.dispose()
    } catch (t: Throwable) {
        if (firstError == null) firstError = t else firstError.addSuppressed(t)
    }
    if (firstError != null) throw firstError
}

/**
 * Mounts an `@Inject @Ui` screen inside a generated [RouteScreenRegistry.mount] implementation:
 * installs [screenGraph] (from [obtainScreenGraph], which owns its closing) in [LocalCrowGraph] and
 * invokes [body] in [scope].
 */
public fun mountInjectedScreen(
    screenGraph: CrowGraph,
    scope: UiScope,
    body: (UiScope) -> Unit,
) {
    // A screen mounted inline inside this one gets its own graph; one under a nested navigator
    // gets its own entry's.
    LocalScreenGraphEntry(untrack { CurrentEntry.current }) {
        LocalCrowGraph(screenGraph) {
            body(scope)
        }
    }
}

/** Fallback canonical key for non-compiler-rewritten `inject<T>()` / `replace<T>()` calls. */
@PublishedApi
internal inline fun <reified T> typeKeyFallback(): String =
    T::class.qualifiedName ?: T::class.simpleName ?: "kotlin.Any"

/** Fallback canonical key for qualified calls. */
@PublishedApi
internal inline fun <reified T, reified Q : Annotation> qualifiedTypeKeyFallback(): String {
    val q = Q::class.qualifiedName ?: Q::class.simpleName ?: "Qualifier"
    return "${typeKeyFallback<T>()}@$q"
}

/** Lightweight subtree overlay graph backing [Overrides] over a compiler-generated [CrowGraph]. */
internal class OverrideCrowGraph(
    override val parent: CrowGraph,
    private val overrides: Map<String, Any?>,
    override val owner: Owner,
) : CrowGraph {
    override val scope: Scope
        get() = Subtree

    override fun resolve(key: String): Any? =
        if (overrides.containsKey(key)) overrides[key] else parent.resolve(key)

    override fun subtreeOverride(key: String): Any? =
        if (overrides.containsKey(key)) overrides[key] else parent.subtreeOverride(key)

    override fun close() {
        // Values passed into Overrides are caller-owned; owner is owned by the UI scope.
    }
}
