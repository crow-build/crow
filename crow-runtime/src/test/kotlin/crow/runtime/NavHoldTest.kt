package crow.runtime

import crow.signals.flush
import crow.signals.resource
import crow.signals.root
import crow.signals.signal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred

private open class HoldStage : UiScope {
    val children = ArrayList<Any>()

    override fun openRegion(): UiRegion = HoldSpot().also { children += it }

    fun render(): String =
        children
            .joinToString(" ") { child ->
                when (child) {
                    is HoldLabel -> child.text
                    is HoldSpot -> if (child.shown && !child.asleep) child.render() else ""
                    else -> ""
                }
            }
            .trim()
            .replace(Regex(" +"), " ")
}

private class HoldSpot : HoldStage(), UiRegion {
    var shown = true
    var asleep = false
    override val scope: UiScope
        get() = this

    override fun clear() = children.clear()

    override fun setRevealed(revealed: Boolean) {
        shown = revealed
    }

    override fun setDormant(dormant: Boolean) {
        asleep = dormant
    }

    override fun setInert(inert: Boolean) {}

    override fun openChild(before: UiRegion?): UiRegion =
        HoldSpot().also {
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

private class HoldLabel(val text: String)

@Ui
private fun HoldText(@Once text: String) {
    (currentUiScope() as HoldStage).children += HoldLabel(text)
}

/**
 * `navHost(hold = …)`: a pushed screen that is still loading stays behind the old one until it is
 * ready or the hold times out. The timer runs on the host owner's coroutine scope (OWNER-SCOPE.md);
 * `delay` is wall-clock time (Dispatchers.Crow has no virtual time yet).
 */
class NavHoldTest {
    private val ui = HoldStage()
    private val stack = BackStack<String>("home")
    private val reply = CompletableDeferred<String>()

    private fun host() {
        crow.signals.Reactivity.scheduler = crow.signals.Scheduler.Manual
        root {
            navHost(ui, stack, keepAlive = 2, hold = 150.milliseconds) { entry, scope ->
                invokeUi(
                    {
                        if (entry.route == "slow") {
                            val details = resource { reply.await() }
                            val show = signal(true)
                            if (show.value)
                                HoldText("slow: " + crow.signals.untrack { details.value })
                        } else {
                            HoldText(entry.route)
                        }
                    },
                    scope,
                )
            }
        }
        flush()
    }

    @Test
    fun aLoadingPushKeepsTheOldScreenUntilTheHoldTimesOut() {
        host()
        stack.push("slow")
        flush()
        assertEquals("home", ui.render(), "held: the old screen stays while the new one loads")
        Thread.sleep(400)
        flush()
        assertEquals("", ui.render(), "timed out: the new screen shows, still loading")
        reply.complete("Ada")
        flush()
        assertEquals("slow: Ada", ui.render())
    }

    @Test
    fun aPushThatLoadsWithinTheHoldShowsAtOnce() {
        host()
        stack.push("slow")
        flush()
        assertEquals("home", ui.render())
        reply.complete("Ada")
        flush()
        assertEquals("slow: Ada", ui.render())
    }
}
