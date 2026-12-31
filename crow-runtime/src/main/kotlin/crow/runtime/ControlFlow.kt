package crow.runtime

import crow.signals.BooleanProp
import crow.signals.Owner
import crow.signals.Read
import crow.signals.Signal
import crow.signals.currentOwner
import crow.signals.derived
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.signal

/**
 * A reactive branch (RFC §6.6): what `if`/`when` statements in UI code are lowered to.
 *
 * [selector] returns the index of the branch to show (or any index [content] ignores, for
 * "nothing"); it is tracked, and the branch only changes when the index does. Each branch is
 * mounted into its own region under its own owner, so leaving a branch disposes everything it
 * created (effects, bindings, local state) and removes its nodes.
 */
public fun uiSwitch(
    scope: UiScope,
    selector: () -> Int,
    content: (index: Int, scope: UiScope) -> Unit,
) {
    val parent: Owner? = currentOwner()
    val region = scope.openRegion()
    val selected = derived { selector() }
    var branch: Owner? = null
    renderEffect({ selected.value }) { index, _ ->
        branch?.dispose()
        region.clear()
        branch =
            runWithOwner(parent) {
                root {
                    mountWhenReady(region) { scope -> content(index, scope) }
                    currentOwner()
                }
            }
    }
}

/**
 * A reactive `when (subject)` (what `when (subject)` statements in UI code with a changing subject
 * are lowered to).
 *
 * [subject] is tracked; [branchOf] maps its value to the index of the branch to show (or any index
 * [content] ignores, for "nothing") and may read reactive values too (`when (a.value) { b.value ->
 * ... }`). As with [uiSwitch], a branch only remounts when its index changes. A branch gets the
 * subject as a [Read]: when the subject changes but stays in the same branch (`is Loading ->` with
 * a new progress), the branch updates in place and keeps its local state; it never sees a value
 * that belongs to another branch, so a smart cast in it stays valid while it is being left.
 */
public fun <T> uiWhen(
    scope: UiScope,
    subject: () -> T,
    branchOf: (T) -> Int,
    content: (index: Int, subject: Read<T>, scope: UiScope) -> Unit,
) {
    val parent: Owner? = currentOwner()
    val region = scope.openRegion()
    val value = derived { subject() }
    var index = -1
    var shown = -1
    var shownValue: Signal<T>? = null
    var branch: Owner? = null
    renderEffect({
        val v = value.value
        // Track the branch conditions too; the effect's run reads the index it settled on.
        index = branchOf(v)
        v
    }) { v, _ ->
        val current = shownValue
        if (index == shown && current != null) {
            current.value = v
            return@renderEffect
        }
        branch?.dispose()
        region.clear()
        shown = index
        val i = index
        branch =
            runWithOwner(parent) {
                root {
                    val read = signal(v)
                    shownValue = read
                    mountWhenReady(region) { s -> content(i, read, s) }
                    currentOwner()
                }
            }
    }
}

/**
 * A single-branch reactive condition (`if (cond) { ... }` with no `else`, RFC §6.6): avoids `Int`
 * boxing and selector closures when [condition] is a forwarded [BooleanProp] or
 * [crow.signals.BooleanSignal].
 */
public fun uiIf(scope: UiScope, condition: BooleanProp, content: (scope: UiScope) -> Unit) {
    val parent: Owner? = currentOwner()
    val region = scope.openRegion()
    val active = derived { condition.get() }
    var branch: Owner? = null
    renderEffect({ active.value }) { show, _ ->
        branch?.dispose()
        region.clear()
        branch =
            if (show) {
                runWithOwner(parent) {
                    root {
                        mountWhenReady(region) { s -> content(s) }
                        currentOwner()
                    }
                }
            } else {
                null
            }
    }
}

/**
 * Single-branch reactive condition driven by a forwarded `Boolean` prop: when [condition] is `null`
 * (static call), mounts [content] directly if [raw] is `true` with no region or reaction; when
 * live, delegates to [uiIf].
 */
public fun uiIf(
    scope: UiScope,
    condition: BooleanProp?,
    raw: Boolean,
    content: (scope: UiScope) -> Unit,
) {
    if (condition == null) {
        if (raw) content(scope)
        return
    }
    uiIf(scope, condition, content)
}

/**
 * A keyed list (RFC §7.2): one entry per item of [each], identified by [key] (by default its index:
 * entries then never move, and each one's item updates in place).
 *
 * Each entry is mounted once, into its own region under its own owner, and lives as long as its key
 * stays in the list: when the list changes, entries whose key left are disposed (effects, bindings,
 * local state and nodes), new keys are mounted where they belong, and kept entries are moved, never
 * rebuilt. A kept entry whose item changed (a new value for the same key) receives it as a prop:
 * what it built from the item updates in place, and its local state survives. Keys must be unique
 * within the list. Key by a stable id (`key = { it.id }`), not by the item itself: a data-class
 * item that changes is a new key, so its entry would be rebuilt.
 *
 * Each entry has its own [saved] values, found again by its key after process death.
 */
