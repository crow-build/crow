package crow.signals

import kotlin.reflect.KProperty

/**
 * Unboxed `Int` reactive source (RFC §5.1, §6.2): avoids `Integer` boxing on reads and writes, and
 * implements [IntProp] so passing `state.intValue` to a `@Ui` `Int` parameter passes the signal
 * directly without allocating a thunk-table entry or `IntSlot`.
 *
 * ```
 * val count = intSignal(0)
 * Button(onClick = { count.intValue++ }) { Text("Count: ${count.intValue}") }
 * ```
 */
public interface IntSignal : Signal<Int>, IntProp {
    /**
     * The current unboxed `Int` value. Reading subscribes the active tracking scope; assigning
     * writes the signal.
     */
    public var intValue: Int

    /** Returns the current unboxed `Int` value without subscribing the current tracking scope. */
    public fun peekInt(): Int

    /** Sets the unboxed `Int` value. Equivalent to assigning [intValue]. */
    public fun setInt(value: Int)

    /** Replaces the value with `transform(latest)` without boxing. */
    public fun updateInt(transform: (Int) -> Int)

    override fun get(): Int = intValue

    override var value: Int
        get() = intValue
        set(value) = setInt(value)

    override fun peek(): Int = peekInt()

    override fun set(value: Int): Unit = setInt(value)

    override fun update(transform: (Int) -> Int): Unit = updateInt(transform)
}

/** Unboxed `Long` reactive source implementing [LongProp] for direct-signal prop pass-through. */
public interface LongSignal : Signal<Long>, LongProp {
    /** The current unboxed `Long` value. */
    public var longValue: Long

    /** Returns the current unboxed `Long` value without subscribing. */
    public fun peekLong(): Long

    /** Sets the unboxed `Long` value. */
    public fun setLong(value: Long)

    /** Replaces the value with `transform(latest)`. */
    public fun updateLong(transform: (Long) -> Long)

    override fun get(): Long = longValue

    override var value: Long
        get() = longValue
        set(value) = setLong(value)

    override fun peek(): Long = peekLong()

    override fun set(value: Long): Unit = setLong(value)

    override fun update(transform: (Long) -> Long): Unit = updateLong(transform)
}

/** Unboxed `Float` reactive source implementing [FloatProp] for direct-signal prop pass-through. */
public interface FloatSignal : Signal<Float>, FloatProp {
    /** The current unboxed `Float` value. */
    public var floatValue: Float

    /** Returns the current unboxed `Float` value without subscribing. */
    public fun peekFloat(): Float

    /** Sets the unboxed `Float` value. */
    public fun setFloat(value: Float)

    /** Replaces the value with `transform(latest)`. */
    public fun updateFloat(transform: (Float) -> Float)

    override fun get(): Float = floatValue

    override var value: Float
        get() = floatValue
        set(value) = setFloat(value)

    override fun peek(): Float = peekFloat()

    override fun set(value: Float): Unit = setFloat(value)

    override fun update(transform: (Float) -> Float): Unit = updateFloat(transform)
}

/**
 * Unboxed `Double` reactive source implementing [DoubleProp] for direct-signal prop pass-through.
 */
public interface DoubleSignal : Signal<Double>, DoubleProp {
    /** The current unboxed `Double` value. */
    public var doubleValue: Double

    /** Returns the current unboxed `Double` value without subscribing. */
    public fun peekDouble(): Double

    /** Sets the unboxed `Double` value. */
    public fun setDouble(value: Double)

    /** Replaces the value with `transform(latest)`. */
    public fun updateDouble(transform: (Double) -> Double)

    override fun get(): Double = doubleValue

    override var value: Double
        get() = doubleValue
        set(value) = setDouble(value)

    override fun peek(): Double = peekDouble()

    override fun set(value: Double): Unit = setDouble(value)

    override fun update(transform: (Double) -> Double): Unit = updateDouble(transform)
}

/**
 * Unboxed `Boolean` reactive source implementing [BooleanProp] for direct-signal prop pass-through
 * and zero-closure `if (flag.booleanValue)` lowering.
 */
