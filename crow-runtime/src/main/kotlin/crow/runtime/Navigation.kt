package crow.runtime

import crow.signals.Equality
import crow.signals.LoadingBoundary
import crow.signals.Owner
import crow.signals.Read
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.derived
import crow.signals.externalSignal
import crow.signals.loadingBoundary
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.untrack
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Navigation (RFC §16; design review: docs/proposal/reviews/router-gemini.md).

/**
 * A destination shown over the previous one, which stays visible underneath (a dialog, a sheet).
 */
public interface ModalRoute

/**
 * A destination that finishes with a result of type [T] ([BackStack.resultLauncher],
 * [BackStack.pushForResult]).
 */
public interface ResultRoute<T>

/**
 * One entry in a [BackStack]: a `route` paired with a monotonically assigned `id` (RFC §16).
 *
 * Pushing the same route twice creates two distinct entries with different ids. Each entry mounted
 * by [NavHost] / [navHost] runs under its own [Owner] and saved-state key prefix
 * (`<stack>/entry:<id>`), so everything the screen creates lives while the entry stays in the stack
 * and is disposed when it leaves.
 *
 * @param route The route value represented by this entry.
 * @param id Stable, unique entry identifier within its [BackStack] (preserved across process death
 *   by [savedBackStack]).
 */
public class NavEntry<R : Any>
internal constructor(
    public val route: R,
    public val id: Long,
    internal val stack: BackStack<R>,
) {
    internal var request: ResultRequest? = null
    internal var ephemeral: CompletableDeferred<Any?>? = null
    internal var launcherCount = 0

    /** `true` while this entry is still present in its [BackStack]. Tracked. */
    public val isInStack: Boolean
        get() = this in stack.entries

    /**
     * Removes this entry (and any entries stacked above it) and delivers [result] to whoever
     * launched it for a result via [BackStack.resultLauncher] or [BackStack.pushForResult].
     *
     * Idempotent: does nothing if this entry has already left the stack, so a late callback can
     * never accidentally pop a different screen. Throws [IllegalStateException] if called on the
     * root (first) entry of the stack. Call on the UI/graph thread.
     */
    public fun finish(result: Any? = null) {
        stack.finish(this, result)
    }

    /** Returns a human-readable representation including [id] and [route]. */
    override fun toString(): String = "NavEntry($id, $route)"
}

internal class ResultRequest(val callerId: Long, val launcherKey: Int)

private class ResultEnvelope(val callerId: Long, val launcherKey: Int, val result: Any?)

private var nextAnonymousStack = 1

/**
 * A reactive back stack of routes (RFC §16): plain state owned by the app or router.
 *
 * Read [entries], [top], or [canPop] (all tracked) anywhere; mutate from event handlers via [push],
 * [pop], [replace], [popTo], [set], or [retain]; render with [NavHost] (or [navHost]). Every
 * mutation is atomic and never leaves the stack empty. Use [savedBackStack] to persist entries and
 * their ids across process death.
 *
 * **Threading:** All reads and mutations are confined to the UI/graph thread.
 *
 * @param R Base route type for this stack.
 * @param initial The root route placed at index `0`.
 */
