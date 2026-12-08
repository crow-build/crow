package crow.signals

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred

class PrimitiveSignalsTest {

    @Test
    fun intSignalTracksReadsAndActsAsIntProp() = reactiveTest {
        val count = intSignal(10)
        val prop: IntProp = count
        val seen = ArrayList<Int>()
        renderEffect({ prop.get() }) { v, _ -> seen += v }
        assertEquals(listOf(10), seen)

        count.intValue = 10 // equal write: no notification
        flush()
        assertEquals(listOf(10), seen)

        count.intValue = 42
        flush()
        assertEquals(listOf(10, 42), seen)
        assertEquals(42, count.peekInt())
        assertEquals(42, count.value)

        count.updateInt { it + 8 }
        flush()
        assertEquals(listOf(10, 42, 50), seen)
    }

    @Test
    fun allPrimitiveSignalsSupportDelegatesAndProps() = reactiveTest {
        val i = intSignal(1)
        val l = longSignal(2L)
        val f = floatSignal(3f)
        val d = doubleSignal(4.0)
        val b = booleanSignal(false)

        var iv by i
        var lv by l
        var fv by f
        var dv by d
        var bv by b

        val sum = derived {
            (i as IntProp).get() +
                (l as LongProp).get().toInt() +
                (f as FloatProp).get().toInt() +
                (d as DoubleProp).get().toInt() +
                if ((b as BooleanProp).get()) 100 else 0
        }
        assertEquals(10, sum.value)

        iv = 2
        lv = 3L
        fv = 4f
        dv = 5.0
        bv = true
        assertEquals(114, sum.value)
        assertEquals(2, iv)
        assertEquals(3L, lv)
        assertEquals(4f, fv)
        assertEquals(5.0, dv)
        assertTrue(bv)
    }

