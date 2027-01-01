package crow.ui.node

import kotlin.math.max
import kotlin.math.min

/**
 * Which layers changed since the last frame, so that only the glass over one of them draws again.
 *
 * Glass shows what is beneath it, so it has to follow every change there; but a pill that slides
 * over a tab bar changes nothing beneath the bar, and a slider in the middle of a page nothing
 * beneath the bars at its ends. Drawing their glass again costs its blur, and makes Android repaint
 * everything between the two.
 *
 * Only layers are told apart. Anything else (a layout, a scroll, a transition that draws by itself)
 * counts as a change everywhere: [CrowView.unplacedGeneration]. Where a layer was or is can also be
 * unknown, and then it is taken to be everywhere. Glass may draw once too often, never too seldom.
 */
internal class GlassChanges(private val host: CrowView) {
    private var nodes = ArrayList<LNode>()
    private var spare = ArrayList<LNode>()
    private var isEverything = false

    /** The layers that changed before this frame, and where (left, top, right, bottom each). */
    private var changed: ArrayList<LNode> = spare
    private var regions = FloatArray(4 * 8)
    private var wasEverything = false

    private val now = FloatArray(4)

    /**
     * Notes that [node]'s layer moved or was drawn again, or that it drew into the one around it.
     */
    fun add(node: LNode) {
        if (isEverything) return
        if (nodes.size == MOST) {
            isEverything = true
            nodes.clear()
        } else if (node !in nodes) nodes.add(node)
    }

    /** Takes what was noted so far as this frame's changes; what follows is the next one's. */
    fun begin() {
        changed = nodes
        nodes = spare
        spare = changed
        wasEverything = isEverything
        isEverything = false
        if (regions.size < changed.size * 4) regions = FloatArray(changed.size * 8)
        for (i in changed.indices) {
            if (!findRegion(changed[i])) now.fill(Float.NaN)
            now.copyInto(regions, i * 4)
        }
    }

    /** Lets go of the nodes. */
    fun end() = changed.clear()

    /**
     * Whether any of the changes shows in a picture of everything painted before [until] (see
     * [GlassBeneath]) that covers [backdrop] in the root.
     */
    fun reach(until: LNode, backdrop: FloatArray): Boolean {
        if (wasEverything) return true
        for (i in changed.indices) {
            val node = changed[i]
            if (node !== until && overlap(regions, i * 4, backdrop) && node.isBeneath(until))
                return true
        }
        return false
    }

    /** Puts where [node]'s layer is and was last time into [now], in the root; false if unknown. */
    private fun findRegion(node: LNode): Boolean {
        val e = node.extOrNull ?: return false
        val r = e.layerReach ?: return false
        if (e.layer == null || node.has(LNode.F_LAYER_DIRTY) || !node.boundsInParent(e, r, now)) {
            r.seenAt = NEVER
            return false
        }
        // In the parent's coordinates: a parent that moved is a change of its own, all around it.
        val isKnown = r.seenAt == host.unplacedGeneration
        r.seenAt = host.unplacedGeneration
        for (k in 0 until 4) {
            val was = r.seen[k]
            r.seen[k] = now[k]
            if (isKnown) now[k] = if (k < 2) min(was, now[k]) else max(was, now[k])
        }
        return isKnown && mapToRoot(node.parent, now)
    }

    companion object {
        private const val MOST = 32
        const val NEVER = -1L

        /** Whether two rectangles overlap; one that isn't a number is everywhere. */
        fun overlap(a: FloatArray, at: Int, b: FloatArray): Boolean =
            !(a[at] >= b[2] || a[at + 2] <= b[0] || a[at + 1] >= b[3] || a[at + 3] <= b[1])
    }
}

/**
 * Whether this node is painted before [other], in the order [drawBeneathChild] has. An ancestor
 * counts, for what it paints itself; what is in [other] doesn't.
 */
internal fun LNode.isBeneath(other: LNode): Boolean {
    var a = this
    var b = other
    var depthA = a.depth()
    var depthB = b.depth()
    var fromA: LNode? = null
    var fromB: LNode? = null
    while (depthA > depthB) {
        fromA = a
        a = a.parent ?: return true
        depthA--
    }
    while (depthB > depthA) {
        fromB = b
        b = b.parent ?: return true
        depthB--
    }
    while (a !== b) {
        fromA = a
        fromB = b
        a = a.parent ?: return true // not in one tree: nobody knows
        b = b.parent ?: return true
    }
    if (fromB == null) return fromA == null // in it, or the same one
    if (fromA == null) return true
    val siblings = a.children ?: return true
    for (i in siblings.indices) {
        val c = siblings[i]
        if (c === fromA) return true
        if (c === fromB) return false
    }
    return true
}

private fun LNode.depth(): Int {
    var d = 0
    var n = parent
    while (n != null) {
        d++
        n = n.parent
    }
    return d
}