public interface BooleanSignal : Signal<Boolean>, BooleanProp {
    /** The current unboxed `Boolean` value. */
    public var booleanValue: Boolean

    /** Returns the current unboxed `Boolean` value without subscribing. */
    public fun peekBoolean(): Boolean

    /** Sets the unboxed `Boolean` value. */
    public fun setBoolean(value: Boolean)

    /** Replaces the value with `transform(latest)`. */
    public fun updateBoolean(transform: (Boolean) -> Boolean)

    override fun get(): Boolean = booleanValue

    override var value: Boolean
        get() = booleanValue
        set(value) = setBoolean(value)

    override fun peek(): Boolean = peekBoolean()

    override fun set(value: Boolean): Unit = setBoolean(value)

    override fun update(transform: (Boolean) -> Boolean): Unit = updateBoolean(transform)
}

/** Creates an unboxed [IntSignal] (see [signal] for [ownedWrite] and [lane] semantics). */
public fun intSignal(
    initial: Int,
    ownedWrite: Boolean = false,
    lane: Lane = Lane.Default,
): IntSignal = IntSignalNode(initial, ownedWrite, immediate = lane == Lane.Immediate)

/** Creates an unboxed [LongSignal] (see [signal] for [ownedWrite] and [lane] semantics). */
public fun longSignal(
    initial: Long,
    ownedWrite: Boolean = false,
    lane: Lane = Lane.Default,
): LongSignal = LongSignalNode(initial, ownedWrite, immediate = lane == Lane.Immediate)

/** Creates an unboxed [FloatSignal] (see [signal] for [ownedWrite] and [lane] semantics). */
public fun floatSignal(
    initial: Float,
    ownedWrite: Boolean = false,
    lane: Lane = Lane.Default,
): FloatSignal = FloatSignalNode(initial, ownedWrite, immediate = lane == Lane.Immediate)

/** Creates an unboxed [DoubleSignal] (see [signal] for [ownedWrite] and [lane] semantics). */
public fun doubleSignal(
    initial: Double,
    ownedWrite: Boolean = false,
    lane: Lane = Lane.Default,
): DoubleSignal = DoubleSignalNode(initial, ownedWrite, immediate = lane == Lane.Immediate)

/** Creates an unboxed [BooleanSignal] (see [signal] for [ownedWrite] and [lane] semantics). */
public fun booleanSignal(
    initial: Boolean,
    ownedWrite: Boolean = false,
    lane: Lane = Lane.Default,
): BooleanSignal = BooleanSignalNode(initial, ownedWrite, immediate = lane == Lane.Immediate)

/** Lets `var x by intSignal(0)` read without boxing. */
public operator fun IntSignal.getValue(thisRef: Any?, property: KProperty<*>): Int = intValue

/** Lets `var x by intSignal(0)` write without boxing. */
public operator fun IntSignal.setValue(thisRef: Any?, property: KProperty<*>, value: Int) {
    intValue = value
}

/** Lets `var x by longSignal(0L)` read without boxing. */
public operator fun LongSignal.getValue(thisRef: Any?, property: KProperty<*>): Long = longValue

/** Lets `var x by longSignal(0L)` write without boxing. */
public operator fun LongSignal.setValue(thisRef: Any?, property: KProperty<*>, value: Long) {
    longValue = value
}

/** Lets `var x by floatSignal(0f)` read without boxing. */
public operator fun FloatSignal.getValue(thisRef: Any?, property: KProperty<*>): Float = floatValue

/** Lets `var x by floatSignal(0f)` write without boxing. */
public operator fun FloatSignal.setValue(thisRef: Any?, property: KProperty<*>, value: Float) {
    floatValue = value
}

/** Lets `var x by doubleSignal(0.0)` read without boxing. */
public operator fun DoubleSignal.getValue(thisRef: Any?, property: KProperty<*>): Double =
    doubleValue

/** Lets `var x by doubleSignal(0.0)` write without boxing. */
public operator fun DoubleSignal.setValue(thisRef: Any?, property: KProperty<*>, value: Double) {
    doubleValue = value
}

