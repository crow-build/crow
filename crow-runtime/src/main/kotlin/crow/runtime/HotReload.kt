package crow.runtime

import crow.signals.Context
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Owner
import crow.signals.Signal
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.signal
import kotlin.reflect.KClass

/**
 * Metadata annotation emitted by the Crow compiler plugin in dev mode (`hotReload=true`) onto each
 * generated `<Name>$hotBody` function so hot-reload loaders discover exact component keys without
 * fragile JVM-to-Kotlin signature reconstruction.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
public annotation class HotComponent(public val key: String)

/**
 * Reloadable body of a `@Ui` component in dev mode (`hotReload=true`).
 *
 * The stable component shell captures incoming arguments (including live `Prop<T>` getters) and
 * delegates mounting to the current [HotBody] registered in [HotRegistry]. When a file is
 * recompiled, only the [HotBody] implementation is replaced; the parent does not re-run.
 */
public fun interface HotBody {
    /** Mounts this component's UI into [scope] with the captured [args]. */
    public fun mount(args: Array<Any?>, scope: UiScope)
}

/**
 * Metadata bridge implemented by compiler-generated `LocalGraph` classes in dev mode so local
 * signal fields transfer cleanly across hot reloads by declaration name rather than ordinal.
 */
public interface HotLocalStateAccessor {
    /** Declaration names of all compiled local signal slots in this graph. */
    public fun hotSlotNames(): Array<String>

    /** Reads the current value of the slot named [name]. */
    public fun hotReadSlot(name: String): Any?

    /** Writes a hydrated [value] into the slot named [name] if its runtime type is compatible. */
    public fun hotWriteSlot(name: String, value: Any?): Boolean
}

/**
 * Summary returned by [HotRegistry.reload] describing what was updated or rolled back.
 *
 * If mounting any updated [HotBody] throws at runtime, [HotRegistry.reload] transactionally rolls
 * back all updated bodies to their prior working implementations using the same preserved state
 * snapshot, populating [rolledBackKeys] and [error].
 */
public data class HotReloadReport(
    public val reloadedKeys: List<String>,
    public val remountedSlots: Int,
    public val preservedStates: Int,
    public val retainedInstances: Int,
    public val rolledBackKeys: List<String> = emptyList(),
    public val error: Throwable? = null,
) {
    /** `true` when all updated slots mounted cleanly without rolling back. */
    public val succeeded: Boolean
        get() = error == null && rolledBackKeys.isEmpty()
}

internal data class SignalEntry(
    val path: String,
    val signal: Signal<Any?>,
    val initialValue: Any?,
    val typeSignature: String?,
)

internal data class SnapshotSignal(
    val initialValue: Any?,
    val currentValue: Any?,
    val typeSignature: String?,
)

internal class HotSnapshot {
    val signals: HashMap<String, SnapshotSignal> = HashMap()
    val retained: LinkedHashMap<String, Any> = LinkedHashMap()
    val inTransit: MutableSet<Any> = HashSet()
    val claimedRetained: MutableSet<String> = HashSet()
    var hydratedSignals: Int = 0
    var hydratedRetained: Int = 0

    fun resetHydration() {
        hydratedSignals = 0
        hydratedRetained = 0
        claimedRetained.clear()
    }
}

/**
 * Live mounted instance of a hot-reloadable `@Ui` component.
 *
 * Tracks its [UiRegion] anchor, captured [args], parent [Owner] (so `Context`, error boundaries,
 * and dormancy inherit identically across reloads), active child [Owner], parent/child slot
 * hierarchy (for top-down deduplication during reload), and all keyed state declarations mounted
 * inside it.
 */
internal class HotSlot(
    val key: String,
    val instancePath: String,
    val region: UiRegion,
    val args: Array<Any?>,
    val parentOwner: Owner?,
    val parentSlot: HotSlot?,
    val defaultBody: HotBody,
) {
    var childOwner: Owner? = null
    val childSlots: ArrayList<HotSlot> = ArrayList()
    val signals: ArrayList<SignalEntry> = ArrayList()
    val retained: LinkedHashMap<String, Any> = LinkedHashMap()
    val localGraphs: ArrayList<Pair<String, HotLocalStateAccessor>> = ArrayList()
    private val childCounters: HashMap<String, Int> = HashMap()

    fun nextChildPath(childKey: String): String {
        val idx = (childCounters[childKey] ?: 0) + 1
        childCounters[childKey] = idx
        return "$instancePath/$childKey#$idx"
    }

    fun resetCounters() {
        childCounters.clear()
    }

    fun snapshotInto(out: HotSnapshot) {
        for (entry in signals) {
            out.signals[entry.path] =
                SnapshotSignal(
                    initialValue = entry.initialValue,
                    currentValue = entry.signal.peek(),
                    typeSignature = entry.typeSignature,
                )
        }
        for ((path, obj) in retained) {
            out.retained[path] = obj
            out.inTransit.add(obj)
        }
        for ((prefix, lg) in localGraphs) {
            for (name in lg.hotSlotNames()) {
                val value = lg.hotReadSlot(name)
                out.signals["$prefix/$name"] = SnapshotSignal(value, value, null)
            }
        }
        for (child in childSlots) {
            child.snapshotInto(out)
        }
    }
}

