package crow.signals

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoreSemanticsTest {

    @Test
    fun writesAreVisibleImmediately() = reactiveTest {
        var count by signal(0)
        count++
        assertEquals(1, count)
    }

    @Test
    fun derivedIsFreshRightAfterAWrite() = reactiveTest {
        val a = signal(1)
        val b = derived { a.value * 2 }
        a.value = 2
        assertEquals(4, b.value) // no flush needed: reads pull
    }

    @Test
    fun aFlushInsideARenderEffectsFirstRunWaitsUntilItIsDone() = reactiveTest {
        val a = signal(1)
        val log = mutableListOf<String>()
        renderEffect({ a.value }) { v, _ -> log += "other $v" }
        renderEffect({ Unit }) { _, _ ->
            log += "start"
            a.value = 2
            flush()
            log += "end"
        }
        assertEquals(listOf("other 1", "start", "end"), log)

        // Outside a mount, and inside a handler of what was mounted, a flush runs as always.
        flush()
        assertEquals("other 2", log.last())

        // A first run that throws doesn't leave flushes waiting for good.
        assertFailsWith<IllegalStateException> {
            renderEffect({ Unit }) { _, _ -> error("mount") }
            flush()
        }
        a.value = 3
        flush()
        assertEquals("other 3", log.last())
    }

    @Test
    fun diamondRecomputesEachNodeOnce() = reactiveTest {
        val a = signal(1)
        var leftRuns = 0
        var rightRuns = 0
        var bottomRuns = 0
        val left = derived {
            leftRuns++
            a.value + 1
        }
        val right = derived {
            rightRuns++
            a.value * 10
        }
        val bottom = derived {
            bottomRuns++
            left.value + right.value
        }
        val seen = mutableListOf<Int>()
        effect({ bottom.value }) { v, _ -> seen += v }
        flush()
        leftRuns = 0
        rightRuns = 0
        bottomRuns = 0

        a.value = 2
        flush()

        assertEquals(listOf(12, 23), seen)
        assertEquals(1, leftRuns)
        assertEquals(1, rightRuns)
        assertEquals(1, bottomRuns)
    }

    @Test
    fun equalResultStopsPropagation() = reactiveTest {
        val a = signal(1)
        val parity = derived { a.value % 2 }
        var downstreamRuns = 0
        val downstream = derived {
            downstreamRuns++
            parity.value
        }
        var effectRuns = 0
        effect({ downstream.value }) { _, _ -> effectRuns++ }
        flush()
        downstreamRuns = 0
        effectRuns = 0

        a.value = 3 // parity stays 1
        flush()

        assertEquals(0, downstreamRuns)
        assertEquals(0, effectRuns)
    }

    @Test
    fun effectBodyRunsOncePerFlushWithPrev() = reactiveTest {
        val a = signal(1)
        val calls = mutableListOf<Pair<Int, Int?>>()
        effect({ a.value }) { v, prev -> calls += v to prev }
        assertTrue(calls.isEmpty(), "body is deferred to the flush")
        flush()
        a.value = 2
        a.value = 3
        flush()
        assertEquals(listOf(1 to null, 3 to 1), calls)
    }

    @Test
    fun effectsNeverCompareValues() = reactiveTest {
        val a = signal(1)
        var runs = 0
        effect({ a.value % 2 }) { _, _ -> runs++ }
        flush()
        a.value = 3 // track re-runs and returns 1 again
        flush()
        assertEquals(2, runs)
    }

    @Test
    fun dynamicDependenciesAreDropped() = reactiveTest {
        val useA = signal(true)
        val a = signal("a")
        val b = signal("b")
        val seen = mutableListOf<String>()
        effect({ if (useA.value) a.value else b.value }) { v, _ -> seen += v }
        flush()
        useA.value = false
        flush()
        assertEquals(0, subscribers(a))
        a.value = "a2" // no longer a dependency
        flush()
        b.value = "b2"
        flush()
        assertEquals(listOf("a", "b", "b2"), seen)
    }

    @Test
    fun writingInsideDerivedFails() = reactiveTest {
        val a = signal(0)
        val bad =
            derived(lazy = true) {
                a.value = 1
                0
            }
        assertFailsWith<ReactiveWriteInOwnedScopeException> { bad.value }
    }

    @Test
    fun writingInsideEffectTrackFails() = reactiveTest {
        val a = signal(0)
        assertFailsWith<ReactiveWriteInOwnedScopeException> {
            effect({ a.value = 1 }) { _, _ -> }
        }
    }

    @Test
    fun ownedWriteOptsOut() = reactiveTest {
        val internal = signal(0, ownedWrite = true)
        val d = derived {
            internal.value = 5
            1
        }
        assertEquals(1, d.value)
        assertEquals(5, internal.peek())
    }

    @Test
    fun writingInsideEffectBodyCascadesInTheSameFlush() = reactiveTest {
        val a = signal(1)
        val b = signal(0)
        effect({ a.value }) { v, _ -> b.value = v * 10 }
        val seen = mutableListOf<Int>()
        effect({ b.value }) { v, _ -> seen += v }
        flush()
        a.value = 2
        flush()
        assertEquals(20, seen.last())
    }

    @Test
    fun untrackDoesNotSubscribe() = reactiveTest {
        val a = signal(1)
        val b = signal(1)
        var runs = 0
        effect({ a.value + untrack { b.value } }) { _, _ -> runs++ }
        flush()
        b.value = 2
        flush()
        assertEquals(1, runs)
        assertEquals(0, subscribers(b))
    }

    @Test
    fun cleanupsUnwindChildrenFirstThenLifo() = reactiveTest {
        val order = mutableListOf<String>()
        root { dispose ->
            onCleanup { order += "parent-1" }
            root { onCleanup { order += "child-a" } }
            root { onCleanup { order += "child-b" } }
            onCleanup { order += "parent-2" }
            dispose()
        }
        assertEquals(listOf("child-b", "child-a", "parent-2", "parent-1"), order)
    }

    @Test
    fun derivedCleansUpBeforeRecomputing() = reactiveTest {
        val a = signal(1)
        val log = mutableListOf<String>()
        val d = derived {
            val v = a.value
            onCleanup { log += "cleanup $v" }
            v
        }
        a.value = 2
        d.value
        assertEquals(listOf("cleanup 1"), log)
    }

    @Test
    fun effectScopeCleanupRunsBeforeNextBodyAndOnDispose() = reactiveTest {
        val a = signal(1)
        val log = mutableListOf<String>()
        val handle =
            effect({ a.value }) { v, _ ->
                log += "run $v"
                onCleanup { log += "cleanup $v" }
            }
        flush()
        a.value = 2
        flush()
        handle.dispose()
        assertEquals(listOf("run 1", "cleanup 1", "run 2", "cleanup 2"), log)
    }

    @Test
    fun disposedEffectStopsAndUnsubscribes() = reactiveTest {
        val a = signal(1)
        var runs = 0
        val handle = effect({ a.value }) { _, _ -> runs++ }
        flush()
        handle.dispose()
        assertEquals(0, subscribers(a))
        a.value = 2
        flush()
        assertEquals(1, runs)
    }

    @Test
    fun lazyDerivedComputesOnFirstReadAndDetachesWhenUnobserved() = reactiveTest {
        val a = signal(1)
        var runs = 0
        val d =
            derived(lazy = true) {
                runs++
                a.value * 2
            }
        assertEquals(0, runs)
        val handle = effect({ d.value }) { _, _ -> }
        assertEquals(1, runs)
        assertEquals(1, subscribers(a))
        handle.dispose()
        assertEquals(0, subscribers(a), "an unobserved lazy derived detaches from its sources")
        a.value = 5
        assertEquals(10, d.value, "and still revalidates on read")
    }

    @Test
    fun unownedDerivedNeverLeaksThroughItsSources() {
        resetRuntime()
        val a = signal(1)
        var runs = 0
        val d = derived {
            runs++
            a.value + 1
        } // no owner
        assertEquals(2, d.value)
        assertEquals(0, subscribers(a))
        assertEquals(2, d.value)
        assertEquals(1, runs, "unchanged sources: cached, no recompute")
        a.value = 9
        assertEquals(10, d.value)
        assertEquals(2, runs)
    }

    @Test
    fun keptAliveDerivedRevalidatesWithoutRecomputingWhenInputsAreEqual() = reactiveTest {
        val a = signal(listOf(1, 2))
        var runs = 0
        val sum = derived {
            runs++
            a.value.sum()
        }
        a.value = listOf(1, 2) // structurally equal: no notification at all
        assertEquals(3, sum.value)
        assertEquals(1, runs)
    }

    @Test
    fun contextDefaultProvidedAndNested() = reactiveTest {
        val theme = contextOf("light")
        assertEquals("light", theme.current)
        theme("dark") {
            assertEquals("dark", theme.current)
            theme("contrast") { assertEquals("contrast", theme.current) }
            assertEquals("dark", theme.current)
        }
    }

    @Test
    fun requiredContextThrowsWithoutProvider() = reactiveTest {
        val session = contextOf<String>()
        assertFailsWith<ContextNotFoundException> { session.current }
        session("token") { assertEquals("token", session.current) }
    }

    @Test
    fun contextIsVisibleInsideDerivedCreatedUnderTheProvider() = reactiveTest {
        val locale = contextOf("en")
        val label = locale("fr") { derived { "hello-${locale.current}" } }
        assertEquals("hello-fr", label.value)
    }

    @Test
    fun cyclesAreDetected() = reactiveTest {
        lateinit var b: Derived<Int>
        val a = derived(lazy = true) { b.value + 1 }
        b = derived(lazy = true) { a.value + 1 }
        assertFailsWith<ReactiveCycleException> { a.value }
    }

    @Test
    fun runawayEffectsHitTheCascadeGuard() = reactiveTest {
        Reactivity.maxFlushIterations = 10
        val a = signal(0)
        effect({ a.value }) { v, _ -> a.value = v + 1 }
        assertFailsWith<FlushCascadeException> { flush() }
    }

    @Test
    fun errorsGoToTheNearestBoundary() = reactiveTest {
        val a = signal(1)
        val errors = mutableListOf<String>()
        catchErrors({ errors += it.message.orEmpty() }) {
            effect({
                check(a.value < 2) { "too big" }
                a.value
            }) { _, _ ->
            }
        }
        flush()
        a.value = 2
        flush()
        assertEquals(listOf("too big"), errors)
    }

    @Test
    fun unhandledErrorsAreRethrownAfterTheFlush() = reactiveTest {
        val a = signal(1)
        var otherRan = false
        effect({ a.value }) { v, _ -> if (v == 2) error("boom") }
        effect({ a.value }) { v, _ -> if (v == 2) otherRan = true }
        flush()
        a.value = 2
        assertFailsWith<IllegalStateException> { flush() }
        assertTrue(otherRan, "one failing effect doesn't stop the others")
    }

    @Test
    fun derivedRecoversFromAnError() = reactiveTest {
        val a = signal(0)
        val inverse = derived { 10 / a.value }
        assertFailsWith<ArithmeticException> { inverse.value }
        a.value = 5
        assertEquals(2, inverse.value)
    }

    @Test
    fun onSettledRunsAfterTheFlushAndRespectsDisposal() = reactiveTest {
        val log = mutableListOf<String>()
        val a = signal(1)
        effect({ a.value }) { v, _ -> log += "effect $v" }
        onSettled { log += "settled" }
        root { dispose ->
            onSettled { log += "never" }
            dispose()
        }
        flush()
        assertEquals(listOf("effect 1", "settled"), log)
    }

    @Test
    fun renderEffectsApplyImmediatelyAndBeforeUserEffects() = reactiveTest {
        val a = signal(1)
        val log = mutableListOf<String>()
        effect({ a.value }) { v, _ -> log += "effect $v" }
        renderEffect({ a.value }) { v, _ -> log += "render $v" }
        assertEquals(listOf("render 1"), log)
        flush()
        a.value = 2
        flush()
        assertEquals(listOf("render 1", "effect 1", "render 2", "effect 2"), log)
    }

    @Test
    fun delegatedDerivedIsMemoized() = reactiveTest {
        var count by signal(2)
        var runs = 0
        val doubled by {
            runs++
            count * 2
        }
        assertEquals(4, doubled)
        assertEquals(4, doubled)
        assertEquals(1, runs)
        count = 3
        assertEquals(6, doubled)
        assertEquals(2, runs)
    }

    @Test
    fun effectNeedsAnOwner() {
        resetRuntime()
        assertFailsWith<NoOwnerException> { effect({ 1 }) { _, _ -> } }
    }

    @Test
    fun schedulerIsAskedOncePerBatch() = reactiveTest {
        var requests = 0
        Reactivity.scheduler = Scheduler { requests++ }
        val a = signal(1)
        effect({ a.value }) { _, _ -> }
        a.value = 2
        a.value = 3
        assertEquals(1, requests)
        flush()
        a.value = 4
        assertEquals(2, requests)
        assertFalse(Reactivity.isFlushing)
    }
}