/** Lets `var x by booleanSignal(false)` read without boxing. */
public operator fun BooleanSignal.getValue(thisRef: Any?, property: KProperty<*>): Boolean =
    booleanValue

/** Lets `var x by booleanSignal(false)` write without boxing. */
public operator fun BooleanSignal.setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) {
    booleanValue = value
}

// --- Implementations ----------------------------------------------------------------------------

internal class IntSignalNode(
    initial: Int,
    private val ownedWrite: Boolean,
    override val immediate: Boolean = false,
    private val external: Boolean = false,
) : StagedSignal, IntSignal {
    override var subsHead: Link? = null
    override var subsTail: Link? = null
    override var version: Int = 0
        private set

    private var current: Int = initial

    init {
        inspectSignalCreated(this)
    }

    override var intValue: Int
        get() {
            trackRead(this)
            return readInt()
        }
        set(value) = writeInt(value)

    override fun peekInt(): Int = readInt()

    override fun setInt(value: Int) = writeInt(value)

    override fun updateInt(transform: (Int) -> Int) = writeInt(transform(peekLatestInt()))

    private fun readInt(): Int {
        val tx = Runtime.currentAction
        if (tx != null && Runtime.view !== View.Authoritative) {
            val staged = tx.stagedValue(this)
            if (staged !== NoValue) return staged as Int
        }
        if (Runtime.view === View.Committed) {
            if (Runtime.handlerWrites?.contains(this) == true) return current
            val c = committedValueOf(this)
            return if (c === NoValue) current else c as Int
        }
        return current
    }

    private fun peekLatestInt(): Int {
        val tx = Runtime.currentAction ?: return current
        val staged = tx.stagedValue(this)
        return if (staged === NoValue) current else staged as Int
    }

    private fun writeInt(newValue: Int) {
        val tx = Runtime.currentAction
        if (tx != null && !external) {
            tx.staged[this] = newValue
            return
        }
        writeCommittedInt(newValue)
    }

    private fun writeCommittedInt(newValue: Int) {
        checkWriteAllowed(ownedWrite)
        Runtime.handlerWrites?.add(this)
        if (current == newValue) return
        val prev = current
        recordOld(this, prev)
        current = newValue
        version++
        Runtime.globalVersion++
        inspectSignalWrite(this, { prev }, { newValue })
        notifySubscribers(this)
        Runtime.requestFlush()
    }

    override fun writeCommitted(value: Any?) = writeCommittedInt(value as Int)

    override fun bringUpToDate() {}

    override fun onFirstSubscriber() {}

    override fun onLastSubscriberRemoved() {}

    override fun toString(): String = "IntSignal($current)"
}

internal class LongSignalNode(
    initial: Long,
    private val ownedWrite: Boolean,
    override val immediate: Boolean = false,
    private val external: Boolean = false,
) : StagedSignal, LongSignal {
    override var subsHead: Link? = null
    override var subsTail: Link? = null
    override var version: Int = 0
        private set

    private var current: Long = initial

    init {
        inspectSignalCreated(this)
    }

    override var longValue: Long
        get() {
            trackRead(this)
            return readLong()
        }
        set(value) = writeLong(value)

    override fun peekLong(): Long = readLong()

    override fun setLong(value: Long) = writeLong(value)

    override fun updateLong(transform: (Long) -> Long) = writeLong(transform(peekLatestLong()))

    private fun readLong(): Long {
        val tx = Runtime.currentAction
        if (tx != null && Runtime.view !== View.Authoritative) {
            val staged = tx.stagedValue(this)
            if (staged !== NoValue) return staged as Long
        }
        if (Runtime.view === View.Committed) {
            if (Runtime.handlerWrites?.contains(this) == true) return current
            val c = committedValueOf(this)
            return if (c === NoValue) current else c as Long
        }
        return current
    }

    private fun peekLatestLong(): Long {
        val tx = Runtime.currentAction ?: return current
        val staged = tx.stagedValue(this)
        return if (staged === NoValue) current else staged as Long
    }

    private fun writeLong(newValue: Long) {
        val tx = Runtime.currentAction
        if (tx != null && !external) {
            tx.staged[this] = newValue
            return
        }
        writeCommittedLong(newValue)
    }

    private fun writeCommittedLong(newValue: Long) {
        checkWriteAllowed(ownedWrite)
        Runtime.handlerWrites?.add(this)
        if (current == newValue) return
        val prev = current
        recordOld(this, prev)
        current = newValue
        version++
        Runtime.globalVersion++
        inspectSignalWrite(this, { prev }, { newValue })
        notifySubscribers(this)
        Runtime.requestFlush()
    }

    override fun writeCommitted(value: Any?) = writeCommittedLong(value as Long)

    override fun bringUpToDate() {}

    override fun onFirstSubscriber() {}

    override fun onLastSubscriberRemoved() {}

    override fun toString(): String = "LongSignal($current)"
}

