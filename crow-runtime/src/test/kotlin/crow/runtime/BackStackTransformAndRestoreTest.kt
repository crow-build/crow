package crow.runtime

import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.root
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

class BackStackTransformAndRestoreTest {

    // --- BackEvent & BackDispatcher ---------------------------------------------------------

    @Test
    fun backDispatcherDeliversRichBackEventAndClampsProgress() {
        Reactivity.scheduler = Scheduler.Manual
        val dispatcher = BackDispatcher()
        val seen = ArrayList<BackEvent>()
        var committed = 0
        var cancelled = 0

        root {
            LocalBack(dispatcher) {
                onBack(
                    preview = {
                        object : BackPreview {
                            override fun progress(event: BackEvent) {
                                seen += event
                            }

                            override fun cancel() {
                                cancelled++
                            }

                            override fun commit() {
                                committed++
                            }
                        }
                    }
                ) {}
            }
        }
        flush()

        val initial =
            BackEvent(
                progress = -0.2f,
                systemProgress = 0.05f,
                edge = BackEdge.End,
                touchX = 390f,
                touchY = 500f,
                startX = 400f,
                startY = 500f,
            )
        assertTrue(dispatcher.startGesture(initial))
        assertEquals(1, seen.size)
        assertEquals(0f, seen[0].progress)
        assertEquals(0.05f, seen[0].systemProgress)
        assertEquals(BackEdge.End, seen[0].edge)
        assertEquals(390f, seen[0].touchX)
        assertEquals(500f, seen[0].touchY)

        dispatcher.gestureProgress(
            BackEvent(
                progress = 1.4f,
                systemProgress = 1.2f,
                edge = BackEdge.End,
                touchX = 100f,
                touchY = 540f,
                startX = 400f,
                startY = 500f,
                velocityX = -1200f,
                velocityY = 80f,
            )
        )
        assertEquals(2, seen.size)
        assertEquals(1f, seen[1].progress)
        assertEquals(1f, seen[1].systemProgress)
        assertEquals(-1200f, seen[1].velocityX)
        assertEquals(80f, seen[1].velocityY)

        assertTrue(dispatcher.commitGesture())
        assertEquals(1, committed)
        assertEquals(0, cancelled)
    }

    @Test
    fun displayCornersProperties() {
        assertTrue(DisplayCorners.Zero.isZero)
        val uniform = DisplayCorners.uniform(24f)
        assertFalse(uniform.isZero)
        assertEquals(24f, uniform.topStart)
        assertEquals(24f, uniform.topEnd)
        assertEquals(24f, uniform.bottomEnd)
        assertEquals(24f, uniform.bottomStart)
    }

    // --- BackStack.transform / bringToFront / insertBelow -----------------------------------

    @Test
    fun bringToFrontReordersWithoutRemountingAndUpdatesRegionOrder() {
        Reactivity.scheduler = Scheduler.Manual
        val stack = BackStack("A")
        val mounts = HashMap<Long, Int>()
        val disposals = ArrayList<Long>()
        val stage = RecordingStage()

        root {
            navHost(stage, stack, keepAlive = 4, hold = Duration.ZERO) { entry, scope ->
                mounts[entry.id] = (mounts[entry.id] ?: 0) + 1
                (scope as RecordingStage).label = "${entry.route}#${entry.id}"
                onCleanup { disposals += entry.id }
            }
        }
        flush()

        val entryA = stack.entries[0]
        val entryB = stack.push("B")
        flush()
        val entryC = stack.push("C")
        flush()
        assertEquals(listOf("A#1", "B#2", "C#3"), stage.childLabels())

        // Bring B to front: preserves B's NavEntry & Owner (no second mount, no disposal) and
        // reorders UiRegions.
        val brought = stack.bringToFront({ it == "B" }) { "B-new" }
        flush()
        assertSame(entryB, brought)
        assertEquals(listOf(entryA, entryC, entryB), stack.entries)
        assertEquals(1, mounts[entryB.id])
        assertTrue(disposals.isEmpty())
        assertEquals(listOf("A#1", "C#3", "B#2"), stage.childLabels())

        // When no entry matches, bringToFront pushes a new entry.
        val entryD = stack.bringToFront({ it == "D" }) { "D" }
        flush()
        assertEquals("D", entryD.route)
        assertEquals(listOf(entryA, entryC, entryB, entryD), stack.entries)
    }

    @Test
    fun insertBelowSynthesizesParentWithoutRemountingAnchor() {
        Reactivity.scheduler = Scheduler.Manual
        val stack = BackStack("Detail")
        val mounts = HashMap<Long, Int>()
        val stage = RecordingStage()

        root {
            navHost(stage, stack, keepAlive = 4, hold = Duration.ZERO) { entry, scope ->
                mounts[entry.id] = (mounts[entry.id] ?: 0) + 1
                (scope as RecordingStage).label = "${entry.route}#${entry.id}"
            }
        }
        flush()

        val detail = stack.top
        val parent = stack.insertBelow(detail, "Home")
        flush()
        assertEquals(listOf(parent, detail), stack.entries)
        assertEquals(1, mounts[detail.id])
        assertSame(detail, stack.top)

        // Popping Detail now reveals the newly synthesized Home.
        assertTrue(stack.pop())
        flush()
        assertSame(parent, stack.top)
        assertEquals(1, mounts[parent.id])
    }

    @Test
    fun transformRejectsEmptyDuplicatesAndForeignEntries() {
        val stack1 = BackStack("A")
        val stack2 = BackStack("X")
        val foreign = stack2.top

        assertFailsWith<IllegalArgumentException> { stack1.transform { emptyList() } }
        assertFailsWith<IllegalArgumentException> {
            stack1.transform { listOf(it.first(), it.first()) }
        }
        assertFailsWith<IllegalArgumentException> { stack1.transform { listOf(foreign) } }
    }

