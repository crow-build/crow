package crow.ui

import android.util.DisplayMetrics
import androidx.test.core.app.ApplicationProvider
import crow.ui.node.LNode
import crow.ui.node.hitTest
import crow.ui.node.measure
import crow.ui.node.place
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Direct [NodeRegion] tests on the JVM via Robolectric: anchor insertion order, ordered child
 * regions (`openChild`, `moveChild`, `removeChild`), nested regions inside child regions, layout
 * positions after reorders, and `setRevealed`/`setDormant`/`setInert` state propagation.
 */
@RunWith(RobolectricTestRunner::class)
class NodeRegionTest {
    private fun env(): UiEnv {
        val metrics = DisplayMetrics().apply { density = 1f }
        return UiEnv(metrics, ApplicationProvider.getApplicationContext())
    }

    private fun rootScope(parent: LNode): UiNodeScope = UiNodeScope(parent, env(), null, null, 0)

    /** A labeled non-anchor box so child ordering can be asserted cleanly alongside anchors. */
    private class NamedBox(val name: String, h: Int) : LNode(BOX) {
        init {
            width = 100
            height = h
        }
    }

    private fun emitBox(scope: UiNodeScope, name: String, height: Int): NamedBox =
        attach(scope, NamedBox(name, height)) as NamedBox

    private fun namedOrder(parent: LNode): List<String> {
        val out = ArrayList<String>()
        for (i in 0 until parent.childCount) {
            val c = parent.child(i)
            assertEquals(i, c.indexInParent, "indexInParent mismatch at $i")
            if (c is NamedBox) out += c.name
        }
        return out
    }

    private fun layoutAndYPositions(col: LNode): List<Pair<String, Int>> {
        col.measure(200, 1000)
        col.place()
        val out = ArrayList<Pair<String, Int>>()
        for (i in 0 until col.childCount) {
            val c = col.child(i)
            if (c is NamedBox) out += c.name to c.y
        }
        return out
    }

    @Test
    fun regionInsertsBeforeAnchorKeepingSurroundingSiblingsInOrder() {
        val col = LNode(LNode.COLUMN).apply { width = 100 }
        val scope = rootScope(col)

        emitBox(scope, "before", 10)
        val region = scope.openRegion() as NodeRegion
        emitBox(scope, "after", 10)

        emitBox(region.scope as UiNodeScope, "r1", 20)
        emitBox(region.scope as UiNodeScope, "r2", 30)

        assertEquals(listOf("before", "r1", "r2", "after"), namedOrder(col))
        assertEquals(
            listOf("before" to 0, "r1" to 10, "r2" to 30, "after" to 60),
            layoutAndYPositions(col),
        )

        region.clear()
        assertEquals(listOf("before", "after"), namedOrder(col))
        assertEquals(3, col.childCount) // before, region anchor, after
        assertEquals(listOf("before" to 0, "after" to 10), layoutAndYPositions(col))
    }

    @Test
    fun openChildInsertsAtEndOrBeforeTargetRegion() {
        val col = LNode(LNode.COLUMN).apply { width = 100 }
        val region = rootScope(col).openRegion() as NodeRegion

        val c1 = region.openChild()
        emitBox(c1.scope as UiNodeScope, "n1", 20)

        val c3 = region.openChild()
        emitBox(c3.scope as UiNodeScope, "n3", 40)

        val c2 = region.openChild(before = c3)
        emitBox(c2.scope as UiNodeScope, "n2", 30)

        val c0 = region.openChild(before = c1)
        emitBox(c0.scope as UiNodeScope, "n0", 10)

        assertEquals(listOf("n0", "n1", "n2", "n3"), namedOrder(col))
        assertEquals(
            listOf("n0" to 0, "n1" to 10, "n2" to 30, "n3" to 60),
            layoutAndYPositions(col),
        )
    }

    @Test
    fun moveChildReordersMultiNodeChildRegionsAndUpdatesLayout() {
        val col = LNode(LNode.COLUMN).apply { width = 100 }
        val scope = rootScope(col)

        emitBox(scope, "head", 5)
        val region = scope.openRegion() as NodeRegion
        emitBox(scope, "tail", 5)

        val a = region.openChild()
        emitBox(a.scope as UiNodeScope, "a1", 10)
        emitBox(a.scope as UiNodeScope, "a2", 15)

        val b = region.openChild()
        emitBox(b.scope as UiNodeScope, "b1", 20)

        val c = region.openChild()
        emitBox(c.scope as UiNodeScope, "c1", 25)
        emitBox(c.scope as UiNodeScope, "c2", 30)

        // Move last child before first: [head, c, a, b, tail].
        region.moveChild(c, before = a)
        assertEquals(listOf("head", "c1", "c2", "a1", "a2", "b1", "tail"), namedOrder(col))
        assertEquals(
            listOf(
                "head" to 0,
                "c1" to 5,
                "c2" to 30,
                "a1" to 60,
                "a2" to 70,
                "b1" to 85,
                "tail" to 105,
            ),
            layoutAndYPositions(col),
        )

        // Move first child to end (before = null): [head, a, b, c, tail].
        region.moveChild(c, before = null)
        assertEquals(listOf("head", "a1", "a2", "b1", "c1", "c2", "tail"), namedOrder(col))
        assertEquals(
            listOf(
                "head" to 0,
                "a1" to 5,
                "a2" to 15,
                "b1" to 30,
                "c1" to 50,
                "c2" to 75,
                "tail" to 105,
            ),
            layoutAndYPositions(col),
        )

        // Move middle child before first: [head, b, a, c, tail].
        region.moveChild(b, before = a)
        assertEquals(listOf("head", "b1", "a1", "a2", "c1", "c2", "tail"), namedOrder(col))
        assertEquals(
            listOf(
                "head" to 0,
                "b1" to 5,
                "a1" to 25,
                "a2" to 35,
                "c1" to 50,
                "c2" to 75,
                "tail" to 105,
            ),
            layoutAndYPositions(col),
        )

        // No-op moves preserve order and indices cleanly.
        region.moveChild(b, before = a)
        region.moveChild(c, before = null)
        assertEquals(listOf("head", "b1", "a1", "a2", "c1", "c2", "tail"), namedOrder(col))
    }