internal class FloatSignalNode(
    initial: Float,
    private val ownedWrite: Boolean,
    override val immediate: Boolean = false,
    private val external: Boolean = false,
) : StagedSignal, FloatSignal {
    override var subsHead: Link? = null
    override var subsTail: Link? = null
    override var version: Int = 0
        private set

    private var current: Float = initial

    init {
        inspectSignalCreated(this)
    }

    override var floatValue: Float
        get() {
            trackRead(this)
            return readFloat()
        }
        set(value) = writeFloat(value)

    override fun peekFloat(): Float = readFloat()

    override fun setFloat(value: Float) = writeFloat(value)

    override fun updateFloat(transform: (Float) -> Float) = writeFloat(transform(peekLatestFloat()))

    private fun readFloat(): Float {
        val tx = Runtime.currentAction
        if (tx != null && Runtime.view !== View.Authoritative) {
            val staged = tx.stagedValue(this)
            if (staged !== NoValue) return staged as Float
        }
        if (Runtime.view === View.Committed) {
            if (Runtime.handlerWrites?.contains(this) == true) return current
            val c = committedValueOf(this)
            return if (c === NoValue) current else c as Float
        }
        return current
    }

    private fun peekLatestFloat(): Float {
        val tx = Runtime.currentAction ?: return current
        val staged = tx.stagedValue(this)
        return if (staged === NoValue) current else staged as Float
    }

    private fun writeFloat(newValue: Float) {
        val tx = Runtime.currentAction
        if (tx != null && !external) {
            tx.staged[this] = newValue
            return
        }
        writeCommittedFloat(newValue)
    }

    private fun writeCommittedFloat(newValue: Float) {
        checkWriteAllowed(ownedWrite)
        Runtime.handlerWrites?.add(this)
        if (current.compareTo(newValue) == 0)
            return // Float.equals semantics: NaN == NaN, -0 != +0, like signal<T>()
        val prev = current
        recordOld(this, prev)
        current = newValue
        version++
        Runtime.globalVersion++
        inspectSignalWrite(this, { prev }, { newValue })
        notifySubscribers(this)
        Runtime.requestFlush()
    }

    override fun writeCommitted(value: Any?) = writeCommittedFloat(value as Float)

    override fun bringUpToDate() {}

    override fun onFirstSubscriber() {}

    override fun onLastSubscriberRemoved() {}

    override fun toString(): String = "FloatSignal($current)"
}

