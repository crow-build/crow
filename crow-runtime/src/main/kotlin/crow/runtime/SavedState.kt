package crow.runtime

import crow.signals.Context
import crow.signals.Signal
import crow.signals.contextOf
import crow.signals.onCleanup
import crow.signals.signal
import crow.signals.untrack

/**
 * Converts a value of a type [SavedCodec] cannot store directly into a savable representation (a
 * primitive, `String`, `ByteArray`, or `List`/`Set`/`Map` of those) and back (RFC §14.2).
 *
 * ```
 * val PointSaver = Saver<Point>(
 *     save = { listOf(it.x, it.y) },
 *     restore = { (it as List<*>).let { l -> Point(l[0] as Int, l[1] as Int) } },
 * )
 * ```
 *
 * @param save Converts a live value of type [T] into a [SavedCodec]-encodable value.
 * @param restore Reconstructs a value of type [T] from the decoded representation returned by
 *   [SavedCodec.decode].
 */
public class Saver<T>(public val save: (T) -> Any?, public val restore: (Any?) -> T)

/**
 * The saved values of one host (RFC §14.2): state that survives process death.
 *
 * A value is registered under a structural key when [savedState], [savedBackStack], or [savedEntry]
 * is called, re-encoded when the host calls [save], and unregistered when its owning
 * [crow.signals.Owner] is disposed (a covered screen is dormant, not disposed, so it keeps its
 * saved values). Values restored from a previous process wait here until code with their key claims
 * them; each restored entry is claimed at most once.
 *
 * Platform hosts own one registry, pass restored entries into the constructor, and call [save] when
 * the OS persists instance state (Android's `onSaveInstanceState`). Confined to the UI/graph
 * thread.
 *
 * @param restored Key-to-encoded-bytes map restored from a previous process.
 * @param restoredPriority Subset of keys in `restored` that were marked as [priorityKeys] when
 *   saved.
 */
