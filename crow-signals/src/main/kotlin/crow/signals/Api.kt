package crow.signals

import kotlin.jvm.JvmField

/**
 * Creates a writable reactive value.
 *
 * ```
 * var count by signal(0)
 * count++                      // applies now; reactions run at the next flush
 * ```
 *
 * @param equality decides whether a write changes the value; equal writes notify nobody.
 * @param ownedWrite allows writes while a derived value or effect track is running. Rarely right;
 *   see [ReactiveWriteInOwnedScopeException].
 * @param lane [Lane.Immediate] for state owned by direct manipulation, which transitions never
 *   hold.
 */
public fun <T> signal(
    initial: T,
    equality: Equality<T> = Equality.Structural,
    ownedWrite: Boolean = false,
    lane: Lane = Lane.Default,
): Signal<T> = SignalNode(initial, equality, ownedWrite, immediate = lane == Lane.Immediate)

/**
 * Creates a signal that mirrors state living *outside* the reactive graph: a cache entry, the
 * network's reachability, a socket's status. Its writes always apply at once, even inside an
 * action, because an action can't roll back the outside world: a request an action started is in
 * flight whether the action later fails or not, and a cache filled by it stays filled.
 *
 * Use it in libraries that bridge external state into the graph (`crow-query` keeps its cache
 * entries in these). App state belongs in [signal], whose writes inside an action are staged and
 * roll back with it.
 */
public fun <T> externalSignal(
    initial: T,
    equality: Equality<T> = Equality.Structural,
    lane: Lane = Lane.Default,
): Signal<T> =
    SignalNode(
        initial,
        equality,
        ownedWrite = true,
        immediate = lane == Lane.Immediate,
        external = true,
    )

/**
 * Creates a cached value computed from other reactive values. It recomputes only when something it
 * read changed, and only when it is read (or an effect needs it). If the new result is equal to the
 * old one, nothing downstream re-runs.
 *
 * Created inside an owner, it lives as long as the owner. With [lazy] = true, or when created with
 * no owner, it is computed on first read and detaches from its sources while nothing observes it,
 * so it can never leak through them.
 */
public fun <T> derived(
    lazy: Boolean = false,
    equality: Equality<T> = Equality.Structural,
    compute: () -> T,
): Derived<T> {
    val owner = Runtime.owner
    val node = DerivedNode(owner, compute, equality, keepAlive = owner != null && !lazy)
    if (!lazy) node.bringUpToDate()
    return node
}

/**
 * Creates a split effect (Solid 2.0 style).
 *
 * [track] runs now and again whenever something it read changes; it may only read. [run] gets the
 * tracked value and runs after the flush, untracked, where writes are allowed. Effects never
 * compare values: every re-run of [track] re-runs [run]. Put a [derived] in front to skip runs when
 * the value is unchanged.
 *
 * Must be called inside an owner ([root], a component, another computation).
 */
public fun <T> effect(track: () -> T, run: EffectScope.(value: T, prev: T?) -> Unit): Disposable {
    val owner =
        Runtime.owner
            ?: throw NoOwnerException(
                "effect() needs an owner; create it inside root { } or a component"
            )
    val node = EffectNode(owner, track, run, render = false)
    if (node.firstRun()) {
        node.bodyPending = true
        node.enqueue()
    }
    return node
}

/**
 * Tracks what work done outside the graph reads, for work that runs on demand rather than in the
 * flush: drawing, measuring text, platform callbacks. [Reaction.track] runs a block and records the
 * reactive values it reads; the first time any of them changes, [onInvalidate] runs once, in the
 * render phase of that flush, and the reaction stops tracking until the next [Reaction.track]. So a
 * node's draw block re-records exactly when something it drew from changed, and never in between
 * (Compose observes its draw scopes the same way).
 *
 * The block reads the committed view, what the rest of the screen shows. A change the reads don't
 * see (a derived value recomputing to an equal value) doesn't invalidate. While a transition holds
 * a source the block read, the invalidation waits for the commit (like any binding: one binding,
 * one view; an animation read by the same block waits too). [onInvalidate] runs untracked and
 * shouldn't write signals; it typically requests a redraw.
 *
 * Owned by the current owner (disposed with it); dispose it earlier to stop tracking.
 */
public fun reaction(onInvalidate: () -> Unit): Reaction {
    val owner =
        Runtime.owner
            ?: throw NoOwnerException(
                "reaction() needs an owner; create it inside root { } or a component"
            )
    return TrackingReaction(owner, onInvalidate)
}

/** Records the reads of on-demand work (see [reaction]). */
public interface Reaction : Disposable {
    /**
     * Runs [block] in the committed view, recording what it reads (replacing what the last run
     * read; a block that throws keeps both). Reads inside [untrack] aren't recorded. [block] must
     * not read a value that isn't ready (a pending resource): use [untrackOr] there. Not reentrant.
     * After the reaction is disposed, runs [block] untracked.
     */
    public fun <T> track(block: () -> T): T
}

