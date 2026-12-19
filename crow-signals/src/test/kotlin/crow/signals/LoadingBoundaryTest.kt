package crow.signals

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A stand-in for a loading resource: reading it while closed is not ready. */
private class Gate(open: Boolean = false) {
    val isOpen = signal(open)

    fun <T> read(value: T): T {
        if (!isOpen.value) notReady(isOpen)
        return value
    }
}

class LoadingBoundaryTest {

    @Test
    fun notReadyContentWaitsAndRevealsInOneFlush() = reactiveTest {
        val gate = Gate()
        val log = ArrayList<String>()
        lateinit var boundary: LoadingBoundary
        root {
            loadingBoundary { b ->
                boundary = b
                renderEffect({ gate.read("data") }) { v, _ -> log += "render $v" }
                effect({ gate.read(1) }) { v, _ -> log += "effect $v" }
                effect({ 2 }) { v, _ ->
                    log += "ready effect $v"
                } // ready, but its body waits for reveal
                onSettled { log += "settled" }
            }
        }
        flush()
        assertTrue(boundary.isLoading.value)
        assertFalse(boundary.isRevealed)
        assertEquals(emptyList(), log)

        gate.isOpen.value = true
        flush()
        assertFalse(boundary.isLoading.value)
        assertTrue(boundary.isRevealed)
        assertEquals(listOf("render data", "effect 1", "ready effect 2", "settled"), log)
    }

    @Test
    fun readyContentRevealsAtOnce() = reactiveTest {
        val log = ArrayList<String>()
        lateinit var boundary: LoadingBoundary
        root {
            loadingBoundary { b ->
                boundary = b
                effect({ 1 }) { v, _ -> log += "effect $v" }
            }
        }
        assertTrue(boundary.isRevealed)
        assertFalse(boundary.isLoading.value)
        flush()
        assertEquals(listOf("effect 1"), log)
    }

    @Test
    fun catchingNotReadyDoesNotHideIt() = reactiveTest {
        val gate = Gate()
        val log = ArrayList<String>()
        lateinit var boundary: LoadingBoundary
        root {
            loadingBoundary { b ->
                boundary = b
                // User code that swallows everything: the tracking flag is authoritative anyway.
                renderEffect({ runCatching { gate.read("data") }.getOrDefault("fallback") }) { v, _
                    ->
                    log += v
                }
            }
        }
        flush()
        assertTrue(boundary.isLoading.value)
        assertEquals(emptyList(), log)
        gate.isOpen.value = true
        flush()
        assertEquals(listOf("data"), log)
    }

    @Test
    fun derivedValuesPassNotReadyOn() = reactiveTest {
        val gate = Gate()
        val log = ArrayList<String>()
        var computed = 0
        lateinit var boundary: LoadingBoundary
        root {
            val d = derived {
                computed++
                // Catches it, but stays not ready.
                try {
                    gate.read(10)
                } catch (e: Throwable) {
                    -1
                }
            }
            loadingBoundary { b ->
                boundary = b
                renderEffect({ d.value * 2 }) { v, _ -> log += "$v" }
            }
        }
        flush()
        assertTrue(boundary.isLoading.value)
        gate.isOpen.value = true
        flush()
        assertEquals(listOf("20"), log)
        assertTrue(boundary.isRevealed)
        assertEquals(2, computed)
    }

    @Test
    fun afterRevealContentKeepsItsOutputAndReportsPending() = reactiveTest {
        val gate = Gate(open = true)
        val n = signal(1)
        val log = ArrayList<String>()
        lateinit var boundary: LoadingBoundary
        root {
            loadingBoundary { b ->
                boundary = b
                renderEffect({ gate.read(n.value) }) { v, _ -> log += "render $v" }
            }
        }
        assertTrue(boundary.isRevealed)
        gate.isOpen.value = false
        n.value = 2
        flush()
        assertFalse(boundary.isLoading.value)
        assertTrue(boundary.isPending.value)
        assertEquals(listOf("render 1"), log)
        gate.isOpen.value = true
        flush()
        assertFalse(boundary.isPending.value)
        assertEquals(listOf("render 1", "render 2"), log)
    }

