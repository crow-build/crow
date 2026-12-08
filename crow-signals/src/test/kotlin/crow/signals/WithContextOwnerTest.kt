@file:OptIn(SignalInspection::class)

package crow.signals

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WithContextOwnerTest {

    private val localTag = contextOf("default")

    @Test
    fun switchesContextOwnerWhilePreservingReactionAndDerivedTracking() = reactiveTest {
        val sigA = signal(1)
        val sigB = signal(10)
        lateinit var ownerA: Owner
        lateinit var ownerB: Owner
        var invalidations = 0

        val dispose = root { dispose ->
            localTag("A") { ownerA = assertNotNull(currentOwner()) }
            localTag("B") { ownerB = assertNotNull(currentOwner()) }

            val reaction = reaction { invalidations++ }
            val seen = ArrayList<String>()
            fun drawPass() {
                reaction.track {
                    val outerOwner = currentOwner()
                    val outerObserver = Runtime.observer
                    seen +=
                        withContextOwner(ownerA) {
                            assertSame(outerObserver, Runtime.observer)
                            assertSame(ownerA, currentOwner())
                            "${localTag.current}:${sigA.value}"
                        }
                    assertSame(outerOwner, currentOwner())
                    assertSame(outerObserver, Runtime.observer)

                    seen +=
                        withContextOwner(ownerB) {
                            assertSame(outerObserver, Runtime.observer)
                            assertSame(ownerB, currentOwner())
                            "${localTag.current}:${sigB.value}"
                        }
                    assertSame(outerOwner, currentOwner())
                    assertSame(outerObserver, Runtime.observer)
                }
            }

            drawPass()
            assertEquals(listOf("A:1", "B:10"), seen)
            assertEquals(0, invalidations)

            // Mutating sigA invalidates the reaction (proving tracking was preserved inside ownerA).
            sigA.value = 2
            flush()
            assertEquals(1, invalidations)

            seen.clear()
            drawPass()
            assertEquals(listOf("A:2", "B:10"), seen)

            // Mutating sigB also invalidates the reaction (tracking preserved inside ownerB).
            sigB.value = 20
            flush()
            assertEquals(2, invalidations)

            seen.clear()
            drawPass()
            assertEquals(listOf("A:2", "B:20"), seen)

            // Also verify derived tracking through withContextOwner.
            val combined = derived {
                val a = withContextOwner(ownerA) { "${localTag.current}=${sigA.value}" }
                val b = withContextOwner(ownerB) { "${localTag.current}=${sigB.value}" }
                "$a,$b"
            }
            assertEquals("A=2,B=20", combined.value)
            sigA.value = 3
            assertEquals("A=3,B=20", combined.value)
            sigB.value = 30
            assertEquals("A=3,B=30", combined.value)
            dispose
        }

        dispose()
        assertEquals(0, subscriberCount(sigA))
        assertEquals(0, subscriberCount(sigB))
    }

    @Test
    fun nullOwnerDetachesContextAndRestoresOnReturnAndException() = reactiveTest {
        val sig = signal(1)
        var runs = 0

        val dispose = root { dispose ->
            localTag("outer") {
                renderEffect({
                    runs++
                    val effectOwner = assertNotNull(currentOwner())
                    val observerBefore = Runtime.observer
                    val detachedTag =
                        withContextOwner(null) {
                            assertNull(currentOwner())
                            assertSame(observerBefore, Runtime.observer)
                            val v = sig.value
                            "${localTag.current}:$v"
                        }
                    assertSame(effectOwner, currentOwner())
                    assertEquals("outer", localTag.current)
                    assertSame(observerBefore, Runtime.observer)

                    assertFailsWith<IllegalStateException> {
                        withContextOwner(null) {
                            assertNull(currentOwner())
                            assertSame(observerBefore, Runtime.observer)
                            throw IllegalStateException("boom")
                        }
                    }
                    assertSame(effectOwner, currentOwner())
                    assertEquals("outer", localTag.current)
                    assertSame(observerBefore, Runtime.observer)
                    detachedTag
                }) { _, _ -> }
            }
            dispose
        }

        assertEquals(1, runs)
        sig.value = 2
        flush()
        assertEquals(2, runs)

        dispose()
        assertEquals(0, subscriberCount(sig))
    }

    @Test
    fun arbitraryNestedObserverStacksArePreservedAcrossReturnsAndExceptions() {
        class PlannedBoom : RuntimeException("planned")

        repeat(200) { seed ->
            reactiveTest {
                val testRootOwner = currentOwner()
                val rng = Random(seed)
                val owners = ArrayList<Owner?>()
                val expectedTags = HashMap<Owner?, String>()
                owners += null
                expectedTags[null] = "default"

                lateinit var disposeTree: () -> Unit
                root { dispose ->
                    disposeTree = dispose
                    val treeOwner = assertNotNull(currentOwner())
                    val count = rng.nextInt(3, 8)
                    for (i in 0 until count) {
                        val tag = "tag-$i"
                        localTag(tag) {
                            val o = assertNotNull(currentOwner())
                            owners += o
                            expectedTags[o] = tag
                        }
                    }

                    val signals = List(6) { signal(0) }

                    fun runStep(depth: Int) {
                        val ownerBefore = currentOwner()
                        val observerBefore = Runtime.observer
                        val shouldThrow = depth > 0 && rng.nextInt(5) == 0
                        // Sometimes propagate exceptions up multiple frames instead of catching locally.
                        val catchLocally = rng.nextBoolean()

                        fun executeFrame(body: () -> Unit) {
                            if (catchLocally) {
                                try {
                                    body()
                                } catch (_: PlannedBoom) {
                                    // Unwound across one or more frames; check invariants below.
                                }
                                assertSame(
                                    observerBefore,
                                    Runtime.observer,
                                    "seed=$seed depth=$depth observer not restored",
                                )
                                assertSame(
                                    ownerBefore,
                                    currentOwner(),
                                    "seed=$seed depth=$depth owner not restored",
                                )
                            } else {
                                try {
                                    body()
                                } finally {
                                    assertSame(
                                        observerBefore,
                                        Runtime.observer,
                                        "seed=$seed depth=$depth observer not restored on unwind",
                                    )
                                    assertSame(
                                        ownerBefore,
                                        currentOwner(),
                                        "seed=$seed depth=$depth owner not restored on unwind",
                                    )
                                }
                            }
                        }

                        if (depth >= 5) {
                            val target = owners[rng.nextInt(owners.size)]
                            executeFrame {
                                withContextOwner(target) {
                                    assertSame(
                                        observerBefore,
                                        Runtime.observer,
                                        "seed=$seed leaf observer changed",
                                    )
                                    assertSame(
                                        target,
                                        currentOwner(),
                                        "seed=$seed leaf owner mismatch",
                                    )
                                    assertEquals(
                                        expectedTags[target],
                                        localTag.current,
                                        "seed=$seed leaf context mismatch",
                                    )
                                    signals[rng.nextInt(signals.size)].value
                                    if (shouldThrow) throw PlannedBoom()
                                }
                            }
                            return
                        }

                        executeFrame {
                            when (rng.nextInt(5)) {
                                0 -> {
                                    val target = owners[rng.nextInt(owners.size)]
                                    withContextOwner(target) {
                                        assertSame(
                                            observerBefore,
                                            Runtime.observer,
                                            "seed=$seed depth=$depth observer changed",
                                        )
                                        assertSame(target, currentOwner())
                                        assertEquals(expectedTags[target], localTag.current)
                                        signals[rng.nextInt(signals.size)].value
                                        runStep(depth + 1)
                                        assertSame(
                                            observerBefore,
                                            Runtime.observer,
                                            "seed=$seed depth=$depth observer changed after child",
                                        )
                                        assertSame(target, currentOwner())
                                        if (shouldThrow) throw PlannedBoom()
                                    }
                                }
                                1 -> {
                                    val r = runWithOwner(treeOwner) { reaction {} }
                                    try {
                                        r.track {
                                            val rObs = Runtime.observer
                                            assertTrue(rObs != null && rObs !== observerBefore)
                                            runStep(depth + 1)
                                            assertSame(rObs, Runtime.observer)
                                            if (shouldThrow) throw PlannedBoom()
                                        }
                                    } finally {
                                        r.dispose()
                                    }
                                }
                                2 -> {
                                    val d =
                                        derived(lazy = true) {
                                            val dObs = Runtime.observer
                                            assertTrue(dObs != null && dObs !== observerBefore)
                                            runStep(depth + 1)
                                            assertSame(dObs, Runtime.observer)
                                            if (shouldThrow) throw PlannedBoom()
                                            42
                                        }
                                    d.value
                                }
                                3 -> {
                                    untrack {
                                        assertNull(Runtime.observer)
                                        runStep(depth + 1)
                                        assertNull(Runtime.observer)
                                        if (shouldThrow) throw PlannedBoom()
                                    }
                                }
                                else -> {
                                    val target = owners[rng.nextInt(owners.size)]
                                    runWithOwner(target) {
                                        assertNull(Runtime.observer)
                                        assertSame(target, currentOwner())
                                        runStep(depth + 1)
                                        assertNull(Runtime.observer)
                                        assertSame(target, currentOwner())
                                        if (shouldThrow) throw PlannedBoom()
                                    }
                                }
                            }
                        }
                    }

                    // Run from a live Reaction outer observer and confirm its tracking survives.
                    var outerInvalidated = false
                    val outerReaction = reaction { outerInvalidated = true }
                    val sentinel = signals[0]
                    outerReaction.track {
                        val outerObs = assertNotNull(Runtime.observer)
                        withContextOwner(owners[1]) { sentinel.value }
                        try {
                            runStep(depth = 0)
                        } catch (_: PlannedBoom) {
                            // Allowed when an exception unwinds all the way to the root frame.
                        }
                        assertSame(outerObs, Runtime.observer)
                    }
                    assertNull(Runtime.observer)
                    sentinel.value = 1
                    flush()
                    assertTrue(
                        outerInvalidated,
                        "seed=$seed outer reaction lost tracking across nested withContextOwner stack",
                    )
                    outerReaction.dispose()

                    // Verify zero subscriber leaks after tree disposal.
                    disposeTree()
                    flush()
                    for (s in signals) {
                        assertEquals(0, subscriberCount(s), "seed=$seed leaked subscriber")
                    }
                }

                assertNull(Runtime.observer)
                assertSame(testRootOwner, currentOwner())
            }
        }
    }
}
