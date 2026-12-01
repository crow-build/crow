package crow.signals

import kotlin.test.Test
import kotlin.test.assertEquals

/** What the compiler generates for `var count by signal(0); var liked by signal(false)` (shape). */
private class RowGraph : LocalGraph() {
    var count = 0
    var liked = false

    // Fused values: id 0 = "$count likes" (reads count), id 1 = dot color (reads liked).
    override fun ref(id: Int): Any? = if (id == 0) "$count likes" else super.ref(id)

    override fun int(id: Int): Int = if (id == 1) (if (liked) 0xF00 else 0x999) else super.int(id)

    override fun maskOf(id: Int): Long = if (id == 0) COUNT else LIKED

    // Generated inline at write sites.
    fun writeCount(v: Int) {
        if (count != v) {
            count = v
            markDirty(COUNT)
        }
    }

    fun writeLiked(v: Boolean) {
        if (liked != v) {
            liked = v
            markDirty(LIKED)
        }
    }

    companion object {
        const val COUNT = 1L
        const val LIKED = 2L
    }
}

private class Node(val log: MutableList<String>, val name: String) : Bindable<String>, IntBindable {
    override fun apply(slot: Int, value: String) {
        log += "$name=$value"
    }

    override fun applyInt(slot: Int, value: Int) {
        log += "$name=${value.toString(16)}"
    }
}

class FusedBindingTest {
    @Test
    fun fusedBindingsApplyNowAndOnlyWhenTheirSlotsChange() = reactiveTest {
        val log = ArrayList<String>()
        lateinit var g: RowGraph
        root {
            g = RowGraph()
            bind(LocalRefSlot<String>(g, 0), Node(log, "text"))
            bindInt(LocalIntSlot(g, 1), Node(log, "dot"))
        }
        assertEquals(listOf("text=0 likes", "dot=999"), log)
        log.clear()
        g.writeCount(1)
        g.writeCount(2) // batched: one update
        flush()
        assertEquals(listOf("text=2 likes"), log) // the dot's slot didn't change
        log.clear()
        g.writeLiked(true)
        g.writeLiked(true)
        flush()
        assertEquals(listOf("dot=f00"), log)
        log.clear()
        g.writeCount(2) // equal: nothing
        flush()
        assertEquals(emptyList(), log)
    }

    @Test
    fun aFusedBindingInsideABranchIsRemovedWithTheBranch() = reactiveTest {
        val log = ArrayList<String>()
        lateinit var g: RowGraph
        lateinit var disposeBranch: () -> Unit
        root {
            g = RowGraph()
            root { d ->
                disposeBranch = d
                bind(LocalRefSlot<String>(g, 0), Node(log, "branch"))
            }
        }
        disposeBranch()
        log.clear()
        g.writeCount(5)
        flush()
        assertEquals(emptyList(), log)
    }

    @Test
    fun fusedBindingsCostNoReactionNodes() = reactiveTest {
        root {
            val g = RowGraph()
            val d = bind(LocalRefSlot<String>(g, 0), Node(ArrayList(), "t"))
            assertEquals(
                true,
                d is LocalSlot,
            ) // the slot itself is the handle: nothing else allocated
        }
    }
}