public class BackStack<R : Any>(
    initial: R,
    private val maxForwardHistory: Int = 0,
) {
    /**
     * Creates a [BackStack] starting at [initial] with forward history disabled (`maxForwardHistory
     * = 0`).
     */
    public constructor(initial: R) : this(initial, maxForwardHistory = 0)

    init {
        require(maxForwardHistory >= 0) { "maxForwardHistory must be >= 0, was $maxForwardHistory" }
    }

    private var nextId = 1L
    private val list = signal(listOf(NavEntry(initial, nextId++, this)), Equality.Referential)
    private val forwardList = signal<List<NavEntry<R>>>(emptyList(), Equality.Referential)

    // Results not delivered yet, and the launchers that can take them, by (caller entry, launcher
    // key).
    private val undelivered = ArrayList<ResultEnvelope>()
    private val launchers = HashMap<Long, MutableMap<Int, ResultLauncher<*, *>>>()

    /** The entries, bottom first. Tracked. */
    public val entries: List<NavEntry<R>>
        get() = list.value

    /** The top entry. Tracked. */
    public val top: NavEntry<R>
        get() = entries.last()

    /** Whether [pop] would remove an entry. Tracked. */
    public val canPop: Boolean
        get() = entries.size > 1

    /**
     * Popped entries available to navigate forward into via [goForward], oldest-popped first (most
     * recently popped at the end). Always empty when `maxForwardHistory == 0`. Tracked.
     */
    public val forwardEntries: List<NavEntry<R>>
        get() = forwardList.value

    /** Whether [goForward] would restore a previously popped entry. Tracked. */
    public val canGoForward: Boolean
        get() = forwardList.value.isNotEmpty()

    /**
     * The stack as savable values (entry ids, routes through [saver], the next id), for process
     * death: for a library that saves its stacks itself, such as a router ([savedBackStack] does
     * this for one stack). Restore it with [restoreState].
     */
    public fun saveState(saver: Saver<R>): Any = savedForm(saver)

    /**
     * Restores what [saveState] returned, before anything mounts: the same entries with the same
     * ids (so each screen finds its saved values again). False, and nothing changed, if [saved]
     * isn't a valid saved stack or every entry failed to decode.
     *
     * Defensive against schema drift across app updates (NAVIGATION-MOTION.md §6.2): corrupt or
     * obsolete entries are skipped rather than crashing startup, reporting each decoding failure to
     * [onRestoreError] when provided.
     */
    public fun restoreState(
        saved: Any?,
        saver: Saver<R>,
        onRestoreError: ((Throwable) -> Unit)? = null,
    ): Boolean {
        val before = list.peek()
        restore(saved, saver, onRestoreError)
        return list.peek() !== before
    }

    /**
     * Keys the saved values of this stack's screens under [key] (`<key>/entry:<id>/…`) in
     * [registry], so they survive process death with the stack. [key] must be stable across process
     * death and unique in the app (a router uses its stacks' paths). [savedBackStack] does this
     * itself.
     */
    public fun keepSavedValuesUnder(key: String, registry: SavedStateRegistry?) {
        savedPrefix = key
        savedRegistry = registry
    }

    internal fun savedForm(saver: Saver<R>): Any {
        val current = list.peek()
        return listOf(nextId, current.map { it.id }, current.map { saver.save(it.route) })
    }

    /** Restores [savedForm]'s output before anything mounts: the same entries with the same ids. */
    internal fun restore(
        saved: Any?,
        saver: Saver<R>,
        onRestoreError: ((Throwable) -> Unit)? = null,
    ) {
        val parts = saved as? List<*> ?: return
        if (parts.size < 3) return
        val savedNextId = (parts[0] as? Number)?.toLong() ?: return
        val ids = parts[1] as? List<*> ?: return
        val routes = parts[2] as? List<*> ?: return
        if (ids.isEmpty() || ids.size != routes.size) return
        val restored = ArrayList<NavEntry<R>>(ids.size)
        val seenIds = HashSet<Long>(ids.size)
        var maxId = 0L
        for (i in ids.indices) {
            val id = (ids[i] as? Number)?.toLong()
            if (id == null || id <= 0L || !seenIds.add(id)) {
                onRestoreError?.invoke(
                    IllegalArgumentException(
                        "Invalid or duplicate saved entry id at index $i: ${ids[i]}"
                    )
                )
                continue
            }
            val route =
                try {
                    saver.restore(routes[i])
                } catch (t: Throwable) {
                    onRestoreError?.invoke(t)
                    continue
                }
            if (id > maxId) maxId = id
            restored += NavEntry(route, id, this)
        }
        if (restored.isEmpty()) return
        nextId = maxOf(savedNextId, maxId + 1L)
        forwardList.value = emptyList()
        list.value = restored
    }

    /**
     * Allocates a fresh [NavEntry] belonging to this stack for use inside [transform].
     *
     * Calling this does not mutate the stack until the returned entry is included in a [transform]
     * result.
     */
    public fun newEntry(route: R): NavEntry<R> = NavEntry(route, nextId++, this)

    /** Pushes [route]; returns its new entry. */
    public fun push(route: R): NavEntry<R> {
        val entry = NavEntry(route, nextId++, this)
        update(list.peek() + entry)
        return entry
    }

    /**
     * Removes the top entry (a launcher waiting on it receives null). False if it is the only one.
     *
     * When `maxForwardHistory > 0`, the popped entry is pushed onto [forwardEntries] so [goForward]
     * can restore it with the same [NavEntry.id].
     */
    public fun pop(): Boolean {
        val current = list.peek()
        if (current.size <= 1) return false
        val popped = current.last()
        if (maxForwardHistory > 0) {
            val nextFwd = forwardList.peek() + popped
            val trimmed =
                if (nextFwd.size > maxForwardHistory) {
                    val dropped = nextFwd.first()
                    savedRegistry?.dropUnclaimed(savedPrefixOf(dropped) + "/")
                    nextFwd.drop(nextFwd.size - maxForwardHistory)
                } else {
                    nextFwd
                }
            forwardList.value = trimmed
        }
        update(current.dropLast(1), clearForward = false)
        return true
    }

    /**
     * Restores the most recently popped entry from [forwardEntries] onto the top of the stack
     * (preserving its [NavEntry.id] and saved-state prefix). Returns `false` if [canGoForward] is
     * `false`.
     */
    public fun goForward(): Boolean {
        val fwd = forwardList.peek()
        if (fwd.isEmpty()) return false
        val restored = fwd.last()
        forwardList.value = fwd.dropLast(1)
        update(list.peek() + restored, clearForward = false)
        return true
    }

    /** Clears any entries held in [forwardEntries] and drops their unclaimed saved state. */
    public fun clearForwardHistory() {
        clearForwardHistory(exclude = emptySet())
    }

    private fun clearForwardHistory(exclude: Collection<NavEntry<R>>) {
        val fwd = forwardList.peek()
        if (fwd.isEmpty()) return
        forwardList.value = emptyList()
        for (entry in fwd) {
            if (entry !in exclude) {
                savedRegistry?.dropUnclaimed(savedPrefixOf(entry) + "/")
            }
        }
    }

    /** Replaces the top entry with a new one for [route]. */
    public fun replace(route: R): NavEntry<R> {
        val entry = NavEntry(route, nextId++, this)
        update(list.peek().dropLast(1) + entry)
        return entry
    }

    /**
     * Removes the entries above the topmost one whose route matches [predicate] (that one too if
     * [inclusive], as long as one entry remains). False if none matches.
     */
    public fun popTo(inclusive: Boolean = false, predicate: (R) -> Boolean): Boolean {
        val current = list.peek()
        val at = current.indexOfLast { predicate(it.route) }
        if (at < 0) return false
        val keep = maxOf(1, if (inclusive) at else at + 1)
        if (keep < current.size) update(current.take(keep))
        return true
    }

    /**
     * Replaces the whole stack with [routes], in one change. Entries whose route is equal to the
     * one at the same position, from the bottom up to the first difference, are kept (with their
     * state); the rest are new.
     */
    public fun set(routes: List<R>) {
        require(routes.isNotEmpty()) { "A back stack can't be empty" }
        val current = list.peek()
        var same = 0
        while (
            same < current.size && same < routes.size && current[same].route == routes[same]
        ) same++
        val next = ArrayList<NavEntry<R>>(routes.size)
        for (i in routes.indices) next +=
            if (i < same) current[i] else NavEntry(routes[i], nextId++, this)
        update(next)
    }

    /**
     * Atomically transforms the stack in one flush (NAVIGATION-MOTION.md §6.2).
     *
     * Every existing [NavEntry] returned by [block] keeps its mounted `Owner`, `StateHolder`, and
     * saved-state key even when its index changes (reordering or inserting synthetic parents
     * beneath an active screen). Use [newEntry] inside [block] to introduce new entries. The
     * returned list must be non-empty, contain only entries belonging to this stack, and contain no
     * duplicate [NavEntry] instances.
     */
    public fun transform(block: (List<NavEntry<R>>) -> List<NavEntry<R>>) {
        val current = list.peek()
        val next = block(current)
        require(next.isNotEmpty()) { "A back stack can't be empty" }
        val seen = HashSet<Long>(next.size)
        for (entry in next) {
            require(entry.stack === this) { "NavEntry($entry) does not belong to this BackStack" }
            require(seen.add(entry.id)) {
                "Duplicate NavEntry id ${entry.id} in transform() result"
            }
        }
        if (next != current) update(next)
    }

    /**
     * Moves the topmost entry matching [predicate] to the top of the stack without remounting it
     * (preserving its `Owner`, `StateHolder`, and scroll position), or pushes [create] if none
     * matches.
     */
    public fun bringToFront(predicate: (R) -> Boolean, create: () -> R): NavEntry<R> {
        val current = list.peek()
        val at = current.indexOfLast { predicate(it.route) }
        if (at < 0) return push(create())
        val existing = current[at]
        if (at == current.lastIndex) return existing
        val next = ArrayList<NavEntry<R>>(current.size)
        for (i in current.indices) if (i != at) next += current[i]
        next += existing
        update(next)
        return existing
    }

    /**
     * Inserts a new entry for [route] immediately below [anchor] without remounting [anchor] or any
     * entry above it (for example, synthesizing a parent destination beneath a deep-linked screen).
     * Throws [IllegalArgumentException] if [anchor] is not currently in this stack.
     */
    public fun insertBelow(anchor: NavEntry<R>, route: R): NavEntry<R> {
        val current = list.peek()
        val at = current.indexOf(anchor)
        require(at >= 0) { "Anchor entry $anchor is not in this BackStack" }
        val inserted = NavEntry(route, nextId++, this)
        val next = ArrayList<NavEntry<R>>(current.size + 1)
        next.addAll(current.subList(0, at))
        next.add(inserted)
        next.addAll(current.subList(at, current.size))
        update(next)
        return inserted
    }

    /**
     * Keeps only the entries [keep] accepts, in one change: the kept ones stay the same entries
     * (same ids, same mounted screens and saved values). A router uses it to drop screens a guard
     * now denies, or restored ones whose page no longer exists. False (and nothing changes) if it
     * would leave the stack empty.
     */
    public fun retain(keep: (NavEntry<R>) -> Boolean): Boolean {
        val current = list.peek()
        val next = current.filter(keep)
        if (next.isEmpty()) return false
        if (next.size != current.size) update(next)
        return true
    }

    /**
     * Pushes [route] and suspends until its entry finishes (its result) or leaves the stack (null).
     * For short-lived flows such as a confirmation: a suspended coroutine does not survive process
     * death, so durable results use [resultLauncher]. [route] must be one of this stack's routes
     * (Kotlin can't express "an R that is a ResultRoute<T>" for a class parameter).
     */
    @Suppress("UNCHECKED_CAST")
    public suspend fun <T> pushForResult(route: ResultRoute<T>): T? {
        val result = CompletableDeferred<Any?>()
        val entry = NavEntry(route as R, nextId++, this)
        entry.ephemeral = result
        update(list.peek() + entry)
        try {
            return result.await() as T?
        } finally {
            entry.ephemeral = null
        }
    }

    /**
     * A launcher for routes that finish with a result, owned by the screen that creates it (call it
     * while a [navHost] entry mounts). Its callback receives the result, or null if the launched
     * entry left without one. Results are delivered at most once, only to this entry, and one that
     * arrives while the launching screen is away (re-mounted later) is delivered when the screen
     * creates its launcher again; launchers are matched by creation order within the entry.
     */
    public fun <T> resultLauncher(onResult: (T?) -> Unit): ResultLauncher<R, T> {
        val entry =
            CurrentEntry.current
                ?: throw IllegalStateException(
                    "resultLauncher() must be called while a NavHost entry mounts"
                )
        check(entry.stack === this) {
            "resultLauncher() was called on another stack than this entry's"
        }
        val key = entry.launcherCount++
        val launcher = ResultLauncher<R, T>(this, entry.id, key, onResult)
        launchers.getOrPut(entry.id) { HashMap() }[key] = launcher
        onCleanup {
            val forEntry = launchers[entry.id]
            if (forEntry?.get(key) === launcher) {
                forEntry.remove(key)
                if (forEntry.isEmpty()) launchers.remove(entry.id)
            }
        }
        tryDeliver(entry.id, key)
        return launcher
    }

    internal fun launch(route: R, callerId: Long, launcherKey: Int) {
        val entry = NavEntry(route, nextId++, this)
        entry.request = ResultRequest(callerId, launcherKey)
        update(list.peek() + entry)
    }

    internal fun finish(entry: NavEntry<R>, result: Any?) {
        val current = list.peek()
        val at = current.indexOf(entry)
        if (at < 0) return
        check(at > 0) { "The first entry of a back stack can't finish" }
        deliver(entry, result)
        update(current.take(at))
    }

    /**
     * Where this stack's screens keep their saved values: `<prefix>/entry:<id>`. A saved stack uses
     * its saved key (stable across process death); any other stack a name unique in this process,
     * so two stacks on one screen (tabs) never share keys.
     */
    internal var savedPrefix: String = "stack#${nextAnonymousStack++}"

    /** The registry restored values of left entries are dropped from (set by savedBackStack). */
    internal var savedRegistry: SavedStateRegistry? = null

    internal fun savedPrefixOf(entry: NavEntry<*>): String = "$savedPrefix/entry:${entry.id}"

    private fun update(next: List<NavEntry<R>>, clearForward: Boolean = true) {
        if (clearForward) clearForwardHistory(exclude = next)
        val previous = list.peek()
        val keptInForward = forwardList.peek()
        list.value = next
        // Push, pop and replace preserve the prefix. Only a reordered suffix needs a lookup.
        var same = 0
        while (same < previous.size && same < next.size && previous[same] === next[same]) same++
        val retained =
            if (same < previous.size && same < next.size) next.subList(same, next.size).toHashSet()
            else emptySet()
        for (i in same until previous.size) {
            val entry = previous[i]
            if (entry in retained) continue
            deliver(entry, null) // left without finishing
            // A screen that left the stack (and isn't parked in forward history) will never claim
            // restored values.
            if (entry !in keptInForward) {
                savedRegistry?.dropUnclaimed(savedPrefixOf(entry) + "/")
            }
        }
        // A result whose caller left the stack can never be delivered.
        if (undelivered.isNotEmpty()) {
            val alive = next.mapTo(HashSet()) { it.id }
            undelivered.removeAll { it.callerId !in alive }
        }
    }

    private fun deliver(entry: NavEntry<R>, result: Any?) {
        entry.ephemeral?.let {
            entry.ephemeral = null
            it.complete(result)
        }
        val request = entry.request ?: return
        entry.request = null
        undelivered += ResultEnvelope(request.callerId, request.launcherKey, result)
        tryDeliver(request.callerId, request.launcherKey)
    }

    private fun tryDeliver(callerId: Long, key: Int) {
        val launcher = launchers[callerId]?.get(key) ?: return
        val at = undelivered.indexOfFirst { it.callerId == callerId && it.launcherKey == key }
        if (at < 0) return
        val envelope = undelivered.removeAt(at) // removed before the callback runs: at most once
        launcher.deliver(envelope.result)
    }
}

