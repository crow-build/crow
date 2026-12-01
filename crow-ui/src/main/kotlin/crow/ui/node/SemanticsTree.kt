package crow.ui.node

/**
 * Semantic tree predicates and visual-order traversal used by Android's `NodeAccessibilityProvider`
 * (RFC §8.8).
 */
internal object SemanticsTree {
    /**
     * Iterates children in visual order (placed order for lazy containers, child order otherwise).
     */
    inline fun forEachVisualChild(node: LNode, action: (LNode) -> Unit) {
        when (node) {
            is LazyListNode -> {
                for (p in node.layout.placed) {
                    val child = node.nodes[p.key] ?: continue
                    action(child)
                }
            }
            is LazyGridNode -> {
                for (p in node.layout.placed) {
                    val child = node.nodes[p.key] ?: continue
                    action(child)
                }
            }
            else -> {
                val list = node.children ?: return
                for (i in 0 until list.size) action(list[i])
            }
        }
    }

    /**
     * True for scroll containers (`SCROLL`, `HSCROLL`, `LAZY`, or
     * `Modifier.verticalScroll`/`horizontalScroll`).
     */
    fun isScrollableContainer(node: LNode): Boolean = node.isScrollContainer

    /**
     * True for interactive, scrollable, or explicitly-roled nodes that stay distinct even inside a
     * clickable ancestor (plus platform-embedded views via [isPlatformStandalone]).
     */
    fun isStandaloneSemantic(node: LNode, isPlatformStandalone: Boolean = false): Boolean {
        if (node is TextFieldNode || isPlatformStandalone) return true
        if (node is OverlayEntryNode && (node.paneTitle != null || node.isModalPane)) return true
        if (node.onClick != null || node.onLongClick != null || node.focusable) return true
        if (isScrollableContainer(node)) return true
        if (
            node.role != LNode.ROLE_NONE ||
                node.checked != LNode.NOT_CHECKABLE ||
                node.selected ||
                node.rangeInfo != null
        )
            return true
        if (node.semanticsActions != null) return true
        if (
            node.isHeading ||
                node.stateDescription != null ||
                node.liveRegion != 0 ||
                node.mergeDescendants
        )
            return true
        return false
    }

    /** True when [node] should appear as a semantic node in the accessibility tree. */
    fun isSemanticNode(node: LNode, isPlatformStandalone: Boolean = false): Boolean {
        if (isStandaloneSemantic(node, isPlatformStandalone)) return true
        if (node.contentDescription != null) return true
        if (!node.clearSemantics && node is TextNode && node.text.isNotEmpty()) return true
        return false
    }

    /** True when non-interactive text and content descriptions inside [node] merge into it. */
    fun mergesDescendants(node: LNode): Boolean =
        !node.clearSemantics &&
            (node.mergeDescendants || node.onClick != null || node.onLongClick != null) &&
            node !is TextFieldNode &&
            !isScrollableContainer(node)
}