/**
 * Creates a render-phase effect: [apply] runs immediately with the first value and then
 * synchronously during the render phase of each flush, before user effects. This is what UI
 * bindings are built on; application code should normally use [effect].
 */
public fun <T> renderEffect(
    track: () -> T,
    apply: EffectScope.(value: T, prev: T?) -> Unit,
): Disposable {
    val owner = Runtime.owner ?: throw NoOwnerException("renderEffect() needs an owner")
    val node = EffectNode(owner, track, apply, render = true)
    if (node.firstRun()) {
        Runtime.mounting++
        try {
            node.runBody()
        } finally {
            Runtime.mounting--
        }
    }
    return node
}

/**
 * Receives values from a [bind] reaction into one of its integer-indexed slots (typically a render
 * node property, RFC §6.2).
 */
public interface Bindable<in T> {
    /** Applies [value] to [slot] during the render phase of a flush. */
    public fun apply(slot: Int, value: T)
}

/** Unboxed `Int` counterpart to [Bindable] for use with [bindInt]. */
public interface IntBindable {
    /** Applies [value] to [slot] during the render phase of a flush without boxing. */
    public fun applyInt(slot: Int, value: Int)
}

/**
 * Binds [source] to [target]'s [slot]: applies the current value now, and again in the render phase
 * whenever it changes. The leanest reaction there is: one node, no lambdas. Components use it with
 * the getter of a live prop (`liveProp(text)?.let { bind(it, node) }`).
 *
 * A binding whose first run read nothing reactive can never change, so it is dropped at once: the
 * compiler must treat `"Item $i"` with a loop variable `i` as dynamic, but it costs nothing after
 * mount.
 */
@OptIn(GeneratedCodeApi::class)
public fun <T> bind(source: Prop<T>, target: Bindable<T>, slot: Int = 0): Disposable {
    if (source is LocalSlot) return bindLocal(source, target, slot) // fused into its LocalGraph
    val owner = Runtime.owner ?: throw NoOwnerException("bind() needs an owner")
    val node = BindingNode(owner, source, target, slot)
    if (node.firstRun()) node.runBody()
    node.dropIfConstant()
    return node
}

/** [bind] for `Int` values, without boxing. */
@OptIn(GeneratedCodeApi::class)
public fun bindInt(source: IntProp, target: IntBindable, slot: Int = 0): Disposable {
    if (source is LocalSlot) return bindLocal(source, target, slot) // fused into its LocalGraph
    val owner = Runtime.owner ?: throw NoOwnerException("bindInt() needs an owner")
    val node = IntBindingNode(owner, source, target, slot)
    if (node.firstRun()) node.runBody()
    node.dropIfConstant()
    return node
}

/**
 * Creates an ownership scope and runs [block] in it, untracked. The scope is owned by the current
 * owner (disposed with it), or is a top-level root when there is none. [block] receives a function
 * that disposes the scope early.
 */
public fun <T> root(block: (dispose: () -> Unit) -> T): T {
    val scope = ScopeOwner(Runtime.owner)
    // A lambda, not `scope::dispose`: a bound function reference is a FunctionReferenceImpl with
    // six fields (seven since Kotlin 2.5), a capturing lambda holds only the scope.
    return runIn(scope) { block { scope.dispose() } }
}

/** Like [root], but never owned by the current owner: its lifetime is entirely manual. */
public fun <T> detachedRoot(block: (dispose: () -> Unit) -> T): T {
    val scope = ScopeOwner(null)
    return runIn(scope) { block { scope.dispose() } }
}

/** The current owner, for use with [runWithOwner] and [withContextOwner]. */
public fun currentOwner(): Owner? = Runtime.owner

/** Runs [block] untracked with [owner] as the current owner (null detaches). */
public fun <T> runWithOwner(owner: Owner?, block: () -> T): T = runIn(owner, block)

/**
 * Runs [block] with [owner] as the active context owner while preserving the current reactive
 * tracking observer (unlike [runWithOwner], which runs untracked).
 *
 * Use this inside tracked work such as a draw [Reaction] that needs to resolve [Context] values
 * from a specific [Owner] without suspending dependency tracking.
 */
public inline fun <T> withContextOwner(owner: Owner?, block: () -> T): T {
    val prev = swapOwner(owner)
    try {
        return block()
    } finally {
        swapOwner(prev)
    }
}

@PublishedApi
internal fun swapOwner(owner: Owner?): Owner? {
    val prev = Runtime.owner
    Runtime.owner = owner
    return prev
}

/** Runs [block] without tracking: reads inside it don't subscribe the current computation. */
public inline fun <T> untrack(block: () -> T): T {
    val token = beginUntracked()
    try {
        return block()
    } finally {
        endUntracked(token)
    }
}