    @Test
    fun moveChildAndRemoveChildCarryNestedSubRegions() {
        val col = LNode(LNode.COLUMN).apply { width = 100 }
        val region = rootScope(col).openRegion() as NodeRegion

        val a = region.openChild()
        val aScope = a.scope as UiNodeScope
        emitBox(aScope, "aHeader", 10)
        val nested = aScope.openRegion()
        emitBox(nested.scope as UiNodeScope, "aBody", 20)
        emitBox(aScope, "aFooter", 10)

        val b = region.openChild()
        emitBox(b.scope as UiNodeScope, "bOnly", 30)

        // Move `b` before `a`; `a`'s nested sub-region moves with `a` as one contiguous range.
        region.moveChild(b, before = a)
        assertEquals(listOf("bOnly", "aHeader", "aBody", "aFooter"), namedOrder(col))
        assertEquals(
            listOf("bOnly" to 0, "aHeader" to 30, "aBody" to 40, "aFooter" to 60),
            layoutAndYPositions(col),
        )

        // Inserting into the nested sub-region after the move still lands between aBody and
        // aFooter.
        emitBox(nested.scope as UiNodeScope, "aBody2", 15)
        assertEquals(listOf("bOnly", "aHeader", "aBody", "aBody2", "aFooter"), namedOrder(col))
        assertEquals(
            listOf("bOnly" to 0, "aHeader" to 30, "aBody" to 40, "aBody2" to 60, "aFooter" to 75),
            layoutAndYPositions(col),
        )

        // Removing `a` clears its nested sub-region and removes all of `a`'s anchors with zero
        // leaks.
        region.removeChild(a)
        assertEquals(listOf("bOnly"), namedOrder(col))
        assertEquals(4, col.childCount) // b.start, bOnly, b.end, region.anchor
        assertEquals(listOf("bOnly" to 0), layoutAndYPositions(col))
    }

    @Test
    fun clearParentRegionRemovesAllChildRegionsAndLeavesSiblings() {
        val col = LNode(LNode.COLUMN).apply { width = 100 }
        val scope = rootScope(col)

        emitBox(scope, "head", 10)
        val region = scope.openRegion() as NodeRegion
        emitBox(scope, "tail", 10)

        val a = region.openChild()
        emitBox(a.scope as UiNodeScope, "a1", 20)
        val nested = (a.scope as UiNodeScope).openRegion()
        emitBox(nested.scope as UiNodeScope, "aNested", 15)

        val b = region.openChild()
        emitBox(b.scope as UiNodeScope, "b1", 25)

        region.clear()
        assertEquals(listOf("head", "tail"), namedOrder(col))
        assertEquals(3, col.childCount) // head, region.anchor, tail
        assertEquals(listOf("head" to 0, "tail" to 10), layoutAndYPositions(col))
    }

    @Test
    fun regionStatesPropagateToExistingAndFutureNodesInChildRegions() {
        val col = LNode(LNode.COLUMN).apply { width = 100 }
        val scope = rootScope(col)
        val region = scope.openRegion() as NodeRegion
        val child = region.openChild()
        val existing = emitBox(child.scope as UiNodeScope, "existing", 40).apply { clickable {} }

        // Hidden propagates to existing nodes and any newly attached node, taking 0 space.
        region.setRevealed(false)
        val addedWhileHidden =
            emitBox(child.scope as UiNodeScope, "added", 30).apply { clickable {} }
        assertTrue(existing.isHidden)
        assertTrue(addedWhileHidden.isHidden)
        col.measure(100, 200)
        col.place()
        assertEquals(0, col.measuredHeight)
        assertNull(col.hitTest(10, 10))

        region.setRevealed(true)
        assertFalse(existing.isHidden)
        assertFalse(addedWhileHidden.isHidden)
        col.measure(100, 200)
        col.place()
        assertEquals(70, col.measuredHeight)
        assertSame(existing, col.hitTest(10, 10))

        // Dormant & inert propagate to child regions and newly attached nodes too.
        region.setDormant(true)
        region.setInert(true)
        val addedWhileDormant = emitBox(child.scope as UiNodeScope, "dormantAdded", 20)
        assertTrue(existing.isDormant)
        assertTrue(existing.isInert)
        assertTrue(addedWhileDormant.isDormant)
        assertTrue(addedWhileDormant.isInert)

        region.setDormant(false)
        region.setInert(false)
        assertFalse(existing.isDormant)
        assertFalse(existing.isInert)
        assertFalse(addedWhileDormant.isDormant)
        assertFalse(addedWhileDormant.isInert)
        col.measure(100, 200)
        col.place()
        assertEquals(90, col.measuredHeight)
        assertSame(existing, col.hitTest(10, 10))
    }
}