    @Test
    fun transformProperty500SeedsPreservesSurvivingOwnersAndRegionOrder() {
        Reactivity.scheduler = Scheduler.Manual
        val rng = Random(42)

        for (seed in 0 until 500) {
            val stack = BackStack("r0")
            val mountedIds = HashSet<Long>()
            val mountCounts = HashMap<Long, Int>()
            val stage = RecordingStage()
            var disposeRoot: (() -> Unit)? = null

            root { d ->
                disposeRoot = d
                navHost(stage, stack, keepAlive = 10, hold = Duration.ZERO) { entry, scope ->
                    mountedIds += entry.id
                    mountCounts[entry.id] = (mountCounts[entry.id] ?: 0) + 1
                    (scope as RecordingStage).label = entry.id.toString()
                    onCleanup { mountedIds -= entry.id }
                }
            }
            flush()

            var nextRoute = 1
            repeat(8) {
                when (rng.nextInt(5)) {
                    0 -> stack.push("r${nextRoute++}")
                    1 -> stack.pop()
                    2 -> {
                        val target = stack.entries[rng.nextInt(stack.entries.size)].route
                        stack.bringToFront({ it == target }) { "r${nextRoute++}" }
                    }
                    3 -> {
                        val anchor = stack.entries[rng.nextInt(stack.entries.size)]
                        stack.insertBelow(anchor, "p${nextRoute++}")
                    }
                    4 -> {
                        stack.transform { current ->
                            val kept =
                                current.shuffled(rng).take(maxOf(1, rng.nextInt(current.size + 1)))
                            if (rng.nextBoolean()) kept + stack.newEntry("t${nextRoute++}")
                            else kept
                        }
                    }
                }
                flush()

                // Every currently mounted entry must still be in the stack and mounted at most
                // once.
                val aliveIds = stack.entries.map { it.id }.toSet()
                assertTrue(mountedIds.all { it in aliveIds }, "seed $seed leaked disposed entry")
                for (id in mountedIds) {
                    assertEquals(1, mountCounts[id], "seed $seed remounted surviving entry $id")
                }
                // Visual UiRegion order must strictly match the stack order of mounted entries.
                val expectedOrder =
                    stack.entries.filter { it.id in mountedIds }.map { it.id.toString() }
                assertEquals(
                    expectedOrder,
                    stage.childLabels(),
                    "seed $seed UiRegion order drifted",
                )
            }
            disposeRoot?.invoke()
            flush()
            assertTrue(mountedIds.isEmpty(), "seed $seed cleanup leaked")
        }
    }

    // --- Hardened BackStack.restoreState ----------------------------------------------------

    @Test
    fun restoreStateSurvivesCorruptPayloadsAndSchemaDrift() {
        val saver =
            Saver<String>(
                save = { it },
                restore = { raw ->
                    val s = raw as? String ?: error("bad route: $raw")
                    if (s == "OBSOLETE") error("removed route")
                    s
                },
            )

        val stack = BackStack("Home")
        val errors = ArrayList<Throwable>()

        // Totally invalid shapes: must return false and leave stack unchanged.
        assertFalse(stack.restoreState("not-a-list", saver) { errors += it })
        assertFalse(stack.restoreState(listOf(1L), saver) { errors += it })
        assertFalse(
            stack.restoreState(listOf("badNextId", listOf(1L), listOf("A")), saver) { errors += it }
        )
        assertFalse(
            stack.restoreState(listOf(2L, listOf(1L, 2L), listOf("only-one")), saver) {
                errors += it
            }
        )
        assertEquals(listOf("Home"), stack.entries.map { it.route })

        // Mixed valid + corrupt + duplicate-id entries: valid entries survive with their ids.
        val partial =
            listOf(
                10L,
                listOf(2L, 3L, 3L, -1L, 5L),
                listOf("Feed", "OBSOLETE", "DupId", "NegId", "Settings"),
            )
        assertTrue(stack.restoreState(partial, saver) { errors += it })
        assertEquals(listOf("Feed", "Settings"), stack.entries.map { it.route })
        assertEquals(listOf(2L, 5L), stack.entries.map { it.id })
        assertEquals(3, errors.size)

        // All entries corrupt: returns false and keeps existing stack intact.
        val allBad = listOf(20L, listOf(7L, 8L), listOf("OBSOLETE", 123))
        assertFalse(stack.restoreState(allBad, saver) { errors += it })
        assertEquals(listOf("Feed", "Settings"), stack.entries.map { it.route })
    }

    private class RecordingStage : UiScope, UiRegion {
        val children = ArrayList<RecordingStage>()
        var label: String = ""
        override val scope: UiScope
            get() = this

        override fun openRegion(): UiRegion = RecordingStage().also { children += it }

        override fun clear() = children.clear()

        override fun setRevealed(revealed: Boolean) {}

        override fun setDormant(dormant: Boolean) {}

        override fun setInert(inert: Boolean) {}

        override fun openChild(before: UiRegion?): UiRegion {
            val child = RecordingStage()
            val idx =
                if (before == null) children.size
                else children.indexOf(before).let { if (it < 0) children.size else it }
            children.add(idx, child)
            return child
        }

        override fun moveChild(child: UiRegion, before: UiRegion?) {
            val c = child as RecordingStage
            children.remove(c)
            val idx =
                if (before == null) children.size
                else children.indexOf(before).let { if (it < 0) children.size else it }
            children.add(idx, c)
        }

        override fun removeChild(child: UiRegion) {
            children.remove(child)
        }

        fun childLabels(): List<String> =
            children.firstOrNull()?.children?.map { it.label } ?: emptyList()
    }
}
