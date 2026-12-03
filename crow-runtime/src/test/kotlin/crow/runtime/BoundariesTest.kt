package crow.runtime

import crow.signals.Resource
import crow.signals.effect
import crow.signals.flush
import crow.signals.renderEffect
import crow.signals.resource
import crow.signals.root
import crow.signals.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred

/** A recording UI: cells of text inside nested regions that can be hidden. */
private open class Container : UiScope {
    val children = ArrayList<Any>()

    override fun openRegion(): UiRegion = Region().also { children += it }

    fun render(): String =
        children
            .flatMap { child ->
                when (child) {
                    is Cell -> listOf(child.text)
                    is Region -> if (child.isShown) listOf(child.render()) else emptyList()
                    else -> emptyList()
                }
            }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
}

private class Region : Container(), UiRegion {
    var isShown = true
    override val scope: UiScope
        get() = this

    override fun clear() = children.clear()

    override fun setRevealed(revealed: Boolean) {
        isShown = revealed
    }
}

private class Cell(var text: String)

/** A text cell whose content follows [text] (read in a binding). */
@Ui
private fun Live(text: () -> String) {
    val cell = Cell("")
    (currentUiScope() as Container).children += cell
    renderEffect({ text() }) { v, _ -> cell.text = v }
}

@Ui
private fun Label(text: String) {
    (currentUiScope() as Container).children += Cell(text)
}

class BoundariesTest {
    private fun test(block: () -> Unit) {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        block()
        flush()
    }

    @Test
    fun aBranchThatReadsAnUnreadyValueAtMountWaitsUnderLoadingInsteadOfFailing() = test {
        // Found by Gemini building the showcase: the read happened inside an `if` branch's mount,
        // whose render effect sent NotReady to the error boundary as a crash.
        val screen = Container()
        val reply = CompletableDeferred<String>()
        val errors = ArrayList<Throwable>()
        val tab = signal(0)
        root {
            val details = resource { reply.await() }
            invokeUi(
                {
                    Errored(
                        fallback = { e, _ ->
                            errors += e
                            Label("error")
                        }
                    ) {
                        Loading(fallback = { Label("spinner") }) {
                            if (tab.value == 0) Label("details: " + details.value)
                            else Label("other")
                        }
                    }
                },
                screen,
            )
        }
        flush()
        assertEquals(emptyList(), errors)
        assertEquals("spinner", screen.render())
        reply.complete("Ada")
        flush()
        assertEquals(emptyList(), errors)
        assertEquals("details: Ada", screen.render())
    }

    @Test
    fun loadingShowsTheFallbackUntilTheContentIsReady() = test {
        val screen = Container()
        val reply = CompletableDeferred<String>()
        val log = ArrayList<String>()
        lateinit var user: Resource<String>
        root {
            user = resource { reply.await() }
            invokeUi(
                {
                    Label("header")
                    Loading(fallback = { Label("spinner") }) {
                        Live { "Hello " + user.value }
                        effect({ user.value }) { v, _ -> log += "effect $v" }
                    }
                },
                screen,
            )
        }
        flush()
        assertEquals("header spinner", screen.render())
        assertEquals(emptyList(), log) // effects wait for the reveal
        reply.complete("Ada")
        flush()
        assertEquals("header Hello Ada", screen.render())
        assertEquals(listOf("effect Ada"), log)
    }

    @Test
    fun readyContentShowsWithoutAFallback() = test {
        val screen = Container()
        root {
            invokeUi(
                {
                    Loading(fallback = { Label("spinner") }) { Label("ready") }
                },
                screen,
            )
        }
        flush()
        assertEquals("ready", screen.render())
    }

    @Test
    fun erroredShowsTheErrorAndRetries() = test {
        val screen = Container()
        var attempts = 0
        lateinit var retry: () -> Unit
        root {
            invokeUi(
                {
                    Errored(
                        fallback = { error, again ->
                            retry = again
                            Label("failed: " + error.message)
                        }
                    ) {
                        if (++attempts == 1) error("offline")
                        Label("content #$attempts")
                    }
                },
                screen,
            )
        }
        flush()
        assertEquals("failed: offline", screen.render())
        retry()
        flush()
        assertEquals("content #2", screen.render())
    }

    @Test
    fun erroredCatchesErrorsOfBindingsInsideIt() = test {
        val screen = Container()
        val n = signal(1)
        root {
            invokeUi(
                {
                    Errored(fallback = { error, _ -> Label("failed: " + error.message) }) {
                        Live { if (n.value > 1) error("too big") else "n=${n.value}" }
                    }
                },
                screen,
            )
        }
        flush()
        assertEquals("n=1", screen.render())
        n.value = 2
        flush()
        assertEquals("failed: too big", screen.render())
    }
}

/** Reads an async value while building (not in a binding): Loading builds it again when ready. */
@Ui
private fun Eager(@Once value: String) {
    (currentUiScope() as Container).children += Cell(value)
}

class LoadingRetryTest {
    @Test
    fun contentThatReadsAsyncValuesWhileBuildingIsBuiltAgainWhenReady() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val data = CompletableDeferred<String>()
        val ui = Container()
        lateinit var r: Resource<String>
        root {
            r = resource { data.await() }
            invokeUi(
                {
                    Loading(fallback = { Label("loading") }) {
                        Label("before")
                        Eager(crow.signals.untrack { r.value })
                    }
                },
                ui,
            )
        }
        flush()
        assertEquals("loading", ui.render())
        data.complete("ready")
        flush()
        flush()
        assertEquals("before ready", ui.render())
    }

    @Test
    fun contentThatCreatesTheValueItWaitsForKeepsItLoading() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        val data = CompletableDeferred<String>()
        var loads = 0
        val ui = Container()
        root {
            invokeUi(
                {
                    Loading(fallback = { Label("loading") }) {
                        // Created by the content itself: the failed attempt must not dispose it.
                        val r = resource {
                            loads++
                            data.await()
                        }
                        Eager(crow.signals.untrack { r.value })
                    }
                },
                ui,
            )
        }
        flush()
        assertEquals("loading", ui.render())
        data.complete("ready")
        flush()
        flush()
        assertEquals("ready", ui.render())
        assertEquals(2, loads) // the waited-for load, then the retry's own (instant here)
    }
}
