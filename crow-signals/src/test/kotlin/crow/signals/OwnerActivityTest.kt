@file:OptIn(SignalInspection::class)

package crow.signals

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OwnerActivityTest {
    @Test
    fun disposeClearsIsActiveAndNotifiesActiveObservers() = reactiveTest {
        lateinit var child: Owner
        val observed = ArrayList<Boolean>()
        var activeInsideCleanup: Pair<Boolean, Boolean>? = null

        root {
            child = currentOwner()!!
            onCleanup { activeInsideCleanup = child.isActive to child.active.peek() }
        }
        renderEffect({ child.active.value }) { v, _ -> observed += v }
        flush()

        assertTrue(child.isActive)
        assertTrue(child.active.peek())
        assertEquals(listOf(true), observed)

        child.dispose()
        assertFalse(child.isActive)
        assertFalse(child.active.peek())
        assertEquals(false to false, activeInsideCleanup)

        flush()
        assertEquals(listOf(true, false), observed)

        // Reactivating a disposed owner is a no-op; isActive and active stay false.
        child.setActive(false)
        child.setActive(true)
        flush()
        assertFalse(child.isActive)
        assertFalse(child.active.peek())
        assertEquals(listOf(true, false), observed)
    }

    @Test
    fun aScopeOpenedUnderADisposedOwnerStartsInactive() = reactiveTest {
        // A late callback can still run with a disposed owner current (for example a coroutine
        // resuming after its screen closed); anything it opens must not animate or run effects.
        lateinit var parent: Owner
        root { parent = currentOwner()!! }
        parent.dispose()
        lateinit var late: Owner
        runWithOwner(parent) { root { late = currentOwner()!! } }
        assertFalse(late.isActive)
        assertFalse(late.active.peek())
    }

    @Test
    fun activeReadAfterDisposalIsFalseWithoutLeakingSubscribers() = reactiveTest {
        lateinit var child: Owner
        root { child = currentOwner()!! }
        child.dispose()

        assertFalse(child.isActive)
        assertFalse(child.active.peek())
        assertFalse(child.active.value)
        assertEquals(0, subscriberCount(child.active))
    }

    @Test
    fun randomOwnerTreePropertyHoldsAcrossSetActiveAndDispose() {
        repeat(200) { seed ->
            reactiveTest {
                val rng = Random(seed)
                val nodeCount = rng.nextInt(4, 18)

                class ModelNode(
                    val owner: Owner,
                    val parentIndex: Int,
                    var selfActive: Boolean = true,
                    var disposed: Boolean = false,
                    var observedActive: Boolean? = null,
                    var activeRead: Read<Boolean>? = null,
                )

                val nodes = ArrayList<ModelNode>(nodeCount)
                val observerScopeDispose: () -> Unit

                // Create a separate root for external observers so we can check external tracking
                // and verify zero subscriber leaks once both the tree and observer scope dispose.
                lateinit var observerOwner: Owner
                observerScopeDispose = detachedRoot { dispose ->
                    observerOwner = currentOwner()!!
                    dispose
                }

                // Build a random tree of owners rooted under the test root.
                lateinit var treeDispose: () -> Unit
                root { dispose ->
                    treeDispose = dispose
                    val rootOwner = currentOwner()!!
                    nodes += ModelNode(rootOwner, parentIndex = -1)
                    for (i in 1 until nodeCount) {
                        val pIdx = rng.nextInt(0, i)
                        val parent = nodes[pIdx].owner
                        lateinit var created: Owner
                        runWithOwner(parent) {
                            root { created = currentOwner()!! }
                        }
                        nodes += ModelNode(created, parentIndex = pIdx)
                    }
                }

                fun expectedActive(idx: Int): Boolean {
                    var cur = idx
                    while (cur >= 0) {
                        val n = nodes[cur]
                        if (n.disposed || !n.selfActive) return false
                        cur = n.parentIndex
                    }
                    return true
                }

                fun markSubtreeDisposed(idx: Int) {
                    if (nodes[idx].disposed) return
                    nodes[idx].disposed = true
                    for (i in nodes.indices) {
                        if (nodes[i].parentIndex == idx) markSubtreeDisposed(i)
                    }
                }

                // Attach a mix of internal and external observers on active signals for ~70% of
                // nodes (leaving some unobserved initially so lazy allocation is exercised too).
                for (n in nodes) {
                    if (rng.nextInt(10) < 7) {
                        val act = n.owner.active
                        n.activeRead = act
                        // Internal observer (disposed automatically with the node's own subtree).
                        runWithOwner(n.owner) {
                            renderEffect({ act.value }) { _, _ -> }
                        }
                        // External observer (tracks transitions including disposal).
                        runWithOwner(observerOwner) {
                            renderEffect({ act.value }) { v, _ -> n.observedActive = v }
                        }
                    }
                }
                flush()

                fun assertAllInvariants(step: Int) {
                    for (i in nodes.indices) {
                        val n = nodes[i]
                        val exp = expectedActive(i)
                        assertEquals(
                            exp,
                            n.owner.isActive,
                            "seed=$seed step=$step node=$i isActive mismatch",
                        )
                        assertEquals(
                            exp,
                            n.owner.active.peek(),
                            "seed=$seed step=$step node=$i active.peek() mismatch",
                        )
                        assertEquals(
                            n.disposed,
                            n.owner.isDisposed,
                            "seed=$seed step=$step node=$i isDisposed mismatch",
                        )
                        if (n.activeRead != null) {
                            assertEquals(
                                exp,
                                n.observedActive,
                                "seed=$seed step=$step node=$i observed active mismatch",
                            )
                        }
                    }
                }

                assertAllInvariants(step = -1)

                // Run a random sequence of setActive(true/false), lazy active observation, and
                // dispose operations in arbitrary order.
                val steps = rng.nextInt(20, 60)
                for (step in 0 until steps) {
                    val idx = rng.nextInt(0, nodeCount)
                    val target = nodes[idx]
                    when (rng.nextInt(10)) {
                        in 0..3 -> {
                            target.owner.setActive(false)
                            if (!target.disposed) target.selfActive = false
                        }
                        in 4..7 -> {
                            target.owner.setActive(true)
                            if (!target.disposed) target.selfActive = true
                        }
                        8 -> {
                            // Lazily observe active mid-sequence.
                            if (target.activeRead == null) {
                                val act = target.owner.active
                                target.activeRead = act
                                runWithOwner(observerOwner) {
                                    renderEffect({ act.value }) { v, _ ->
                                        target.observedActive = v
                                    }
                                }
                            }
                        }
                        else -> {
                            target.owner.dispose()
                            markSubtreeDisposed(idx)
                        }
                    }
                    // Verify synchronous agreement between isActive and active.peek() before flush.
                    for (i in nodes.indices) {
                        val n = nodes[i]
                        val exp = expectedActive(i)
                        assertEquals(
                            exp,
                            n.owner.isActive,
                            "seed=$seed step=$step pre-flush node=$i isActive",
                        )
                        assertEquals(
                            exp,
                            n.owner.active.peek(),
                            "seed=$seed step=$step pre-flush node=$i active.peek()",
                        )
                    }
                    flush()
                    assertAllInvariants(step)
                }

                // Dispose everything and assert zero subscriber leaks on every active signal.
                treeDispose()
                observerScopeDispose()
                flush()
                for (i in nodes.indices) {
                    val n = nodes[i]
                    assertTrue(n.owner.isDisposed, "seed=$seed node=$i should be disposed")
                    assertFalse(n.owner.isActive, "seed=$seed node=$i isActive after dispose")
                    assertFalse(
                        n.owner.active.peek(),
                        "seed=$seed node=$i active.peek() after dispose",
                    )
                    assertEquals(
                        0,
                        subscriberCount(n.owner.active),
                        "seed=$seed node=$i leaked active subscribers",
                    )
                    n.activeRead?.let { saved ->
                        assertEquals(
                            0,
                            subscriberCount(saved),
                            "seed=$seed node=$i leaked saved active subscribers",
                        )
                    }
                }
            }
        }
    }
}
