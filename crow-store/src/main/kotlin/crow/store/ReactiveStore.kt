package crow.store

import crow.signals.Read
import crow.signals.Signal
import crow.signals.derived
import crow.signals.signal

/**
 * Low-level persistence backend for [ReactiveStore].
 *
 * Implementations persist string key-value pairs atomically on [writeBatch] and return the full
 * persisted map on [readAll]. Unit tests use [InMemoryStoreBackend]; Android apps use
 * `FileStoreBackend` (WAL + CRC32 + async background writer + atomic snapshot compaction).
 */
public interface StoreBackend : AutoCloseable {
    /** Reads all persisted key-value pairs on store startup. */
    public fun readAll(): Map<String, String>

    /** Atomically applies [puts] and [removes] to durable storage. */
    public fun writeBatch(puts: Map<String, String>, removes: Set<String>)

    /** Blocks until any asynchronous pending writes have been durably committed. */
    public fun flush() {}

    /** Flushes pending writes and releases backend resources. */
    override fun close() {
        flush()
    }
}

/**
 * In-memory [StoreBackend] for headless tests and ephemeral sessions.
 *
 * Opening a second [ReactiveStore] against the same [InMemoryStoreBackend] simulates a cold process
 * restart against persisted storage deterministically on the JVM.
 */
public class InMemoryStoreBackend(initial: Map<String, String> = emptyMap()) : StoreBackend {
    private val data = LinkedHashMap<String, String>(initial)

    /**
     * Number of durable [writeBatch] commits executed (useful for asserting transaction batching).
     */
    public var writeCount: Int = 0
        private set

    override fun readAll(): Map<String, String> = LinkedHashMap(data)

    override fun writeBatch(puts: Map<String, String>, removes: Set<String>) {
        if (puts.isEmpty() && removes.isEmpty()) return
        for (k in removes) data.remove(k)
        data.putAll(puts)
        writeCount++
    }

    /** Snapshot of the raw encoded map currently stored. */
    public fun snapshot(): Map<String, String> = LinkedHashMap(data)
}

/**
 * Versioned schema migration executed when opening a [ReactiveStore] whose stored schema version is
 * older than `schemaVersion`.
 *
 * @param fromVersion Schema version before this migration runs (`>= 0`).
 * @param toVersion Schema version after this migration runs (`> fromVersion`).
 * @param migrate Mutates the raw key-value map in place before the store hydrates signals.
 */
public class StoreMigration(
    public val fromVersion: Int,
    public val toVersion: Int,
    public val migrate: (MutableMap<String, String>) -> Unit,
) {
    init {
        require(fromVersion >= 0 && toVersion > fromVersion) {
            "StoreMigration requires 0 <= fromVersion < toVersion (got $fromVersion -> $toVersion)"
        }
    }
}

/**
 * Typed key for a single persisted value inside a [ReactiveStore].
 *
 * @param name Unique storage key name.
 * @param defaultValue Fallback value when the key has never been written (or fails to decode).
 * @param codec Reflection-free [StoreCodec] encoding and decoding [T].
 */
public class StoreKey<T>(
    public val name: String,
    public val defaultValue: T,
    public val codec: StoreCodec<T>,
) {
    init {
        require(name.isNotEmpty() && !name.startsWith(RESERVED_PREFIX)) {
            "Invalid StoreKey name '$name' (cannot be empty or start with '$RESERVED_PREFIX')"
        }
    }

    override fun toString(): String = "StoreKey($name)"
}

/** Factory helpers for common [StoreKey] types. */
public object StoreKeys {
    public fun string(name: String, default: String = ""): StoreKey<String> =
        StoreKey(name, default, StoreCodecs.StringCodec)

    public fun int(name: String, default: Int = 0): StoreKey<Int> =
        StoreKey(name, default, StoreCodecs.IntCodec)

    public fun long(name: String, default: Long = 0L): StoreKey<Long> =
        StoreKey(name, default, StoreCodecs.LongCodec)

    public fun float(name: String, default: Float = 0f): StoreKey<Float> =
        StoreKey(name, default, StoreCodecs.FloatCodec)

