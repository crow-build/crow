package crow.runtime

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure-JVM tests for [BackStack] forward history and [PanelState] defensive restoration. End-to-end
 * [TestNavRuntime] host flow tests live in `:crow-ui-test` (`TestNavRuntimeTest`).
 */
class PhaseCNavigationTest {

    private val stringSaver = Saver<String>(save = { it }, restore = { it as String })

    @Test
    fun forwardHistoryTracksPoppedEntriesPreservesIdsAndClearsOnNewBranch() {
        val stack = BackStack("A", maxForwardHistory = 2)
        val b = stack.push("B")
        val c = stack.push("C")
        val d = stack.push("D")
        assertFalse(stack.canGoForward)

        // Pop D, C, B -> cap=2 retains only C and B (D evicted as oldest popped).
        assertTrue(stack.pop())
        assertTrue(stack.pop())
        assertTrue(stack.pop())
        assertEquals(listOf("A"), stack.entries.map { it.route })
        assertTrue(stack.canGoForward)
        assertEquals(listOf(c.id, b.id), stack.forwardEntries.map { it.id })
        assertTrue(d.id !in stack.forwardEntries.map { it.id })

        // Go forward restores B with exact same NavEntry.id!
        assertTrue(stack.goForward())
        assertEquals("B", stack.top.route)
        assertEquals(b.id, stack.top.id)
        assertEquals(listOf(c.id), stack.forwardEntries.map { it.id })

        // Pushing a new branch X clears remaining forward history (C).
        stack.push("X")
        assertFalse(stack.canGoForward)
        assertEquals(emptyList(), stack.forwardEntries)
        assertFalse(stack.goForward())
    }

    @Test
    fun panelStateRestoreHandlesCorruptDetailAndExtraGracefully() {
        val state = PanelState<String, String, String>("Main", "Detail", "Extra")
        val saved = state.saveState(stringSaver, stringSaver, stringSaver)
        val errors = ArrayList<Throwable>()
        val flakyDetail = Saver<String>(save = { it }, restore = { error("schema drift") })
        val restored = PanelState<String, String, String>("Fallback")
        assertTrue(
            restored.restoreState(saved, stringSaver, flakyDetail, stringSaver) { errors += it }
        )
        assertEquals("Main", restored.main)
        assertNull(restored.detail)
        assertEquals("Extra", restored.extra)
        assertEquals(1, errors.size)
    }

    @Test
    fun panelRestoreRejectsDuplicateIds() {
        val errors = ArrayList<Throwable>()
        val panels = PanelState<String, String, String>(main = "M0")
        val dupPayload = listOf(10L, 1L, "M1", 1L, "D1", 1L, "E1", "Extra")
        assertTrue(
            panels.restoreState(dupPayload, stringSaver, stringSaver, stringSaver) { errors += it }
        )
        assertEquals("M1", panels.main)
        assertEquals(null, panels.detail)
        assertEquals(null, panels.extra)
        assertEquals(2, errors.size)
    }
}