/**
 * Crow Live hot-reload registry for Android dev builds and pure-JVM tests.
 *
 * Maintains live [HotSlot] instances, latest compiled [HotBody] factories, interned [Context]
 * identities (so child `ClassLoader` `<clinit>` never breaks context lookup), and transactional
 * state-preserving selective region remounts with automatic rollback on runtime errors.
 */
public object HotRegistry {
    private val bodies: HashMap<String, HotBody> = HashMap()
    private val slotsByKey: LinkedHashMap<String, ArrayList<HotSlot>> = LinkedHashMap()
    private val contextsByFqn: HashMap<String, Context<Any?>> = HashMap()

    private var activeSlot: HotSlot? = null
    private var activeSnapshot: HotSnapshot? = null

    /** Registers or replaces the active [HotBody] for component [key]. */
    public fun registerBody(key: String, body: HotBody) {
        bodies[key] = body
    }

    /** Returns the currently active [HotBody] for [key], or `null` if none was hot-registered. */
    public fun bodyOf(key: String): HotBody? = bodies[key]

    /** Number of currently mounted live hot slots across the app (diagnostic / testing). */
    public val activeSlotCount: Int
        get() = slotsByKey.values.sumOf { it.size }

    /** Keys of all components that currently have at least one mounted live [HotSlot]. */
    public fun activeKeys(): Set<String> = slotsByKey.keys.toSet()

    /**
     * Mounts a hot-reloadable component shell into [scope], anchoring a [UiRegion] and registering
     * a [HotSlot] that can later be selectively remounted with state preserved.
     */
    public fun mount(
        key: String,
        scope: UiScope,
        args: Array<Any?>,
        defaultBody: HotBody,
    ) {
        val region = scope.openRegion()
        val parentOwner = currentOwner()
        val parentSlot = activeSlot
        val instancePath = parentSlot?.nextChildPath(key) ?: allocateRootPath(key)
        val slot =
            HotSlot(
                key = key,
                instancePath = instancePath,
                region = region,
                args = args,
                parentOwner = parentOwner,
                parentSlot = parentSlot,
                defaultBody = defaultBody,
            )

        slotsByKey.getOrPut(key) { ArrayList(2) }.add(slot)
        parentSlot?.childSlots?.add(slot)

        try {
            mountSlotBody(slot)
        } catch (t: Throwable) {
            // Never leak a partially-mounted slot, owner, or nodes when mount fails.
            slot.childOwner?.dispose()
            slot.childOwner = null
            region.clear()
            unregisterSlot(slot)
            throw t
        }

        if (parentOwner != null) {
            onCleanup {
                unregisterSlot(slot)
                slot.childOwner?.dispose()
                slot.childOwner = null
                region.clear()
            }
        }
    }

    private fun allocateRootPath(key: String): String {
        val existing = slotsByKey[key]
        var idx = 1
        while (
            existing != null &&
                existing.any { it.parentSlot == null && it.instancePath == "/$key#$idx" }
        ) {
            idx++
        }
        return "/$key#$idx"
    }

    private fun unregisterSlot(slot: HotSlot) {
        slot.parentSlot?.childSlots?.remove(slot)
        slotsByKey[slot.key]?.let { list ->
            list.remove(slot)
            if (list.isEmpty()) slotsByKey.remove(slot.key)
        }
    }

    private fun mountSlotBody(slot: HotSlot) {
        slot.signals.clear()
        slot.retained.clear()
        slot.localGraphs.clear()
        slot.childSlots.clear()
        slot.resetCounters()

        val body = bodies[slot.key] ?: slot.defaultBody
        val prevSlot = activeSlot
        activeSlot = slot
        val effectiveParent = slot.parentOwner?.takeUnless { it.isDisposed }
        try {
            runWithOwner(effectiveParent) {
                root {
                    // Record childOwner before invoking body so any partial subscriptions/children
                    // created prior to an exception can be disposed cleanly during rollback.
                    slot.childOwner = currentOwner()
                    body.mount(slot.args, slot.region.scope)
                }
            }
        } finally {
            activeSlot = prevSlot
        }
    }

