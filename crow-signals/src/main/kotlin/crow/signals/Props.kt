package crow.signals

/**
 * Getter interface for a reference-typed live parameter in the dual-slot prop ABI (RFC §6.2).
 *
 * A `@Ui` or `@Props` parameter `p: T` lowers to `(p: T, p$p: Prop<T>?)`: static arguments pass the
 * raw value with a `null` getter (zero allocation), while dynamic arguments pass a [Prop] getter
 * that components obtain via `liveProp(p)` and pass to [bind].
 */
public fun interface Prop<out T> {
    /** Evaluates the current value of this prop, subscribing the active tracking scope if any. */
    public fun get(): T
}

/** Unboxed `Int` getter interface for the dual-slot prop ABI (RFC §6.2); pass to [bindInt]. */
public fun interface IntProp {
    /** Evaluates the current `Int` value without boxing. */
    public fun get(): Int
}

/** Unboxed `Long` getter interface for the dual-slot prop ABI (RFC §6.2). */
public fun interface LongProp {
    /** Evaluates the current `Long` value without boxing. */
    public fun get(): Long
}

/** Unboxed `Float` getter interface for the dual-slot prop ABI (RFC §6.2). */
public fun interface FloatProp {
    /** Evaluates the current `Float` value without boxing. */
    public fun get(): Float
}

/** Unboxed `Boolean` getter interface for the dual-slot prop ABI (RFC §6.2). */
public fun interface BooleanProp {
    /** Evaluates the current `Boolean` value without boxing. */
    public fun get(): Boolean
}

/** Unboxed `Double` getter interface for the dual-slot prop ABI (RFC §6.2). */
public fun interface DoubleProp {
    /** Evaluates the current `Double` value without boxing. */
    public fun get(): Double
}

/** Reads a reference prop: invokes [getter] if dynamic, otherwise returns [raw]. */
@GeneratedCodeApi
@Suppress("UNCHECKED_CAST")
public fun <T> readProp(getter: Prop<T>?, raw: Any?): T =
    if (getter != null) getter.get() else raw as T

/**
 * Turns a bare `read.value` / `read()` argument into the getter of a reference prop.
 *
 * The compiler passes a stable signal or derived value this way instead of a thunk-table entry and
 * slot. The signals and derived values Crow creates are their own getter, so this allocates
 * nothing for them; any other [Read] gets a small getter that reads [Read.value]. `Read` itself
 * can't extend [Prop]: `IntSignal` would then implement both `Prop<Int>` and `IntProp`, and Kotlin
 * makes the boxed `get()` the real one, boxing every unboxed prop read.
 */
@GeneratedCodeApi
public fun <T> propOf(read: Read<T>): Prop<T> =
    // Both node classes are Prop<T> for the same T as their Read<T>; the casts only restore T.
    @Suppress("UNCHECKED_CAST")
    when (read) {
        is SignalNode<*> -> read as Prop<T>
        is DerivedNode<*> -> read as Prop<T>
        else -> Prop { read.value }
    }

/** Reads an `Int` prop without boxing: invokes [getter] if dynamic, otherwise returns [raw]. */
@GeneratedCodeApi
public fun readIntProp(getter: IntProp?, raw: Int): Int = if (getter != null) getter.get() else raw

/** Reads a `Long` prop without boxing: invokes [getter] if dynamic, otherwise returns [raw]. */
@GeneratedCodeApi
public fun readLongProp(getter: LongProp?, raw: Long): Long =
    if (getter != null) getter.get() else raw

/** Reads a `Float` prop without boxing: invokes [getter] if dynamic, otherwise returns [raw]. */
@GeneratedCodeApi
public fun readFloatProp(getter: FloatProp?, raw: Float): Float =
    if (getter != null) getter.get() else raw

/** Reads a `Double` prop without boxing: invokes [getter] if dynamic, otherwise returns [raw]. */
@GeneratedCodeApi
public fun readDoubleProp(getter: DoubleProp?, raw: Double): Double =
    if (getter != null) getter.get() else raw

/** Reads a `Boolean` prop without boxing: invokes [getter] if dynamic, otherwise returns [raw]. */
@GeneratedCodeApi
public fun readBooleanProp(getter: BooleanProp?, raw: Boolean): Boolean =
    if (getter != null) getter.get() else raw