    @Test
    fun floatAndDoubleNaNDoNotRetriggerSubscribers() = reactiveTest {
        val f = floatSignal(Float.NaN)
        val d = doubleSignal(Double.NaN)
        var runs = 0
        renderEffect({ f.floatValue to d.doubleValue }) { _, _ -> runs++ }
        assertEquals(1, runs)

        f.floatValue = Float.NaN
        d.doubleValue = Double.NaN
        flush()
        assertEquals(1, runs)

        f.floatValue = 1.5f
        flush()
        assertEquals(2, runs)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun primitiveSignalsStageAndRollbackInsideActions() = reactiveTest {
        val count = intSignal(1)
        val flag = booleanSignal(false)
        val gate = CompletableDeferred<Unit>()
        val committed = ArrayList<Pair<Int, Boolean>>()
        renderEffect({ count.intValue to flag.booleanValue }) { pair, _ -> committed += pair }
        assertEquals(listOf(1 to false), committed)

        val act = action { fail: Boolean ->
            count.intValue = 99
            flag.booleanValue = true
            // Inside the action, it reads its own staged writes.
            assertEquals(99, count.intValue)
            assertTrue(flag.booleanValue)
            gate.await()
            if (fail) error("rollback")
        }

        val run = act(true)
        // Outside the action, subscribers still see committed values.
        assertEquals(1, count.peekInt())
        assertFalse(flag.peekBoolean())
        gate.complete(Unit)
        flush()
        assertTrue(run.isCompleted)
        assertTrue(run.getCompletionExceptionOrNull() is IllegalStateException)
        assertEquals(1, count.peekInt())
        assertFalse(flag.peekBoolean())
        assertEquals(listOf(1 to false), committed)

        val commitAct = action { _: Unit ->
            count.updateInt { it + 4 }
            flag.booleanValue = true
        }
        val commitRun = commitAct(Unit)
        flush()
        assertTrue(commitRun.isCompleted)
        assertEquals(null, commitRun.getCompletionExceptionOrNull())
        assertEquals(5, count.peekInt())
        assertTrue(flag.peekBoolean())
        assertEquals(listOf(1 to false, 5 to true), committed)
    }

    @Test
    fun primitiveSignalParticipatesInHeldTransitions() = reactiveTest {
        val page = intSignal(1)
        val gate = CompletableDeferred<String>()
        val data =
            resource(key = { page.intValue }) { p ->
                if (p == 1) "page-1" else gate.await()
            }
        val shown = ArrayList<String>()
        renderEffect({ "${page.intValue}:${data.value}" }) { s, _ -> shown += s }
        flush()
        assertEquals(listOf("1:page-1"), shown)

        page.intValue = 2
        flush()
        assertTrue(isTransitionPending)
        assertEquals(listOf("1:page-1"), shown)
        assertEquals(1, committed { page.intValue })

        gate.complete("page-2")
        flush()
        assertFalse(isTransitionPending)
        assertEquals(listOf("1:page-1", "2:page-2"), shown)
    }

    @Test
    fun intSignalBindIntWorksDirectlyWithoutWrapper() = reactiveTest {
        val count = intSignal(7)
        val seen = ArrayList<Int>()
        val target =
            object : IntBindable {
                override fun applyInt(slot: Int, value: Int) {
                    seen += value
                }
            }
        bindInt(count, target, 0)
        assertEquals(listOf(7), seen)
        count.intValue = 8
        flush()
        assertEquals(listOf(7, 8), seen)
        assertSame(count, count as IntProp)
    }

    @Test
    fun floatAndDoubleEqualityMatchesBoxedSignals() = reactiveTest {
        // Same cut-off as signal<Float>() (Float.equals): NaN equals NaN, -0 differs from +0.
        val f = floatSignal(0f)
        val d = doubleSignal(Double.NaN)
        var fRuns = 0
        var dRuns = 0
        effect({ f.floatValue.toRawBits() }) { _, _ -> fRuns++ }
        renderEffect({ d.doubleValue.toRawBits() }) { _, _ -> dRuns++ }
        flush()
        f.floatValue = -0f
        d.doubleValue = Double.NaN
        flush()
        assertEquals(2, fRuns)
        assertEquals(1, dRuns)
        assertEquals(1, (f as Source).version)
        assertEquals(0, (d as Source).version)
    }

    @Test
    fun primitiveSignalsKeepOneUnboxedGetter() {
        // Read<T> must not extend Prop<T>: IntSignal would then inherit Prop<Int>.get() too, and
        // Kotlin makes the boxed get() the real method, so every IntProp read would box.
        assertFalse(Prop::class.java.isAssignableFrom(Read::class.java))
        val signals =
            listOf(
                intSignal(1),
                longSignal(1L),
                floatSignal(1f),
                doubleSignal(1.0),
                booleanSignal(true),
            )
        val getters =
            signals.map { signal ->
                signal.javaClass.methods
                    .filter { it.name == "get" && it.parameterCount == 0 }
                    .map { it.returnType }
            }
        assertEquals(
            listOf(
                listOf(Int::class.javaPrimitiveType),
                listOf(Long::class.javaPrimitiveType),
                listOf(Float::class.javaPrimitiveType),
                listOf(Double::class.javaPrimitiveType),
                listOf(Boolean::class.javaPrimitiveType),
            ),
            getters,
        )
    }

    @OptIn(GeneratedCodeApi::class)
    @Test
    fun propOfPassesSignalsAndDerivedAsIsAndWrapsOtherReads() = reactiveTest {
        val title = signal("a")
        val upper = derived { title.value.uppercase() }
        val shout =
            object : Read<String> {
                override val value: String
                    get() = title.value + "!"

                override fun peek(): String = title.peek() + "!"
            }
        assertSame<Any>(title, propOf(title))
        assertSame<Any>(upper, propOf(upper))
        val wrapped = propOf(shout)
        assertFalse((wrapped as Any) === shout)
        val seen = ArrayList<String>()
        renderEffect({ propOf(title).get() + propOf(upper).get() + wrapped.get() }) { v, _ ->
            seen += v
        }
        title.value = "b"
        flush()
        assertEquals(listOf("aAa!", "bBb!"), seen)
    }
}