    /**
     * Applies [updatedBodies] transactionally: deduplicates ancestor/descendant slots top-down,
     * snapshots all declaration-keyed state up front, selectively clears each affected [UiRegion],
     * and rehydrates state into the newly mounted component bodies.
     *
     * If any updated body throws during mount, the entire transaction rolls back: all prior
     * [HotBody] entries are restored, failed/partial owners are disposed, and every affected slot
     * is cleanly remounted with its previous working body and the **same preserved state
     * snapshot**. Orphaned [AutoCloseable] retained objects whose declarations were removed are
     * closed cleanly after reload completes.
     */
    public fun reload(updatedBodies: Map<String, HotBody>): HotReloadReport {
        if (updatedBodies.isEmpty()) {
            return HotReloadReport(emptyList(), 0, 0, 0)
        }

        val previousBodies = HashMap<String, HotBody?>(updatedBodies.size)
        for ((k, b) in updatedBodies) {
            previousBodies[k] = bodies[k]
            bodies[k] = b
        }
        // New code has the newest literals compiled in, numbered its own way.
        val previousLiterals = updatedBodies.keys.associateWith(HotLiterals::of)
        HotLiterals.replace(updatedBodies.keys.associateWith { emptyMap() })
        return remount(updatedBodies.keys) {
            restoreBodies(previousBodies)
            HotLiterals.replace(previousLiterals)
        }
    }

    /**
     * Replaces the literals of running components without new code: [literals] maps each component's
     * key to all its replaced literals, so an empty list puts it back to the values it was compiled
     * with. Only components whose literals really change remount, with their state kept, in the same
     * all-or-nothing transaction as [reload].
     *
     * Rolls back, with an error, when a literal wasn't compiled with the value its replacement was
     * made for ([HotLiteral.compiled]): the app runs other code than the caller thinks.
     */
    public fun applyLiterals(literals: Map<String, List<HotLiteral>>): HotReloadReport {
        val next = literals.mapValues { (_, list) -> list.associateBy { it.ordinal } }
        val previous = next.keys.associateWith(HotLiterals::of)
        val changed = next.filter { (key, replaced) -> replaced != previous[key] }
        if (changed.isEmpty()) return HotReloadReport(emptyList(), 0, 0, 0)
        HotLiterals.mismatch = null
        HotLiterals.replace(changed)
        return remount(changed.keys, { HotLiterals.mismatch?.let(::IllegalStateException) }) {
            HotLiterals.replace(previous)
        }
    }

    /**
     * Remounts every slot of [keys] with its state kept. If a body throws, or [check] finds a
     * problem once a slot is up, [undo] puts back what the caller changed and everything already
     * remounted is mounted again from the same state.
     */
    private fun remount(
        keys: Set<String>,
        check: () -> Throwable? = { null },
        undo: () -> Unit,
    ): HotReloadReport {
        // Iterate slotsByKey (mount order) rather than the keys so remount order is deterministic
        // even when they come from JVM reflection (Class.declaredMethods).
        val affected = LinkedHashSet<HotSlot>()
        for ((k, slots) in slotsByKey) {
            if (k in keys) affected.addAll(slots)
        }

        // Deduplicate top-down: if an ancestor is also remounting, skip descendants.
        val rootSlots = affected.filter { slot ->
            var p = slot.parentSlot
            var covered = false
            while (p != null) {
                if (p in affected) {
                    covered = true
                    break
                }
                p = p.parentSlot
            }
            !covered
        }

        // Snapshot all affected root subtrees up front before tearing anything down.
        val snapshots = LinkedHashMap<HotSlot, HotSnapshot>(rootSlots.size)
        for (slot in rootSlots) {
            val snap = HotSnapshot()
            slot.snapshotInto(snap)
            snapshots[slot] = snap
        }

        val succeededSlots = ArrayList<HotSlot>(rootSlots.size)
        val prevSnap = activeSnapshot
        try {
            for (slot in rootSlots) {
                val snapshot = snapshots[slot]!!
                activeSnapshot = snapshot
                try {
                    // Tear down old owner & nodes (in-transit retained objects skip AutoCloseable
                    // cleanup).
                    slot.childOwner?.dispose()
                    slot.childOwner = null
                    slot.region.clear()

                    // Remount with hydration active.
                    mountSlotBody(slot)
                    check()?.let { throw it }
                    succeededSlots.add(slot)
                } catch (t: Throwable) {
                    // Transactional rollback: clean partial mount, undo the change, remount with
                    // preserved state.
                    slot.childOwner?.dispose()
                    slot.childOwner = null
                    slot.region.clear()

                    undo()

                    snapshot.resetHydration()
                    runCatching {
                        mountSlotBody(slot)
                    }

                    // Roll back any sibling slots that had already switched to the new generation.
                    for (doneSlot in succeededSlots) {
                        val doneSnap = snapshots[doneSlot] ?: continue
                        doneSnap.resetHydration()
                        activeSnapshot = doneSnap
                        doneSlot.childOwner?.dispose()
                        doneSlot.childOwner = null
                        doneSlot.region.clear()
                        runCatching {
                            mountSlotBody(doneSlot)
                        }
                    }

                    for (s in snapshots.values) {
                        closeOrphanedRetained(s)
                    }
                    flush()

                    return HotReloadReport(
                        reloadedKeys = emptyList(),
                        remountedSlots = 0,
                        preservedStates = snapshots.values.sumOf { it.hydratedSignals },
                        retainedInstances = snapshots.values.sumOf { it.hydratedRetained },
                        rolledBackKeys = keys.toList(),
                        error = t,
                    )
                }
            }
        } finally {
            activeSnapshot = prevSnap
        }

        var totalPreserved = 0
        var totalRetained = 0
        for (snap in snapshots.values) {
            closeOrphanedRetained(snap)
            totalPreserved += snap.hydratedSignals
            totalRetained += snap.hydratedRetained
        }
        flush()

        return HotReloadReport(
            reloadedKeys = keys.toList(),
            remountedSlots = rootSlots.size,
            preservedStates = totalPreserved,
            retainedInstances = totalRetained,
        )
    }

