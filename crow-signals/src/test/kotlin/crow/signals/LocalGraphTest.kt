package crow.signals

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What the compiler would generate for `var first; var last; val full by { "$first $last" };
 * Text(full)`.
 */
@OptIn(GeneratedCodeApi::class)
private class NameGraph(private val log: MutableList<String>) : LocalGraph() {
    var first = "Ada"
        private set

    var last = "Byron"
        private set

    var full = "$first $last"
        private set

    fun setFirst(v: String) {
        if (v == first) return
        first = v
        markDirty(SLOT_FIRST)
    }

    fun setLast(v: String) {
        if (v == last) return
        last = v
        markDirty(SLOT_LAST)
    }

    override fun update(mask: Long) {
        if (mask and (SLOT_FIRST or SLOT_LAST) != 0L) {
            full = "$first $last"
            log += "text=$full"
        }
    }

    companion object {
        const val SLOT_FIRST = 1L
        const val SLOT_LAST = 2L
    }
}

class LocalGraphTest {

    @Test
    fun writesAreBatchedIntoOneUpdate() = reactiveTest {
        val log = mutableListOf<String>()
        val graph = NameGraph(log)
        graph.setFirst("Grace")
        graph.setLast("Hopper")
        assertEquals(emptyList(), log, "setters never run reactions")
        flush()
        assertEquals(listOf("text=Grace Hopper"), log)
    }

    @Test
    fun equalWritesDoNothing() = reactiveTest {
        val log = mutableListOf<String>()
        val graph = NameGraph(log)
        graph.setFirst("Ada")
        flush()
        assertEquals(emptyList(), log)
    }

    @Test
    fun updatesRunBeforeRenderEffectsInTheSameFlush() = reactiveTest {
        val log = mutableListOf<String>()
        val graph = NameGraph(log)
        val trigger = signal(0)
        renderEffect({ trigger.value }) { v, _ -> if (v > 0) log += "render" }
        trigger.value = 1
        graph.setFirst("Grace")
        flush()
        assertEquals(listOf("text=Grace Byron", "render"), log)
    }

    @Test
    fun disposedGraphsDoNotUpdate() = reactiveTest {
        val log = mutableListOf<String>()
        val graph = NameGraph(log)
        graph.setFirst("Grace")
        graph.dispose()
        flush()
        assertEquals(emptyList(), log)
    }

    @Test
    fun graphIsDisposedWithItsOwner() = reactiveTest {
        val log = mutableListOf<String>()
        lateinit var graph: NameGraph
        root { dispose ->
            graph = NameGraph(log)
            dispose()
        }
        graph.setFirst("Grace")
        flush()
        assertEquals(emptyList(), log)
    }

    @Test
    fun writesInsideTrackingScopesAreRejected() = reactiveTest {
        val graph = NameGraph(mutableListOf())
        val bad =
            derived(lazy = true) {
                graph.setFirst("x")
                0
            }
        assertFailsWith<ReactiveWriteInOwnedScopeException> { bad.value }
    }
}