    public fun double(name: String, default: Double = 0.0): StoreKey<Double> =
        StoreKey(name, default, StoreCodecs.DoubleCodec)

    public fun boolean(name: String, default: Boolean = false): StoreKey<Boolean> =
        StoreKey(name, default, StoreCodecs.BooleanCodec)

    public fun <E : Enum<E>> enum(name: String, entries: List<E>, default: E): StoreKey<E> =
        StoreKey(name, default, StoreCodecs.enum(entries, default))

    public fun <T> list(
        name: String,
        elementCodec: StoreCodec<T>,
        default: List<T> = emptyList(),
    ): StoreKey<List<T>> = StoreKey(name, default, StoreCodecs.list(elementCodec))

    public fun <T> custom(name: String, default: T, codec: StoreCodec<T>): StoreKey<T> =
        StoreKey(name, default, codec)
}

/**
 * O(1) reactive secondary index over a [StoreCollection].
 *
 * Each distinct bucket key [K] gets its own fine-grained [Read] signal: mutating a document in
 * bucket `A` only wakes observers reading bucket `A` (never observers of bucket `B`), beating
 * Room's table-level query invalidation.
 */
public class StoreIndex<K, T>
internal constructor(
    private val keyOf: (T) -> K,
    initialItems: List<T>,
) {
    private val buckets = HashMap<K, ArrayList<T>>()
    private val bucketSignals = HashMap<K, Signal<List<T>>>()

    init {
        rebuild(initialItems)
    }

    /** Returns a fine-grained reactive [Read] of all documents currently matching [key]. */
    public fun get(key: K): Read<List<T>> =
        bucketSignals.getOrPut(key) { signal(buckets[key]?.toList() ?: emptyList()) }

    /** Returns a fine-grained reactive count of documents matching [key]. */
    public fun count(key: K): Read<Int> {
        val bucket = get(key)
        return derived { bucket.value.size }
    }

    internal fun onUpsert(old: T?, next: T, prepend: Boolean) {
        val nextKey = keyOf(next)
        if (old == null) {
            val list = buckets.getOrPut(nextKey) { ArrayList() }
            if (prepend) list.add(0, next) else list.add(next)
            notifyBucket(nextKey)
            return
        }
        val oldKey = keyOf(old)
        if (oldKey == nextKey) {
            val list = buckets.getOrPut(nextKey) { ArrayList() }
            val idx = list.indexOf(old)
            if (idx >= 0) list[idx] = next else list.add(next)
            notifyBucket(nextKey)
        } else {
            buckets[oldKey]?.remove(old)
            if (buckets[oldKey]?.isEmpty() == true) buckets.remove(oldKey)
            notifyBucket(oldKey)

            val list = buckets.getOrPut(nextKey) { ArrayList() }
            if (prepend) list.add(0, next) else list.add(next)
            notifyBucket(nextKey)
        }
    }

    internal fun onUpsertOrdered(old: T?, next: T, orderedAll: List<T>, orderChanged: Boolean) {
        val nextKey = keyOf(next)
        if (old != null) {
            val oldKey = keyOf(old)
            if (oldKey != nextKey) {
                buckets[oldKey]?.remove(old)
                if (buckets[oldKey]?.isEmpty() == true) buckets.remove(oldKey)
                notifyBucket(oldKey)
            } else if (!orderChanged) {
                val list = buckets.getOrPut(nextKey) { ArrayList() }
                val idx = list.indexOf(old)
                if (idx >= 0) list[idx] = next else list.add(next)
                notifyBucket(nextKey)
                return
            }
        }
        val rebuilt = ArrayList<T>()
        for (item in orderedAll) {
            if (keyOf(item) == nextKey) rebuilt.add(item)
        }
        buckets[nextKey] = rebuilt
        notifyBucket(nextKey)
    }

    internal fun onDelete(removed: T) {
        val k = keyOf(removed)
        val list = buckets[k] ?: return
        if (list.remove(removed)) {
            if (list.isEmpty()) buckets.remove(k)
            notifyBucket(k)
        }
    }

    internal fun rebuild(all: List<T>) {
        val affected = LinkedHashSet<K>(buckets.keys)
        buckets.clear()
        for (item in all) {
            val k = keyOf(item)
            buckets.getOrPut(k) { ArrayList() }.add(item)
            affected += k
        }
        for (k in affected) notifyBucket(k)
    }

    private fun notifyBucket(key: K) {
        bucketSignals[key]?.set(buckets[key]?.toList() ?: emptyList())
    }
}

