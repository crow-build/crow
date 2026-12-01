package crow.signals

import kotlin.reflect.KProperty

/**
 * A reactive value.
 *
 * Reading [value] inside a tracking scope (a [derived] computation or the `track` half of an
 * [effect]) subscribes that scope to this value. Reading it anywhere else is a plain read. Reads
 * are always fresh: a [Derived] that is out of date is recomputed on demand.
 */
public interface Read<out T> {
    /** The current value. Tracked when read inside a tracking scope. */
    public val value: T

    /** The current value, without subscribing the current tracking scope. */
    public fun peek(): T

    /** Same as [value]. */
    public operator fun invoke(): T = value
}

/**
 * A writable reactive source (RFC §5.1).
 *
 * Writes apply immediately on the graph thread (subsequent reads see the new value) and mark
 * dependents stale; reactions ([effect]s, [renderEffect]s, and bindings) run on the next [flush].
 * Inside an [action], writes to non-external signals are staged until the action commits (RFC
 * §5.9).
 */
public interface Signal<T> : Read<T> {
    /**
     * The current value. Reading subscribes the active tracking scope; assigning writes the signal.
     */
    override var value: T

    /** Sets the value. Equivalent to assigning [value]. */
    public fun set(value: T)

    /**
     * Replaces the value with `transform(latest)`, always reading the *latest* value (including
     * staged writes inside an [action]) even during a held transition (RFC §5.4).
     */
    public fun update(transform: (T) -> T)
}

/** A cached value derived from other reactive values. Created with [derived]. */
public interface Derived<out T> : Read<T>

/** Lets `val x by someRead` read the current value. */
public operator fun <T> Read<T>.getValue(thisRef: Any?, property: KProperty<*>): T = value

/** Lets `var x by signal(0)` read and write the signal. */
public operator fun <T> Signal<T>.setValue(thisRef: Any?, property: KProperty<*>, value: T) {
    this.value = value
}

/**
 * Lets `val doubled by { count * 2 }` declare a derived value.
 *
 * This creates a real [Derived] with structural equality, so the behavior (memoization, equality
 * cut-off, evaluation count) is the same with or without the Crow compiler plugin.
 */
public operator fun <T> (() -> T).provideDelegate(
    thisRef: Any?,
    property: KProperty<*>,
): Derived<T> = derived(compute = this)