public class SavedStateRegistry(
    restored: Map<String, ByteArray> = emptyMap(),
    restoredPriority: Set<String> = emptySet(),
) {
    private val waiting = HashMap(restored)
    private val live = LinkedHashMap<String, Entry<*>>()
    private val priority = HashSet<String>(restoredPriority)
    private val clearListeners = ArrayList<() -> Unit>(1)
    private val containers = ArrayList<SavedItems>(2)

    /**
     * Keys a host should keep in its fastest, most reliable store when state is large (Android's
     * `Bundle` before any disk spill): back stacks. Restoring a stack without some of its screens'
     * values degrades gracefully; restoring screens without their stack doesn't.
     */
    public val priorityKeys: Set<String>
        get() = priority.toSet()

    /**
     * Calls [listener] when [clear] runs (a host deletes what it stored on disk); call the result
     * to stop.
     */
    public fun addClearListener(listener: () -> Unit): () -> Unit {
        clearListeners += listener
        return { clearListeners.remove(listener) }
    }

    private class Entry<T>(val read: () -> T, val saver: Saver<T>?) {
        fun encode(): ByteArray {
            val value = read()
            return SavedCodec.encode(if (saver != null) saver.save(value) else value)
        }
    }

    /** Keys restored from a previous process that nothing has claimed yet. */
    public val unclaimedKeys: Set<String>
        get() =
            if (containers.all { it.kept.isEmpty() }) waiting.keys
            else containers.flatMapTo(HashSet(waiting.keys)) { it.kept.keys }

    /** Keys currently registered by live code. */
    public val liveKeys: Set<String>
        get() = live.keys

    /**
     * Claims [key]'s restored value (decoded through [saver] when given), or null when there is
     * none. Each restored value is claimed at most once.
     */
    internal fun <T> claim(key: String, saver: Saver<T>?): Restored<T>? {
        val bytes = waiting.remove(key) ?: claimKept(key) ?: return null
        // One value that no longer decodes (its type changed in an update) falls back to its
        // initial value instead of failing the whole restore.
        return try {
            val raw = SavedCodec.decode(bytes)
            @Suppress("UNCHECKED_CAST") // the value was saved by the same declaration with this key
            Restored(if (saver != null) saver.restore(raw) else raw as T)
        } catch (e: RuntimeException) {
            null
        }
    }

    private fun claimKept(key: String): ByteArray? {
        for (i in containers.indices) {
            val c = containers[i]
            if (c.kept.isNotEmpty() && key.startsWith(c.prefix)) c.kept.remove(key)?.let { return it }
        }
        return null
    }

    /** Registers a container under [parent]'s prefix, taking over the values restored for it. */
    internal fun openItems(parent: String): SavedItems {
        val base = if (parent.isEmpty()) "@" else "$parent/@"
        var n = 0
        while (containers.any { it.prefix == base + n }) n++
        val items = SavedItems(this, base + n)
        moveTo(items.kept, items.prefix + "/")
        containers += items
        return items
    }

    internal fun closeItems(items: SavedItems) {
        containers.remove(items)
    }

    /** Moves the values waiting under [prefix], here or in an outer container, to [target]. */
    private fun moveTo(target: HashMap<String, ByteArray>, prefix: String) {
        fun take(from: HashMap<String, ByteArray>) {
            if (from.isEmpty()) return
            val iterator = from.entries.iterator()
            while (iterator.hasNext()) {
                val (key, bytes) = iterator.next()
                if (!key.startsWith(prefix)) continue
                target[key] = bytes
                iterator.remove()
            }
        }
        take(waiting)
        for (c in containers) take(c.kept)
    }

    /**
     * Copies the values under [prefix], those of mounted code and those containers inside it keep, to
     * [target]. Returns whether there were any.
     */
    internal fun copyTo(
        target: HashMap<String, ByteArray>,
        prefix: String,
        except: SavedItems? = null,
    ): Boolean {
        var any = false
        for (c in containers) {
            if (c === except || c.kept.isEmpty()) continue
            for ((key, bytes) in c.kept) {
                if (!key.startsWith(prefix)) continue
                target[key] = bytes
                any = true
            }
        }
        if (live.isEmpty()) return any
        for ((key, entry) in live) {
            if (!key.startsWith(prefix)) continue
            target[key] = untrack { entry.encode() }
            any = true
        }
        return any
    }

    /**
     * Keeps the live values under [prefix] as if restored from a previous process, for UI being
     * unmounted while its entry stays (a screen deeper than `keepAlive`, an evicted tab): its next
     * mount claims them back, and [dropUnclaimed] forgets them if the entry leaves first. Call it
     * before disposing that UI's owner.
     */
    internal fun park(prefix: String) {
        copyTo(waiting, prefix)
    }

    /** Drops restored values under [prefix] that nobody claimed (their screen left the stack). */
    internal fun dropUnclaimed(prefix: String) {
        waiting.keys.removeAll { it.startsWith(prefix) }
        for (c in containers) c.kept.keys.removeAll { it.startsWith(prefix) }
    }

    /**
     * Forgets everything saved, restored or live (logout, an account switch): nothing of the
     * previous state survives the next process death.
     */
    public fun clear() {
        waiting.clear()
        for (c in containers) c.kept.clear()
        live.clear()
        priority.clear()
        for (l in clearListeners.toTypedArray()) l()
    }

    internal fun <T> register(
        key: String,
        read: () -> T,
        saver: Saver<T>?,
        isPriority: Boolean = false,
    ) {
        check(key !in live) {
            "Two saved values share the key \"$key\": give one a different name or wrap it in savedKey(...)"
        }
        live[key] = Entry(read, saver)
        if (isPriority) priority += key
    }

    internal fun unregister(key: String) {
        live.remove(key)
        if (key !in waiting && containers.none { key in it.kept }) priority.remove(key)
    }

    /**
     * Encodes every live value (on the thread that owns the UI) and returns them with the restored
     * values nothing claimed yet, so an app update that moved a screen doesn't lose them early.
     */
    public fun save(): Map<String, ByteArray> {
        val out = HashMap<String, ByteArray>(waiting.size + live.size)
        out.putAll(waiting)
        for (c in containers) out.putAll(c.kept)
        for ((key, entry) in live) out[key] = untrack { entry.encode() }
        return out
    }

    internal class Restored<T>(val value: T)
}

