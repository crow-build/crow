package crow.runtime

import crow.signals.Crow
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.resource
import crow.signals.root
import crow.signals.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** A recording UI with ordered regions that can be hidden, dormant or inert. */
private open class Screenful : UiScope {
    val children = ArrayList<Any>()

    override fun openRegion(): UiRegion = Place().also { children += it }

    /** What is drawn: text of revealed, non-dormant content; inert content in brackets. */
    fun render(inert: Boolean = false): String =
        children
            .joinToString(" ") { child ->
                when (child) {
                    is Words -> if (inert) "[${child.text}]" else child.text
                    is Place ->
                        if (child.shown && !child.asleep) child.render(inert || child.blocked)
                        else ""
                    else -> ""
                }
            }
            .trim()
            .replace(Regex(" +"), " ")
}

private class Place : Screenful(), UiRegion {
    var shown = true
    var asleep = false
    var blocked = false
    override val scope: UiScope
        get() = this

    override fun clear() = children.clear()

    override fun setRevealed(revealed: Boolean) {
        shown = revealed
    }

    override fun setDormant(dormant: Boolean) {
        asleep = dormant
    }

    override fun setInert(inert: Boolean) {
        blocked = inert
    }

    override fun openChild(before: UiRegion?): UiRegion =
        Place().also {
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

private class Words(var text: String)

private sealed interface Dest

private data class Page(val name: String) : Dest

private data class Dialog(val name: String) : Dest, ModalRoute

private data class Pick(val name: String) : Dest, ResultRoute<String>

private class Journal {
    val mounted = ArrayList<String>()
    val disposed = ArrayList<String>()
    val results = ArrayList<String?>()
    val backs = ArrayList<String>()
}

/** A screen showing its name and a local counter (state that must survive covering). */
@Ui
private fun PageScreen(@Once name: String, journal: Journal, counter: CounterBox) {
    val words = Words(name)
    (currentUiScope() as Screenful).children += words
    journal.mounted += name
    onCleanup { journal.disposed += name }
    val count = signal(0)
    counter.counters[name] = count
    renderEffect({ count.value }) { v, _ -> words.text = if (v == 0) name else "$name#$v" }
}

private class CounterBox {
    val counters = HashMap<String, crow.signals.Signal<Int>>()
}

@Ui
private fun App(
    @Once stack: BackStack<Dest>,
    journal: Journal,
    counters: CounterBox,
    @Once keepAlive: Int,
    @Once hold: Duration,
) {
    NavHost(stack, keepAlive = keepAlive, hold = hold) { route ->
        when (route) {
            is Page -> PageScreen(route.name, journal, counters)
            is Dialog -> PageScreen(route.name, journal, counters)
            is Pick -> PageScreen(route.name, journal, counters)
        }
    }
}

class NavigationTest {
    private val journal = Journal()
    private val counters = CounterBox()
    private val back = BackDispatcher()

    private fun host(
        stack: BackStack<Dest>,
        keepAlive: Int = 2,
        hold: Duration = Duration.ZERO,
        extra: @Ui () -> Unit = {},
    ): Screenful {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val ui = Screenful()
        root {
            LocalBack(back) {
                invokeUi(
                    {
                        App(stack, journal, counters, keepAlive, hold)
                        extra()
                    },
                    ui,
                )
            }
        }
        flush()
        return ui
    }

    @Test
    fun reorderingDeepHistoryReadsEachEntryABoundedNumberOfTimes() {
        val stack = BackStack(0)
        stack.set((0 until 512).toList())
        val old = stack.entries
        var reads = 0
        stack.transform {
            object : AbstractList<NavEntry<Int>>() {
                override val size = old.size
                override fun get(index: Int): NavEntry<Int> {
                    reads++
                    return old[old.lastIndex - index]
                }
            }
        }
        assertTrue(reads < 12 * old.size, "Reordering took $reads reads")
        assertSame(old.first(), stack.top)
    }

    @Test
    fun coveredScreensKeepTheirStateAndAreDormant() {
        val stack = BackStack<Dest>(Page("home"))
        val ui = host(stack)
        counters.counters.getValue("home").value = 3
        flush()
        assertEquals("home#3", ui.render())
        stack.push(Page("profile"))
        flush()
        assertEquals("profile", ui.render()) // home is mounted but dormant
        assertEquals(emptyList(), journal.disposed)
        stack.pop()
        flush()
        assertEquals("home#3", ui.render()) // same instance, state intact
        assertEquals(listOf("profile"), journal.disposed)
        assertEquals(listOf("home", "profile"), journal.mounted)
    }

    @Test
    fun entriesBeyondKeepAliveAreDisposedAndMountedAgainOnReturn() {
        val stack = BackStack<Dest>(Page("a"))
        val ui = host(stack, keepAlive = 1)
        stack.push(Page("b"))
        stack.push(Page("c"))
        flush()
        // b was pushed and covered in the same frame: never shown, never mounted. a is beyond
        // keepAlive.
        assertEquals(listOf("a"), journal.disposed)
        stack.pop()
        flush()
        assertEquals("b", ui.render())
        stack.pop()
        flush()
        assertEquals("a", ui.render())
        assertEquals(listOf("a", "c", "b", "a"), journal.mounted)
    }

    @Test
    fun aModalKeepsTheScreenBelowVisibleButInert() {
        val stack = BackStack<Dest>(Page("home"))
        val ui = host(stack)
        stack.push(Dialog("confirm"))
        flush()
        assertEquals("[home] confirm", ui.render())
        stack.pop()
        flush()
        assertEquals("home", ui.render())
    }

    @Test
    fun finishDeliversAResultOnceAndOnlyPopsItsOwnEntry() {
        val stack = BackStack<Dest>(Page("home"))
        lateinit var launcher: ResultLauncher<Dest, String>
        host(stack, extra = {})
        // A launcher belongs to an entry: create it inside the home screen's owner.
        crow.signals.runWithOwner(null) {}
        val homeStack = stack
        val captured = ArrayList<String?>()
        // Re-host with a screen that creates a launcher.
        val stack2 = BackStack<Dest>(Page("home"))
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val ui = Screenful()
        root {
            LocalBack(back) {
                invokeUi(
                    {
                        NavHost(stack2, hold = 0.milliseconds) { route ->
                            if (route == Page("home"))
                                launcher = stack2.resultLauncher { captured += it }
                            PageScreen(
                                (route as? Page)?.name ?: (route as Pick).name,
                                journal,
                                counters,
                            )
                        }
                    },
                    ui,
                )
            }
        }
        flush()
        launcher.launch(Pick("picker"))
        flush()
        val picker = stack2.top
        assertEquals("picker", ui.render())
        picker.finish("photo.jpg")
        picker.finish("again") // idempotent: already gone
        flush()
        assertEquals(listOf<String?>("photo.jpg"), captured)
        assertEquals("home", ui.render())
        launcher.launch(Pick("picker2"))
        flush()
        stack2.pop() // left without a result
        flush()
        assertEquals(listOf("photo.jpg", null), captured)
        assertTrue(homeStack.entries.size == 1)
    }

    @Test
    fun aResultForAnEvictedCallerIsDeliveredWhenItMountsAgain() {
        val stack = BackStack<Dest>(Page("home"))
        val captured = ArrayList<String?>()
        lateinit var launcher: ResultLauncher<Dest, String>
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val ui = Screenful()
        root {
            invokeUi(
                {
                    NavHost(stack, keepAlive = 0, hold = 0.milliseconds) { route ->
                        if (route == Page("home"))
                            launcher = stack.resultLauncher { captured += it }
                        PageScreen(
                            if (route is Page) route.name else (route as Pick).name,
                            journal,
                            counters,
                        )
                    }
                },
                ui,
            )
        }
        flush()
        launcher.launch(Pick("picker"))
        flush()
        assertEquals(
            listOf("home"),
            journal.disposed,
        ) // keepAlive = 0: home is disposed while covered
        stack.top.finish("ok")
        flush()
        // home mounted again, created its launcher again, and got the result exactly once.
        assertEquals(listOf<String?>("ok"), captured)
        assertEquals("home", ui.render())
    }

    @Test
    fun pushForResultSuspendsUntilFinishOrPop() {
        val stack = BackStack<Dest>(Page("home"))
        host(stack)
        var result: String? = "unset"
        CoroutineScope(Dispatchers.Crow).launch { result = stack.pushForResult(Pick("p")) }
        flush()
        assertEquals("p", (stack.top.route as Pick).name)
        stack.top.finish("yes")
        flush()
        assertEquals("yes", result)
        CoroutineScope(Dispatchers.Crow).launch { result = stack.pushForResult(Pick("q")) }
        flush()
        stack.pop()
        flush()
        assertNull(result)
    }

    @Test
    fun backPopsTheStackAndInnerHandlersWin() {
        val stack = BackStack<Dest>(Page("home"))
        val consumeInner = signal(false)
        val ui =
            host(
                stack,
                extra = { onBack(enabled = { consumeInner.value }) { journal.backs += "inner" } },
            )
        assertFalse(back.dispatch()) // nothing to pop, inner disabled
        stack.push(Page("detail"))
        flush()
        assertTrue(back.dispatch())
        flush()
        assertEquals("home", ui.render())
        consumeInner.value = true
        stack.push(Page("detail"))
        flush()
        assertTrue(back.dispatch())
        assertEquals(listOf("inner"), journal.backs)
        assertEquals(2, stack.entries.size)
    }

    @Test
    fun aPushHoldsThePreviousScreenUntilTheNextIsReady() {
        val stack = BackStack<Dest>(Page("home"))
        val data = CompletableDeferred<String>()
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val ui = Screenful()
        root {
            invokeUi(
                {
                    NavHost(stack, hold = 10_000.milliseconds) { route ->
                        if (route == Page("slow")) {
                            val r = resource { data.await() }
                            Slow(r)
                        } else {
                            PageScreen((route as Page).name, journal, counters)
                        }
                    }
                },
                ui,
            )
        }
        flush()
        stack.push(Page("slow"))
        flush()
        assertEquals("[home]", ui.render()) // held: old screen visible but inert, new one hidden
        data.complete("loaded")
        flush()
        flush()
        assertEquals("loaded", ui.render())
    }

    @Test
    fun aHeldPushShowsAfterTheHoldEvenIfNotReady() {
        val stack = BackStack<Dest>(Page("home"))
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val ui = Screenful()
        val never = CompletableDeferred<String>()
        root {
            invokeUi(
                {
                    NavHost(stack, hold = 30.milliseconds) { route ->
                        if (route == Page("slow")) Slow(resource { never.await() })
                        else PageScreen((route as Page).name, journal, counters)
                    }
                },
                ui,
            )
        }
        flush()
        stack.push(Page("slow"))
        flush()
        assertEquals("[home]", ui.render())
        Thread.sleep(200)
        flush()
        assertEquals(
            "",
            ui.render(),
        ) // the slow screen shows (its text is not ready yet); home is dormant
        stack.pop() // back during or after the hold returns to home
        flush()
        assertEquals("home", ui.render())
    }

    @Test
    fun setKeepsTheEqualPrefixAndPopToTrims() {
        val stack = BackStack<Dest>(Page("a"))
        host(stack)
        stack.push(Page("b"))
        val b = stack.top
        stack.push(Page("c"))
        stack.set(listOf(Page("a"), Page("b"), Page("x")))
        assertTrue(stack.entries[1] === b)
        assertTrue(stack.popTo { it == Page("a") })
        assertEquals(listOf<Dest>(Page("a")), stack.entries.map { it.route })
        assertFalse(stack.popTo { it == Page("zzz") })
    }

    @Test
    fun currentEntryReturnsDestinationEntryAndFinishesIt() {
        val stack = BackStack<Dest>(Page("home"))
        val captured = ArrayList<String?>()
        val seenEntries = ArrayList<NavEntry<*>>()
        val childEntries = ArrayList<NavEntry<*>>()
        val effectEntries = ArrayList<NavEntry<*>>()
        lateinit var launcher: ResultLauncher<Dest, String>
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val ui = Screenful()
        root {
            invokeUi(
                {
                    NavHost(stack, hold = 0.milliseconds) { route ->
                        val entry = currentEntry()
                        seenEntries += entry
                        EntryReader(childEntries, effectEntries)
                        if (route == Page("home"))
                            launcher = stack.resultLauncher { captured += it }
                        PageScreen(
                            if (route is Page) route.name else (route as Pick).name,
                            journal,
                            counters,
                        )
                    }
                },
                ui,
            )
        }
        flush()
        val homeEntry = stack.top
        assertSame(homeEntry, seenEntries.single())
        assertSame(homeEntry, childEntries.single())
        assertSame(homeEntry, effectEntries.single())

        launcher.launch(Pick("picker"))
        flush()
        val pickerEntry = stack.top
        assertSame(pickerEntry, seenEntries.last())
        assertSame(pickerEntry, childEntries.last())
        assertSame(pickerEntry, effectEntries.last())

        // Finishing through the entry returned by currentEntry() delivers the result and pops it.
        childEntries.last().finish("chosen")
        flush()
        assertEquals(listOf<String?>("chosen"), captured)
        assertEquals("home", ui.render())
    }

    @Test
    fun currentEntryThrowsOutsideNavHost() {
        val noOwner = assertFailsWith<IllegalStateException> { currentEntry() }
        assertTrue(
            noOwner.message?.contains("NavHost destination") == true,
            "Unexpected message: ${noOwner.message}",
        )

        val withOwner =
            assertFailsWith<IllegalStateException> {
                root { currentEntry() }
            }
        assertTrue(
            withOwner.message?.contains("NavHost destination") == true,
            "Unexpected message: ${withOwner.message}",
        )
    }

    @Test
    fun currentEntryReturnsInnermostEntryInNestedNavHost() {
        val outerStack = BackStack<Dest>(Page("outer"))
        val innerStack = BackStack<Dest>(Page("inner-1"))
        var outerBefore: NavEntry<*>? = null
        var outerAfter: NavEntry<*>? = null
        val innerEntries = ArrayList<NavEntry<*>>()
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val ui = Screenful()
        root {
            invokeUi(
                {
                    NavHost(outerStack, hold = 0.milliseconds) { _ ->
                        outerBefore = currentEntry()
                        NavHost(innerStack, hold = 0.milliseconds) { innerRoute ->
                            innerEntries += currentEntry()
                            PageScreen((innerRoute as Page).name, journal, counters)
                        }
                        outerAfter = currentEntry()
                    }
                },
                ui,
            )
        }
        flush()
        assertSame(outerStack.top, outerBefore)
        assertSame(outerStack.top, outerAfter)
        assertEquals(1, innerEntries.size)
        assertSame(innerStack.top, innerEntries[0])
        assertTrue(innerEntries[0] !== outerStack.top)

        innerStack.push(Page("inner-2"))
        flush()
        assertEquals(2, innerEntries.size)
        assertSame(innerStack.top, innerEntries[1])
        assertEquals("inner-2", ui.render())

        // Finishing the innermost entry pops only the inner stack.
        innerEntries[1].finish()
        flush()
        assertEquals(1, outerStack.entries.size)
        assertEquals(1, innerStack.entries.size)
        assertEquals("inner-1", ui.render())
    }

    @Test
    fun initialMultiEntryStackLetsTopDestinationInterceptBackBeforeNavHost() {
        val back = BackDispatcher()
        val stack = BackStack<Dest>(Page("home"))
        stack.push(Page("details")) // multi-entry stack already present before NavHost mounts
        var intercepted = 0
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val ui = Screenful()
        root {
            LocalBack(back) {
                invokeUi(
                    {
                        NavHost(stack, hold = 0.milliseconds) { route ->
                            if (route == Page("details")) {
                                onBack(enabled = { intercepted == 0 }) { intercepted++ }
                            }
                            PageScreen((route as Page).name, journal, counters)
                        }
                    },
                    ui,
                )
            }
        }
        flush()
        assertEquals("details", ui.render())
        assertTrue(back.dispatch())
        flush()
        assertEquals(1, intercepted)
        assertEquals("details", ui.render()) // top screen intercepted before NavHost popped
        assertTrue(back.dispatch())
        flush()
        assertEquals("home", ui.render()) // once disabled, NavHost pops as expected
    }

    // Hooks a router built on BackStack uses (crow-router): retain keeps the kept entries (and
    // their ids), saveState/restoreState round-trip ids and routes through the saved-state codec.
    @Test
    fun retainKeepsTheKeptEntriesAndSaveStateRoundTripsIds() {
        val stack = BackStack("a")
        stack.push("b")
        stack.push("c")
        stack.push("d")
        val kept = stack.entries.filter { it.route != "b" && it.route != "d" }
        assertTrue(stack.retain { it.route != "b" && it.route != "d" })
        assertEquals(kept, stack.entries, "the same entry objects")
        assertFalse(stack.retain { false }, "a stack can't be emptied")
        assertEquals(listOf("a", "c"), stack.entries.map { it.route })

        val saver = Saver<String>(save = { it }, restore = { it as String })
        val saved = SavedCodec.decode(SavedCodec.encode(stack.saveState(saver)))
        val restored = BackStack("x")
        assertTrue(restored.restoreState(saved, saver))
        assertEquals(
            stack.entries.map { it.id to it.route },
            restored.entries.map { it.id to it.route },
        )
        // Ids 1–4 were issued (d's 4 left with retain): the next is 5, never a removed entry's.
        assertEquals(5L, restored.push("e").id, "new entries never reuse an id")
        assertFalse(BackStack("y").restoreState("not a stack", saver))
    }

    @Test
    fun lazyNavDepthVisibilityAndBackGateTrackLateSubscribers() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val back = BackDispatcher()
        val stack = BackStack<Dest>(Page("home"))
        val ui = Screenful()
        lateinit var homeDepth: crow.signals.Read<Float>
        lateinit var homeVis: crow.signals.Read<RouteVisibility>
        val seenDepth = ArrayList<Float>()
        val seenVis = ArrayList<RouteVisibility>()
        var detailBackCount = 0
        var homeBackCount = 0
        var subOwner: crow.signals.Owner? = null

        val dispose = root { d ->
            LocalBack(back) {
                invokeUi(
                    {
                        NavHost(stack, hold = 0.milliseconds, transition = null) { route ->
                            when (route) {
                                Page("home") -> {
                                    homeDepth = navDepth()
                                    homeVis = routeVisibility()
                                    subOwner = crow.signals.currentOwner()
                                    onBack { homeBackCount++ }
                                    PageScreen("home", journal, counters)
                                }
                                else -> {
                                    onBack(enabled = { detailBackCount == 0 }) {
                                        detailBackCount++
                                    }
                                    PageScreen((route as Page).name, journal, counters)
                                }
                            }
                        }
                    },
                    ui,
                )
            }
            d
        }
        flush()

        // Push details BEFORE subscribing to homeDepth/homeVis so writes happen while unbacked.
        stack.push(Page("details"))
        flush()
        assertEquals(1f, homeDepth.peek())
        assertEquals(RouteVisibility.Hidden, homeVis.peek())
        // Only the focused top screen's onBack fires (LazyBackGate closes home's handler).
        assertTrue(back.dispatch())
        flush()
        assertEquals(1, detailBackCount)
        assertEquals(0, homeBackCount)

        // Now attach late observers to homeDepth and homeVis, then pop back to home.
        crow.signals.runWithOwner(subOwner) {
            renderEffect({ homeDepth.value }) { v, _ -> seenDepth += v }
            renderEffect({ homeVis.value }) { v, _ -> seenVis += v }
        }
        flush()
        assertEquals(listOf(1f), seenDepth)
        assertEquals(listOf(RouteVisibility.Hidden), seenVis)

        // Pop details (details onBack now disabled -> NavHost pops).
        assertTrue(back.dispatch())
        flush()
        assertEquals(listOf(1f, 0f), seenDepth)
        assertEquals(listOf(RouteVisibility.Hidden, RouteVisibility.Focused), seenVis)
        // Home is focused again -> home's onBack now fires.
        assertTrue(back.dispatch())
        flush()
        assertEquals(1, homeBackCount)

        dispose()
    }
}

/** Reads [currentEntry] from a child component and inside a tracked effect. */
@Ui
private fun EntryReader(
    @Once direct: MutableList<NavEntry<*>>,
    @Once fromEffect: MutableList<NavEntry<*>>,
) {
    direct += currentEntry()
    renderEffect({ currentEntry() }) { e, _ -> fromEffect += e }
}

/** Shows a resource's value once loaded. */
@Ui
private fun Slow(value: crow.signals.Resource<String>) {
    val words = Words("")
    (currentUiScope() as Screenful).children += words
    renderEffect({ value.value }) { v, _ -> words.text = v }
}
