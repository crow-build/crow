package crow.runtime

import crow.signals.Signal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.signal
import crow.signals.untrack
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A recording UI with ordered regions: cells of text in a tree. */
private open class Tree : UiScope {
    val children = ArrayList<Any>()

    override fun openRegion(): UiRegion = Branch().also { children += it }

    fun render(): String =
        children
            .joinToString(" ") { child ->
                when (child) {
                    is Text -> child.text
                    is Branch -> child.render()
                    else -> ""
                }
            }
            .trim()
            .replace(Regex(" +"), " ")
}

private class Branch : Tree(), UiRegion {
    override val scope: UiScope
        get() = this

    override fun clear() = children.clear()

    override fun openChild(before: UiRegion?): UiRegion =
        Branch().also {
            children.add(if (before == null) children.size else children.indexOf(before), it)
        }

    override fun moveChild(child: UiRegion, before: UiRegion?) {
        children.remove(child)
        children.add(if (before == null) children.size else children.indexOf(before), child)
    }

    override fun removeChild(child: UiRegion) {
        children.remove(child)
    }
}

private class Text(var text: String)

/** Rows holding saved state under one compiler-assigned key, as `saved()` in a row component is. */
@Ui
private fun SavedRows(ids: List<Int>, @Once likes: HashMap<Int, Signal<Boolean>>) {
    For(ids, key = { it }) { id -> likes[id] = savedState("liked", false) }
}

private data class Item(val id: Int, val name: String)

/** [For] rows keep their saved values apart and find them again by key (issue 4). */
class ForSavedStateTest {
    @Test
    fun rowsSaveUnderTheirOwnKeysAndSurviveAProcessDeathInAnyOrder() {
        val first = SavedStateRegistry()
        val likes = HashMap<Int, Signal<Boolean>>()
        var vault: Map<String, ByteArray> = emptyMap()
        root { dispose ->
            // Two lists of the same rows on one screen don't collide either.
            LocalSavedState(first) {
                invokeUi({ SavedRows(listOf(1, 2, 3), likes) }, Tree())
                invokeUi({ SavedRows(listOf(1, 2, 3), HashMap()) }, Tree())
            }
            likes.getValue(2).value = true
            flush()
            vault = first.save()
            assertEquals(6, vault.size)
            dispose()
        }
        assertEquals(emptySet(), first.liveKeys)

        val restored = HashMap<Int, Signal<Boolean>>()
        root { dispose ->
            LocalSavedState(SavedStateRegistry(vault)) {
                invokeUi({ SavedRows(listOf(3, 2, 1), restored) }, Tree())
            }
            assertEquals(mapOf(1 to false, 2 to true, 3 to false), restored.mapValues { it.value.peek() })
            dispose()
        }
    }

    @Test
    fun aRowThatLeavesTheListStartsOver() {
        val ids = signal(listOf(1, 2))
        val likes = HashMap<Int, Signal<Boolean>>()
        root { dispose ->
            LocalSavedState(SavedStateRegistry()) {
                invokeUi({ SavedRows(ids.value, likes) }, Tree())
            }
            likes.getValue(2).value = true
            ids.value = listOf(1)
            flush()
            ids.value = listOf(1, 2)
            flush()
            assertEquals(false, likes.getValue(2).peek())
            dispose()
        }
    }
}

private class Log {
    val mounts = ArrayList<Int>()
    val disposed = ArrayList<Int>()
}

/**
 * A row showing [name] (live when the argument is), with local state: the id it was mounted for.
 */
@Ui
private fun Row(id: Int, name: String, log: Log) {
    val cell = Text("")
    (currentUiScope() as Tree).children += cell
    val mountedFor = untrack { id }
    log.mounts += mountedFor
    onCleanup { log.disposed += mountedFor }
    val live = liveProp(name)
    if (live == null) cell.text = untrack { name }
    else renderEffect({ live.get() }) { v, _ -> cell.text = "$mountedFor:$v" }
}

@Ui
private fun Rows(items: Signal<List<Item>>, log: Log) {
    For(items.value, key = { it.id }) { item -> Row(item.id, item.name, log) }
}

private val Fixed = listOf(Item(1, "a"), Item(2, "b"))

@Ui
private fun StaticRows(log: Log) {
    For(Fixed) { item -> Row(item.id, item.name, log) }
}

class ForTest {
    private fun mount(items: Signal<List<Item>>, log: Log): Tree {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val tree = Tree()
        root { invokeUi({ Rows(items, log) }, tree) }
        flush()
        return tree
    }

    @Test
    fun mountsOneEntryPerItemInOrder() {
        val log = Log()
        val tree = mount(signal(listOf(Item(1, "a"), Item(2, "b"), Item(3, "c"))), log)
        assertEquals("1:a 2:b 3:c", tree.render())
        assertEquals(listOf(1, 2, 3), log.mounts.sorted())
    }