/**
 * Saves what [save] returns under [key] (scoped like `savedState`) and returns what was restored
 * for it from a previous process, or null: for libraries that keep state of their own, such as a
 * router saving its stacks. [save] runs when the host saves and must return what the saved-state
 * codec stores (strings, numbers, booleans, byte arrays, lists and maps of them). With [priority],
 * the host keeps it in its most reliable store when state is large (back stacks). The value is
 * unregistered when the calling scope ends.
 */
public fun savedEntry(key: String, priority: Boolean = false, save: () -> Any?): Any? {
    val registry = LocalSavedState.current ?: return null
    val prefix = LocalSavedKeyPrefix.current
    val fullKey = if (prefix.isEmpty()) key else "$prefix/$key"
    val restored = registry.claim<Any?>(fullKey, null)?.value
    registry.register(fullKey, save, null, isPriority = priority)
    onCleanup { registry.unregister(fullKey) }
    return restored
}

/** Saves an enum by its name (the compiler will apply this to enum-typed `savedState` itself). */
public inline fun <reified E : Enum<E>> enumSaver(): Saver<E> =
    Saver(save = { it.name }, restore = { enumValueOf<E>(it as String) })

/** The host's saved-state registry; null where nothing saves (tests, previews). */
public val LocalSavedState: Context<SavedStateRegistry?> = contextOf(null)

/**
 * The structural key prefix of the code below: its nav entry, its row in a `For`, lazy list or pager
 * ([SavedItems]), and [savedKey] blocks.
 */
public val LocalSavedKeyPrefix: Context<String> = contextOf("")

/**
 * Scopes the saved values created in [block] under [name], so two calls of a function that saves
 * state get different keys (`savedKey("from") { CityPicker() }; savedKey("to") { CityPicker() }`).
 */
public inline fun <R> savedKey(name: String, block: () -> R): R {
    val prefix = LocalSavedKeyPrefix.current
    return LocalSavedKeyPrefix(if (prefix.isEmpty()) name else "$prefix/$name", block)
}

/**
 * Creates a [Signal] whose value survives process death (RFC §14.2): behaves like `signal(initial)`
 * while the process lives, and restores its previous value by [key] (scoped under the current
 * [LocalSavedKeyPrefix]) when the host recreates.
 *
 * Directly savable types are primitives (`Boolean`, `Int`, `Long`, `Float`, `Double`), `String`,
 * `ByteArray`, `null`, and `List`/`Set`/`Map` of those. For enums pass `saver = enumSaver()`, and
 * for custom types pass a [Saver]. Where no [LocalSavedState] registry is provided (tests,
 * previews), returns a plain [Signal].
 *
 * **Owner & lifetime:** Must be called on the UI/graph thread inside an active owner when
 * [LocalSavedState] is present; unregisters on owner disposal.
 */
public fun <T> savedState(key: String, initial: T, saver: Saver<T>? = null): Signal<T> =
    savedStateOf(key, saver) { initial }

/**
 * Overload of [savedState] for [Enum] values: automatically saves and restores by enum name via
 * [enumSaver] so callers do not need to pass `saver = enumSaver()` explicitly.
 */
public inline fun <reified E : Enum<E>> savedState(key: String, initial: E): Signal<E> =
    savedState(key, initial, enumSaver())

/**
 * Overload of [savedState] for lazy [Enum] values: automatically saves and restores by enum name
 * via [enumSaver].
 */
public inline fun <reified E : Enum<E>> savedState(
    key: String,
    noinline initial: () -> E,
): Signal<E> = savedState(key, enumSaver(), initial)

/**
 * Overload of [savedState] whose [initial] lambda is evaluated only when no saved value was
 * restored for [key].
 */
public fun <T> savedState(key: String, saver: Saver<T>? = null, initial: () -> T): Signal<T> =
    savedStateOf(key, saver, initial)

