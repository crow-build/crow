package crow.ui.node

import android.graphics.Rect

/**
 * Semantic tree predicates, shared visual-order walk, and label/error resolution used by both
 * Android's [NodeAccessibilityProvider] and [crow.ui.SemanticWindow] (RFC §8.8 & AGENT-BRIDGE.md).
 *
 * There is one tree walk, not two: TalkBack passes `includeInert = false` (omitting inert subtrees
 * behind modal overlays) while `SemanticWindow` passes `includeInert = true` (including inert
 * subtrees with `isInert = true` so watchers can distinguish inert from detached).
 */
internal object SemanticsTree {
    internal const val ROOT_PARENT_ID: Int = -1

    /**
     * Single node collected during [walk], shared by accessibility and [crow.ui.SemanticWindow].
     */
    internal class WalkEntry(
        val id: Int,
        val node: LNode,
        val parentId: Int,
        val children: ArrayList<Int> = ArrayList(),
        var mergedText: String? = null,
        var mergedDescription: String? = null,
        val boundsInHost: Rect = Rect(),
        var visibleToUser: Boolean = false,
        var collectionRow: Int = -1,
        var collectionColumn: Int = -1,
        var isInert: Boolean = false,
        var isAgentSecret: Boolean = false,
        var isAgentHidden: Boolean = false,
        var agentConfirmReason: String? = null,
    )