    private fun restoreBodies(previousBodies: Map<String, HotBody?>) {
        for ((k, prev) in previousBodies) {
            if (prev == null) bodies.remove(k) else bodies[k] = prev
        }
    }

    private fun closeOrphanedRetained(snapshot: HotSnapshot) {
        snapshot.inTransit.clear()
        for ((path, obj) in snapshot.retained) {
            if (path !in snapshot.claimedRetained && obj is AutoCloseable) {
                runCatching { obj.close() }
            }
        }
    }

    /** Returns `true` while [instance] is being handed across a hot reload transaction. */
    public fun isInTransit(instance: Any): Boolean =
        activeSnapshot?.inTransit?.contains(instance) == true

    /**
     * Registers a compiler-generated [HotLocalStateAccessor] on the active [HotSlot] and
     * immediately rehydrates any matching declaration names from an in-progress hot reload.
     */
    public fun attachLocalGraph(name: String, graph: HotLocalStateAccessor) {
        val slot = activeSlot ?: return
        val prefix = "${slot.instancePath}/lg#$name"
        slot.localGraphs.add(prefix to graph)
        val snap = activeSnapshot ?: return
        for (slotName in graph.hotSlotNames()) {
            val saved = snap.signals["$prefix/$slotName"] ?: continue
            if (graph.hotWriteSlot(slotName, saved.currentValue)) {
                snap.hydratedSignals++
            }
        }
    }

    /**
     * Creates a type-safe signal keyed by [key] within the enclosing [HotSlot].
     *
     * Across a hot reload:
     * - Preserves user-modified state into a fresh `SignalNode` (preventing stale subscriber
     *   leaks).
     * - If the user had not modified the prior initial value and the code edited the default,
     *   adopts the new default value.
     * - Rejects incompatible runtime or generic types (including `null` for non-nullable signals)
     *   safely without throwing `ClassCastException` or `NullPointerException`.
     */
    public inline fun <reified T> hotSignal(
        key: String,
        equality: Equality<T> = Equality.Structural,
        ownedWrite: Boolean = false,
        lane: Lane = Lane.Default,
        noinline initial: () -> T,
    ): Signal<T> =
        hotSignal(
            key = key,
            type = T::class,
            nullable = null is T,
            typeSignature = null,
            equality = equality,
            ownedWrite = ownedWrite,
            lane = lane,
            initial = initial,
        )