    @Test
    fun aListChangedWhileAnEntryMountsShowsOnlyTheNewEntry() {
        val items = signal(listOf(1))
        val log = ArrayList<String>()
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val tree = Tree()
        root {
            keyedList(tree, { items.value }, { _, item -> item }) { item, scope ->
                val id = item.peek()
                log += "start $id"
                (scope as Tree).children += Text("$id:head")
                // What a component does that writes its own state and flushes as it is created.
                if (id == 1) flush { items.value = listOf(2) }
                scope.children += Text("$id:tail")
                log += "end $id"
            }
        }
        flush()
        assertEquals("2:head 2:tail", tree.render())
        assertEquals(listOf("start 1", "end 1", "start 2", "end 2"), log)
    }

    @Test
    fun reorderingMovesEntriesWithoutRebuildingThem() {
        val log = Log()
        val items = signal(listOf(Item(1, "a"), Item(2, "b"), Item(3, "c"), Item(4, "d")))
        val tree = mount(items, log)
        items.value = listOf(Item(4, "d"), Item(2, "b"), Item(1, "a"), Item(3, "c"))
        flush()
        assertEquals("4:d 2:b 1:a 3:c", tree.render())
        assertEquals(4, log.mounts.size)
        assertEquals(emptyList(), log.disposed)
    }

    @Test
    fun insertsAndRemovesWhereTheyBelong() {
        val log = Log()
        val items = signal(listOf(Item(1, "a"), Item(2, "b"), Item(3, "c")))
        val tree = mount(items, log)
        items.value = listOf(Item(5, "e"), Item(1, "a"), Item(4, "d"), Item(3, "c"))
        flush()
        assertEquals("5:e 1:a 4:d 3:c", tree.render())
        assertEquals(listOf(2), log.disposed)
        assertEquals(listOf(1, 2, 3, 4, 5), log.mounts.sorted())
        items.value = emptyList()
        flush()
        assertEquals("", tree.render())
        assertEquals(listOf(1, 2, 3, 4, 5), log.disposed.sorted())
    }

    @Test
    fun aChangedItemUpdatesItsEntryInPlace() {
        val log = Log()
        val items = signal(listOf(Item(1, "a"), Item(2, "b")))
        val tree = mount(items, log)
        items.value = listOf(Item(1, "a"), Item(2, "B"))
        flush()
        // Same entry (mounted once, for id 2), new name.
        assertEquals("1:a 2:B", tree.render())
        assertEquals(2, log.mounts.size)
        assertEquals(emptyList(), log.disposed)
    }

    @Test
    fun aStaticListMountsOnce() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val log = Log()
        val tree = Tree()
        root { invokeUi({ StaticRows(log) }, tree) }
        flush()
        assertEquals("a b", tree.render())
    }

    @Test
    fun duplicateKeysAreRejected() {
        val log = Log()
        assertFailsWith<IllegalArgumentException> {
            mount(signal(listOf(Item(1, "a"), Item(1, "b"))), log)
        }
    }

    @Test
    fun theLongestRunInOrderStays() {
        assertContentEquals(
            booleanArrayOf(false, true, true, false),
            longestIncreasingRun(intArrayOf(3, 1, 2, 0)),
        )
        assertContentEquals(
            booleanArrayOf(true, false, true, true),
            longestIncreasingRun(intArrayOf(0, -1, 1, 2)),
        )
        assertContentEquals(booleanArrayOf(), longestIncreasingRun(intArrayOf()))
    }
}

/** A list of Ints built in the call: `For` is generic, so it hands the lambda a boxed item. */
@Ui
private fun IntCells(out: MutableList<Int>) {
    For((1..3).toList()) { i -> out.add(i) }
}

class ForPrimitiveItemsTest {
    @Test
    fun aLambdaWithAPrimitiveItemMountsUnderAGenericCaller() {
        // Was a NullPointerException: the lambda's Int parameter unboxed the null For passes with
        // the getter.
        val out = ArrayList<Int>()
        root { invokeUi({ IntCells(out) }, Tree()) }
        assertEquals(listOf(1, 2, 3), out.sorted())
    }
}

/** Entries that read an unready value as they mount, under Loading. */
@Ui
private fun WaitingCells(details: crow.signals.Resource<String>, out: MutableList<String>) {
    Loading(fallback = {}) {
        For(listOf("a", "b")) { k -> out += k + "=" + details.value }
    }
}

class ForUnderLoadingTest {
    @Test
    fun entriesThatReadAnUnreadyValueWaitInsteadOfFailing() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val reply = kotlinx.coroutines.CompletableDeferred<String>()
        val out = ArrayList<String>()
        root {
            val details = crow.signals.resource { reply.await() }
            invokeUi({ WaitingCells(details, out) }, Tree())
        }
        flush()
        assertEquals(emptyList(), out)
        reply.complete("Ada")
        flush()
        assertEquals(listOf("a=Ada", "b=Ada"), out.sorted())
    }
}