internal class DoubleSignalNode(
    initial: Double,
    private val ownedWrite: Boolean,
    override val immediate: Boolean = false,
    private val external: Boolean = false,
) : StagedSignal, DoubleSignal {
    override var subsHead: Link? = null
    override var subsTail: Link? = null
    override var version: Int = 0
        private set

    private var current: Double = initial

    init {
        inspectSignalCreated(this)
    }

    override var doubleValue: Double
        get() {
            trackRead(this)
            return readDouble()
        }
        set(value) = writeDouble(value)

    override fun peekDouble(): Double = readDouble()

    override fun setDouble(value: Double) = writeDouble(value)

    override fun updateDouble(transform: (Double) -> Double) =
        writeDouble(transform(peekLatestDouble()))

    private fun readDouble(): Double {
        val tx = Runtime.currentAction
        if (tx != null && Runtime.view !== View.Authoritative) {
            val staged = tx.stagedValue(this)
            if (staged !== NoValue) return staged as Double
        }
        if (Runtime.view === View.Committed) {
            if (Runtime.handlerWrites?.contains(this) == true) return current
            val c = committedValueOf(this)
            return if (c === NoValue) current else c as Double
        }
        return current
    }

    private fun peekLatestDouble(): Double {
        val tx = Runtime.currentAction ?: return current
        val staged = tx.stagedValue(this)
        return if (staged === NoValue) current else staged as Double
    }

    private fun writeDouble(newValue: Double) {
        val tx = Runtime.currentAction
        if (tx != null && !external) {
            tx.staged[this] = newValue
            return
        }
        writeCommittedDouble(newValue)
    }

    private fun writeCommittedDouble(newValue: Double) {
        checkWriteAllowed(ownedWrite)
        Runtime.handlerWrites?.add(this)
        if (current.compareTo(newValue) == 0)
            return // Float.equals semantics: NaN == NaN, -0 != +0, like signal<T>()
        val prev = current
        recordOld(this, prev)
        current = newValue
        version++
        Runtime.globalVersion++
        inspectSignalWrite(this, { prev }, { newValue })
        notifySubscribers(this)
        Runtime.requestFlush()
    }

    override fun writeCommitted(value: Any?) = writeCommittedDouble(value as Double)

    override fun bringUpToDate() {}

    override fun onFirstSubscriber() {}

    override fun onLastSubscriberRemoved() {}

    override fun toString(): String = "DoubleSignal($current)"
}

internal class BooleanSignalNode(
    initial: Boolean,
    private val ownedWrite: Boolean,
    override val immediate: Boolean = false,
    private val external: Boolean = false,
) : StagedSignal, BooleanSignal {
    override var subsHead: Link? = null
    override var subsTail: Link? = null
    override var version: Int = 0
        private set

    private var current: Boolean = initial

    init {
        inspectSignalCreated(this)
    }

    override var booleanValue: Boolean
        get() {
            trackRead(this)
            return readBoolean()
        }
        set(value) = writeBoolean(value)

    override fun peekBoolean(): Boolean = readBoolean()

    override fun setBoolean(value: Boolean) = writeBoolean(value)

    override fun updateBoolean(transform: (Boolean) -> Boolean) =
        writeBoolean(transform(peekLatestBoolean()))

    private fun readBoolean(): Boolean {
        val tx = Runtime.currentAction
        if (tx != null && Runtime.view !== View.Authoritative) {
            val staged = tx.stagedValue(this)
            if (staged !== NoValue) return staged as Boolean
        }
        if (Runtime.view === View.Committed) {
            if (Runtime.handlerWrites?.contains(this) == true) return current
            val c = committedValueOf(this)
            return if (c === NoValue) current else c as Boolean
        }
        return current
    }

    private fun peekLatestBoolean(): Boolean {
        val tx = Runtime.currentAction ?: return current
        val staged = tx.stagedValue(this)
        return if (staged === NoValue) current else staged as Boolean
    }

    private fun writeBoolean(newValue: Boolean) {
        val tx = Runtime.currentAction
        if (tx != null && !external) {
            tx.staged[this] = newValue
            return
        }
        writeCommittedBoolean(newValue)
    }

    private fun writeCommittedBoolean(newValue: Boolean) {
        checkWriteAllowed(ownedWrite)
        Runtime.handlerWrites?.add(this)
        if (current == newValue) return
        val prev = current
        recordOld(this, prev)
        current = newValue
        version++
        Runtime.globalVersion++
        inspectSignalWrite(this, { prev }, { newValue })
        notifySubscribers(this)
        Runtime.requestFlush()
    }

    override fun writeCommitted(value: Any?) = writeCommittedBoolean(value as Boolean)

    override fun bringUpToDate() {}

    override fun onFirstSubscriber() {}

    override fun onLastSubscriberRemoved() {}

    override fun toString(): String = "BooleanSignal($current)"
}