/** Launches routes for a result on behalf of one screen; see [BackStack.resultLauncher]. */
public class ResultLauncher<R : Any, T>
internal constructor(
    private val stack: BackStack<R>,
    private val callerId: Long,
    private val key: Int,
    private val onResult: (T?) -> Unit,
) {
    /**
     * Pushes [route] (one of the stack's routes); its result comes back to this launcher's
     * callback.
     */
    @Suppress("UNCHECKED_CAST")
    public fun launch(route: ResultRoute<T>) {
        stack.launch(route as R, callerId, key)
    }

    @Suppress("UNCHECKED_CAST") internal fun deliver(result: Any?) = onResult(result as T?)
}

/** How a screen changes when its [navHost]'s stack changes (what a [NavTransition] animates). */
public enum class ScreenChange {
    /** Pushed: comes in on top. */
    Enter,

    /** Covered by a pushed screen: goes behind (then dormant). */
    Cover,

    /** Shown again because the screen above it was popped. */
    Reveal,

    /** Popped or replaced: leaves from the top (an exit ghost: shown, inert, until it ends). */
    Exit,
}

/**
 * Animates the screens of a [navHost] (RFC §12, §16). UI layers implement it (Crow UI moves layers,
 * re-recording nothing) and provide it with [LocalNavTransition].
 *
 * An implementation must retarget an animation already running on the same region from its current
 * position and velocity, so a back press in the middle of a push reverses smoothly, and call `done`
 * exactly once: when the animation ends, or when another `animate` call on the same region
 * supersedes it. The departing screen (`Cover`, `Exit`) is always announced before the arriving one
 * (`Enter`, `Reveal`) of the same change, so elements shared by both can be paired.
 */
public interface NavTransition {
    /**
     * Number of simultaneously visible stack entries rendered by `NavHost` (`1` for standard opaque
     * transitions; `3` for stacked card decks where underlying entries peek behind the top).
     */
    public val visibleDepth: Int
        get() = 1

