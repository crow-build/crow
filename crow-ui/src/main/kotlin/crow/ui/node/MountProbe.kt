package crow.ui.node

import kotlin.jvm.JvmField

/**
 * Internal, test-only probe for counting mount-time CPU work and object allocations.
 *
 * When [activeMountProbe] is `null` (all production builds and non-probe tests), every hook site
 * compiles to a single null field check with zero allocations and zero logging.
 */
internal interface MountProbe {
    fun onNodeCreated(node: LNode) {}

    fun onNodeExtAllocated(node: LNode) {}

    fun onNodeSubExtAllocated(kind: String) {}

    fun onSemanticsScopeAllocated() {}

    fun onLayoutChainPromoted(node: LNode) {}

    fun onMeasureEntered(node: LNode) {}

    fun onMeasureExecuted(node: LNode) {}

    fun onIntrinsicQuery(node: LNode) {}

    fun onPlaceExecuted(node: LNode) {}

    fun onTextShaped(node: TextNode) {}

    fun onTextBoringLayoutCheck(node: TextNode) {}

    fun onTextBoringLayoutBuilt(node: TextNode) {}

    fun onTextStaticLayoutBuilt(node: TextNode) {}

    fun onTextDynamicLayoutBuilt(node: TextNode) {}

    fun onTextDynamicLayoutAppended(node: TextNode) {}

    fun onTextLineWidthMeasured(node: TextNode, lines: Int) {}

    fun onTextDynamicLinesDrawn(node: TextNode, lines: Int) {}

    fun onTextDesiredWidth(node: TextNode) {}

    fun onModifierAllocated(modifier: Any) {}

    fun onDrawSelf(node: LNode) {}

    fun onLayerRecorded(node: LNode) {}

    fun onChunkRecorded(node: LNode) {}

    fun onRootLayerRecorded() {}
}

@JvmField internal var activeMountProbe: MountProbe? = null
