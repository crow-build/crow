package crow.ui.node

import crow.ui.Box
import crow.ui.CircleShape
import crow.ui.GlassGroup
import crow.ui.GlassStyle
import crow.ui.Modifier
import crow.ui.Shape
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.padding
import crow.ui.size
import crow.ui.test.headless
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The glass engine's shape logic: springs, ghosts and ids (the drawing itself is checked on a
 * device).
 */
@RunWith(RobolectricTestRunner::class)
class GlassShapesTest {
    private fun groupIn(node: LNode): GlassSurface? {
        node.glassSurface?.takeIf { it.isGroup }?.let { return it }
        for (i in 0 until node.childCount) groupIn(node.child(i))?.let { return it }
        return null
    }

    @Test
    fun aSpringSettlesExactlyOnItsTargetAndStopsAskingForFrames() {
        val s = GlassSpring(0f)
        s.target = 100f
        var frames = 0
        var maxSeen = 0f
        while (s.step(1f / 60f) && frames < 600) {
            frames++
            maxSeen = maxOf(maxSeen, s.value)
        }
        assertEquals(100f, s.value)
        assertTrue(
            frames in 10..120,
            "settles in a fraction of a second, not instantly: $frames frames",
        )
        assertTrue(maxSeen < 112f, "a liquid wobble, not a bounce: overshoot to $maxSeen")
        assertFalse(s.step(1f / 60f))
    }

    @Test
    fun aSpringStaysStableAtALowFrameRate() {
        val s = GlassSpring(0f)
        s.target = 50f
        repeat(40) { s.step(0.05f) } // 20 fps
        assertEquals(50f, s.value, 0.5f)
    }

    @Test
    fun aConcealedMemberLeavesItsGroupAtOnceAndComesBackWhole() {
        headless(widthDp = 200, heightDp = 100, density = 1f) {
                GlassGroup(Modifier.fillMaxWidth()) {
                    Box(Modifier.size(40.dp).glass(GlassStyle.Regular, CircleShape)) {}
                }
            }
            .use { app ->
                app.settle()
                val group = checkNotNull(groupIn(app.root))
                val member = group.shapes.single().member ?: error("the group has one member")
                repeat(3) { group.prepare(1f / 60f, 0f) }
                assertEquals(40f, group.shapes.single().w.value)

                member.node.isConcealed = true
                group.prepare(1f / 60f, 0f)
                assertEquals(0f, group.shapes.single().w.value, "gone in the same frame")
                assertFalse(group.prepare(1f / 60f, 0f), "and asking for no more frames")

                member.node.isConcealed = false
                group.prepare(1f / 60f, 0f)
                assertEquals(40f, group.shapes.single().w.value, "whole, not growing from nothing")
            }
    }

    @Test
    fun aRemovedMemberShrinksAwayAndOneWithItsIdGrowsOutOfIt() {
        val group =
            GlassSurface(
                LNode(LNode.BOX),
                GlassStyle.Regular,
                Shape.Rectangle,
                1f,
                isGroup = true,
                spacing = 16f,
            )
        val circle =
            GlassSurface(
                LNode(LNode.BOX),
                GlassStyle.Regular,
                Shape.Circle,
                1f,
                group = group,
                id = "menu",
            )
        group.addMember(circle)
        group.shapes[0].setTarget(200f, 10f, 48f, 48f, snap = true)

        group.removeMember(circle)
        val ghost = group.shapes.single()
        assertTrue(ghost.ghost)
        assertEquals(0f, ghost.w.target, "it shrinks")
        assertEquals(224f, ghost.x.target, "into its center")

        val capsule =
            GlassSurface(
                LNode(LNode.BOX),
                GlassStyle.Regular,
                Shape.Rounded(24f, 24f, 24f, 24f),
                1f,
                group = group,
                id = "menu",
            )
        group.addMember(capsule)
        val grown = group.shapes.single()
        assertFalse(grown.ghost)
        assertTrue(grown.member === capsule)
        assertEquals(200f, grown.x.value, "starts where the circle was")
        assertEquals(48f, grown.w.value)
    }

    @Test
    fun aMemberWithoutAMatchingIdDoesNotTakeAGhost() {
        val group =
            GlassSurface(LNode(LNode.BOX), GlassStyle.Regular, Shape.Rectangle, 1f, isGroup = true)
        val a =
            GlassSurface(
                LNode(LNode.BOX),
                GlassStyle.Regular,
                Shape.Circle,
                1f,
                group = group,
                id = "a",
            )
        group.addMember(a)
        group.shapes[0].setTarget(0f, 0f, 40f, 40f, snap = true)
        group.removeMember(a)
        group.addMember(
            GlassSurface(
                LNode(LNode.BOX),
                GlassStyle.Regular,
                Shape.Circle,
                1f,
                group = group,
                id = "b",
            )
        )
        assertEquals(2, group.shapes.size)
        assertTrue(group.shapes[0].ghost)
        assertFalse(
            group.shapes[1].placed,
            "a new shape is placed by its first frame, not by the ghost",
        )
    }