    /**
     * Animates [region] through [change]. [modal] is true when the screen entering or leaving is a
     * [ModalRoute], whose screen below stays visible (so `Cover` and `Reveal` have nothing to do).
     */
    public fun animate(region: UiRegion, change: ScreenChange, modal: Boolean, done: () -> Unit)

    /**
     * Places [region] according to [event] during a predictive back or interactive navigation
     * gesture: the top screen `Exit`ing, the screen below `Reveal`ing. Whatever comes next
     * ([animate] to finish the pop, or back to rest if the gesture is cancelled) continues from
     * there. The default does nothing (screens then switch when the gesture commits).
     */
    public fun seek(region: UiRegion, change: ScreenChange, modal: Boolean, event: BackEvent) {}

    /**
     * Animates [region] to continuous stack depth [targetDepth] (`0f` = active top, `1f, 2f...` =
     * covered behind, `-1f` = exiting off top), starting from [initialDepth] if the region has no
     * active motion yet. Used by `NavHost` when [visibleDepth] `> 1`.
     */
    public fun animateDepth(
        region: UiRegion,
        targetDepth: Float,
        initialDepth: Float,
        modal: Boolean,
        done: () -> Unit,
    ) {
        val change =
            when {
                targetDepth < 0f -> ScreenChange.Exit
                targetDepth == 0f && initialDepth < 0f -> ScreenChange.Enter
                targetDepth == 0f -> ScreenChange.Reveal
                else -> ScreenChange.Cover
            }
        animate(region, change, modal, done)
    }

    /**
     * Seeks [region] from its resting [baseDepth] (`0f` = top, `1f` = first behind, ...) along an
     * in-progress pop gesture [event] (`progress` in `0f..1f` shifts depth by `-progress`). Used by
     * `NavHost` when [visibleDepth] `> 1`.
     */
    public fun seekDepth(region: UiRegion, baseDepth: Float, modal: Boolean, event: BackEvent) {
        val change = if (baseDepth <= 0f) ScreenChange.Exit else ScreenChange.Reveal
        seek(region, change, modal, event)
    }

    /**
     * Registers a callback invoked whenever [region]'s animated normalized depth changes, backing
     * [navDepth] for child-level choreography inside a screen (NAVIGATION-MOTION.md §4.5).
     */
    public fun bindDepth(region: UiRegion, onDepth: (Float) -> Unit) {}

    /**
     * Cancels any active transition on [region] and resets its visual layer properties back to rest
     * (`depth = 0f`), used when an adaptive host (such as `panelsHost`) switches out of single-pane
     * stacked transitions into a side-by-side multi-pane layout.
     */
    public fun reset(region: UiRegion) {}
}

/**
 * The transition [NavHost]s use by default (the UI layer provides one; none means screens switch
 * instantly).
 */
public val LocalNavTransition: crow.signals.Context<NavTransition?> = contextOf(null)

private val ZeroNavDepth: Read<Float> =
    object : Read<Float> {
        override val value: Float
            get() = 0f

        override fun peek(): Float = 0f
    }

/**
 * Live normalized stack depth of the enclosing [NavHost] destination (`0f` at rest, `1f, 2f...`
 * covered behind, `-1f..0f` entering or exiting). Updated on the immediate lane so reading
 * `navDepth().value` inside `Modifier.graphicsLayer` choreographs child nodes at 120 fps with zero
 * recomposition (NAVIGATION-MOTION.md §4.5).
 */
public val LocalNavDepth: crow.signals.Context<Read<Float>> = contextOf(ZeroNavDepth)

/**
 * Three-state visibility of a mounted navigation destination (NAVIGATION-MOTION.md §6.3).
 *
 * Unlike a binary active/dormant flag, [RouteVisibility] distinguishes destinations that are
 * visible on screen behind a modal, in a multi-depth card stack, or in an unfocused split pane
 * ([Visible]) from the primary interactive destination ([Focused]) and covered/dormant screens
 * ([Hidden]).
 */
public enum class RouteVisibility {
    /** Covered, dormant, or held off-screen. Pause cameras, video, and heavy visual work. */
    Hidden,
    /**
     * Visible on screen (under a modal, receding card, or unfocused pane), but not primary focus.
     */
    Visible,
    /** Visible and the primary interactive destination. */
    Focused,
}

private val FocusedRouteVisibility: Read<RouteVisibility> =
    object : Read<RouteVisibility> {
        override val value: RouteVisibility
            get() = RouteVisibility.Focused

        override fun peek(): RouteVisibility = RouteVisibility.Focused
    }

/**
 * Live [RouteVisibility] of the enclosing [NavHost], `PanelsHost`, or `TabSetHost` destination.
 * Read via [routeVisibility] inside `effect { ... }` or UI bindings to pause/resume live media or
 * visual affordances without tearing down the destination's `Owner`.
 */
public val LocalRouteVisibility: crow.signals.Context<Read<RouteVisibility>> =
    contextOf(FocusedRouteVisibility)

/**
 * Returns the reactive [RouteVisibility] signal of the enclosing destination
 * ([RouteVisibility.Focused] outside a host).
 */
public fun routeVisibility(): Read<RouteVisibility> = untrack { LocalRouteVisibility.current }

/**
 * Returns the live normalized depth signal of the enclosing [NavHost] destination (`0f` outside a
 * host).
 */
public fun navDepth(): Read<Float> = untrack { LocalNavDepth.current }

/**
 * The entry whose screen is being built (and its descendants), or null outside a [navHost]. Prefer
 * [currentEntry] inside a destination to avoid null checks.
 */
public val CurrentEntry: crow.signals.Context<NavEntry<*>?> = contextOf(null)

/**
 * The [NavEntry] of the innermost enclosing [NavHost] destination, untracked.
 *
 * Call inside a destination (for example, to call [NavEntry.finish] from a dialog or picker without
 * threading the entry as a parameter or asserting on [CurrentEntry]). An entry never changes for
 * the lifetime of its screen's owner, so the lookup is always untracked.
 *
 * Throws [IllegalStateException] if called outside a [NavHost] destination.
 */
public fun currentEntry(): NavEntry<*> = untrack {
    CurrentEntry.current
        ?: throw IllegalStateException("currentEntry() must be called inside a NavHost destination")
}

private class RouteExitSlot {
    var handler: ((done: () -> Unit) -> Unit)? = null
}

private val LocalRouteExit: crow.signals.Context<RouteExitSlot?> = contextOf(null)

/**
 * Claims the exit animation of the enclosing [NavHost] entry (for overlay-backed modal routes such
 * as sheets and dialogs).
 *
 * When the entry leaves the stack, [NavHost] keeps it as an inert exit ghost — even if no
 * [NavTransition] is configured — and invokes [exit] instead of running [NavTransition.animate] on
 * its empty region. Call `done()` once the exit animation finishes so [NavHost] disposes the entry
 * and removes its region; if `done()` is never called, the ghost stays alive until the enclosing
 * [NavHost] is disposed.
 *
 * Call during mount inside a [NavHost] destination; calling outside one throws
 * [IllegalStateException]. Unregisters automatically when the calling owner cleans up.
 */