/**
 * Reactive, persisted ordered collection of typed documents inside a [ReactiveStore].
 *
 * Each document is stored under its own key (`"<collection>/<id>"`) alongside an ordered ID index
 * (`"<collection>/__order__"`), so updating a single item persists only that document while:
 * - [items] updates reactively for full-list readers,
 * - [observe] notifies **only** the edited document's observers, and
 * - [index] maintains O(1) per-bucket reactive secondary indexes.
 */
public class StoreCollection<T>
internal constructor(
    private val store: ReactiveStore,
    private val name: String,
    private val idOf: (T) -> String,
    private val codec: StoreCodec<T>,
    initial: List<T>,
) {
    private val orderKey = "$name/__order__"
    private val prefix = "$name/"
    private val listSignal: Signal<List<T>>
    private val itemById = HashMap<String, T>()
    private val docSignals = HashMap<String, Signal<T?>>()
    private val indexes = HashMap<String, StoreIndex<*, T>>()

    /** Reactive ordered list of all documents currently in this collection. */
    public val items: Read<List<T>>
        get() = listSignal

    init {
        val rawOrder = store.rawGet(orderKey)
        val loaded: List<T> =
            if (rawOrder == null) {
                if (initial.isNotEmpty()) {
                    val puts = LinkedHashMap<String, String>(initial.size + 1)
                    val ids = ArrayList<String>(initial.size)
                    for (item in initial) {
                        val id = idOf(item)
                        ids += id
                        puts["$prefix$id"] = codec.encode(item)
                    }
                    puts[orderKey] = StoreCodecs.packFields(ids)
                    store.stageRawBatch(puts, emptySet())
                }
                initial
            } else {
                val ids = runCatching {
                    StoreCodecs.unpackFields(rawOrder)
                }.getOrDefault(emptyList())
                ids.mapNotNull { id ->
                    val raw = store.rawGet("$prefix$id") ?: return@mapNotNull null
                    runCatching { codec.decode(raw) }.getOrNull()
                }
            }
        for (item in loaded) itemById[idOf(item)] = item
        listSignal = signal(loaded)
    }

    /**
     * Returns a fine-grained reactive [Read] for a single document [id].
     *
     * Unlike reading [items] (which re-runs whenever any document changes), observers of
     * `observe(id)` only re-run when document [id] itself is inserted, modified, or deleted.
     */
    public fun observe(id: String): Read<T?> = docSignals.getOrPut(id) { signal(itemById[id]) }

    /**
     * Registers or returns an O(1) reactive secondary index keyed by [keyOf].
     *
     * Updates to documents in other buckets never notify observers of an unaffected bucket.
     */
    @Suppress("UNCHECKED_CAST") // Index name uniquely identifies its bucket key type K.
    public fun <K> index(name: String, keyOf: (T) -> K): StoreIndex<K, T> {
        val existing = indexes[name]
        if (existing != null) return existing as StoreIndex<K, T>
        return StoreIndex(keyOf, listSignal.peek()).also { indexes[name] = it }
    }

    /** Returns the document with [id], or `null` if absent. Tracked fine-grained via [observe]. */
    public fun byId(id: String): T? = observe(id).value

    /**
     * Inserts or updates [item]. When inserting a new item, prepends it if [prepend] is `true`
     * (useful for reverse-chronological journals) or appends it when `false`.
     */
    public fun upsert(item: T, prepend: Boolean = false) {
        store.recordCollectionUndo(this)
        val id = idOf(item)
        val old = itemById[id]
        val current = listSignal.peek()
        val existingIdx = if (old != null) current.indexOfFirst { idOf(it) == id } else -1
        val next = ArrayList<T>(current.size + if (existingIdx < 0) 1 else 0)
        val puts = LinkedHashMap<String, String>(2)
        if (existingIdx >= 0) {
            next.addAll(current)
            next[existingIdx] = item
            // Only the single document key changed; order index stays untouched.
            puts["$prefix$id"] = codec.encode(item)
        } else {
            if (prepend) {
                next.add(item)
                next.addAll(current)
            } else {
                next.addAll(current)
                next.add(item)
            }
            puts["$prefix$id"] = codec.encode(item)
            puts[orderKey] = StoreCodecs.packFields(next.map(idOf))
        }
        store.stageRawBatch(puts, emptySet())
        itemById[id] = item
        docSignals[id]?.set(item)
        for (idx in indexes.values) idx.onUpsert(old, item, prepend)
        listSignal.value = next
    }

    /**
     * Inserts or updates [item] and places it at [index] in the collection order (moving it there
     * if a document with the same id already exists).
     *
     * Use this instead of [replaceAll] when maintaining a sorted or manually ordered collection:
     * only the modified document and the order index are written to the backend (or only the
     * document if its position did not change), unrelated [observe] signals are not notified, and
     * only affected [StoreIndex] buckets update.
     *
     * @param index Zero-based target position (`0..size`). When moving an existing document, an
     *   [index] equal to the current size places it at the end (`size - 1`).
     * @throws IllegalArgumentException if [index] is negative or greater than the current size.
     */
    public fun upsertAt(item: T, index: Int) {
        val current = listSignal.peek()
        require(index in 0..current.size) {
            "Index $index out of bounds for collection '$name' of size ${current.size}"
        }
        store.recordCollectionUndo(this)
        val id = idOf(item)
        val old = itemById[id]
        val existingIdx = if (old != null) current.indexOfFirst { idOf(it) == id } else -1
        val targetIdx = if (existingIdx >= 0) index.coerceAtMost(current.size - 1) else index
        val orderChanged = existingIdx < 0 || existingIdx != targetIdx
        val next = ArrayList<T>(current.size + if (existingIdx < 0) 1 else 0)
        if (!orderChanged) {
            next.addAll(current)
            next[existingIdx] = item
        } else {
            for (i in current.indices) {
                if (i != existingIdx) next.add(current[i])
            }
            next.add(targetIdx, item)
        }
        val puts = LinkedHashMap<String, String>(2)
        puts["$prefix$id"] = codec.encode(item)
        if (orderChanged) {
            puts[orderKey] = StoreCodecs.packFields(next.map(idOf))
        }
        store.stageRawBatch(puts, emptySet())
        itemById[id] = item
        docSignals[id]?.set(item)
        for (idx in indexes.values) idx.onUpsertOrdered(old, item, next, orderChanged)
        listSignal.value = next
    }

    /** Removes the document with [id] (no-op if not present). */
    public fun delete(id: String) {
        val removed = itemById[id] ?: return
        store.recordCollectionUndo(this)
        val current = listSignal.peek()
        val next = current.filterNot { idOf(it) == id }
        val puts = mapOf(orderKey to StoreCodecs.packFields(next.map(idOf)))
        val removes = setOf("$prefix$id")
        store.stageRawBatch(puts, removes)
        itemById.remove(id)
        docSignals[id]?.set(null)
        for (idx in indexes.values) idx.onDelete(removed)
        listSignal.value = next
    }

    /** Replaces the entire collection atomically with [nextItems]. */
    public fun replaceAll(nextItems: List<T>) {
        store.recordCollectionUndo(this)
        val currentIds = itemById.keys.toSet()
        val nextIds = nextItems.map(idOf)
        val nextIdSet = nextIds.toSet()
        val removes = currentIds.filterNot { it in nextIdSet }.map { "$prefix$it" }.toSet()
        val puts = LinkedHashMap<String, String>(nextItems.size + 1)
        for (item in nextItems) {
            puts["$prefix${idOf(item)}"] = codec.encode(item)
        }
        puts[orderKey] = StoreCodecs.packFields(nextIds)
        store.stageRawBatch(puts, removes)
        applySnapshotInMemory(nextItems.toList())
    }

    internal fun reloadFromRaw() {
        val rawOrder = store.rawGet(orderKey)
        if (rawOrder == null) {
            applySnapshotInMemory(emptyList())
            return
        }
        val ids = runCatching { StoreCodecs.unpackFields(rawOrder) }.getOrDefault(emptyList())
        val loaded = ids.mapNotNull { id ->
            val raw = store.rawGet("$prefix$id") ?: return@mapNotNull null
            runCatching { codec.decode(raw) }.getOrNull()
        }
        applySnapshotInMemory(loaded)
    }

    private fun applySnapshotInMemory(nextItems: List<T>) {
        val touchedIds = LinkedHashSet<String>(itemById.keys)
        itemById.clear()
        for (item in nextItems) {
            val id = idOf(item)
            itemById[id] = item
            touchedIds += id
        }
        for (id in touchedIds) {
            docSignals[id]?.set(itemById[id])
        }
        for (idx in indexes.values) idx.rebuild(nextItems)
        listSignal.value = nextItems
    }
}

