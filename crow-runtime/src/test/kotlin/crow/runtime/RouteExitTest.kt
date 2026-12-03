@file:OptIn(crow.signals.SignalInspection::class)

package crow.runtime

import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.Signal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.signal
import crow.signals.subscriberCount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration

private open class ExitStage : UiScope {
    val children = ArrayList<Any>()

    override fun openRegion(): UiRegion = ExitSpot().also { children += it }

    fun render(inert: Boolean = false): String =
        children
            .joinToString(" ") { child ->
                when (child) {
                    is ExitLabel -> if (inert) "[${child.text}]" else child.text
                    is ExitSpot ->
                        if (child.shown && !child.asleep) child.render(inert || child.blocked)
                        else ""
                    else -> ""
                }
            }
            .trim()
            .replace(Regex(" +"), " ")
}

private class ExitSpot : ExitStage(), UiRegion {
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
        ExitSpot().also {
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

private class ExitLabel(val text: String)

private data class ExitHome(val name: String)

private data class ExitSheet(val name: String) : ModalRoute

class RouteExitTest {
    @Test
    fun onRouteExitOutsideNavHostThrows() {
        Reactivity.scheduler = Scheduler.Manual
        root {
            assertFailsWith<IllegalStateException> { onRouteExit { done -> done() } }
        }
    }

    @Test
    fun onRouteExitHoldsInertGhostWithoutTransitionUntilDone() {
        Reactivity.scheduler = Scheduler.Manual
        val stack = BackStack<Any>(ExitHome("home"))
        val ui = ExitStage()
        val disposed = ArrayList<String>()
        var savedDone: (() -> Unit)? = null
        lateinit var disposeHost: () -> Unit

        root { dispose ->
            disposeHost = dispose
            navHost(ui, stack, keepAlive = 2, hold = Duration.ZERO, transition = null) {
                entry,
                scope ->
                val stage = scope as ExitStage
                when (val r = entry.route) {
                    is ExitHome -> {
                        stage.children += ExitLabel(r.name)
                        onCleanup { disposed += r.name }
                    }
                    is ExitSheet -> {
                        stage.children += ExitLabel(r.name)
                        onRouteExit { done -> savedDone = done }
                        onCleanup { disposed += r.name }
                    }
                }
            }
        }
        flush()

        stack.push(ExitSheet("sheet"))
        flush()
        assertEquals("[home] sheet", ui.render())

        stack.pop()
        flush()
        val done =
            assertNotNull(
                savedDone,
                "onRouteExit callback must run when popped even with transition = null",
            )
        assertEquals(
            "home [sheet]",
            ui.render(),
            "exiting entry stays as an inert ghost until done()",
        )
        assertTrue("sheet" !in disposed, "entry must not dispose before done() is called")

        done()
        flush()
        assertEquals("home", ui.render(), "ghost region must be removed after done()")
        assertEquals(listOf("sheet"), disposed)

        // Calling done() a second time is a safe no-op.
        done()
        assertEquals(listOf("sheet"), disposed)

        disposeHost()
    }

    @Test
    fun onRouteExitOverridesNavTransitionOnEmptyRegion() {
        Reactivity.scheduler = Scheduler.Manual
        val stack = BackStack<Any>(ExitHome("home"))
        val ui = ExitStage()
        val transitionCalls = ArrayList<String>()
        val fakeTransition =
            object : NavTransition {
                override fun seek(
                    region: UiRegion,
                    change: ScreenChange,
                    modal: Boolean,
                    event: BackEvent,
                ) {}

                override fun animate(
                    region: UiRegion,
                    change: ScreenChange,
                    modal: Boolean,
                    done: () -> Unit,
                ) {
                    transitionCalls += "$change modal=$modal"
                    done()
                }
            }
        var savedDone: (() -> Unit)? = null
        val disposed = ArrayList<String>()
        lateinit var disposeHost: () -> Unit

        root { dispose ->
            disposeHost = dispose
            navHost(ui, stack, keepAlive = 2, hold = Duration.ZERO, transition = fakeTransition) {
                entry,
                scope ->
                val stage = scope as ExitStage
                when (val r = entry.route) {
                    is ExitHome -> stage.children += ExitLabel(r.name)
                    is ExitSheet -> {
                        stage.children += ExitLabel(r.name)
                        onRouteExit { done -> savedDone = done }
                        onCleanup { disposed += r.name }
                    }
                }
            }
        }
        flush()

        stack.push(ExitSheet("sheet"))
        flush()
        transitionCalls.clear()

        stack.pop()
        flush()
        assertFalse(
            transitionCalls.any { it.startsWith("Exit") },
            "NavTransition.animate(Exit) must not run on an entry that claimed onRouteExit; got $transitionCalls",
        )
        val done = assertNotNull(savedDone)
        assertTrue("sheet" !in disposed)

        done()
        flush()
        assertEquals(listOf("sheet"), disposed)

        disposeHost()
    }

    @Test
    fun disposingNavHostMidExitCleansUpGhostWithZeroSubscriberLeaks() {
        Reactivity.scheduler = Scheduler.Manual
        val tracked: Signal<Int> = signal(0)
        val stack = BackStack<Any>(ExitHome("home"))
        val ui = ExitStage()
        val disposed = ArrayList<String>()
        var savedDone: (() -> Unit)? = null
        lateinit var disposeHost: () -> Unit

        root { dispose ->
            disposeHost = dispose
            navHost(ui, stack, keepAlive = 2, hold = Duration.ZERO, transition = null) {
                entry,
                scope ->
                val stage = scope as ExitStage
                when (val r = entry.route) {
                    is ExitHome -> stage.children += ExitLabel(r.name)
                    is ExitSheet -> {
                        stage.children += ExitLabel(r.name)
                        renderEffect({ tracked.value }) { _, _ -> }
                        onRouteExit { done -> savedDone = done }
                        onCleanup { disposed += r.name }
                    }
                }
            }
        }
        flush()

        stack.push(ExitSheet("sheet"))
        flush()
        assertEquals(1, subscriberCount(tracked))

        stack.pop()
        flush()
        assertNotNull(savedDone)
        assertEquals(1, subscriberCount(tracked), "ghost stays subscribed while animating out")

        disposeHost()
        assertEquals(listOf("sheet"), disposed)
        assertEquals(
            0,
            subscriberCount(tracked),
            "disposing NavHost mid-exit must leak zero subscribers",
        )
    }

    @Test
    fun synchronousDoneInsideOnRouteExitDisposesImmediately() {
        Reactivity.scheduler = Scheduler.Manual
        val tracked: Signal<Int> = signal(0)
        val stack = BackStack<Any>(ExitHome("home"))
        val ui = ExitStage()
        val disposed = ArrayList<String>()
        lateinit var disposeHost: () -> Unit

        root { dispose ->
            disposeHost = dispose
            navHost(ui, stack, keepAlive = 2, hold = Duration.ZERO, transition = null) {
                entry,
                scope ->
                val stage = scope as ExitStage
                when (val r = entry.route) {
                    is ExitHome -> stage.children += ExitLabel(r.name)
                    is ExitSheet -> {
                        stage.children += ExitLabel(r.name)
                        renderEffect({ tracked.value }) { _, _ -> }
                        onRouteExit { done -> done() }
                        onCleanup { disposed += r.name }
                    }
                }
            }
        }
        flush()

        stack.push(ExitSheet("sheet"))
        flush()
        assertEquals(1, subscriberCount(tracked))

        stack.pop()
        flush()
        assertEquals("home", ui.render())
        assertEquals(listOf("sheet"), disposed)
        assertEquals(0, subscriberCount(tracked))

        disposeHost()
    }
}