/**
 * Creates a process-death-surviving [Signal] with an automatic compiler-assigned key (RFC §14.2):
 * ```kotlin
 * var query by saved("")
 * var count by saved(0)
 * ```
 *
 * When compiled with the Crow compiler plugin, every call site without an explicit [key] receives a
 * collision-free, declaration-scoped key (`"<enclosingFqName>#<name>"`) that stays stable across
 * conditional branches and sibling reorderings (unlike positional slot keys). Callers can pass an
 * explicit [key] to override it, or scope repeated components with [savedKey].
 */
public fun <T> saved(
    initial: T,
    saver: Saver<T>? = null,
    key: String = "",
): Signal<T> {
    val resolved = key.ifEmpty {
        error("crow.runtime.saved() requires either an explicit key or the Crow compiler plugin")
    }
    return savedStateOf(resolved, saver) { initial }
}

/**
 * Overload of [saved] for [Enum] values: automatically saves and restores by enum name via
 * [enumSaver] with a compiler-assigned key.
 */
public inline fun <reified E : Enum<E>> saved(
    initial: E,
    key: String = "",
): Signal<E> = saved(initial, enumSaver(), key)

/**
 * Overload of [saved] whose [initial] lambda is evaluated only when no saved value was restored,
 * with a compiler-assigned key.
 */
public fun <T> saved(
    saver: Saver<T>? = null,
    key: String = "",
    initial: () -> T,
): Signal<T> {
    val resolved = key.ifEmpty {
        error("crow.runtime.saved() requires either an explicit key or the Crow compiler plugin")
    }
    return savedStateOf(resolved, saver, initial)
}

private fun <T> savedStateOf(key: String, saver: Saver<T>?, initial: () -> T): Signal<T> {
    val registry = LocalSavedState.current ?: return signal(initial())
    val prefix = LocalSavedKeyPrefix.current
    val fullKey = if (prefix.isEmpty()) key else "$prefix/$key"
    val restored = registry.claim(fullKey, saver)
    val state = signal(if (restored != null) restored.value else initial())
    registry.register(fullKey, { state.value }, saver)
    onCleanup { registry.unregister(fullKey) }
    return state
}

/**
 * The vault's value encoding: a tag byte, then the payload. Self-contained (no Android
 * Parcel/Bundle streams), compact, and versioned by its first byte so a future format can coexist.
 */
public object SavedCodec {
    private const val VERSION: Byte = 1
    private const val NULL: Byte = 0
    private const val TRUE: Byte = 1
    private const val FALSE: Byte = 2
    private const val INT: Byte = 3
    private const val LONG: Byte = 4
    private const val FLOAT: Byte = 5
    private const val DOUBLE: Byte = 6
    private const val STRING: Byte = 7
    private const val LIST: Byte = 8
    private const val SET: Byte = 9
    private const val MAP: Byte = 10
    private const val BYTES: Byte = 11
    private const val ENUM: Byte = 12

    /**
     * Encodes a savable value tree; throws [IllegalArgumentException] naming the first unsavable
     * value.
     */
    public fun encode(value: Any?): ByteArray {
        val w = Writer()
        w.byte(VERSION)
        write(w, value)
        return w.toByteArray()
    }

    /**
     * Decodes what [encode] wrote. Enums come back as their name (a `Saver` or the compiler maps
     * them back).
     */
    public fun decode(bytes: ByteArray): Any? {
        val r = Reader(bytes)
        require(r.byte() == VERSION) { "Unknown saved-state format" }
        return read(r)
    }

    private fun write(w: Writer, value: Any?) {
        when (value) {
            null -> w.byte(NULL)
            is Boolean -> w.byte(if (value) TRUE else FALSE)
            is Int -> {
                w.byte(INT)
                w.int(value)
            }
            is Long -> {
                w.byte(LONG)
                w.long(value)
            }
            is Float -> {
                w.byte(FLOAT)
                w.int(value.toRawBits())
            }
            is Double -> {
                w.byte(DOUBLE)
                w.long(value.toRawBits())
            }
            is String -> {
                w.byte(STRING)
                w.string(value)
            }
            is Enum<*> -> {
                w.byte(ENUM)
                w.string(value.name)
            }
            is ByteArray -> {
                w.byte(BYTES)
                w.int(value.size)
                w.bytes(value)
            }
            is Set<*> -> {
                w.byte(SET)
                w.int(value.size)
                for (v in value) write(w, v)
            }
            is List<*> -> {
                w.byte(LIST)
                w.int(value.size)
                for (v in value) write(w, v)
            }
            is Map<*, *> -> {
                w.byte(MAP)
                w.int(value.size)
                for ((k, v) in value) {
                    write(w, k)
                    write(w, v)
                }
            }
            else ->
                throw IllegalArgumentException(
                    "Can't save a ${value::class.simpleName}: use a primitive, String, enum, collection of those, or a Saver"
                )
        }
    }

