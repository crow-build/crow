package crow.signals

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class Recorder : Bindable<String>, IntBindable {
    val log = mutableListOf<String>()

    override fun apply(slot: Int, value: String) {
        log += "$slot:$value"
    }

    override fun applyInt(slot: Int, value: Int) {
        log += "$slot:#$value"
    }
}

class BindingTest {

    @Test
    fun bindAppliesNowAndOnChangesInTheRenderPhase() = reactiveTest {
        val name = signal("ada")
        val target = Recorder()
        bind(Prop { "hi " + name.value }, target, slot = 3)
        assertEquals(listOf("3:hi ada"), target.log)
        name.value = "grace"
        flush()
        assertEquals(listOf("3:hi ada", "3:hi grace"), target.log)
    }

    @Test
    fun bindIntDoesNotNeedBoxingAndStopsWithItsOwner() = reactiveTest {
        val n = signal(1)
        val target = Recorder()
        root { dispose ->
            bindInt(IntProp { n.value * 10 }, target)
            n.value = 2
            flush()
            dispose()
        }
        n.value = 3
        flush()
        assertEquals(listOf("0:#10", "0:#20"), target.log)
        assertEquals(0, subscribers(n))
    }

    @Test
    fun bindingsRunBeforeUserEffects() = reactiveTest {
        val n = signal(1)
        val log = mutableListOf<String>()
        effect({ n.value }) { v, _ -> log += "effect $v" }
        bind(
            Prop { n.value },
            object : Bindable<Int> {
                override fun apply(slot: Int, value: Int) {
                    log += "bind $value"
                }
            },
        )
        flush()
        n.value = 2
        flush()
        assertEquals(listOf("bind 1", "effect 1", "bind 2", "effect 2"), log)
    }

    @Test
    fun aBindingThatReadsNothingReactiveIsDroppedAfterApplying() = reactiveTest {
        val applied = ArrayList<String>()
        val target =
            object : Bindable<String> {
                override fun apply(slot: Int, value: String) {
                    applied += value
                }
            }
        lateinit var owner: Owner
        var constant: Disposable? = null
        root {
            owner = currentOwner()!!
            val i = 7
            constant = bind(Prop { "Item $i" }, target)
        }
        assertEquals(listOf("Item 7"), applied)
        assertTrue((constant as Owner).isDisposed) // applied once, then gone: it can never change
    }
}