    /** Result of a single [walk] pass. */
    internal class WalkSnapshot(
        val entries: HashMap<Int, WalkEntry> = HashMap(),
        val rootChildren: ArrayList<Int> = ArrayList(),
        val nativeViews: ArrayList<android.view.View> = ArrayList(),
    ) {
        fun clear() {
            entries.clear()
            rootChildren.clear()
            nativeViews.clear()
        }
    }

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
        if (
            node is OverlayEntryNode &&
                (node.paneTitle != null || node.isModalPane || node.paneKind != null)
        )
            return true
        if (node.onClick != null || node.onLongClick != null || node.focusable) return true
        if (isScrollableContainer(node)) return true
        if (
            node.role != LNode.ROLE_NONE ||
                node.checked != LNode.NOT_CHECKABLE ||
                node.selected ||
                node.expanded != LNode.NOT_EXPANDABLE ||
                node.hasPopup ||
                node.rangeInfo != null ||
                node.rangeBoundsInfo != null ||
                node.pagerCount >= 0
        )
            return true
        if (node.semanticsActions != null) return true
        if (
            node.isHeading ||
                node.stateDescription != null ||
                node.fieldLabel != null ||
                node.errorMessage != null ||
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

    /**
     * Collects plain visible text inside [root] (used for placeholder hints and
     * `labelFrom`/`errorFrom`).
     */
    fun collectPlainText(root: LNode): String? {
        val parts = ArrayList<String>(1)
        fun walkText(n: LNode) {
            if (n.isDormant) return
            if (n is TextNode && n.text.isNotEmpty()) parts += n.text.toString()
            val list = n.children ?: return
            for (i in 0 until list.size) walkText(list[i])
        }
        walkText(root)
        return if (parts.isEmpty()) null else parts.joinToString(", ")
    }

    /** Resolves a node's explicit field label from `fieldLabel` or `labelFrom(anchor)`. */
    fun resolveFieldLabel(node: LNode): String? =
        node.fieldLabel ?: node.labelAnchor?.node?.let { collectPlainText(it) }

    /** Resolves a node's active validation error from `errorMessage` or `errorFrom(anchor)`. */
    fun resolveFieldError(node: LNode): String? {
        val direct = node.errorMessage
        if (direct != null) return direct
        if (!node.errorAnchorActive) return null
        return node.errorAnchor?.node?.let { collectPlainText(it) } ?: ""
    }

    /**
     * Walks [root] into [out] in visual order.
     *
     * @param includeInert When `false` (TalkBack), inert subtrees are pruned. When `true`
     *   (`SemanticWindow`), inert subtrees are included with [WalkEntry.isInert] set.
     * @param stitchNativeViews When `true` (TalkBack), embedded [NativeViewNode]s are recorded in
     *   [WalkSnapshot.nativeViews] as negative sentinels `-(index + 2)` and have their
     *   accessibility parent synced. When `false` (`SemanticWindow`), they appear as normal
     *   [WalkEntry] nodes with their own accessibility ID.
     */
    fun walk(
        host: CrowView,
        root: LNode,
        out: WalkSnapshot,
        includeInert: Boolean,
        stitchNativeViews: Boolean,
        scratchBox: IntArray = IntArray(4),
    ) {
        out.clear()
        val viewportW = if (host.width > 0) host.width else root.measuredWidth
        val viewportH = if (host.height > 0) host.height else root.measuredHeight
        val rootClip = Rect(0, 0, viewportW, viewportH)
        collect(
            host = host,
            node = root,
            parentId = ROOT_PARENT_ID,
            originX = root.x,
            originY = root.y,
            clip = rootClip,
            out = out,
            includeInert = includeInert,
            stitchNativeViews = stitchNativeViews,
            scratchBox = scratchBox,
            collectionRow = -1,
            collectionColumn = -1,
            inheritedInert = false,
            inheritedSecret = false,
            inheritedHidden = false,
            inheritedConfirm = null,
        )
    }

    /**
     * Walks only [node]'s subtree into [out], as [walk] would see it from [root], without walking
     * the rest of the tree. Used by [crow.ui.SemanticWindow.nodeById] so `waitUntil` re-checks only
     * the nodes it watches.
     *
     * The ancestor chain is replayed with [collect]'s rules: pruning (hidden, dormant, unplaced,
     * semantics-hidden, overlay catcher, an ancestor's `clearSemantics`, a merging ancestor, a lazy
     * child that is no longer placed), inherited inert/secret/hidden/confirm flags, and the origin
     * and clip that place [node]'s bounds in host coordinates. Lazy-grid row and column indices are
     * not replayed.
     *
     * @return `false` (and [out] left empty) when [node] is detached from [root] or pruned on the
     *   way to it.
     */
    fun walkSingle(
        host: CrowView,
        root: LNode,
        node: LNode,
        out: WalkSnapshot,
        includeInert: Boolean,
        scratchBox: IntArray = IntArray(4),
    ): Boolean {
        out.clear()
        val chain = ArrayList<LNode>()
        var cur: LNode? = node
        while (cur != null && cur !== root) {
            val parent = cur.parent ?: return false
            if (
                parent is LazyListNode && parent.layout.placed.none { parent.nodes[it.key] === cur }
            ) {
                return false
            }
            if (
                parent is LazyGridNode && parent.layout.placed.none { parent.nodes[it.key] === cur }
            ) {
                return false
            }
            chain += cur
            cur = parent
        }
        if (cur !== root) return false
        chain += root
        chain.reverse()

        val viewportW = if (host.width > 0) host.width else root.measuredWidth
        val viewportH = if (host.height > 0) host.height else root.measuredHeight
        var clip = Rect(0, 0, viewportW, viewportH)
        var originX = root.x
        var originY = root.y
        var inert = false
        var secret = false
        var hidden = false
        var confirm: String? = null
        for (i in 0 until chain.size - 1) {
            val a = chain[i]
            if (
                a.isHidden ||
                    a.isDormant ||
                    a.isUnplaced ||
                    a.isSemanticsHidden ||
                    a is OverlayCatcherNode
            ) {
                return false
            }
            inert = inert || a.isInert
            if (!includeInert && inert) return false
            secret = secret || a.isAgentSecret || (a is TextFieldNode && a.isPassword)
            hidden = hidden || a.isAgentHidden
            confirm = a.agentConfirmReason ?: confirm
            // As in collect: clearSemantics prunes the subtree; a semantic text field, native
            // view or merging ancestor owns its descendants, so [node] has no entry of its own.
            if (a.clearSemantics) return false
            if (
                isSemanticNode(a, isPlatformStandalone = a is NativeViewNode) &&
                    (a is TextFieldNode || a is NativeViewNode || mergesDescendants(a))
            ) {
                return false
            }
            a.ownBox(scratchBox)
            val box =
                Rect(
                    originX + scratchBox[0],
                    originY + scratchBox[1],
                    originX + scratchBox[2],
                    originY + scratchBox[3],
                )
            val visible = box.intersect(clip) && !box.isEmpty
            if (isScrollableContainer(a) || a.isClipped) clip = if (visible) box else Rect()
            val child = chain[i + 1]
            originX = originX - a.childScrollOffsetX + child.x + child.offsetX
            originY = originY - (if (a.offsetsChildrenY) a.scrollY else 0) + child.y + child.offsetY
        }
        collect(
            host = host,
            node = node,
            parentId = ROOT_PARENT_ID,
            originX = originX,
            originY = originY,
            clip = clip,
            out = out,
            includeInert = includeInert,
            stitchNativeViews = false,
            scratchBox = scratchBox,
            collectionRow = -1,
            collectionColumn = -1,
            inheritedInert = inert,
            inheritedSecret = secret,
            inheritedHidden = hidden,
            inheritedConfirm = confirm,
        )
        return out.entries.isNotEmpty()
    }

    private fun collect(
        host: CrowView,
        node: LNode,
        parentId: Int,
        originX: Int,
        originY: Int,
        clip: Rect,
        out: WalkSnapshot,
        includeInert: Boolean,
        stitchNativeViews: Boolean,
        scratchBox: IntArray,
        collectionRow: Int,
        collectionColumn: Int,
        inheritedInert: Boolean,
        inheritedSecret: Boolean,
        inheritedHidden: Boolean,
        inheritedConfirm: String?,
    ) {
        if (
            node.isHidden ||
                node.isDormant ||
                node.isUnplaced ||
                node.isSemanticsHidden ||
                node is OverlayCatcherNode
        )
            return

        val isInert = inheritedInert || node.isInert
        if (!includeInert && isInert) return

        val isSecret =
            inheritedSecret || node.isAgentSecret || (node is TextFieldNode && node.isPassword)
        val isAgentHidden = inheritedHidden || node.isAgentHidden
        val confirmReason = node.agentConfirmReason ?: inheritedConfirm

        if (node is NativeViewNode && stitchNativeViews) {
            val view = node.view
            if (view.parent === host && view.visibility == android.view.View.VISIBLE) {
                val sentinel = -(out.nativeViews.size + 2)
                out.nativeViews += view
                node.syncAccessibilityParent(host, parentId)
                if (parentId == ROOT_PARENT_ID) {
                    out.rootChildren += sentinel
                } else {
                    out.entries[parentId]?.children?.add(sentinel)
                }
            }
            return
        }

        node.ownBox(scratchBox)
        val boxLeft = originX + scratchBox[0]
        val boxTop = originY + scratchBox[1]
        val boxRight = originX + scratchBox[2]
        val boxBottom = originY + scratchBox[3]

        val clipped = Rect(boxLeft, boxTop, boxRight, boxBottom)
        val visible = clipped.intersect(clip) && !clipped.isEmpty

        val childClip =
            if (isScrollableContainer(node) || node.isClipped) {
                if (visible) Rect(clipped) else Rect()
            } else {
                clip
            }
        val scrollOffsetX = node.childScrollOffsetX
        val scrollOffsetY = if (node.offsetsChildrenY) node.scrollY else 0

        if (!isSemanticNode(node, isPlatformStandalone = node is NativeViewNode)) {
            if (node.clearSemantics) return
            forEachVisualChild(node) { child ->
                collect(
                    host = host,
                    node = child,
                    parentId = parentId,
                    originX = originX - scrollOffsetX + child.x + child.offsetX,
                    originY = originY - scrollOffsetY + child.y + child.offsetY,
                    clip = childClip,
                    out = out,
                    includeInert = includeInert,
                    stitchNativeViews = stitchNativeViews,
                    scratchBox = scratchBox,
                    collectionRow = collectionRow,
                    collectionColumn = collectionColumn,
                    inheritedInert = isInert,
                    inheritedSecret = isSecret,
                    inheritedHidden = isAgentHidden,
                    inheritedConfirm = confirmReason,
                )
            }
            return
        }

        val id = node.ensureAccessibilityId()
        val entry =
            WalkEntry(
                id = id,
                node = node,
                parentId = parentId,
                visibleToUser = visible,
                collectionRow = collectionRow,
                collectionColumn = collectionColumn,
                isInert = isInert,
                isAgentSecret = isSecret,
                isAgentHidden = isAgentHidden,
                agentConfirmReason = confirmReason,
            )
        val minTarget = node.minTouchTargetPx
        if (minTarget > 0) {
            var expLeft = boxLeft
            var expTop = boxTop
            var expRight = boxRight
            var expBottom = boxBottom
            val w = expRight - expLeft
            if (w < minTarget) {
                val extra = minTarget - w
                val leftPad = extra / 2
                expLeft -= leftPad
                expRight += extra - leftPad
            }
            val h = expBottom - expTop
            if (h < minTarget) {
                val extra = minTarget - h
                val topPad = extra / 2
                expTop -= topPad
                expBottom += extra - topPad
            }
            if (visible) {
                entry.boundsInHost.set(expLeft, expTop, expRight, expBottom)
                entry.boundsInHost.intersect(clip)
            } else {
                entry.boundsInHost.set(expLeft, expTop, expRight, expBottom)
            }
        } else if (visible) {
            entry.boundsInHost.set(clipped)
        } else {
            entry.boundsInHost.set(boxLeft, boxTop, boxRight, boxBottom)
        }
        out.entries[id] = entry
        if (parentId == ROOT_PARENT_ID) {
            out.rootChildren += id
        } else {
            out.entries[parentId]?.children?.add(id)
        }

        if (node is TextFieldNode || node is NativeViewNode || node.clearSemantics) return

        if (mergesDescendants(node)) {
            val texts = ArrayList<String>(2)
            val descriptions = ArrayList<String>(1)
            if (node is TextNode && node.text.isNotEmpty()) texts += node.text.toString()
            mergeChildren(
                host = host,
                parent = node,
                ownerId = id,
                originX = originX - scrollOffsetX,
                originY = originY - scrollOffsetY,
                clip = childClip,
                out = out,
                includeInert = includeInert,
                stitchNativeViews = stitchNativeViews,
                scratchBox = scratchBox,
                texts = texts,
                descriptions = descriptions,
                inheritedInert = isInert,
                inheritedSecret = isSecret,
                inheritedHidden = isAgentHidden,
                inheritedConfirm = confirmReason,
            )
            if (texts.isNotEmpty()) entry.mergedText = texts.joinToString(", ")
            if (descriptions.isNotEmpty()) entry.mergedDescription = descriptions.joinToString(", ")
        } else {
            when (node) {
                is LazyListNode -> {
                    for (p in node.layout.placed) {
                        val child = node.nodes[p.key] ?: continue
                        val row = if (node.horizontal) 0 else p.index
                        val col = if (node.horizontal) p.index else 0
                        collect(
                            host = host,
                            node = child,
                            parentId = id,
                            originX = originX - scrollOffsetX + child.x + child.offsetX,
                            originY = originY - scrollOffsetY + child.y + child.offsetY,
                            clip = childClip,
                            out = out,
                            includeInert = includeInert,
                            stitchNativeViews = stitchNativeViews,
                            scratchBox = scratchBox,
                            collectionRow = row,
                            collectionColumn = col,
                            inheritedInert = isInert,
                            inheritedSecret = isSecret,
                            inheritedHidden = isAgentHidden,
                            inheritedConfirm = confirmReason,
                        )
                    }
                }
                is LazyGridNode -> {
                    for (p in node.layout.placed) {
                        val child = node.nodes[p.key] ?: continue
                        collect(
                            host = host,
                            node = child,
                            parentId = id,
                            originX = originX - scrollOffsetX + child.x + child.offsetX,
                            originY = originY - scrollOffsetY + child.y + child.offsetY,
                            clip = childClip,
                            out = out,
                            includeInert = includeInert,
                            stitchNativeViews = stitchNativeViews,
                            scratchBox = scratchBox,
                            collectionRow = p.line,
                            collectionColumn = p.column,
                            inheritedInert = isInert,
                            inheritedSecret = isSecret,
                            inheritedHidden = isAgentHidden,
                            inheritedConfirm = confirmReason,
                        )
                    }
                }
                else -> {
                    forEachVisualChild(node) { child ->
                        collect(
                            host = host,
                            node = child,
                            parentId = id,
                            originX = originX - scrollOffsetX + child.x + child.offsetX,
                            originY = originY - scrollOffsetY + child.y + child.offsetY,
                            clip = childClip,
                            out = out,
                            includeInert = includeInert,
                            stitchNativeViews = stitchNativeViews,
                            scratchBox = scratchBox,
                            collectionRow = -1,
                            collectionColumn = -1,
                            inheritedInert = isInert,
                            inheritedSecret = isSecret,
                            inheritedHidden = isAgentHidden,
                            inheritedConfirm = confirmReason,
                        )
                    }
                    if (node.role == LNode.ROLE_TAB_LIST) {
                        val vertical = node.kind == LNode.COLUMN
                        var index = 0
                        for (childId in entry.children) {
                            if (childId < 0) continue
                            val tabEntry = out.entries[childId] ?: continue
                            tabEntry.collectionRow = if (vertical) index else 0
                            tabEntry.collectionColumn = if (vertical) 0 else index
                            index++
                        }
                    }
                }
            }
        }
    }

    private fun mergeChildren(
        host: CrowView,
        parent: LNode,
        ownerId: Int,
        originX: Int,
        originY: Int,
        clip: Rect,
        out: WalkSnapshot,
        includeInert: Boolean,
        stitchNativeViews: Boolean,
        scratchBox: IntArray,
        texts: ArrayList<String>,
        descriptions: ArrayList<String>,
        inheritedInert: Boolean,
        inheritedSecret: Boolean,
        inheritedHidden: Boolean,
        inheritedConfirm: String?,
    ) {
        forEachVisualChild(parent) { child ->
            if (
                child.isHidden ||
                    child.isDormant ||
                    child.isUnplaced ||
                    child.isSemanticsHidden ||
                    child is OverlayCatcherNode
            )
                return@forEachVisualChild
            val childInert = inheritedInert || child.isInert
            if (!includeInert && childInert) return@forEachVisualChild
            val childSecret =
                inheritedSecret ||
                    child.isAgentSecret ||
                    (child is TextFieldNode && child.isPassword)
            val childHidden = inheritedHidden || child.isAgentHidden
            val childConfirm = child.agentConfirmReason ?: inheritedConfirm

            val childOriginX = originX + child.x + child.offsetX
            val childOriginY = originY + child.y + child.offsetY
            if (isStandaloneSemantic(child, isPlatformStandalone = child is NativeViewNode)) {
                collect(
                    host = host,
                    node = child,
                    parentId = ownerId,
                    originX = childOriginX,
                    originY = childOriginY,
                    clip = clip,
                    out = out,
                    includeInert = includeInert,
                    stitchNativeViews = stitchNativeViews,
                    scratchBox = scratchBox,
                    collectionRow = -1,
                    collectionColumn = -1,
                    inheritedInert = childInert,
                    inheritedSecret = childSecret,
                    inheritedHidden = childHidden,
                    inheritedConfirm = childConfirm,
                )
                return@forEachVisualChild
            }
            if (child.clearSemantics) {
                if (!childHidden) {
                    child.contentDescription?.let { descriptions += it }
                }
                return@forEachVisualChild
            }
            // If an inner non-standalone subtree is agentHidden/agentSecret when walking for the
            // seam (includeInert = true), propagate secret/hidden flags onto the owner if needed or
            // omit secret text from merged text only in the bridge; TalkBack always sees normal
            // merged text.
            if (!includeInert || !childHidden) {
                if (child is TextNode && child.text.isNotEmpty()) {
                    if (includeInert && childSecret && !inheritedSecret) {
                        out.entries[ownerId]?.isAgentSecret = true
                    }
                    texts += child.text.toString()
                } else if (child.contentDescription != null) {
                    if (includeInert && childSecret && !inheritedSecret) {
                        out.entries[ownerId]?.isAgentSecret = true
                    }
                    child.contentDescription?.let { descriptions += it }
                }
            }
            val sx = child.childScrollOffsetX
            val sy = if (child.offsetsChildrenY) child.scrollY else 0
            mergeChildren(
                host = host,
                parent = child,
                ownerId = ownerId,
                originX = childOriginX - sx,
                originY = childOriginY - sy,
                clip = clip,
                out = out,
                includeInert = includeInert,
                stitchNativeViews = stitchNativeViews,
                scratchBox = scratchBox,
                texts = texts,
                descriptions = descriptions,
                inheritedInert = childInert,
                inheritedSecret = childSecret,
                inheritedHidden = childHidden,
                inheritedConfirm = childConfirm,
            )
        }
    }

    /**
     * Collects ancestor-clipped host-coordinate rectangles (`[left, top, right, bottom]`) for every
     * visible node inside an `agentSecret()`, `agentHidden()`, or password subtree, including
     * layout containers with no semantics of their own (`AGENTIC-CLOUD.md §5.0`).
     *
     * Rectangles follow where nodes are *drawn*, not where layout placed them: each layer's
     * translation, scale and rotation (a `graphicsLayer`, an enter animation, a pager slide) is
     * accumulated down the tree and a masked box is covered by its transformed bounding box. A
     * layer rotating in 3D has no 2D bound, so a masked node under one covers its whole clip. Masks
     * may over-cover, never under-cover.
     */
    fun collectSecretAndHiddenRects(host: CrowView, root: LNode): List<IntArray> {
        val out = ArrayList<IntArray>()
        val viewportW = if (host.width > 0) host.width else root.measuredWidth
        val viewportH = if (host.height > 0) host.height else root.measuredHeight
        val rootClip = Rect(0, 0, viewportW, viewportH)
        val scratchBox = IntArray(4)
        val scratchLayer = FloatArray(7)

        fun visit(
            node: LNode,
            originX: Int,
            originY: Int,
            parentMatrix: FloatArray,
            clip: Rect,
            inheritedMask: Boolean,
            under3d: Boolean,
        ) {
            if (node.isHidden || node.isDormant || node.isUnplaced || node is OverlayCatcherNode) {
                return
            }
            val masked =
                inheritedMask ||
                    node.isAgentSecret ||
                    node.isAgentHidden ||
                    (node is TextFieldNode && node.isPassword)

            val rotates3d = node.layerDrawTransform(scratchLayer)
            val matrix = withLayer(parentMatrix, scratchLayer, originX, originY)
            val in3d = under3d || rotates3d

            node.ownBox(scratchBox)
            val clipped =
                mappedBounds(
                    matrix,
                    originX + scratchBox[0],
                    originY + scratchBox[1],
                    originX + scratchBox[2],
                    originY + scratchBox[3],
                )
            val visible = clipped.intersect(clip) && !clipped.isEmpty

            val clipsChildren = isScrollableContainer(node) || node.isClipped
            if (masked && (visible || in3d)) {
                // Under a 3D rotation the drawn pixels can land anywhere inside the clip.
                val r = if (in3d) clip else clipped
                if (!r.isEmpty) out += intArrayOf(r.left, r.top, r.right, r.bottom)
                if (clipsChildren || in3d) return
            }

            // Under a 3D rotation the 2D bounds are not where the clip lands: keep the outer clip.
            val childClip =
                if (clipsChildren && !in3d) {
                    if (!visible) return
                    clipped
                } else {
                    clip
                }

            val sx = node.childScrollOffsetX
            val sy = if (node.offsetsChildrenY) node.scrollY else 0
            fun visitChild(child: LNode) =
                visit(
                    child,
                    originX - sx + child.x + child.offsetX,
                    originY - sy + child.y + child.offsetY,
                    matrix,
                    childClip,
                    masked,
                    in3d,
                )
            when (node) {
                is LazyListNode ->
                    for (p in node.layout.placed) node.nodes[p.key]?.let(::visitChild)
                is LazyGridNode ->
                    for (p in node.layout.placed) node.nodes[p.key]?.let(::visitChild)
                else -> forEachVisualChild(node) { visitChild(it) }
            }
        }

        visit(
            root,
            root.x,
            root.y,
            IDENTITY_AFFINE,
            rootClip,
            inheritedMask = false,
            under3d = false,
        )
        return out
    }

    /** `[a, b, c, d, e, f]`: maps (x, y) to (a·x + c·y + e, b·x + d·y + f). */
    private val IDENTITY_AFFINE = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)

