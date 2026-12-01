package crow.inject

import kotlin.reflect.KClass

/**
 * Sentinel scope meaning "unscoped" (factory: a new instance per injection).
 *
 * Used as the default scope for [Provides] so `@Provides fun foo(): Foo` creates a fresh instance
 * per injection while `@Provides(App::class) fun foo(): Foo` scopes it to [App].
 */
public object Unscoped : Scope("Unscoped", null)

/**
 * Marks a root dependency graph interface (an app graph, test graph, or preview graph).
 *
 * The Crow compiler plugin aggregates every visible `@Inject` class, `@Provides` function,
 * `@ContributesBinding` implementation, `@KeyedScope`/`@ScopeKey`, and `@Inject @Ui` screen into
 * the generated implementation of this interface, closing the world at compile time (diagnostics
 * `CR2001`–`CR2007`) and generating direct-call provider methods.
 *
 * Instantiate the generated graph with `createGraph<MyGraph>(...)`.
 *
 * @param scope Root lifetime scope of this graph (defaults to [App]).
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
public annotation class AppGraph(
    public val scope: KClass<*> = App::class,
    public val inputs: Array<KClass<*>> = [],
)

/**
 * Marks an injection point:
 * - On a class: injects its primary constructor.
 * - On a constructor: injects that specific constructor (at most one per class).
 * - On a `@Ui` function: declares an injected screen entry point whose route parameter is supplied
 *   by [InjectedNavHost] through the graph's generated [RouteScreenRegistry], with all remaining
 *   parameters resolved from the screen's generated graph.
 *
 * `javax.inject.Inject` and `jakarta.inject.Inject` are also recognized on classes and constructors
 * for interoperability.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.CONSTRUCTOR, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Inject

/**
 * Scopes an `@Inject` class or `@Provides` function to a single instance per graph of [scope].
 *
 * [scope] may be a built-in Crow scope ([App], [Host], [Flow], [Screen], [Subtree]), a custom
 * [Scope] subclass, or an object annotated with [KeyedScope]. Scoped instances are initialized
 * lazily and thread-safely on first access and closed in reverse dependency order when the owning
 * scope's graph closes.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Scoped(public val scope: KClass<*>)

/**
 * Marks a function (top-level or inside an `object` / `class`) as a binding provider for its return
 * type.
 *
 * Use for third-party types or custom construction logic where `@Inject` cannot be placed on the
 * constructor. Parameters are resolved from the graph; Kotlin default parameter values act as
 * optional bindings (used when no binding exists for that parameter's type).
 *
 * @param scope Lifetime scope for the provided instance, or [Unscoped] for a new instance per
 *   injection.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Provides(public val scope: KClass<*> = Unscoped::class)

/**
 * Contributes the annotated class as a binding for [boundType] in [scope], discovered automatically
 * across module boundaries by any downstream [AppGraph].
 *
 * When [boundType] is omitted (left as `Unit::class`), the class must have a single direct
 * supertype (excluding `Any`), which is inferred as the bound type. The class must also be
 * injectable (`@Inject` on the class or one constructor, or be an `object`).
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
public annotation class ContributesBinding(
    public val scope: KClass<*>,
    public val boundType: KClass<*> = Unit::class,
)

/**
 * Meta-annotation marking a qualifier annotation used to distinguish multiple bindings of the same
 * type (for example `@Qualifier annotation class BaseUrl`).
 *
 * `javax.inject.Qualifier` and `jakarta.inject.Qualifier` are also recognized for interoperability.
 */
@Target(AnnotationTarget.ANNOTATION_CLASS)
@Retention(AnnotationRetention.BINARY)
public annotation class Qualifier

/**
 * Declares a user-defined keyed scope (for example a signed-in user session) whose parent lifetime
 * is [parent].
 *
 * Pair with a [ScopeKey] function supplying the reactive key and mount it in UI with
 * `ScopeHost(Session::class) { ... }`. When the key changes, the UI subtree is unmounted first and
 * the old scope's graph is closed in reverse dependency order before a new graph is created,
 * ensuring no mounted UI ever holds a closed instance.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
public annotation class KeyedScope(public val parent: KClass<*> = App::class)

/**
 * Marks a function that computes the reactive key for the [KeyedScope] [scope].
 *
 * Function parameters are injected from [scope]'s parent graph. Reactive reads inside the function
 * trigger a full unmount-and-rebuild of any `ScopeHost(scope)` boundary when the returned key
 * changes.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class ScopeKey(public val scope: KClass<*>)

/**
 * Declares that an `@Inject @Ui` screen (or holder) requires [scope] (typically a [KeyedScope] such
 * as `Session::class`) to be active above it.
 *
 * The compiler verifies that the screen's generated graph extends [scope], allowing it to inject
 * bindings scoped to [scope] without runtime lookup surprises.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class InScope(public val scope: KClass<*>)
