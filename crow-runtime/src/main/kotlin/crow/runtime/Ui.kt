package crow.runtime

/**
 * Marks a UI function (a component) or a UI content lambda type.
 *
 * A `@Ui` function runs once per mount and builds nodes into the current UI scope. The Crow
 * compiler plugin threads that scope through every `@Ui` function and `@Ui` lambda as a hidden
 * parameter, and lowers props, local state and control flow (RFC §6).
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.TYPE)
@Retention(AnnotationRetention.BINARY)
public annotation class Ui

/**
 * Reactive arguments for non-UI functions (RFC §6.2).
 *
 * - On a **function** (modifier factories, style builders): its parameters are props, exactly like
 *   a `@Ui` function's. A dynamic argument (`Modifier.background(if (liked) Red else Gray)`)
 *   arrives with a getter, which the function can hand to what it builds (`liveIntProp(color)`), so
 *   the value stays live wherever the expression appears, `val m = ...` included.
 * - On a **class** (`Modifier`): its values carry their own getters, built by `@Props` factories,
 *   so parameters of this type are passed as they are and never wrapped in a getter.
 *
 * Only low-level factories need it; functions that just combine existing modifiers don't.
 */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
public annotation class Props

/**
 * A built-in modifier factory the compiler can *fuse* (RFC §6.4): at a call to an inline container,
 * a trailing run of such factories in the modifier argument is replaced by direct calls to their
 * appliers, so the chain allocates nothing.
 *
 * @param applier Name of the applier function in the same package whose parameters are the node,
 *   the environment, then exactly this factory's parameters (without the receiver), with the same
 *   types and defaults. An applier of a `@Props` factory is `@Props` too, with `@Once` on the node
 *   and environment (they are never props).
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class IntrinsicModifier(val applier: String)

/**
 * Marks an inline container whose calls the compiler may retarget to `function` when the modifier
 * argument ends in fusable built-ins (see [IntrinsicModifier]), keeping the public signature clean.
 *
 * @param function Name of the internal inline variant in the same package with the same parameters
 *   plus one `@FusedModifiers` parameter.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class FusedTarget(val function: String)

/**
 * Marks the parameter of a fused container variant (see [FusedTarget]) that receives the fused part
 * of its modifier argument: a function of the node and the environment, called after the rest of
 * the modifier is applied and before the node is attached.
 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.BINARY)
public annotation class FusedModifiers

/**
 * Binding fusion (RFC §6.4): marks the one parameter of a leaf component or a modifier applier
 * whose value a binding feeds. For an applier the target is its node parameter; for a leaf, what
 * its [LeafVariant] returns. When the argument reads only the caller's compiled local state, the
 * compiler binds the target directly from the caller's graph: no getter, no slot object.
 *
 * @param slot Integer slot passed to `IntBindable.applyInt` or `Bindable.apply` on the target.
 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.BINARY)
public annotation class BoundTo(val slot: Int)

/**
 * Marks a leaf component that the compiler may call via a fused variant instead of the public
 * wrapper (RFC §6.4).
 *
 * @param function Name of the internal inline variant in the same package taking the UI scope, then
 *   the same parameters as plain values, then optionally a `@FusedModifiers` parameter; it builds
 *   and attaches the node without binding anything and returns the binding target (see [BoundTo]).
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class LeafVariant(val function: String)

/**
 * Marks a content parameter of an inline container that the container builds exactly once, in its
 * caller's owner (never in a loop or a branch that can unmount). Calls inside such content run once
 * per instance of the calling component, so the compiler may bind them directly from its compiled
 * local state ([BoundTo]).
 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.BINARY)
public annotation class OnceContent

/**
 * A `@Ui` parameter read once at mount instead of being bound reactively (RFC §6.2). On a parameter
 * type of a `@Ui` lambda (`@Ui (route: @Once R) -> Unit`), the same for the lambda's parameter.
 */
@Target(AnnotationTarget.VALUE_PARAMETER, AnnotationTarget.TYPE)
@Retention(AnnotationRetention.BINARY)
public annotation class Once

/**
 * Where a `@Ui` function emits: implemented by render backends (Crow UI on Android) and by test
 * recorders.
 */
