package crow.live

import crow.signals.GeneratedCodeApi
import crow.signals.LocalGraph
import crow.signals.derived
import crow.signals.effect
import crow.signals.flush
import crow.signals.intSignal
import crow.signals.root
import crow.signals.signal
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SignalGraphInspectorTest {
    @AfterTest
    fun tearDown() {
        SignalGraphInspector.disable()
    }

    @OptIn(GeneratedCodeApi::class)
    @Test
    fun capturesOwnersNodesEdgesTraceAndCleansUpOnDispose() {
        assertFalse(SignalGraphInspector.isEnabled)
        SignalGraphInspector.enable(recordTrace = true)
        assertTrue(SignalGraphInspector.isEnabled)

        var disposeRoot: (() -> Unit)? = null
        var runs = 0
        root { dispose ->
            disposeRoot = dispose
            val brew = signal("V60")
            val grams = intSignal(18)
            val summary = derived { "${brew.value}:${grams.intValue}g" }
            effect({ summary.value }) { _, _ -> runs++ }
            flush()
            assertEquals(1, runs)

            val snap = SignalGraphInspector.captureGraphSnapshot()
            assertTrue(snap.enabled)
            assertTrue(snap.owners.size >= 3)
            assertTrue(
                snap.nodes.any {
                    it.kind == "Signal" && it.valuePreview == "V60" && it.subscriberCount == 1
                }
            )
            assertTrue(
                snap.nodes.any {
                    it.kind == "IntSignal" && it.valuePreview == "18" && it.subscriberCount == 1
                }
            )
            assertTrue(
                snap.nodes.any {
                    it.kind == "Derived" && it.valuePreview == "V60:18g" && it.subscriberCount == 1
                }
            )
            assertTrue(snap.edges.size >= 3)

            val filtered = SignalGraphInspector.captureGraphSnapshot(filter = "v60")
            assertTrue(filtered.nodes.isNotEmpty())
            assertTrue(
                filtered.nodes.all {
                    "v60" in it.valuePreview.lowercase() || "v60" in it.label.lowercase()
                }
            )

            val json = snap.toJson()
            assertTrue("\"enabled\":true" in json)
            assertTrue("\"V60:18g\"" in json)

            brew.value = "Chemex"
            grams.intValue = 22
            val lg = object : LocalGraph() {}
            lg.markDirty(0b110L)
            flush()

            val trace = SignalGraphInspector.stopTrace()
            assertTrue(
                trace.events.any { it.kind == "signal_write" && "V60 -> Chemex" in it.detail }
            )
            assertTrue(trace.events.any { it.kind == "signal_write" && "18 -> 22" in it.detail })
            assertTrue(trace.events.any { it.kind == "local_graph_dirty" && it.mask == 0b110L })
            assertTrue(trace.events.any { it.kind == "flush_end" })
            val traceJson = trace.toJson()
            assertTrue("\"format\":\"crow-trace\"" in traceJson)
            assertTrue("\"signal_write\"" in traceJson)
        }

        disposeRoot!!.invoke()
        val after = SignalGraphInspector.captureGraphSnapshot()
        assertTrue(after.owners.isEmpty())
        assertTrue(after.nodes.isEmpty())
    }
}
