package crow.signals

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(SignalInspection::class)
class SignalInspectionTest {
    @AfterTest
    fun tearDown() {
        uninstallSignalInspector()
    }

    @Test
    fun disabledByDefaultAndZeroHotPathCallbacksOnReads() {
        assertNull(currentSignalInspector)

        val createdSignals = ArrayList<Read<*>>()
        val createdOwners = ArrayList<Owner>()
        val disposedOwners = ArrayList<Owner>()
        val writes = ArrayList<Triple<Read<*>, Any?, Any?>>()
        var flushStarts = 0
        var flushEnds = 0
        var dirtyMasks = 0L

        val inspector =
            object : SignalInspector {
                override fun onOwnerCreated(owner: Owner, parent: Owner?) {
                    createdOwners.add(owner)
                }

                override fun onOwnerDisposed(owner: Owner) {
                    disposedOwners.add(owner)
                }

                override fun onSignalCreated(signal: Read<*>, owner: Owner?) {
                    createdSignals.add(signal)
                }

                override fun onSignalWrite(signal: Read<*>, oldValue: Any?, newValue: Any?) {
                    writes.add(Triple(signal, oldValue, newValue))
                }

                override fun onLocalGraphDirty(graph: Owner, mask: Long) {
                    dirtyMasks = dirtyMasks or mask
                }

                override fun onFlushStart() {
                    flushStarts++
                }

                override fun onFlushEnd(rounds: Int, durationNanos: Long) {
                    flushEnds++
                }
            }

        // Disabled path: zero callbacks.
        val countBefore = intSignal(0)
        countBefore.intValue = 1
        flush()
        assertTrue(writes.isEmpty())
        assertEquals(0, flushStarts)

        // Installed inspector: hot reads NEVER fire any hook; cold paths fire cleanly.
        installSignalInspector(inspector)
        assertSame(inspector, currentSignalInspector)

        var disposeRoot: (() -> Unit)? = null
        root { dispose ->
            disposeRoot = dispose
            val count = intSignal(10)
            val label = signal("V60")
            val summary = derived { "${label.value}:${count.intValue}" }
            effect({ summary.value }) { _, _ -> }
            flush()

            // Hot reads (1000 iterations) must emit zero write/flush hooks.
            val writesBeforeReads = writes.size
            val flushesBeforeReads = flushStarts
            var acc = 0
            for (i in 1..1000) {
                acc += count.intValue
                label.value
                summary.value
            }
            assertEquals(10_000, acc)
            assertEquals(writesBeforeReads, writes.size)
            assertEquals(flushesBeforeReads, flushStarts)

            // Equal write is cut off -> zero onSignalWrite notifications.
            count.intValue = 10
            assertEquals(0, writes.size)

            // Inspect metadata helpers.
            assertEquals("IntSignal", nodeKindOf(count))
            assertEquals("Signal", nodeKindOf(label))
            assertEquals("Derived", nodeKindOf(summary))
            assertEquals(1, subscriberCount(count))
            assertEquals(1, subscriberCount(label))
            assertEquals(1, subscriberCount(summary))
            assertEquals(listOf<Read<*>>(label, count), dependenciesOf(summary as Owner))
            assertSame(currentOwner(), parentOwnerOf(summary as Owner))

            // Real writes + LocalGraph dirty + flush.
            count.intValue = 22
            label.value = "Chemex"
            val lg = object : LocalGraph() {}
            lg.markDirty(0b101L)
            flush()

            assertEquals(2, writes.size)
            assertEquals(10, writes[0].second)
            assertEquals(22, writes[0].third)
            assertEquals("V60", writes[1].second)
            assertEquals("Chemex", writes[1].third)
            assertEquals(1, versionOf(count))
            assertEquals(1, versionOf(label))
            assertEquals(0b101L, dirtyMasks)
            assertTrue(flushStarts >= 2)
            assertEquals(flushStarts, flushEnds)
            assertTrue(createdSignals.contains(count))
            assertTrue(createdSignals.contains(label))
            assertTrue(createdOwners.size >= 3)
        }

        disposeRoot!!.invoke()
        assertTrue(disposedOwners.size >= 3)

        uninstallSignalInspector()
        assertNull(currentSignalInspector)
    }
}