@Ui
public fun <T> For(each: List<T>, key: ((T) -> Any?)? = null, content: @Ui (item: T) -> Unit) {
    val keyOf: (Int, T) -> Any? = if (key == null) { i, _ -> i } else { _, item -> key(item) }
    if (isLiveProp(each)) {
        keyedList(currentUiScope(), { each }, keyOf) { item, scope ->
            invokeUi({ content(item.value) }, scope)
        }
    } else {
        // A static list never changes: each entry gets its item as a plain value (no getter, no
        // bindings).
        keyedList(currentUiScope(), { each }, keyOf) { item, scope ->
            invokeUi(
                {
                    val value = item.peek()
                    content(value)
                },
                scope,
            )
        }
    }
}

/**
 * [For] for code that builds UI without the compiler (and what [For] lowers to).
 *
 * @param mayReturn Whether an item that just left [items] may be back (a pager's page swiped out of
 *   its window): its [savedState] values are then kept for its next mount instead of dropped.
 */
public fun <T> keyedList(
    scope: UiScope,
    items: () -> List<T>,
    key: (index: Int, item: T) -> Any?,
    mayReturn: ((item: T) -> Boolean)? = null,
    content: (item: Read<T>, scope: UiScope) -> Unit,
) {
    val parent: Owner? = currentOwner()
    val region = scope.openRegion()
    val saved = savedItems()
    var entries: List<ListEntry<T>> = emptyList()
    val byKey = HashMap<Any?, ListEntry<T>>()
    renderEffect({ items() }) { list, _ ->
        // Match the new items to entries by key.
        val next = ArrayList<ListEntry<T>>(list.size)
        val keys = HashSet<Any?>(list.size)
        for ((index, item) in list.withIndex()) {
            val k = key(index, item)
            require(keys.add(k)) { "For: duplicate key $k" }
            val entry = byKey[k]
            if (entry != null) {
                entry.item.value = item
                next += entry
            } else {
                next += ListEntry(k, signal(item))
            }
        }
        // Dispose the entries whose key left.
        for (entry in entries) {
            if (entry.key in keys) continue
            if (saved != null && mayReturn != null && mayReturn(entry.item.peek())) {
                saved.keep(entry.key)
            }
            entry.owner?.dispose()
            region.removeChild(entry.region!!)
            byKey.remove(entry.key)
        }
        // Keep the longest run of entries already in order; move the others and mount new ones,
        // from the end, each before its successor (already in its final place).
        val oldIndex = HashMap<ListEntry<T>, Int>(entries.size)
        for ((i, entry) in entries.withIndex()) oldIndex[entry] = i
        val stays = longestIncreasingRun(IntArray(next.size) { oldIndex[next[it]] ?: -1 })
        var before: UiRegion? = null
        for (i in next.indices.reversed()) {
            val entry = next[i]
            val entryRegion = entry.region
            if (entryRegion == null) {
                val r = region.openChild(before)
                entry.region = r
                entry.owner =
                    runWithOwner(parent) {
                        // The provider of the entry's saved keys is itself an owner: it stands in
                        // for the root, so an entry costs one owner either way.
                        if (saved != null) {
                            saved.item(entry.key) {
                                mountWhenReady(r) { scope -> content(entry.item, scope) }
                                currentOwner()
                            }
                        } else {
                            root {
                                mountWhenReady(r) { scope -> content(entry.item, scope) }
                                currentOwner()
                            }
                        }
                    }
                byKey[entry.key] = entry
            } else if (!stays[i]) {
                region.moveChild(entryRegion, before)
            }
            before = entry.region
        }
        entries = next
    }
}

private class ListEntry<T>(val key: Any?, val item: Signal<T>) {
    var region: UiRegion? = null
    var owner: Owner? = null
}

/**
 * Marks the positions of a longest strictly increasing subsequence of [values], ignoring negative
 * values (new entries): the entries that can stay where they are.
 */
internal fun longestIncreasingRun(values: IntArray): BooleanArray {
    val n = values.size
    val tails =
        IntArray(n) // tails[k]: index in values of the smallest tail of a run of length k + 1
    val previous = IntArray(n) { -1 }
    var length = 0
    for (i in 0 until n) {
        val v = values[i]
        if (v < 0) continue
        var lo = 0
        var hi = length
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (values[tails[mid]] < v) lo = mid + 1 else hi = mid
        }
        if (lo > 0) previous[i] = tails[lo - 1]
        tails[lo] = i
        if (lo == length) length++
    }
    val stays = BooleanArray(n)
    var i = if (length > 0) tails[length - 1] else -1
    while (i >= 0) {
        stays[i] = true
        i = previous[i]
    }
    return stays
}