    @Test
    fun disposingTheLastWaitingComputationReveals() = reactiveTest {
        val gate = Gate()
        lateinit var boundary: LoadingBoundary
        lateinit var waiting: Disposable
        root {
            loadingBoundary { b ->
                boundary = b
                waiting = renderEffect({ gate.read(1) }) { _, _ -> }
            }
        }
        assertTrue(boundary.isLoading.value)
        waiting.dispose()
        flush()
        assertTrue(boundary.isRevealed)
        assertFalse(boundary.isLoading.value)
    }

    @Test
    fun inactiveOwnersDeferEffectBodiesAndSettledCallbacks() = reactiveTest {
        val n = signal(1)
        val log = ArrayList<String>()
        lateinit var outer: Owner
        lateinit var inner: Owner
        root {
            outer = currentOwner()!!
            root {
                inner = currentOwner()!!
                renderEffect({ n.value }) { v, _ -> log += "render $v" }
                effect({ n.value }) { v, _ -> log += "effect $v" }
            }
        }
        flush()
        log.clear()
        outer.setActive(false)
        inner.setActive(false)
        assertFalse(inner.isActive)
        n.value = 2
        n.value = 3
        flush()
        runWithOwner(inner) { onSettled { log += "settled" } }
        flush()
        assertEquals(
            listOf("render 3"),
            log,
        ) // bindings keep the nodes current; the effect body waits
        outer.setActive(true)
        flush()
        assertFalse(inner.isActive) // still inactive itself
        assertEquals(listOf("render 3"), log)
        inner.setActive(true)
        flush()
        assertEquals(
            listOf("render 3", "effect 3", "settled"),
            log,
        ) // one body run, with the latest value
    }

    @OptIn(SignalInspection::class)
    @Test
    fun unobservedLoadingBoundaryCreatesZeroSignalsAndTracksLateObservers() = reactiveTest {
        var signalsCreated = 0
        val inspector =
            object : SignalInspector {
                override fun onSignalCreated(signal: Read<*>, owner: Owner?) {
                    signalsCreated++
                }
            }
        val gate = Gate()
        lateinit var boundary: LoadingBoundary
        installSignalInspector(inspector)
        try {
            root {
                loadingBoundary { b ->
                    boundary = b
                    // Peek without tracking must not allocate a backing SignalNode.
                    assertFalse(b.isLoading.peek())
                    assertFalse(b.isPending.peek())
                }
            }
            flush()
            assertEquals(0, signalsCreated, "unobserved LoadingBoundary must create 0 signals")
        } finally {
            uninstallSignalInspector()
        }

        // Now test blocking BEFORE any tracked observer subscribes, then observing late.
        val observedLoading = ArrayList<Boolean>()
        val observedPending = ArrayList<Boolean>()
        lateinit var b2: LoadingBoundary
        root {
            loadingBoundary { b ->
                b2 = b
                renderEffect({ gate.read("v") }) { _, _ -> }
            }
            // Subscribe after b2 is already blocked (isLoading == true).
            renderEffect({ b2.isLoading.value }) { v, _ -> observedLoading += v }
            renderEffect({ b2.isPending.value }) { v, _ -> observedPending += v }
        }
        flush()
        assertEquals(listOf(true), observedLoading)
        assertEquals(listOf(false), observedPending)

        gate.isOpen.value = true
        flush()
        assertEquals(listOf(true, false), observedLoading)
        assertEquals(listOf(false), observedPending)

        gate.isOpen.value = false
        flush()
        assertEquals(listOf(true, false), observedLoading)
        assertEquals(listOf(false, true), observedPending)

        gate.isOpen.value = true
        flush()
        assertEquals(listOf(false, true, false), observedPending)
    }
}