    @Test
    fun everyNodeCountsTheGlassInItsSubtreeThroughAttachDetachAndGlassChanges() {
        val root = LNode(LNode.BOX)
        val bar = root.append(LNode(LNode.ROW))
        val button = LNode(LNode.BOX)
        button.setGlass(GlassSurface(button, GlassStyle.Regular, Shape.Circle, 1f))
        assertEquals(0, root.glassBelow)
        bar.append(button) // a subtree with glass attaches: the count rises to the root
        assertEquals(1, bar.glassBelow)
        assertEquals(1, root.glassBelow)
        bar.setGlass(GlassSurface(bar, GlassStyle.Regular, Shape.Rectangle, 1f))
        assertEquals(2, root.glassBelow)
        val plain = root.insertBefore(LNode(LNode.BOX), bar)
        assertEquals(
            0,
            plain.glassBelow,
            "a sibling without glass is drawn by reference in a backdrop",
        )
        bar.remove(button)
        assertEquals(1, root.glassBelow)
        button.setGlass(null) // cleaned up after detaching: only its own subtree changes
        assertEquals(0, button.glassBelow)
        assertEquals(1, root.glassBelow)
        bar.setGlass(null)
        assertEquals(0, root.glassBelow)
    }

    @Test
    fun frostForDarkGlassIsDarkAndForLightGlassIsTheFallback() {
        assertEquals(GlassStyle.Regular.fallback, GlassSurface.frostColor(GlassStyle.Regular))
        val dark = GlassStyle.Frosted.copy(tint = 0x9E1C1C1E.toInt())
        assertEquals(0xE61C1C1E.toInt(), GlassSurface.frostColor(dark))
    }

    @Test
    fun aToneSwitchesContentWithHysteresisSoMidTonesDontFlicker() {
        val tone = crow.ui.GlassTone(initialLuminance = 0.2f)
        assertFalse(tone.prefersDarkContent.peek())
        tone.update(0.55f)
        assertFalse(tone.prefersDarkContent.peek(), "a mid-tone keeps light content")
        tone.update(0.7f)
        assertTrue(tone.prefersDarkContent.peek())
        tone.update(0.5f)
        assertTrue(tone.prefersDarkContent.peek(), "and keeps dark content on the way back")
        tone.update(0.4f)
        assertFalse(tone.prefersDarkContent.peek())
    }

    @Test
    fun contentChangesCountButTheHostsOwnRedrawsDont() {
        val root =
            LNode(LNode.BOX).apply {
                width = LNode.FILL
                height = LNode.FILL
            }
        val child =
            root.append(
                LNode(LNode.BOX).apply {
                    width = 40
                    height = 40
                }
            )
        val host = CrowView(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        host.root = root
        val start = host.contentGeneration
        host.invalidate() // what the glass asks for (the tilt light, a highlight): not content
        assertEquals(
            start,
            host.contentGeneration,
            "glass doesn't re-record its backdrop for its own redraws",
        )
        child.invalidateDraw()
        assertTrue(host.contentGeneration > start, "a node redrawn beneath glass is")
    }

    @Test
    fun glassShapeExcludesOuterMarginsForStandaloneAndGroupMembers() {
        headless(widthDp = 300, heightDp = 100, density = 1f) {
                crow.ui.GlassGroup(crow.ui.Modifier.fillMaxWidth(), spacing = 6.dp) {
                    crow.ui.Row(crow.ui.Modifier.fillMaxWidth()) {
                        crow.ui.Box(
                            crow.ui.Modifier.size(160.dp, 62.dp)
                                .glass(shape = crow.ui.RoundedCornerShape(999.dp))
                        )
                        crow.ui.Box(
                            crow.ui.Modifier.padding(start = 12.dp)
                                .size(62.dp)
                                .glass(shape = crow.ui.CircleShape)
                        )
                    }
                }
            }
            .use { app ->
                app.settle()
                val groupNode = app.root.child(0)
                val surface = groupNode.glassSurface!!
                surface.prepare(1f / 60f, 0f)
                assertEquals(2, surface.shapes.size)
                val bar = surface.shapes[0]
                val orb = surface.shapes[1]
                // Orb must be 62x62 (not 74x62) and offset 12px to the right of the bar.
                assertEquals(160f, bar.w.target)
                assertEquals(62f, orb.w.target)
                assertEquals(62f, orb.h.target)
                assertEquals(bar.x.target + bar.w.target + 12f, orb.x.target, 0.5f)
            }
    }
}
