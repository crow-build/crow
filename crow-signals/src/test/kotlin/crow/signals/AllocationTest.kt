package crow.signals

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Exact allocation per reactive node on HotSpot (per-thread allocated bytes), as a regression guard
 * for the memory layout of owners and reactions. HotSpot's layout differs from ART's (12-byte
 * headers vs 8), so the numbers are a proxy. The limits are today's exact values (compressed oops):
 * a regression has to be explained, not absorbed.
 */
@OptIn(GeneratedCodeApi::class)
class AllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun allocated(): Long = threads.getThreadAllocatedBytes(Thread.currentThread().id)

    private class Sink : Bindable<String>, IntBindable {
        var last: Any? = null

        override fun apply(slot: Int, value: String) {
            last = value
        }

        override fun applyInt(slot: Int, value: Int) {
            last = value
        }
    }

    /**
     * Bytes allocated per call of [make], averaged over [n] calls inside one root (after warm-up).
     */
    private fun perNode(n: Int = 20_000, make: () -> Unit): Long {
        repeat(2) {
            root { dispose ->
                repeat(n) { make() }
                dispose()
            }
        }
        var bytes = 0L
        root { dispose ->
            val before = allocated()
            repeat(n) { make() }
            bytes = allocated() - before
            dispose()
        }
        return bytes / n
    }

    @Test
    fun orderedRenderBatchesReuseTheirStorage() = reactiveTest {
        val source = signal(0)
        val prop = IntProp { source.value }
        val sink = Sink()
        repeat(128) { bindInt(prop, sink) }
        fun cycle() {
            source.value = 1 - source.peek()
            flush()
        }
        repeat(1000) { cycle() }
        val start = allocated()
        repeat(2000) { cycle() }
        val bytes = (allocated() - start) / 2000
        // Even one 128-reference snapshot costs over 512 bytes with compressed references.
        assertTrue(bytes < 512, "Ordered flush allocated $bytes bytes per batch")
    }

    @Test
    fun bindingsAndEffectsStaySmall() {
        val source = signal("x")
        val count = signal(1)
        val sink = Sink()
        val text = Prop { source.value }
        val number = IntProp { count.value }
        val binding = perNode { bind(text, sink) }
        val intBinding = perNode { bindInt(number, sink) }
        val effect = perNode { renderEffect({ source.value }) { v, _ -> sink.last = v } }
        val scope = perNode { root {} }
        println(
            "E1 allocation (HotSpot): bind=$binding B, bindInt=$intBinding B, renderEffect=$effect B, empty scope=$scope B"
        )
        // A binding is its node (64 B) plus one dependency link (40 B): no lambdas, no scope
        // object.
        // Before owners moved their rarely used fields into OwnerExt: 128 B.
        assertTrue(binding <= 104, "bind() allocates $binding bytes")
        assertTrue(intBinding <= 104, "bindInt() allocates $intBinding bytes")
        assertTrue(effect <= 144, "renderEffect() allocates $effect bytes")
        // root { }: the scope owner plus a one-field dispose lambda. It was a bound `scope::dispose`
        // reference until Kotlin 2.5.0 grew those by a field (72 B, then 80 B).
        assertTrue(scope <= 48, "an empty scope allocates $scope bytes")
    }
}