    /**
     * [parent] followed by a node's layer transform [layer] (see [LNode.layerDrawTransform]) for a
     * node whose origin is at ([originX], [originY]): `p' = t + P + S·R·(p − P)` with pivot `P`,
     * the order `LNodeDraw` applies translate, scale and rotate in. Returns [parent] itself when
     * the layer is the identity.
     */
    private fun withLayer(
        parent: FloatArray,
        layer: FloatArray,
        originX: Int,
        originY: Int,
    ): FloatArray {
        val tx = layer[0]
        val ty = layer[1]
        val scaleX = layer[2]
        val scaleY = layer[3]
        val degrees = layer[4]
        if (tx == 0f && ty == 0f && scaleX == 1f && scaleY == 1f && degrees == 0f) return parent
        val rad = Math.toRadians(degrees.toDouble())
        val cos = kotlin.math.cos(rad).toFloat()
        val sin = kotlin.math.sin(rad).toFloat()
        // Linear part M = S·R.
        val m00 = scaleX * cos
        val m01 = -scaleX * sin
        val m10 = scaleY * sin
        val m11 = scaleY * cos
        val px = originX + layer[5]
        val py = originY + layer[6]
        // Translation t + P − M·P.
        val lx = tx + px - (m00 * px + m01 * py)
        val ly = ty + py - (m10 * px + m11 * py)
        val (a, b, c, d, e) = parent
        val f = parent[5]
        return floatArrayOf(
            a * m00 + c * m10,
            b * m00 + d * m10,
            a * m01 + c * m11,
            b * m01 + d * m11,
            a * lx + c * ly + e,
            b * lx + d * ly + f,
        )
    }

    /** Integer bounding box of the rectangle (l, t, r, b) mapped through affine [m]. */
    private fun mappedBounds(m: FloatArray, l: Int, t: Int, r: Int, b: Int): Rect {
        if (m === IDENTITY_AFFINE) return Rect(l, t, r, b)
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (corner in 0 until 4) {
            val x = if (corner and 1 == 0) l.toFloat() else r.toFloat()
            val y = if (corner and 2 == 0) t.toFloat() else b.toFloat()
            val mx = m[0] * x + m[2] * y + m[4]
            val my = m[1] * x + m[3] * y + m[5]
            if (mx < minX) minX = mx
            if (mx > maxX) maxX = mx
            if (my < minY) minY = my
            if (my > maxY) maxY = my
        }
        return Rect(
            kotlin.math.floor(minX).toInt(),
            kotlin.math.floor(minY).toInt(),
            kotlin.math.ceil(maxX).toInt(),
            kotlin.math.ceil(maxY).toInt(),
        )
    }
}
