package crow.runtime

import crow.signals.Signal
import crow.signals.root
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HotLiteralsTest {
    private val seen = ArrayList<String>()
    private lateinit var count: Signal<Int>

    private class Scope : UiScope {
        override fun openRegion(): UiRegion =
            object : UiRegion {
                override val scope: UiScope = Scope()

                override fun clear() {}
            }
    }

    @AfterTest
    fun tearDown() {
        HotRegistry.reset()
    }

    private val title = HotBody { _, _ ->
        count = HotRegistry.hotSignal("count") { HotLiterals.int("Title()", 0, 0) }
        val text = HotLiterals.string("Title()", 1, "hi")
        if (text == "crash") error("boom")
        seen += "$text ${count.peek()}"
    }

    private val price = HotBody { _, _ ->
        val value = HotLiterals.double("Price()", 0, 1.5)
        seen += "$value"
    }

    private fun mount() {
        root {
            HotRegistry.mount("Title()", Scope(), emptyArray(), title)
            HotRegistry.mount("Price()", Scope(), emptyArray(), price)
        }
        seen.clear()
    }

    @Test
    fun aNewValueRemountsOnlyItsComponentWithStateKept() {
        mount()
        count.value = 7

        val report =
            HotRegistry.applyLiterals(mapOf("Title()" to listOf(HotLiteral(1, "hi", "hello"))))

        assertTrue(report.succeeded)
        assertEquals(listOf("Title()"), report.reloadedKeys)
        assertEquals(1, report.remountedSlots)
        assertEquals(listOf("hello 7"), seen)
    }

    @Test
    fun aNewDefaultReachesStateTheUserHasntChanged() {
        mount()
        HotRegistry.applyLiterals(mapOf("Title()" to listOf(HotLiteral(0, 0, 5))))
        assertEquals(listOf("hi 5"), seen)
    }

    @Test
    fun eachCallHoldsAllOfAComponentsReplacements() {
        mount()
        val both = listOf(HotLiteral(0, 0, 5), HotLiteral(1, "hi", "hello"))
        HotRegistry.applyLiterals(mapOf("Title()" to both))
        assertEquals(0, HotRegistry.applyLiterals(mapOf("Title()" to both)).remountedSlots)

        HotRegistry.applyLiterals(mapOf("Title()" to both.take(1)))
        HotRegistry.applyLiterals(mapOf("Title()" to emptyList()))

        assertEquals(listOf("hello 5", "hi 5", "hi 0"), seen)
    }

    @Test
    fun aValueForOtherCodeIsRefusedAndNothingChanges() {
        mount()
        HotRegistry.applyLiterals(mapOf("Price()" to listOf(HotLiteral(0, 1.5, 2.5))))
        seen.clear()

        val report =
            HotRegistry.applyLiterals(
                mapOf(
                    "Title()" to listOf(HotLiteral(1, "hey", "hello")),
                    "Price()" to listOf(HotLiteral(0, 1.5, 3.5)),
                )
            )

        assertFalse(report.succeeded)
        assertTrue("compiled as hi, not hey" in report.error?.message.orEmpty())
        assertEquals("2.5", (listOf("2.5") + seen.filter { it.first().isDigit() }).last())
        assertEquals("hi 0", seen.last { !it.first().isDigit() })
        // The refusal isn't remembered.
        assertTrue(
            HotRegistry.applyLiterals(mapOf("Price()" to listOf(HotLiteral(0, 1.5, 4.5)))).succeeded
        )
        assertEquals("4.5", seen.last())
    }

    @Test
    fun aValueTheComponentCantMountWithIsRolledBack() {
        mount()
        HotRegistry.applyLiterals(mapOf("Title()" to listOf(HotLiteral(1, "hi", "hello"))))
        count.value = 7

        val report =
            HotRegistry.applyLiterals(mapOf("Title()" to listOf(HotLiteral(1, "hi", "crash"))))

        assertEquals("boom", report.error?.message)
        assertEquals("hello 7", seen.last())
    }

    @Test
    fun newCodeRunsWithItsOwnLiteralsUnlessItRollsBack() {
        mount()
        val replaced = mapOf("Title()" to listOf(HotLiteral(1, "hi", "hello")))
        HotRegistry.applyLiterals(replaced)

        assertFalse(HotRegistry.reload(mapOf("Title()" to HotBody { _, _ -> error("bad") })).succeeded)
        assertEquals("hello 0", seen.last(), "the old code comes back with its replaced literals")

        assertTrue(HotRegistry.reload(mapOf("Title()" to title)).succeeded)
        assertEquals("hi 0", seen.last(), "new code has the newest literals compiled in")
    }

    @Test
    fun aValueOfAnotherTypeIsRefused() {
        mount()
        val failure = runCatching {
            HotRegistry.applyLiterals(mapOf("Title()" to listOf(HotLiteral(1, "hi", 3))))
        }
        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
        assertEquals(emptyList(), seen)
    }
}
