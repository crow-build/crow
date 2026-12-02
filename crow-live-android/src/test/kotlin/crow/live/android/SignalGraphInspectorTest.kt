package crow.live.android

import crow.signals.Signal
import crow.signals.root
import crow.signals.signal
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** `crow inspect signals`: it answers on first use and doesn't hold on to dead state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SignalGraphInspectorTest {
    @After
    fun tearDown() {
        AndroidSignalGraphInspector.disable()
    }

    @Test
    fun theFirstCaptureTurnsTrackingOnInsteadOfAnsweringDisabled() {
        AndroidSignalGraphInspector.disable()
        val first = AndroidSignalGraphInspector.captureGraphJson()
        assertTrue(first.startsWith("{\"enabled\":true"), first)
        root { dispose ->
            signal("created after the first capture")
            val graph = AndroidSignalGraphInspector.captureGraphJson()
            assertTrue("created after the first capture" in graph, graph)
            dispose()
        }
    }

    // In `crow dev` builds tracking is on for the whole process: a signal made outside any owner
    // has no disposal to drop it, so the tracker must not be what keeps it alive.
    @Test
    fun aSignalWithNoOwnerIsForgottenOnceUnreachable() {
        AndroidSignalGraphInspector.enable()
        val kept: Signal<String> = signal("unowned and kept")
        assertTrue(trackDroppedSignal(), "an unowned signal is tracked while it lives")
        var collected = false
        for (attempt in 0 until 50) {
            System.gc()
            Thread.sleep(10)
            if ("unowned and dropped" !in AndroidSignalGraphInspector.captureGraphJson()) {
                collected = true
                break
            }
        }
        assertTrue(collected, "the tracker kept an unreachable signal alive")
        val graph = AndroidSignalGraphInspector.captureGraphJson()
        assertTrue(kept.value in graph, graph)
    }

    /** Creates an unowned signal, reports whether the graph shows it, and lets it go. */
    private fun trackDroppedSignal(): Boolean {
        val dropped = signal("unowned and dropped")
        return dropped.value in AndroidSignalGraphInspector.captureGraphJson()
    }
}