public fun onRouteExit(exit: (done: () -> Unit) -> Unit) {
    val slot =
        untrack { LocalRouteExit.current }
            ?: throw IllegalStateException(
                "onRouteExit() must be called inside a NavHost destination"
            )
    slot.handler = exit
    onCleanup { if (slot.handler === exit) slot.handler = null }
}

private val CurrentStack: crow.signals.Context<BackStack<*>?> = contextOf(null)

/** The back stack of the enclosing [navHost]. */
@Suppress("UNCHECKED_CAST")
public fun <R : Any> navigator(): BackStack<R> =
    CurrentStack.current as BackStack<R>?
        ?: throw IllegalStateException("navigator() is only available inside a NavHost")

/**
 * Shows [stack] (RFC §16): what UI layers' `NavHost` components build on.
 *
 * - The top entry is shown; under a [ModalRoute] top, the entries below it stay visible too (input
 *   goes to the top).
 * - Each entry is mounted once, in its own region under its own owner, with [currentEntry]
 *   ([CurrentEntry]) and [navigator] available. Covered entries stay mounted for instant return, up
 *   to [keepAlive] below the visible ones, *dormant*: inactive (effect bodies wait, back handlers
 *   skip them) and not laid out. Deeper ones are disposed and mounted again if the user comes back,
 *   with the saved values (`savedState`) they had.
 * - Navigation is a transition: a pushed entry whose screen is waiting for data (a resource read
 *   outside its own `Loading`) mounts hidden while the previous screen stays visible and inert, for
 *   at most [hold]; then it shows (with its own fallbacks if still loading). Back during the hold
 *   cancels the push.
 * - System back pops the stack while it can (inner `onBack` handlers win).
 * - With a [transition], a change of the shown screen animates (never on the first frame): the new
 *   screen enters while the old one is covered; on a pop the old one leaves as an *exit ghost*,
 *   still shown but inert, and is disposed when its animation ends. A held push animates when it
 *   shows.
 */