/**
 * Like [untrack], but if [block] reads a value that isn't ready ([NotReady]), returns [ifNotReady]
 * instead of throwing. For one-time reads at mount whose binding fills in the real value once it
 * lands (a node's initial text while its data is loading).
 */
public inline fun <T> untrackOr(ifNotReady: T, block: () -> T): T =
    try {
        untrack(block)
    } catch (e: NotReady) {
        ifNotReady
    }

@PublishedApi
internal fun beginUntracked(): Any? {
    val prev = Runtime.observer
    Runtime.observer = null
    return prev
}

@PublishedApi
internal fun endUntracked(token: Any?) {
    Runtime.observer = token as Computation?
}

/**
 * Registers [cleanup] on the current owner; it runs when the owner is disposed or its computation
 * re-runs.
 */
public fun onCleanup(cleanup: () -> Unit) {
    val owner =
        Runtime.owner
            ?: throw NoOwnerException(
                "onCleanup() needs an owner. Inside an effect body, use the EffectScope's onCleanup."
            )
    owner.addCleanup(cleanup)
}

/**
 * Runs [block] once, after the current (or next) flush has settled. Replaces `onMount`. Inside an
 * owner, [block] is skipped if the owner is disposed first, and [onCleanup] calls in it attach to
 * that owner.
 */
public fun onSettled(block: () -> Unit) {
    Runtime.settledQueue.add(SettledEntry(Runtime.owner, block))
    Runtime.requestFlush()
}

/**
 * Runs [block] in a scope whose reactive errors (thrown by effects, or by derived values they read)
 * go to [onError] instead of propagating. The building block of `Errored` boundaries.
 */
public inline fun <T> catchErrors(noinline onError: (Throwable) -> Unit, block: () -> T): T {
    // Inline, so UI code can build content inside it (an `Errored` boundary).
    val token = beginErrorScope(onError)
    try {
        return block()
    } finally {
        endErrorScope(token)
    }
}

@PublishedApi
internal class ScopeToken(@JvmField val observer: Computation?, @JvmField val owner: Owner?)

@PublishedApi
internal fun beginErrorScope(onError: (Throwable) -> Unit): Any {
    val token = ScopeToken(Runtime.observer, Runtime.owner)
    val scope = ScopeOwner(Runtime.owner)
    scope.errorHandler = onError
    Runtime.observer = null
    Runtime.owner = scope
    return token
}

@PublishedApi
internal fun endErrorScope(token: Any) {
    token as ScopeToken
    Runtime.observer = token.observer
    Runtime.owner = token.owner
}

/** A value provided to a subtree of owners. Create with [contextOf]. */
public class Context<T>
internal constructor(
    private val defaultValue: Any?,
    private val hasDefault: Boolean,
) {
    /**
     * The value provided by the nearest provider above the current owner. Inside an action run it
     * reads from the owner that created the action, whatever code invoked it or resumed it.
     */
    @Suppress("UNCHECKED_CAST")
    public val current: T
        get() {
            var owner = Runtime.currentAction?.owner ?: Runtime.owner
            while (owner != null) {
                if (owner is ContextOwner && owner.contextKey === this) {
                    return owner.contextValue as T
                }
                owner = owner.parent
            }
            if (hasDefault) return defaultValue as T
            throw ContextNotFoundException(
                "No provider found for a context without a default value"
            )
        }

    /**
     * Provides [value] to everything created inside [block]. Inline, so UI code can build UI inside
     * it (`Theme(dark) { Screen() }`). A reactive value (a signal, a theme object whose tokens are
     * signals) makes readers update when it changes.
     */
    public inline operator fun <R> invoke(value: T, block: () -> R): R {
        val saved = enter(value)
        try {
            return block()
        } finally {
            exit(saved)
        }
    }

    @PublishedApi
    internal fun enter(value: T): Any {
        val saved = ProvideFrame(Runtime.owner, Runtime.observer)
        val scope = ContextOwner(Runtime.owner, this, value)
        Runtime.observer = null
        Runtime.owner = scope
        return saved
    }

    @PublishedApi
    internal fun exit(saved: Any) {
        val frame = saved as ProvideFrame
        Runtime.owner = frame.owner
        Runtime.observer = frame.observer
    }
}

/** The owner and observer a context provider restores. */
internal class ProvideFrame(@JvmField val owner: Owner?, @JvmField val observer: Computation?)

/** A context with a default, used when nothing provides a value. */
public fun <T> contextOf(default: T): Context<T> = Context(default, hasDefault = true)

/**
 * A context that must be provided; reading it with no provider throws [ContextNotFoundException].
 */
public fun <T : Any> contextOf(): Context<T> = Context(null, hasDefault = false)

internal inline fun <T> runIn(owner: Owner?, block: () -> T): T {
    val prevObserver = Runtime.observer
    val prevOwner = Runtime.owner
    Runtime.observer = null
    Runtime.owner = owner
    try {
        return block()
    } finally {
        Runtime.observer = prevObserver
        Runtime.owner = prevOwner
    }
}
