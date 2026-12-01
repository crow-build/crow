package crow.runtime

import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.root
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

private class Slot : UiScope, UiRegion {
    override fun openRegion(): UiRegion = Slot()

    override val scope: UiScope
        get() = this

    override fun clear() {}

    override fun setRevealed(revealed: Boolean) {}

    override fun setDormant(dormant: Boolean) {}

    override fun setInert(inert: Boolean) {}

    override fun openChild(before: UiRegion?): UiRegion = Slot()

    override fun moveChild(child: UiRegion, before: UiRegion?) {}

    override fun removeChild(child: UiRegion) {}
}

/** A transition whose animations end only when the test says, so exit ghosts linger. */
private class HeldTransition : NavTransition {
    val pending = ArrayList<() -> Unit>()

    override fun animate(region: UiRegion, change: ScreenChange, modal: Boolean, done: () -> Unit) {
        pending += done
    }

    fun finishAll() {
        val all = pending.toList()
        pending.clear()
        all.forEach { it() }
    }
}

/**
 * [retainedInEntry] under `navHost` (SCREEN-SCOPE.md slice 1): a value lives exactly as long as its
 * entry can come back, and closes after the last of its UI.
 */
class EntryRetentionTest {
    private class Value(val entryId: Long, val log: Log) : AutoCloseable {
        var closed = 0

        override fun close() {
            closed++
            log.closing(this)
        }
    }

    private class Log(val stack: BackStack<String>) {
        val ui = HashMap<Long, Int>()
        val values = HashMap<Long, Value>()
        val made = ArrayList<Value>()
        /** The navigator is going: every value closes, entries on the stack too. */
        var tearingDown = false

        fun closing(v: Value) {
            assertEquals(1, v.closed, "entry ${v.entryId}'s value closed twice")
            assertEquals(0, ui[v.entryId] ?: 0, "entry ${v.entryId}'s value closed under its UI")
            if (tearingDown) return
            assertFalse(
                stack.entries.any { it.id == v.entryId },
                "entry ${v.entryId} is still on the stack",
            )
            assertFalse(
                stack.forwardEntries.any { it.id == v.entryId },
                "entry ${v.entryId} can still come forward",
            )
        }
    }

    private fun run(seed: Int) {
        Reactivity.scheduler = Scheduler.Manual
        val random = Random(seed)
        val keepAlive = random.nextInt(4)
        val stack = BackStack("r0", maxForwardHistory = random.nextInt(4))
        val log = Log(stack)
        val transition = if (random.nextBoolean()) HeldTransition() else null
        var next = 1
        root { dispose ->
            navHost(Slot(), stack, keepAlive, Duration.ZERO, transition) { entry, _ ->
                val id = entry.id
                log.ui[id] = (log.ui[id] ?: 0) + 1
                onCleanup { log.ui[id] = log.ui.getValue(id) - 1 }
                val v = retainedInEntry("state") { Value(id, log).also { log.made += it } }
                val before = log.values[id]
                if (before != null && before.closed == 0)
                    assertSame(before, v, "seed $seed: entry $id remounted with a new value")
                log.values[id] = v
            }
            flush()
            repeat(40) {
                when (random.nextInt(7)) {
                    0,
                    1 -> stack.push("r${next++}")
                    2 -> if (stack.canPop) stack.pop()
                    3 -> stack.goForward()
                    4 -> stack.clearForwardHistory()
                    5 -> stack.replace("r${next++}")
                    6 -> transition?.finishAll()
                }
                flush()
            }
            log.tearingDown = true
            dispose()
        }
        flush()
        assertTrue(log.made.isNotEmpty())
        for (v in log.made) assertEquals(
            1,
            v.closed,
            "seed $seed: entry ${v.entryId}'s value closed ${v.closed} times by the end",
        )
    }

    @Test
    fun aValueLivesExactlyAsLongAsItsEntryCanComeBack() {
        for (seed in 0 until 300) run(seed)
    }

    @Test
    fun aValueSurvivesItsEntryBeingUnmountedBelowKeepAlive() {
        Reactivity.scheduler = Scheduler.Manual
        val stack = BackStack("a", maxForwardHistory = 2)
        val made = ArrayList<String>()
        val closed = ArrayList<String>()
        root { dispose ->
            navHost(Slot(), stack, keepAlive = 0, hold = Duration.ZERO) { entry, _ ->
                retainedInEntry("k") {
                    made += entry.route
                    AutoCloseable { closed += entry.route }
                }
            }
            flush()
            stack.push("b")
            flush()
            stack.push("c")
            flush()
            assertEquals(listOf("a", "b", "c"), made)
            stack.pop()
            flush()
            assertEquals(
                emptyList(),
                closed,
                "c waits in forward history; a and b are on the stack",
            )
            stack.pop()
            flush()
            assertEquals(listOf("a", "b", "c"), made, "a remounted with its value, not a new one")
            stack.clearForwardHistory()
            flush()
            assertEquals(
                listOf("c", "b"),
                closed.sorted().reversed(),
                "dropped from forward history: gone for good",
            )
            dispose()
        }
        flush()
        assertEquals(setOf("a", "b", "c"), closed.toSet())
    }
}