    private fun read(r: Reader): Any? =
        when (val tag = r.byte()) {
            NULL -> null
            TRUE -> true
            FALSE -> false
            INT -> r.int()
            LONG -> r.long()
            FLOAT -> Float.fromBits(r.int())
            DOUBLE -> Double.fromBits(r.long())
            STRING,
            ENUM -> r.string()
            BYTES -> r.bytes(r.int())
            LIST -> List(r.int()) { read(r) }
            SET -> {
                val n = r.int()
                LinkedHashSet<Any?>(n).also { s -> repeat(n) { s += read(r) } }
            }
            MAP -> {
                val n = r.int()
                LinkedHashMap<Any?, Any?>(n).also { m ->
                    repeat(n) {
                        val k = read(r)
                        m[k] = read(r)
                    }
                }
            }
            else -> throw IllegalArgumentException("Corrupt saved state (tag $tag)")
        }

    private class Writer {
        private var buf = ByteArray(64)
        private var size = 0

        private fun ensure(n: Int) {
            if (size + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + n))
        }

        fun byte(b: Byte) {
            ensure(1)
            buf[size++] = b
        }

        fun int(v: Int) {
            ensure(4)
            for (s in 24 downTo 0 step 8) buf[size++] = (v ushr s).toByte()
        }

        fun long(v: Long) {
            ensure(8)
            for (s in 56 downTo 0 step 8) buf[size++] = (v ushr s).toByte()
        }

        fun bytes(b: ByteArray) {
            ensure(b.size)
            b.copyInto(buf, size)
            size += b.size
        }

        fun string(s: String) {
            val b = s.encodeToByteArray()
            int(b.size)
            bytes(b)
        }

        fun toByteArray(): ByteArray = buf.copyOf(size)
    }

    private class Reader(private val buf: ByteArray) {
        private var pos = 0

        fun byte(): Byte = buf[pos++]

        fun int(): Int {
            var v = 0
            repeat(4) { v = (v shl 8) or (buf[pos++].toInt() and 0xFF) }
            return v
        }

        fun long(): Long {
            var v = 0L
            repeat(8) { v = (v shl 8) or (buf[pos++].toLong() and 0xFF) }
            return v
        }

        fun bytes(n: Int): ByteArray = buf.copyOfRange(pos, pos + n).also { pos += n }

        fun string(): String = bytes(int()).decodeToString()
    }
}

/**
 * A [BackStack] that survives process death: its entries come back with the same ids (so each
 * screen's saved values, keyed under its entry, find their screen again) and routes restored
 * through [saver]. Where no host saves, a plain back stack.
 *
 * ```
 * val RouteSaver = Saver<Route>(save = { r -> if (r is Details) listOf("details", r.id) else "home" },
 *     restore = { s -> if (s is List<*>) Details(s[1] as Int) else Home })
 * val stack = savedBackStack("main", Home, RouteSaver)
 * ```
 */
public fun <R : Any> savedBackStack(key: String, initial: R, saver: Saver<R>): BackStack<R> {
    val stack = BackStack(initial)
    val registry = LocalSavedState.current ?: return stack
    val prefix = LocalSavedKeyPrefix.current
    val fullKey = if (prefix.isEmpty()) key else "$prefix/$key"
    stack.savedPrefix = fullKey
    stack.savedRegistry = registry
    registry.claim<Any?>(fullKey, null)?.let { stack.restore(it.value, saver) }
    registry.register(fullKey, { stack.savedForm(saver) }, null, isPriority = true)
    onCleanup { registry.unregister(fullKey) }
    return stack
}
