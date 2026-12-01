package crow.runtime

import crow.signals.Reactivity
import crow.signals.Read
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.root
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

class MultiDepthNavTest {

    private class DepthSpot : UiScope, UiRegion {
        val children = ArrayList<DepthSpot>()
        var name: String = ""
        var revealedFlag = true
        var dormantFlag = false
        var inertFlag = false
        override val scope: UiScope
            get() = this

        override fun openRegion(): UiRegion = DepthSpot().also { children += it }

        override fun clear() = children.clear()

        override fun setRevealed(revealed: Boolean) {
            revealedFlag = revealed
        }

        override fun setDormant(dormant: Boolean) {
            dormantFlag = dormant
        }

        override fun setInert(inert: Boolean) {
            inertFlag = inert
        }

        override fun openChild(before: UiRegion?): UiRegion {
            val child = DepthSpot()
            val idx =
                if (before == null) children.size
                else children.indexOf(before).let { if (it < 0) children.size else it }
            children.add(idx, child)
            return child
        }

        override fun moveChild(child: UiRegion, before: UiRegion?) {
            val c = child as DepthSpot
            children.remove(c)
            val idx =
                if (before == null) children.size
                else children.indexOf(before).let { if (it < 0) children.size else it }
            children.add(idx, c)
        }

        override fun removeChild(child: UiRegion) {
            children.remove(child)
        }

        fun visibleNames(): List<String> =
            children
                .first()
                .children
                .filter { it.revealedFlag && !it.dormantFlag }
                .map {
                    if (it.inertFlag) "[${it.name}]" else it.name
                }
    }

    private class FakeMultiDepthTransition(override val visibleDepth: Int = 3) : NavTransition {
        val log = ArrayList<String>()
        private val sinks = HashMap<UiRegion, (Float) -> Unit>()
        private val pending = LinkedHashMap<String, () -> Unit>()

        override fun bindDepth(region: UiRegion, onDepth: (Float) -> Unit) {
            sinks[region] = onDepth
        }

        override fun animate(
            region: UiRegion,
            change: ScreenChange,
            modal: Boolean,
            done: () -> Unit,
        ) {
            val n = (region as DepthSpot).name
            log += "animate $change $n"
            done()
        }

        override fun animateDepth(
            region: UiRegion,
            targetDepth: Float,
            initialDepth: Float,
            modal: Boolean,
            done: () -> Unit,
        ) {
            val n = (region as DepthSpot).name
            log += "depth $n $initialDepth->$targetDepth"
            sinks[region]?.invoke(targetDepth)
            if (targetDepth < 0f || targetDepth >= visibleDepth.toFloat()) {
                pending["$n->$targetDepth"] = done
            } else {
                done()
            }
        }

        override fun seekDepth(
            region: UiRegion,
            baseDepth: Float,
            modal: Boolean,
            event: BackEvent,
        ) {
            val n = (region as DepthSpot).name
            val live = baseDepth - event.progress
            log += "seek $n base=$baseDepth live=$live"
            sinks[region]?.invoke(live)
        }

        fun finish(key: String) {
            pending.remove(key)?.invoke() ?: error("no pending '$key' in ${pending.keys}")
            flush()
        }
    }

    @Test
    fun multiDepthStackKeepsThreeCardsVisibleAndSeeksAllFourOnPopPreview() {
        Reactivity.scheduler = Scheduler.Manual
        val back = BackDispatcher()
        val transition = FakeMultiDepthTransition(visibleDepth = 3)
        val stack = BackStack("A")
        val depths = HashMap<String, Read<Float>>()
        val stage = DepthSpot()

        root {
            LocalBack(back) {
                navHost(
                    stage,
                    stack,
                    keepAlive = 2,
                    hold = Duration.ZERO,
                    transition = transition,
                ) { entry, scope ->
                    (scope as DepthSpot).name = entry.route
                    depths[entry.route] = navDepth()
                }
            }
        }
        flush()
        assertEquals(listOf("A"), stage.visibleNames())
        assertEquals(0f, depths["A"]!!.value)

        stack.push("B")
        flush()
        stack.push("C")
        flush()
        assertEquals(listOf("[A]", "[B]", "C"), stage.visibleNames())
        assertEquals(2f, depths["A"]!!.value)
        assertEquals(1f, depths["B"]!!.value)
        assertEquals(0f, depths["C"]!!.value)

        // Pushing D covers A beyond visibleDepth=3: A animates out to depth 3 before going dormant.
        stack.push("D")
        flush()
        assertEquals(listOf("[A]", "[B]", "[C]", "D"), stage.visibleNames())
        transition.finish("A->3.0")
        assertEquals(listOf("[B]", "[C]", "D"), stage.visibleNames())

        // Predictive back wakes A at depth 3 and seeks all 4 cards simultaneously!
        transition.log.clear()
        assertTrue(back.startGesture())
        flush()
        assertEquals(listOf("[A]", "[B]", "[C]", "D"), stage.visibleNames())

        back.gestureProgress(BackEvent(progress = 0.5f, edge = BackEdge.Top))
        assertEquals(
            listOf(
                "seek D base=0.0 live=-0.5",
                "seek C base=1.0 live=0.5",
                "seek B base=2.0 live=1.5",
                "seek A base=3.0 live=2.5",
            ),
            transition.log,
        )
        assertEquals(-0.5f, depths["D"]!!.value)
        assertEquals(0.5f, depths["C"]!!.value)
        assertEquals(1.5f, depths["B"]!!.value)
        assertEquals(2.5f, depths["A"]!!.value)

        // Commit pops D (exit ghost to -1) and settles C->0, B->1, A->2.
        back.commitGesture()
        flush()
        transition.finish("D->-1.0")
        assertEquals(listOf("[A]", "[B]", "C"), stage.visibleNames())
        assertEquals(0f, depths["C"]!!.value)
        assertEquals(1f, depths["B"]!!.value)
        assertEquals(2f, depths["A"]!!.value)
    }

    @Test
    fun transitionForSelectsPerRouteTransitionSymmetrically() {
        Reactivity.scheduler = Scheduler.Manual
        val defaultT = FakeMultiDepthTransition(visibleDepth = 1)
        val customT = FakeMultiDepthTransition(visibleDepth = 1)
        val stack = BackStack("Home")
        val stage = DepthSpot()

        root {
            navHost(
                scope = stage,
                stack = stack,
                keepAlive = 2,
                hold = Duration.ZERO,
                transition = defaultT,
                transitionFor = { _, to -> if (to == "Camera") customT else null },
            ) { entry, scope ->
                (scope as DepthSpot).name = entry.route
            }
        }
        flush()

        // Push Camera -> uses customT.
        stack.push("Camera")
        flush()
        assertTrue(customT.log.any { it.contains("Enter Camera") })
        assertTrue(defaultT.log.isEmpty())

        // Pop Camera -> symmetrically uses customT for Exit Camera + Reveal Home.
        customT.log.clear()
        stack.pop()
        flush()
        assertTrue(customT.log.any { it.contains("Exit Camera") })
        assertTrue(customT.log.any { it.contains("Reveal Home") })
    }
}
