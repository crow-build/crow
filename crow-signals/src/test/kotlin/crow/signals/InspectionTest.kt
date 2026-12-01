package crow.signals

import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(SignalInspection::class)
class InspectionTest {

    @Test
    fun subscriberCountFollowsBindingsAndDropsToZeroWhenTheirScopeEnds() = reactiveTest {
        val count = signal(0)
        assertEquals(0, subscriberCount(count))
        val disposers =
            (1..3).map {
                root { dispose ->
                    effect({ count.value }) { _, _ -> }
                    dispose
                }
            }
        flush()
        assertEquals(3, subscriberCount(count))
        val doubled = derived { count.value * 2 }
        root { dispose ->
            effect({ doubled.value }) { _, _ -> }
            flush()
            assertEquals(4, subscriberCount(count), "the derived reads it while it's watched")
            assertEquals(1, subscriberCount(doubled))
            dispose()
        }
        disposers.forEach { it() }
        flush()
        assertEquals(0, subscriberCount(doubled))
        // Only the derived itself is left: it's eager, and alive in this test's scope.
        assertEquals(1, subscriberCount(count))
        val lazyDoubled = derived(lazy = true) { count.value * 2 }
        root { dispose ->
            effect({ lazyDoubled.value }) { _, _ -> }
            flush()
            assertEquals(2, subscriberCount(count))
            dispose()
        }
        flush()
        assertEquals(1, subscriberCount(count), "a lazy derived lets go once nothing watches it")
    }

    @Test
    fun aReadThatIsntAGraphNodeHasNoSubscribers() {
        val plain =
            object : Read<Int> {
                override val value: Int
                    get() = 1

                override fun peek(): Int = 1
            }
        assertEquals(0, subscriberCount(plain))
    }
}