    /**
     * Compiler-targeted overload of [hotSignal] accepting explicit static [type], [nullable] flag,
     * and optional generic [typeSignature] (e.g. `"kotlin.collections.List<kotlin.String>"`).
     */
    @Suppress(
        "UNCHECKED_CAST"
    ) // Checked via typeSignature, nullable, and type.isInstance before cast.
    public fun <T> hotSignal(
        key: String,
        type: KClass<*>?,
        nullable: Boolean,
        typeSignature: String?,
        equality: Equality<T> = Equality.Structural,
        ownedWrite: Boolean = false,
        lane: Lane = Lane.Default,
        initial: () -> T,
    ): Signal<T> {
        val slot = activeSlot
        val newInitial = initial()
        if (slot == null) return signal(newInitial, equality, ownedWrite, lane)

        val fullPath = "${slot.instancePath}/sig#$key"
        val snap = activeSnapshot
        var resolved: T = newInitial
        if (snap != null) {
            val prev = snap.signals[fullPath]
            if (prev != null) {
                val unmodifiedAndDefaultChanged =
                    prev.currentValue == prev.initialValue && newInitial != prev.initialValue
                if (!unmodifiedAndDefaultChanged) {
                    val candidate = prev.currentValue
                    val signatureOk =
                        prev.typeSignature == null ||
                            typeSignature == null ||
                            prev.typeSignature == typeSignature
                    val typeOk =
                        signatureOk &&
                            when {
                                candidate == null -> nullable
                                type != null -> type.isInstance(candidate)
                                newInitial != null -> candidate::class == newInitial::class
                                else -> true
                            }
                    if (typeOk) {
                        resolved = candidate as T
                        snap.hydratedSignals++
                    }
                }
            }
        }
        val sig = signal(resolved, equality, ownedWrite, lane)
        slot.signals.add(SignalEntry(fullPath, sig as Signal<Any?>, newInitial, typeSignature))
        return sig
    }

    /**
     * Retains a stateful object instance (such as `TextState`, `ScrollState`, `LazyListState`,
     * `BackStack`, or custom [AutoCloseable] resources) across hot reloads by declaration [key].
     *
     * Incompatible runtime types are safely rejected without `ClassCastException`. [AutoCloseable]
     * instances survive hot reloads untouched, are closed automatically if their declaration is
     * deleted in a reload, and are closed when their enclosing component unmounts normally.
     */
    public inline fun <reified T : Any> hotRetain(key: String, noinline factory: () -> T): T =
        hotRetain(key, T::class, factory)

    /**
     * Compiler-targeted overload of [hotRetain] accepting explicit [type] for runtime `isInstance`
     * verification across reloads.
     */
    @Suppress("UNCHECKED_CAST") // Verified by type.isInstance(existing) before cast.
    public fun <T : Any> hotRetain(key: String, type: KClass<T>, factory: () -> T): T {
        val slot = activeSlot ?: return factory()
        val fullPath = "${slot.instancePath}/retain#$key"
        val snap = activeSnapshot
        val existing = snap?.retained?.get(fullPath)
        val instance: T =
            if (existing != null && type.isInstance(existing)) {
                snap.claimedRetained.add(fullPath)
                snap.hydratedRetained++
                existing as T
            } else {
                factory()
            }
        slot.retained[fullPath] = instance
        if (instance is AutoCloseable && currentOwner() != null) {
            onCleanup {
                if (!isInTransit(instance)) {
                    runCatching { instance.close() }
                }
            }
        }
        return instance
    }

    /**
     * Interns a [Context] by fully qualified name [fqn] so reloading a file in a child
     * `ClassLoader` preserves identity with ancestor providers.
     */
    @Suppress("UNCHECKED_CAST") // Context identity is keyed by canonical property FQN.
    public fun <T> hotContext(fqn: String, default: () -> T): Context<T> {
        val existing = contextsByFqn[fqn]
        if (existing != null) return existing as Context<T>
        val created = contextOf(default())
        contextsByFqn[fqn] = created as Context<Any?>
        return created
    }

    /**
     * Eager overload of [hotContext] used by the compiler plugin for top-level property
     * initializers (`val LocalTheme = contextOf(defaultValue)`), avoiding synthetic lambdas in
     * `<clinit>` and avoiding overload ambiguity when `T` is itself a function type.
     */
    @Suppress("UNCHECKED_CAST") // Context identity is keyed by canonical property FQN.
    public fun <T> hotContextValue(fqn: String, defaultValue: T): Context<T> {
        val existing = contextsByFqn[fqn]
        if (existing != null) return existing as Context<T>
        val created = contextOf(defaultValue)
        contextsByFqn[fqn] = created as Context<Any?>
        return created
    }

    /**
     * Clears all registered bodies, slots, interned contexts and replaced literals (for tests and
     * cold restarts).
     */
    public fun reset() {
        bodies.clear()
        slotsByKey.clear()
        contextsByFqn.clear()
        HotLiterals.reset()
        activeSlot = null
        activeSnapshot = null
    }
}
