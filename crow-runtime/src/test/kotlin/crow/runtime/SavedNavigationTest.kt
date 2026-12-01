package crow.runtime

import crow.signals.Signal
import crow.signals.flush
import crow.signals.root
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A minimal UI that records regions (enough for a NavHost). */
private open class SavedTree : UiScope {
    override fun openRegion(): UiRegion = SavedNode()
}

private class SavedNode : SavedTree(), UiRegion {
    override val scope: UiScope
        get() = this

    override fun clear() {}

    override fun setRevealed(revealed: Boolean) {}

    override fun setDormant(dormant: Boolean) {}

    override fun setInert(inert: Boolean) {}

    override fun openChild(before: UiRegion?): UiRegion = SavedNode()

    override fun moveChild(child: UiRegion, before: UiRegion?) {}

    override fun removeChild(child: UiRegion) {}
}

private sealed interface SavedDest

private data object SavedHome : SavedDest

private data class SavedItem(val id: Int) : SavedDest

private val SavedDestSaver =
    Saver<SavedDest>(
        save = { d -> if (d is SavedItem) listOf("item", d.id) else "home" },
        restore = { s -> if (s is List<*>) SavedItem(s[1] as Int) else SavedHome },
    )

private class SavedProcess {
    lateinit var stack: BackStack<SavedDest>
    val drafts = HashMap<Int, Signal<String>>()
}

@Ui
private fun SavedItemScreen(@Once id: Int, process: SavedProcess) {
    process.drafts[id] = savedState("draft", "")
}

@Ui
private fun SavedApp(process: SavedProcess) {
    val stack = savedBackStack("main", SavedHome, SavedDestSaver)
    process.stack = stack
    NavHost(stack) { route ->
        when (route) {
            is SavedHome -> {}
            is SavedItem -> SavedItemScreen(route.id, process)
        }
    }
}

class SavedNavigationTest {
    private fun run(registry: SavedStateRegistry, body: (SavedProcess) -> Unit) {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val process = SavedProcess()
        root { dispose ->
            LocalSavedState(registry) { invokeUi({ SavedApp(process) }, SavedTree()) }
            flush()
            body(process)
            dispose()
        }
    }

    @Test
    fun theBackStackAndEachScreensValuesComeBackAfterProcessDeath() {
        val first = SavedStateRegistry()
        var vault: Map<String, ByteArray> = emptyMap()
        var itemEntryId = 0L
        run(first) { p ->
            p.stack.push(SavedItem(7))
            flush()
            itemEntryId = p.stack.top.id
            p.drafts.getValue(7).value = "half-typed review"
            vault = first.save()
        }

        run(SavedStateRegistry(vault)) { p ->
            assertEquals(listOf(SavedHome, SavedItem(7)), p.stack.entries.map { it.route })
            assertEquals(itemEntryId, p.stack.top.id) // same ids, so the screen finds its values
            assertEquals("half-typed review", p.drafts.getValue(7).value)
            p.stack.push(SavedItem(8)) // new entries never reuse a restored id
            flush()
            assertEquals(itemEntryId + 1, p.stack.top.id)
        }
    }

    // A host keeps priority keys in its most reliable store (Android's Bundle before a disk
    // spill): back stacks are tagged, the tag survives the round trip, and clear() is heard.
    @Test
    fun backStacksAreTaggedAsPriorityAndClearIsHeard() {
        val first = SavedStateRegistry()
        var saved: Map<String, ByteArray> = emptyMap()
        var priority: Set<String> = emptySet()
        run(first) { p ->
            p.stack.push(SavedItem(3))
            flush()
            saved = first.save()
            priority = first.priorityKeys
        }
        assertEquals(1, priority.size, "only the back stack: $priority")
        assertTrue(priority.single() in saved)
        assertTrue(saved.keys.any { it !in priority }, "screens' values aren't priority")

        val restored = SavedStateRegistry(saved, priority)
        assertEquals(priority, restored.priorityKeys, "tagged before anything claims it")
        var cleared = 0
        restored.addClearListener { cleared++ }
        restored.clear()
        assertEquals(1, cleared)
        assertTrue(restored.priorityKeys.isEmpty())
    }

    // A library's own saved value (a router's stacks): restored once, saved as priority.
    @Test
    fun savedEntryRestoresOnceAndSavesWhatItsLambdaReturns() {
        val first = SavedStateRegistry()
        var state = listOf("a", "b")
        root { dispose ->
            LocalSavedState(first) {
                assertEquals(null, savedEntry("lib", priority = true) { state })
            }
            state = listOf("a", "b", "c")
            val saved = first.save()
            assertTrue(first.priorityKeys.single() == "lib")
            val second = SavedStateRegistry(saved, first.priorityKeys)
            LocalSavedState(second) {
                assertEquals(listOf("a", "b", "c"), savedEntry("lib") { state })
            }
            dispose()
        }
    }

    // A screen deeper than keepAlive is unmounted while still on the stack; when the user comes
    // back it must find the saved values it had (it used to start over, unlike after process
    // death).
    @Test
    fun screensBelowKeepAliveKeepSavedValuesUntilTheyLeaveTheStack() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val registry = SavedStateRegistry()
        val stack = BackStack<String>("home") // not a saved stack: the host still parks values
        val seen = ArrayList<String>()
        root {
            LocalSavedState(registry) {
                navHost(SavedTree(), stack, keepAlive = 0, hold = kotlin.time.Duration.ZERO) {
                    entry,
                    _ ->
                    val n = savedState("n", 0)
                    seen += "${entry.route}:${n.peek()}"
                    n.value = n.peek() + 5
                }
            }
        }
        flush()
        stack.push("a")
        flush() // home is unmounted below keepAlive = 0
        stack.pop()
        flush()
        assertEquals(listOf("home:0", "a:0", "home:5"), seen)

        stack.push("b")
        flush() // home parked again, then leaves the stack for good
        val homePrefix = stack.savedPrefixOf(stack.entries.first()) + "/"
        assertTrue(registry.unclaimedKeys.any { it.startsWith(homePrefix) })
        stack.set(listOf("c"))
        flush()
        assertTrue(
            registry.unclaimedKeys.none { it.startsWith(homePrefix) },
            "${registry.unclaimedKeys}",
        )
    }

    // TabSet's docs promise evicted tabs come back with their saved state.
    @Test
    fun evictedTabsKeepSavedValuesUntilClosed() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val registry = SavedStateRegistry()
        val tabs = TabSet(listOf("x" to "X", "y" to "Y"), maxAlive = 1)
        val seen = ArrayList<String>()
        root {
            LocalSavedState(registry) {
                tabSetHost(SavedTree(), tabs) { entry, _ ->
                    val n = savedState("n", 0)
                    seen += "${entry.key}:${n.peek()}"
                    n.value = n.peek() + 1
                }
            }
        }
        flush()
        tabs.activate("y")
        flush() // x evicted (maxAlive = 1)
        tabs.activate("x")
        flush()
        assertEquals(listOf("x:0", "y:0", "x:1"), seen)

        tabs.activate("y")
        flush()
        val xPrefix = tabs.savedPrefixOf(tabs.entries.first()) + "/"
        assertTrue(registry.unclaimedKeys.any { it.startsWith(xPrefix) })
        tabs.close("x")
        flush()
        assertTrue(
            registry.unclaimedKeys.none { it.startsWith(xPrefix) },
            "${registry.unclaimedKeys}",
        )
    }
}