/**
 * Reactive local store whose keys and document collections are fine-grained `crow-signals`
 * [Signal]s backed by durable storage ([StoreBackend]).
 *
 * - Reading `store.state(Key).value` (or `var x by store.state(Key)`), `collection.observe(id)`, or
 *   `index.get(bucket)` is synchronous, O(1), and fine-grained.
 * - Writing updates signals immediately and persists durably; wrap multiple writes in [transaction]
 *   for atomic commits with automatic rollback of both in-memory signals and staged storage writes
 *   if an exception is thrown.
 * - Supports ordered schema migrations via [schemaVersion] and [migrations].
 */
public class ReactiveStore(
    private val backend: StoreBackend,
    public val schemaVersion: Int = 1,
    migrations: List<StoreMigration> = emptyList(),
) : AutoCloseable {
    private val raw = LinkedHashMap<String, String>()
    private val stateSignals = HashMap<String, BoundSignal<*>>()
    private val collections = HashMap<String, StoreCollection<*>>()
    private val migrations: List<StoreMigration> = migrations.toList()

    private var txDepth: Int = 0
    private val stagedPuts = LinkedHashMap<String, String>()
    private val stagedRemoves = LinkedHashSet<String>()
    private val txUndoRaw = LinkedHashMap<String, String?>()
    private val txUndoSignals = LinkedHashSet<BoundSignal<*>>()
    private val txUndoCollections = LinkedHashSet<StoreCollection<*>>()

    init {
        require(schemaVersion >= 1) { "schemaVersion must be >= 1 (got $schemaVersion)" }
        raw.putAll(backend.readAll())
        runMigrationsIfNeeded(migrations)
    }

    /**
     * Returns a persistent reactive [Signal] bound to [key]. Multiple calls for the same key name
     * return the same live signal instance so all readers and writers stay synchronized.
     */
    @Suppress("UNCHECKED_CAST") // StoreKey<T> uniquely defines the type bound to key.name.
    public fun <T> state(key: StoreKey<T>): Signal<T> {
        val existing = stateSignals[key.name]
        if (existing != null) return existing as Signal<T>
        val initial = decodeOrDefault(key)
        val bound = BoundSignal(key, signal(initial), this)
        stateSignals[key.name] = bound
        return bound
    }

    /** Reads the current value of [key] reactively. */
    public fun <T> get(key: StoreKey<T>): T = state(key).value

    /** Updates [key] to [value] reactively and persists it. */
    public fun <T> set(key: StoreKey<T>, value: T) {
        state(key).value = value
    }

    /** Removes [key] from persistent storage and resets its signal to [StoreKey.defaultValue]. */
    public fun <T> remove(key: StoreKey<T>) {
        @Suppress("UNCHECKED_CAST") val bound = stateSignals[key.name] as? BoundSignal<T>
        if (bound != null) recordSignalUndo(bound)
        stageRawBatch(emptyMap(), setOf(key.name))
        bound?.setInternal(key.defaultValue)
    }

    /** Clears all persisted user keys and resets active signals and collections to defaults. */
    public fun clear() {
        val toRemove = raw.keys.filterNot { it == VERSION_KEY }.toSet()
        transaction {
            for (bound in stateSignals.values) recordSignalUndo(bound)
            for (col in collections.values) recordCollectionUndo(col)
            stageRawBatch(emptyMap(), toRemove)
            for (bound in stateSignals.values) bound.resetToDefault()
            for (col in collections.values) col.reloadFromRaw()
        }
    }

    /**
     * Executes [block] atomically:
     * - On normal completion, commits every staged put/remove in **one** [StoreBackend.writeBatch].
     * - If [block] throws, rolls back **both** staged backend writes and every mutated in-memory
     *   signal and collection back to its pre-transaction state before rethrowing.
     *
     * Nested transactions coalesce into the outermost transaction.
     */
    public fun transaction(block: () -> Unit) {
        txDepth++
        var ok = false
        try {
            block()
            ok = true
        } finally {
            txDepth--
            if (txDepth == 0) {
                if (ok) {
                    clearTxUndo()
                    flushStaged()
                } else {
                    rollbackTransaction()
                }
            }
        }
    }

    /**
     * Opens or returns a named reactive document collection backed by per-document keys in this
     * store. [initial] seeds the collection ONLY when the collection has never been persisted yet.
     */
    @Suppress("UNCHECKED_CAST") // Collection name uniquely defines its document type T.
    public fun <T> collection(
        name: String,
        idOf: (T) -> String,
        codec: StoreCodec<T>,
        initial: List<T> = emptyList(),
    ): StoreCollection<T> {
        require(name.isNotEmpty() && !name.startsWith(RESERVED_PREFIX) && '/' !in name) {
            "Invalid collection name '$name'"
        }
        val existing = collections[name]
        if (existing != null) return existing as StoreCollection<T>
        val created = StoreCollection(this, name, idOf, codec, initial)
        collections[name] = created
        return created
    }

    /** Creates a tracked derived query over this store. */
    public fun <R> query(compute: () -> R): Read<R> = derived(compute = compute)

    /** Blocks until any asynchronous pending disk writes have been durably committed. */
    public fun flushDisk() {
        backend.flush()
    }

    /** Flushes pending disk writes and closes the underlying [StoreBackend]. */
    override fun close() {
        backend.close()
    }

    internal fun rawGet(key: String): String? = raw[key]

    internal fun exportRawSnapshot(): Map<String, String> = LinkedHashMap(raw)

    internal fun importRawSnapshot(snapshot: Map<String, String>) {
        val candidate = LinkedHashMap(snapshot)
        val importedVersion = candidate[VERSION_KEY]?.toIntOrNull() ?: 0
        if (importedVersion > schemaVersion) {
            throw StoreArchiveException(
                "Cannot import store snapshot with schema v$importedVersion into v$schemaVersion store"
            )
        }
        if (importedVersion < schemaVersion && candidate.isNotEmpty()) {
            var current = importedVersion
            while (current < schemaVersion) {
                val step =
                    migrations
                        .filter { it.fromVersion == current && it.toVersion <= schemaVersion }
                        .maxByOrNull { it.toVersion } ?: break
                step.migrate(candidate)
                current = step.toVersion
            }
        }
        candidate[VERSION_KEY] = schemaVersion.toString()
        val toRemove = raw.keys.filterNot { it in candidate }.toSet()
        transaction {
            for (bound in stateSignals.values) recordSignalUndo(bound)
            for (col in collections.values) recordCollectionUndo(col)
            stageRawBatch(candidate, toRemove)
            for (bound in stateSignals.values) bound.reloadFromRaw()
            for (col in collections.values) col.reloadFromRaw()
        }
    }

    internal fun recordCollectionUndo(col: StoreCollection<*>) {
        if (txDepth > 0) txUndoCollections += col
    }

    private fun recordSignalUndo(bound: BoundSignal<*>) {
        if (txDepth > 0) txUndoSignals += bound
    }

    internal fun stageRawBatch(puts: Map<String, String>, removes: Set<String>) {
        if (puts.isEmpty() && removes.isEmpty()) return
        if (txDepth > 0) {
            for (k in removes) if (k !in txUndoRaw) txUndoRaw[k] = raw[k]
            for (k in puts.keys) if (k !in txUndoRaw) txUndoRaw[k] = raw[k]
        }
        for (k in removes) raw.remove(k)
        raw.putAll(puts)
        if (txDepth > 0) {
            for (k in removes) {
                stagedPuts.remove(k)
                stagedRemoves.add(k)
            }
            for ((k, v) in puts) {
                stagedRemoves.remove(k)
                stagedPuts[k] = v
            }
        } else {
            backend.writeBatch(puts, removes)
        }
    }

    private fun flushStaged() {
        if (stagedPuts.isEmpty() && stagedRemoves.isEmpty()) return
        val puts = LinkedHashMap(stagedPuts)
        val removes = LinkedHashSet(stagedRemoves)
        stagedPuts.clear()
        stagedRemoves.clear()
        backend.writeBatch(puts, removes)
    }

    private fun rollbackTransaction() {
        stagedPuts.clear()
        stagedRemoves.clear()
        for ((k, prev) in txUndoRaw) {
            if (prev == null) raw.remove(k) else raw[k] = prev
        }
        for (sig in txUndoSignals) sig.reloadFromRaw()
        for (col in txUndoCollections) col.reloadFromRaw()
        clearTxUndo()
    }

    private fun clearTxUndo() {
        txUndoRaw.clear()
        txUndoSignals.clear()
        txUndoCollections.clear()
    }

    internal fun <T> decodeOrDefault(key: StoreKey<T>): T {
        val encoded = raw[key.name] ?: return key.defaultValue
        return runCatching { key.codec.decode(encoded) }.getOrDefault(key.defaultValue)
    }

    private fun runMigrationsIfNeeded(migrations: List<StoreMigration>) {
        val storedVersion = raw[VERSION_KEY]?.toIntOrNull() ?: 0
        if (storedVersion == schemaVersion) return
        if (storedVersion == 0 && raw.isEmpty()) {
            raw[VERSION_KEY] = schemaVersion.toString()
            backend.writeBatch(mapOf(VERSION_KEY to schemaVersion.toString()), emptySet())
            return
        }
        if (storedVersion > schemaVersion) {
            throw IllegalStateException(
                "Cannot downgrade ReactiveStore from schema v$storedVersion to v$schemaVersion"
            )
        }
        val before = LinkedHashMap(raw)
        var current = storedVersion
        while (current < schemaVersion) {
            val step =
                migrations
                    .filter { it.fromVersion == current && it.toVersion <= schemaVersion }
                    .maxByOrNull { it.toVersion } ?: break
            step.migrate(raw)
            current = step.toVersion
        }
        raw[VERSION_KEY] = schemaVersion.toString()
        val puts = LinkedHashMap<String, String>()
        val removes = LinkedHashSet<String>()
        for (k in before.keys) if (k !in raw) removes += k
        for ((k, v) in raw) if (before[k] != v) puts[k] = v
        if (puts.isNotEmpty() || removes.isNotEmpty()) {
            backend.writeBatch(puts, removes)
        }
    }

    private class BoundSignal<T>(
        private val key: StoreKey<T>,
        private val inner: Signal<T>,
        private val store: ReactiveStore,
    ) : Signal<T> {
        override var value: T
            get() = inner.value
            set(next) {
                set(next)
            }

        override fun peek(): T = inner.peek()

        override fun set(value: T) {
            store.recordSignalUndo(this)
            val encoded = key.codec.encode(value)
            store.stageRawBatch(mapOf(key.name to encoded), emptySet())
            inner.set(value)
        }

        override fun update(transform: (T) -> T) {
            set(transform(inner.peek()))
        }

        fun setInternal(next: T) {
            inner.set(next)
        }

        fun resetToDefault() {
            inner.set(key.defaultValue)
        }

        fun reloadFromRaw() {
            inner.set(store.decodeOrDefault(key))
        }
    }
}

private const val RESERVED_PREFIX: String = "__crow_store_"
private const val VERSION_KEY: String = "__crow_store_version__"
