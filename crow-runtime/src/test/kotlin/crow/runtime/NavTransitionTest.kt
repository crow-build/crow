package crow.runtime

import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.root
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/** A recording UI: ordered regions that can be hidden, dormant or inert. */
private open class Stage : UiScope {
    val children = ArrayList<Any>()

    override fun openRegion(): UiRegion = Spot().also { children += it }

    /** Shown screens in order; inert ones in brackets. */
    fun render(inert: Boolean = false): String =
        children
            .joinToString(" ") { child ->
                when (child) {
                    is Label -> if (inert) "[${child.text}]" else child.text
                    is Spot ->
                        if (child.shown && !child.asleep) child.render(inert || child.blocked)
                        else ""
                    else -> ""
                }
            }
            .trim()
            .replace(Regex(" +"), " ")

    fun name(): String =
        children.filterIsInstance<Label>().firstOrNull()?.text
            ?: children.filterIsInstance<Spot>().map { it.name() }.firstOrNull { it.isNotEmpty() }
            ?: ""
}

private class Spot : Stage(), UiRegion {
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
        Spot().also {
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

private class Label(val text: String)

private data class Screen(val name: String)

private data class Sheet(val name: String) : ModalRoute

/** Records animations and lets the test end them. */
private class FakeTransition(private val endAtOnce: Boolean = false) : NavTransition {
    val calls = ArrayList<String>()
    private val pending = LinkedHashMap<String, () -> Unit>()

    override fun seek(region: UiRegion, change: ScreenChange, modal: Boolean, event: BackEvent) {
        calls += "seek $change ${(region as Spot).name()} ${event.progress}"
    }

    override fun animate(region: UiRegion, change: ScreenChange, modal: Boolean, done: () -> Unit) {
        val name = (region as Spot).name()
        calls += "$change $name${if (modal) " (modal)" else ""}"
        if (endAtOnce) done() else pending["$change $name"] = done
    }

    fun end(call: String) {
        pending.remove(call)?.invoke()
            ?: error("no running animation '$call' (running: ${pending.keys})")
        flush()
    }
}

@Ui
private fun Named(@Once name: String, disposed: ArrayList<String>) {
    (currentUiScope() as Stage).children += Label(name)
    onCleanup { disposed += name }
}

class NavTransitionTest {
    private val disposed = ArrayList<String>()
    private val back = BackDispatcher()

    private fun host(stack: BackStack<Any>, transition: NavTransition): Stage {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val ui = Stage()
        root {
            LocalBack(back) {
                navHost(ui, stack, keepAlive = 2, hold = Duration.ZERO, transition = transition) {
                    entry,
                    scope ->
                    invokeUi(
                        {
                            when (val route = entry.route) {
                                is Screen -> Named(route.name, disposed)
                                is Sheet -> Named(route.name, disposed)
                            }
                        },
                        scope,
                    )
                }
            }
        }
        flush()
        return ui
    }

    private fun pushed(transition: FakeTransition): Pair<BackStack<Any>, Stage> {
        val stack = BackStack<Any>(Screen("home"))
        val ui = host(stack, transition)
        stack.push(Screen("profile"))
        flush()
        transition.end("Cover home")
        transition.calls.clear()
        return stack to ui
    }

    @Test
    fun aBackGesturePreviewsTheScreenBelowAndCommittingPopsFromThere() {
        val transition = FakeTransition()
        val (stack, ui) = pushed(transition)
        assertEquals(true, back.startGesture())
        flush()
        assertEquals("[home] profile", ui.render()) // the screen below wakes, inert
        back.gestureProgress(BackEvent(0.5f))
        assertEquals(listOf("seek Exit profile 0.5", "seek Reveal home 0.5"), transition.calls)
        back.commitGesture()
        flush()
        assertEquals(1, stack.entries.size)
        assertEquals(
            listOf("seek Exit profile 0.5", "seek Reveal home 0.5", "Exit profile", "Reveal home"),
            transition.calls,
        )
        assertEquals(
            "home [profile]",
            ui.render(),
        ) // the ghost finishes leaving from where the finger left it
        transition.end("Exit profile")
        assertEquals("home", ui.render())
    }

    @Test
    fun aCancelledBackGestureReturnsBothScreens() {
        val transition = FakeTransition()
        val (stack, ui) = pushed(transition)
        back.startGesture()
        flush()
        back.gestureProgress(BackEvent(0.3f))
        back.cancelGesture()
        flush()
        assertEquals(2, stack.entries.size)
        assertEquals(
            listOf("seek Exit profile 0.3", "seek Reveal home 0.3", "Enter profile", "Cover home"),
            transition.calls,
        )
        assertEquals("[home] profile", ui.render()) // still shown while it goes back behind
        transition.end("Cover home")
        assertEquals("profile", ui.render())
        assertEquals(emptyList(), disposed)
    }

    @Test
    fun aBackGestureOnAModalMovesOnlyTheModal() {
        val transition = FakeTransition()
        val stack = BackStack<Any>(Screen("home"))
        host(stack, transition)
        stack.push(Sheet("sheet"))
        flush()
        transition.calls.clear()
        back.startGesture()
        back.gestureProgress(BackEvent(1f))
        assertEquals(
            listOf("seek Exit sheet (modal) 1.0").map { it.replace(" (modal)", "") },
            transition.calls,
        )
    }

    @Test
    fun aScreenStillVisibleUnderAnotherNeverTakesItsBack() {
        // The screen below handles back itself (a pager going home) and stays visible under a
        // modal; back must still go to the screen on top.
        val homeBacks = ArrayList<String>()
        val stack = BackStack<Any>(Screen("home"))
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val ui = Stage()
        root {
            LocalBack(back) {
                navHost(ui, stack, keepAlive = 2, hold = Duration.ZERO, transition = null) {
                    entry,
                    scope ->
                    invokeUi(
                        {
                            when (val route = entry.route) {
                                is Screen -> {
                                    onBack { homeBacks += "home" }
                                    Named(route.name, disposed)
                                }
                                is Sheet -> Named(route.name, disposed)
                            }
                        },
                        scope,
                    )
                }
            }
        }
        flush()
        stack.push(Sheet("sheet"))
        flush()
        assertEquals("[home] sheet", ui.render(), "home stays visible under the sheet")

        assertEquals(true, back.dispatch())
        flush()
        assertEquals(1, stack.entries.size, "back closed the sheet")
        assertEquals(emptyList(), homeBacks, "the screen below never saw it")

        assertEquals(true, back.dispatch())
        assertEquals(listOf("home"), homeBacks, "on top again, it takes back")

        // A gesture picks its handler the same way.
        stack.push(Sheet("sheet"))
        flush()
        assertEquals(true, back.startGesture())
        back.commitGesture()
        flush()
        assertEquals(1, stack.entries.size)
        assertEquals(listOf("home"), homeBacks)
    }

    @Test
    fun noBackGestureAtTheRoot() {
        val transition = FakeTransition()
        host(BackStack(Screen("home")), transition)
        assertEquals(false, back.startGesture())
    }

    @Test
    fun theFirstScreenAppearsWithoutAnimation() {
        val transition = FakeTransition()
        val ui = host(BackStack(Screen("home")), transition)
        assertEquals("home", ui.render())
        assertEquals(emptyList(), transition.calls)
    }

    @Test
    fun aPushEntersTheNewScreenAndKeepsTheCoveredOneVisibleUntilItIsBehind() {
        val transition = FakeTransition()
        val stack = BackStack<Any>(Screen("home"))
        val ui = host(stack, transition)
        stack.push(Screen("profile"))
        flush()
        assertEquals(listOf("Cover home", "Enter profile"), transition.calls)
        assertEquals("[home] profile", ui.render()) // still shown while it slides away, but inert
        transition.end("Cover home")
        assertEquals("profile", ui.render()) // now dormant
        assertEquals(emptyList(), disposed)
    }

    @Test
    fun aPopLeavesAnExitGhostThatIsDisposedWhenItsAnimationEnds() {
        val transition = FakeTransition()
        val stack = BackStack<Any>(Screen("home"))
        val ui = host(stack, transition)
        stack.push(Screen("profile"))
        flush()
        transition.end("Cover home")
        stack.pop()
        flush()
        assertEquals(
            listOf("Cover home", "Enter profile", "Exit profile", "Reveal home"),
            transition.calls,
        )
        assertEquals("home [profile]", ui.render()) // the ghost, on top and inert
        assertEquals(emptyList(), disposed)
        transition.end("Exit profile")
        assertEquals("home", ui.render())
        assertEquals(listOf("profile"), disposed)
    }

    @Test
    fun backDuringAPushReversesBothScreens() {
        val transition = FakeTransition()
        val stack = BackStack<Any>(Screen("home"))
        val ui = host(stack, transition)
        stack.push(Screen("profile"))
        flush()
        stack.pop() // before the push finished
        flush()
        // The implementation retargets each region from where it is; the covered screen comes back.
        assertEquals(
            listOf("Cover home", "Enter profile", "Exit profile", "Reveal home"),
            transition.calls,
        )
        transition.end("Cover home") // superseded by the reveal: it must not put home to sleep
        assertEquals("home [profile]", ui.render())
        transition.end("Exit profile")
        assertEquals("home", ui.render())
    }

    @Test
    fun aModalEntersOverAScreenThatStaysAndLeavesWithoutRevealingAnything() {
        val transition = FakeTransition()
        val stack = BackStack<Any>(Screen("home"))
        val ui = host(stack, transition)
        stack.push(Sheet("sheet"))
        flush()
        assertEquals(listOf("Enter sheet (modal)"), transition.calls)
        assertEquals("[home] sheet", ui.render())
        stack.pop()
        flush()
        assertEquals(
            listOf("Enter sheet (modal)", "Exit sheet (modal)", "Reveal home (modal)"),
            transition.calls,
        )
        transition.end("Exit sheet")
        assertEquals("home", ui.render())
    }

    @Test
    fun transitionsThatEndAtOnceSettleInOnePass() {
        val transition = FakeTransition(endAtOnce = true) // no clock, or animations removed
        val stack = BackStack<Any>(Screen("home"))
        val ui = host(stack, transition)
        stack.push(Screen("profile"))
        flush()
        assertEquals("profile", ui.render())
        stack.pop()
        flush()
        assertEquals("home", ui.render())
        assertEquals(listOf("profile"), disposed)
        assertEquals(
            listOf("Cover home", "Enter profile", "Exit profile", "Reveal home"),
            transition.calls,
        )
    }

    @Test
    fun replacingTheTopEntersTheNewScreenOverTheOldOne() {
        val transition = FakeTransition()
        val stack = BackStack<Any>(Screen("login"))
        val ui = host(stack, transition)
        stack.replace(Screen("home"))
        flush()
        // Forward: the old screen is covered (then disposed), the new one enters on top of it.
        assertEquals(listOf("Cover login", "Enter home"), transition.calls)
        assertEquals("[login] home", ui.render())
        assertEquals(emptyList(), disposed)
        transition.end("Cover login")
        assertEquals(listOf("login"), disposed)
        assertEquals("home", ui.render())
    }

    @Test
    fun disposingNavHostMidBackGestureDoesNotRestartTransitionsOrRemountScreens() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val transition = FakeTransition()
        val stack = BackStack<Any>(Screen("home"))
        val ui = Stage()
        lateinit var disposeHost: () -> Unit
        root { dispose ->
            disposeHost = dispose
            LocalBack(back) {
                navHost(ui, stack, keepAlive = 2, hold = Duration.ZERO, transition = transition) {
                    entry,
                    scope ->
                    invokeUi(
                        {
                            when (val route = entry.route) {
                                is Screen -> Named(route.name, disposed)
                                is Sheet -> Named(route.name, disposed)
                            }
                        },
                        scope,
                    )
                }
            }
        }
        flush()
        stack.push(Screen("profile"))
        flush()
        transition.end("Cover home")
        transition.calls.clear()

        assertEquals(true, back.startGesture())
        flush()
        back.gestureProgress(BackEvent(0.4f))
        assertEquals(listOf("seek Exit profile 0.4", "seek Reveal home 0.4"), transition.calls)
        transition.calls.clear()

        // Disposing the NavHost mid-gesture triggers BackDispatcher's cleanup after navHost's own
        // onCleanup (LIFO); BackPreview.cancel() must be a no-op rather than restarting Enter/Cover
        // or re-mounting entries into the cleared region.
        disposeHost()
        flush()
        assertEquals(emptyList(), transition.calls)
        assertEquals("", ui.render())
        assertEquals(listOf("profile", "home"), disposed)
    }
}