/**
 * Compiler-generated thunk table for reference-typed dynamic prop arguments (RFC §6.2).
 *
 * Groups all dynamic reference arguments of one UI function into a single `when (id)` closure
 * instead of allocating one closure class per argument.
 */
@GeneratedCodeApi
public fun interface RefTable {
    /** Evaluates dynamic reference argument [id]. */
    public fun ref(id: Int): Any?
}

/** Compiler-generated thunk table for unboxed `Int` dynamic prop arguments (RFC §6.2). */
@GeneratedCodeApi
public fun interface IntTable {
    /** Evaluates dynamic `Int` argument [id]. */
    public fun int(id: Int): Int
}

/** Compiler-generated thunk table for unboxed `Long` dynamic prop arguments (RFC §6.2). */
@GeneratedCodeApi
public fun interface LongTable {
    /** Evaluates dynamic `Long` argument [id]. */
    public fun long(id: Int): Long
}

/** Compiler-generated thunk table for unboxed `Float` dynamic prop arguments (RFC §6.2). */
@GeneratedCodeApi
public fun interface FloatTable {
    /** Evaluates dynamic `Float` argument [id]. */
    public fun float(id: Int): Float
}

/** Compiler-generated thunk table for unboxed `Double` dynamic prop arguments (RFC §6.2). */
@GeneratedCodeApi
public fun interface DoubleTable {
    /** Evaluates dynamic `Double` argument [id]. */
    public fun double(id: Int): Double
}

/** Compiler-generated thunk table for unboxed `Boolean` dynamic prop arguments (RFC §6.2). */
@GeneratedCodeApi
public fun interface BooleanTable {
    /** Evaluates dynamic `Boolean` argument [id]. */
    public fun boolean(id: Int): Boolean
}

/**
 * Shared [Prop] adapter delegating to entry `id` of a compiler-generated [RefTable].
 *
 * @param table Thunk table evaluating dynamic reference arguments.
 * @param id Entry index within `table`.
 */
@GeneratedCodeApi
public class RefSlot<T>(private val table: RefTable, private val id: Int) : Prop<T> {
    /** Evaluates `table.ref(id)` as [T]. */
    @Suppress("UNCHECKED_CAST") override fun get(): T = table.ref(id) as T
}

/**
 * Shared [IntProp] adapter delegating to entry `id` of a compiler-generated [IntTable].
 *
 * @param table Thunk table evaluating dynamic `Int` arguments.
 * @param id Entry index within `table`.
 */
@GeneratedCodeApi
public class IntSlot(private val table: IntTable, private val id: Int) : IntProp {
    /** Evaluates `table.int(id)`. */
    override fun get(): Int = table.int(id)
}

/**
 * Shared [LongProp] adapter delegating to entry `id` of a compiler-generated [LongTable].
 *
 * @param table Thunk table evaluating dynamic `Long` arguments.
 * @param id Entry index within `table`.
 */
@GeneratedCodeApi
public class LongSlot(private val table: LongTable, private val id: Int) : LongProp {
    /** Evaluates `table.long(id)`. */
    override fun get(): Long = table.long(id)
}

/**
 * Shared [FloatProp] adapter delegating to entry `id` of a compiler-generated [FloatTable].
 *
 * @param table Thunk table evaluating dynamic `Float` arguments.
 * @param id Entry index within `table`.
 */
@GeneratedCodeApi
public class FloatSlot(private val table: FloatTable, private val id: Int) : FloatProp {
    /** Evaluates `table.float(id)`. */
    override fun get(): Float = table.float(id)
}

/**
 * Shared [DoubleProp] adapter delegating to entry `id` of a compiler-generated [DoubleTable].
 *
 * @param table Thunk table evaluating dynamic `Double` arguments.
 * @param id Entry index within `table`.
 */
@GeneratedCodeApi
public class DoubleSlot(private val table: DoubleTable, private val id: Int) : DoubleProp {
    /** Evaluates `table.double(id)`. */
    override fun get(): Double = table.double(id)
}

/**
 * Shared [BooleanProp] adapter delegating to entry `id` of a compiler-generated [BooleanTable].
 *
 * @param table Thunk table evaluating dynamic `Boolean` arguments.
 * @param id Entry index within `table`.
 */
@GeneratedCodeApi
public class BooleanSlot(private val table: BooleanTable, private val id: Int) : BooleanProp {
    /** Evaluates `table.boolean(id)`. */
    override fun get(): Boolean = table.boolean(id)
}