public interface UiScope {
    /**
     * Opens a region at the current position: a place whose content can be cleared and mounted
     * again (what reactive `if`/`when` branches render into).
     */
    public fun openRegion(): UiRegion =
        throw UnsupportedOperationException(
            "${this::class.simpleName} does not support dynamic content"
        )
}

/** A place in the UI whose content comes and goes. */
public interface UiRegion {
    /** Emits into this region, at its position. */
    public val scope: UiScope

    /** Removes everything emitted into this region. */
    public fun clear()

    /**
     * Shows or hides this region's content without unmounting it. Hidden content is still built and
     * laid out, but takes no space, draws nothing and gets no input (content under a `Loading` that
     * is not revealed yet). Regions opened inside a hidden region are hidden too.
     */
    public fun setRevealed(revealed: Boolean) {}

    /**
     * Keeps this region's content mounted but skipped entirely: no layout, no drawing, no input, no
     * space (a covered screen kept alive). Unlike hidden content it isn't laid out meanwhile.
     */
    public fun setDormant(dormant: Boolean) {}

    /** Shows this region's content but blocks its input (a screen being navigated away from). */
    public fun setInert(inert: Boolean) {}

    /**
     * Opens a region inside this one, placed before [before] (a region opened by this method on
     * this region) or at the end. Keyed lists keep one per item.
     */
    public fun openChild(before: UiRegion? = null): UiRegion =
        throw UnsupportedOperationException(
            "${this::class.simpleName} does not support ordered regions"
        )

    /** Moves [child] (opened by [openChild]) with its content before [before], or to the end. */
    public fun moveChild(child: UiRegion, before: UiRegion?): Unit =
        throw UnsupportedOperationException(
            "${this::class.simpleName} does not support ordered regions"
        )

    /** Removes [child] (opened by [openChild]) and its content. */
    public fun removeChild(child: UiRegion): Unit =
        throw UnsupportedOperationException(
            "${this::class.simpleName} does not support ordered regions"
        )
}

/**
 * The scope the calling `@Ui` function emits into. Compiler intrinsic: a call is replaced with the
 * caller's hidden scope parameter. Only valid inside `@Ui` functions and `@Ui` lambdas.
 */
public fun currentUiScope(): UiScope =
    throw IllegalStateException(
        "currentUiScope() is a Crow compiler intrinsic; is the Crow compiler plugin applied?"
    )

/**
 * Runs `@Ui` [content] in [scope]: the entry point from ordinary code into UI code. Compiler
 * intrinsic: a call is replaced with a direct invocation of [content] with [scope].
 */
@Suppress("UNUSED_PARAMETER")
public inline fun invokeUi(content: @Ui () -> Unit, scope: UiScope) {
    // Inline so inline containers can forward their content lambda; calls are always rewritten.
    throw IllegalStateException(
        "invokeUi() is a Crow compiler intrinsic; is the Crow compiler plugin applied?"
    )
}

/**
 * Whether [value] — a parameter of the calling `@Ui` function — was passed a dynamic argument, i.e.
 * can change after mount. Components use it to create a binding only when needed: a static argument
 * costs no binding at all. Compiler intrinsic; `false` for anything that isn't a prop parameter.
 */
public fun <T> isLiveProp(value: T): Boolean {
    throw IllegalStateException(
        "isLiveProp() is a Crow compiler intrinsic; is the Crow compiler plugin applied? ($value)"
    )
}

/**
 * The getter of [value] — a parameter of the calling `@Ui` function — when it was passed a dynamic
 * argument, else null. Components bind it without wrapping it in a lambda: `liveProp(text)?.let {
 * bind(it, node) }`. Compiler intrinsic.
 */
@OptIn(crow.signals.GeneratedCodeApi::class)
public fun <T> liveProp(value: T): crow.signals.Prop<T>? {
    throw IllegalStateException(
        "liveProp() is a Crow compiler intrinsic; is the Crow compiler plugin applied? ($value)"
    )
}

/** [liveProp] for `Int` parameters (an `IntProp`, no boxing). Compiler intrinsic. */
@OptIn(crow.signals.GeneratedCodeApi::class)
public fun liveIntProp(value: Int): crow.signals.IntProp? {
    throw IllegalStateException(
        "liveIntProp() is a Crow compiler intrinsic; is the Crow compiler plugin applied? ($value)"
    )
}