public fun <R : Any> navHost(
    scope: UiScope,
    stack: BackStack<R>,
    keepAlive: Int = 2,
    hold: Duration = 150.milliseconds,
    transition: NavTransition? = null,
    transitionFor: ((from: R?, to: R) -> NavTransition?)? = null,
    mount: (entry: NavEntry<R>, scope: UiScope) -> Unit,
) {
    require(keepAlive >= 0) { "keepAlive must be >= 0" }
    val parent: Owner? = currentOwner()
    val savedRegistry = LocalSavedState.current
    // Entries unmounted below keepAlive whose saved values wait in savedRegistry for their return.
    val parked = HashSet<NavEntry<R>>()
    // Values kept per entry (retainedInEntry) while it is on the stack or in forward history.
    val retention = EntryRetention(stack, parent)
    // Provide host-invariant contexts once on a shared parent owner rather than per mounted entry.
    val outerGate = LocalBackGate.current
    var entryParent: Owner? = parent
    runWithOwner(parent) {
        LocalEntryRetention(retention) {
            CurrentStack(stack) {
                entryParent = currentOwner()
            }
        }
    }
    val region = scope.openRegion()
    val mounted = LinkedHashMap<NavEntry<R>, MountedEntry>()
    var held: NavEntry<R>? = null
    var holdJob: Job? = null
    var entries: List<NavEntry<R>> = emptyList()

    // Transitions: the screen shown on top, covered screens still animating away (kept visible),
    // and popped screens animating out (exit ghosts, no longer in the stack).
    var shownTop: NavEntry<R>? = null
    var shownTopIndex = -1
    var activeTransition: NavTransition? = transition
    val coverAnimating = HashSet<NavEntry<R>>()
    val ghosts = ArrayList<MountedEntry>()

    // Predictive back: the screen below the top (or back card in multi-depth stacks), shown inert
    // while peeking.
    var peeking: NavEntry<R>? = null
    var disposed = false

    fun resolveTransition(from: R?, to: R?): NavTransition? {
        if (to != null && transitionFor != null) {
            transitionFor(from, to)?.let {
                return it
            }
        }
        return transition
    }

    fun mountEntry(entry: NavEntry<R>, before: UiRegion?): MountedEntry {
        parked.remove(entry)
        val r = region.openChild(before)
        entry.launcherCount = 0
        val depthSignal = LazyNavDepth()
        val visibilitySignal = LazyRouteVisibility()
        lateinit var mountedEntry: MountedEntry
        runWithOwner(entryParent) {
            root { dispose ->
                val owner = currentOwner()!!
                // Registered first, so it runs after every cleanup of the screen's UI.
                retention.mounted(entry)
                onCleanup { retention.unmounted(entry) }
                // Saved values created on this screen are keyed under its entry id, which a saved
                // back stack keeps across process death (see savedBackStack).
                LocalSavedKeyPrefix(stack.savedPrefixOf(entry)) {
                    CurrentEntry(entry) {
                        LocalNavDepth(depthSignal) {
                            LocalRouteVisibility(visibilitySignal) {
                                // Only the screen in focus takes back (and only if the host's own
                                // screen does). LazyBackGate observes visibility + outerGate only
                                // when a screen actually registers an onBack handler.
                                val focused = LazyBackGate(visibilitySignal, outerGate)
                                LocalBackGate(focused) {
                                    loadingBoundary { boundary ->
                                        mountedEntry =
                                            MountedEntry(
                                                r,
                                                owner,
                                                dispose,
                                                boundary,
                                                depthSignal,
                                                visibilitySignal,
                                            )
                                        LocalRouteExit(mountedEntry.exitSlot) {
                                            mount(entry, r.scope)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return mountedEntry
    }

    fun reconcile() {
        if (disposed) return
        val heldEntry = held?.takeIf { it === entries.lastOrNull() && it in mounted }
        if (held != null && heldEntry == null) {
            held = null
            holdJob?.cancel()
        }
        val topIndex = entries.lastIndex - (if (heldEntry != null) 1 else 0)
        val newShown = entries.getOrNull(topIndex)
        val old = shownTop
        val oldIndex = shownTopIndex
        val forward = topIndex >= oldIndex

        // Resolve transition for this change: on push/replace use incoming route's config; on pop
        // use the departing top route's config so a custom transition symmetrically enters & exits.
        val changeTransition =
            if (newShown != null && old != null && newShown !== old) {
                val picked =
                    if (forward) resolveTransition(old.route, newShown.route)
                    else resolveTransition(newShown.route, old.route)
                activeTransition = picked
                picked
            } else if (old == null && newShown != null) {
                val picked = resolveTransition(null, newShown.route)
                activeTransition = picked
                picked
            } else {
                activeTransition
            }
        val depthSpan = (changeTransition?.visibleDepth ?: 1).coerceAtLeast(1)

        // Leave: entries no longer in the stack. The one that was shown leaves as an exit ghost:
        // backward (a pop) it exits on top of the screen it reveals; forward (a replace) the new
        // screen enters on top of it, so it animates as covered.
        val iterator = mounted.entries.iterator()
        while (iterator.hasNext()) {
            val (entry, m) = iterator.next()
            if (entry in entries) continue
            iterator.remove()
            coverAnimating.remove(entry)
            val customExit = m.exitSlot.handler
            if (
                customExit != null &&
                    (entry === old || m.visibilitySignal.peek() != RouteVisibility.Hidden)
            ) {
                ghosts += m
                m.region.setInert(true)
                m.visibilitySignal.set(RouteVisibility.Visible)
                m.owner.setActive(false)
                var finished = false
                customExit {
                    if (!finished) {
                        finished = true
                        if (ghosts.remove(m)) {
                            m.dispose()
                            region.removeChild(m.region)
                        }
                    }
                }
            } else if (changeTransition != null && entry === old) {
                ghosts += m
                m.region.setInert(true)
                m.visibilitySignal.set(RouteVisibility.Visible)
                m.owner.setActive(false)
                changeTransition.bindDepth(m.region, m.depthSignal)
                if (depthSpan > 1 && !forward) {
                    changeTransition.animateDepth(
                        m.region,
                        targetDepth = -1f,
                        initialDepth = 0f,
                        modal = entry.route is ModalRoute,
                    ) {
                        if (ghosts.remove(m)) {
                            m.dispose()
                            region.removeChild(m.region)
                        }
                    }
                } else {
                    val change = if (forward) ScreenChange.Cover else ScreenChange.Exit
                    changeTransition.animate(m.region, change, modal = entry.route is ModalRoute) {
                        if (ghosts.remove(m)) {
                            m.dispose()
                            region.removeChild(m.region)
                        }
                    }
                }
            } else {
                m.dispose()
                region.removeChild(m.region)
            }
        }
        // Visible: the shown top (the entry below a held one), everything under modal tops, and up
        // to `visibleDepth - 1` covered cards behind the top for multi-depth transitions.
        var bottomVisible = topIndex
        while (bottomVisible > 0 && entries[bottomVisible].route is ModalRoute) bottomVisible--
        if (depthSpan > 1) {
            bottomVisible = maxOf(0, bottomVisible - (depthSpan - 1))
        }
        // Kept: up to keepAlive mounted entries right below the visible ones (visibleDepth cards
        // are already included in bottomVisible..topIndex).
        val keptFrom = maxOf(0, bottomVisible - keepAlive)
        for (i in entries.indices.reversed()) {
            val entry = entries[i]
            val m = mounted[entry]
            val visible = i in bottomVisible..topIndex || entry === peeking
            val kept = i in keptFrom until bottomVisible
            when {
                entry === heldEntry -> Unit
                visible && m == null -> {
                    val before =
                        entries.subList(i + 1, entries.size).firstNotNullOfOrNull {
                            mounted[it]?.region
                        }
                    mounted[entry] = mountEntry(entry, before)
                }
                kept || visible || entry in coverAnimating -> Unit
                m != null -> {
                    // Still on the stack: its saved values wait for it to mount again.
                    if (savedRegistry != null) {
                        savedRegistry.park(stack.savedPrefixOf(entry) + "/")
                        parked += entry
                    }
                    m.dispose()
                    region.removeChild(m.region)
                    mounted.remove(entry)
                }
            }
        }
        // Keep the map and underlying UiRegions in stack order (mounting out of order or
        // transform/bringToFront).
        val mountedOrder = mounted.keys.iterator()
        if (entries.any { it in mounted && mountedOrder.next() !== it }) {
            val ordered = entries.mapNotNull { e -> mounted[e]?.let { e to it } }
            mounted.clear()
            for ((e, m) in ordered) mounted[e] = m
            for (i in ordered.indices.reversed()) {
                val before = ordered.getOrNull(i + 1)?.second?.region
                region.moveChild(ordered[i].second.region, before)
            }
        }
        // Transitions: update shownTop before animating (a synchronous transition calls back into
        // reconcile()).
        if (newShown != null) {
            shownTop = newShown
            shownTopIndex = topIndex
        }
        if (changeTransition != null && newShown != null && depthSpan > 1) {
            val animateAll = old != null && newShown !== old
            val isFirstMount = old == null
            if (isFirstMount || animateAll) {
                for (i in bottomVisible..topIndex) {
                    val entry = entries[i]
                    val m = mounted[entry] ?: continue
                    val targetDepth = (topIndex - i).toFloat()
                    changeTransition.bindDepth(m.region, m.depthSignal)
                    val initialDepth =
                        when {
                            isFirstMount -> targetDepth
                            // The screen that was on top was showing at depth 0, even if this
                            // transition never moved it (it arrived under another transition).
                            !m.hasAnimatedDepth && entry === old -> 0f
                            !m.hasAnimatedDepth ->
                                if (i == topIndex && forward) -1f else depthSpan.toFloat()
                            else -> m.lastDepth
                        }
                    m.hasAnimatedDepth = true
                    m.lastDepth = targetDepth
                    changeTransition.animateDepth(
                        m.region,
                        targetDepth,
                        initialDepth,
                        modal = entry.route is ModalRoute,
                    ) {}
                }
                // Covered entry just beyond visibleDepth animates out to depthSpan before going
                // dormant.
                val justCoveredIdx = bottomVisible - 1
                if (animateAll && forward && justCoveredIdx >= 0) {
                    val covered = entries[justCoveredIdx]
                    val cm = mounted[covered]
                    if (cm != null) {
                        coverAnimating += covered
                        cm.lastDepth = depthSpan.toFloat()
                        changeTransition.bindDepth(cm.region, cm.depthSignal)
                        changeTransition.animateDepth(
                            cm.region,
                            depthSpan.toFloat(),
                            (depthSpan - 1).toFloat(),
                            modal = false,
                        ) {
                            if (coverAnimating.remove(covered)) reconcile()
                        }
                    }
                }
            }
        } else if (
            changeTransition != null && newShown != null && old != null && newShown !== old
        ) {
            val oldStillThere = old in entries
            val newModal = newShown.route is ModalRoute
            if (topIndex >= oldIndex || oldStillThere) {
                // Push (or replace): a covered screen goes behind; the new screen enters. The
                // departing screen is announced first, so the transition can pair shared elements.
                if (oldStillThere && !newModal) {
                    coverAnimating += old
                    mounted[old]?.let { m ->
                        changeTransition.bindDepth(m.region, m.depthSignal)
                        changeTransition.animate(m.region, ScreenChange.Cover, modal = false) {
                            if (coverAnimating.remove(old)) reconcile()
                        }
                    }
                }
                mounted[newShown]?.let { m ->
                    changeTransition.bindDepth(m.region, m.depthSignal)
                    changeTransition.animate(m.region, ScreenChange.Enter, newModal) {}
                }
            } else {
                // Pop: the screen below comes back (it was visible all along under a modal).
                val poppedModal = old.route is ModalRoute
                mounted[newShown]?.let { m ->
                    changeTransition.bindDepth(m.region, m.depthSignal)
                    changeTransition.animate(m.region, ScreenChange.Reveal, poppedModal) {}
                }
            }
        } else if (changeTransition == null) {
            for ((i, entry) in entries.withIndex()) {
                val m = mounted[entry] ?: continue
                m.depthSignal.set((topIndex - i).coerceAtLeast(0).toFloat())
            }
        }
        // States.
        for ((i, entry) in entries.withIndex()) {
            val m = mounted[entry] ?: continue
            if (entry === heldEntry) {
                m.region.setRevealed(false)
                m.region.setDormant(false)
                m.region.setInert(false)
                m.visibilitySignal.set(RouteVisibility.Hidden)
                m.owner.setActive(true)
                continue
            }
            val animatingAway = entry in coverAnimating
            val visible = i in bottomVisible..topIndex || animatingAway || entry === peeking
            val inert = heldEntry != null || animatingAway || (visible && i < topIndex)
            m.region.setRevealed(true)
            m.region.setDormant(!visible)
            m.region.setInert(inert) // input goes to the top
            m.visibilitySignal.set(
                when {
                    !visible -> RouteVisibility.Hidden
                    inert -> RouteVisibility.Visible
                    else -> RouteVisibility.Focused
                }
            )
            m.owner.setActive(visible)
        }
    }

    fun endHold(entry: NavEntry<R>) {
        if (disposed || held !== entry) return
        held = null
        holdJob?.cancel()
        reconcile()
    }

    /** A back gesture's preview: the top screen follows the finger, the one(s) below peek in. */
    fun previewPop(): BackPreview? {
        if (disposed) return null
        val top = shownTop ?: return null
        if (held != null) return null
        val topIdx = entries.indexOf(top)
        if (topIdx <= 0) return null
        val below = entries[topIdx - 1]
        val t = resolveTransition(below.route, top.route) ?: return null
        activeTransition = t
        val modal = top.route is ModalRoute
        val depthSpan = t.visibleDepth.coerceAtLeast(1)
        if (depthSpan > 1 && !modal) {
            val revealBackIdx = topIdx - depthSpan
            peeking = if (revealBackIdx >= 0) entries[revealBackIdx] else null
            reconcile() // wakes the back card that will fade in at the rear of the stack
            val lowestIdx = maxOf(0, topIdx - depthSpan)
            val targets = ArrayList<Pair<MountedEntry, Float>>(depthSpan + 1)
            for (i in topIdx downTo lowestIdx) {
                val m = mounted[entries[i]] ?: continue
                t.bindDepth(m.region, m.depthSignal)
                targets += m to (topIdx - i).toFloat()
            }
            return object : BackPreview {
                override fun progress(event: BackEvent) {
                    if (disposed) return
                    for ((m, baseDepth) in targets) {
                        t.seekDepth(m.region, baseDepth, modal = false, event)
                    }
                }

                override fun cancel() {
                    if (disposed) return
                    val peekEntry = peeking
                    peeking = null
                    for ((m, baseDepth) in targets) {
                        if (peekEntry != null && m === mounted[peekEntry]) {
                            coverAnimating += peekEntry
                            t.animateDepth(m.region, baseDepth, baseDepth, modal = false) {
                                if (coverAnimating.remove(peekEntry)) reconcile()
                            }
                        } else {
                            t.animateDepth(m.region, baseDepth, baseDepth, modal = false) {}
                        }
                    }
                    reconcile()
                }

                override fun commit() {
                    if (disposed) return
                    peeking = null
                }
            }
        }
        peeking = below
        reconcile() // wakes (or mounts) the screen below, shown and inert
        val topEntry = mounted[top] ?: return null
        val belowEntry = if (modal) null else mounted[below]
        t.bindDepth(topEntry.region, topEntry.depthSignal)
        belowEntry?.let { be -> t.bindDepth(be.region, be.depthSignal) }
        val topRegion = topEntry.region
        val belowRegion = belowEntry?.region
        return object : BackPreview {
            override fun progress(event: BackEvent) {
                if (disposed) return
                t.seek(topRegion, ScreenChange.Exit, modal, event)
                belowRegion?.let { t.seek(it, ScreenChange.Reveal, modal = false, event) }
            }

            override fun cancel() {
                if (disposed) return
                peeking = null
                t.animate(topRegion, ScreenChange.Enter, modal) {}
                if (belowRegion != null && below in mounted) {
                    coverAnimating += below // shown until it is behind again
                    t.animate(belowRegion, ScreenChange.Cover, modal = false) {
                        if (coverAnimating.remove(below)) reconcile()
                    }
                }
                reconcile()
            }

            override fun commit() {
                if (disposed) return
                peeking = null // the pop that follows animates both screens on from here
            }
        }
    }

    // Registered before mounting initial screens so every destination's own onBack is inner to
    // NavHost's.
    LocalBack.current?.let {
        onBack(enabled = { stack.canPop }, preview = { previewPop() }) { stack.pop() }
    }

    // An entry can leave while unmounted (below keepAlive, or dropped from forward history by
    // clearForwardHistory): nothing unmounts to release its values, so check on every change.
    renderEffect({ stack.entries to stack.forwardEntries }) { _, _ ->
        untrack { retention.releaseLeft() }
    }

    renderEffect({ stack.entries }) { next, _ ->
        val previousTop = entries.lastOrNull()
        entries = next
        if (parked.isNotEmpty()) {
            // A parked entry that left for good (not into forward history) won't claim its values.
            val forward = untrack { stack.forwardEntries }
            parked.removeAll { e ->
                val gone = e !in next && e !in forward
                if (gone) savedRegistry?.dropUnclaimed(stack.savedPrefixOf(e) + "/")
                gone
            }
        }
        val newTop = next.last()
        val pushed =
            newTop !== previousTop &&
                newTop !in mounted &&
                previousTop != null &&
                previousTop in next
        if (pushed && hold > Duration.ZERO) {
            // Mount the new top hidden; show it now if it is ready, else hold the old screen.
            val before: UiRegion? = null
            val m = mountEntry(newTop, before)
            mounted[newTop] = m
            if (!m.boundary.isLoading.peek()) {
                reconcile()
            } else {
                held = newTop
                holdJob?.cancel()
                // The caller's owner scope, read only when a hold starts; cancel just this job,
                // never the scope, which the caller's other work shares (OWNER-SCOPE.md).
                holdJob =
                    checkNotNull(parent) { "NavHost needs an owner" }
                        .coroutineScope
                        .launch {
                            delay(hold)
                            endHold(newTop)
                        }
                reconcile()
                // Owned by the held entry: gone with it if the push is cancelled.
                runWithOwner(m.owner) {
                    renderEffect({ m.boundary.isLoading.value }) { loading, _ ->
                        if (!loading) untrack { endHold(newTop) }
                    }
                }
            }
        } else {
            reconcile()
        }
    }

    onCleanup {
        disposed = true
        holdJob?.cancel()
        coverAnimating.clear()
        for (m in mounted.values) m.dispose()
        mounted.clear()
        for (m in ghosts) m.dispose()
        ghosts.clear()
        // After every screen's UI, so a value never closes under a screen still using it.
        retention.releaseAll()
        region.clear()
    }
}

/**
 * The values [retainedInEntry] keeps for each entry of one navigator: made on first use, closed
 * once the entry has left the stack and forward history and none of its UI is mounted (an exit
 * animation still shows it), or when the navigator goes.
 */
internal class EntryRetention(private val stack: BackStack<*>, private val hostOwner: Owner?) {
    private class Kept(val value: AutoCloseable, val dispose: () -> Unit)

    private class Slot {
        var mounts = 0
        val values = LinkedHashMap<Any, Kept>()
    }

    private val slots = HashMap<NavEntry<*>, Slot>()

    fun mounted(entry: NavEntry<*>) {
        slots.getOrPut(entry, ::Slot).mounts++
    }

    fun unmounted(entry: NavEntry<*>) {
        val slot = slots[entry] ?: return
        slot.mounts--
        if (slot.mounts == 0 && left(entry)) release(entry)
    }

    @Suppress("UNCHECKED_CAST") // Values are stored by the caller's key with the caller's type.
    fun <T : AutoCloseable> obtain(entry: NavEntry<*>, key: Any, create: () -> T): T {
        val slot = slots.getOrPut(entry, ::Slot)
        slot.values[key]?.let {
            return it.value as T
        }
        lateinit var value: T
        lateinit var dispose: () -> Unit
        // Under its own owner, a child of the navigator's: it outlives the entry's mounts and keeps
        // the entry's saved-key prefix, so saved values made inside stay keyed by the entry.
        runWithOwner(hostOwner) {
            root { d ->
                dispose = d
                LocalSavedKeyPrefix(stack.savedPrefixOf(entry)) { value = create() }
            }
        }
        slot.values[key] = Kept(value, dispose)
        return value
    }

    fun releaseLeft() {
        for ((entry, slot) in slots.entries.toList()) if (slot.mounts == 0 && left(entry))
            release(entry)
    }

    fun releaseAll() {
        val all = slots.keys.toList()
        for (entry in all) release(entry)
    }

    private fun left(entry: NavEntry<*>): Boolean = untrack {
        entry !in stack.entries && entry !in stack.forwardEntries
    }

    /** Closes [entry]'s values, newest first, each even if an earlier one throws. */
    private fun release(entry: NavEntry<*>) {
        val slot = slots.remove(entry) ?: return
        var failure: Throwable? = null
        for (kept in slot.values.values.reversed()) {
            try {
                kept.value.close()
            } catch (t: Throwable) {
                if (failure == null) failure = t else failure.addSuppressed(t)
            } finally {
                kept.dispose()
            }
        }
        if (failure != null) throw failure
    }
}

internal val LocalEntryRetention: crow.signals.Context<EntryRetention?> = contextOf(null)

/**
 * Wraps each navigator entry's content: [NavHost] calls it around every screen, and a file router
 * around every page, with the entry's route and scope; it must call `mount` once with the scope to
 * build the screen in. A DI host (crow-inject's `InjectHost`) installs it to give every screen its
 * own `Screen`-scoped graph, so navigators don't depend on any DI library. Null (the default) wraps
 * nothing.
 *
 * The value is read once, when the navigator mounts; it runs inside the entry (under
 * [CurrentEntry]), so [retainedInEntry] keeps per-entry values there.
 */
public val LocalEntryScope:
    crow.signals.Context<((route: Any, scope: UiScope, mount: (UiScope) -> Unit) -> Unit)?> =
    contextOf(null)

/**
 * A value kept for the current back-stack entry of any navigator (`NavHost`, a DI host's, a file
 * router's): [create] runs on first use; later calls with the same [key] return the same value
 * while the entry stays on the stack, sits dormant below `keepAlive`, or waits in forward history.
 * It is closed once the entry has left and none of its UI is mounted. This is the place for state a
 * screen must keep across being unmounted, the way a ViewModel lives per destination.
 *
 * [create] runs under its own owner (so effects it starts live as long as the value) with the
 * entry's saved-key prefix. Outside a navigator entry the value is made for the calling UI and
 * closed with it.
 */
public fun <T : AutoCloseable> retainedInEntry(key: Any, create: () -> T): T {
    val entry = untrack { CurrentEntry.current }
    val retention = untrack { LocalEntryRetention.current }
    if (entry != null && retention != null) return retention.obtain(entry, key, create)
    lateinit var value: T
    lateinit var dispose: () -> Unit
    root { d ->
        dispose = d
        value = create()
    }
    onCleanup {
        try {
            value.close()
        } finally {
            dispose()
        }
    }
    return value
}

private class LazyNavDepth : Read<Float>, (Float) -> Unit {
    private var current: Float = 0f
    private var backing: crow.signals.Signal<Float>? = null

    override val value: Float
        get() = (backing ?: externalSignal(current).also { backing = it }).value

    override fun peek(): Float = backing?.peek() ?: current

    override fun invoke(next: Float) = set(next)

    fun set(next: Float) {
        if (current == next && backing == null) return
        current = next
        backing?.value = next
    }
}

private class LazyRouteVisibility : Read<RouteVisibility> {
    private var current: RouteVisibility = RouteVisibility.Hidden
    private var backing: crow.signals.Signal<RouteVisibility>? = null

    override val value: RouteVisibility
        get() = (backing ?: signal(current).also { backing = it }).value

    override fun peek(): RouteVisibility = backing?.peek() ?: current

    fun set(next: RouteVisibility) {
        if (current == next && backing == null) return
        current = next
        backing?.value = next
    }
}

private class LazyBackGate(
    private val visibility: Read<RouteVisibility>,
    private val outerGate: Read<Boolean>?,
) : Read<Boolean> {
    override val value: Boolean
        get() = visibility.value == RouteVisibility.Focused && outerGate?.value != false

    override fun peek(): Boolean =
        visibility.peek() == RouteVisibility.Focused && outerGate?.peek() != false
}

private class MountedEntry(
    val region: UiRegion,
    val owner: Owner,
    val dispose: () -> Unit,
    val boundary: LoadingBoundary,
    val depthSignal: LazyNavDepth,
    val visibilitySignal: LazyRouteVisibility,
    var hasAnimatedDepth: Boolean = false,
    var lastDepth: Float = 0f,
    val exitSlot: RouteExitSlot = RouteExitSlot(),
)

/**
 * Shows [stack]: one screen per entry, built by [content] from the entry's route (read once: an
 * entry's route never changes, so `when (route)` picks its screen once). See [navHost] for what is
 * kept, when, and how pushes transition. Screens are laid out in the enclosing container; put the
 * host in a box that fills it, so a [ModalRoute] screen overlaps the one below.
 *
 * ```
 * val stack = BackStack<AppRoute>(Home)
 * NavHost(stack) { route ->
 *     when (route) {
 *         Home -> HomeScreen(onOpen = { stack.push(Profile(it)) })
 *         is Profile -> ProfileScreen(route.userId)
 *     }
 * }
 * ```
 */
@Ui
public fun <R : Any> NavHost(
    @Once stack: BackStack<R>,
    @Once keepAlive: Int = 2,
    @Once hold: Duration = 150.milliseconds,
    @Once transition: NavTransition? = LocalNavTransition.current,
    @Once transitionFor: ((from: R?, to: R) -> NavTransition?)? = null,
    content: @Ui (route: @Once R) -> Unit,
) {
    val entryScope = untrack { LocalEntryScope.current }
    navHost(currentUiScope(), stack, keepAlive, hold, transition, transitionFor) { entry, scope ->
        val route = entry.route
        if (entryScope == null) invokeUi({ content(route) }, scope)
        else entryScope(route, scope) { inner -> invokeUi({ content(route) }, inner) }
    }
}
